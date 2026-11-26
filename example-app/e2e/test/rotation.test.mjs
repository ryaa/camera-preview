// Tests of the rotation-settings guard (e2e/lib/rotation.mjs). Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { rememberRotation, restoreOnSignals } from '../lib/rotation.mjs';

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
    const { restore } = rememberRotation(device);
    assert.deepEqual(restore(), []);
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

    remove();
    assert.deepEqual(Object.keys(handlers), []);
  });
});
