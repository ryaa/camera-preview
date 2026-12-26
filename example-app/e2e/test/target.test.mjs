// Tests of the device a CameraX run works on (e2e/lib/adb.mjs pinDevice, e2e/lib/target.mjs): it
// is chosen once, every adb command names it from then on, a device that goes away is never
// replaced by another one, and a phone or a device that cannot be verified is refused before it is
// touched. And of the INSTANCE it is pinned to: once the boot id is known, a command runs only on
// the emulator that has it, and one that is gone, replaced under the same serial or without a
// name ends the run - no command, not one that only reads, is answered by another. The last part
// runs the real wrappers over a simulated adb EXECUTABLE in child processes, so that what is
// tested is the command line adb is actually run with.
// Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { afterEach, describe, it } from 'node:test';
import { fileURLToPath } from 'node:url';

import { NOT_TARGET, TARGET_OK, TargetLostError, guardedCommand, isTargetLost, parseDevices, pinDevice, readGuardedAnswer } from '../lib/adb.mjs';
import { pinTestEmulator } from '../lib/target.mjs';
import { EMULATOR, PHONE, emulator, fakeAdb, phone, runNode } from './fixtures/fake-adb-kit.mjs';
import { admit, splitGuard } from './fixtures/instance-guard.mjs';
import { APP, EMULATOR_PROPS, PHONE_PROPS } from './fixtures/simulated-device.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const BOOT = '11111111-aaaa-4bbb-8ccc-000000000001';

/**
 * adb as a function, for the tests of the argument lists: a set of attached devices that the test
 * may change, and every argument list it was run with. Fails like adb when the device that was
 * named is not there, and - without a name - when there is not exactly one. A command that
 * carries the check of the instance is run only by a device with that boot id; another one
 * refuses it the way a shell does (exit code 97, the refusal on stdout) and keeps it under
 * `refused`. `got` is what a device carried out, without the check in front of it.
 */
function adbStandIn(attached) {
  const calls = [];
  const fail = (message, extra = {}) => {
    throw Object.assign(new Error(`Command failed: adb\n${message}`), { stderr: Buffer.from(message === '' ? '' : `${message}\n`), ...extra });
  };
  const raw = (args) => {
    calls.push(args);
    if (args[0] === 'devices') {
      return Buffer.from(`List of devices attached\n${Object.entries(attached).map(([serial, device]) => `${serial}\t${device.state ?? 'device'}\n`).join('')}\n`);
    }
    const named = args[0] === '-s' ? args[1] : null;
    const rest = named ? args.slice(2) : args;
    const serials = Object.keys(attached);
    const serial = named ?? (serials.length === 1 ? serials[0] : fail(serials.length === 0 ? 'adb: no devices/emulators found' : 'adb: more than one device/emulator'));
    const device = attached[serial] ?? fail(`adb: device '${serial}' not found`);
    if (rest[0] !== 'shell' && rest[0] !== 'exec-out') {
      (device.got ??= []).push(rest.join(' '));
      return Buffer.from('');
    }
    const admitted = admit(rest.slice(1).join(' '), device.bootId);
    if (!admitted.run) {
      (device.refused ??= []).push(`${rest[0]} ${admitted.command}`);
      return fail('', { status: admitted.code, stdout: Buffer.from(admitted.out) });
    }
    (device.got ??= []).push(`${rest[0]} ${admitted.command}`);
    const answered = (text) => Buffer.from(`${admitted.prefix}${text}`);
    const prop = /^getprop (\S+)$/.exec(admitted.command);
    if (prop) {
      return device.props === null ? fail('error: closed') : answered(`${device.props[prop[1]] ?? ''}\n`);
    }
    if (admitted.command === 'cat /proc/sys/kernel/random/boot_id') {
      return device.bootId === null ? fail('error: closed') : answered(`${device.bootId}\n`);
    }
    if ((device.failing ?? []).some((start) => admitted.command.startsWith(start))) {
      // The command itself fails, on the device it was meant for.
      return fail('/system/bin/sh: no such thing', { status: 1, stdout: answered('') });
    }
    return answered(device.answers?.[admitted.command] ?? '');
  };
  return { raw, calls, attached };
}

describe('parseDevices', () => {
  it('reads the serial and the state of every device adb lists, and nothing else', () => {
    assert.deepEqual(parseDevices('List of devices attached\nemulator-5554\tdevice\nR58M00FAKE1\tunauthorized\n\n'), [
      { serial: 'emulator-5554', state: 'device' },
      { serial: 'R58M00FAKE1', state: 'unauthorized' },
    ]);
    assert.deepEqual(parseDevices('* daemon not running; starting now at tcp:5037\n* daemon started successfully\nList of devices attached\n\n'), []);
    assert.deepEqual(parseDevices(''), []);
    assert.deepEqual(parseDevices(undefined), []);
  });
});

describe('pinDevice', () => {
  // `serial: null` is "none was asked for", whatever ANDROID_SERIAL the test process itself was started with.
  it('takes the only device and names it in every command, without ANDROID_SERIAL', () => {
    const rig = adbStandIn({ [EMULATOR]: { props: EMULATOR_PROPS, bootId: BOOT } });
    const device = pinDevice({ serial: null, raw: rig.raw });

    assert.equal(device.serial, EMULATOR);
    device.shell('settings put system user_rotation 1');
    device.tryShell('appops get an.app CAMERA');
    device.adb(['forward', 'tcp:9222', 'localabstract:x']);
    device.adbRaw(['logcat', '-d']);
    device.screenshot();
    device.launch('an.app');
    device.removeForward(9222);
    device.isAppRunning('an.app');

    // The one command that asks which devices there are names none; every other one names the target.
    assert.deepEqual(rig.calls[0], ['devices']);
    assert.ok(rig.calls.length > 8);
    for (const call of rig.calls.slice(1)) {
      assert.deepEqual(call.slice(0, 2), ['-s', EMULATOR], call.join(' '));
    }
    assert.deepEqual(rig.calls[1], ['-s', EMULATOR, 'shell', 'settings put system user_rotation 1']);
  });

  it('takes the device that was asked for, among several', () => {
    const rig = adbStandIn({ [PHONE]: { props: PHONE_PROPS, bootId: 'p' }, [EMULATOR]: { props: EMULATOR_PROPS, bootId: BOOT } });
    const device = pinDevice({ serial: EMULATOR, raw: rig.raw });

    device.shell('settings put system user_rotation 1');
    assert.equal(device.serial, EMULATOR);
    assert.deepEqual(rig.attached[EMULATOR].got, ['shell settings put system user_rotation 1']);
    assert.equal(rig.attached[PHONE].got, undefined);
  });

  it('refuses to choose when there is nothing to choose, and when adb would not choose either', () => {
    assert.throws(() => pinDevice({ serial: null, raw: adbStandIn({}).raw }), /adb: no device is connected/);
    const two = adbStandIn({ [EMULATOR]: {}, [PHONE]: {} });
    assert.throws(() => pinDevice({ serial: null, raw: two.raw }), /more than one device is connected and none was named; adb lists emulator-5554 \(device\), R58M00FAKE1 \(device\)/);
    assert.throws(() => pinDevice({ serial: 'emulator-5560', raw: two.raw }), /the device emulator-5560 that was asked for \(ANDROID_SERIAL\) is not connected; adb lists emulator-5554/);
    assert.throws(() => pinDevice({ serial: null, raw: adbStandIn({ [EMULATOR]: { state: 'offline' } }).raw }), /the device emulator-5554 is "offline", not ready/);
    assert.throws(() => pinDevice({ serial: PHONE, raw: adbStandIn({ [PHONE]: { state: 'unauthorized' } }).raw }), /is "unauthorized", not ready/);
    // Nothing was asked of any device on the way.
    assert.deepEqual(two.calls, [['devices'], ['devices']]);
  });

  it('the only device is swapped for another one before the run is pinned to an instance: the commands still name the first, fail, and nothing reaches the other', () => {
    const rig = adbStandIn({ [EMULATOR]: { props: EMULATOR_PROPS, bootId: BOOT } });
    const device = pinDevice({ serial: null, raw: rig.raw });
    assert.equal(device.tryShell('getprop ro.hardware'), 'ranchu');
    assert.equal(device.whyNoAnswer(), null);

    // The emulator is gone; a phone is now the only device adb lists.
    const gone = rig.attached[EMULATOR];
    delete rig.attached[EMULATOR];
    rig.attached[PHONE] = { props: PHONE_PROPS, bootId: 'p' };

    assert.equal(device.tryShell('appops set --uid an.app CAMERA foreground'), '');
    assert.equal(device.whyNoAnswer(), `adb -s ${EMULATOR}: adb: device '${EMULATOR}' not found`);
    assert.throws(() => device.shell('settings put system user_rotation 0'), /device 'emulator-5554' not found/);
    assert.throws(() => device.assertStillTarget(), /the device emulator-5554 this run was pinned to does not answer any more \(adb -s emulator-5554: adb: device 'emulator-5554' not found\); no other device is used in its place/);
    assert.equal(rig.attached[PHONE].got, undefined);
    assert.ok(!gone.got.some((command) => command.includes('appops set')));
  });
});

describe('the check of the instance (guardedCommand, readGuardedAnswer)', () => {
  const OTHER = '99999999-aaaa-4bbb-8ccc-000000000009';

  it('is one shell line that a real shell reads as meant: the command runs on the instance with that boot id, and nowhere else', () => {
    // The device's shell is not at hand; the host's /bin/sh reads the same line, with a file of
    // the test's own in the place of the kernel's boot id.
    const dir = mkdtempSync(join(tmpdir(), 'cph-guard-'));
    try {
      const bootIdFile = join(dir, 'boot_id');
      const witness = join(dir, 'ran');
      const sh = (line) => spawnSync('/bin/sh', ['-c', line], { encoding: 'utf8' });
      writeFileSync(bootIdFile, `${BOOT}\n`);

      const ran = sh(guardedCommand(BOOT, `echo payload; echo more > ${witness}; exit 3`, { bootIdFile }));
      assert.equal(ran.stdout, `${TARGET_OK}\npayload\n`);
      // The command's own exit code is the shell's.
      assert.equal(ran.status, 3);
      assert.equal(sh(`cat ${witness}`).stdout, 'more\n');

      // Another instance: the same line, another boot id in the file.
      writeFileSync(bootIdFile, `${OTHER}\n`);
      const refused = sh(guardedCommand(BOOT, `echo payload; echo again > ${witness}`, { bootIdFile }));
      assert.equal(refused.stdout, `${NOT_TARGET} ${OTHER}\n`);
      assert.equal(refused.status, 97);
      assert.equal(sh(`cat ${witness}`).stdout, 'more\n', 'the command did not run');

      // A device that cannot say which boot it is: refused as well, with no id.
      const nameless = sh(guardedCommand(BOOT, 'echo payload', { bootIdFile: join(dir, 'no-such-file') }));
      assert.equal(nameless.stdout, `${NOT_TARGET} \n`);
      assert.equal(nameless.status, 97);

      // A pipe, a substitution and a redirection in the command are the command's.
      writeFileSync(bootIdFile, `${BOOT}\n`);
      assert.equal(sh(guardedCommand(BOOT, 'echo "mRotation=3 x" | grep -m1 -o "mRotation=[0-9]"; echo $(echo sub) 2>/dev/null', { bootIdFile })).stdout, `${TARGET_OK}\nmRotation=3\nsub\n`);
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it('is what the simulated devices of these tests read it as', () => {
    assert.deepEqual(splitGuard(guardedCommand(BOOT, 'settings put system user_rotation 1')), { pinned: BOOT, ok: TARGET_OK, refusal: NOT_TARGET, command: 'settings put system user_rotation 1' });
    assert.equal(splitGuard('settings put system user_rotation 1'), null);
  });

  it('is not built from something that is no boot id', () => {
    for (const bootId of [null, undefined, '', 'short', 'x"; reboot; echo "', '$(reboot)']) {
      assert.throws(() => guardedCommand(bootId, 'true'), /is no boot id/);
    }
  });

  it('an answer is taken from its first line: the pinned instance, another one, or nobody', () => {
    const png = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0xff]);
    const picture = readGuardedAnswer(Buffer.concat([Buffer.from(`${TARGET_OK}\n`), png]));
    assert.equal(picture.from, 'target');
    assert.deepEqual(picture.rest, png, 'the bytes behind the mark are untouched');
    assert.deepEqual(readGuardedAnswer(`${TARGET_OK}\n`), { from: 'target', rest: Buffer.alloc(0) });
    assert.deepEqual(readGuardedAnswer(`${NOT_TARGET} ${OTHER}\n`), { from: 'other', bootId: OTHER });
    assert.deepEqual(readGuardedAnswer(`${NOT_TARGET} \n`), { from: 'other', bootId: '' });
    for (const nothing of ['', undefined, null, 'foreground\n', `x${TARGET_OK}\n`, `${TARGET_OK}x\n`, Buffer.alloc(0)]) {
      assert.deepEqual(readGuardedAnswer(nothing), { from: 'nobody' }, JSON.stringify(String(nothing)));
    }
  });
});

describe('pinDevice, pinned to an instance', () => {
  const OTHER = '99999999-aaaa-4bbb-8ccc-000000000009';
  const pinned = (extra = {}) => {
    const rig = adbStandIn({ [EMULATOR]: { props: EMULATOR_PROPS, bootId: BOOT, ...extra } });
    const device = pinDevice({ serial: null, raw: rig.raw });
    assert.equal(device.identity(), BOOT);
    rig.calls.length = 0;
    rig.attached[EMULATOR].got = [];
    return { rig, device, first: rig.attached[EMULATOR] };
  };
  const exchange = (rig, bootId = OTHER) => (rig.attached[EMULATOR] = { props: EMULATOR_PROPS, bootId });
  const guardedCalls = (rig) => rig.calls.map((call) => [call[2], splitGuard(call.slice(3).join(' '))?.command ?? null]);

  it('every command that runs on the device carries the check, in the one adb command that runs it', () => {
    const { rig, device, first } = pinned({ answers: { 'settings get system user_rotation': '3\n' } });

    assert.equal(device.shell('settings get system user_rotation'), '3');
    assert.equal(device.tryShell('settings put system user_rotation 1'), '');
    device.screenshot();
    device.readAppFile('an.app', 'files/picture.jpg');
    device.adbRaw(['logcat', '-d', '-v', 'time', '-s', 'CameraXPreviewSession:V', 'a tag with spaces:E']);
    device.launch('an.app');
    device.isAppRunning('an.app');

    assert.deepEqual(first.got, [
      'shell settings get system user_rotation',
      'shell settings put system user_rotation 1',
      'exec-out screencap -p',
      'exec-out run-as an.app cat files/picture.jpg',
      // `adb logcat` is `logcat` on the device: run there, it carries the check like the others.
      `exec-out logcat -d -v time -s CameraXPreviewSession:V 'a tag with spaces:E'`,
      'shell am start -n an.app/.MainActivity',
      'shell pidof an.app',
    ]);
    // One adb command each, and each of them is the guarded one: no command without the check.
    assert.equal(rig.calls.length, 7);
    for (const call of rig.calls) {
      assert.deepEqual(call.slice(0, 2), ['-s', EMULATOR]);
      assert.equal(splitGuard(call.slice(3).join(' '))?.pinned, BOOT, call.join(' '));
    }
  });

  it('what adb does on the host or through the console is preceded by one check', () => {
    const { rig, device } = pinned();

    device.adb(['forward', 'tcp:9222', 'localabstract:x']);
    device.removeForward(9222);
    device.adb(['get-serialno']);

    assert.deepEqual(guardedCalls(rig), [
      ['shell', ':'],
      ['forward', null],
      ['shell', ':'],
      ['forward', null],
      ['shell', ':'],
      ['get-serialno', null],
    ]);
  });

  it('a timed series of console commands has one check before it and one after it, none between', async () => {
    const { rig, device } = pinned();

    const answer = await device.timed(async () => {
      device.adb(['emu', 'event', 'send', '3:47:0']);
      device.adb(['emu', 'event', 'send', '3:47:1']);
      device.adb(['emu', 'event', 'send', '0:0:0']);
      return 'sent';
    });

    assert.equal(answer, 'sent');
    assert.deepEqual(guardedCalls(rig), [['shell', ':'], ['emu', null], ['emu', null], ['emu', null], ['shell', ':']]);
    // Outside a series each console command has its own.
    rig.calls.length = 0;
    device.adb(['emu', 'event', 'send', '0:0:0']);
    assert.deepEqual(guardedCalls(rig), [['shell', ':'], ['emu', null]]);
  });

  it('a series that is cut short by another instance says so, and sends none of its commands there', async () => {
    const { rig, device } = pinned();
    const other = exchange(rig);

    await assert.rejects(device.timed(async () => device.adb(['emu', 'event', 'send', '0:0:0'])), TargetLostError);
    assert.equal(other.got, undefined);
    assert.deepEqual(other.refused, ['shell :']);

    // Exchanged in the middle of a series: the check after it finds that out.
    const next = pinned();
    await assert.rejects(
      next.device.timed(async () => {
        next.device.adb(['emu', 'event', 'send', '3:47:0']);
        exchange(next.rig);
      }),
      /is not the one this run was pinned to/,
    );
  });

  it('a command that fails on the pinned instance is a command that failed: tryShell answers nothing and says why, shell throws, and the run goes on', () => {
    const { device, first } = pinned({ failing: ['pidof '] });

    assert.equal(device.tryShell('pidof an.app'), '');
    assert.equal(device.whyNoAnswer(), `adb -s ${EMULATOR}: /system/bin/sh: no such thing`);
    assert.equal(device.isAppRunning('an.app'), false);
    assert.throws(() => device.shell('pidof an.app'), (error) => !isTargetLost(error));
    assert.equal(device.lost(), null);
    assert.equal(device.tryShell('getprop ro.hardware'), 'ranchu');
    assert.equal(device.whyNoAnswer(), null);
    device.verifyInstance();
    assert.equal(first.refused, undefined);
  });

  it('the emulator goes away: the next command ends the run - a read that swallows failures included - and nothing is asked of a device that takes its place', () => {
    const { rig, device } = pinned();
    delete rig.attached[EMULATOR];
    rig.attached[PHONE] = { props: PHONE_PROPS, bootId: 'p' };

    // tryShell answers '' for a command that failed. Not for this.
    assert.throws(
      () => device.tryShell('pidof an.app'),
      (error) => isTargetLost(error) && /^the device emulator-5554 this run was pinned to does not answer any more \(adb -s emulator-5554: adb: device 'emulator-5554' not found\); no other device is used in its place$/.test(error.message),
    );
    assert.ok(isTargetLost(device.lost()));
    assert.equal(rig.attached[PHONE].got, undefined);
  });

  it('once lost, every later command throws the same error without running adb - also when the emulator answers again', () => {
    const { rig, device, first } = pinned();
    delete rig.attached[EMULATOR];
    assert.throws(() => device.shell('settings put system user_rotation 0'), TargetLostError);
    const lost = device.lost();

    // It is back. The run is not: what it read, started and connected to before is not to be trusted.
    rig.attached[EMULATOR] = first;
    rig.calls.length = 0;
    for (const act of [
      () => device.shell('settings put system user_rotation 0'),
      () => device.tryShell('settings get system user_rotation'),
      () => device.screenshot(),
      () => device.adbRaw(['logcat', '-d']),
      () => device.adb(['forward', 'tcp:9222', 'localabstract:x']),
      () => device.removeForward(9222),
      () => device.launch('an.app'),
      () => device.isAppRunning('an.app'),
      () => device.deviceInfo(),
      () => device.tapByText(/x/),
      () => device.verifyInstance(),
    ]) {
      assert.throws(act, (error) => error === lost);
    }
    assert.deepEqual(rig.calls, []);
  });

  it('another emulator answers under the same serial: its first answer ends the run, and it carries out nothing - no write, no read', () => {
    for (const [what, act] of [
      ['a write', (device) => device.shell('settings put system user_rotation 0')],
      ['a write that swallows failures', (device) => device.tryShell('settings put system user_rotation 0')],
      ['a read', (device) => device.tryShell('settings get system user_rotation')],
      ['a picture', (device) => device.screenshot()],
      ['the log', (device) => device.adbRaw(['logcat', '-d'])],
      ['forwarding a port', (device) => device.adb(['forward', 'tcp:9222', 'localabstract:x'])],
      ['removing a forwarded port', (device) => device.removeForward(9222)],
      ['starting the app', (device) => device.launch('an.app')],
      ['a console command', (device) => device.adb(['emu', 'event', 'send', '0:0:0'])],
    ]) {
      const { rig, device } = pinned();
      const other = exchange(rig);

      assert.throws(
        () => act(device),
        (error) => isTargetLost(error) && error.message === `the device that answers as ${EMULATOR} is not the one this run was pinned to (its boot id is ${OTHER}, it was ${BOOT}); nothing is written to it`,
        what,
      );
      assert.equal(other.got, undefined, what);
      assert.equal(other.refused.length, 1, what);
      // What it was pinned to does not change with what answers later.
      assert.equal(device.identity(), BOOT);
    }
  });

  it('a device that does not say which boot it is cannot be told from another one: the same end', () => {
    const { rig, device } = pinned();
    const nameless = exchange(rig, null);

    assert.throws(() => device.tryShell('settings get system user_rotation'), /the device that answers as emulator-5554 does not say which boot of which device it is \(its boot id cannot be read\), so it cannot be told from the one this run was pinned to; nothing is written to it/);
    assert.equal(nameless.got, undefined);
  });

  it('an answer that does not say where it came from is no answer', () => {
    // An adb that prints the command's output without the mark: taken from nobody.
    const rig = adbStandIn({ [EMULATOR]: { props: EMULATOR_PROPS, bootId: BOOT } });
    const device = pinDevice({ serial: null, raw: (args) => (args[0] === '-s' && args[2] === 'shell' && splitGuard(args[3]) ? Buffer.from('0\n') : rig.raw(args)) });
    assert.equal(device.identity(), BOOT);

    assert.throws(() => device.tryShell('settings get system user_rotation'), /does not answer any more \(adb -s emulator-5554: the answer does not say which device it came from\)/);
  });

  it('assertStillTarget asks afresh - for what puts the device back - and restoring() lets its commands through to the instance that is there again', () => {
    const { rig, device, first } = pinned();
    device.assertStillTarget();
    delete rig.attached[EMULATOR];
    assert.throws(() => device.tryShell('settings get system user_rotation'), TargetLostError);

    // Still gone: nothing to put back on.
    assert.throws(() => device.assertStillTarget(), /this run was pinned to does not answer any more/);
    assert.throws(() => device.restoring(() => device.tryShell('settings put system user_rotation 0')), TargetLostError);

    // Another one in its place: not that one.
    const other = exchange(rig);
    assert.throws(() => device.assertStillTarget(), /is not the one this run was pinned to \(its boot id is 99999999-\S+, it was 11111111-\S+\); nothing is written to it/);
    assert.throws(() => device.restoring(() => device.tryShell('settings put system user_rotation 0')), /is not the one this run was pinned to/);
    assert.equal(other.got, undefined);

    // The first one again: positively the one the run changed.
    rig.attached[EMULATOR] = first;
    first.got = [];
    device.assertStillTarget();
    assert.equal(device.restoring(() => device.tryShell('settings put system user_rotation 0')), '');
    assert.deepEqual(first.got, ['shell :', 'shell settings put system user_rotation 0']);
    // That is for putting back only. The run itself stays stopped.
    assert.throws(() => device.tryShell('settings put system user_rotation 1'), TargetLostError);
    assert.ok(isTargetLost(device.lost()));
  });
});

describe('pinTestEmulator', () => {
  const pinWith = (rig) => (options) => pinDevice({ ...options, raw: rig.raw });

  it('gives the pinned wrapper of a verified test emulator, with what was verified', () => {
    const rig = adbStandIn({ [EMULATOR]: { props: EMULATOR_PROPS, bootId: BOOT } });
    const target = pinTestEmulator({ serial: null, pin: pinWith(rig) });

    assert.equal(target.serial, EMULATOR);
    assert.equal(target.emulator.verified, true);
    assert.equal(target.identity, BOOT);
    assert.equal(target.device.serial, EMULATOR);
    // Only reads so far.
    assert.deepEqual(rig.attached[EMULATOR].got, ['shell getprop ro.boot.qemu', 'shell getprop ro.kernel.qemu', 'shell getprop ro.hardware', 'shell getprop ro.build.characteristics', 'shell cat /proc/sys/kernel/random/boot_id']);
  });

  it('refuses a phone - the only device, or the one that was named - after reading four properties and nothing else', () => {
    for (const serial of [null, PHONE]) {
      const rig = adbStandIn({ [PHONE]: { props: PHONE_PROPS, bootId: 'p' } });
      assert.throws(() => pinTestEmulator({ serial, pin: pinWith(rig) }), /the device R58M00FAKE1 is not a verified test emulator \(its serial is "R58M00FAKE1", not emulator-<port>; .*\)\. .* nothing about the device was changed/);
      assert.deepEqual(rig.attached[PHONE].got, ['shell getprop ro.boot.qemu', 'shell getprop ro.kernel.qemu', 'shell getprop ro.hardware', 'shell getprop ro.build.characteristics']);
    }
  });

  it('refuses what it cannot verify: properties that cannot be read, a phone behind an emulator\'s serial, no identity', () => {
    const silent = adbStandIn({ [EMULATOR]: { props: null, bootId: BOOT } });
    assert.throws(() => pinTestEmulator({ serial: null, pin: pinWith(silent) }), /is not a verified test emulator \(neither ro\.boot\.qemu \(""\) nor ro\.kernel\.qemu \(""\) is 1; ro\.hardware is "".*\)/);

    const disguised = adbStandIn({ [EMULATOR]: { props: PHONE_PROPS, bootId: BOOT } });
    assert.throws(() => pinTestEmulator({ serial: null, pin: pinWith(disguised) }), /is not a verified test emulator/);

    const nameless = adbStandIn({ [EMULATOR]: { props: EMULATOR_PROPS, bootId: null } });
    assert.throws(() => pinTestEmulator({ serial: null, pin: pinWith(nameless) }), /the device emulator-5554 did not say which boot of which device it is \(.*adb -s emulator-5554: error: closed\): .* nothing about it was changed/);
    for (const rig of [silent, disguised, nameless]) {
      assert.ok(rig.attached[EMULATOR].got.every((command) => /^shell (getprop|cat \/proc)/.test(command)), rig.attached[EMULATOR].got.join(' | '));
    }
  });
});

describe('the wrappers over a simulated adb executable (child processes)', () => {
  let rig;
  afterEach(() => rig?.remove());
  const runChild = join(here, 'fixtures', 'refusal-run-child.mjs');
  const say = (line) => (child) => child.stdin.write(`${line}\n`);

  it('pinned: every command of the run names the emulator, from the first read to the last write', async () => {
    rig = fakeAdb({ attached: [EMULATOR], devices: { [EMULATOR]: emulator() } });
    const run = await runNode(runChild, ['pinned'], { env: rig.env(), when: /^READY /m, then: say('finish') });

    assert.equal(run.code, 0, run.err + run.out);
    assert.match(run.out, /READY \{"serial":"emulator-5554","refused":true/);
    const log = rig.state().log;
    assert.deepEqual(log[0].argv, ['devices']);
    assert.ok(log.length > 15);
    for (const entry of log.slice(1)) {
      assert.equal(entry.named, EMULATOR, entry.argv.join(' '));
    }
    assert.equal(rig.device(EMULATOR).cameraUidMode, 'foreground');
    assert.deepEqual(rig.device(EMULATOR).settings, { accelerometer_rotation: '1', user_rotation: '0' });
  });

  for (const [how, code, act] of [
    ['the end of the run', 1, say('finish')],
    ['SIGINT', 130, (child) => child.kill('SIGINT')],
    ['SIGTERM', 143, (child) => child.kill('SIGTERM')],
  ]) {
    it(`pinned, the only device is swapped for a phone while the camera is refused (${how}): nothing reaches the phone, and the run says what it could not put back`, async () => {
      rig = fakeAdb({ attached: [EMULATOR], devices: { [EMULATOR]: emulator(), [PHONE]: phone() } });
      let refusedAtTheSwap = null;
      const run = await runNode(runChild, ['pinned'], {
        env: rig.env(),
        when: /^READY /m,
        then: (child) => {
          // The emulator has the camera refused and the display turned; now it is gone, and a
          // phone with the same app - its camera app-op at "deny" - is the only device adb lists.
          refusedAtTheSwap = rig.device(EMULATOR).cameraUidMode;
          rig.update((state) => void (state.attached = [PHONE]));
          act(child);
        },
      });

      assert.equal(refusedAtTheSwap, 'ignore');
      assert.equal(run.code, code, run.err + run.out);
      // Not one command reached the phone - no write, no read.
      assert.deepEqual(rig.device(PHONE).commands, []);
      assert.equal(rig.device(PHONE).cameraUidMode, 'deny');
      assert.deepEqual(rig.device(PHONE).settings, { accelerometer_rotation: '1', user_rotation: '0' });
      assert.ok(rig.state().log.slice(1).every((entry) => entry.named === EMULATOR && entry.target !== PHONE));
      // The emulator is as the run left it, and the run does not say otherwise.
      assert.equal(rig.device(EMULATOR).cameraUidMode, 'ignore');
      assert.deepEqual(rig.device(EMULATOR).settings, { accelerometer_rotation: '0', user_rotation: '1' });
      const said = code === 1 ? '\\(the end of the run\\)' : `on ${how}`;
      assert.match(run.err, new RegExp(`cleanup FAILED ${said}: camera app-op of \\S+: the camera app-op of \\S+ was not put back \\(it was "foreground" before the run changed it\\): the device emulator-5554 this run was pinned to does not answer any more \\(adb -s emulator-5554: adb: device 'emulator-5554' not found\\); no other device is used in its place`));
      assert.match(run.err, new RegExp(`cleanup FAILED ${said}: display rotation settings: the rotation settings were not restored: the device emulator-5554 this run was pinned to does not answer any more`));
      if (code === 1) {
        assert.equal(JSON.parse(run.out.match(/^FINISHED (.*)$/m)[1]).failures.length, 2);
      }
    });
  }

  it('pinned, the check itself restores after the swap: the result says that it failed, and the phone is not touched', async () => {
    rig = fakeAdb({ attached: [EMULATOR], devices: { [EMULATOR]: emulator(), [PHONE]: phone() } });
    const run = await runNode(runChild, ['pinned'], {
      env: rig.env(),
      when: /^READY /m,
      then: (child) => {
        rig.update((state) => void (state.attached = [PHONE]));
        child.stdin.write('restore\nfinish\n');
      },
    });

    const restored = JSON.parse(run.out.match(/^RESTORED (.*)$/m)[1]);
    assert.equal(restored.ok, false);
    assert.match(restored.error, /was not put back .* does not answer any more/);
    assert.equal(run.code, 1);
    assert.deepEqual(rig.device(PHONE).commands, []);
  });

  it('pinned, the device disappears and nothing takes its place: the run says what it could not put back', async () => {
    rig = fakeAdb({ attached: [EMULATOR], devices: { [EMULATOR]: emulator() } });
    const run = await runNode(runChild, ['pinned'], {
      env: rig.env(),
      when: /^READY /m,
      then: (child) => {
        rig.update((state) => void (state.attached = []));
        child.stdin.write('finish\n');
      },
    });

    assert.equal(run.code, 1, run.err + run.out);
    assert.match(run.err, /cleanup FAILED \(the end of the run\): camera app-op of \S+: .* does not answer any more/);
    assert.match(run.err, /cleanup FAILED \(the end of the run\): display rotation settings: /);
    assert.equal(rig.device(EMULATOR).cameraUidMode, 'ignore');
  });

  it('pinned, with the emulator named in ANDROID_SERIAL and a phone attached beside it: only the emulator is touched, and it is put back', async () => {
    rig = fakeAdb({ attached: [PHONE, EMULATOR], devices: { [EMULATOR]: emulator(), [PHONE]: phone() } });
    const run = await runNode(runChild, ['pinned'], { env: rig.env({ ANDROID_SERIAL: EMULATOR }), when: /^READY /m, then: say('finish') });

    assert.equal(run.code, 0, run.err + run.out);
    assert.deepEqual(rig.device(PHONE).commands, []);
    assert.ok(rig.state().log.slice(1).every((entry) => entry.named === EMULATOR));
    assert.equal(rig.device(EMULATOR).cameraUidMode, 'foreground');
    assert.deepEqual(rig.device(EMULATOR).settings, { accelerometer_rotation: '1', user_rotation: '0' });
    assert.ok(rig.device(EMULATOR).commands.includes(`appops set --uid ${APP} CAMERA ignore`));
  });

  it('pinned, a phone at the start - alone, or named: refused with exit code 2 before anything is written to it', async () => {
    for (const env of [{}, { ANDROID_SERIAL: PHONE }]) {
      rig = fakeAdb({ attached: [PHONE], devices: { [PHONE]: phone() } });
      const run = await runNode(runChild, ['pinned'], { env: rig.env(env) });

      assert.equal(run.code, 2, run.err + run.out);
      assert.match(run.err, /the device R58M00FAKE1 is not a verified test emulator/);
      assert.deepEqual(rig.writesTo(PHONE), []);
      assert.ok(rig.device(PHONE).commands.every((command) => command.startsWith('getprop ')), rig.device(PHONE).commands.join(' | '));
      assert.equal(rig.device(PHONE).cameraUidMode, 'deny');
      rig.remove();
      rig = null;
    }
  });

  it('pinned, two devices and none named: refused with exit code 2, and nothing is asked of either', async () => {
    rig = fakeAdb({ attached: [EMULATOR, PHONE], devices: { [EMULATOR]: emulator(), [PHONE]: phone() } });
    const run = await runNode(runChild, ['pinned'], { env: rig.env() });

    assert.equal(run.code, 2, run.err + run.out);
    assert.match(run.err, /more than one device is connected and none was named; adb lists emulator-5554 \(device\), R58M00FAKE1 \(device\)/);
    assert.deepEqual(rig.device(EMULATOR).commands, []);
    assert.deepEqual(rig.device(PHONE).commands, []);
  });
});
