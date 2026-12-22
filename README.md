# Android Debug Bridge MCP

[![npm](https://img.shields.io/npm/v/android-debug-bridge-mcp)](https://www.npmjs.com/package/android-debug-bridge-mcp)

Control Android devices and emulators from an AI agent, over **MCP** or straight from the **terminal**. Walk an app by its labels in one call:

```bash
adb-agent flow 'open com.example.app > tap "Email" > type "user@example.com" > tap "Sign in" > wait "Home"'
```

Both surfaces share one engine:

| Surface | Entry point | Best for |
|---------|-------------|----------|
| MCP server | `android-debug-bridge-mcp` | Screenshots rendered inline in the conversation, step-by-step reasoning |
| CLI | `adb-agent` | Chained flows in one shell call, scripts, CI |

**Contents:** [Speed](#speed) · [Features](#features) · [Installation](#installation) · [CLI usage](#cli-usage) · [MCP usage](#mcp-usage) · [On-device helper](#on-device-helper) · [Agent skills](#agent-skills) · [Environment](#environment) · [Troubleshooting](#troubleshooting) · [Development](#development)

## Speed

Claude Sonnet 5.6 doing the same task with plain `adb` and with `adb-agent`: open Settings, enter two of its screens, check what is on each one and go back.

| | Plain `adb` | `adb-agent` |
|---|---|---|
| Time | 34 s | 16 s |
| Commands | 15 | 3 |
| Tokens | ~48,000 | ~29,000 |

Medians of 4 runs each, alternating between the two, on an Android 12L emulator (API 32). Time includes the model's own. Tokens are the session total reported by the API, mostly context read again from cache on each turn. Results vary with the model, the device and the app.

## Features

- **Taps by label**: elements are found by text, description or resource-id in the accessibility tree, so a flow survives layout changes.
- **Occlusion-aware taps**: the tree has no z-order, and an element under a bottom bar still claims those pixels. `ui tap` looks for an uncovered point inside the target and refuses when there is none.
- **Flows**: a one-line script of taps, typing and waits that needs no pauses.
- **Fast screen reads and input**: a small helper on the device replaces `uiautomator dump`, and each action returns when the screen stops changing.
- **Short MCP results**: after an action the agent gets only what changed on screen when that is much shorter than the full listing.
- **Normalized coordinates**: `0.5 0.7` means the same point on any screen size. Raw pixels still work.
- **Input**: tap, double tap, long press, swipe, scroll, type (ASCII only), clear fields, and any key by name or keycode.
- **Apps**: list, launch, stop, restart, clear data, install, uninstall, inspect versions, grant and revoke runtime permissions.
- **Screen**: screenshots, recording, rotation, wake, sleep, PIN unlock.
- **Compressed screenshots**: the full-resolution PNG goes to disk and the caller gets a downscaled copy, usually about 90% smaller.
- **Marked screenshots**: a ring where the tap landed, which Android's own touch indicator cannot show once the finger is up.
- **Emulator console**: `emu finger touch` answers a fingerprint prompt on an AVD, and `emu send` reaches the rest of the virtual hardware.
- **System**: Wi-Fi, data and airplane toggles, logcat with package and priority filters, deeplinks, broadcasts, file push and pull, settings, props, processes, memory, battery, notifications.
- **Devices**: list, TCP/IP connect, wait for boot, reboot, and targeting by serial, serial prefix, transport id or model name.
- **Test artifacts**: per-run folders with numbered screenshots.
- **Agent skills**: `SKILL.md` guides for both surfaces, also served by the CLI.

## Installation

```bash
npm install -g android-debug-bridge-mcp
```

Without installing, `npx -p android-debug-bridge-mcp adb-agent <group> <command>` runs the CLI. The MCP server needs no global install either (see [MCP usage](#mcp-usage)).

**Prerequisites:** ADB on your PATH (Android platform-tools), and a device with USB debugging enabled or a running emulator.

`sharp` is an optional dependency. When it installs, screenshots come back as JPEG or WebP; when it does not (musl, restricted CI, `--no-optional`), a built-in PNG resizer takes over and everything keeps working — only the output is a bit larger.

Verify everything at once:

```bash
adb-agent doctor
```

```
ok   adb          adb — Android Debug Bridge version 1.0.41
ok   workdir      /home/tiago/project
ok   screenshots  sharp — max width 720, format auto, quality 60
ok   devices      2 ready, targeting emulator-5554 (Pixel_7)
ok   uiautomator  24 elements on screen, read by the resident server
```

## CLI usage

```bash
adb-agent <group> <command> [arguments] [flags]
```

```bash
adb-agent device list --json
adb-agent app launch com.android.settings
adb-agent ui find "Wi-Fi"
adb-agent ui tap "Wi-Fi"
adb-agent input text "hello world" --submit
adb-agent screen shot --test login --step 001_home
adb-agent system logcat --package com.example.app --priority E --lines 50
```

| Group | Commands |
|-------|----------|
| `device` | `list`, `info`, `connect`, `disconnect`, `wait`, `reboot` |
| `ui` | `dump`, `find`, `tap`, `wait` |
| `input` | `tap`, `double-tap`, `long-press`, `swipe`, `scroll`, `text`, `key`, `keys`, `clear`, `touches` |
| `app` | `list`, `launch`, `stop`, `restart`, `clear`, `info`, `install`, `uninstall`, `grant`, `revoke`, `current` |
| `screen` | `shot`, `mark`, `record`, `rotate`, `state`, `wake`, `sleep`, `unlock` |
| `system` | `wifi`, `data`, `airplane`, `connectivity`, `logcat`, `clear-logcat`, `deeplink`, `broadcast`, `push`, `pull`, `setting`, `props`, `processes`, `memory`, `battery`, `notifications`, `shell` |
| `emu` | `finger`, `send` (emulators only) |
| `test` | `folder`, `artifacts` |
| `skills` | `list`, `get` |

`flow`, `batch` and `doctor` run on their own, with no subcommand. Every command takes `--json`, `--device` and `--quiet`; `adb-agent <group> --help` shows the exact usage.

### Flows

`flow` is the short form for walking an app: one script of steps that find elements by label. `tap` and `wait` poll until the element is on screen, and `type` waits for a focused field and checks that the text went in, so there are no pauses to tune. It prints a line per step and the final screen, and exits non-zero at the first step that fails.

```bash
adb-agent flow 'open com.example.app > tap "Email" > type "user@example.com" > tap "Sign in" > wait "Home"'
```

| Step | What it does |
|------|--------------|
| `open <package>` | Launch an app |
| `tap <text>` | Wait for the element, then tap it |
| `wait <text>` | Wait for the element |
| `type <text>` | Type into the focused field |
| `clear` | Empty the focused field |
| `key <KEY>` | Send a key, such as `BACK` or `ENTER` |
| `scroll <up\|down\|left\|right>` | Scroll the screen |
| `sleep <ms>` | Fixed pause |

Separate steps with `>` or line breaks, and quote text that contains `>`. `--timeout <ms>` sets how long each `tap` or `wait` looks for its element (default 10000).

### Chaining

Every command exits non-zero on failure, so shell chaining just works:

```bash
adb-agent app restart com.example.app \
  && adb-agent ui wait "Email" --timeout 15000 \
  && adb-agent ui tap "Email" \
  && adb-agent input text "user@example.com"
```

`batch` runs any commands in one process, with one report. Use it when a sequence needs more than a flow can do, such as screenshots:

```bash
adb-agent batch \
  "app restart com.example.app" \
  "ui wait Email --timeout 15000" \
  "ui tap Email" \
  "input text user@example.com" \
  "ui tap Continue" \
  "ui wait Home" \
  "screen shot --test login --step 002_submitted" \
  --json
```

Steps stop at the first failure unless you pass `--continue-on-error`, and can come from a file (`--file steps.txt`) or stdin (`batch -`). For content that loads over the network, `ui wait <text>` is safer than a `wait <ms>` step.

### Several devices at once

With one device connected nothing changes. With more than one, every command
needs to know which one it means — otherwise adb answers `more than one
device/emulator` and stops there. Point at it with `--device`, which accepts
anything that identifies the device:

```bash
adb-agent device list
#   emulator-5554  device  Pixel_7    [emulator]
#   R58M12ABCDE    device  SM_A525M

adb-agent --device pixel screen shot          # by model
adb-agent --device R58M app launch com.example.app   # by serial prefix
adb-agent --device emulator-5554 ui tap "Wi-Fi"      # by full serial
```

`ADB_SERIAL` (or `ANDROID_SERIAL`) sets the default for a whole session, and
`device list` marks the device the other commands will use with a `*`. The list
is cached for a few seconds, so the extra lookup costs nothing in a batch —
`--refresh` forces a new one.

### Screenshots

`screen shot` writes the full-resolution PNG to disk and reports a compressed copy (`--base64` prints it):

```bash
adb-agent screen shot --test login --step 001_home
# /work/login/001_home_step.png (1487233 bytes, 1080x2400)
# returned 41902 bytes image/jpeg 720x1600 — 97% smaller than the 1487233 byte PNG (sharp)
```

`--max-width`, `--quality` and `--format auto|jpeg|webp|png|none` override the
defaults per call, `--no-compress` returns the original bytes, and
`--save-compressed` also writes the small copy next to the PNG.

### Marking where a tap landed

Android draws its touch indicator only while the finger is down, so a
screenshot taken after the action never contains it. When the tap may open
another screen, take the screenshot first and mark it afterwards:

```bash
adb-agent screen shot --out step.png
adb-agent ui tap "Sign in"
adb-agent screen mark step.png                # rewrites step.png with a ring on the tap
adb-agent screen mark step.png --out tap.png  # or writes the marked copy elsewhere
```

When the tap stays on the same screen, `--mark-tap` does it in one step:

```bash
adb-agent input tap 0.5 0.35
adb-agent screen shot --out step.png --mark-tap
```

`--mark-tap` always draws the newest gesture, so after a tap that navigated the
ring would land on the new screen, at a point nobody touched. With any marker
flag the PNG on disk is marked too, not only the returned image.

`--mark-last <n>` (`--last <n>` in `screen mark`) circles the last N gestures,
numbered in order, and `--mark <x,y>` (repeatable) circles any point. Swipes and
scrolls get an arrow along the gesture. The gesture history is shared between
commands, so the tap and the screenshot do not have to run in the same process.

For a recording, turn on the device's live indicator instead:

```bash
adb-agent input touches on      # --pointer also enables the crosshair overlay
adb-agent screen record 10 --out flow.mp4
adb-agent input touches off
```

### Emulator console

```bash
adb-agent emu finger touch 1                 # answer a fingerprint prompt
adb-agent emu finger remove
adb-agent emu send geo fix -46.63 -23.55     # any other console command
```

The finger id must already be enrolled on the AVD (Settings → Security), and
the whole group refuses to run against a physical device, which has no console.

### JSON contract

```json
{"ok":true,"command":"ui.tap","summary":"tapped \"Sign in\" at (540, 1284)","data":{…}}
{"ok":false,"command":"ui.tap","error":{"message":"no element matches \"Sign in\"","name":"Error"}}
```

One line, always the same shape — pipe it straight into `jq`:

```bash
adb-agent ui dump --json | jq -r '.data.elements[] | select(.clickable) | .label'
```

## MCP usage

### Claude Code

```bash
claude mcp add --scope project android-debug-bridge -- npx -y android-debug-bridge-mcp
```

This writes `.mcp.json` in the project. Use `--scope user` to have it in every project.

### Claude Desktop and Cursor

Add the server to the client's config file:

```json
{
  "mcpServers": {
    "android-debug-bridge": {
      "command": "npx",
      "args": ["-y", "android-debug-bridge-mcp"]
    }
  }
}
```

| Client | File |
|--------|------|
| Claude Desktop, Windows | `%APPDATA%\Claude\claude_desktop_config.json` |
| Claude Desktop, macOS | `~/Library/Application Support/Claude/claude_desktop_config.json` |
| Claude Desktop, Linux | `~/.config/Claude/claude_desktop_config.json` |
| Cursor | `~/.cursor/mcp.json`, or `.cursor/mcp.json` in the project |

To set one of the [environment variables](#environment), add an `env` object next to `args`, such as `"env": { "ADB_SERIAL": "emulator-5554" }`.

### Tools

There are 65 tools, covering devices, UI, input, apps, screen, system, the emulator console, sequences and artifacts. Every device-facing tool takes an optional `device` (serial, prefix, transport id or model); `list_devices` shows what is connected and which one is the default target.

Input tools append the new screen to their result, so the agent needs no second call. When the changes since the last snapshot take less than half the size of the full listing, only they are sent. `ADB_AUTO_UI=full` always sends the listing and `false` sends nothing.

`run_flow` runs a flow script (see [Flows](#flows)) and `run_batch` a list of tool calls. Both report the resulting screen once, at the end.

`capture_screenshot` returns the compressed image and accepts `max_width`, `quality`, `format` and `save_compressed` when a call needs more (or less) detail than the defaults. It also draws markers: `mark_last_touch` circles the gesture just sent, `mark_last_count` the last N, and `markers` any point you name. `mark_screenshot` draws the tap on a screenshot taken before it (see [Marking where a tap landed](#marking-where-a-tap-landed)).

`emu_finger_touch`, `emu_finger_remove` and `emu_console` drive the emulator console; `set_touch_feedback` toggles the device's own touch indicator for recordings.

See [`skills/adb-mcp/SKILL.md`](./skills/adb-mcp/SKILL.md) for the full list and the recommended flow.

## On-device helper

`uiautomator dump` takes about two seconds per call. The first screen read instead starts a small helper on the device (`android/ui-server.jar`, run with `app_process`, nothing is installed) that answers the next ones in a fraction of a second. It only accepts connections from adb and exits after two minutes without use.

While the helper is up, taps, gestures, keys and text go through it too, and return once the screen has reacted and stopped changing instead of after a fixed pause. A screenshot right after an action waits for the app to handle it first, so it shows the resulting screen.

Android allows one UI automation client at a time. While the helper is alive, Appium, Maestro or an instrumented test that needs that slot can fail to start: set `ADB_UI_SERVER=off` when mixing them. If the helper cannot run on a device, reads fall back to `uiautomator dump` and input to `adb shell input`. `adb-agent doctor` says how the screen is being read.

To go faster:

- Send known steps in one `flow` (`run_flow`) or `batch` (`run_batch`) instead of one call per step.
- Turn off animations with `adb-agent system setting put global window_animation_scale 0`, and the same for `transition_animation_scale` and `animator_duration_scale`. The change stays on the device until you set them back to `1`.

## Agent skills

Two `SKILL.md` guides ship with the package:

```bash
cp -r node_modules/android-debug-bridge-mcp/skills/adb-cli .claude/skills/
cp -r node_modules/android-debug-bridge-mcp/skills/adb-mcp .claude/skills/
```

The CLI also prints them, so an agent that has the CLI but not the skill installed can read them without hunting for the path:

```bash
adb-agent skills list
adb-agent skills get adb-cli
```

See [`skills/README.md`](./skills/README.md) for details.

## Environment

| Variable | Effect |
|----------|--------|
| `ADB_PATH` | Path to the adb binary (default: `adb` from PATH) |
| `ADB_SERIAL` | Default device — serial, prefix or model (also honours `ANDROID_SERIAL`) |
| `ADB_DEVICE_CACHE_MS` | How long the device list is cached, in ms (default 3000, `0` disables) |
| `ADB_SETTLE_MS` | Fixed delay after UI-mutating actions in ms. By default taps, gestures and keys wait until the screen stops changing, and 300 ms applies when the resident helper is not running |
| `ADB_BATCH_DELAY_MS` | Pause after each batch action in ms (default 300, skipped after actions that already waited for the screen; `--delay` overrides) |
| `ADB_ARTIFACT_DIR` | Where screenshots and recordings are written (default cwd) |
| `ADB_FALLBACK_CWD` | Directory to move to when the working directory is unusable |
| `ADB_SCREENSHOT_MAX_WIDTH` | Width of the returned screenshot (default 720, `0` keeps the original) |
| `ADB_SCREENSHOT_QUALITY` | Lossy quality 1..100 for jpeg/webp (default 60) |
| `ADB_SCREENSHOT_FORMAT` | `auto`, `jpeg`, `webp`, `png` or `none` (default `auto`) |
| `ADB_MARKER_COLOR` | Colour of the screenshot markers as hex (default `#ff2d55`) |
| `ADB_TOUCH_HISTORY` | Set to `off` to keep the gesture history in memory only |
| `ADB_TOUCH_HISTORY_FILE` | Where the gesture history is stored (default: temp folder) |
| `ADB_AUTO_UI` | `false` stops MCP input tools appending the new screen, `full` always sends all of it instead of the changes |
| `ADB_UI_SERVER` | Set to `off` to read the screen with `uiautomator dump` instead of the resident helper |
| `ADB_SKILLS_DIR` | Override the folder holding the `SKILL.md` files |

## Troubleshooting

**`more than one device/emulator`** — two or more devices are connected and the
command did not say which one. Run `adb-agent device list` (or the
`list_devices` tool) and pass `--device` / the `device` parameter, or export
`ADB_SERIAL`. The error message already lists the candidates.

**`ENOENT: no such file or directory, uv_cwd`** — the directory the process was
started in no longer resolves. It happens under WSL when a Windows path drops
out of `/mnt`, and whenever a client spawns the server from a folder that is
later deleted. Both entry points detect it at startup and move to
`ADB_ARTIFACT_DIR`, `ADB_FALLBACK_CWD`, `$HOME` or the temp directory, warning
on stderr and carrying on. Set `ADB_ARTIFACT_DIR` to an absolute path to decide
where artifacts land instead of leaving it to the fallback.

**Screenshots come back as PNG instead of JPEG** — `sharp` is not installed
(check `adb-agent doctor`). Install it with `npm install sharp`, or keep the
built-in resizer and lower `ADB_SCREENSHOT_MAX_WIDTH` if the payload is still
too big.

**Appium, Maestro or an instrumented test cannot connect** — the helper that
reads the screen is holding the device's only UI automation slot. Wait two
minutes without using this tool, or set `ADB_UI_SERVER=off`.

**Accented or non-Latin text is not typed** — `adb shell input text` only sends
ASCII, so the command warns about those characters or fails.

**`adb executable not found`** — set `ADB_PATH` to the binary, which is the
usual fix under WSL when platform-tools live on the Windows side
(`ADB_PATH=/mnt/c/Android/platform-tools/adb.exe`).

## Development

```bash
yarn install
yarn build       # compile to dist/
yarn dev         # watch mode
yarn start       # run the MCP server
yarn cli -- doctor
yarn test        # unit tests, no device needed
yarn build:ui-server  # rebuild android/ui-server.jar (JDK 11 to 19 and the Android SDK)
```

## License

MIT
