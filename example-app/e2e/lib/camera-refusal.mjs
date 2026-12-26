// Making a start() fail for real: the system is told to refuse the camera to the app's uid (the
// CAMERA app-op is set to "ignore"), which the permission check of start() does not see - the start
// is admitted and never gets a frame. That is a change to the device, so it is hedged:
//
//   - only on a verified test emulator: the serial adb talks to is emulator-<port> AND the device's
//     own properties say that it is an emulator. Anything else - a phone above all - is never touched;
//   - the mode is read first and has to be readable; what it was is what is put back, exactly,
//     "no uid mode at all" included;
//   - what undoes the change is registered with the run's clean-up registry (lib/cleanup.mjs) BEFORE
//     the change is made, so it also runs when the run is interrupted (SIGINT) or told to stop (SIGTERM);
//   - after the mode was put back it is read again; a mode that is not what it was is an error that
//     the registry records and prints, and the run reports;
//   - a mode that could not be put back once is not taken for the original by a later refusal of
//     the same run: the camera is then not refused again;
//   - with a device that is pinned (lib/adb.mjs, pinDevice) the mode is written - refused and put
//     back - only while the device that answers is still the one it was read from. A device that is
//     gone fails the restoration; no other device is written to in its place.

const SERIAL = /^emulator-\d+$/;
const EMULATOR_HARDWARE = ['ranchu', 'goldfish'];

/**
 * What says whether the device is a test emulator: the serial adb reports and four properties.
 *
 * @param {{ tryShell: (command: string) => string }} device the adb wrapper
 * @param {string} serial what `adb get-serialno` answered for the device the wrapper talks to
 */
export function emulatorFacts(device, serial) {
  const prop = (name) => device.tryShell(`getprop ${name}`).trim();
  return {
    serial: String(serial ?? '').trim(),
    bootQemu: prop('ro.boot.qemu'),
    kernelQemu: prop('ro.kernel.qemu'),
    hardware: prop('ro.hardware'),
    characteristics: prop('ro.build.characteristics'),
  };
}

/**
 * Whether the device may be given a fault: every one of the signs has to say "emulator".
 *
 * @returns {{ verified: boolean, reasons: string[], facts: object }} `reasons` says what was missing
 */
export function verifyTestEmulator(device, serial) {
  const facts = emulatorFacts(device, serial);
  const reasons = [];
  if (!SERIAL.test(facts.serial)) {
    reasons.push(`its serial is "${facts.serial}", not emulator-<port>`);
  }
  if (facts.bootQemu !== '1' && facts.kernelQemu !== '1') {
    reasons.push(`neither ro.boot.qemu ("${facts.bootQemu}") nor ro.kernel.qemu ("${facts.kernelQemu}") is 1`);
  }
  if (!EMULATOR_HARDWARE.includes(facts.hardware)) {
    reasons.push(`ro.hardware is "${facts.hardware}", not ${EMULATOR_HARDWARE.join(' or ')}`);
  }
  if (!facts.characteristics.split(',').map((entry) => entry.trim()).includes('emulator')) {
    reasons.push(`ro.build.characteristics is "${facts.characteristics}", which does not name an emulator`);
  }
  return { verified: reasons.length === 0, reasons, facts };
}

/**
 * Reads what `appops get <package> CAMERA` printed.
 *
 *   Uid mode: CAMERA: foreground        the uid has a mode of its own: that one
 *   CAMERA: allow; time=+3m ago         only the package's entry: the uid has none
 *   No operations.                      neither: the uid has none
 *
 * Anything else - nothing at all, an error - is unreadable, and a mode that cannot be read is never changed.
 *
 * @returns {{ readable: boolean, uidMode: string|null }}
 */
export function parseCameraUidMode(text) {
  const lines = String(text ?? '')
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean);
  const uid = lines.map((line) => /^Uid mode: CAMERA: ([A-Za-z_]+)\b/.exec(line)).find(Boolean);
  if (uid) {
    return { readable: true, uidMode: uid[1] };
  }
  const answered = lines.some((line) => /^No operations\.?$/.test(line) || /^CAMERA: [A-Za-z_]+\b/.test(line));
  return { readable: answered, uidMode: null };
}

export const readCameraUidMode = (device, appId) => parseCameraUidMode(device.tryShell(`appops get ${appId} CAMERA`));

const say = (mode) => (!mode.readable ? 'unreadable' : mode.uidMode === null ? 'no uid mode' : `"${mode.uidMode}"`);

/**
 * Refuses the camera to the app's uid until `restore()` is called - or the run's registry is run.
 *
 * @param {object} options
 * @param {{ tryShell: (command: string) => string, assertStillTarget?: () => void, whyNoAnswer?: () => string|null }} options.device the adb wrapper
 * @param {string} options.serial the serial of the device the wrapper talks to
 * @param {string} options.appId
 * @param {{ register: Function }} options.cleanup the run's registry (lib/cleanup.mjs)
 * @returns {{ refused: boolean, reason?: string, changed: boolean, emulator: object, before?: object, restore: () => object|null }}
 *   `refused` false means that the camera is as it was and why; `changed` says whether the device
 *   was written to at all. `restore()` puts the mode back, once, and returns the registry's result:
 *   `ok` false when the mode read afterwards is not the one read first.
 */
export function refuseCamera({ device, serial, appId, cleanup }) {
  const emulator = verifyTestEmulator(device, serial);
  if (!emulator.verified) {
    return { refused: false, changed: false, emulator, restore: () => null, reason: `the device is not a verified test emulator (${emulator.reasons.join('; ')}): nothing about it is changed` };
  }
  const name = `camera app-op of ${appId}`;
  // A mode that an earlier check of this run could not put back is not the mode from before the
  // run. Read now, it would be taken for the original and "restored" to from here on - and the
  // run would end believing that the device is as it was.
  const earlier = (cleanup.failures?.() ?? []).find((failure) => failure.name === name);
  if (earlier) {
    return { refused: false, changed: false, emulator, restore: () => null, reason: `the camera app-op of ${appId} was not put back earlier in this run (${earlier.error}): what it is now is not what it was before the run, so the camera is not refused again` };
  }
  try {
    // A pinned device (lib/adb.mjs): still the one the run chose, or nothing is written.
    device.assertStillTarget?.();
  } catch (error) {
    return { refused: false, changed: false, emulator, restore: () => null, reason: `${String(error?.message ?? error)}: nothing about it is changed` };
  }
  const before = readCameraUidMode(device, appId);
  if (!before.readable) {
    return { refused: false, changed: false, emulator, before, restore: () => null, reason: `the camera app-op of ${appId} could not be read (appops get ${appId} CAMERA): a mode that cannot be read cannot be put back, so it is not changed` };
  }
  // A pinned device turns every command away once the run has lost its instance; what puts the
  // mode back asks afresh, and each of its commands is still guarded (lib/adb.mjs, restoring()).
  const within = (act) => (typeof device.restoring === 'function' ? device.restoring(act) : act());
  // Registered before the change: from here on the mode is put back however the run ends.
  const entry = cleanup.register(name, () =>
    within(() => {
      // "default" removes the uid's own mode: the state in which there was none.
      const command = `appops set --uid ${appId} CAMERA ${before.uidMode ?? 'default'}`;
      let after;
      try {
        // What was read from one device is never written to another: the device has to be the one
        // the mode was read from, and it has to answer - now, for the write, and for the reading back.
        device.assertStillTarget?.();
        device.tryShell(command);
        after = readCameraUidMode(device, appId);
      } catch (error) {
        throw new Error(`the camera app-op of ${appId} was not put back (it was ${say(before)} before the run changed it): ${String(error?.message ?? error)}`);
      }
      if (!after.readable || after.uidMode !== before.uidMode) {
        const why = after.readable ? null : (device.whyNoAnswer?.() ?? null);
        throw new Error(`the camera app-op of ${appId} is ${say(after)}${why ? ` (${why})` : ''} after "${command}"; it was ${say(before)} before the run changed it`);
      }
      return { command, before: before.uidMode, after: after.uidMode };
    }),
  );
  device.tryShell(`appops set --uid ${appId} CAMERA ignore`);
  const during = readCameraUidMode(device, appId);
  if (!during.readable || during.uidMode !== 'ignore') {
    const restored = entry.run('the refusal that did not take');
    return { refused: false, changed: true, emulator, before, restored, restore: () => restored, reason: `the device did not take "appops set --uid ${appId} CAMERA ignore": the mode is ${say(during)} afterwards (it was ${say(before)})` };
  }
  return { refused: true, changed: true, emulator, before, restore: () => entry.run('the end of the check') };
}
