// Calls every function lib/adb.mjs exports by name - the ones android-baseline.mjs uses, through
// `import * as device` - against the simulated adb executable, so that the test can read which
// arguments adb was run with. They leave the choice of the device to adb: no command names one.
import * as device from '../../lib/adb.mjs';
import { APP } from './simulated-device.mjs';

device.shell('getprop ro.build.version.sdk');
device.tryShell('settings get system user_rotation');
device.adb(['get-serialno']);
device.isAppRunning(APP);
device.launch(APP);
device.deviceInfo();
await device.forwardWebView(APP, 9222);
device.readAppFile(APP, 'files/picture.jpg');
device.tapByText(/^Allow$/);
device.removeForward(9222);
device.adbRaw(['logcat', '-d']);
device.screenshot();
await device.sleep(1);
console.log('DONE');
