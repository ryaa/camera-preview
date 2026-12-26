// Tests of how lib/adb.mjs routes its commands when NO device was pinned: the functions it exports
// by name, which android-baseline.mjs uses, leave the choice of the device to adb on every single
// command. The first test holds that routing still: the argument lists are those adb was always
// run with. The second shows what it means for a run that changes a device and puts it back - the
// reason android-camerax.mjs pins its device instead (lib/target.mjs, test/target.test.mjs).
// Real wrappers, a simulated adb executable, child processes. Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { dirname, join } from 'node:path';
import { afterEach, describe, it } from 'node:test';
import { fileURLToPath } from 'node:url';

import { EMULATOR, PHONE, emulator, fakeAdb, phone, runNode } from './fixtures/fake-adb-kit.mjs';
import { APP } from './fixtures/simulated-device.mjs';

const here = dirname(fileURLToPath(import.meta.url));

describe('lib/adb.mjs without a pinned device (child processes, a simulated adb executable)', () => {
  let rig;
  afterEach(() => rig?.remove());
  const routingChild = join(here, 'fixtures', 'adb-routing-child.mjs');
  const runChild = join(here, 'fixtures', 'refusal-run-child.mjs');

  it('the functions android-baseline.mjs uses leave the device to adb: no command names a serial, and each is run with the arguments it always had', async () => {
    rig = fakeAdb({ attached: [EMULATOR], devices: { [EMULATOR]: emulator({ windowXml: '<hierarchy><node index="0" text="Allow" bounds="[100,200][300,400]" /></hierarchy>' }) } });
    const run = await runNode(routingChild, [], { env: rig.env() });

    assert.equal(run.code, 0, run.err);
    assert.match(run.out, /^DONE$/m);
    // Every function the module exports by name, in the order the child calls them.
    assert.deepEqual(
      rig.state().log.map((entry) => entry.argv),
      [
        // shell, tryShell, adb, isAppRunning, launch
        ['shell', 'getprop ro.build.version.sdk'],
        ['shell', 'settings get system user_rotation'],
        ['get-serialno'],
        ['shell', `pidof ${APP}`],
        ['shell', `am start -n ${APP}/.MainActivity`],
        // deviceInfo
        ['shell', 'wm size'],
        ['shell', 'wm density'],
        ['get-serialno'],
        ['shell', 'getprop ro.build.version.sdk'],
        ['shell', 'getprop ro.build.version.release'],
        ['shell', 'getprop ro.product.model'],
        ['shell', 'getprop ro.product.cpu.abi'],
        ['shell', 'getconf PAGE_SIZE'],
        ['shell', 'dumpsys webviewupdate | grep -m1 "Current WebView package"'],
        // forwardWebView
        ['shell', `pidof ${APP}`],
        ['shell', 'cat /proc/net/unix'],
        ['forward', 'tcp:9222', 'localabstract:webview_devtools_remote_4321'],
        // readAppFile
        ['exec-out', 'run-as', APP, 'cat', 'files/picture.jpg'],
        // tapByText
        ['shell', 'uiautomator dump /sdcard/cph-window.xml'],
        ['shell', 'cat /sdcard/cph-window.xml'],
        ['shell', 'input tap 200 300'],
        // removeForward, adbRaw, screenshot
        ['forward', '--remove', 'tcp:9222'],
        ['logcat', '-d'],
        ['exec-out', 'screencap', '-p'],
      ],
    );
    assert.ok(rig.state().log.every((entry) => entry.named === null));
  });

  it('the control - adb\'s own choice on every command, after the same swap: the phone is written to and the run reports success (what pinning is for)', async () => {
    rig = fakeAdb({ attached: [EMULATOR], devices: { [EMULATOR]: emulator(), [PHONE]: phone() } });
    const run = await runNode(runChild, ['plain'], {
      env: rig.env(),
      when: /^READY /m,
      then: (child) => {
        rig.update((state) => void (state.attached = [PHONE]));
        child.stdin.write('finish\n');
      },
    });

    // The run believes that all is well …
    assert.equal(run.code, 0, run.err + run.out);
    assert.equal(run.err, '');
    // … the phone's camera app-op was changed from "deny" to the emulator's "foreground" …
    assert.equal(rig.device(PHONE).cameraUidMode, 'foreground');
    assert.ok(rig.writesTo(PHONE).includes(`appops set --uid ${APP} CAMERA foreground`));
    // … and the emulator still has the camera refused.
    assert.equal(rig.device(EMULATOR).cameraUidMode, 'ignore');
  });
});
