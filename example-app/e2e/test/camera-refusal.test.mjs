// Tests of the fault injection that makes a start fail (e2e/lib/camera-refusal.mjs): which devices
// it may be done to, and that the camera app-op is put back to exactly what it was however the
// check ends. The device is simulated. Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { parseCameraUidMode, readCameraUidMode, refuseCamera, verifyTestEmulator } from '../lib/camera-refusal.mjs';
import { createCleanup } from '../lib/cleanup.mjs';
import { APP, EMULATOR_PROPS, PHONE_PROPS, initialState, memoryStore, simulatedDevice } from './fixtures/simulated-device.mjs';

const quietProcess = { on() {}, off() {}, exit() {} };
const set = (mode) => `appops set --uid ${APP} CAMERA ${mode}`;
const writes = (device) => device.state().commands.filter((command) => /^(appops set|settings (put|delete))/.test(command));

function setUp(overrides) {
  const device = simulatedDevice(memoryStore(initialState(overrides)));
  // The registry prints a failure when it happens; these tests read failures() instead.
  const cleanup = createCleanup({ processLike: quietProcess, log: () => {} });
  return { device, cleanup, serial: device.state().serial };
}

describe('verifyTestEmulator', () => {
  it('accepts a device whose serial and properties all say emulator', () => {
    const { device } = setUp();
    assert.deepEqual(verifyTestEmulator(device, 'emulator-5562'), {
      verified: true,
      reasons: [],
      facts: { serial: 'emulator-5562', bootQemu: '1', kernelQemu: '', hardware: 'ranchu', characteristics: 'emulator' },
    });
    // Older images say it with ro.kernel.qemu and goldfish, and may name more than one characteristic.
    const older = setUp({ props: { 'ro.boot.qemu': '', 'ro.kernel.qemu': '1', 'ro.hardware': 'goldfish', 'ro.build.characteristics': 'nosdcard,emulator' } });
    assert.equal(verifyTestEmulator(older.device, 'emulator-5554').verified, true);
  });

  it('refuses a phone, and says everything that is missing', () => {
    const { device } = setUp({ props: PHONE_PROPS });
    const verdict = verifyTestEmulator(device, 'R5CT30XXXXX');
    assert.equal(verdict.verified, false);
    assert.equal(verdict.reasons.length, 4);
    assert.match(verdict.reasons[0], /its serial is "R5CT30XXXXX", not emulator-<port>/);
  });

  it('refuses when any one sign is missing', () => {
    // A phone reached over the network that happens to be called like an emulator.
    assert.equal(verifyTestEmulator(setUp({ props: PHONE_PROPS }).device, 'emulator-5554').verified, false);
    // An emulator's properties behind a serial that is not an emulator's.
    assert.deepEqual(verifyTestEmulator(setUp().device, '192.168.1.20:5555').reasons, ['its serial is "192.168.1.20:5555", not emulator-<port>']);
    for (const [name, value, pattern] of [
      ['ro.boot.qemu', '0', /neither ro\.boot\.qemu \("0"\) nor ro\.kernel\.qemu \(""\) is 1/],
      ['ro.hardware', 'qcom', /ro\.hardware is "qcom"/],
      ['ro.build.characteristics', 'nosdcard', /ro\.build\.characteristics is "nosdcard"/],
      ['ro.build.characteristics', 'not-an-emulator', /does not name an emulator/],
    ]) {
      const verdict = verifyTestEmulator(setUp({ props: { ...EMULATOR_PROPS, [name]: value } }).device, 'emulator-5554');
      assert.equal(verdict.verified, false, name);
      assert.equal(verdict.reasons.length, 1, name);
      assert.match(verdict.reasons[0], pattern);
    }
    // A device that answers nothing at all.
    assert.equal(verifyTestEmulator({ tryShell: () => '' }, 'emulator-5554').verified, false);
    assert.equal(verifyTestEmulator(setUp().device, undefined).verified, false);
  });
});

describe('parseCameraUidMode', () => {
  it('reads the mode of the uid', () => {
    assert.deepEqual(parseCameraUidMode('Uid mode: CAMERA: foreground\nCAMERA: allow; time=+3m ago\n'), { readable: true, uidMode: 'foreground' });
    assert.deepEqual(parseCameraUidMode('Uid mode: CAMERA: ignore\r\n'), { readable: true, uidMode: 'ignore' });
  });

  it('knows a uid without a mode of its own from an answer that cannot be read', () => {
    assert.deepEqual(parseCameraUidMode('CAMERA: allow; time=+3m ago; duration=+1s\n'), { readable: true, uidMode: null });
    assert.deepEqual(parseCameraUidMode('No operations.\nDefault mode: allow\n'), { readable: true, uidMode: null });
    for (const text of ['', '\n', undefined, 'Error: Unknown package: x', 'error: device offline', 'Uid mode: RECORD_AUDIO: allow']) {
      assert.deepEqual(parseCameraUidMode(text), { readable: false, uidMode: null }, String(text));
    }
  });
});

describe('refuseCamera', () => {
  it('normal completion: registers the way back before the change, refuses, and puts back and reads back exactly what was there', () => {
    const { device, cleanup, serial } = setUp();
    const registered = [];
    const watching = { register: (name, undo) => (registered.push({ name, writesSoFar: writes(device).length }), cleanup.register(name, undo)) };

    const refusal = refuseCamera({ device, serial, appId: APP, cleanup: watching });

    assert.equal(refusal.refused, true);
    assert.deepEqual(refusal.before, { readable: true, uidMode: 'foreground' });
    // Nothing had been written when the way back was registered.
    assert.deepEqual(registered, [{ name: `camera app-op of ${APP}`, writesSoFar: 0 }]);
    assert.equal(device.state().cameraUidMode, 'ignore');
    assert.deepEqual(cleanup.pending(), [`camera app-op of ${APP}`]);

    const restored = refusal.restore();

    assert.deepEqual(restored, { name: `camera app-op of ${APP}`, ok: true, occasion: 'the end of the check', detail: { command: set('foreground'), before: 'foreground', after: 'foreground' } });
    assert.equal(device.state().cameraUidMode, 'foreground');
    assert.deepEqual(writes(device), [set('ignore'), set('foreground')]);
    // The end of the run has nothing left to do, and the check may ask again without a second write.
    assert.deepEqual(cleanup.runAll('the end of the run'), []);
    assert.equal(refusal.restore(), restored);
    assert.deepEqual(writes(device), [set('ignore'), set('foreground')]);
    assert.deepEqual(cleanup.failures(), []);
  });

  it('an error in the check: the registry puts the mode back although the check never did', () => {
    const { device, cleanup, serial } = setUp({ cameraUidMode: 'allow' });
    const check = () => {
      refuseCamera({ device, serial, appId: APP, cleanup });
      throw new Error('the start was not answered');
    };

    assert.throws(check, /was not answered/);
    assert.equal(device.state().cameraUidMode, 'ignore');
    const results = cleanup.runAll('an error');

    assert.equal(results.length, 1);
    assert.equal(results[0].ok, true);
    assert.equal(device.state().cameraUidMode, 'allow');
    assert.deepEqual(cleanup.failures(), []);
  });

  it('a uid without a mode of its own: put back to having none', () => {
    for (const packageHasCameraEntry of [true, false]) {
      const { device, cleanup, serial } = setUp({ cameraUidMode: null, packageHasCameraEntry });

      const refusal = refuseCamera({ device, serial, appId: APP, cleanup });
      assert.equal(refusal.refused, true);
      assert.equal(device.state().cameraUidMode, 'ignore');

      assert.deepEqual(refusal.restore().detail, { command: set('default'), before: null, after: null });
      assert.equal(device.state().cameraUidMode, null);
      assert.deepEqual(readCameraUidMode(device, APP), { readable: true, uidMode: null });
    }
  });

  it('never changes a device that is not a verified test emulator', () => {
    for (const [overrides, serial] of [
      [{ props: PHONE_PROPS }, 'R5CT30XXXXX'],
      [{ props: PHONE_PROPS }, 'emulator-5554'],
      [{}, 'R5CT30XXXXX'],
      [{ props: { ...EMULATOR_PROPS, 'ro.build.characteristics': 'nosdcard' } }, 'emulator-5554'],
    ]) {
      const { device, cleanup } = setUp(overrides);

      const refusal = refuseCamera({ device, serial, appId: APP, cleanup });

      assert.equal(refusal.refused, false);
      assert.equal(refusal.changed, false);
      assert.match(refusal.reason, /is not a verified test emulator \(.+\): nothing about it is changed/);
      assert.equal(refusal.restore(), null);
      assert.deepEqual(writes(device), []);
      // Not even the app-op was asked for.
      assert.deepEqual(device.state().commands.filter((command) => command.startsWith('appops')), []);
      assert.deepEqual(cleanup.pending(), []);
      assert.equal(device.state().cameraUidMode, 'foreground');
    }
  });

  it('failed setup: a mode that cannot be read is not changed', () => {
    const { device, cleanup, serial } = setUp({ unreadable: ['appops get'] });

    const refusal = refuseCamera({ device, serial, appId: APP, cleanup });

    assert.equal(refusal.refused, false);
    assert.equal(refusal.changed, false);
    assert.match(refusal.reason, /could not be read .*cannot be put back, so it is not changed/);
    assert.deepEqual(writes(device), []);
    assert.deepEqual(cleanup.pending(), []);
  });

  it('failed setup: a device that does not take the refusal is put back at once, and the result says so', () => {
    const { device, cleanup, serial } = setUp({ deaf: [set('ignore')] });

    const refusal = refuseCamera({ device, serial, appId: APP, cleanup });

    assert.equal(refusal.refused, false);
    assert.equal(refusal.changed, true);
    assert.match(refusal.reason, /did not take "appops set --uid \S+ CAMERA ignore": the mode is "foreground" afterwards \(it was "foreground"\)/);
    assert.equal(refusal.restored.ok, true);
    assert.equal(refusal.restore(), refusal.restored);
    assert.equal(device.state().cameraUidMode, 'foreground');
    assert.deepEqual(cleanup.pending(), []);
    assert.deepEqual(cleanup.failures(), []);
  });

  it('failed setup: a refusal that ends at another mode than "ignore" is undone and reported', () => {
    // The device answers the write with a mode of its own choosing.
    const { device, cleanup, serial } = setUp();
    const odd = { ...device, tryShell: (command) => device.tryShell(command === set('ignore') ? set('deny') : command) };

    const refusal = refuseCamera({ device: odd, serial, appId: APP, cleanup });

    assert.equal(refusal.refused, false);
    assert.match(refusal.reason, /the mode is "deny" afterwards/);
    assert.equal(device.state().cameraUidMode, 'foreground');
  });

  it('a mode that does not go back is a failure the registry keeps - when the check restores, and when the end of the run does', () => {
    const stuck = () => setUp({ deaf: [set('foreground')] });

    const byTheCheck = stuck();
    const refusal = refuseCamera({ device: byTheCheck.device, serial: byTheCheck.serial, appId: APP, cleanup: byTheCheck.cleanup });
    const restored = refusal.restore();
    assert.equal(restored.ok, false);
    assert.equal(restored.error, `the camera app-op of ${APP} is "ignore" after "${set('foreground')}"; it was "foreground" before the run changed it`);
    assert.deepEqual(byTheCheck.cleanup.failures(), [restored]);

    const byTheRun = stuck();
    refuseCamera({ device: byTheRun.device, serial: byTheRun.serial, appId: APP, cleanup: byTheRun.cleanup });
    byTheRun.cleanup.runAll('the end of the run');
    assert.equal(byTheRun.cleanup.failures().length, 1);
    assert.match(byTheRun.cleanup.failures()[0].error, /is "ignore" after/);
  });

  it('a mode that cannot be read back after it was put back is a failure too', () => {
    const { device, cleanup, serial } = setUp();
    let reads = 0;
    // The device answers `appops get` twice - before the change and after it - and then no more.
    const goesSilent = { tryShell: (command) => (command.startsWith('appops get') && ++reads > 2 ? '' : device.tryShell(command)) };

    const refusal = refuseCamera({ device: goesSilent, serial, appId: APP, cleanup });
    assert.equal(refusal.refused, true);
    const restored = refusal.restore();

    assert.equal(restored.ok, false);
    assert.equal(restored.error, `the camera app-op of ${APP} is unreadable after "${set('foreground')}"; it was "foreground" before the run changed it`);
    assert.deepEqual(cleanup.failures(), [restored]);
  });

  it('a mode that could not be put back is not taken for the original by the next refusal of the same run: the camera is not refused again', () => {
    // The device does not act on the first command that would put the mode back.
    const { device, cleanup, serial } = setUp({ deafOnce: [set('foreground')] });
    const first = refuseCamera({ device, serial, appId: APP, cleanup });
    assert.equal(first.restore().ok, false);
    assert.equal(device.state().cameraUidMode, 'ignore');
    const writesBefore = writes(device).length;

    // Later in the same run: the refusal is asked for again.
    const second = refuseCamera({ device, serial, appId: APP, cleanup });

    // "ignore" is what is there now, not what was there before the run: nothing is read as the
    // original, nothing is written, and nothing is registered that could "restore" to it.
    assert.equal(second.refused, false);
    assert.equal(second.changed, false);
    assert.match(second.reason, /was not put back earlier in this run \(the camera app-op of \S+ is "ignore" after .*it was "foreground" before the run changed it\): what it is now is not what it was before the run, so the camera is not refused again/);
    assert.equal(second.restore(), null);
    assert.equal(writes(device).length, writesBefore);
    assert.deepEqual(cleanup.pending(), []);
    // The failure stays the one failure of the run, for its report.
    assert.equal(cleanup.failures().length, 1);
    assert.equal(cleanup.failures()[0].occasion, 'the end of the check');
    // Another app's app-op is another entry: not held back by this one.
    assert.equal(cleanup.failures().some((failure) => failure.name === 'camera app-op of another.app'), false);
  });

  it('a pinned device that is no longer the one the run chose is not refused: nothing is read from it or written to it', () => {
    const { device, cleanup, serial } = setUp();
    const gone = {
      ...device,
      assertStillTarget: () => {
        throw new Error('the device that answers as emulator-5554 is not the one this run was pinned to (its boot id is b, it was a); nothing is written to it');
      },
    };

    const refusal = refuseCamera({ device: gone, serial, appId: APP, cleanup });

    assert.equal(refusal.refused, false);
    assert.equal(refusal.changed, false);
    assert.match(refusal.reason, /is not the one this run was pinned to .*: nothing about it is changed$/);
    assert.deepEqual(device.state().commands.filter((command) => command.startsWith('appops')), []);
    assert.deepEqual(cleanup.pending(), []);
  });

  it('a pinned device that stops being the one the mode was read from is not written to when the mode is put back: a failure that says what the mode was', () => {
    for (const [why, by] of [
      ['the device emulator-5554 this run was pinned to does not answer any more (adb -s emulator-5554: error: device not found); no other device is used in its place', 'check'],
      ['the device that answers as emulator-5554 is not the one this run was pinned to (its boot id is b, it was a); nothing is written to it', 'run'],
    ]) {
      const { device, cleanup, serial } = setUp();
      let still = true;
      const pinned = {
        ...device,
        assertStillTarget: () => {
          if (!still) {
            throw new Error(why);
          }
        },
      };
      const refusal = refuseCamera({ device: pinned, serial, appId: APP, cleanup });
      assert.equal(refusal.refused, true);
      const commandsBefore = device.state().commands.length;

      still = false;
      const restored = by === 'check' ? refusal.restore() : cleanup.runAll('the end of the run')[0];

      assert.equal(restored.ok, false, by);
      assert.equal(restored.error, `the camera app-op of ${APP} was not put back (it was "foreground" before the run changed it): ${why}`);
      // Not one command more went to whatever answers now.
      assert.equal(device.state().commands.length, commandsBefore, by);
      assert.deepEqual(cleanup.failures(), [restored], by);
    }
  });

  it('says why the mode could not be read back when the device knows', () => {
    const { device, cleanup, serial } = setUp();
    let reads = 0;
    const goesSilent = { tryShell: (command) => (command.startsWith('appops get') && ++reads > 2 ? '' : device.tryShell(command)), whyNoAnswer: () => 'adb -s emulator-5554: error: device offline' };

    const restored = refuseCamera({ device: goesSilent, serial, appId: APP, cleanup }).restore();

    assert.equal(restored.error, `the camera app-op of ${APP} is unreadable (adb -s emulator-5554: error: device offline) after "${set('foreground')}"; it was "foreground" before the run changed it`);
  });
});
