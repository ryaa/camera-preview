// The runs turn the display by writing two system settings: automatic rotation is switched off
// (`accelerometer_rotation`), because the system follows `user_rotation` only then. On an emulator
// that is thrown away afterwards this does not matter; on somebody's own device it would leave the
// phone with automatic rotation off. So a run remembers both settings before it touches them and
// puts them back when it ends - also when it is interrupted or fails.

const KEYS = ['accelerometer_rotation', 'user_rotation'];

/**
 * Reads the two settings now and returns the way to restore them.
 *
 * @param {{ tryShell: (command: string) => string }} device the adb wrapper
 * @returns {{ original: Record<string, string>, restore: () => string[] }} `restore` may be called
 *   any number of times and acts once; it returns the commands it issued
 */
export function rememberRotation(device) {
  const original = {};
  for (const key of KEYS) {
    original[key] = device.tryShell(`settings get system ${key}`).trim();
  }
  let restored = false;
  const restore = () => {
    if (restored) {
      return [];
    }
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
    commands.forEach((command) => device.tryShell(command));
    return commands;
  };
  return { original, restore };
}

/**
 * Restores the settings also when the run is interrupted from the keyboard or told to stop.
 * @returns {() => void} removes the handlers again
 */
export function restoreOnSignals(restore, processLike = process) {
  const handlers = {};
  for (const [signal, code] of [
    ['SIGINT', 130],
    ['SIGTERM', 143],
  ]) {
    handlers[signal] = () => {
      restore();
      processLike.exit(code);
    };
    processLike.on(signal, handlers[signal]);
  }
  return () => Object.entries(handlers).forEach(([signal, handler]) => processLike.off(signal, handler));
}
