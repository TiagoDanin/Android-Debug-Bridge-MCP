import { AdbOptions } from './adb.js';
import { launchApp } from './app.js';
import { BatchOutcome, describeBatch, runBatch } from './batch.js';
import { ScrollDirection, clearText, inputText, pressKey, scroll, tap } from './input.js';
import { describeElement, dumpUIXml, resolveTapPoint, waitForElement } from './ui.js';
import { sleep } from '../utils/sleep.js';

export interface FlowStep {
  action: string;
  argument: string;
}

export const FLOW_SYNTAX =
  'tap <text> | type <text> | clear | key <KEY> | scroll <up|down|left|right> | wait <text> | open <package> | sleep <ms>';

const FOCUSED_INPUT = /<node[^>]* text="([^"]*)"[^>]* class="[^"]*EditText[^"]*"[^>]* focused="true"/;

const focusedText = async (options: AdbOptions): Promise<string | undefined> =>
  FOCUSED_INPUT.exec(await dumpUIXml(undefined, options))?.[1];

/**
 * Text of the focused field, once there is one: typing right after a tap can
 * beat the field to the screen. Custom fields may never report focus, so
 * running out of time returns undefined instead of failing.
 */
async function waitForFocusedInput(options: AdbOptions): Promise<string | undefined> {
  const deadline = Date.now() + 3_000;

  for (;;) {
    const text = await focusedText(options);
    if (text !== undefined || Date.now() > deadline) return text;
    await sleep(100);
  }
}

/**
 * Whether typed text went missing. Masks add punctuation and passwords show
 * dots, so a different value is accepted as long as it is not too short.
 */
export function lostText(typed: string, before: string, after: string | undefined): boolean {
  if (after === undefined) return false; // the field is gone, e.g. it submitted itself
  const plain = (value: string) => value.toLowerCase().replace(/[^\p{L}\p{N}]/gu, '');

  if (plain(typed) && plain(after).includes(plain(typed))) return false;
  return after === before || after.length < typed.length;
}

const ACTIONS: Record<string, (argument: string, timeoutMs: number, options: AdbOptions) => Promise<string>> = {
  tap: async (query, timeoutMs, options) => {
    const { matches, tree } = await waitForElement({ query }, timeoutMs, undefined, options);
    const label = describeElement(matches[0]);
    const { point, occludedBy } = resolveTapPoint(matches[0], tree.all);

    if (occludedBy) {
      throw new Error(`"${label}" is covered by "${describeElement(occludedBy)}"`);
    }

    await tap(point.x, point.y, 'pixels', options);
    return `tapped "${label}" at (${point.x}, ${point.y})${
      matches.length > 1 ? `, best of ${matches.length} matches` : ''
    }`;
  },
  type: async (text, _timeoutMs, options) => {
    const before = await waitForFocusedInput(options);
    const { unsupported } = await inputText(text, false, options);

    // A field that is still animating in has focus but drops some or all keys.
    if (before !== undefined) {
      let value = await focusedText(options);

      for (let retry = 1; retry <= 3 && lostText(text, before, value); retry += 1) {
        await sleep(200 * retry);
        if (value !== before) await clearText(undefined, options);
        await inputText(text, false, options);
        value = await focusedText(options);
      }
      if (lostText(text, before, value)) {
        throw new Error(`the focused field did not take the text, it holds "${value}"`);
      }
    }

    return unsupported.length
      ? `typed, but these characters may be wrong (ADB input is ASCII-only): ${unsupported.join(' ')}`
      : 'typed';
  },
  clear: async (_argument, _timeoutMs, options) => {
    await waitForFocusedInput(options);
    await clearText(undefined, options);
    return 'cleared the focused field';
  },
  key: async (key, _timeoutMs, options) => `pressed ${(await pressKey(key, options)).key}`,
  scroll: async (direction, _timeoutMs, options) => {
    await scroll(direction as ScrollDirection, undefined, undefined, options);
    return `scrolled ${direction}`;
  },
  wait: async (query, timeoutMs, options) => {
    const { matches, waitedMs } = await waitForElement({ query }, timeoutMs, undefined, options);
    return `"${describeElement(matches[0])}" is on screen after ${waitedMs}ms`;
  },
  open: async (packageName, _timeoutMs, options) => {
    await launchApp(packageName, undefined, options);
    return `opened ${packageName}`;
  },
  sleep: async (ms) => {
    await sleep(Number(ms));
    return `waited ${ms}ms`;
  },
};

/** One step and the `>` or line break after it. Quotes protect either inside the text. */
const STEP = /([a-z]+)(?:[ \t]+("(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'|[^\s"'>][^>\n]*?))?[ \t\r]*(?:>|\n|$)/iy;

/** Parse the whole script up front, so a typo never leaves the app halfway. */
export function parseFlow(script: string): FlowStep[] {
  const steps: FlowStep[] = [];
  let position = 0;

  for (;;) {
    while (/\s/.test(script[position] ?? '')) position += 1;
    if (position >= script.length) break;

    STEP.lastIndex = position;
    const match = STEP.exec(script);
    const action = match?.[1].toLowerCase() ?? '';

    if (!match || !Object.hasOwn(ACTIONS, action)) {
      throw new Error(
        `cannot read flow step ${steps.length + 1} at "${script.slice(position, position + 40)}". Steps are separated by ">" or line breaks: ${FLOW_SYNTAX}`
      );
    }

    const raw = match[2] ?? '';
    const argument = /^["']/.test(raw) ? raw.slice(1, -1).replace(/\\(["'\\])/g, '$1') : raw;

    if (action === 'clear' ? argument : !argument) {
      throw new Error(`flow step ${steps.length + 1}: "${action}" ${argument ? 'takes no value' : 'needs a value'}. Steps: ${FLOW_SYNTAX}`);
    }
    if (action === 'sleep' && !/^\d+$/.test(argument)) {
      throw new Error(`flow step ${steps.length + 1}: sleep expects milliseconds, got "${argument}"`);
    }
    if (action === 'scroll' && !['up', 'down', 'left', 'right'].includes(argument)) {
      throw new Error(`flow step ${steps.length + 1}: scroll expects up, down, left or right, got "${argument}"`);
    }

    steps.push({ action, argument });
    position = STEP.lastIndex;
  }

  if (steps.length === 0) throw new Error(`the flow is empty. Steps: ${FLOW_SYNTAX}`);

  return steps;
}

/**
 * Run a script of steps that find elements by text. `tap` and `wait` poll until
 * the element is there, so no fixed pause is needed between steps.
 */
export async function runFlow(
  script: string,
  timeoutMs = 10_000,
  options: AdbOptions = {}
): Promise<{ outcome: BatchOutcome; report: string }> {
  const steps = parseFlow(script);
  const outcome = await runBatch(
    steps,
    {
      describe: ({ action, argument }) => (argument ? `${action} ${argument}` : action),
      execute: async ({ action, argument }) => ({
        command: action,
        summary: await ACTIONS[action](argument, timeoutMs, options),
      }),
    },
    { delayMs: 0 }
  );

  const lines = outcome.steps.map(
    (step) =>
      `[${step.index + 1}/${steps.length}] ${step.ok ? step.summary : `${step.step}: FAILED: ${step.error?.message}`}`
  );

  return { outcome, report: [describeBatch(outcome, steps.length), ...lines].join('\n') };
}
