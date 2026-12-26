// What a test needs around the simulated adb (fake-adb.mjs): a folder that looks like an Android
// SDK with that adb in it, the file its devices live in, the environment a child process is started
// with so that it finds this adb and no other, and a way to start such a child and wait for it.
import { spawn } from 'node:child_process';
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { APP, EMULATOR_PROPS, PHONE_PROPS } from './simulated-device.mjs';

const here = dirname(fileURLToPath(import.meta.url));

export const EMULATOR = 'emulator-5554';
/** Made up: no device has this serial. */
export const PHONE = 'R58M00FAKE1';

const device = (overrides) => ({
  state: 'device',
  props: { ...EMULATOR_PROPS },
  bootId: '11111111-aaaa-4bbb-8ccc-000000000001',
  cameraUidMode: 'foreground',
  packageHasCameraEntry: true,
  settings: { accelerometer_rotation: '1', user_rotation: '0' },
  pid: null,
  getevent: '',
  deaf: [],
  deafOnce: [],
  unreadable: [],
  commands: [],
  ...overrides,
});

export const emulator = (overrides = {}) => device(overrides);
/** A phone that happens to have the same app installed. */
export const phone = (overrides = {}) => device({ props: { ...PHONE_PROPS }, bootId: '22222222-aaaa-4bbb-8ccc-000000000002', cameraUidMode: 'deny', ...overrides });

/** The shell commands that change a device, and the adb commands that do. */
export const isWrite = (command) => /^(appops set|settings (put|delete)|am |input |log |pm |cmd |forward|emu |install|uninstall|push|reboot)/.test(command);

/**
 * @param {{ attached: string[], devices: Record<string, object>, swaps?: object[], spares?: Record<string, object> }} rig
 *   `spares` are the instances a swap with `replace` puts under a serial (fake-adb.mjs)
 * @returns {{ dir: string, env: (extra?: object) => object, state: () => object, update: (change: (state: object) => void) => void,
 *   device: (serial: string) => object, replaced: (serial: string) => object[], writesTo: (serial: string) => string[], remove: () => void }}
 *   `device` is the instance that answers under the serial now, `replaced` those that did before it
 */
export function fakeAdb(rig) {
  const dir = mkdtempSync(join(tmpdir(), 'cph-fake-adb-'));
  const tools = join(dir, 'sdk', 'platform-tools');
  mkdirSync(tools, { recursive: true });
  const adb = join(tools, 'adb');
  writeFileSync(adb, `#!/bin/sh\nexec "${process.execPath}" "${join(here, 'fake-adb.mjs')}" "$@"\n`);
  chmodSync(adb, 0o755);
  const stateFile = join(dir, 'devices.json');
  writeFileSync(stateFile, JSON.stringify({ app: APP, swaps: [], log: [], ...rig }));
  const state = () => JSON.parse(readFileSync(stateFile, 'utf8'));
  return {
    dir,
    /**
     * Nothing of the test's own environment is passed on: no ANDROID_SERIAL that happens to be
     * set, no PATH on which a real adb could be found, no home folder with an Android SDK in it.
     */
    env: (extra = {}) => ({
      PATH: `${tools}:${dirname(process.execPath)}:/usr/bin:/bin`,
      HOME: dir,
      TMPDIR: dir,
      ANDROID_HOME: join(dir, 'sdk'),
      ANDROID_SDK_ROOT: join(dir, 'sdk'),
      FAKE_ADB_STATE: stateFile,
      ...extra,
    }),
    state,
    update(change) {
      const next = state();
      change(next);
      writeFileSync(stateFile, JSON.stringify(next));
    },
    device: (serial) => state().devices[serial],
    replaced: (serial) => state().replaced?.[serial] ?? [],
    /** Everything that would have changed the device and was sent to it, acted on or not. */
    writesTo: (serial) => (state().devices[serial].commands ?? []).filter(isWrite),
    remove: () => rmSync(dir, { recursive: true, force: true }),
  };
}

/**
 * Starts `node <script> <args>` with the given environment and nothing else, and waits for its end.
 *
 * @param {object} options
 * @param {RegExp} [options.when] when the child's stdout matches, `then` is called once
 * @param {(child: import('node:child_process').ChildProcess) => void} [options.then] sends a
 *   signal, writes to the child's stdin, changes the devices - whatever the test is about
 * @returns {Promise<{ code: number|null, killedBy: string|null, out: string, err: string }>}
 */
export function runNode(script, args, { env, when = null, then = null, timeoutMs = 60_000 } = {}) {
  return new Promise((resolve, reject) => {
    const child = spawn(process.execPath, [script, ...args], { env, stdio: ['pipe', 'pipe', 'pipe'] });
    let out = '';
    let err = '';
    let acted = false;
    const timer = setTimeout(() => {
      child.kill('SIGKILL');
      reject(new Error(`the child did not end within ${timeoutMs} ms; stdout: ${out}; stderr: ${err}`));
    }, timeoutMs);
    child.stdout.on('data', (chunk) => {
      out += chunk;
      if (!acted && when && then && when.test(out)) {
        acted = true;
        then(child);
      }
    });
    child.stderr.on('data', (chunk) => (err += chunk));
    child.on('error', reject);
    child.on('exit', (code, killedBy) => {
      clearTimeout(timer);
      resolve({ code, killedBy, out, err });
    });
  });
}
