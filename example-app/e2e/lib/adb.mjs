// Thin wrappers over the `adb` command line.
//
// The functions this module exports by name select the device the way plain adb does: ANDROID_SERIAL,
// or the only device connected - on every single command. That is what android-baseline.mjs uses.
//
// A run that CHANGES the device must not leave that choice to each command: when the only device
// goes away in the middle of a run and another one is connected, plain adb talks to the other one
// from then on - and what the run puts back, it puts back on a device it never changed.
// pinDevice() makes the choice once, and returns the same functions bound to that one device: each
// of their commands names it (`adb -s <serial> …`). android-camerax.mjs uses that.
//
// A serial is not a device, though. When an emulator is stopped and another one is started on the
// same port, the new one answers under the old serial: every `adb -s emulator-5554 …` reaches it.
// So a pinned device is pinned to one INSTANCE as well - one boot of one device, told by its boot
// id - and from the moment that id is known one guard stands in front of every command:
//
//   - what runs on the device (shell, exec-out, logcat) carries the check with it, in the same
//     shell: `[ "$(cat …/boot_id)" = "<pinned>" ] && echo cph-target-ok || { …; exit 97; }; <command>`.
//     The command runs only on the pinned instance, and its answer is taken only when it starts
//     with that mark. Reads are no exception: nothing a run goes by ever comes from another instance;
//   - what adb does on the host or through the emulator's console (forward, emu, get-serialno)
//     cannot carry the check, so one such check is made right before it;
//   - an instance that does not answer, answers with another boot id, or does not say which boot
//     it is, is LOST: the command throws a TargetLostError - tryShell() and the other places that
//     swallow a failure do not swallow that one - and every later command of the run throws it
//     again without asking anything of whatever answers now. Nothing falls back, nothing retries.
//
// What puts the device back at the end of a run (lib/cleanup.mjs and its entries) asks afresh,
// with assertStillTarget(), and writes only inside restoring(): on the instance that is positively
// the one the run changed, or not at all.
import { execFileSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import { homedir } from 'node:os';
import { join } from 'node:path';

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

function adbPath() {
  const sdk = process.env.ANDROID_HOME ?? process.env.ANDROID_SDK_ROOT ?? join(homedir(), 'Library/Android/sdk');
  const candidate = join(sdk, 'platform-tools', 'adb');
  return existsSync(candidate) ? candidate : 'adb';
}

const ADB = adbPath();

/** Runs adb and returns stdout as a Buffer. Throws with stderr when adb exits non-zero. */
function execAdb(args, { timeoutMs = 60_000 } = {}) {
  return execFileSync(ADB, args, { maxBuffer: 256 * 1024 * 1024, timeout: timeoutMs, stdio: ['ignore', 'pipe', 'pipe'] });
}

/** What adb said when a command failed, in one line. */
const failureText = (error) => {
  const said = String(error?.stderr ?? '').trim();
  if (said !== '') {
    return said.split('\n').filter(Boolean).slice(-1)[0];
  }
  // Nothing was said. Not the message of the failed process: that is the whole command line.
  if (error?.code === 'ETIMEDOUT') {
    return 'adb did not answer in time';
  }
  if (typeof error?.status === 'number') {
    return `adb ended with exit code ${error.status} and said nothing`;
  }
  return String(error?.message ?? error).trim().split('\n').filter(Boolean).slice(-1)[0] ?? 'adb failed';
};

/**
 * The instance a run was pinned to is gone, was replaced by another one under the same serial, or
 * cannot be identified. Fatal for the run: nothing more is asked of whatever answers now.
 */
export class TargetLostError extends Error {
  constructor(message) {
    super(message);
    this.name = 'TargetLostError';
    this.code = 'CPH_TARGET_LOST';
  }
}

export const isTargetLost = (error) => error instanceof TargetLostError || error?.code === 'CPH_TARGET_LOST';

/** The first line of the answer of a guarded command that ran on the pinned instance. */
export const TARGET_OK = 'cph-target-ok';
/** The first line of the answer of another instance, followed by its boot id: the command did not run. */
export const NOT_TARGET = 'cph-not-target';
const BOOT_ID_FILE = '/proc/sys/kernel/random/boot_id';
const BOOT_ID = /^[0-9a-f-]{8,}$/i;

/**
 * A command for the device's shell with the check of the instance in front of it. One shell runs
 * both, so there is no moment between the check and the command in which another device could
 * take the place of the one that was checked.
 *
 * @param {string} bootId the boot id of the pinned instance
 * @param {string} command what to run there
 * @param {{ bootIdFile?: string }} [options] where the shell reads its boot id; for tests
 */
export function guardedCommand(bootId, command, { bootIdFile = BOOT_ID_FILE } = {}) {
  if (!BOOT_ID.test(String(bootId ?? ''))) {
    throw new Error(`adb: ${JSON.stringify(bootId)} is no boot id; a command cannot be guarded with it`);
  }
  const now = `$(cat ${bootIdFile} 2>/dev/null)`;
  return `[ "${now}" = "${bootId}" ] && echo ${TARGET_OK} || { echo "${NOT_TARGET} ${now}"; exit 97; }; ${command}`;
}

/**
 * Reads the answer of a guarded command.
 *
 * @param {Buffer} out what adb printed
 * @returns {{ from: 'target', rest: Buffer } | { from: 'other', bootId: string } | { from: 'nobody' }}
 *   `rest` is the command's own output, untouched (it may be a picture)
 */
export function readGuardedAnswer(out) {
  const bytes = Buffer.isBuffer(out) ? out : Buffer.from(String(out ?? ''));
  const end = bytes.indexOf(0x0a);
  const first = (end < 0 ? bytes : bytes.subarray(0, end)).toString('latin1').replace(/\r$/, '');
  if (first === TARGET_OK) {
    return { from: 'target', rest: end < 0 ? Buffer.alloc(0) : bytes.subarray(end + 1) };
  }
  if (first === NOT_TARGET || first.startsWith(`${NOT_TARGET} `)) {
    return { from: 'other', bootId: first.slice(NOT_TARGET.length).trim() };
  }
  return { from: 'nobody' };
}

/** An argument of a command line for the device's shell. */
const quoted = (argument) => (/^[A-Za-z0-9_.,:/=@+-]+$/.test(argument) ? argument : `'${String(argument).replaceAll("'", `'\\''`)}'`);

/**
 * The wrappers, over one way of running adb. `raw(args, options)` returns stdout as a Buffer and
 * throws when adb exits non-zero. `noteTry` is told how each tryShell() went: null, or the error.
 */
function wrappers(raw, noteTry = () => {}) {
  const adb = (args, options) => raw(args, options).toString('utf8').trim();
  const shell = (command, options) => adb(['shell', command], options);
  const tryShell = (command) => {
    try {
      const answer = shell(command);
      noteTry(null);
      return answer;
    } catch (error) {
      if (isTargetLost(error)) {
        // Not a command that failed: the device it was meant for is not there. Never "no answer".
        throw error;
      }
      noteTry(error);
      return '';
    }
  };

  function deviceInfo() {
    const size = shell('wm size').match(/(\d+)x(\d+)/);
    const density = shell('wm density').match(/(\d+)/);
    return {
      serial: adb(['get-serialno']),
      sdk: Number(shell('getprop ro.build.version.sdk')),
      release: shell('getprop ro.build.version.release'),
      model: shell('getprop ro.product.model'),
      abi: shell('getprop ro.product.cpu.abi'),
      pageSize: Number(tryShell('getconf PAGE_SIZE')) || null,
      widthPx: size ? Number(size[1]) : null,
      heightPx: size ? Number(size[2]) : null,
      densityDpi: density ? Number(density[1]) : null,
      webView: tryShell('dumpsys webviewupdate | grep -m1 "Current WebView package"').replace(/^\s+/, ''),
    };
  }

  const screenshot = () => raw(['exec-out', 'screencap', '-p']);

  /** Reads a file from the app's private storage; works because the example app is debuggable. */
  const readAppFile = (appId, path) => raw(['exec-out', 'run-as', appId, 'cat', path]);

  const isAppRunning = (appId) => tryShell(`pidof ${appId}`) !== '';

  const launch = (appId, activity = '.MainActivity') => {
    shell(`am start -n ${appId}/${activity}`);
  };

  /**
   * Forwards a local TCP port to the debuggable WebView of `appId` and returns the socket name.
   * The socket appears a moment after the WebView is created, so this polls for it.
   */
  async function forwardWebView(appId, port, { timeoutMs = 30_000 } = {}) {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      const pid = tryShell(`pidof ${appId}`).split(/\s+/)[0];
      if (pid) {
        const sockets = tryShell('cat /proc/net/unix');
        const name = `webview_devtools_remote_${pid}`;
        if (sockets.includes(name)) {
          adb(['forward', `tcp:${port}`, `localabstract:${name}`]);
          return name;
        }
      }
      await sleep(300);
    }
    throw new Error(`adb: no debuggable WebView found for ${appId} — is the app a debug build and running?`);
  }

  function removeForward(port) {
    try {
      adb(['forward', '--remove', `tcp:${port}`]);
    } catch (error) {
      if (isTargetLost(error)) {
        throw error;
      }
      // Nothing was forwarded.
    }
  }

  /** Finds a button in the current window by its visible text and taps its centre. */
  function tapByText(pattern) {
    shell('uiautomator dump /sdcard/cph-window.xml');
    const xml = shell('cat /sdcard/cph-window.xml');
    for (const node of xml.split('<node ').slice(1)) {
      const text = node.match(/text="([^"]*)"/)?.[1] ?? '';
      const bounds = node.match(/bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/);
      if (bounds && pattern.test(text)) {
        const x = Math.round((Number(bounds[1]) + Number(bounds[3])) / 2);
        const y = Math.round((Number(bounds[2]) + Number(bounds[4])) / 2);
        shell(`input tap ${x} ${y}`);
        return text;
      }
    }
    return null;
  }

  return { adbRaw: raw, adb, shell, tryShell, deviceInfo, screenshot, readAppFile, isAppRunning, launch, forwardWebView, removeForward, tapByText, sleep };
}

// The device of every command is adb's own choice: no serial is ever added to the arguments.
const plain = wrappers(execAdb);

export const { adbRaw, adb, shell, tryShell, deviceInfo, screenshot, readAppFile, isAppRunning, launch, forwardWebView, removeForward, tapByText } = plain;

/**
 * Reads what `adb devices` printed.
 *
 * @returns {Array<{ serial: string, state: string }>} every device adb lists, whatever its state
 */
export function parseDevices(text) {
  const devices = [];
  for (const line of String(text ?? '').split('\n')) {
    // "<serial><tab><state>": the header and the lines about the adb server have no tab.
    const entry = /^(\S+)\t(\S+)\s*$/.exec(line);
    if (entry) {
      devices.push({ serial: entry[1], state: entry[2] });
    }
  }
  return devices;
}

const listed = (devices) => (devices.length === 0 ? 'adb lists no device' : `adb lists ${devices.map((device) => `${device.serial} (${device.state})`).join(', ')}`);

/**
 * Chooses the one device of a run - the serial that was asked for (ANDROID_SERIAL), or the only
 * device adb lists - and returns the wrappers bound to it: every command they run is
 * `adb -s <serial> …`, with or without ANDROID_SERIAL, from the first to the last.
 *
 * Nothing is written to any device here. The choice is refused, with an error that says what adb
 * lists, when the serial that was asked for is not connected and ready, when nothing is connected,
 * and when more than one device is listed and none was named - plain adb would not choose then either.
 *
 * @param {object} [options]
 * @param {string} [options.serial] the device asked for; default ANDROID_SERIAL
 * @param {(args: string[], options?: object) => Buffer} [options.raw] runs adb; for tests
 * @returns the wrappers of this module, and: `serial`; `whyNoAnswer()` - what adb said when the
 *   last tryShell() failed, null when it was answered; `identity()` - what tells this device from
 *   another one that answers under the same serial later (its boot id, read once and kept), null
 *   when it cannot be read - once it is known, every command is guarded with it (see the top of
 *   this file); `lost()`, `verifyInstance()`, `timed()` for the run; `assertStillTarget()` and
 *   `restoring()` for what puts the device back
 */
export function pinDevice({ serial = process.env.ANDROID_SERIAL, raw = execAdb } = {}) {
  const devices = parseDevices(raw(['devices']).toString('utf8'));
  const asked = String(serial ?? '').trim();
  let chosen;
  if (asked !== '') {
    chosen = devices.find((device) => device.serial === asked);
    if (!chosen) {
      throw new Error(`adb: the device ${asked} that was asked for (ANDROID_SERIAL) is not connected; ${listed(devices)}`);
    }
  } else if (devices.length === 1) {
    chosen = devices[0];
  } else if (devices.length === 0) {
    throw new Error('adb: no device is connected');
  } else {
    throw new Error(`adb: more than one device is connected and none was named; ${listed(devices)}. Name the emulator to use with ANDROID_SERIAL`);
  }
  if (chosen.state !== 'device') {
    throw new Error(`adb: the device ${chosen.serial} is "${chosen.state}", not ready; ${listed(devices)}`);
  }

  const target = chosen.serial;
  const named = (args, options) => raw(['-s', target, ...args], options);
  let lastFailure = null;
  // The boot id the run is pinned to: undefined "not asked yet", null "asked and not answered".
  let pinnedIdentity;
  // Set when the pinned instance was found gone, replaced or without a name; never cleared.
  let lost = null;
  // Above zero while what puts the device back runs (restoring()): it asks afresh.
  let restoring = 0;
  // Above zero while a timed series of console commands runs under one check (timed()).
  let timedSeries = 0;

  const gone = (why) => new TargetLostError(`the device ${target} this run was pinned to does not answer any more (${why}); no other device is used in its place`);
  const another = (bootId) =>
    bootId === ''
      ? new TargetLostError(`the device that answers as ${target} does not say which boot of which device it is (its boot id cannot be read), so it cannot be told from the one this run was pinned to; nothing is written to it`)
      : new TargetLostError(`the device that answers as ${target} is not the one this run was pinned to (its boot id is ${bootId}, it was ${pinnedIdentity}); nothing is written to it`);

  /** One command on the device, with the check of the instance in the same shell. */
  const guarded = (kind, command, options) => {
    let out;
    let failure = null;
    try {
      out = named([kind, guardedCommand(pinnedIdentity, command)], options);
    } catch (error) {
      failure = error;
      out = error?.stdout ?? '';
    }
    const answer = readGuardedAnswer(out);
    if (answer.from === 'target') {
      if (failure) {
        // The command itself failed, on the right device: an ordinary failure.
        throw failure;
      }
      return answer.rest;
    }
    const why = answer.from === 'other' ? another(answer.bootId) : gone(`adb -s ${target}: ${failure ? failureText(failure) : 'the answer does not say which device it came from'}`);
    lost ??= why;
    throw why;
  };

  /** The one way to adb of a pinned run: the guard described at the top of this file. */
  const run = (args, options) => {
    if (typeof pinnedIdentity !== 'string') {
      // Not pinned to an instance yet: the reads that establish what the device is (lib/target.mjs).
      return named(args, options);
    }
    if (lost && restoring === 0) {
      throw lost;
    }
    const [kind, ...rest] = args;
    if (kind === 'shell' || kind === 'exec-out') {
      return guarded(kind, rest.join(' '), options);
    }
    if (kind === 'logcat') {
      // `adb logcat` is `logcat` in the device's shell; run there, it can carry the check.
      return guarded('exec-out', ['logcat', ...rest].map(quoted).join(' '), options);
    }
    // forward, emu, get-serialno: adb acts on the host or through the emulator's console.
    if (timedSeries === 0) {
      guarded('shell', ':');
    }
    return named(args, options);
  };

  const device = wrappers(run, (error) => void (lastFailure = error === null ? null : `adb -s ${target}: ${failureText(error)}`));
  const readIdentity = () => {
    let bootId = '';
    try {
      bootId = named(['shell', `cat ${BOOT_ID_FILE}`]).toString('utf8').trim();
      lastFailure = null;
    } catch (error) {
      lastFailure = `adb -s ${target}: ${failureText(error)}`;
    }
    return BOOT_ID.test(bootId) ? bootId : null;
  };
  // Read when it is first asked for - by lib/target.mjs, after the device was verified and before
  // anything is written to it - and kept. From then on every command is guarded with it.
  const identity = () => {
    if (pinnedIdentity === undefined) {
      pinnedIdentity = readIdentity();
    }
    return pinnedIdentity;
  };
  return {
    ...device,
    serial: target,
    whyNoAnswer: () => lastFailure,
    identity,
    /** The error the run was stopped with when its instance was lost; null while it is there. */
    lost: () => lost,
    /**
     * For the run, before something that goes to whatever answers as the serial without passing
     * adb - the page behind a forwarded port: throws a TargetLostError unless the pinned instance
     * answers now (or was lost before).
     */
    verifyInstance() {
      identity();
      if (typeof pinnedIdentity !== 'string') {
        throw new TargetLostError(`the device ${target} was never identified (its boot id could not be read${lastFailure ? `: ${lastFailure}` : ''}); nothing is asked of it`);
      }
      if (lost) {
        throw lost;
      }
      guarded('shell', ':');
    },
    /**
     * A timed series of console commands (the events of a two-finger gesture): the instance is
     * checked once before the series and once after it, not before every event - a check between
     * two events would stretch the gesture it is part of.
     */
    async timed(series) {
      this.verifyInstance();
      timedSeries += 1;
      try {
        return await series();
      } finally {
        timedSeries -= 1;
        this.verifyInstance();
      }
    },
    /**
     * For whoever is about to write to the device what it read from it earlier: the device that
     * answers under the serial NOW has to be the one the run chose - asked afresh, whatever was
     * found before. Throws when it does not answer (it is gone - and no other device is asked
     * instead), and when it answers with another boot id (another device, or the same one started
     * again: what was read before says nothing about it).
     */
    assertStillTarget() {
      const pinned = identity();
      if (typeof pinned !== 'string') {
        // Never identified: all that can be said is whether something answers.
        if (readIdentity() === null) {
          throw gone(lastFailure ?? 'its boot id cannot be read');
        }
        return;
      }
      restoring += 1;
      try {
        guarded('shell', ':');
      } finally {
        restoring -= 1;
      }
    },
    /**
     * Runs what puts the device back. Its commands are guarded like every other - each write runs
     * only on the pinned instance - and are not turned away because the run lost its instance
     * earlier: when the instance is there again, what the run changed about it is put back; when
     * it is not, each command throws and nothing is written anywhere.
     */
    restoring(act) {
      restoring += 1;
      try {
        return act();
      } finally {
        restoring -= 1;
      }
    },
  };
}

export { sleep };
