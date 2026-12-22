// Rebuilds android/ui-server.jar from UiServer.java. The jar is committed, so
// only someone changing the Java file needs a JDK (11 to 19) and the Android SDK.
import { execFileSync } from 'node:child_process';
import * as fs from 'node:fs';
import * as os from 'node:os';
import * as path from 'node:path';

const here = import.meta.dirname;
const windows = process.platform === 'win32';
const sdk =
  process.env.ANDROID_HOME ||
  process.env.ANDROID_SDK_ROOT ||
  (windows
    ? path.join(process.env.LOCALAPPDATA, 'Android', 'Sdk')
    : path.join(os.homedir(), process.platform === 'darwin' ? 'Library/Android/sdk' : 'Android/Sdk'));

const newest = (folder) => {
  const names = fs.readdirSync(path.join(sdk, folder));
  names.sort((a, b) => a.localeCompare(b, 'en', { numeric: true }));
  return path.join(sdk, folder, names.at(-1));
};

const jdk = (tool) => (process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', tool) : tool);
const run = (file, args) => execFileSync(file, args, { stdio: 'inherit' });
const androidJar = path.join(newest('platforms'), 'android.jar');
const work = fs.mkdtempSync(path.join(os.tmpdir(), 'ui-server-'));

try {
  run(jdk('javac'), [
    '-source', '8', '-target', '8', '-Xlint:-options',
    '-bootclasspath', androidJar,
    '-d', work,
    path.join(here, 'UiServer.java'),
  ]);

  const classes = fs
    .readdirSync(path.join(work, 'adbagent'))
    .map((name) => path.join(work, 'adbagent', name));

  run(jdk('java'), [
    '-cp', path.join(newest('build-tools'), 'lib', 'd8.jar'),
    'com.android.tools.r8.D8',
    '--release', '--min-api', '21', '--lib', androidJar,
    '--output', path.join(here, 'ui-server.jar'),
    ...classes,
  ]);
} finally {
  fs.rmSync(work, { recursive: true, force: true });
}
