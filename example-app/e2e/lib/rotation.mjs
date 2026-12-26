// The runs turn the display by writing two system settings: automatic rotation is switched off
// (`accelerometer_rotation`), because the system follows `user_rotation` only then. On an emulator
// that is thrown away afterwards this does not matter; on somebody's own device it would leave the
// phone with automatic rotation off. So a run remembers both settings before it touches them and
// puts them back when it ends - also when it is interrupted or fails - and reads them again
// afterwards: a setting that is not what it was is reported, not assumed.
import { createCleanup } from './cleanup.mjs';

const KEYS = ['accelerometer_rotation', 'user_rotation'];
/** What each setting can hold. Android prints "null" for a setting that does not exist: a valid answer. */
const VALUES = { accelerometer_rotation: /^[01]$/, user_rotation: /^[0-3]$/ };

/**
 * What is wrong with what `settings get system <key>` answered, for a run that is about to change
 * the setting and has to put it back: null when the answer is a value of the setting, or "null"
 * (the setting does not exist, and is removed again afterwards). No answer at all - adb failed,
 * the device is gone - is not "null": it says nothing about the setting.
 */
export function unusableRotationValue(key, value, why = null) {
  if (value === 'null' || VALUES[key].test(value)) {
    return null;
  }
  if (value === '') {
    return `${key} could not be read (settings get system ${key} answered nothing${why ? `: ${why}` : ''})`;
  }
  return `${key} is ${JSON.stringify(value.length > 80 ? `${value.slice(0, 80)}…` : value)}, which is no value of that setting`;
}

/**
 * Reads the two settings now and returns the way to restore them.
 *
 * @param {{ tryShell: (command: string) => string, whyNoAnswer?: () => string|null, assertStillTarget?: () => void }} device the adb wrapper
 * @param {{ strict?: boolean }} [options] `strict`: for a run that is about to write the settings.
 *   Both have to be read, and read as a value or as "null", BEFORE anything is written: a setting
 *   that was not read cannot be put back, and one that is written all the same is left changed
 *   with nobody the wiser. With `strict` this throws instead of returning, and says which setting
 *   and why; nothing has been written then. Without it (the baseline run) a setting that could not
 *   be read is left as it is by restore() and is not judged by verify()
 * @returns {{ original: Record<string, string>, restore: () => string[], verify: () => string[] }}
 *   `restore` may be called any number of times and acts once; it returns the commands it issued.
 *   `verify` reads the settings again and returns what is not as it was before the run (nothing
 *   when all is well); a setting that could not be read before the run is not judged
 */
export function rememberRotation(device, { strict = false } = {}) {
  // A pinned device (lib/adb.mjs) turns every command away once the run has lost its instance.
  // What puts the settings back asks afresh: restoring() lets its commands through, each still
  // guarded - it runs on the instance the settings were read from, or throws.
  const within = (act) => (typeof device.restoring === 'function' ? device.restoring(act) : act());
  const original = {};
  const unusable = [];
  for (const key of KEYS) {
    original[key] = device.tryShell(`settings get system ${key}`).trim();
    const problem = unusableRotationValue(key, original[key], device.whyNoAnswer?.() ?? null);
    if (problem) {
      unusable.push(problem);
    }
  }
  if (strict && unusable.length > 0) {
    throw new Error(`the rotation settings of the device cannot be put back after the run, so the run does not change them: ${unusable.join('; ')}. Nothing about the device was changed`);
  }
  let restored = false;
  const restore = () => {
    if (restored) {
      return [];
    }
    // A device that is pinned (lib/adb.mjs) is asked whether it is still the one that was read:
    // what was read from one device is never written to another. Throws when it is not.
    device.assertStillTarget?.();
    restored = true;
    const commands = [];
    // The rotation first, automatic rotation last: once it is back on, the system decides again.
    for (const key of [...KEYS].reverse()) {
      const value = original[key];
      if (/^\d+$/.test(value)) {
        commands.push(`settings put system ${key} ${value}`);
      } else if (value === 'null') {
        // The setting did not exist before the run.
        commands.push(`settings delete system ${key}`);
      }
      // Anything else means the setting could not be read; it is left as it is.
    }
    within(() => commands.forEach((command) => device.tryShell(command)));
    return commands;
  };
  const verify = () =>
    within(() => {
      const wrong = [];
      for (const key of KEYS) {
        const before = original[key];
        if (!/^\d+$/.test(before) && before !== 'null') {
          continue;
        }
        const now = device.tryShell(`settings get system ${key}`).trim();
        if (now !== before) {
          const why = now === '' ? device.whyNoAnswer?.() : null;
          wrong.push(`${key} is ${now === '' ? `unreadable${why ? ` (${why})` : ''}` : now}, it was ${before} before the run`);
        }
      }
      return wrong;
    });
  return { original, restore, verify };
}

/**
 * What a run registers with its clean-up registry (lib/cleanup.mjs): puts the two settings back
 * and throws when either is not what it was.
 *
 * @param {{ restore: () => string[], verify: () => string[] }} rotation from rememberRotation()
 * @returns {() => { commands: string[] }}
 */
export function restoreRotationVerified(rotation) {
  return () => {
    let commands;
    let wrong;
    try {
      commands = rotation.restore();
      wrong = rotation.verify();
    } catch (error) {
      // The device is not the one that was read any more - it is gone, or another one answers in
      // its place - before the settings were written, between two of them, or before they could
      // be read back. Nothing is written to, and nothing more is asked of, whatever answers now.
      throw new Error(`the rotation settings were not restored: ${String(error?.message ?? error)}`);
    }
    if (wrong.length > 0) {
      throw new Error(`the rotation settings were not restored: ${wrong.join('; ')}`);
    }
    return { commands };
  };
}

/**
 * Restores the settings also when the run is interrupted from the keyboard or told to stop. For a
 * run that has nothing else to put back; it goes through the same registry as every other
 * clean-up, so the settings are restored once and the process then ends with 130 or 143. A run
 * with more to undo makes its own registry and registers the rotation there (android-camerax.mjs).
 * @returns {() => void} removes the handlers again
 */
export function restoreOnSignals(restore, processLike = process) {
  const cleanup = createCleanup({ processLike });
  cleanup.register('display rotation settings', restore);
  return cleanup.installSignalHandlers();
}
