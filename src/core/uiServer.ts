import { createHash } from 'crypto';
import * as fs from 'fs';
import * as net from 'net';
import * as path from 'path';
import { AdbError, AdbOptions, adb, adbShell, selectDevice } from './adb.js';
import { sleep } from '../utils/sleep.js';

/**
 * Client for android/UiServer.java: a small process that stays on the device
 * and answers screen dumps in ~200ms, against ~2s for `uiautomator dump`.
 *
 * It is reached through the adb server's own socket rather than `adb forward`,
 * so a dump spawns no host process and opens no port.
 */

const JAR_PATH = path.join(__dirname, '..', '..', 'android', 'ui-server.jar');
const REMOTE_JAR = '/data/local/tmp/adb-agent-ui.jar';
/** Only one UiAutomation can exist on a device, so it must not be held for long. */
const IDLE_EXIT_MS = 120_000;
const START_TIMEOUT_MS = 4_000;
const REPLY_TIMEOUT_MS = 10_000;
const RETRY_AFTER_MS = 60_000;

/** How long the screen must be still before it is read, and when to stop waiting. */
const QUIET_MS = 200;
const MAX_WAIT_MS = 1_500;

/** Nothing is listening on the device yet, as opposed to a server that failed. */
class NotRunning extends Error {}

/** The adb server itself did not answer, so nothing was sent to the device. */
class Unreachable extends Error {}

/** The server is fine but could not do this particular request. */
class Unreadable extends Error {}

const retryAt = new Map<string, number>();
let cachedSocketName: string | undefined;

/** Named after the jar's contents, so an upgraded client never talks to an old server. */
function socketName(): string {
  cachedSocketName ??= `adb-agent-ui-${createHash('sha256')
    .update(fs.readFileSync(JAR_PATH))
    .digest('hex')
    .slice(0, 12)}`;
  return cachedSocketName;
}

function adbServerAddress(): { host: string; port: number } {
  const socket = /^tcp:(?:(.+):)?(\d+)$/.exec(process.env.ADB_SERVER_SOCKET ?? '');

  return {
    host: socket?.[1] || process.env.ANDROID_ADB_SERVER_ADDRESS || '127.0.0.1',
    port: Number(socket?.[2] || process.env.ANDROID_ADB_SERVER_PORT) || 5037,
  };
}

function request(serial: string, command: string, timeoutMs = REPLY_TIMEOUT_MS): Promise<string> {
  return new Promise((resolve, reject) => {
    const services = [`host:transport:${serial}`, `localabstract:${socketName()}`];
    const socket = net.connect(adbServerAddress());
    let received = Buffer.alloc(0);
    let accepted = 0;

    const fail = (error: Error) => {
      socket.destroy();
      // Until both services accept, the command itself was never sent.
      reject(accepted < services.length && !(error instanceof NotRunning) ? new Unreachable(error.message) : error);
    };
    const sendService = () => {
      const service = services[accepted];
      socket.write(Buffer.byteLength(service).toString(16).padStart(4, '0') + service);
    };

    socket.setTimeout(timeoutMs, () => fail(new Error('the UI server did not answer')));
    socket.on('error', fail);
    socket.on('connect', sendService);
    socket.on('data', (chunk) => {
      received = Buffer.concat([received, chunk]);

      while (accepted < services.length && received.length >= 4) {
        if (received.toString('latin1', 0, 4) !== 'OKAY') {
          const message = received.toString('utf8');
          return fail(accepted === 1 ? new NotRunning(message) : new Error(message));
        }

        received = received.subarray(4);
        accepted += 1;

        if (accepted < services.length) sendService();
        else socket.write(`${command}\n`);
      }
    });
    socket.on('close', () => {
      const newline = received.indexOf(10);
      const header = received.toString('utf8', 0, Math.max(newline, 0));
      const body = received.subarray(newline + 1);

      if (header === `OK ${body.length}`) resolve(body.toString('utf8'));
      else if (header.startsWith('ERR ')) reject(new Unreadable(header.slice(4)));
      else reject(new Error('the UI server closed the connection'));
    });
  });
}

/** Release the device's UiAutomation slot, e.g. before running `uiautomator` itself. */
export function stopUiServer(options: AdbOptions = {}): void {
  try {
    // The brackets keep the pattern from matching the shell that runs it.
    adbShell("pkill -f 'adbagent.UiServe[r]'", options);
  } catch {
    // pkill exits non-zero when nothing was running.
  }
}

async function start(serial: string, command: string): Promise<string> {
  const options: AdbOptions = { device: serial };

  stopUiServer(options);
  adb(['push', JAR_PATH, REMOTE_JAR], options);
  adbShell(
    `CLASSPATH=${REMOTE_JAR} setsid app_process / adbagent.UiServer ${socketName()} ${IDLE_EXIT_MS} >/dev/null 2>&1 </dev/null &`,
    options
  );

  const deadline = Date.now() + START_TIMEOUT_MS;

  for (;;) {
    try {
      return await request(serial, command);
    } catch (error) {
      if (!(error instanceof NotRunning) || Date.now() > deadline) throw error;
      await sleep(50);
    }
  }
}

/** The device to reach the server on, or undefined when it is off or failed recently. */
function serverDevice(options: AdbOptions): string | undefined {
  if (/^(off|false|0)$/i.test(process.env.ADB_UI_SERVER ?? '')) return undefined;

  const serial = selectDevice(options.device)?.serial;
  return serial && Date.now() >= (retryAt.get(serial) ?? 0) ? serial : undefined;
}

/** How long to wait for the screen to react to an action before deciding it will not. */
const GRACE_MS = 300;
/** Shorter than MAX_WAIT_MS: a screen that keeps moving is waited for again when it is read. */
const MAX_SETTLE_MS = 600;

export interface ActOptions extends AdbOptions {
  /** 0 returns as soon as the input is delivered. */
  graceMs?: number;
  /** How long the action itself takes, e.g. a long press. */
  durationMs?: number;
}

let settledAt = 0;
let readAt = 0;

/** Whether an action since `time` already waited for the screen, so no pause is needed. */
export function settledSince(time: number): boolean {
  return settledAt >= time;
}

/**
 * Run an action (see UiServer.java for the grammar) and wait until the screen
 * reacted and went quiet. Returns false when nothing was sent and the caller
 * should go through `adb shell` instead. It never starts the server: that costs
 * more than it saves on a lone action, and the first screen read does it.
 */
export async function actOnServer(action: string, options: ActOptions = {}): Promise<boolean> {
  const serial = serverDevice(options);
  if (!serial) return false;

  const { graceMs = GRACE_MS, durationMs = 0 } = options;

  try {
    await request(
      serial,
      `act ${graceMs} ${QUIET_MS} ${MAX_SETTLE_MS} ${action}`,
      REPLY_TIMEOUT_MS + durationMs
    );
  } catch (error) {
    if (error instanceof NotRunning || error instanceof Unreachable) return false;
    if (error instanceof Unreadable && error.message.startsWith('refused')) return false;

    // Repeating it through adb could tap twice.
    throw new AdbError(
      `The action may not have completed, check the screen before retrying: ${error instanceof Error ? error.message : error}`,
      ['act', action]
    );
  }

  if (graceMs > 0) settledAt = Date.now();
  return true;
}

/**
 * Call before looking at the screen without reading its elements. An action
 * returns before a slow screen opens; a read does not, because the app only
 * answers it once it has handled the input.
 */
export async function waitForLastAction(options: AdbOptions = {}): Promise<void> {
  if (settledAt > readAt) await dumpFromServer(options);
}

/**
 * Read the screen through the resident server, starting it when needed.
 * Returns null when it is turned off or cannot run on this device, which is
 * the caller's cue to use `uiautomator dump`.
 */
export async function dumpFromServer(options: AdbOptions = {}): Promise<string | null> {
  const serial = serverDevice(options);
  if (!serial) return null;

  const command = `dump ${QUIET_MS} ${MAX_WAIT_MS}`;
  readAt = Date.now();

  try {
    try {
      return await request(serial, command);
    } catch (error) {
      if (!(error instanceof NotRunning)) throw error;
      return await start(serial, command);
    }
  } catch (error) {
    if (!(error instanceof Unreadable)) {
      console.error(
        `Resident UI server unavailable on ${serial}, using the slower "uiautomator dump" (ADB_UI_SERVER=off skips the attempt): ${error instanceof Error ? error.message : error}`
      );
      retryAt.set(serial, Date.now() + RETRY_AFTER_MS);
    }
    // `uiautomator` cannot connect while the server holds the slot.
    stopUiServer({ device: serial });
    return null;
  }
}
