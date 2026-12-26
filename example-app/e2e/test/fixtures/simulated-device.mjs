// A device that exists only as data, for the tests of what a run changes about a device and puts
// back: the properties that say whether it is an emulator, the camera app-op of one app's uid, and
// the two rotation settings. It answers the shell commands the run sends - getprop, appops get and
// set, settings get, put and delete - the way an Android device prints them.
//
// The state lives in a store: in memory for most tests, in a JSON file for the tests that send a
// real signal to a real child process (the parent reads the file after the child is gone).
import { readFileSync, writeFileSync } from 'node:fs';

export const APP = 'simulated.camera.app';

export const EMULATOR_PROPS = { 'ro.boot.qemu': '1', 'ro.kernel.qemu': '', 'ro.hardware': 'ranchu', 'ro.build.characteristics': 'emulator' };
export const PHONE_PROPS = { 'ro.boot.qemu': '', 'ro.kernel.qemu': '', 'ro.hardware': 'qcom', 'ro.build.characteristics': 'nosdcard' };

/**
 * @param {object} [overrides]
 * @param {string|null} [overrides.cameraUidMode] null: the uid has no mode of its own
 * @param {string[]} [overrides.deaf] the device does not act on commands that start with one of these
 * @param {string[]} [overrides.deafOnce] the same, for the first such command only: the next one is acted on
 */
export const initialState = (overrides = {}) => ({
  serial: 'emulator-5554',
  props: { ...EMULATOR_PROPS },
  cameraUidMode: 'foreground',
  packageHasCameraEntry: true,
  settings: { accelerometer_rotation: '1', user_rotation: '0' },
  deaf: [],
  deafOnce: [],
  unreadable: [],
  commands: [],
  ...overrides,
});

export function memoryStore(state) {
  let held = structuredClone(state);
  return { load: () => structuredClone(held), save: (next) => void (held = structuredClone(next)) };
}

export function fileStore(path) {
  return { load: () => JSON.parse(readFileSync(path, 'utf8')), save: (next) => writeFileSync(path, JSON.stringify(next)) };
}

/** The adb wrapper's `tryShell`, answered from the store. Every command is recorded in `commands`. */
export function simulatedDevice(store) {
  const act = (command, state) => {
    if (state.unreadable.some((start) => command.startsWith(start))) {
      return '';
    }
    const prop = /^getprop (\S+)$/.exec(command);
    if (prop) {
      return `${state.props[prop[1]] ?? ''}\n`;
    }
    if (command === `appops get ${APP} CAMERA`) {
      const lines = [];
      if (state.cameraUidMode !== null) {
        lines.push(`Uid mode: CAMERA: ${state.cameraUidMode}`);
      }
      if (state.packageHasCameraEntry) {
        lines.push('CAMERA: allow; time=+2m3s541ms ago; duration=+1s23ms');
      }
      return lines.length > 0 ? `${lines.join('\n')}\n` : 'No operations.\nDefault mode: allow\n';
    }
    if (state.deaf.some((start) => command.startsWith(start))) {
      return '';
    }
    const once = (state.deafOnce ?? []).findIndex((start) => command.startsWith(start));
    if (once >= 0) {
      state.deafOnce.splice(once, 1);
      return '';
    }
    const setMode = new RegExp(`^appops set --uid ${APP.replaceAll('.', '\\.')} CAMERA (\\w+)$`).exec(command);
    if (setMode) {
      state.cameraUidMode = setMode[1] === 'default' ? null : setMode[1];
      return '';
    }
    const get = /^settings get system (\w+)$/.exec(command);
    if (get) {
      return `${state.settings[get[1]] ?? 'null'}\n`;
    }
    const put = /^settings put system (\w+) (\d+)$/.exec(command);
    if (put) {
      state.settings[put[1]] = put[2];
      return '';
    }
    const remove = /^settings delete system (\w+)$/.exec(command);
    if (remove) {
      delete state.settings[remove[1]];
      return '';
    }
    return '';
  };
  return {
    tryShell(command) {
      const state = store.load();
      state.commands.push(command);
      const answer = act(command, state);
      store.save(state);
      return answer;
    },
    state: () => store.load(),
  };
}
