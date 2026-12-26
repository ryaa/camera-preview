// A simulated `adb`, as an executable: the tests put it where lib/adb.mjs looks for the real one
// (ANDROID_HOME/platform-tools/adb), so that the wrappers run it exactly as they run adb - the
// same arguments, the same exit codes - and no test ever reaches a real device.
//
// The devices live in a JSON file (FAKE_ADB_STATE): which are attached, and for each its
// properties, its camera app-op, its settings. Which device a command goes to is decided the way
// adb decides it: `-s <serial>`, else ANDROID_SERIAL, else the only one attached; with none or
// several attached and no serial the command fails. Every invocation is recorded with the serial it
// named (or did not) and the device it reached, and every shell command with the device that got
// it - which is what the tests read: did anything reach a device the run never chose?
//
// Scripted faults, per device: `unreadable` (commands that fail, like a transport error), `deaf`
// (commands that are accepted and not acted on), `deafOnce` (the same, the first time only); and
// for the whole rig `swaps`: after a shell command that matches (the `nth` time, default the
// first), devices are detached and attached - and, with `replace`, the device that answers under a
// serial is exchanged for another INSTANCE (`spares`: another boot id, its own settings), at once
// or after the serial has been gone for `absentFor` further adb commands. The instance that was
// replaced is kept (`replaced`), so that a test can read what reached which.
//
// A command that carries the check of the instance (fixtures/instance-guard.mjs) is run only by
// the instance it asks for. Another instance answers with the refusal and records the command
// under `refused`, not under `commands`: it was sent, and it did nothing.
//
// A device with a `screen` has a picture: `screencap` answers with a PNG of a one-colour page
// under a status bar, and of the preview rectangle the simulated app says it shows
// (fixtures/fake-app.mjs). A device has a log: `log -t` writes to it, `logcat` prints it together
// with what the simulated app logged, and the end of a two-finger gesture adds what `pinches`
// scripts for it.
import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';

import { encodePng } from '../../lib/png.mjs';
import { admit } from './instance-guard.mjs';

const stateFile = process.env.FAKE_ADB_STATE;
if (!stateFile) {
  process.stderr.write('fake adb: FAKE_ADB_STATE is not set\n');
  process.exit(99);
}
const state = JSON.parse(readFileSync(stateFile, 'utf8'));
const argv = process.argv.slice(2);

const starts = (list, command) => (list ?? []).some((start) => command.startsWith(start));
const here = dirname(stateFile);
const LOG_TAG = 'CameraXPreviewSession';
const MAGENTA = [255, 0, 255];
const clock = () => performance.timeOrigin + performance.now();

/** What the simulated app (fixtures/fake-app.mjs) says about itself; null when there is none. */
function simulatedApp() {
  const file = join(here, 'app-state.json');
  try {
    return existsSync(file) ? JSON.parse(readFileSync(file, 'utf8')) : null;
  } catch {
    return null;
  }
}

/** What the simulated app has logged: [{ at, text }]. */
function appLog() {
  const file = join(here, 'app-log.jsonl');
  if (!existsSync(file)) {
    return [];
  }
  return readFileSync(file, 'utf8')
    .split('\n')
    .filter(Boolean)
    .map((line) => JSON.parse(line));
}

const logged = (device, text) => void (device.logcat ??= []).push({ at: clock(), text });

/** The device log as `logcat -v time` prints it: the device's own lines and the app's, by time. */
function logcat(device) {
  const stamp = (at) => {
    const time = new Date(at);
    const two = (value) => String(value).padStart(2, '0');
    return `${two(time.getMonth() + 1)}-${two(time.getDate())} ${two(time.getHours())}:${two(time.getMinutes())}:${two(time.getSeconds())}.${String(time.getMilliseconds()).padStart(3, '0')}`;
  };
  const lines = [...(device.logcat ?? []), ...appLog()].sort((a, b) => a.at - b.at);
  return lines.map((line) => `${stamp(line.at)} D/${LOG_TAG}( ${device.pid ?? 4321}): ${line.text}\n`).join('');
}

/** Whether a session of the simulated app is running with a zoom ratio set by a pinch of its own. */
const zoomedSession = (device) => {
  const state = simulatedApp();
  return !!state?.started && (device.pinches?.sent ?? 0) > (state.pinchesAtStart ?? 0) && Number(device.zoom) > 1;
};

/** A screenshot: a status bar, the one-colour page under it, and the preview the app has in front of the page. */
function picture(device) {
  const turned = ['1', '3'].includes(String(device.settings.user_rotation ?? '0'));
  const width = turned ? device.screen.height : device.screen.width;
  const height = turned ? device.screen.width : device.screen.height;
  const bar = device.screen.statusBar ?? 66;
  const state = simulatedApp();
  const shown = state?.started && state.preview && !state.toBack ? state.preview : null;
  const dpr = state?.dpr ?? 1;
  const rect = shown && { left: Math.round(shown.x * dpr), top: bar + Math.round(shown.y * dpr), right: Math.round((shown.x + shown.width) * dpr) - 1, bottom: bar + Math.round((shown.y + shown.height) * dpr) - 1 };
  const BAR = [32, 32, 32];
  const PREVIEW = [40, 160, 90];
  return encodePng({ width, height, at: (x, y) => (y < bar ? BAR : rect && x >= rect.left && x <= rect.right && y >= rect.top && y <= rect.bottom ? PREVIEW : MAGENTA) });
}

/** What a command that runs on the device without a shell session prints: a picture, the log. */
function execOut(device, command) {
  if (command.startsWith('logcat')) {
    return logcat(device);
  }
  if (command === 'screencap -p' && device.screen) {
    return picture(device);
  }
  return 'this is not a PNG';
}

/** One shell command on one device: { code, out, err? }. */
function shell(device, command) {
  if (starts(device.unreadable, command)) {
    return { code: 1, out: '', err: 'error: closed' };
  }
  const app = state.app;
  const prop = /^getprop (\S+)$/.exec(command);
  if (prop) {
    return { code: 0, out: `${device.props[prop[1]] ?? ''}\n` };
  }
  if (command === 'wm size') {
    return { code: 0, out: `Physical size: ${device.screen?.width ?? 1080}x${device.screen?.height ?? 1920}\n` };
  }
  if (command === 'wm density') {
    return { code: 0, out: 'Physical density: 440\n' };
  }
  if (command === 'getconf PAGE_SIZE') {
    return { code: 0, out: '4096\n' };
  }
  if (command === 'cat /proc/sys/kernel/random/boot_id') {
    return { code: 0, out: `${device.bootId}\n` };
  }
  if (command === `pidof ${app}`) {
    return device.pid ? { code: 0, out: `${device.pid}\n` } : { code: 1, out: '' };
  }
  if (command === 'cat /proc/net/unix') {
    return { code: 0, out: device.pid ? `0000000000000000: 00000002 00000000 00010000 0001 01  1234 @webview_devtools_remote_${device.pid}\n` : '' };
  }
  if (command === 'cat /sdcard/cph-window.xml') {
    return { code: 0, out: device.windowXml ?? '' };
  }
  if (command.startsWith('getevent -lp')) {
    return { code: 0, out: device.getevent ?? '' };
  }
  if (command.startsWith('dumpsys window displays')) {
    return { code: 0, out: `mRotation=${device.settings.user_rotation ?? '0'}\n` };
  }
  if (command === `appops get ${app} CAMERA`) {
    const lines = [];
    if (device.cameraUidMode !== null) {
      lines.push(`Uid mode: CAMERA: ${device.cameraUidMode}`);
    }
    if (device.packageHasCameraEntry) {
      lines.push('CAMERA: allow; time=+2m3s541ms ago; duration=+1s23ms');
    }
    return { code: 0, out: lines.length > 0 ? `${lines.join('\n')}\n` : 'No operations.\nDefault mode: allow\n' };
  }
  const get = /^settings get system (\w+)$/.exec(command);
  if (get) {
    return { code: 0, out: `${device.settings[get[1]] ?? 'null'}\n` };
  }
  // From here on the command would change the device.
  if (starts(device.deaf, command)) {
    return { code: 0, out: '' };
  }
  const once = (device.deafOnce ?? []).findIndex((start) => command.startsWith(start));
  if (once >= 0) {
    device.deafOnce.splice(once, 1);
    return { code: 0, out: '' };
  }
  if (command.startsWith(`appops set --uid ${app} CAMERA `)) {
    const mode = command.split(' ').pop();
    device.cameraUidMode = mode === 'default' ? null : mode;
    return { code: 0, out: '' };
  }
  const put = /^settings put system (\w+) (\S+)$/.exec(command);
  if (put) {
    device.settings[put[1]] = put[2];
    if (put[1] === 'user_rotation' && zoomedSession(device)) {
      // The display was turned under a zoomed preview: the session asks the camera for its ratio again.
      logged(device, `zoom restored on g1: ${device.zoom}`);
    }
    return { code: 0, out: '' };
  }
  const remove = /^settings delete system (\w+)$/.exec(command);
  if (remove) {
    delete device.settings[remove[1]];
    return { code: 0, out: 'Deleted 1 rows\n' };
  }
  if (command.startsWith(`am start -n ${app}/`)) {
    device.pid = 4321;
    if (zoomedSession(device)) {
      // Back in front with a zoomed preview: the same.
      logged(device, `zoom restored on g1: ${device.zoom}`);
    }
    return { code: 0, out: `Starting: Intent { cmp=${app}/.MainActivity }\n` };
  }
  const mark = new RegExp(`^log -t ${LOG_TAG} (.+)$`).exec(command);
  if (mark) {
    logged(device, mark[1]);
    return { code: 0, out: '' };
  }
  if (command === 'input keyevent 4') {
    device.backPresses = (device.backPresses ?? 0) + 1;
    return { code: 0, out: '' };
  }
  if (command === `am force-stop ${app}`) {
    device.pid = null;
    return { code: 0, out: '' };
  }
  return { code: 0, out: '' };
}

/** @returns {{ code: number, out?: string|Buffer, err?: string }} what this invocation ends with */
function main() {
  let args = argv.slice();
  let named = null;
  if (args[0] === '-s') {
    named = args[1];
    args = args.slice(2);
  }
  const record = { argv, named, env: process.env.ANDROID_SERIAL ?? null, target: null };
  state.log.push(record);
  const attached = state.attached.filter((serial) => state.devices[serial]);
  const stateOf = (serial) => state.devices[serial].state ?? 'device';

  if (args[0] === 'devices') {
    return { code: 0, out: `List of devices attached\n${attached.map((serial) => `${serial}\t${stateOf(serial)}\n`).join('')}\n` };
  }

  // Which device: as adb decides it.
  const asked = named ?? record.env;
  let serial;
  if (asked) {
    if ((state.absent?.[asked] ?? 0) > 0) {
      // Between two instances: the serial is not there for this command.
      state.absent[asked] -= 1;
      return { code: 1, err: `adb: device '${asked}' not found` };
    }
    if (!attached.includes(asked) || stateOf(asked) !== 'device') {
      return { code: 1, err: `adb: device '${asked}' not found` };
    }
    serial = asked;
  } else if (attached.length === 1) {
    serial = attached[0];
    if (stateOf(serial) !== 'device') {
      return { code: 1, err: `adb: device ${stateOf(serial)}` };
    }
  } else {
    return { code: 1, err: attached.length === 0 ? 'adb: no devices/emulators found' : 'adb: more than one device/emulator' };
  }
  record.target = serial;
  const device = state.devices[serial];
  record.bootId = device.bootId ?? null;
  device.commands ??= [];

  if (args[0] === 'get-serialno') {
    return { code: 0, out: `${serial}\n` };
  }
  if (args[0] === 'get-state') {
    return { code: 0, out: 'device\n' };
  }
  if (args[0] === 'emu') {
    device.commands.push(args.join(' '));
    // The second finger is lifted: the gesture is over, and the session logs what it made of it.
    if (args.includes('3:47:1') && args.includes('3:57:-1') && device.pinches) {
      for (const line of device.pinches.script?.[device.pinches.sent ?? 0] ?? []) {
        logged(device, `pinch ended on ${line}`);
        device.zoom = / zoom ratio=(\S+)/.exec(line)?.[1] ?? device.zoom;
      }
      device.pinches.sent = (device.pinches.sent ?? 0) + 1;
    }
    return { code: 0, out: 'OK\n' };
  }
  if (args[0] === 'logcat') {
    device.commands.push(args.join(' '));
    return { code: 0, out: logcat(device) };
  }
  if (args[0] !== 'shell' && args[0] !== 'exec-out') {
    // forward and whatever else: taken and recorded.
    device.commands.push(args.join(' '));
    return { code: 0, out: '' };
  }

  // What runs on the device. With the check of the instance in front of it, only the instance
  // that is asked for runs it.
  const readsItsBootId = !starts(device.unreadable, 'cat /proc/sys/kernel/random/boot_id');
  const admitted = admit(args.slice(1).join(' '), readsItsBootId ? device.bootId : null);
  if (!admitted.run) {
    (device.refused ??= []).push(admitted.command);
    return { code: admitted.code, out: admitted.out };
  }
  const command = admitted.command;
  if (args[0] === 'exec-out') {
    device.commands.push(command.startsWith('logcat') ? command : `exec-out ${command}`);
    return { code: 0, out: Buffer.concat([Buffer.from(admitted.prefix), Buffer.from(execOut(device, command))]) };
  }

  device.commands.push(command);
  // `a; b` runs both, like a shell; a pipe is answered as one command.
  let out = admitted.prefix;
  let last = { code: 0 };
  for (const part of command.includes(' | ') ? [command] : command.split(/;\s*/)) {
    last = shell(device, part);
    out += last.out ?? '';
    if (last.err) {
      break;
    }
  }
  for (const swap of state.swaps ?? []) {
    if (!swap.done && swap.on === serial && new RegExp(swap.after).test(command)) {
      swap.seen = (swap.seen ?? 0) + 1;
      if (swap.seen < (swap.nth ?? 1)) {
        continue;
      }
      swap.done = true;
      state.attached = state.attached.filter((entry) => !(swap.detach ?? []).includes(entry)).concat(swap.attach ?? []);
      for (const [target, spare] of Object.entries(swap.replace ?? {})) {
        // Another instance answers under the serial from here on; the first is kept to be read.
        ((state.replaced ??= {})[target] ??= []).push(state.devices[target]);
        state.devices[target] = state.spares[spare];
        if (swap.absentFor) {
          (state.absent ??= {})[target] = swap.absentFor;
        }
      }
    }
  }
  return { code: last.code, out, err: last.err };
}

const done = main();
writeFileSync(stateFile, JSON.stringify(state));
if (done.err) {
  process.stderr.write(`${done.err}\n`);
}
process.stdout.write(done.out ?? '', () => process.exit(done.code));
