// What the cases of android-camerax.mjs decide from the lines a pinch logged. The real runner, in a
// child process, runs its cases `gestures` and `zoomed-large-request` against the simulated adb
// executable and a stand-in for the app; each two-finger gesture it sends is answered with the
// "pinch ended" lines a scenario gives it. Every pinch inside the preview of a session with
// enableZoom has to be read the same way - every line, in whatever order, against the history of
// the lens: in front of the page and behind it, outward and back, before zoom-kept and before a
// large request. A reading that is missing, cannot be used, is not known or contradicts another
// one fails a check and is named in it; a lens measured not to zoom still leaves the zoom checks
// out; a lens that zooms still runs them; a pinch that must log nothing still must.
//
// The stand-in app has no camera picture and takes no taps: the checks of these two cases that
// need those fail in every run here, so the status of a run is 1 throughout and is not what these
// tests read. They read the checks about pinches by their ids. Nothing here ever reaches a real
// device. Run with: npm run test:e2e (the runs take about a minute; they run side by side)
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { describe, it } from 'node:test';
import { fileURLToPath } from 'node:url';

import { EMULATOR, emulator, fakeAdb, runNode } from './fixtures/fake-adb-kit.mjs';
import { SCREEN, TOUCH_SCREEN, startFakeApp } from './fixtures/fake-app.mjs';
import { APP } from './fixtures/simulated-device.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const runner = join(here, '..', 'android-camerax.mjs');

/** The lines as a session logs them (the text after the tag). */
const FIXED = 'g1: zoom ratio=1.0 range=1.0..1.0 requests=0 (this lens does not zoom)';
const FIXED_ASKED = 'g1: zoom ratio=1.0 range=1.0..1.0 requests=3';
const UNKNOWN = 'g1: zoom ratio=1.0 range=unknown requests=0 (the camera reported no zoom state)';
const MALFORMED = 'g1: zoom ratio=1.0 range=NaN..NaN requests=0';
const OUT = 'g1: zoom ratio=2.0 range=1.0..10.0 requests=8';
const BACK = 'g1: zoom ratio=1.0 range=1.0..10.0 requests=8';
/** A session that has a larger still stream to move to: the large-request case gets as far as its pinch. */
const LARGER_ON_OFFER = { sizes: '[4000x3000 1280x960 640x480]', bound: '1280x960', crop: '(0, 0)-(1280, 960)' };

/**
 * What each two-finger gesture of the two cases is answered with, in the order the run sends them:
 * one into a session without enableZoom, the outward pinch and the pinch back in front of the page,
 * one below the preview, the outward pinch and the pinch back behind the page, one in the footer,
 * the one zoom-kept starts from, and one for each rectangle the large-request case tries.
 */
const gesturesOf = ({ off = [], inFront, outside = [], behind, footer = [], kept, large = [] }) => [off, inFront[0], inFront[1], outside, behind[0], behind[1], footer, kept, ...large];

async function run({ gestures, still }) {
  const script = gesturesOf(gestures);
  const rig = fakeAdb({
    attached: [EMULATOR],
    devices: { [EMULATOR]: emulator({ screen: SCREEN, getevent: TOUCH_SCREEN, pinches: { script, sent: 0 } }) },
  });
  const page = await startFakeApp({ dir: rig.dir, serial: EMULATOR, ...(still ? { still } : {}) });
  try {
    const result = await runNode(runner, ['--app-id', APP, '--port', String(page.port), '--out', join(rig.dir, 'out'), '--only', 'gestures,zoomed-large-request'], { env: rig.env(), timeoutMs: 300_000 });
    const results = JSON.parse(readFileSync(join(rig.dir, 'out', 'results.json'), 'utf8'));
    const checks = new Map(results.checks.map((entry) => [entry.id, entry]));
    return {
      ...result,
      sent: rig.state().devices[EMULATOR].pinches.sent,
      scripted: script.length,
      check: (id) => checks.get(id) ?? null,
      status: (id) => checks.get(id)?.status ?? 'no such check',
      /** The checks about pinches and the zoom, by id: what a test compares in one piece. */
      statuses: () => Object.fromEntries(PINCH_CHECKS.map((id) => [id, checks.get(id)?.status ?? null])),
    };
  } finally {
    await page.close();
    rig.remove();
  }
}

const PINCH_CHECKS = [
  'gestures/pinch-input',
  'gestures/off/nothing-happens',
  'gestures/in-front/pinch-zooms',
  'gestures/in-front/pinch-outside',
  'gestures/behind/pinch-zooms',
  'gestures/zoom-kept',
  'zoomed-large-request/zoom-survives-the-upgrade',
  'zoomed-large-request/measurement',
];
const TWICE = /the rear lens was measured twice in this run and the measurements contradict each other: /;
const DUPLICATE = /the session logged 2 "pinch ended" lines for one pinch with the fixed zoom range 1\.\.1, and one of them counts 3 zoom request\(s\) made during the pinch: the two contradict each other/;
const NO_LINE = /two fingers moved apart inside the preview and the session logged no "pinch ended" line: the zoom range was not read/;
const RECTANGLES = ['full', 'square', 'nearly-16-9', 'three-by-four'];

// The four tests under "what stays as it was" are controls: they pass on a runner that reads only
// the first line of a pinch and keeps the early pinches out of the history, too.
describe('android-camerax.mjs and what a pinch told it (the real runner, a simulated adb, a stand-in app)', { concurrency: true }, () => {
  describe('one lens, one history: the early pinches of the run and its later probes are held against each other', () => {
    it('the outward pinches and the pinches back zoom (2 and 1 in the range 1..10, 8 requests each), the later probes of the same lens say 1..1 with no request: zoom-kept and the large request fail - neither is left out as "the lens does not zoom"', async () => {
      const result = await run({ gestures: { inFront: [[OUT], [BACK]], behind: [[OUT], [BACK]], kept: [FIXED], large: RECTANGLES.map(() => [FIXED]) }, still: LARGER_ON_OFFER });

      assert.deepEqual(result.statuses(), {
        'gestures/pinch-input': null,
        'gestures/off/nothing-happens': 'passed',
        'gestures/in-front/pinch-zooms': 'passed',
        'gestures/in-front/pinch-outside': 'passed',
        'gestures/behind/pinch-zooms': 'passed',
        'gestures/zoom-kept': 'failed',
        'zoomed-large-request/zoom-survives-the-upgrade': 'blocked',
        'zoomed-large-request/measurement': 'failed',
      });
      const kept = result.check('gestures/zoom-kept').actual;
      assert.equal(kept.measurement, 'broken');
      assert.match(kept.reason, TWICE);
      assert.match(kept.reason, /gestures\/in-front\/pinch-zooms \(the outward pinch\) read the range 1\.\.10 \(zooms\), gestures\/zoom-kept reads 1\.\.1 \(fixed\)$/);
      const { broken, measuredAndLeftOut } = result.check('zoomed-large-request/measurement').actual;
      assert.deepEqual(measuredAndLeftOut, []);
      assert.equal(broken.length, RECTANGLES.length);
      for (const [index, name] of RECTANGLES.entries()) {
        assert.match(broken[index], new RegExp(`^${name}: the rear lens was measured twice in this run .* zoomed-large-request/${name} reads 1\\.\\.1 \\(fixed\\)$`));
      }
      assert.match(result.out, /FAIL gestures\/zoom-kept /);
      assert.match(result.out, /FAIL zoomed-large-request\/measurement /);
      assert.equal(result.code, 1);
      assert.equal(result.sent, result.scripted, 'every scripted gesture was sent');
    });

    it('the other way round - the early pinches say 1..1, the later probes zoom: the probes fail as well; a lens that was measured fixed is not suddenly one to run the zoom checks on', async () => {
      const result = await run({ gestures: { inFront: [[FIXED], [FIXED]], behind: [[FIXED], [FIXED]], kept: [OUT], large: RECTANGLES.map(() => [OUT]) }, still: LARGER_ON_OFFER });

      assert.equal(result.status('gestures/in-front/pinch-zooms'), 'passed');
      assert.equal(result.status('gestures/behind/pinch-zooms'), 'passed');
      assert.equal(result.status('gestures/zoom-kept'), 'failed');
      assert.match(result.check('gestures/zoom-kept').actual.reason, /read the range 1\.\.1 \(fixed\), gestures\/zoom-kept reads 1\.\.10 \(zooms\)$/);
      assert.equal(result.status('zoomed-large-request/measurement'), 'failed');
      assert.equal(result.status('zoomed-large-request/zoom-survives-the-upgrade'), 'blocked');
    });
  });

  describe('every pinch of a pair is a measurement', () => {
    it('a pinch back with range=unknown (in front) and one whose numbers are no numbers (behind), each after a fixed outward pinch: both checks fail and say which pinch was not measured', async () => {
      const result = await run({ gestures: { inFront: [[FIXED], [UNKNOWN]], behind: [[FIXED], [MALFORMED]], kept: [FIXED] } });

      assert.equal(result.status('gestures/in-front/pinch-zooms'), 'failed');
      const inFront = result.check('gestures/in-front/pinch-zooms').actual;
      assert.equal(inFront.lensZooms, null);
      assert.equal(inFront.problems.length, 1);
      assert.match(inFront.problems[0], /^the pinch back was not measured: the session logged range=unknown: the camera reported no zoom state, so the zoom range of the lens was not measured: pinch ended on g1: zoom ratio=1\.0 range=unknown requests=0/);
      assert.equal(result.status('gestures/behind/pinch-zooms'), 'failed');
      const behind = result.check('gestures/behind/pinch-zooms').actual;
      assert.equal(behind.problems.length, 1);
      assert.match(behind.problems[0], /^the pinch back was not measured: the "pinch ended" line cannot be used \(.*\): pinch ended on g1: zoom ratio=1\.0 range=NaN\.\.NaN requests=0$/);
      // The lens itself was measured, three times, as one that does not zoom: that skip is genuine.
      assert.equal(result.status('gestures/zoom-kept'), 'not run');
      assert.match(result.out, /FAIL gestures\/in-front\/pinch-zooms /);
      assert.match(result.out, /FAIL gestures\/behind\/pinch-zooms /);
    });

    it('a pinch that logs nothing - the outward one in front, the one back behind, the probes: each check fails and names the missing line', async () => {
      const result = await run({ gestures: { inFront: [[], [FIXED]], behind: [[FIXED], []], kept: [], large: RECTANGLES.map(() => []) }, still: LARGER_ON_OFFER });

      assert.equal(result.status('gestures/in-front/pinch-zooms'), 'failed');
      assert.match(result.check('gestures/in-front/pinch-zooms').actual.problems[0], new RegExp(`^the outward pinch was not measured: ${NO_LINE.source}$`));
      assert.equal(result.status('gestures/behind/pinch-zooms'), 'failed');
      assert.match(result.check('gestures/behind/pinch-zooms').actual.problems[0], new RegExp(`^the pinch back was not measured: ${NO_LINE.source}$`));
      assert.equal(result.status('gestures/zoom-kept'), 'failed');
      assert.match(result.check('gestures/zoom-kept').actual.reason, NO_LINE);
      assert.equal(result.status('zoomed-large-request/measurement'), 'failed');
      assert.equal(result.status('zoomed-large-request/zoom-survives-the-upgrade'), 'blocked');
    });
  });

  describe('two lines for one pinch that give the fixed range 1..1, one of them with 3 zoom requests', () => {
    for (const [order, lines] of [
      ['the requests in the second line (0 then 3)', [FIXED, FIXED_ASKED]],
      ['the requests in the first line (3 then 0)', [FIXED_ASKED, FIXED]],
    ]) {
      it(`${order}: no measurement in any of the four places - the outward pinch in front, the pinch back behind, the probe of zoom-kept, the pinch before a large request`, async () => {
        const result = await run({ gestures: { inFront: [lines, [FIXED]], behind: [[FIXED], lines], kept: lines, large: RECTANGLES.map(() => lines) }, still: LARGER_ON_OFFER });

        assert.deepEqual(result.statuses(), {
          'gestures/pinch-input': null,
          'gestures/off/nothing-happens': 'passed',
          'gestures/in-front/pinch-zooms': 'failed',
          'gestures/in-front/pinch-outside': 'passed',
          'gestures/behind/pinch-zooms': 'failed',
          'gestures/zoom-kept': 'failed',
          'zoomed-large-request/zoom-survives-the-upgrade': 'blocked',
          'zoomed-large-request/measurement': 'failed',
        });
        const inFront = result.check('gestures/in-front/pinch-zooms').actual;
        assert.match(inFront.problems[0], new RegExp(`^the outward pinch was not measured: ${DUPLICATE.source}$`));
        assert.deepEqual(inFront.linesLogged, [2, 1]);
        const behind = result.check('gestures/behind/pinch-zooms').actual;
        assert.match(behind.problems[0], new RegExp(`^the pinch back was not measured: ${DUPLICATE.source}$`));
        assert.deepEqual(behind.linesLogged, [1, 2]);
        assert.match(result.check('gestures/zoom-kept').actual.reason, DUPLICATE);
        const { broken } = result.check('zoomed-large-request/measurement').actual;
        assert.equal(broken.length, RECTANGLES.length);
        for (const entry of broken) {
          assert.match(entry, DUPLICATE);
        }
      });
    }
  });

  describe('what stays as it was', () => {
    it('a lens that does not zoom, as the two scene emulators recorded it - five readings 1..1 with no request, no larger still stream on offer: the pinch checks pass, zoom-kept and the large request are left out for the measured reason, nothing fails for a measurement', async () => {
      const result = await run({ gestures: { inFront: [[FIXED], [FIXED]], behind: [[FIXED], [FIXED]], kept: [FIXED] } });

      assert.deepEqual(result.statuses(), {
        'gestures/pinch-input': null,
        'gestures/off/nothing-happens': 'passed',
        'gestures/in-front/pinch-zooms': 'passed',
        'gestures/in-front/pinch-outside': 'passed',
        'gestures/behind/pinch-zooms': 'passed',
        'gestures/zoom-kept': 'not run',
        'zoomed-large-request/zoom-survives-the-upgrade': 'not run',
        'zoomed-large-request/measurement': null,
      });
      assert.equal(result.check('gestures/in-front/pinch-zooms').actual.lensZooms, false);
      assert.equal(result.check('gestures/behind/pinch-zooms').actual.lensZooms, false);
      assert.match(result.check('gestures/zoom-kept').reason, /^the rear lens of this device does not zoom \(measured: range 1\.\.1, from the line the session logged when the pinch ended\)/);
      assert.match(result.check('zoomed-large-request/zoom-survives-the-upgrade').reason, /full: no still size on offer gives more of this rectangle/);
      // Eight gestures, five of them inside a preview that takes pinches: five readings.
      assert.equal(result.sent, 8);
    });

    it('a lens that does not zoom with a larger still stream on offer: the pinch before the large request measures 1..1 for every rectangle, and the check is left out for that', async () => {
      const result = await run({ gestures: { inFront: [[FIXED], [FIXED]], behind: [[FIXED], [FIXED]], kept: [FIXED], large: RECTANGLES.map(() => [FIXED]) }, still: LARGER_ON_OFFER });

      assert.equal(result.status('gestures/zoom-kept'), 'not run');
      assert.equal(result.status('zoomed-large-request/zoom-survives-the-upgrade'), 'not run');
      assert.equal(result.status('zoomed-large-request/measurement'), 'no such check');
      const reason = result.check('zoomed-large-request/zoom-survives-the-upgrade').reason;
      for (const name of RECTANGLES) {
        assert.ok(reason.includes(`${name}: the lens reports the fixed zoom range 1..1`), name);
      }
      assert.equal(result.sent, 12);
    });

    it('a lens that zooms, as the API 36 emulator with the default cameras recorded it - six readings 1..10, the pinch before the large request with 7 requests at 2: the pinch checks and zoom-kept pass, and the large request is tried with that reading', async () => {
      const result = await run({
        gestures: { inFront: [[OUT], [BACK]], behind: [[OUT], [BACK]], kept: [OUT], large: [['g1: zoom ratio=2.0 range=1.0..10.0 requests=7']] },
        still: LARGER_ON_OFFER,
      });

      assert.equal(result.status('gestures/pinch-input'), 'no such check');
      assert.equal(result.status('gestures/in-front/pinch-zooms'), 'passed');
      assert.equal(result.check('gestures/in-front/pinch-zooms').actual.lensZooms, true);
      assert.equal(result.status('gestures/behind/pinch-zooms'), 'passed');
      assert.equal(result.status('gestures/zoom-kept'), 'passed');
      assert.equal(result.status('zoomed-large-request/measurement'), 'no such check');
      // The stand-in app has no pictures, so the check of the pictures cannot pass here; it was
      // tried - not left out, not blocked - on the first rectangle, with the ratio the pinch set.
      const large = result.check('zoomed-large-request/zoom-survives-the-upgrade');
      assert.equal(large.status, 'failed');
      assert.match(large.title, /\(rectangle full\)$/);
      assert.deepEqual([large.actual.zoom.set, large.actual.zoom.range], [2, [1, 10]]);
      assert.equal(result.sent, 9);
    });

    it('a pinch that must log nothing still must: a line after the pinch into a session without enableZoom, below the preview, or in the footer fails the check it belongs to', async () => {
      const result = await run({ gestures: { off: [FIXED], inFront: [[FIXED], [FIXED]], outside: [FIXED], behind: [[FIXED], [FIXED]], footer: [FIXED], kept: [FIXED] } });

      assert.equal(result.status('gestures/off/nothing-happens'), 'failed');
      assert.equal(result.status('gestures/in-front/pinch-outside'), 'failed');
      assert.equal(result.status('gestures/behind/pinch-zooms'), 'failed');
      // The pair in front was measured without fault, and the lens is still the one that does not zoom.
      assert.equal(result.status('gestures/in-front/pinch-zooms'), 'passed');
      assert.equal(result.status('gestures/zoom-kept'), 'not run');
    });
  });
});
