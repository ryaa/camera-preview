// Tests of the clean-up registry (e2e/lib/cleanup.mjs): what a run changes about a device is put
// back however the run ends. The last group sends real signals to a real child process that stands
// in for a run, against a simulated device kept in a file. Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { afterEach, beforeEach, describe, it } from 'node:test';
import { fileURLToPath } from 'node:url';

import { createCleanup } from '../lib/cleanup.mjs';
import { APP, initialState } from './fixtures/simulated-device.mjs';

const here = dirname(fileURLToPath(import.meta.url));

/** A process that only records: the handlers it was given and the codes it was asked to exit with. */
function fakeProcess() {
  const handlers = {};
  const exits = [];
  return { handlers, exits, on: (signal, handler) => void (handlers[signal] = handler), off: (signal) => void delete handlers[signal], exit: (code) => void exits.push(code) };
}

describe('createCleanup', () => {
  it('runs what was registered in the reverse order, each once, and keeps what each did', () => {
    const cleanup = createCleanup({ processLike: fakeProcess() });
    const order = [];
    cleanup.register('first', () => void order.push('first'));
    cleanup.register('second', () => (order.push('second'), { put: 'back' }));

    assert.deepEqual(cleanup.pending(), ['first', 'second']);
    const results = cleanup.runAll('the end of the run');

    assert.deepEqual(order, ['second', 'first']);
    assert.deepEqual(results, [
      { name: 'second', ok: true, occasion: 'the end of the run', detail: { put: 'back' } },
      { name: 'first', ok: true, occasion: 'the end of the run', detail: null },
    ]);
    assert.deepEqual(cleanup.pending(), []);
    // A second end - the `finally` after the normal end - finds nothing to do.
    assert.deepEqual(cleanup.runAll('the end of the process'), []);
    assert.deepEqual(order, ['second', 'first']);
    assert.deepEqual(cleanup.failures(), []);
  });

  it('lets a step undo its own change early; the end of the run does not undo it again', () => {
    const cleanup = createCleanup({ processLike: fakeProcess() });
    let undone = 0;
    const entry = cleanup.register('camera app-op', () => ++undone);

    assert.equal(entry.isDone(), false);
    assert.deepEqual(entry.run('the end of the check'), { name: 'camera app-op', ok: true, occasion: 'the end of the check', detail: 1 });
    // Asked again, it answers with the first result and does nothing.
    assert.deepEqual(entry.run('once more'), { name: 'camera app-op', ok: true, occasion: 'the end of the check', detail: 1 });
    assert.equal(entry.isDone(), true);
    assert.deepEqual(cleanup.runAll(), []);
    assert.equal(undone, 1);
  });

  it('records an undo that throws as a failure, runs the others all the same, and never tries it twice', () => {
    const cleanup = createCleanup({ processLike: fakeProcess(), log: () => {} });
    const order = [];
    let attempts = 0;
    cleanup.register('rotation', () => void order.push('rotation'));
    cleanup.register('camera app-op', () => {
      attempts += 1;
      throw new Error('the mode is "ignore" after it was put back');
    });
    cleanup.register('later', () => void order.push('later'));

    const results = cleanup.runAll('an error');

    assert.deepEqual(order, ['later', 'rotation']);
    assert.deepEqual(results.map((result) => result.ok), [true, false, true]);
    assert.deepEqual(cleanup.failures(), [{ name: 'camera app-op', ok: false, occasion: 'an error', error: 'the mode is "ignore" after it was put back' }]);
    cleanup.runAll('the end of the process');
    assert.equal(attempts, 1);
    assert.equal(cleanup.failures().length, 1);
  });

  it('covers a setup that fails half way: what was registered before the failure is undone, what was never registered is not', () => {
    const cleanup = createCleanup({ processLike: fakeProcess() });
    const undone = [];
    const setUp = () => {
      cleanup.register('rotation', () => void undone.push('rotation'));
      // The change that belongs to it is made here; the next step fails before it registers anything.
      throw new Error('the device did not take the rotation');
    };

    assert.throws(setUp, /did not take the rotation/);
    cleanup.runAll('a failed setup');

    assert.deepEqual(undone, ['rotation']);
    assert.deepEqual(cleanup.failures(), []);
  });

  it('on SIGINT and on SIGTERM runs everything that is pending and then ends the process with 130 or 143', () => {
    for (const [signal, code] of [
      ['SIGINT', 130],
      ['SIGTERM', 143],
    ]) {
      const processLike = fakeProcess();
      const cleanup = createCleanup({ processLike, log: () => {} });
      const order = [];
      cleanup.installSignalHandlers();
      cleanup.register('rotation', () => void order.push('rotation'));
      cleanup.register('camera app-op', () => void order.push('camera app-op'));

      processLike.handlers[signal]();

      assert.deepEqual(order, ['camera app-op', 'rotation'], signal);
      assert.deepEqual(processLike.exits, [code], signal);
      assert.deepEqual(cleanup.results().map((result) => result.occasion), [signal, signal]);
      // A second signal while the first is handled: nothing is left to run, the process still ends.
      processLike.handlers.SIGTERM();
      assert.deepEqual(order, ['camera app-op', 'rotation'], signal);
      assert.deepEqual(processLike.exits, [code, 143], signal);
    }
  });

  it('says on a signal what could not be put back, and still ends with the signal\'s code', () => {
    const processLike = fakeProcess();
    const said = [];
    const cleanup = createCleanup({ processLike, log: (line) => said.push(line) });
    cleanup.installSignalHandlers();
    cleanup.register('camera app-op of an.app', () => {
      throw new Error('the mode is "ignore"; it was "foreground"');
    });

    processLike.handlers.SIGINT();

    assert.deepEqual(said, ['cleanup FAILED on SIGINT: camera app-op of an.app: the mode is "ignore"; it was "foreground"']);
    assert.deepEqual(processLike.exits, [130]);
    assert.equal(cleanup.failures().length, 1);
  });

  it('says what could not be put back the moment it fails, whoever ran the entry and long before the run ends', () => {
    const said = [];
    const cleanup = createCleanup({ processLike: fakeProcess(), log: (line) => said.push(line) });
    const entry = cleanup.register('camera app-op of an.app', () => {
      throw new Error('the mode is "ignore"; it was "foreground"');
    });
    cleanup.register('rotation', () => {
      throw new Error('user_rotation is 1, it was 0 before the run');
    });

    // A check undoes its own change at its end, and cannot.
    assert.equal(entry.run('the end of the check').ok, false);
    assert.deepEqual(said, ['cleanup FAILED (the end of the check): camera app-op of an.app: the mode is "ignore"; it was "foreground"']);
    // Asked again, the entry does not run again and nothing is said twice.
    entry.run('once more');
    assert.equal(said.length, 1);

    cleanup.runAll('the end of the run');
    assert.deepEqual(said.slice(1), ['cleanup FAILED (the end of the run): rotation: user_rotation is 1, it was 0 before the run']);
  });

  it('on a signal says again what an entry that ran earlier could not put back - the run ends before its report', () => {
    for (const [signal, code] of [
      ['SIGINT', 130],
      ['SIGTERM', 143],
    ]) {
      const processLike = fakeProcess();
      const said = [];
      const order = [];
      const cleanup = createCleanup({ processLike, log: (line) => said.push(line) });
      cleanup.installSignalHandlers();
      cleanup.register('rotation', () => void order.push('rotation'));
      let attempts = 0;
      const appOp = cleanup.register('camera app-op of an.app', () => {
        attempts += 1;
        throw new Error('the mode is "ignore"; it was "foreground"');
      });
      cleanup.register('later', () => void order.push('later'));

      // The check ends and cannot put the mode back; the entry is done, and failed.
      appOp.run('the end of the check');
      said.length = 0;

      processLike.handlers[signal]();

      // The pending entries ran, the last registered first; the failed one was not tried again.
      assert.deepEqual(order, ['later', 'rotation'], signal);
      assert.equal(attempts, 1, signal);
      assert.deepEqual(said, [`cleanup FAILED before ${signal} (the end of the check) and is still not put back: camera app-op of an.app: the mode is "ignore"; it was "foreground"`], signal);
      assert.deepEqual(processLike.exits, [code], signal);

      // A second signal while the first is handled has nothing to run and nothing to say again.
      processLike.handlers.SIGTERM();
      assert.equal(said.length, 1, signal);
      assert.deepEqual(processLike.exits, [code, 143], signal);
    }
  });

  it('on a signal says each failure once: the earlier ones as earlier, those of the signal\'s own entries as its own', () => {
    const processLike = fakeProcess();
    const said = [];
    const cleanup = createCleanup({ processLike, log: (line) => said.push(line) });
    cleanup.installSignalHandlers();
    cleanup.register('rotation', () => {
      throw new Error('user_rotation is unreadable, it was 0 before the run');
    });
    cleanup
      .register('camera app-op of an.app', () => {
        throw new Error('the mode is "ignore"; it was "foreground"');
      })
      .run('the refusal that did not take');

    processLike.handlers.SIGINT();

    assert.deepEqual(said, [
      'cleanup FAILED (the refusal that did not take): camera app-op of an.app: the mode is "ignore"; it was "foreground"',
      'cleanup FAILED on SIGINT: rotation: user_rotation is unreadable, it was 0 before the run',
      'cleanup FAILED before SIGINT (the refusal that did not take) and is still not put back: camera app-op of an.app: the mode is "ignore"; it was "foreground"',
    ]);
    assert.deepEqual(processLike.exits, [130]);
    assert.equal(cleanup.failures().length, 2);
  });

  it('takes its handlers off again, and installs them once', () => {
    const processLike = fakeProcess();
    const cleanup = createCleanup({ processLike });
    const remove = cleanup.installSignalHandlers();
    const installed = { ...processLike.handlers };

    cleanup.installSignalHandlers();
    assert.deepEqual(processLike.handlers, installed);
    remove();
    assert.deepEqual(processLike.handlers, {});
  });
});

describe('a run that is sent a signal while the camera is refused (a child process, a simulated device in a file)', () => {
  let dir;
  let stateFile;
  beforeEach(() => {
    dir = mkdtempSync(join(tmpdir(), 'cph-cleanup-test-'));
    stateFile = join(dir, 'device.json');
  });
  afterEach(() => rmSync(dir, { recursive: true, force: true }));

  /** Starts the stand-in for a run, waits until it has changed the device, sends the signal and waits for its end. */
  function interrupted(pattern, signal, state = initialState()) {
    writeFileSync(stateFile, JSON.stringify(state));
    return new Promise((resolve, reject) => {
      const child = spawn(process.execPath, [join(here, 'fixtures', 'cleanup-signal-child.mjs'), stateFile, pattern], { stdio: ['ignore', 'pipe', 'pipe'] });
      let out = '';
      let err = '';
      let during = null;
      const timer = setTimeout(() => {
        child.kill('SIGKILL');
        reject(new Error(`the child did not end; stdout: ${out}; stderr: ${err}`));
      }, 20_000);
      child.stdout.on('data', (chunk) => {
        out += chunk;
        if (during === null && /^READY .*\n/m.test(out)) {
          during = JSON.parse(readFileSync(stateFile, 'utf8'));
          child.kill(signal);
        }
      });
      child.stderr.on('data', (chunk) => (err += chunk));
      child.on('error', reject);
      child.on('exit', (code, killedBy) => {
        clearTimeout(timer);
        resolve({ code, killedBy, out, err, during, after: JSON.parse(readFileSync(stateFile, 'utf8')) });
      });
    });
  }

  for (const [signal, code] of [
    ['SIGINT', 130],
    ['SIGTERM', 143],
  ]) {
    it(`${signal}: the camera app-op and both rotation settings are back to exactly what they were; exit code ${code}`, async () => {
      const run = await interrupted('registry', signal);

      // While it ran, the device was changed - otherwise the rest would show nothing.
      assert.match(run.out, /READY \{"refused":true\}/);
      assert.equal(run.during.cameraUidMode, 'ignore');
      assert.deepEqual(run.during.settings, { accelerometer_rotation: '0', user_rotation: '1' });

      assert.equal(run.code, code);
      assert.equal(run.killedBy, null);
      assert.equal(run.after.cameraUidMode, 'foreground');
      assert.deepEqual(run.after.settings, { accelerometer_rotation: '1', user_rotation: '0' });
      assert.equal(run.err, '');
      // Put back in the reverse order and read back: the app-op first, then the rotation.
      const afterTheSignal = run.after.commands.slice(run.during.commands.length);
      assert.deepEqual(afterTheSignal, [
        `appops set --uid ${APP} CAMERA foreground`,
        `appops get ${APP} CAMERA`,
        'settings put system user_rotation 0',
        'settings put system accelerometer_rotation 1',
        'settings get system accelerometer_rotation',
        'settings get system user_rotation',
      ]);
    });

    it(`${signal}: a uid that had no mode of its own has none again, and a rotation setting that did not exist is removed`, async () => {
      const run = await interrupted('registry', signal, initialState({ cameraUidMode: null, settings: { accelerometer_rotation: '1' } }));

      assert.equal(run.during.cameraUidMode, 'ignore');
      assert.equal(run.code, code);
      assert.equal(run.after.cameraUidMode, null);
      assert.deepEqual(run.after.settings, { accelerometer_rotation: '1' });
      assert.ok(run.after.commands.includes(`appops set --uid ${APP} CAMERA default`));
      assert.equal(run.err, '');
    });

    it(`${signal}: a camera app-op that does not go back is said on stderr; the rotation is restored all the same; exit code ${code}`, async () => {
      const run = await interrupted('registry', signal, initialState({ deaf: [`appops set --uid ${APP} CAMERA foreground`] }));

      assert.equal(run.code, code);
      assert.equal(run.after.cameraUidMode, 'ignore');
      assert.match(run.err, new RegExp(`cleanup FAILED on ${signal}: camera app-op of ${APP.replaceAll('.', '\\.')}: the camera app-op of \\S+ is "ignore" after .*; it was "foreground" before the run changed it`));
      assert.deepEqual(run.after.settings, { accelerometer_rotation: '1', user_rotation: '0' });
    });

    it(`${signal}: a run that only has a \`finally\` around the check and handlers that exit leaves the camera refused (what this rig is for)`, async () => {
      const run = await interrupted('finally-only', signal);

      assert.equal(run.code, code);
      // The rotation was restored by the handler; the `finally` that held the app-op never ran.
      assert.deepEqual(run.after.settings, { accelerometer_rotation: '1', user_rotation: '0' });
      assert.equal(run.after.cameraUidMode, 'ignore');
    });
  }
});

describe('a run that is sent a signal after a check could not put the camera app-op back (a child process, a simulated device in a file)', () => {
  let dir;
  let stateFile;
  beforeEach(() => {
    dir = mkdtempSync(join(tmpdir(), 'cph-cleanup-test-'));
    stateFile = join(dir, 'device.json');
  });
  afterEach(() => rmSync(dir, { recursive: true, force: true }));

  /** Starts the stand-in, waits until the check has ended (and failed to restore), sends the signal and waits for the end. */
  function interrupted(path, signal, state) {
    writeFileSync(stateFile, JSON.stringify(state));
    return new Promise((resolve, reject) => {
      const child = spawn(process.execPath, [join(here, 'fixtures', 'failed-restore-child.mjs'), stateFile, path], { stdio: ['ignore', 'pipe', 'pipe'] });
      let out = '';
      let err = '';
      let during = null;
      const timer = setTimeout(() => {
        child.kill('SIGKILL');
        reject(new Error(`the child did not end; stdout: ${out}; stderr: ${err}`));
      }, 20_000);
      child.stdout.on('data', (chunk) => {
        out += chunk;
        if (during === null && /^READY .*\n/m.test(out)) {
          during = { state: JSON.parse(readFileSync(stateFile, 'utf8')), err };
          child.kill(signal);
        }
      });
      child.stderr.on('data', (chunk) => (err += chunk));
      child.on('error', reject);
      child.on('exit', (code, killedBy) => {
        clearTimeout(timer);
        resolve({ code, killedBy, out, err, during, after: JSON.parse(readFileSync(stateFile, 'utf8')) });
      });
    });
  }
  const restore = `appops set --uid ${APP} CAMERA foreground`;
  const app = APP.replaceAll('.', '\\.');

  for (const [signal, code] of [
    ['SIGINT', 130],
    ['SIGTERM', 143],
  ]) {
    it(`${signal}, the refusal took and the check's own restoration was not acted on: the signal says that the app-op is still not put back; exit code ${code}`, async () => {
      // The device does not act on the first command that would put the mode back.
      const run = await interrupted('normal', signal, initialState({ deafOnce: [restore] }));

      assert.match(run.out, /READY \{"refused":true,"restoredOk":false\}/);
      assert.equal(run.during.state.cameraUidMode, 'ignore');
      assert.equal(run.code, code);
      assert.equal(run.killedBy, null);
      // The app-op is still refused when the process is gone - and the process said so before it went.
      assert.equal(run.after.cameraUidMode, 'ignore');
      assert.match(run.err, new RegExp(`cleanup FAILED before ${signal} \\(the end of the check\\) and is still not put back: camera app-op of ${app}: the camera app-op of ${app} is "ignore" after "${restore}"; it was "foreground" before the run changed it`));
      // It was said when it happened, too.
      assert.match(run.during.err, new RegExp(`^cleanup FAILED \\(the end of the check\\): camera app-op of ${app}: `, 'm'));
      // One attempt: the entry that failed is not run a second time by the signal.
      assert.equal(run.after.commands.filter((command) => command === restore).length, 1);
      // What was still pending is put back and read back, as before: the rotation, rotation first.
      assert.deepEqual(run.after.settings, { accelerometer_rotation: '1', user_rotation: '0' });
      assert.deepEqual(run.after.commands.slice(run.during.state.commands.length), [
        'settings put system user_rotation 0',
        'settings put system accelerometer_rotation 1',
        'settings get system accelerometer_rotation',
        'settings get system user_rotation',
      ]);
    });

    it(`${signal}, the refusal did not take and the restoration that follows at once was not acted on: the signal says so; exit code ${code}`, async () => {
      const run = await interrupted('failed-setup', signal, initialState({ deafOnce: [restore] }));

      assert.match(run.out, /READY \{"refused":false,"restoredOk":false\}/);
      // The device ended at a mode of its own choosing, and the way back was not taken.
      assert.equal(run.during.state.cameraUidMode, 'deny');
      assert.equal(run.code, code);
      assert.equal(run.after.cameraUidMode, 'deny');
      assert.match(run.err, new RegExp(`cleanup FAILED before ${signal} \\(the refusal that did not take\\) and is still not put back: camera app-op of ${app}: the camera app-op of ${app} is "deny" after "${restore}"; it was "foreground" before the run changed it`));
      assert.equal(run.after.commands.filter((command) => command === restore).length, 1);
      assert.deepEqual(run.after.settings, { accelerometer_rotation: '1', user_rotation: '0' });
    });
  }

  it('a restoration that worked leaves nothing to say at the signal', async () => {
    const run = await interrupted('normal', 'SIGINT', initialState());

    assert.match(run.out, /READY \{"refused":true,"restoredOk":true\}/);
    assert.equal(run.code, 130);
    assert.equal(run.err, '');
    assert.equal(run.after.cameraUidMode, 'foreground');
    assert.deepEqual(run.after.settings, { accelerometer_rotation: '1', user_rotation: '0' });
  });
});
