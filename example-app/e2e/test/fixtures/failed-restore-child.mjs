// A stand-in for a run of android-camerax.mjs after the check that makes a start fail has ended
// and could NOT put the camera app-op back: the device (simulated, in a file) did not act on the
// first command that would have restored it. The check is over, its clean-up entry has run and
// failed, and the run goes on - until the test sends SIGINT or SIGTERM, long before the place
// where a run reports what it could not put back.
//
//   node failed-restore-child.mjs <state file> normal         the refusal took; the check's own
//       restoration at its end is the one the device does not act on
//   node failed-restore-child.mjs <state file> failed-setup   the refusal did not take (the device
//       ended at another mode than "ignore"); the restoration that follows at once is the one
import { refuseCamera } from '../../lib/camera-refusal.mjs';
import { createCleanup } from '../../lib/cleanup.mjs';
import { rememberRotation, restoreRotationVerified } from '../../lib/rotation.mjs';
import { APP, fileStore, simulatedDevice } from './simulated-device.mjs';

const [stateFile, path] = process.argv.slice(2);
const simulated = simulatedDevice(fileStore(stateFile));
const serial = simulated.state().serial;
const forever = () => new Promise(() => setInterval(() => {}, 1000));
const refuse = `appops set --uid ${APP} CAMERA ignore`;
// For the failed set-up: a device that answers the refusal with a mode of its own choosing.
const device = path === 'failed-setup' ? { ...simulated, tryShell: (command) => simulated.tryShell(command === refuse ? `appops set --uid ${APP} CAMERA deny` : command) } : simulated;
if (path !== 'normal' && path !== 'failed-setup') {
  console.error(`unknown path ${path}`);
  process.exit(64);
}

const cleanup = createCleanup();
cleanup.installSignalHandlers();
const rotation = rememberRotation(device);
cleanup.register('display rotation settings', restoreRotationVerified(rotation));
device.tryShell('settings put system accelerometer_rotation 0');
device.tryShell('settings put system user_rotation 1');

const refusal = refuseCamera({ device, serial, appId: APP, cleanup });
// The end of the check: what android-camerax.mjs does in the `finally` around a refused start.
const restored = refusal.restore();
console.log(`READY ${JSON.stringify({ refused: refusal.refused, restoredOk: restored?.ok ?? null })}`);
await forever();
