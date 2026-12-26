// A stand-in for a run of android-camerax.mjs around a start that is made to fail, with the real
// adb wrappers (lib/adb.mjs) over the simulated adb executable (fake-adb.mjs): the device is
// chosen, the rotation settings are remembered and changed, the camera is refused to the app, and
// the process waits. The test then changes which devices are attached and tells it how to end:
//
//   a line "restore" on stdin   the check puts the camera app-op back itself (the end of the check)
//   a line "finish" on stdin    the end of the run: everything that is pending is put back
//   SIGINT, SIGTERM             the signal handlers of the clean-up registry
//
//   node refusal-run-child.mjs pinned   the device as android-camerax.mjs gets it: chosen once,
//       verified, every command names it (lib/target.mjs)
//   node refusal-run-child.mjs plain    the control: adb's own choice on every command, which is
//       what android-baseline.mjs uses and what a run that changes a device must not rely on
import { createInterface } from 'node:readline';

import * as plain from '../../lib/adb.mjs';
import { refuseCamera } from '../../lib/camera-refusal.mjs';
import { createCleanup } from '../../lib/cleanup.mjs';
import { rememberRotation, restoreRotationVerified } from '../../lib/rotation.mjs';
import { APP } from './simulated-device.mjs';

const [routing] = process.argv.slice(2);
let device;
let serial;
if (routing === 'pinned') {
  const { pinTestEmulator } = await import('../../lib/target.mjs');
  try {
    ({ device, serial } = pinTestEmulator());
  } catch (error) {
    console.error(`run: ${error.message}`);
    process.exit(2);
  }
} else if (routing === 'plain') {
  device = plain;
  serial = plain.adb(['get-serialno']);
} else {
  console.error(`unknown routing ${routing}`);
  process.exit(64);
}

const cleanup = createCleanup();
cleanup.installSignalHandlers();
const rotation = rememberRotation(device, { strict: true });
cleanup.register('display rotation settings', restoreRotationVerified(rotation));
device.tryShell('settings put system accelerometer_rotation 0');
device.tryShell('settings put system user_rotation 1');
const refusal = refuseCamera({ device, serial, appId: APP, cleanup });
console.log(`READY ${JSON.stringify({ serial, refused: refusal.refused, reason: refusal.reason ?? null })}`);

for await (const line of createInterface({ input: process.stdin })) {
  if (line === 'restore') {
    console.log(`RESTORED ${JSON.stringify(refusal.restore())}`);
  } else if (line === 'finish') {
    cleanup.runAll('the end of the run');
    const failures = cleanup.failures();
    console.log(`FINISHED ${JSON.stringify({ results: cleanup.results(), failures })}`);
    process.exit(failures.length === 0 ? 0 : 1);
  }
}
