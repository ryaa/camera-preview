// Tests of what the two zoom cases of android-camerax.mjs do with what a pinch established
// (pinchPlan, zoomCheckPlan and createLensLedger of e2e/lib/zoom-reading.mjs): run the check, leave
// it out, or fail. A check is left out for one reason only on the verified emulator the run works
// on - the lens was measured not to zoom. Everything that is missing, not known or contradictory
// fails. What the cases of the run itself decide - the real runner, with simulated pinch readings -
// is in camerax-runner-pinch.test.mjs. Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { createTouch } from '../lib/touch.mjs';
import { classifyZoomReading, createLensLedger, parsePinchEnd, pinchInput, pinchPlan, zoomCheckPlan } from '../lib/zoom-reading.mjs';

const line = (rest) => `12-25 12:00:01.123 D/CameraXPreviewSession( 4321): pinch ended on ${rest}`;
const BOX = { left: 110, top: 330, right: 769, bottom: 1209, width: 660, height: 880 };
const VERIFIED = { verifiedEmulator: true };
const GETEVENT = `add device 1: /dev/input/event1
  name:     "virtio_input_multi_touch_1"
    events:
      ABS (0003): ABS_MT_POSITION_X     : value 0, min 0, max 32767, fuzz 0, flat 0, resolution 0
                ABS_MT_POSITION_Y     : value 0, min 0, max 32767, fuzz 0, flat 0, resolution 0
`;
/** The device as the touch helper sees it. Every `getprop` answers nothing: such a read has failed. */
const deviceWith = (getevent) => ({ tryShell: (command) => (command.startsWith('getevent') ? getevent : ''), shell: () => '', adb: () => 'OK', sleep: () => Promise.resolve() });
/** What the run hands to both cases: the pinch input of its touch helper. */
const inputOf = (facts, getevent = GETEVENT) => pinchInput(createTouch(deviceWith(getevent), { width: 1080, height: 1920 }, facts).pinchSupport());

const ZOOMS = 'g4: zoom ratio=2.0 range=1.0..10.0 requests=6';
const FIXED = 'g4: zoom ratio=1.0 range=1.0..1.0 requests=0';
const UNKNOWN = 'g4: zoom ratio=1.0 range=unknown requests=0 (the camera reported no zoom state)';

describe('pinchPlan', () => {
  it('runs when a pinch can be sent', () => {
    assert.deepEqual(pinchPlan(inputOf({ emulator: true }), VERIFIED), { action: 'run', reason: null });
    assert.deepEqual(pinchPlan(inputOf({ emulator: true })), { action: 'run', reason: null });
  });

  it('fails on the verified emulator for everything else - nothing there is "unsupported"', () => {
    // The touch screen was not found.
    const noScreen = pinchPlan(inputOf({ emulator: true }, ''), VERIFIED);
    assert.equal(noScreen.action, 'fail');
    assert.match(noScreen.reason, /no touch screen was found/);
    // Nobody passed on what the device is.
    const notSaid = pinchPlan(inputOf(undefined), VERIFIED);
    assert.equal(notSaid.action, 'fail');
    assert.match(notSaid.reason, /whether the device is an emulator was not established/);
    // The input says "not an emulator" about the device the run verified as one.
    const contradicted = pinchPlan(inputOf({ emulator: false }), VERIFIED);
    assert.equal(contradicted.action, 'fail');
    assert.match(contradicted.reason, /the run verified its device as a test emulator, and the pinch input says that it is none \(.*not an emulator.*\): the two contradict each other/);
    assert.equal(pinchPlan(undefined, VERIFIED).action, 'fail');
    assert.equal(pinchPlan(null, VERIFIED).action, 'fail');
  });

  it('leaves a check out only for a device that is established not to be an emulator, in a run that may work on one', () => {
    const plan = pinchPlan(inputOf({ emulator: false }), { verifiedEmulator: false });
    assert.equal(plan.action, 'skip');
    assert.match(plan.reason, /not an emulator/);
    // Not for one of which nothing is known.
    assert.equal(pinchPlan(inputOf(undefined), { verifiedEmulator: false }).action, 'fail');
    assert.equal(pinchPlan(inputOf({ emulator: true }, ''), { verifiedEmulator: false }).action, 'fail');
  });
});

describe('zoomCheckPlan', () => {
  const lens = (rest, input = inputOf({ emulator: true }), box = BOX) => classifyZoomReading({ input, box, readings: rest === null ? null : [].concat(rest).map((text) => parsePinchEnd(line(text))) });

  it('runs the check on a lens that zooms', () => {
    assert.deepEqual(zoomCheckPlan(lens(ZOOMS), VERIFIED), { action: 'run', reason: 'the lens zooms from 1 to 10', measured: true });
  });

  it('leaves the check out for a lens that was measured not to zoom: the genuine skip, kept', () => {
    assert.deepEqual(zoomCheckPlan(lens(FIXED), VERIFIED), { action: 'skip', reason: 'the lens reports the fixed zoom range 1..1', measured: true });
  });

  it('fails for a measurement that is missing, not known or contradictory', () => {
    for (const [what, verdict, reason] of [
      ['the camera gave no zoom state', lens(UNKNOWN), /range=unknown: the camera reported no zoom state/],
      ['no line was logged', lens(null), /logged no "pinch ended" line/],
      ['the preview rectangle was not found', lens(ZOOMS, undefined, null), /preview rectangle was not found/],
      ['a number is no number', lens('g4: zoom ratio=1.0 range=NaN..NaN requests=0'), /cannot be used/],
      ['two lines, two ranges', lens([ZOOMS, FIXED]), /contradict each other/],
      ['a fixed range and zoom requests', lens('g4: zoom ratio=1.0 range=1.0..1.0 requests=2'), /contradict each other/],
      ['the touch screen was not found', lens(null, inputOf({ emulator: true }, '')), /no touch screen was found/],
      ['nobody said what the device is', lens(null, inputOf(undefined)), /was not established/],
      ['"not an emulator" on the verified emulator', lens(null, inputOf({ emulator: false })), /contradict each other/],
      ['no verdict at all', undefined, /was not measured/],
    ]) {
      const plan = zoomCheckPlan(verdict, VERIFIED);
      assert.equal(plan.action, 'fail', what);
      assert.equal(plan.measured, false, what);
      assert.match(plan.reason, reason, what);
    }
  });

  it('a skip that rests on no reading of the lens exists only away from the verified emulator, and says so', () => {
    const plan = zoomCheckPlan(lens(null, inputOf({ emulator: false })), { verifiedEmulator: false });
    assert.equal(plan.action, 'skip');
    assert.equal(plan.measured, false);
  });
});

describe('createLensLedger', () => {
  const verdict = (rest) => classifyZoomReading({ input: { kind: 'available', reason: null }, box: BOX, readings: [parsePinchEnd(line(rest))] });

  it('passes a measurement on, and a second one of the same lens that agrees with it', () => {
    const ledger = createLensLedger();
    const first = verdict(ZOOMS);
    assert.equal(ledger.note('rear', 'gestures/zoom-kept', first), first);
    const second = verdict('g9: zoom ratio=3.0 range=1.0..10.0 requests=4');
    assert.equal(ledger.note('rear', 'zoomed-large-request/full', second), second);
  });

  it('makes a failure of a lens that is measured fixed after it was measured to zoom - and of the reverse', () => {
    const ledger = createLensLedger();
    ledger.note('rear', 'gestures/zoom-kept', verdict(ZOOMS));

    const contradicted = ledger.note('rear', 'zoomed-large-request/square', verdict(FIXED));

    assert.equal(contradicted.kind, 'broken');
    assert.equal(contradicted.reason, 'the rear lens was measured twice in this run and the measurements contradict each other: gestures/zoom-kept read the range 1..10 (zooms), zoomed-large-request/square reads 1..1 (fixed)');
    // What would have been a skip is a failure.
    assert.equal(zoomCheckPlan(contradicted, VERIFIED).action, 'fail');

    const reverse = createLensLedger();
    reverse.note('rear', 'gestures/zoom-kept', verdict(FIXED));
    assert.equal(zoomCheckPlan(reverse.note('rear', 'zoomed-large-request/full', verdict(ZOOMS)), VERIFIED).action, 'fail');
  });

  it('makes a failure of another range for the same lens, keeps the lenses apart, and leaves a verdict that is no measurement as it is', () => {
    const ledger = createLensLedger();
    ledger.note('rear', 'gestures/zoom-kept', verdict(ZOOMS));

    assert.equal(ledger.note('rear', 'zoomed-large-request/full', verdict('g9: zoom ratio=2.0 range=1.0..4.0 requests=4')).kind, 'broken');
    // The other lens has its own range.
    assert.equal(ledger.note('front', 'somewhere', verdict(FIXED)).kind, 'fixed');
    // A broken reading is neither recorded nor changed; the next good one is still compared with the first.
    const broken = verdict(UNKNOWN);
    assert.equal(ledger.note('rear', 'zoomed-large-request/square', broken), broken);
    assert.equal(ledger.note('rear', 'zoomed-large-request/three-by-four', verdict(ZOOMS)).kind, 'zooms');
  });
});

describe('the two zoom cases of the run (gestures/zoom-kept and zoomed-large-request/zoom-survives-the-upgrade)', () => {
  /**
   * What either case does: the pinch plan first, then - when a pinch can be sent - the plan for
   * the lens the pinch measured. `facts` is what the run passes to its touch helper.
   */
  const decide = ({ facts, getevent = GETEVENT, box = BOX, lines, ledger = createLensLedger(), where }) => {
    const input = inputOf(facts, getevent);
    const pinchable = pinchPlan(input, VERIFIED);
    const readings = pinchable.action === 'run' && box && lines ? lines.map((text) => parsePinchEnd(line(text))) : null;
    return { pinchable, plan: zoomCheckPlan(ledger.note('rear', where, classifyZoomReading({ input, box, readings })), VERIFIED) };
  };

  for (const where of ['gestures/zoom-kept', 'zoomed-large-request/full']) {
    it(`${where}: an emulator whose property read fails is still the verified emulator - the check runs on a lens that zooms`, () => {
      const { pinchable, plan } = decide({ facts: { emulator: true }, lines: [ZOOMS], where });
      assert.equal(pinchable.action, 'run');
      assert.equal(plan.action, 'run');
    });

    it(`${where}: the same emulator without the verified fact fails - it is not left out as "unsupported"`, () => {
      const { pinchable, plan } = decide({ facts: undefined, lines: [ZOOMS], where });
      assert.equal(pinchable.action, 'fail');
      assert.equal(plan.action, 'fail');
      assert.match(plan.reason, /whether the device is an emulator was not established/);
    });

    it(`${where}: missing, unknown and conflicting measurements fail on the capable set-up`, () => {
      for (const [what, scenario] of [
        ['the touch screen was not found', { getevent: '', lines: [ZOOMS] }],
        ['the preview rectangle was not found', { box: null, lines: [ZOOMS] }],
        ['no line', { lines: [] }],
        ['the range is not known', { lines: [UNKNOWN] }],
        ['two ranges', { lines: [ZOOMS, FIXED] }],
        ['a fixed range and requests', { lines: ['g4: zoom ratio=1.0 range=1.0..1.0 requests=1'] }],
      ]) {
        const { plan } = decide({ facts: { emulator: true }, where, ...scenario });
        assert.equal(plan.action, 'fail', what);
        assert.equal(plan.measured, false, what);
      }
    });

    it(`${where}: a lens measured not to zoom still leaves the check out`, () => {
      const { pinchable, plan } = decide({ facts: { emulator: true }, lines: [FIXED], where });
      assert.equal(pinchable.action, 'run');
      assert.deepEqual(plan, { action: 'skip', reason: 'the lens reports the fixed zoom range 1..1', measured: true });
    });
  }

  it('one lens, both cases: "fixed" in the second after "zooms" in the first is a failure of the second', () => {
    const ledger = createLensLedger();
    assert.equal(decide({ facts: { emulator: true }, lines: [ZOOMS], ledger, where: 'gestures/zoom-kept' }).plan.action, 'run');
    const second = decide({ facts: { emulator: true }, lines: [FIXED], ledger, where: 'zoomed-large-request/full' }).plan;
    assert.equal(second.action, 'fail');
    assert.match(second.reason, /measured twice in this run and the measurements contradict each other/);
  });
});
