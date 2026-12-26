// Tests of the rotation-settings guard (e2e/lib/rotation.mjs). Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { createCleanup } from '../lib/cleanup.mjs';
import { rememberRotation, restoreOnSignals, restoreRotationVerified } from '../lib/rotation.mjs';

/** A device whose two settings are held in an object; every command is recorded. */
function fakeDevice(settings) {
  const commands = [];
  return {
    commands,
    settings,
    tryShell(command) {
      commands.push(command);
      const get = /^settings get system (\w+)$/.exec(command);
      if (get) {
        return get[1] in settings ? String(settings[get[1]]) : 'null';
      }
      const put = /^settings put system (\w+) (\d+)$/.exec(command);
      if (put) {
        settings[put[1]] = Number(put[2]);
        return '';
      }
      const remove = /^settings delete system (\w+)$/.exec(command);
      if (remove) {
        delete settings[remove[1]];
        return '';
      }
      return '';
    },
  };
}

describe('rememberRotation', () => {
  it('puts automatic rotation and the rotation back as they were, the rotation first', () => {
    const device = fakeDevice({ accelerometer_rotation: 1, user_rotation: 0 });
    const { original, restore } = rememberRotation(device);
    assert.deepEqual(original, { accelerometer_rotation: '1', user_rotation: '0' });

    // What a run does.
    device.tryShell('settings put system accelerometer_rotation 0');
    device.tryShell('settings put system user_rotation 3');
    assert.deepEqual(device.settings, { accelerometer_rotation: 0, user_rotation: 3 });

    assert.deepEqual(restore(), ['settings put system user_rotation 0', 'settings put system accelerometer_rotation 1']);
    assert.deepEqual(device.settings, { accelerometer_rotation: 1, user_rotation: 0 });
  });

  it('restores once, however often it is asked', () => {
    const device = fakeDevice({ accelerometer_rotation: 1, user_rotation: 1 });
    const { restore } = rememberRotation(device);
    device.tryShell('settings put system user_rotation 0');
    restore();
    device.tryShell('settings put system user_rotation 2'); // somebody else's change, afterwards
    assert.deepEqual(restore(), []);
    assert.equal(device.settings.user_rotation, 2);
  });

  it('removes a setting that did not exist before the run', () => {
    const device = fakeDevice({ accelerometer_rotation: 0 });
    const { original, restore } = rememberRotation(device);
    assert.equal(original.user_rotation, 'null');
    device.tryShell('settings put system user_rotation 1');

    restore();

    assert.deepEqual(device.settings, { accelerometer_rotation: 0 });
  });

  it('leaves a setting alone when it could not be read', () => {
    const device = { commands: [], tryShell: (command) => (device.commands.push(command), '') };
    const { restore, verify } = rememberRotation(device);
    assert.deepEqual(restore(), []);
    // What was never known cannot be found wrong.
    assert.deepEqual(verify(), []);
  });

  it('reads the settings back: nothing to say when they are as they were', () => {
    const device = fakeDevice({ accelerometer_rotation: 1, user_rotation: 0 });
    const { restore, verify } = rememberRotation(device);
    device.tryShell('settings put system accelerometer_rotation 0');
    device.tryShell('settings put system user_rotation 3');

    assert.deepEqual(verify(), ['accelerometer_rotation is 0, it was 1 before the run', 'user_rotation is 3, it was 0 before the run']);
    restore();
    assert.deepEqual(verify(), []);
  });

  it('reads the settings back: a setting that did not exist before has to be gone again', () => {
    const device = fakeDevice({ accelerometer_rotation: 0 });
    const { restore, verify } = rememberRotation(device);
    device.tryShell('settings put system user_rotation 1');

    assert.deepEqual(verify(), ['user_rotation is 1, it was null before the run']);
    restore();
    assert.deepEqual(verify(), []);
  });
});

describe('rememberRotation for a run that is about to write the settings (strict)', () => {
  const writes = (device) => device.commands.filter((command) => /^settings (put|delete) /.test(command));
  /** A device that answers `settings get system <key>` for the given keys with `answer`, whatever the setting holds. */
  const answering = (settings, answers) => {
    const device = fakeDevice(settings);
    const act = device.tryShell;
    device.tryShell = (command) => {
      const get = /^settings get system (\w+)$/.exec(command);
      return get && get[1] in answers ? (device.commands.push(command), answers[get[1]]) : act(command);
    };
    return device;
  };
  /** What android-camerax.mjs does: remember, and only then turn automatic rotation off and the display. */
  const run = (device) => {
    const rotation = rememberRotation(device, { strict: true });
    device.tryShell('settings put system accelerometer_rotation 0');
    device.tryShell('settings put system user_rotation 1');
    return rotation;
  };

  it('refuses before anything is written when either setting cannot be read - each one on its own', () => {
    for (const [key, other] of [
      ['accelerometer_rotation', 'user_rotation'],
      ['user_rotation', 'accelerometer_rotation'],
    ]) {
      // The read answers nothing: adb failed, the device is gone. The other setting reads well.
      const device = answering({ accelerometer_rotation: 1, user_rotation: 0 }, { [key]: '' });

      assert.throws(
        () => run(device),
        (error) => {
          assert.match(error.message, /^the rotation settings of the device cannot be put back after the run, so the run does not change them: /);
          assert.ok(error.message.includes(`${key} could not be read (settings get system ${key} answered nothing)`), error.message);
          assert.ok(!error.message.includes(`${other} could not be read`), error.message);
          assert.match(error.message, /\. Nothing about the device was changed$/);
          return true;
        },
        key,
      );
      // Not one write: automatic rotation is as it was.
      assert.deepEqual(writes(device), [], key);
      assert.deepEqual(device.settings, { accelerometer_rotation: 1, user_rotation: 0 }, key);
      // Both were asked for, so that the message names everything that is wrong at once.
      assert.deepEqual(device.commands, ['settings get system accelerometer_rotation', 'settings get system user_rotation'], key);
    }
  });

  it('names both settings when neither can be read, with why adb gave no answer when the device knows', () => {
    const device = answering({ accelerometer_rotation: 1, user_rotation: 0 }, { accelerometer_rotation: '', user_rotation: '' });
    device.whyNoAnswer = () => 'adb -s emulator-5554: error: device offline';

    assert.throws(
      () => run(device),
      /accelerometer_rotation could not be read \(settings get system accelerometer_rotation answered nothing: adb -s emulator-5554: error: device offline\); user_rotation could not be read \(settings get system user_rotation answered nothing: adb -s emulator-5554: error: device offline\)/,
    );
    assert.deepEqual(writes(device), []);
  });

  it('refuses a value that is no value of the setting - each setting on its own', () => {
    for (const [key, value, said] of [
      ['accelerometer_rotation', 'on', 'accelerometer_rotation is "on", which is no value of that setting'],
      ['accelerometer_rotation', '2', 'accelerometer_rotation is "2", which is no value of that setting'],
      ['accelerometer_rotation', '-1', 'accelerometer_rotation is "-1", which is no value of that setting'],
      ['accelerometer_rotation', 'Exception occurred while executing', 'accelerometer_rotation is "Exception occurred while executing", which is no value of that setting'],
      ['user_rotation', '7', 'user_rotation is "7", which is no value of that setting'],
      ['user_rotation', '4', 'user_rotation is "4", which is no value of that setting'],
      ['user_rotation', '1.5', 'user_rotation is "1.5", which is no value of that setting'],
      ['user_rotation', 'error: closed', 'user_rotation is "error: closed", which is no value of that setting'],
    ]) {
      const device = answering({ accelerometer_rotation: 1, user_rotation: 0 }, { [key]: `${value}\n` });

      assert.throws(() => run(device), (error) => error.message.includes(said) && /Nothing about the device was changed$/.test(error.message), `${key}=${value}`);
      assert.deepEqual(writes(device), [], `${key}=${value}`);
      assert.deepEqual(device.settings, { accelerometer_rotation: 1, user_rotation: 0 }, `${key}=${value}`);
    }
  });

  it('accepts every value a setting can hold', () => {
    for (const [accelerometer, user] of [
      [0, 0],
      [1, 3],
      [0, 2],
      [1, 1],
    ]) {
      const device = fakeDevice({ accelerometer_rotation: accelerometer, user_rotation: user });
      const rotation = rememberRotation(device, { strict: true });
      assert.deepEqual(rotation.original, { accelerometer_rotation: String(accelerometer), user_rotation: String(user) });
    }
  });

  it('takes "null" for what it is - a setting that does not exist, which Android answers and adb did not fail at - and removes the setting again', () => {
    for (const settings of [{ accelerometer_rotation: 1 }, { user_rotation: 2 }, {}]) {
      const device = fakeDevice({ ...settings });
      const rotation = run(device);
      assert.deepEqual(device.settings, { accelerometer_rotation: 0, user_rotation: 1 });

      restoreRotationVerified(rotation)();

      // Exactly what was there: a setting that was absent is absent again, not 0.
      assert.deepEqual(device.settings, settings, JSON.stringify(settings));
      const absent = ['user_rotation', 'accelerometer_rotation'].filter((key) => !(key in settings));
      assert.deepEqual(
        writes(device)
          .slice(2)
          .filter((command) => command.startsWith('settings delete')),
        absent.map((key) => `settings delete system ${key}`),
        JSON.stringify(settings),
      );
    }
  });

  it('leaves the reading of a run that does not ask for it as it was: nothing thrown, an unread setting left alone', () => {
    const device = answering({ accelerometer_rotation: 1, user_rotation: 0 }, { accelerometer_rotation: '' });

    const rotation = rememberRotation(device);
    assert.deepEqual(rotation.original, { accelerometer_rotation: '', user_rotation: '0' });
    device.tryShell('settings put system user_rotation 1');

    assert.deepEqual(rotation.restore(), ['settings put system user_rotation 0']);
    assert.deepEqual(rememberRotation(device, {}).original, { accelerometer_rotation: '', user_rotation: '0' });
    assert.deepEqual(rememberRotation(device, { strict: false }).original, { accelerometer_rotation: '', user_rotation: '0' });
  });
});

describe('rememberRotation on a device that is pinned (lib/adb.mjs)', () => {
  it('writes nothing back when the device that answers is not the one that was read, and can be asked again when it is back', () => {
    const device = fakeDevice({ accelerometer_rotation: 1, user_rotation: 0 });
    let still = true;
    device.assertStillTarget = () => {
      if (!still) {
        throw new Error('the device emulator-5554 this run was pinned to does not answer any more (adb -s emulator-5554: error: device not found); no other device is used in its place');
      }
    };
    const rotation = rememberRotation(device, { strict: true });
    device.tryShell('settings put system accelerometer_rotation 0');
    device.tryShell('settings put system user_rotation 1');
    const before = device.commands.length;

    still = false;
    assert.throws(() => rotation.restore(), /does not answer any more .*no other device is used in its place/);
    assert.throws(restoreRotationVerified(rotation), /^Error: the rotation settings were not restored: the device emulator-5554 this run was pinned to does not answer any more/);
    // Nothing was sent: no write, and no read to "verify" on whatever answers now.
    assert.equal(device.commands.length, before);

    // The refusal did not use the one restoration up.
    still = true;
    assert.deepEqual(rotation.restore(), ['settings put system user_rotation 0', 'settings put system accelerometer_rotation 1']);
    assert.deepEqual(device.settings, { accelerometer_rotation: 1, user_rotation: 0 });
  });

  it('says why a setting could not be read back when the device knows', () => {
    const device = fakeDevice({ accelerometer_rotation: 1, user_rotation: 0 });
    const rotation = rememberRotation(device, { strict: true });
    const act = device.tryShell;
    device.tryShell = (command) => (command.startsWith('settings get') ? '' : act(command));
    device.whyNoAnswer = () => 'adb -s emulator-5554: error: device offline';

    assert.throws(restoreRotationVerified(rotation), /accelerometer_rotation is unreadable \(adb -s emulator-5554: error: device offline\), it was 1 before the run/);
  });
});

describe('restoreRotationVerified', () => {
  /** A device that reads and records like the fake one, and does not act on the commands that match. */
  const deafTo = (settings, pattern) => {
    const device = fakeDevice(settings);
    const act = device.tryShell;
    device.tryShell = (command) => (pattern.test(command) ? (device.commands.push(command), '') : act(command));
    return device;
  };

  it('restores, reads back and says what it issued', () => {
    const device = fakeDevice({ accelerometer_rotation: 1, user_rotation: 0 });
    const rotation = rememberRotation(device);
    device.tryShell('settings put system accelerometer_rotation 0');
    device.tryShell('settings put system user_rotation 1');

    assert.deepEqual(restoreRotationVerified(rotation)(), { commands: ['settings put system user_rotation 0', 'settings put system accelerometer_rotation 1'] });
    assert.deepEqual(device.settings, { accelerometer_rotation: 1, user_rotation: 0 });
    assert.deepEqual(device.commands.slice(-2), ['settings get system accelerometer_rotation', 'settings get system user_rotation']);
  });

  it('throws when a setting is not what it was afterwards, so that the registry records it', () => {
    const device = deafTo({ accelerometer_rotation: 1, user_rotation: 0 }, /^settings put system accelerometer_rotation 1$/);
    const rotation = rememberRotation(device);
    device.tryShell('settings put system accelerometer_rotation 0');
    device.tryShell('settings put system user_rotation 1');
    const cleanup = createCleanup({ processLike: { on() {}, off() {}, exit() {} }, log: () => {} });
    cleanup.register('display rotation settings', restoreRotationVerified(rotation));

    cleanup.runAll('the end of the run');

    assert.deepEqual(cleanup.failures(), [
      { name: 'display rotation settings', ok: false, occasion: 'the end of the run', error: 'the rotation settings were not restored: accelerometer_rotation is 0, it was 1 before the run' },
    ]);
    // The other setting was put back all the same.
    assert.equal(device.settings.user_rotation, 0);
  });

  it('throws when a setting cannot be read back', () => {
    const device = fakeDevice({ accelerometer_rotation: 1, user_rotation: 0 });
    const rotation = rememberRotation(device);
    const act = device.tryShell;
    device.tryShell = (command) => (command.startsWith('settings get') ? '' : act(command));

    assert.throws(restoreRotationVerified(rotation), /accelerometer_rotation is unreadable, it was 1 before the run; user_rotation is unreadable, it was 0 before the run/);
  });
});

describe('restoreOnSignals', () => {
  it('restores and exits when the run is interrupted, and can be taken off again', () => {
    const handlers = {};
    const exits = [];
    const processLike = {
      on: (signal, handler) => (handlers[signal] = handler),
      off: (signal) => delete handlers[signal],
      exit: (code) => exits.push(code),
    };
    let restored = 0;
    const remove = restoreOnSignals(() => restored++, processLike);

    handlers.SIGINT();
    assert.equal(restored, 1);
    assert.deepEqual(exits, [130]);
    handlers.SIGTERM();
    assert.deepEqual(exits, [130, 143]);
    // Through the registry: restored once, whatever comes after the first signal.
    assert.equal(restored, 1);

    remove();
    assert.deepEqual(Object.keys(handlers), []);
  });
});
