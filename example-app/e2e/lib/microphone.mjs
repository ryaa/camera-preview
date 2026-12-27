// The app's microphone permission, as a run finds it, changes it and puts it back.
//
// The recording checks need both states: granted, for a recording with sound, and not granted, for
// the check that lets the plugin ask for it and answers the system's dialog. Like the rotation
// settings and the camera app-op, what was found is read before anything is written, registered
// with the run's clean-up registry (lib/cleanup.mjs), put back at the end of the run and read
// again. Only a verified test emulator is ever written to (lib/camera-refusal.mjs).
//
// Two things are kept on a permission, and they are changed apart from each other here: whether it
// is granted, and what the system remembers of a person's answers (USER_SET, and USER_FIXED after a
// second denial). `pm grant` and `pm revoke` change the first and leave the second as it is, on every
// image tried (API 32, 34 and 36). An ordinary withdrawal is therefore only that. The remembered
// answers are cleared for one purpose, to have the dialog shown again, and only on an image that can
// also bring them back: what cannot be put back is not touched, and the reason is reported.
//
// `pm revoke` ends the app's process: the system does that for any runtime permission that is taken
// away. A caller that revokes in the middle of a run starts the app again.

import { verifyTestEmulator } from './camera-refusal.mjs';

export const RECORD_AUDIO = 'android.permission.RECORD_AUDIO';

/** What the system remembers of a person's answers, and the name `pm` has for each. */
const ANSWER_FLAGS = { USER_SET: 'user-set', USER_FIXED: 'user-fixed' };
/** Set by the system for its own dialogs, whatever is granted: nobody's answer, and never changed here. */
const isDescriptive = (flag) => /^USER_SENSITIVE_/.test(flag);

/**
 * Reads what `dumpsys package <app>` says about RECORD_AUDIO.
 *
 *   requested permissions:
 *     android.permission.RECORD_AUDIO                                declared in the manifest
 *   runtime permissions:
 *     android.permission.RECORD_AUDIO: granted=false, flags=[ USER_SET|USER_SENSITIVE_WHEN_GRANTED]
 *
 * @returns {{ readable: boolean, declared: boolean, granted: boolean|null, flags: string[] }}
 *   `readable` false when the text is not a package dump at all; `granted` null when the package
 *   has no runtime state for the permission (it does not declare it)
 */
export function parseMicrophone(text) {
  const lines = String(text ?? '')
    .split('\n')
    .map((line) => line.trim());
  const readable = lines.some((line) => /^requested permissions:$/.test(line) || /^runtime permissions:$/.test(line) || /^install permissions:$/.test(line));
  const declared = lines.some((line) => line === RECORD_AUDIO);
  const state = lines.map((line) => /^android\.permission\.RECORD_AUDIO: granted=(true|false)(?:, flags=\[\s*([^\]]*)\])?/.exec(line)).find(Boolean);
  return {
    readable,
    declared,
    granted: state ? state[1] === 'true' : null,
    flags: state?.[2]
      ? state[2]
          .split('|')
          .map((flag) => flag.trim())
          .filter(Boolean)
          .sort()
      : [],
  };
}

export const readMicrophone = (device, appId) => parseMicrophone(device.tryShell(`dumpsys package ${appId}`));

/**
 * What the `pm` of this image can do about the remembered answers. The API 34 and 36 images have
 * `pm clear-permission-flags` and `pm set-permission-flags`; the API 32 image has neither, and nothing
 * else the shell is allowed to do changes USER_SET or USER_FIXED of one permission of one app.
 *
 * The answer is read from the list `pm help` prints. Some images print the list and exit non-zero
 * all the same (API 32 and 34 do), so the exit code is taken out of it: the text is what counts.
 *
 * @returns {{ clears: boolean, sets: boolean }|null} null when the list could not be read at all
 */
export function flagCommands(device) {
  const help = device.tryShell('pm help 2>&1 || true');
  return /\bgrant\b/.test(help) ? { clears: /\bclear-permission-flags\b/.test(help), sets: /\bset-permission-flags\b/.test(help) } : null;
}

/** Whether this image can take back what an answer in the system's dialog leaves on a permission; null when that is not known. */
export function canClearAnswers(device) {
  return flagCommands(device)?.clears ?? null;
}

export const WHY_AN_ANSWER_STAYS =
  'this image has no "pm clear-permission-flags": what an answer in the permission dialog leaves on the permission (USER_SET, and USER_FIXED after a second denial) could not be taken back, so the dialog is not answered here';
export const WHY_AN_ANSWER_MAY_STAY =
  'what the "pm" of this image can do could not be read ("pm help" printed no command list), so it is not known whether an answer in the permission dialog could be taken back, and the dialog is not answered here';
export const WHY_THE_FIRST_ANSWER_WOULD_BE_LOST =
  'the permission already carries an answer, which has to be cleared for the dialog to be shown, and this image has no "pm set-permission-flags" to bring it back, so the dialog is not answered here';

const sticky = (state) => state.flags.filter((flag) => !isDescriptive(flag));
const say = (state) => (!state.readable ? 'unreadable' : !state.declared ? 'not declared' : `${state.granted ? 'granted' : 'not granted'}${sticky(state).length > 0 ? ` (${sticky(state).join('|')})` : ''}`);
const same = (a, b) => a.readable && b.readable && a.declared === b.declared && a.granted === b.granted && sticky(a).join('|') === sticky(b).join('|');

/**
 * Takes charge of the app's microphone permission for the rest of the run.
 *
 * @param {object} options
 * @param {{ tryShell: (command: string) => string, assertStillTarget?: () => void, restoring?: Function }} options.device the adb wrapper
 * @param {string} options.serial
 * @param {string} options.appId
 * @param {{ register: Function }} options.cleanup the run's registry
 * @returns {{ usable: boolean, reason?: string, before: object, answerCanBeTakenBack: boolean, whyAnAnswerStays: string|null, grant: () => object, revoke: () => object, revokeForDialog: () => object, state: () => object, restore: () => object|null }}
 *   `usable` false - with the reason - when nothing may be changed: not a verified test emulator,
 *   an app that does not declare the permission, a state that cannot be read, or one that carries
 *   something this helper does not know how to put back (a grant for one time only, a policy).
 *   `grant()` and `revoke()` change the grant and nothing else, work on every image and return the
 *   state read afterwards. `revokeForDialog()` also clears the remembered answers, so that the
 *   system shows its dialog; it throws before it has changed anything where they, or the ones the
 *   dialog will leave, could not be put back. `answerCanBeTakenBack` says that beforehand and
 *   `whyAnAnswerStays` why not. Both ways of withdrawing end the app's process.
 */
export function manageMicrophone({ device, serial, appId, cleanup }) {
  const before = readMicrophone(device, appId);
  const refuse = (reason) => () => {
    throw new Error(`the microphone permission of ${appId} is not changed: ${reason}`);
  };
  const unusable = (reason) => ({ usable: false, reason, before, answerCanBeTakenBack: false, whyAnAnswerStays: reason, grant: () => before, revoke: () => before, revokeForDialog: refuse(reason), state: () => readMicrophone(device, appId), restore: () => null });
  const emulator = verifyTestEmulator(device, serial);
  if (!emulator.verified) {
    return unusable(`the device is not a verified test emulator (${emulator.reasons.join('; ')}): nothing about it is changed`);
  }
  if (!before.readable) {
    return unusable(`the microphone permission of ${appId} could not be read (dumpsys package ${appId}): a state that cannot be read cannot be put back`);
  }
  if (!before.declared || before.granted === null) {
    return unusable(`${appId} does not declare ${RECORD_AUDIO}`);
  }
  const foreign = sticky(before).filter((flag) => !(flag in ANSWER_FLAGS));
  if (foreign.length > 0) {
    return unusable(`the microphone permission of ${appId} carries ${foreign.join(' and ')}, which could not be put back after a change`);
  }
  const within = (act) => (typeof device.restoring === 'function' ? device.restoring(act) : act());
  // Asked once, and only when it matters: a run that changes nothing asks nothing.
  let commands;
  const can = () => (commands === undefined ? (commands = flagCommands(device)) : commands);
  const answered = sticky(before).length > 0;
  const whyNot = () => {
    if (can() === null) {
      return WHY_AN_ANSWER_MAY_STAY;
    }
    if (!can().clears) {
      return WHY_AN_ANSWER_STAYS;
    }
    return answered && !can().sets ? WHY_THE_FIRST_ANSWER_WOULD_BE_LOST : null;
  };
  // Every command that changes something asks first whether this is still the device of the run.
  const send = (command) => {
    device.assertStillTarget?.();
    device.tryShell(command);
  };
  const setGranted = (granted) => send(`pm ${granted ? 'grant' : 'revoke'} ${appId} ${RECORD_AUDIO}`);
  const changeAnswers = (verb, flags) => send(`pm ${verb}-permission-flags ${appId} ${RECORD_AUDIO} ${flags.map((flag) => ANSWER_FLAGS[flag]).join(' ')}`);
  const putBack = () => {
    let now = readMicrophone(device, appId);
    if (now.granted !== before.granted) {
      setGranted(before.granted);
      now = readMicrophone(device, appId);
    }
    // Only what differs, and only with a command this image has: what is left is reported below.
    const added = Object.keys(ANSWER_FLAGS).filter((flag) => now.flags.includes(flag) && !before.flags.includes(flag));
    const missing = Object.keys(ANSWER_FLAGS).filter((flag) => !now.flags.includes(flag) && before.flags.includes(flag));
    if (added.length > 0 && can()?.clears) {
      changeAnswers('clear', added);
    }
    if (missing.length > 0 && can()?.sets) {
      changeAnswers('set', missing);
    }
    return added.length > 0 || missing.length > 0 ? readMicrophone(device, appId) : now;
  };
  let entry = null;
  const register = () => {
    // Registered before the first change: from here on the permission is put back however the run ends.
    entry ??= cleanup.register(`microphone permission of ${appId}`, () =>
      within(() => {
        let after;
        try {
          after = putBack();
        } catch (error) {
          throw new Error(`the microphone permission of ${appId} was not put back (it was ${say(before)} before the run changed it): ${String(error?.message ?? error)}`);
        }
        if (!same(after, before)) {
          throw new Error(`the microphone permission of ${appId} is ${say(after)} after the run; it was ${say(before)} before the run changed it`);
        }
        return { before: say(before), after: say(after) };
      }),
    );
  };
  return {
    usable: true,
    before,
    get answerCanBeTakenBack() {
      return whyNot() === null;
    },
    get whyAnAnswerStays() {
      return whyNot();
    },
    grant() {
      register();
      setGranted(true);
      return readMicrophone(device, appId);
    },
    revoke() {
      register();
      setGranted(false);
      return readMicrophone(device, appId);
    },
    revokeForDialog() {
      const reason = whyNot();
      if (reason !== null) {
        refuse(reason)();
      }
      register();
      setGranted(false);
      changeAnswers('clear', Object.keys(ANSWER_FLAGS));
      return readMicrophone(device, appId);
    },
    state: () => readMicrophone(device, appId),
    restore: () => (entry ? entry.run('the end of the check') : null),
  };
}

export const describeMicrophone = say;
