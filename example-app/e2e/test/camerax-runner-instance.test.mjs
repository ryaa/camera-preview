// A run of android-camerax.mjs stays on the emulator INSTANCE it was pinned to. The real runner, in
// a child process, against the simulated adb executable and a stand-in for the app; in the middle
// of the run the emulator that answers under the serial is exchanged for another one - the same
// serial, another boot id, its own settings - at once, or after the serial was gone for a few
// commands. The run has to end there: a status that is not zero, a line that says why, and not one
// command carried out by the other instance - no write, and no read either. The last tests are the
// controls: on the same instance an app that dies is started again and the run goes on.
// Nothing here ever reaches a real device. Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { describe, it } from 'node:test';
import { fileURLToPath } from 'node:url';

import { EMULATOR, emulator, fakeAdb, isWrite, runNode } from './fixtures/fake-adb-kit.mjs';
import { SCREEN, TOUCH_SCREEN, startFakeApp } from './fixtures/fake-app.mjs';
import { startFakePage } from './fixtures/fake-page.mjs';
import { APP } from './fixtures/simulated-device.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const runner = join(here, '..', 'android-camerax.mjs');
const FIRST_BOOT = '11111111-aaaa-4bbb-8ccc-000000000001';
const OTHER_BOOT = '99999999-aaaa-4bbb-8ccc-000000000009';
/** What the other emulator has: the display turned, automatic rotation on. A run that writes to it changes both. */
const OTHER_SETTINGS = { accelerometer_rotation: '1', user_rotation: '3' };
const STOPS = /android-camerax: the run stops here: /;
const GONE = /the device emulator-5554 this run was pinned to does not answer any more \(adb -s emulator-5554: adb: device 'emulator-5554' not found\); no other device is used in its place/;
const ANOTHER = new RegExp(`the device that answers as emulator-5554 is not the one this run was pinned to \\(its boot id is ${OTHER_BOOT}, it was ${FIRST_BOOT}\\); nothing is written to it`);

/**
 * One run. `app` true: the stand-in app, a device with a picture and a touch screen - the run gets
 * through its set-up and into its cases. Otherwise the bare page: the run ends at its first
 * screenshot. `swap` exchanges the instance; `other` is what the other one is like.
 */
async function run({ swap = null, other = {}, app = false, only = null, dropPageAtSwap = false, signalAt = null }) {
  const first = emulator(app ? { screen: SCREEN, getevent: TOUCH_SCREEN, pinches: { script: [], sent: 0 } } : {});
  const rig = fakeAdb({
    attached: [EMULATOR],
    devices: { [EMULATOR]: first },
    spares: { other: emulator({ bootId: OTHER_BOOT, settings: { ...OTHER_SETTINGS }, ...(app ? { screen: SCREEN, getevent: TOUCH_SCREEN } : {}), ...other }) },
    swaps: swap ? [{ on: EMULATOR, ...swap }] : [],
  });
  const page = app ? await startFakeApp({ dir: rig.dir, serial: EMULATOR }) : await startFakePage();
  // An emulator that goes away takes its app with it: the page connection closes when the swap is made.
  const watch = setInterval(() => {
    try {
      if (dropPageAtSwap && rig.state().swaps.some((entry) => entry.done)) {
        clearInterval(watch);
        page.dropConnections();
      }
    } catch {
      // The file was caught half written; the next look finds it whole.
    }
  }, 10);
  try {
    const result = await runNode(runner, ['--app-id', APP, '--port', String(page.port), '--out', join(rig.dir, 'out'), ...(only ? ['--only', only] : [])], {
      env: rig.env(),
      timeoutMs: 240_000,
      ...(signalAt ?? {}),
    });
    const state = rig.state();
    let results = null;
    try {
      results = JSON.parse(readFileSync(join(rig.dir, 'out', 'results.json'), 'utf8'));
    } catch {
      // A run that ended before its report.
    }
    return { ...result, state, now: state.devices[EMULATOR], before: state.replaced?.[EMULATOR]?.[0] ?? null, swapped: state.swaps.every((entry) => entry.done), connections: page.connections(), results };
  } finally {
    clearInterval(watch);
    await page.close();
    rig.remove();
  }
}

/** The other instance was asked nothing that it carried out, and is as it was. */
function assertUntouched(result, other = {}) {
  assert.ok(result.swapped, 'the instance was exchanged');
  const instance = result.now;
  assert.equal(instance.bootId, OTHER_BOOT);
  assert.deepEqual(instance.commands, [], `carried out by the other instance: ${instance.commands.join(' | ')}`);
  assert.deepEqual(instance.settings, OTHER_SETTINGS);
  assert.equal(instance.pid ?? null, other.pid ?? null);
  // And the record of adb itself: nothing but refused commands and failed ones went its way.
  assert.deepEqual(
    result.state.log.filter((entry) => entry.bootId === OTHER_BOOT && !['shell', 'exec-out'].includes(entry.argv[2])).map((entry) => entry.argv.slice(2).join(' ')),
    [],
  );
}

const SWAP = { replace: { [EMULATOR]: 'other' } };

describe('android-camerax.mjs and the emulator instance it is pinned to (the real runner, a simulated adb, a stand-in app)', { concurrency: true }, () => {
  describe('while the run waits for the WebView after it started the app', () => {
    it('the emulator is gone for several polls and another one comes up under its serial with the app running: the run ends at the first poll that is not answered; it never forwards a port, opens the page or writes a setting', async () => {
      const result = await run({ swap: { after: '^am start -n ', ...SWAP, absentFor: 3 }, other: { pid: 4321 } });

      assert.equal(result.code, 1, result.err);
      assert.match(result.err, STOPS);
      assert.match(result.err, GONE);
      assertUntouched(result, { pid: 4321 });
      assert.equal(result.connections, 0, 'no page was opened');
      // The first instance was started the app on, and nothing else was written to it.
      assert.deepEqual(result.before.commands.filter(isWrite), [`am start -n ${APP}/.MainActivity`]);
      assert.deepEqual(result.before.settings, { accelerometer_rotation: '1', user_rotation: '0' });
    });

    it('another emulator answers under the serial at once, with the app running: its first answer ends the run - the poll is refused by it, not answered', async () => {
      const result = await run({ swap: { after: '^am start -n ', ...SWAP }, other: { pid: 4321 } });

      assert.equal(result.code, 1, result.err);
      assert.match(result.err, STOPS);
      assert.match(result.err, ANOTHER);
      assertUntouched(result, { pid: 4321 });
      assert.equal(result.connections, 0);
      // What reached it was turned away by its own shell: the poll, and what the end of the run asked.
      assert.equal(result.now.refused[0], `pidof ${APP}`);
      assert.ok(result.now.refused.length >= 1);
    });
  });

  describe('in the set-up, at every kind of step', () => {
    for (const [what, after, sent] of [
      ['before the app is looked for (the rotation settings have been read)', '^settings get system user_rotation$', `pidof ${APP}`],
      ['before the app is started', '^pidof ', `am start -n ${APP}/.MainActivity`],
      ['between the two reads that find the WebView', { after: '^pidof ', nth: 2 }, 'cat /proc/net/unix'],
      ['right before the port is forwarded', '^cat /proc/net/unix$', ':'],
      ['between the two rotation settings the run writes', '^settings put system accelerometer_rotation 0$', 'settings put system user_rotation 0'],
    ]) {
      it(`another emulator answers under the serial ${what}: the next command is refused and the run ends`, async () => {
        const result = await run({ swap: { ...(typeof after === 'string' ? { after } : after), ...SWAP } });

        assert.equal(result.code, 1, result.err);
        assert.match(result.err, STOPS);
        assert.match(result.err, ANOTHER);
        assertUntouched(result);
        assert.equal(result.now.refused[0], sent);
        assert.ok(!result.state.log.some((entry) => entry.bootId === OTHER_BOOT && entry.argv.includes('forward')));
      });
    }

    it('the first instance is put back when it is the one that answers at the end: a run that fails for another reason restores both settings there', async () => {
      // The control for the tests above: nothing is exchanged, the run ends at its first screenshot.
      const result = await run({});

      assert.equal(result.code, 1, result.err);
      assert.doesNotMatch(result.err, /the run stops here|NOT put back|cleanup FAILED/);
      assert.deepEqual(result.now.settings, { accelerometer_rotation: '1', user_rotation: '0' });
      assert.ok(result.now.commands.includes('settings put system accelerometer_rotation 0'));
    });
  });

  describe('in a case, while it waits for the display to turn (host-state)', () => {
    // The fourth reading of the display rotation is the first of that wait: two in the set-up, one in the case before it.
    const AT_THE_WAIT = { after: '^dumpsys window displays', nth: 4 };

    it('the emulator and its page are gone for several polls and another one comes up with the app installed and stopped: the run ends in the wait; the recovery of a failed case does not turn that display, stop or start the app, or connect', async () => {
      const result = await run({ app: true, only: 'host-state', swap: { ...AT_THE_WAIT, ...SWAP, absentFor: 4 }, dropPageAtSwap: true });

      assert.equal(result.code, 1, result.err);
      assert.match(result.err, STOPS);
      assert.match(result.err, GONE);
      assertUntouched(result);
      // The case did not "fail" and hand over to the recovery: the run was stopped.
      assert.doesNotMatch(result.out, /host-state\/completed/);
      // Two connections: the set-up's, and the one the case makes for its freshly started app. No third.
      assert.equal(result.connections, 2);
      // The swap was made where it was meant: the first instance was in the case, after its turn to landscape.
      const commands = result.before.commands;
      assert.ok(commands.lastIndexOf('settings put system user_rotation 1') > commands.lastIndexOf(`am force-stop ${APP}`), commands.slice(-12).join(' | '));
      // What the run changed about the first instance is reported as not put back; it does not claim otherwise.
      assert.match(result.err, /cleanup FAILED \(a run that was aborted\): display rotation settings: the rotation settings were not restored: /);
      assert.match(result.err, /android-camerax: NOT put back: display rotation settings: /);
    });

    it('another emulator answers under the serial at once, the page gone with the first: the next reading is refused and the run ends', async () => {
      const result = await run({ app: true, only: 'host-state', swap: { ...AT_THE_WAIT, ...SWAP }, dropPageAtSwap: true });

      assert.equal(result.code, 1, result.err);
      assert.match(result.err, STOPS);
      assert.match(result.err, ANOTHER);
      assertUntouched(result);
      assert.doesNotMatch(result.out, /host-state\/completed/);
      assert.equal(result.connections, 2);
      assert.match(result.now.refused[0], /^dumpsys /);
      assert.match(result.err, new RegExp(`cleanup FAILED \\(a run that was aborted\\): display rotation settings: the rotation settings were not restored: ${ANOTHER.source}`));
    });

    it('another emulator answers under the serial at once and the page of the first still answers: the run ends all the same, before the next command', async () => {
      const result = await run({ app: true, only: 'host-state', swap: { ...AT_THE_WAIT, ...SWAP } });

      assert.equal(result.code, 1, result.err);
      assert.match(result.err, STOPS);
      assert.match(result.err, ANOTHER);
      assertUntouched(result);
    });

    it('the same instance, and only the app dies (the page connection closes): the case fails, the app is started again on that instance, the run goes on and puts the settings back', async () => {
      const result = await run({ app: true, only: 'host-state', swap: AT_THE_WAIT, dropPageAtSwap: true });

      // Nothing was exchanged: the one instance answered throughout.
      assert.equal(result.before, null);
      assert.equal(result.now.bootId, FIRST_BOOT);
      assert.equal(result.code, 1, result.err);
      assert.doesNotMatch(result.err, /the run stops here|NOT put back|cleanup FAILED/);
      assert.match(result.out, /FAIL host-state\/completed — The case ran to completion/);
      // The recovery: the display back upright, the app stopped and started, and a third connection.
      const commands = result.now.commands;
      const stopped = commands.lastIndexOf(`am force-stop ${APP}`);
      assert.ok(stopped > commands.lastIndexOf('settings put system user_rotation 1'), commands.slice(-14).join(' | '));
      assert.ok(commands.indexOf(`am start -n ${APP}/.MainActivity`, stopped) > stopped);
      assert.equal(result.connections, 3);
      // And the end of the run: both settings as they were, read back, reported.
      assert.deepEqual(result.now.settings, { accelerometer_rotation: '1', user_rotation: '0' });
      assert.equal(result.results.checks.find((check) => check.id === 'cleanup/restored').status, 'passed');
    });
  });

  describe('in a case, before touches are sent (gestures)', () => {
    it('another emulator answers under the serial before a tap: no touch reaches it', async () => {
      // The first mark the case writes to the log is followed by the session's start; the second by a tap.
      const result = await run({ app: true, only: 'gestures', swap: { after: '^log -t CameraXPreviewSession runner-mark-', nth: 2, ...SWAP } });

      assert.equal(result.code, 1, result.err);
      assert.match(result.err, STOPS);
      assert.match(result.err, ANOTHER);
      assertUntouched(result);
      assert.match(result.now.refused[0], /^input tap \d+ \d+$/);
    });

    it('another emulator answers under the serial before a two-finger gesture: the one check in front of the gesture finds it, and none of its events is sent', async () => {
      // The third mark of the case is followed by the first pinch.
      const result = await run({ app: true, only: 'gestures', swap: { after: '^log -t CameraXPreviewSession runner-mark-', nth: 3, ...SWAP } });

      assert.equal(result.code, 1, result.err);
      assert.match(result.err, STOPS);
      assert.match(result.err, ANOTHER);
      assertUntouched(result);
      assert.equal(result.now.refused[0], ':');
      assert.ok(!result.state.log.some((entry) => entry.bootId === OTHER_BOOT && entry.argv.includes('emu')));
      // The first instance had no event of that gesture either.
      assert.ok(!result.before.commands.some((command) => command.startsWith('emu ')));
    });

    it('the same instance: a two-finger gesture is sent as one series - one check before its first event, one after its last, none between', async () => {
      const result = await run({ app: true, only: 'gestures', signalAt: { when: /in-front\/tap-focuses/, then: (child) => child.kill('SIGTERM') } });

      // Stopped from outside once the first part of the case was through; the settings are put back.
      assert.equal(result.code, 143, result.err);
      assert.deepEqual(result.now.settings, { accelerometer_rotation: '1', user_rotation: '0' });
      const commands = result.now.commands;
      const firstEvent = commands.findIndex((command) => command.startsWith('emu event send'));
      const lastEvent = commands.findLastIndex((command) => command.startsWith('emu event send'));
      assert.ok(firstEvent > 0 && lastEvent > firstEvent);
      // Twelve reports: two fingers down, eight steps, two lifted - and nothing in between them.
      assert.equal(lastEvent - firstEvent + 1, 12);
      assert.ok(commands.slice(firstEvent, lastEvent + 1).every((command) => command.startsWith('emu event send')));
      assert.equal(commands[firstEvent - 1], ':');
      assert.equal(commands[lastEvent + 1], ':');
    });
  });
});
