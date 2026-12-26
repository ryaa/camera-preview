// The one device a CameraX run is allowed to work on.
//
// That run changes the device it talks to: it starts and stops the app, writes the two rotation
// settings, sends touches, and for one case has the system refuse the camera to the app. So before
// it does any of that it settles, once, which device that is and whether it may be touched at all:
//
//   - the device is chosen once (ANDROID_SERIAL, or the only one adb lists) and pinned: every adb
//     command of the run names it from then on (lib/adb.mjs, pinDevice). When it goes away, its
//     commands fail; no other device is ever used in its place;
//   - it has to be a verified test emulator: the serial is emulator-<port> AND the device's own
//     properties say so (lib/camera-refusal.mjs, verifyTestEmulator). A phone is refused. So is a
//     device whose properties cannot be read - what cannot be verified is treated like a phone;
//   - it has to say which boot of which device it is (its boot id). A serial is not a device: an
//     emulator that is started on the port of one that was stopped answers under the same serial.
//     From the moment the boot id is read here, every command of the run is carried out only by
//     that instance, and the run ends at the first command that finds it gone, replaced or without
//     a boot id (lib/adb.mjs, the guard at the top of the file). What the run puts back at its end
//     is put back on the instance it changed and on no other.
//
// Nothing is written to any device here: what is refused has not been touched.
import { pinDevice } from './adb.mjs';
import { verifyTestEmulator } from './camera-refusal.mjs';

/**
 * @param {object} [options]
 * @param {string} [options.serial] the device asked for; default ANDROID_SERIAL
 * @param {Function} [options.pin] lib/adb.mjs pinDevice; for tests
 * @returns {{ device: object, serial: string, emulator: { verified: true, reasons: string[], facts: object }, identity: string }}
 *   `device` is the adb wrapper pinned to the target
 * @throws when there is no one device to choose, and when the one chosen is not a verified test emulator
 */
export function pinTestEmulator({ serial = process.env.ANDROID_SERIAL, pin = pinDevice } = {}) {
  const device = pin({ serial });
  const emulator = verifyTestEmulator(device, device.serial);
  if (!emulator.verified) {
    throw new Error(
      `the device ${device.serial} is not a verified test emulator (${emulator.reasons.join('; ')}). This run starts and stops the app, changes the rotation settings and injects a fault, and does that to a test emulator only: nothing about the device was changed. Start an emulator and name it with ANDROID_SERIAL=emulator-<port>`,
    );
  }
  const identity = device.identity();
  if (identity === null) {
    throw new Error(
      `the device ${device.serial} did not say which boot of which device it is (cat /proc/sys/kernel/random/boot_id${device.whyNoAnswer() ? `: ${device.whyNoAnswer()}` : ' answered nothing usable'}): the run could not tell it from another device later, so nothing about it was changed`,
    );
  }
  return { device, serial: device.serial, emulator, identity };
}
