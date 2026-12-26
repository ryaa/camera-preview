// Tests of the verdicts on what a session owes its host (e2e/lib/host-contract.mjs), with the
// observations a correct plugin produces and with those of a plugin that keeps the host until
// stop() - which the verdicts have to catch. Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { LOCKED, UNSPECIFIED, judgeFailedStart, judgeRecovery, judgeRedundantStop, parseHostOwned } from '../lib/host-contract.mjs';

const WHITE = { color: [255, 255, 255], distinctColours: 1 };
const BLACK = { color: [0, 0, 0], distinctColours: 1 };
const GREEN = { color: [42, 127, 63], distinctColours: 1 };
const CAMERA = { color: [97, 104, 88], distinctColours: 412 };
const PORTRAIT = 'SCREEN_ORIENTATION_PORTRAIT';
const NO_FRAME = { outcome: 'rejected', error: 'camera preview did not deliver a first frame within 10000ms', durationMs: 10041 };
const ALREADY = { outcome: 'rejected', error: 'camera already started' };
const RESOLVED = { outcome: 'resolved' };
const GIVEN_BACK = { name: 'camera app-op of an.app', ok: true, occasion: 'the end of the check', detail: { before: 'foreground', after: 'foreground' } };

const verdicts = (checks) => Object.fromEntries(checks.map((check) => [check.id.split('/').slice(2).join('/'), check.pass]));
const failed = (checks) => checks.filter((check) => !check.pass).map((check) => `${check.letter}:${check.id.split('/').slice(2).join('/')}`);

/** What a plugin that keeps the contract shows after a failed start. */
const kept = (mode, overrides = {}) => ({
  mode,
  knows: true,
  before: UNSPECIFIED,
  pristine: WHITE,
  failed: NO_FRAME,
  beforeStop: { orientation: UNSPECIFIED, background: WHITE, clicks: 1, tappedAt: { x: 440, y: 407 }, rotationAfterTurn: 1 },
  second: ALREADY,
  afterSecond: UNSPECIFIED,
  stop: RESOLVED,
  afterStop: { orientation: UNSPECIFIED, background: WHITE },
  appOpRestored: GIVEN_BACK,
  again: RESOLVED,
  picture: { outcome: 'resolved', hasImage: true },
  ...overrides,
});

/** A plugin that keeps the host after a failed start: the lock, the see-through page and the touches stay until stop(). */
const keptUntilStop = (mode) =>
  kept(mode, {
    beforeStop:
      mode === 'in-front'
        ? { orientation: LOCKED, background: WHITE, clicks: 0, tappedAt: { x: 440, y: 407 }, rotationAfterTurn: 0 }
        : { orientation: LOCKED, background: BLACK, clicks: 1, tappedAt: { x: 440, y: 407 }, rotationAfterTurn: 0 },
    afterSecond: LOCKED,
  });

describe('judgeFailedStart', () => {
  it('passes every letter for a plugin that keeps the contract, behind the page and in front of it', () => {
    for (const mode of ['behind', 'in-front']) {
      const checks = judgeFailedStart(kept(mode));
      assert.deepEqual(failed(checks), [], mode);
      assert.deepEqual(
        checks.map((check) => `${check.letter}:${check.id}`),
        ['a:rejects', 'b:lock-released', 'c:background-restored', 'd:page-gets-the-tap', 'a:stays-attached', 'e:stop-changes-nothing', 'f:camera-given-back', 'f:next-start-works'].map((entry) => entry.replace(':', `:failed-start/${mode}/`)),
      );
      assert.ok(checks.every((check) => check.title.includes(mode === 'behind' ? 'behind the page (toBack: true' : 'in front of the page (toBack: false')));
    }
  });

  it('catches a host that is kept until stop(), behind the page: the lock is kept and the WebView stays see-through until stop()', () => {
    assert.deepEqual(failed(judgeFailedStart(keptUntilStop('behind'))), ['b:lock-released', 'c:background-restored', 'e:stop-changes-nothing']);
  });

  it('catches a host that is kept until stop(), in front of the page: the lock is kept and the empty container takes the tap', () => {
    assert.deepEqual(failed(judgeFailedStart(keptUntilStop('in-front'))), ['b:lock-released', 'd:page-gets-the-tap', 'e:stop-changes-nothing']);
  });

  it('(a) needs the rejection of the first frame, the second start turned away without a lock, and a stop() that resolves', () => {
    assert.equal(verdicts(judgeFailedStart(kept('behind', { failed: { outcome: 'rejected', error: 'camera access not granted' } }))).rejects, false);
    assert.equal(verdicts(judgeFailedStart(kept('behind', { failed: RESOLVED }))).rejects, false);
    assert.equal(verdicts(judgeFailedStart(kept('behind', { second: RESOLVED })))['stays-attached'], false);
    assert.equal(verdicts(judgeFailedStart(kept('behind', { second: { outcome: 'rejected', error: 'camera preview did not deliver a first frame within 10000ms' } })))['stays-attached'], false);
    assert.equal(verdicts(judgeFailedStart(kept('behind', { stop: { outcome: 'rejected', error: 'camera already stopped' } })))['stays-attached'], false);
    // A second start() that is turned away must not take the lock either.
    assert.equal(verdicts(judgeFailedStart(kept('behind', { afterSecond: LOCKED })))['stays-attached'], false);
  });

  it('(b) needs the request AND the display: a request that reads released while the display stays put fails, and the other way round', () => {
    const stays = kept('behind');
    stays.beforeStop = { ...stays.beforeStop, rotationAfterTurn: 0 };
    assert.equal(verdicts(judgeFailedStart(stays))['lock-released'], false);
    const reads = kept('behind');
    reads.beforeStop = { ...reads.beforeStop, orientation: LOCKED };
    assert.equal(verdicts(judgeFailedStart(reads))['lock-released'], false);
    const unread = kept('behind');
    unread.beforeStop = { ...unread.beforeStop, rotationAfterTurn: null };
    assert.equal(verdicts(judgeFailedStart(unread))['lock-released'], false);
  });

  it('(b) compares with what the HOST asked for before the start, not with a default', () => {
    const hostOwns = (afterTheFailure) => {
      const seen = kept('behind', { before: PORTRAIT, afterSecond: afterTheFailure, afterStop: { orientation: afterTheFailure, background: WHITE } });
      seen.beforeStop = { ...seen.beforeStop, orientation: afterTheFailure };
      return verdicts(judgeFailedStart(seen))['lock-released'];
    };
    assert.equal(hostOwns(PORTRAIT), true);
    assert.equal(hostOwns(UNSPECIFIED), false);
  });

  it('on a system that does not report the request, (b) is judged by the display alone', () => {
    const seen = kept('behind', { knows: false, before: null, afterSecond: null, afterStop: { orientation: null, background: WHITE } });
    seen.beforeStop = { ...seen.beforeStop, orientation: null };
    assert.deepEqual(failed(judgeFailedStart(seen)), []);
    seen.beforeStop.rotationAfterTurn = 0;
    assert.deepEqual(failed(judgeFailedStart(seen)), ['b:lock-released']);
  });

  it('(c) needs a flat background of the fresh app\'s colour', () => {
    const withBackground = (background) => {
      const seen = kept('behind');
      seen.beforeStop = { ...seen.beforeStop, background };
      seen.afterStop = { ...seen.afterStop, background };
      return verdicts(judgeFailedStart(seen))['background-restored'];
    };
    assert.equal(withBackground({ color: [254, 255, 254], distinctColours: 2 }), true);
    assert.equal(withBackground({ color: [250, 250, 250], distinctColours: 1 }), false);
    assert.equal(withBackground(CAMERA), false);
    assert.equal(withBackground(undefined), false);
    // A configured colour is the fresh app's colour then.
    const configured = { color: [51, 102, 153], distinctColours: 1 };
    const seen = kept('behind', { pristine: configured, afterStop: { orientation: UNSPECIFIED, background: configured } });
    seen.beforeStop = { ...seen.beforeStop, background: configured };
    assert.deepEqual(failed(judgeFailedStart(seen)), []);
    seen.beforeStop = { ...seen.beforeStop, background: WHITE };
    assert.equal(verdicts(judgeFailedStart(seen))['background-restored'], false);
  });

  it('(d) needs exactly one click: none is a tap that was taken away, a missing count is no pass', () => {
    for (const clicks of [0, 2, null, undefined]) {
      const seen = kept('in-front');
      seen.beforeStop = { ...seen.beforeStop, clicks };
      assert.equal(verdicts(judgeFailedStart(seen))['page-gets-the-tap'], false, String(clicks));
    }
  });

  it('(e) catches a stop() that still changes the host', () => {
    assert.equal(verdicts(judgeFailedStart(kept('behind', { afterStop: { orientation: 'SCREEN_ORIENTATION_SENSOR', background: WHITE } })))['stop-changes-nothing'], false);
    assert.equal(verdicts(judgeFailedStart(kept('behind', { afterStop: { orientation: UNSPECIFIED, background: BLACK } })))['stop-changes-nothing'], false);
    assert.equal(verdicts(judgeFailedStart(kept('behind', { afterStop: { orientation: UNSPECIFIED, background: CAMERA } })))['stop-changes-nothing'], false);
  });

  it('(f) needs the camera app-op read back as it was, and a picture from the next start', () => {
    assert.equal(verdicts(judgeFailedStart(kept('behind', { appOpRestored: { name: 'camera app-op of an.app', ok: false, error: 'the mode is "ignore"' } })))['camera-given-back'], false);
    assert.equal(verdicts(judgeFailedStart(kept('behind', { appOpRestored: null })))['camera-given-back'], false);
    assert.equal(verdicts(judgeFailedStart(kept('behind', { again: NO_FRAME })))['next-start-works'], false);
    assert.equal(verdicts(judgeFailedStart(kept('behind', { picture: { outcome: 'resolved', hasImage: false } })))['next-start-works'], false);
    assert.equal(verdicts(judgeFailedStart(kept('behind', { picture: { outcome: 'rejected', error: 'camera not started', hasImage: false } })))['next-start-works'], false);
  });

  it('judges observations that are missing as failures, never as passes', () => {
    const checks = judgeFailedStart({ mode: 'behind', knows: true, before: UNSPECIFIED, pristine: WHITE });
    assert.equal(checks.length, 8);
    assert.ok(checks.every((check) => check.pass === false));
  });
});

describe('judgeRecovery', () => {
  const recovered = (mode, overrides = {}) => ({
    mode,
    knows: true,
    before: UNSPECIFIED,
    pristine: WHITE,
    failed: NO_FRAME,
    appOpRestored: GIVEN_BACK,
    afterReturn:
      mode === 'in-front'
        ? { started: true, orientation: LOCKED, previewFound: true, clicks: 0, focusRequests: 1, picture: { outcome: 'resolved', hasImage: true } }
        : { started: true, orientation: LOCKED, background: CAMERA, picture: { outcome: 'resolved', hasImage: true } },
    stop: RESOLVED,
    afterStop: { orientation: UNSPECIFIED, background: WHITE },
    ...overrides,
  });
  const change = (mode, afterReturn) => {
    const seen = recovered(mode);
    seen.afterReturn = { ...seen.afterReturn, ...afterReturn };
    return verdicts(judgeRecovery(seen));
  };

  it('passes (g) when the same session runs again, holds the host again, and stop() gives everything back', () => {
    for (const mode of ['behind', 'in-front']) {
      const checks = judgeRecovery(recovered(mode));
      assert.deepEqual(failed(checks), [], mode);
      assert.deepEqual(checks.map((check) => `${check.letter}:${check.id}`), ['shows-frames', 'holds-the-host-again', 'stop-gives-back'].map((id) => `g:failed-start/${mode}/recovery/${id}`));
    }
  });

  it('a session that does not come back fails', () => {
    assert.equal(change('behind', { started: false })['recovery/shows-frames'], false);
    assert.equal(change('behind', { picture: { outcome: 'rejected', error: 'camera not started', hasImage: false } })['recovery/shows-frames'], false);
    assert.equal(change('behind', { picture: { outcome: 'not asked', hasImage: false } })['recovery/shows-frames'], false);
    assert.equal(verdicts(judgeRecovery(recovered('behind', { appOpRestored: { ok: false } })))['recovery/shows-frames'], false);
    // A start that did not fail has shown nothing about recovery.
    assert.equal(verdicts(judgeRecovery(recovered('behind', { failed: RESOLVED })))['recovery/shows-frames'], false);
  });

  it('a session that runs again without what it asked for fails', () => {
    assert.equal(change('behind', { orientation: UNSPECIFIED })['recovery/holds-the-host-again'], false);
    // Behind the page: the WebView stayed opaque, the preview is not seen.
    assert.equal(change('behind', { background: WHITE })['recovery/holds-the-host-again'], false);
    assert.equal(change('behind', { background: undefined })['recovery/holds-the-host-again'], false);
    // In front of the page: the tap still reaches the button under the preview, or no preview is on screen.
    assert.equal(change('in-front', { clicks: 1 })['recovery/holds-the-host-again'], false);
    assert.equal(change('in-front', { clicks: null })['recovery/holds-the-host-again'], false);
    assert.equal(change('in-front', { previewFound: false })['recovery/holds-the-host-again'], false);
    assert.equal(change('in-front', { orientation: UNSPECIFIED })['recovery/holds-the-host-again'], false);
  });

  it('a stop() that does not give the host back fails', () => {
    assert.equal(verdicts(judgeRecovery(recovered('behind', { afterStop: { orientation: LOCKED, background: WHITE } })))['recovery/stop-gives-back'], false);
    assert.equal(verdicts(judgeRecovery(recovered('behind', { afterStop: { orientation: UNSPECIFIED, background: CAMERA } })))['recovery/stop-gives-back'], false);
    assert.equal(verdicts(judgeRecovery(recovered('behind', { stop: { outcome: 'rejected', error: 'camera already stopped' } })))['recovery/stop-gives-back'], false);
    // The host's own request is what has to come back.
    assert.equal(verdicts(judgeRecovery(recovered('behind', { before: PORTRAIT })))['recovery/stop-gives-back'], false);
    assert.equal(verdicts(judgeRecovery(recovered('behind', { before: PORTRAIT, afterStop: { orientation: PORTRAIT, background: WHITE } })))['recovery/stop-gives-back'], true);
  });
});

describe('parseHostOwned', () => {
  it('is null when the option was not given', () => {
    assert.equal(parseHostOwned(undefined), null);
    assert.equal(parseHostOwned(''), null);
  });

  it('reads an orientation, a background, or both in either order', () => {
    assert.deepEqual(parseHostOwned('orientation=SCREEN_ORIENTATION_PORTRAIT,background=42,127,63'), { orientation: PORTRAIT, background: [42, 127, 63] });
    assert.deepEqual(parseHostOwned('background=42,127,63,orientation=portrait'), { orientation: PORTRAIT, background: [42, 127, 63] });
    assert.deepEqual(parseHostOwned('orientation=SENSOR_LANDSCAPE'), { orientation: 'SCREEN_ORIENTATION_SENSOR_LANDSCAPE', background: null });
    assert.deepEqual(parseHostOwned('background=0,0,0'), { orientation: null, background: [0, 0, 0] });
  });

  it('refuses what it cannot read and what could not show anything', () => {
    for (const [text, pattern] of [
      ['portrait', /is not of the form/],
      ['orientation=PORTRAIT;background=1,2,3', /is not of the form/],
      ['orientation=PORTRAIT,background=1,2', /is not of the form/],
      ['orientation=PORTRAIT,colour=1,2,3', /is not of the form/],
      ['background=1,2,3,4', /is not of the form/],
      ['orientation=UNSPECIFIED', /cannot show/],
      ['orientation=SCREEN_ORIENTATION_LOCKED,background=1,2,3', /cannot show/],
      ['background=255,255,255', /white is what a WebView has without any configuration/],
      ['background=256,0,0', /from 0 to 255/],
    ]) {
      assert.throws(() => parseHostOwned(text), pattern, text);
    }
  });
});

describe('judgeRedundantStop', () => {
  const STOPPED = { outcome: 'rejected', error: 'camera already stopped' };
  const HOST = { orientation: PORTRAIT, background: [42, 127, 63] };
  const owned = { orientation: PORTRAIT, background: GREEN };
  const defaults = { orientation: UNSPECIFIED, background: WHITE };

  it('passes when nothing changed, and says what a host without anything of its own cannot show', () => {
    const verdict = judgeRedundantStop({ before: defaults, after: { ...defaults, orientationSettled: UNSPECIFIED }, stop: STOPPED, hostOwned: null });
    assert.equal(verdict.pass, true);
    assert.equal(verdict.hostIsDefault, true);
    assert.match(verdict.cannotShow, /the host owns no orientation request or background of its own here \(the activity asks for SCREEN_ORIENTATION_UNSPECIFIED, the background is \[255,255,255\]\): a stop\(\) that wrongly put the host back to those very defaults would change nothing and pass/);
  });

  it('passes against a host that owns both, with nothing left unshown', () => {
    assert.deepEqual(judgeRedundantStop({ before: owned, after: { ...owned, orientationSettled: PORTRAIT }, stop: STOPPED, hostOwned: HOST }), { pass: true, problems: [], hostIsDefault: false, cannotShow: null });
  });

  it('detects a stop() that puts the host back although no session ended (the mutation)', () => {
    const verdict = judgeRedundantStop({ before: owned, after: defaults, stop: STOPPED, hostOwned: HOST });
    assert.equal(verdict.pass, false);
    assert.deepEqual(verdict.problems, [
      'the activity asked for SCREEN_ORIENTATION_PORTRAIT before the stop() and asks for SCREEN_ORIENTATION_UNSPECIFIED after it',
      "the WebView's background was [42,127,63] before the stop() and is [255,255,255] after it",
    ]);
    // Each half of it alone, too.
    assert.equal(judgeRedundantStop({ before: owned, after: { orientation: UNSPECIFIED, background: GREEN }, stop: STOPPED, hostOwned: HOST }).problems.length, 1);
    assert.equal(judgeRedundantStop({ before: owned, after: { orientation: PORTRAIT, background: WHITE }, stop: STOPPED, hostOwned: HOST }).problems.length, 1);
    // A change that shows only a moment later is a change.
    assert.match(judgeRedundantStop({ before: owned, after: { ...owned, orientationSettled: UNSPECIFIED }, stop: STOPPED, hostOwned: HOST }).problems[0], /a moment after it/);
  });

  it('the same mutation against the default host changes nothing that can be seen - which is why the option exists', () => {
    const verdict = judgeRedundantStop({ before: defaults, after: defaults, stop: STOPPED, hostOwned: null });
    assert.equal(verdict.pass, true);
    assert.notEqual(verdict.cannotShow, null);
  });

  it('with --host-owned, a host that does not have what it was said to own fails before anything is compared', () => {
    const verdict = judgeRedundantStop({ before: defaults, after: defaults, stop: STOPPED, hostOwned: HOST });
    assert.equal(verdict.pass, false);
    assert.deepEqual(verdict.problems, [
      'the host was to own the orientation SCREEN_ORIENTATION_PORTRAIT; before the stop() the activity asked for SCREEN_ORIENTATION_UNSPECIFIED',
      'the host was to own the background [42,127,63]; before the stop() it was [255,255,255]',
    ]);
  });

  it('says what is not shown when the host owns only one of the two', () => {
    assert.match(judgeRedundantStop({ before: { orientation: PORTRAIT, background: WHITE }, after: { orientation: PORTRAIT, background: WHITE }, stop: STOPPED, hostOwned: { orientation: PORTRAIT, background: null } }).cannotShow, /the host owns no background of its own here/);
    assert.match(judgeRedundantStop({ before: { orientation: UNSPECIFIED, background: GREEN }, after: { orientation: UNSPECIFIED, background: GREEN }, stop: STOPPED, hostOwned: { orientation: null, background: [42, 127, 63] } }).cannotShow, /the host owns no orientation request of its own here/);
  });

  it('fails when the stop() did anything but reject with "camera already stopped"', () => {
    assert.match(judgeRedundantStop({ before: defaults, after: defaults, stop: { outcome: 'resolved' }, hostOwned: null }).problems[0], /settled with "resolved", not with the rejection "camera already stopped"/);
    assert.equal(judgeRedundantStop({ before: defaults, after: defaults, stop: { outcome: 'unsettled' }, hostOwned: null }).pass, false);
    assert.equal(judgeRedundantStop({ before: defaults, after: defaults, stop: { outcome: 'rejected', error: 'camera already started' }, hostOwned: null }).pass, false);
  });

  it('fails when the host could not be measured', () => {
    assert.match(judgeRedundantStop({ before: { orientation: null, background: WHITE }, after: { orientation: null, background: WHITE }, stop: STOPPED, hostOwned: null }).problems[0], /could not be read/);
    assert.match(judgeRedundantStop({ before: { orientation: UNSPECIFIED, background: CAMERA }, after: { orientation: UNSPECIFIED, background: CAMERA }, stop: STOPPED, hostOwned: null }).problems[0], /not one flat colour/);
    assert.equal(judgeRedundantStop({ before: undefined, after: undefined, stop: STOPPED, hostOwned: null }).pass, false);
  });
});
