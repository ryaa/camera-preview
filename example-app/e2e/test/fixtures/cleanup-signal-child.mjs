// A stand-in for a run of android-camerax.mjs at the moment a start is being made to fail: the
// rotation settings are changed, the camera is refused to the app, and the process waits. The test
// that started it sends SIGINT or SIGTERM and then reads the simulated device's file.
//
//   node cleanup-signal-child.mjs <state file> registry       the run as it is: one registry
//   node cleanup-signal-child.mjs <state file> finally-only   what must not be done: the signal
//       handlers restore the rotation and exit; the camera app-op is put back by a `finally`
//       around the check - which a handler that calls process.exit() never reaches
import { refuseCamera, readCameraUidMode } from '../../lib/camera-refusal.mjs';
import { createCleanup } from '../../lib/cleanup.mjs';
import { rememberRotation, restoreOnSignals, restoreRotationVerified } from '../../lib/rotation.mjs';
import { APP, fileStore, simulatedDevice } from './simulated-device.mjs';

const [stateFile, pattern] = process.argv.slice(2);
const device = simulatedDevice(fileStore(stateFile));
const serial = device.state().serial;
const forever = () => new Promise(() => setInterval(() => {}, 1000));
const turnTheDisplay = () => {
  device.tryShell('settings put system accelerometer_rotation 0');
  device.tryShell('settings put system user_rotation 1');
};

if (pattern === 'registry') {
  const cleanup = createCleanup();
  cleanup.installSignalHandlers();
  const rotation = rememberRotation(device);
  cleanup.register('display rotation settings', restoreRotationVerified(rotation));
  turnTheDisplay();
  const refusal = refuseCamera({ device, serial, appId: APP, cleanup });
  console.log(`READY ${JSON.stringify({ refused: refusal.refused })}`);
  await forever();
} else if (pattern === 'finally-only') {
  const rotation = rememberRotation(device);
  restoreOnSignals(rotation.restore);
  turnTheDisplay();
  const before = readCameraUidMode(device, APP).uidMode;
  device.tryShell(`appops set --uid ${APP} CAMERA ignore`);
  try {
    console.log(`READY ${JSON.stringify({ refused: readCameraUidMode(device, APP).uidMode === 'ignore' })}`);
    await forever();
  } finally {
    device.tryShell(`appops set --uid ${APP} CAMERA ${before}`);
  }
} else {
  console.error(`unknown pattern ${pattern}`);
  process.exit(64);
}
