// The start and the end of a real run of android-camerax.mjs, in a child process, against a
// simulated adb executable and a stand-in for the WebView's DevTools endpoint: which device the
// run talks to, what it refuses to touch, what it does when a setting it would change cannot be
// read, and what it does when its device goes away in the middle. The run gets as far as its first
// screenshot - which the simulated adb answers with something that is no picture - and ends the
// way a run that fails ends: through its clean-up. Everything adb was run with is on record.
// Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { dirname, join } from 'node:path';
import { after, afterEach, before, describe, it } from 'node:test';
import { fileURLToPath } from 'node:url';

import { EMULATOR, PHONE, emulator, fakeAdb, phone, runNode } from './fixtures/fake-adb-kit.mjs';
import { startFakePage } from './fixtures/fake-page.mjs';
import { APP } from './fixtures/simulated-device.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const runner = join(here, '..', 'android-camerax.mjs');
const ROTATION_WRITES = ['settings put system accelerometer_rotation 0', 'settings put system user_rotation 0'];
/** The commands that change a device: everything but what only reads. */
const changes = (commands) => commands.filter((command) => /^(appops set|settings (put|delete)|am |input |log |forward|emu )/.test(command));

describe('android-camerax.mjs and the device it works on (the real runner, a simulated adb, a stand-in page)', () => {
  let page;
  let rig;
  before(async () => {
    page = await startFakePage();
  });
  after(() => page.close());
  afterEach(() => rig?.remove());

  const run = (env = {}) => runNode(runner, ['--app-id', APP, '--port', String(page.port), '--out', join(rig.dir, 'out')], { env: rig.env(env), timeoutMs: 90_000 });

  it('an emulator: the run gets to its first screenshot, fails there, and puts both rotation settings back - every command names the emulator', async () => {
    rig = fakeAdb({ attached: [EMULATOR], devices: { [EMULATOR]: emulator() } });
    const result = await run();

    assert.equal(result.code, 1, result.err);
    assert.match(result.err, /android-camerax: Error: .*PNG/i);
    const commands = rig.device(EMULATOR).commands;
    // It did change the device - otherwise the rest would show nothing - and put it back.
    assert.ok(ROTATION_WRITES.every((write) => commands.includes(write)), commands.join(' | '));
    assert.deepEqual(rig.device(EMULATOR).settings, { accelerometer_rotation: '1', user_rotation: '0' });
    assert.doesNotMatch(result.err, /NOT put back|cleanup FAILED/);
    // One command leaves the choice of the device to adb: the first, which asks what is attached.
    // Every other one names the emulator.
    const log = rig.state().log;
    assert.deepEqual(
      log.filter((entry) => entry.named !== EMULATOR).map((entry) => entry.argv.join(' ')),
      ['devices'],
    );
    assert.deepEqual(log[0].argv, ['devices']);
    assert.ok(log.length > 10, `${log.length} adb commands`);
  });

  it('a phone is the only device: the run ends with exit code 2 before it starts the app or writes a setting', async () => {
    rig = fakeAdb({ attached: [PHONE], devices: { [PHONE]: phone() } });
    const result = await run();

    assert.deepEqual(changes(rig.device(PHONE).commands), []);
    assert.equal(rig.device(PHONE).pid, null);
    assert.deepEqual(rig.device(PHONE).settings, { accelerometer_rotation: '1', user_rotation: '0' });
    assert.equal(result.code, 2, result.err);
    assert.match(result.err, /android-camerax: the device R58M00FAKE1 is not a verified test emulator \(its serial is "R58M00FAKE1", not emulator-<port>/);
    assert.match(result.err, /nothing about the device was changed/);
  });

  it('a phone that was named in ANDROID_SERIAL is refused in the same way', async () => {
    rig = fakeAdb({ attached: [EMULATOR, PHONE], devices: { [EMULATOR]: emulator(), [PHONE]: phone() } });
    const result = await run({ ANDROID_SERIAL: PHONE });

    assert.deepEqual(changes(rig.device(PHONE).commands), []);
    assert.deepEqual(rig.device(EMULATOR).commands, []);
    assert.equal(result.code, 2, result.err);
    assert.match(result.err, /is not a verified test emulator/);
  });

  it('a device that cannot be verified - an emulator\'s serial, properties that cannot be read - is refused like a phone', async () => {
    rig = fakeAdb({ attached: [EMULATOR], devices: { [EMULATOR]: emulator({ unreadable: ['getprop ro.boot.qemu', 'getprop ro.kernel.qemu', 'getprop ro.hardware', 'getprop ro.build.characteristics'] }) } });
    const result = await run();

    assert.deepEqual(changes(rig.device(EMULATOR).commands), []);
    assert.equal(result.code, 2, result.err);
    assert.match(result.err, /the device emulator-5554 is not a verified test emulator \(neither ro\.boot\.qemu \(""\) nor ro\.kernel\.qemu \(""\) is 1/);
  });

  it('the emulator named in ANDROID_SERIAL, a phone attached beside it: nothing reaches the phone', async () => {
    rig = fakeAdb({ attached: [PHONE, EMULATOR], devices: { [EMULATOR]: emulator(), [PHONE]: phone() } });
    const result = await run({ ANDROID_SERIAL: EMULATOR });

    assert.equal(result.code, 1, result.err);
    assert.deepEqual(rig.device(PHONE).commands, []);
    assert.ok(ROTATION_WRITES.every((write) => rig.device(EMULATOR).commands.includes(write)));
    assert.deepEqual(rig.device(EMULATOR).settings, { accelerometer_rotation: '1', user_rotation: '0' });
  });

  it('the only device is swapped for a phone after the run has written the rotation settings: nothing reaches the phone, and the run says that the emulator was not put back', async () => {
    rig = fakeAdb({
      attached: [EMULATOR],
      devices: { [EMULATOR]: emulator(), [PHONE]: phone() },
      // After the second of the two writes the emulator is gone and the phone is the only device.
      swaps: [{ on: EMULATOR, after: '^settings put system user_rotation 0$', detach: [EMULATOR], attach: [PHONE] }],
    });
    const result = await run();

    // Not one command reached the phone, and its settings are its own.
    assert.deepEqual(rig.device(PHONE).commands, []);
    assert.deepEqual(rig.device(PHONE).settings, { accelerometer_rotation: '1', user_rotation: '0' });
    // The emulator still has automatic rotation off, and the run does not claim otherwise.
    assert.deepEqual(rig.device(EMULATOR).settings, { accelerometer_rotation: '0', user_rotation: '0' });
    assert.equal(result.code, 1, result.err);
    assert.match(result.err, /cleanup FAILED \(a run that was aborted\): display rotation settings: the rotation settings were not restored: the device emulator-5554 this run was pinned to does not answer any more \(adb -s emulator-5554: adb: device 'emulator-5554' not found\); no other device is used in its place/);
    assert.match(result.err, /android-camerax: NOT put back: display rotation settings: /);
    assert.ok(rig.state().log.slice(1).every((entry) => entry.named === EMULATOR && entry.target !== PHONE));
  });

  it('the device disappears after the rotation settings were written, and nothing takes its place: the run says that it was not put back', async () => {
    rig = fakeAdb({ attached: [EMULATOR], devices: { [EMULATOR]: emulator() }, swaps: [{ on: EMULATOR, after: '^settings put system user_rotation 0$', detach: [EMULATOR], attach: [] }] });
    const result = await run();

    assert.equal(result.code, 1, result.err);
    assert.match(result.err, /android-camerax: NOT put back: display rotation settings: /);
    assert.deepEqual(rig.device(EMULATOR).settings, { accelerometer_rotation: '0', user_rotation: '0' });
  });

  for (const [what, fault, said] of [
    ['automatic rotation cannot be read', { unreadable: ['settings get system accelerometer_rotation'] }, /accelerometer_rotation could not be read \(settings get system accelerometer_rotation answered nothing: adb -s emulator-5554: error: closed\)/],
    ['the rotation cannot be read', { unreadable: ['settings get system user_rotation'] }, /user_rotation could not be read \(settings get system user_rotation answered nothing: adb -s emulator-5554: error: closed\)/],
    ['automatic rotation is no value of that setting', { settings: { accelerometer_rotation: 'on', user_rotation: '0' } }, /accelerometer_rotation is "on", which is no value of that setting/],
    ['the rotation is no value of that setting', { settings: { accelerometer_rotation: '1', user_rotation: '7' } }, /user_rotation is "7", which is no value of that setting/],
  ]) {
    it(`${what} before the run: the run ends with exit code 2 and has changed nothing - the app is not started, no setting is written`, async () => {
      const before = emulator(fault);
      rig = fakeAdb({ attached: [EMULATOR], devices: { [EMULATOR]: before } });
      const result = await run();

      // Nothing was written: not the setting that could be read, not the other one, and the app was not started.
      assert.deepEqual(changes(rig.device(EMULATOR).commands), []);
      assert.deepEqual(rig.device(EMULATOR).settings, before.settings);
      assert.equal(rig.device(EMULATOR).pid, null);
      assert.equal(result.code, 2, result.err);
      assert.match(result.err, said);
      assert.match(result.err, /android-camerax: the rotation settings of the device cannot be put back after the run, so the run does not change them: .*Nothing about the device was changed/);
    });
  }

  it('a rotation setting that does not exist before the run ("null") is a value: the run goes on, and removes the setting again at its end', async () => {
    rig = fakeAdb({ attached: [EMULATOR], devices: { [EMULATOR]: emulator({ settings: { accelerometer_rotation: '1' } }) } });
    const result = await run();

    assert.equal(result.code, 1, result.err);
    const commands = rig.device(EMULATOR).commands;
    assert.ok(ROTATION_WRITES.every((write) => commands.includes(write)), commands.join(' | '));
    assert.ok(commands.includes('settings delete system user_rotation'));
    assert.deepEqual(rig.device(EMULATOR).settings, { accelerometer_rotation: '1' });
    assert.doesNotMatch(result.err, /NOT put back|cleanup FAILED/);

    rig.remove();
    rig = fakeAdb({ attached: [EMULATOR], devices: { [EMULATOR]: emulator({ settings: { user_rotation: '0' } }) } });
    const other = await run();

    assert.equal(other.code, 1, other.err);
    assert.ok(rig.device(EMULATOR).commands.includes('settings delete system accelerometer_rotation'));
    assert.deepEqual(rig.device(EMULATOR).settings, { user_rotation: '0' });
    assert.doesNotMatch(other.err, /NOT put back|cleanup FAILED/);
  });
});
