// Tests of what a pinch told a run about the lens (e2e/lib/zoom-reading.mjs): a lens that does not
// zoom is a measured fact and may leave a check out; a measurement that did not happen may not.
// Every line a pinch logged counts, in whatever order; an outward pinch and the pinch back are
// judged together (judgePinchPair). What the real runner makes of all this in its cases is in
// camerax-runner-pinch.test.mjs. Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { parseSizes } from '../lib/still-streams.mjs';
import { createTouch } from '../lib/touch.mjs';
import { FIXED_RANGE_EPSILON, classifyZoomReading, createLensLedger, judgePinchPair, parsePinchEnd, pinchInput, unreadableStillStreams, zoomCheckPlan } from '../lib/zoom-reading.mjs';

const line = (rest) => `12-25 12:00:01.123 D/CameraXPreviewSession( 4321): pinch ended on ${rest}`;
const AVAILABLE = { kind: 'available', reason: null };
const BOX = { left: 110, top: 330, right: 769, bottom: 1209, width: 660, height: 880 };

describe('parsePinchEnd', () => {
  it('reads the line a session logs when a pinch ends', () => {
    assert.deepEqual(parsePinchEnd(line('g7: zoom ratio=2.0 range=1.0..10.0 requests=6')), { generation: 7, ratio: 2, min: 1, max: 10, requests: 6, malformed: null });
    assert.deepEqual(parsePinchEnd(line('g12: zoom ratio=1.0 range=1.0..1.0 requests=0')), { generation: 12, ratio: 1, min: 1, max: 1, requests: 0, malformed: null });
    assert.deepEqual(parsePinchEnd(line('g3: zoom ratio=1.9987 range=0.6..8 requests=11')), { generation: 3, ratio: 1.9987, min: 0.6, max: 8, requests: 11, malformed: null });
  });

  it('is null for a line that is not about the end of a pinch', () => {
    for (const text of [null, undefined, '', 'D/CameraXPreviewSession( 1): zoom g7 pinch ratio=1.5', 'D/CameraXPreviewSession( 1): zoom restored on g7: 2.0']) {
      assert.equal(parsePinchEnd(text), null);
    }
  });

  it('keeps a line whose numbers cannot be used, and says what is wrong with it', () => {
    for (const [rest, wrong] of [
      ['g7: zoom ratio=NaN range=1.0..10.0 requests=6', /^ratio is not a number$/],
      ['g7: zoom ratio=2.0 range=NaN..NaN requests=6', /^min is not a number; max is not a number$/],
      ['g7: zoom ratio=2.0 range=null..10.0 requests=6', /^min is not a number$/],
      ['g7: zoom ratio=Infinity range=1.0..10.0 requests=6', /^ratio is not a number$/],
      ['g7: zoom ratio=2.0 range=1.0..10.0 requests=-1', /^requests is not a number$/],
      ['g7: zoom ratio=2.0 range=10.0..1.0 requests=6', /the range 10\.\.1 ends before it starts/],
      ['g7: zoom ratio=2.0 range=0.0..10.0 requests=6', /^the range starts at 0$/],
      ['g7: zoom ratio=12.5 range=1.0..10.0 requests=6', /^the ratio 12\.5 is outside the range 1\.\.10$/],
      ['g7: zoom ratio=0.5 range=1.0..10.0 requests=6', /^the ratio 0\.5 is outside the range 1\.\.10$/],
      ['g7: zoom ratio=1e1 range=1.0..10.0 requests=6', /^ratio is not a number$/],
      ['gX: zoom ratio=2.0 range=1.0..10.0 requests=6', /^generation is not a number$/],
    ]) {
      const reading = parsePinchEnd(line(rest));
      assert.match(reading.malformed, wrong, rest);
      assert.equal(reading.text, `pinch ended on ${rest}`, rest);
    }
  });

  it('keeps a line that has lost its fields altogether', () => {
    for (const rest of ['g7', 'g7: zoom ratio=2.0', 'g7: zoom ratio=2.0 range=1.0 requests=6', 'g7: zoom range=1.0..10.0 requests=6']) {
      const reading = parsePinchEnd(line(rest));
      assert.match(reading.malformed, /does not have the form/, rest);
      assert.ok(Number.isNaN(reading.min) && Number.isNaN(reading.max) && Number.isNaN(reading.ratio), rest);
    }
  });

  it('reads the line of a camera that gave no zoom state as a range that is not known - not as a range, and not as 1..1', () => {
    const rest = 'g7: zoom ratio=1.0 range=unknown requests=0 (the camera reported no zoom state)';
    const reading = parsePinchEnd(line(rest));

    assert.equal(reading.unknown, true);
    assert.equal(reading.generation, 7);
    assert.equal(reading.ratio, 1);
    assert.equal(reading.requests, 0);
    assert.ok(Number.isNaN(reading.min) && Number.isNaN(reading.max));
    assert.match(reading.malformed, /^the session logged range=unknown: the camera reported no zoom state, so the zoom range of the lens was not measured$/);
    assert.equal(reading.text, `pinch ended on ${rest}`);
    // A range that was measured is never marked so, the one without room in it included.
    assert.equal(parsePinchEnd(line('g7: zoom ratio=1.0 range=1.0..1.0 requests=0')).unknown, undefined);
    // "unknown" where a number belongs is a line that cannot be used, as before.
    assert.match(parsePinchEnd(line('g7: zoom ratio=1.0 range=unknown..1.0 requests=0')).malformed, /^min is not a number$/);
  });

  it('allows a ratio a rounding step outside the range, not more', () => {
    assert.equal(parsePinchEnd(line('g1: zoom ratio=10.05 range=1.0..10.0 requests=3')).malformed, null);
    assert.match(parsePinchEnd(line('g1: zoom ratio=10.2 range=1.0..10.0 requests=3')).malformed, /outside the range/);
  });
});

describe('pinchInput', () => {
  it('knows a device that cannot be sent a pinch from an emulator whose touch screen was not found', () => {
    assert.deepEqual(pinchInput({ emulator: true, touchScreen: true }), AVAILABLE);
    assert.equal(pinchInput({ emulator: false, touchScreen: true }).kind, 'unsupported');
    assert.equal(pinchInput({ emulator: false, touchScreen: false }).kind, 'unsupported');
    assert.match(pinchInput({ emulator: false, touchScreen: true }).reason, /not an emulator/);
    assert.equal(pinchInput({ emulator: true, touchScreen: false }).kind, 'broken');
    assert.match(pinchInput({ emulator: true, touchScreen: false }).reason, /no touch screen was found/);
  });

  it('does not take "nobody established what the device is" for "not an emulator"', () => {
    for (const support of [undefined, null, {}, { emulator: null, touchScreen: true }, { emulator: undefined, touchScreen: true }, { emulator: '', touchScreen: true }]) {
      const input = pinchInput(support);
      assert.equal(input.kind, 'broken', JSON.stringify(support));
      assert.match(input.reason, /whether the device is an emulator was not established/);
    }
  });

  it('an emulator with a touch screen whose property read fails: a pinch can be sent with what the run verified, and without it the answer is "not known" - never "unsupported"', () => {
    // `getevent -lp` shows a touch screen; every `getprop` answers nothing (the read failed).
    const getevent = `add device 1: /dev/input/event1
  name:     "virtio_input_multi_touch_1"
    events:
      ABS (0003): ABS_MT_POSITION_X     : value 0, min 0, max 32767, fuzz 0, flat 0, resolution 0
                ABS_MT_POSITION_Y     : value 0, min 0, max 32767, fuzz 0, flat 0, resolution 0
`;
    const device = { tryShell: (command) => (command.startsWith('getevent') ? getevent : ''), shell: () => '', adb: () => 'OK', sleep: () => Promise.resolve() };
    const display = { width: 1080, height: 1920 };

    // With the fact the run verified about its target.
    assert.deepEqual(pinchInput(createTouch(device, display, { emulator: true }).pinchSupport()), AVAILABLE);

    // Without it.
    const unknown = pinchInput(createTouch(device, display).pinchSupport());
    assert.equal(unknown.kind, 'broken');
    // Neither zoom case may read that as a device that cannot be sent a pinch.
    assert.equal(classifyZoomReading({ input: unknown, box: BOX, readings: null }).kind, 'broken');
  });
});

describe('classifyZoomReading', () => {
  const read = (rest) => [parsePinchEnd(line(rest))];

  it('a measured range without room in it is a lens that does not zoom: the one genuine reason to leave a check out', () => {
    const verdict = classifyZoomReading({ input: AVAILABLE, box: BOX, readings: read('g4: zoom ratio=1.0 range=1.0..1.0 requests=0') });
    assert.equal(verdict.kind, 'fixed');
    assert.equal(verdict.reason, 'the lens reports the fixed zoom range 1..1');
    assert.equal(verdict.reading.max, 1);
    // Ends that differ by less than a ratio can be told apart are the same end.
    assert.equal(classifyZoomReading({ input: AVAILABLE, box: BOX, readings: read(`g4: zoom ratio=1.0 range=1.0..${1 + FIXED_RANGE_EPSILON} requests=0`) }).kind, 'fixed');
    assert.equal(classifyZoomReading({ input: AVAILABLE, box: BOX, readings: read('g4: zoom ratio=1.0 range=1.0..1.01 requests=0') }).kind, 'zooms');
  });

  it('a readable range with room in it zooms', () => {
    const verdict = classifyZoomReading({ input: AVAILABLE, box: BOX, readings: read('g4: zoom ratio=2.0 range=1.0..10.0 requests=6') });
    assert.equal(verdict.kind, 'zooms');
    assert.deepEqual(verdict.reading, { generation: 4, ratio: 2, min: 1, max: 10, requests: 6, malformed: null });
  });

  it('a device that cannot be sent a pinch at all is unsupported, whatever else is missing', () => {
    const input = pinchInput({ emulator: false, touchScreen: true });
    assert.deepEqual(classifyZoomReading({ input, box: null, readings: null }), { kind: 'unsupported', reason: input.reason, reading: null });
  });

  it('missing preview bounds are a broken measurement, not a lens that does not zoom', () => {
    for (const box of [null, undefined, { width: 0, height: 880 }, { width: 660, height: NaN }, {}]) {
      const verdict = classifyZoomReading({ input: AVAILABLE, box, readings: read('g4: zoom ratio=2.0 range=1.0..10.0 requests=6') });
      assert.equal(verdict.kind, 'broken');
      assert.match(verdict.reason, /the preview rectangle was not found on screen/);
    }
  });

  it('a pinch that was not observed is a broken measurement', () => {
    for (const readings of [null, undefined, [], [null]]) {
      const verdict = classifyZoomReading({ input: AVAILABLE, box: BOX, readings });
      assert.equal(verdict.kind, 'broken');
      assert.match(verdict.reason, /logged no "pinch ended" line: the zoom range was not read/);
    }
  });

  it('a malformed reading is a broken measurement, with the line as it was logged', () => {
    for (const rest of ['g4: zoom ratio=NaN range=NaN..NaN requests=0', 'g4: zoom ratio=1.0 range=1.0..NaN requests=0', 'g4: zoom ratio=1.0 range=2.0..1.0 requests=0', 'g4: zoom']) {
      const verdict = classifyZoomReading({ input: AVAILABLE, box: BOX, readings: read(rest) });
      assert.equal(verdict.kind, 'broken', rest);
      assert.ok(verdict.reason.includes(`pinch ended on ${rest}`), rest);
    }
    // What the runner made of these before: "range NaN..NaN", "the lens does not zoom", a skip.
    assert.notEqual(classifyZoomReading({ input: AVAILABLE, box: BOX, readings: read('g4: zoom ratio=1.0 range=NaN..NaN requests=0') }).kind, 'fixed');
  });

  it('a range the camera did not give is a broken measurement: not a lens that does not zoom, and not a device without pinch', () => {
    const verdict = classifyZoomReading({ input: AVAILABLE, box: BOX, readings: read('g4: zoom ratio=1.0 range=unknown requests=0 (the camera reported no zoom state)') });

    assert.equal(verdict.kind, 'broken');
    assert.match(verdict.reason, /^the session logged range=unknown: the camera reported no zoom state, so the zoom range of the lens was not measured: pinch ended on g4: zoom ratio=1\.0 range=unknown requests=0 \(the camera reported no zoom state\)$/);
    assert.equal(verdict.reading.unknown, true);
    // What the same camera is when it does say that its lens has no room: a measured fact.
    assert.equal(classifyZoomReading({ input: AVAILABLE, box: BOX, readings: read('g4: zoom ratio=1.0 range=1.0..1.0 requests=0') }).kind, 'fixed');
  });

  it('measurements that contradict each other are a broken measurement', () => {
    const both = (...rest) => rest.map((text) => parsePinchEnd(line(text)));

    // Two lines for one pinch that give different ranges: which one is the lens?
    const twoRanges = classifyZoomReading({ input: AVAILABLE, box: BOX, readings: both('g4: zoom ratio=2.0 range=1.0..10.0 requests=6', 'g4: zoom ratio=1.0 range=1.0..1.0 requests=0') });
    assert.equal(twoRanges.kind, 'broken');
    assert.match(twoRanges.reason, /logged 2 "pinch ended" lines for one pinch and they give different zoom ranges \(1\.\.10 and 1\.\.1\): the measurements contradict each other/);
    // The other way round as well: "fixed" first does not win.
    assert.equal(classifyZoomReading({ input: AVAILABLE, box: BOX, readings: both('g4: zoom ratio=1.0 range=1.0..1.0 requests=0', 'g4: zoom ratio=2.0 range=1.0..10.0 requests=6') }).kind, 'broken');
    // A second line that cannot be used, or that says the range is not known.
    assert.equal(classifyZoomReading({ input: AVAILABLE, box: BOX, readings: both('g4: zoom ratio=1.0 range=1.0..1.0 requests=0', 'g4: zoom ratio=1.0 range=NaN..NaN requests=0') }).kind, 'broken');
    assert.equal(classifyZoomReading({ input: AVAILABLE, box: BOX, readings: both('g4: zoom ratio=1.0 range=1.0..1.0 requests=0', 'g4: zoom ratio=1.0 range=unknown requests=0 (the camera reported no zoom state)') }).kind, 'broken');
    // A range without room in it AND ratios asked of the camera during the pinch.
    const fixedYetAsked = classifyZoomReading({ input: AVAILABLE, box: BOX, readings: both('g4: zoom ratio=1.0 range=1.0..1.0 requests=3') });
    assert.equal(fixedYetAsked.kind, 'broken');
    assert.match(fixedYetAsked.reason, /the fixed zoom range 1\.\.1 and 3 zoom request\(s\) made during the pinch: the two contradict each other/);

    // Two lines that agree are one measurement.
    assert.equal(classifyZoomReading({ input: AVAILABLE, box: BOX, readings: both('g4: zoom ratio=2.0 range=1.0..10.0 requests=6', 'g4: zoom ratio=2.5 range=1.0..10.0 requests=2') }).kind, 'zooms');
    assert.equal(classifyZoomReading({ input: AVAILABLE, box: BOX, readings: both('g4: zoom ratio=1.0 range=1.0..1.0 requests=0', 'g4: zoom ratio=1.0 range=1.0..1.0 requests=0') }).kind, 'fixed');
  });

  describe('every line of a pinch is judged, wherever among the lines it stands', () => {
    const both = (...rest) => rest.map((text) => parsePinchEnd(line(text)));
    const verdictOf = (...rest) => classifyZoomReading({ input: AVAILABLE, box: BOX, readings: both(...rest) });
    const FIXED = 'g4: zoom ratio=1.0 range=1.0..1.0 requests=0';
    const ZOOMS = 'g4: zoom ratio=2.0 range=1.0..10.0 requests=6';

    it('two fixed readings of which one counts zoom requests are no measurement - with the requests in the second line as much as in the first', () => {
      const asked = 'g4: zoom ratio=1.0 range=1.0..1.0 requests=3';
      for (const [order, lines] of [
        ['0 then 3', [FIXED, asked]],
        ['3 then 0', [asked, FIXED]],
      ]) {
        const verdict = verdictOf(...lines);
        assert.equal(verdict.kind, 'broken', order);
        assert.equal(
          verdict.reason,
          'the session logged 2 "pinch ended" lines for one pinch with the fixed zoom range 1..1, and one of them counts 3 zoom request(s) made during the pinch: the two contradict each other',
          order,
        );
        assert.equal(verdict.reading.requests, 3, order);
        assert.equal(zoomCheckPlan(verdict, { verifiedEmulator: true }).action, 'fail', order);
      }
      // Three lines, the one with requests in the middle.
      assert.equal(verdictOf(FIXED, asked, FIXED).kind, 'broken');
    });

    it('a line whose range is not known, or that cannot be used, leaves no measurement in either place', () => {
      const unknown = 'g4: zoom ratio=1.0 range=unknown requests=0 (the camera reported no zoom state)';
      const malformed = 'g4: zoom ratio=1.0 range=NaN..NaN requests=0';
      for (const good of [FIXED, ZOOMS]) {
        for (const bad of [unknown, malformed, 'g4: zoom']) {
          for (const lines of [[good, bad], [bad, good], [good, bad, good]]) {
            const verdict = verdictOf(...lines);
            assert.equal(verdict.kind, 'broken', lines.join(' | '));
            assert.match(verdict.reason, new RegExp(`^the session logged ${lines.length} "pinch ended" lines for one pinch and one of them cannot be used \\(`), lines.join(' | '));
            assert.ok(verdict.reason.endsWith(`pinch ended on ${bad}`), lines.join(' | '));
          }
        }
      }
      assert.match(verdictOf(unknown, FIXED).reason, /cannot be used \(the session logged range=unknown: the camera reported no zoom state/);
    });

    it('two ranges are a contradiction in either order, and so are two sessions', () => {
      for (const lines of [[ZOOMS, FIXED], [FIXED, ZOOMS], [ZOOMS, ZOOMS, 'g4: zoom ratio=2.0 range=1.0..8.0 requests=6']]) {
        const verdict = verdictOf(...lines);
        assert.equal(verdict.kind, 'broken', lines.join(' | '));
        assert.match(verdict.reason, /they give different zoom ranges .*: the measurements contradict each other$/, lines.join(' | '));
      }
      const sessions = verdictOf(ZOOMS, 'g5: zoom ratio=2.0 range=1.0..10.0 requests=6');
      assert.equal(sessions.kind, 'broken');
      assert.match(sessions.reason, /they come from different sessions \(g4 and g5\)/);
    });

    it('lines that agree are one measurement: where the pinch ended is its last line, what it asked of the camera all of them', () => {
      const verdict = verdictOf('g4: zoom ratio=1.5 range=1.0..10.0 requests=6', 'g4: zoom ratio=2.0 range=1.0..10.0 requests=2');
      assert.equal(verdict.kind, 'zooms');
      assert.deepEqual(verdict.reading, { generation: 4, ratio: 2, min: 1, max: 10, requests: 8, malformed: null, lines: 2 });
      // Requests in one line only do not make a zooming lens contradictory, in either order.
      assert.equal(verdictOf('g4: zoom ratio=2.0 range=1.0..10.0 requests=0', ZOOMS).kind, 'zooms');
      assert.equal(verdictOf(ZOOMS, 'g4: zoom ratio=2.0 range=1.0..10.0 requests=0').kind, 'zooms');
      const fixed = verdictOf(FIXED, FIXED, FIXED);
      assert.equal(fixed.kind, 'fixed');
      assert.equal(fixed.reading.requests, 0);
      assert.equal(fixed.reading.lines, 3);
    });
  });

  it('an emulator on which no pinch can be sent is a broken measurement too', () => {
    const input = pinchInput({ emulator: true, touchScreen: false });
    assert.deepEqual(classifyZoomReading({ input, box: BOX, readings: null }), { kind: 'broken', reason: input.reason, reading: null });
    assert.equal(classifyZoomReading({ input: undefined, box: BOX, readings: null }).kind, 'broken');
  });
});

describe('judgePinchPair: an outward pinch and the pinch back, inside the preview of a session with enableZoom', () => {
  const VERIFIED = { verifiedEmulator: true };
  /** One pinch as the run reads it: every line it logged, classified, and entered in the history of the lens. */
  const reader = (ledger = createLensLedger()) => (where, ...rest) =>
    ledger.note('rear', where, classifyZoomReading({ input: AVAILABLE, box: BOX, readings: rest.map((text) => parsePinchEnd(line(text))) }));
  const FIXED = 'g1: zoom ratio=1.0 range=1.0..1.0 requests=0 (this lens does not zoom)';
  const UNKNOWN = 'g1: zoom ratio=1.0 range=unknown requests=0 (the camera reported no zoom state)';
  const out = (requests = 8) => `g1: zoom ratio=2.0 range=1.0..10.0 requests=${requests}`;
  const back = (requests = 8) => `g1: zoom ratio=1.0 range=1.0..10.0 requests=${requests}`;

  it('a lens that zooms: out to twice, back to where it was, and the picture between them at the ratio the pinch ended at', () => {
    const read = reader();
    const verdict = judgePinchPair({ out: read('out', out()), back: read('back', back()), pictureZoom: 2 });
    assert.deepEqual(verdict, { pass: true, lensZooms: true, problems: [] });
    // Behind the page no picture is taken between the two.
    assert.equal(judgePinchPair({ out: read('out', out()), back: read('back', back()) }).pass, true);
  });

  it('asks for no particular number of zoom requests on a lens that zooms - one is enough, none is not', () => {
    for (const requests of [1, 3, 7, 8, 40]) {
      const read = reader();
      assert.equal(judgePinchPair({ out: read('out', out(requests)), back: read('back', back(requests)), pictureZoom: 2 }).pass, true, String(requests));
    }
    const read = reader();
    const none = judgePinchPair({ out: read('out', out(0)), back: read('back', back()), pictureZoom: 2 });
    assert.equal(none.pass, false);
    assert.deepEqual(none.problems, ['the outward pinch asked the camera for no ratio']);
  });

  it('a lens that zooms less than the fingers ask for ends at the end of its range, and at its start on the way back', () => {
    const read = reader();
    const verdict = judgePinchPair({ out: read('out', 'g1: zoom ratio=1.5 range=1.0..1.5 requests=4'), back: read('back', 'g1: zoom ratio=1.0 range=1.0..1.5 requests=3'), pictureZoom: 1.5 });
    assert.equal(verdict.pass, true, verdict.problems.join('; '));
  });

  it('a lens that does not zoom: both pinches leave it where it is and ask for nothing - the genuine fixed lens passes', () => {
    const read = reader();
    const verdict = judgePinchPair({ out: read('out', FIXED), back: read('back', FIXED), pictureZoom: 1 });
    assert.deepEqual(verdict, { pass: true, lensZooms: false, problems: [] });
  });

  it('a pinch back whose range is not known is no pinch back, after an outward pinch that was read without fault', () => {
    for (const first of [FIXED, out()]) {
      const read = reader();
      const verdict = judgePinchPair({ out: read('out', first), back: read('back', UNKNOWN), pictureZoom: first === FIXED ? 1 : 2 });
      assert.equal(verdict.pass, false, first);
      assert.equal(verdict.lensZooms, null, first);
      assert.equal(verdict.problems.length, 1, first);
      assert.match(verdict.problems[0], /^the pinch back was not measured: the session logged range=unknown: the camera reported no zoom state, so the zoom range of the lens was not measured: pinch ended on g1: /, first);
    }
    // And the outward pinch likewise, whatever the pinch back says.
    const read = reader();
    const outward = judgePinchPair({ out: read('out', UNKNOWN), back: read('back', FIXED), pictureZoom: 1 });
    assert.equal(outward.pass, false);
    assert.match(outward.problems[0], /^the outward pinch was not measured: the session logged range=unknown/);
  });

  it('a pinch that logged nothing, a line that cannot be used and duplicates that contradict each other each fail the pair, and are named', () => {
    for (const [what, lines, reason] of [
      ['no line', [], /was not measured: two fingers moved apart inside the preview and the session logged no "pinch ended" line: the zoom range was not read$/],
      ['a line without numbers', ['g1: zoom ratio=NaN range=NaN..NaN requests=0'], /was not measured: the "pinch ended" line cannot be used \(/],
      ['fixed, requests 0 then 3', [FIXED, 'g1: zoom ratio=1.0 range=1.0..1.0 requests=3'], /was not measured: the session logged 2 "pinch ended" lines for one pinch with the fixed zoom range 1\.\.1, and one of them counts 3 zoom request\(s\)/],
      ['fixed, requests 3 then 0', ['g1: zoom ratio=1.0 range=1.0..1.0 requests=3', FIXED], /was not measured: the session logged 2 "pinch ended" lines for one pinch with the fixed zoom range 1\.\.1, and one of them counts 3 zoom request\(s\)/],
    ]) {
      // As the outward pinch, and as the pinch back.
      const asOut = reader();
      const first = judgePinchPair({ out: asOut('out', ...lines), back: asOut('back', FIXED), pictureZoom: 1 });
      assert.equal(first.pass, false, what);
      assert.match(first.problems[0], new RegExp(`^the outward pinch ${reason.source}`), what);
      const asBack = reader();
      const second = judgePinchPair({ out: asBack('out', FIXED), back: asBack('back', ...lines), pictureZoom: 1 });
      assert.equal(second.pass, false, what);
      assert.match(second.problems[0], new RegExp(`^the pinch back ${reason.source}`), what);
    }
    // Both missing: both are named.
    const read = reader();
    assert.equal(judgePinchPair({ out: read('out'), back: read('back') }).problems.length, 2);
    assert.equal(judgePinchPair({ out: undefined, back: null }).pass, false);
  });

  it('the two pinches of a pair, and the pairs of a run, are readings of one lens: a lens that zoomed and is "fixed" in the next is a failure of the next', () => {
    const read = reader();
    const pair = judgePinchPair({ out: read('gestures/in-front/pinch-zooms (the outward pinch)', out()), back: read('gestures/in-front/pinch-zooms (the pinch back)', FIXED), pictureZoom: 2 });
    assert.equal(pair.pass, false);
    assert.match(pair.problems[0], /^the pinch back was not measured: the rear lens was measured twice in this run and the measurements contradict each other: gestures\/in-front\/pinch-zooms \(the outward pinch\) read the range 1\.\.10 \(zooms\), gestures\/in-front\/pinch-zooms \(the pinch back\) reads 1\.\.1 \(fixed\)$/);

    // What the early cases did not do before: the later probes of the same lens are held against them.
    const run = reader();
    assert.equal(judgePinchPair({ out: run('gestures/in-front/pinch-zooms (the outward pinch)', out()), back: run('gestures/in-front/pinch-zooms (the pinch back)', back()), pictureZoom: 2 }).pass, true);
    assert.equal(judgePinchPair({ out: run('gestures/behind/pinch-zooms (the outward pinch)', out()), back: run('gestures/behind/pinch-zooms (the pinch back)', back()) }).pass, true);
    const kept = zoomCheckPlan(run('gestures/zoom-kept', FIXED), VERIFIED);
    assert.equal(kept.action, 'fail');
    assert.match(kept.reason, /gestures\/in-front\/pinch-zooms \(the outward pinch\) read the range 1\.\.10 \(zooms\), gestures\/zoom-kept reads 1\.\.1 \(fixed\)/);
    assert.equal(zoomCheckPlan(run('zoomed-large-request/full', FIXED), VERIFIED).action, 'fail');

    // Without a history between them the pair itself says it.
    const loose = (text) => classifyZoomReading({ input: AVAILABLE, box: BOX, readings: [parsePinchEnd(line(text))] });
    const apart = judgePinchPair({ out: loose(out()), back: loose(FIXED) });
    assert.equal(apart.pass, false);
    assert.match(apart.problems[0], /the outward pinch found a lens that zooms \(1\.\.10\), the pinch back one that does not \(1\.\.1\): the measurements contradict each other/);
  });

  it('readings that are measurements and still wrong are named too', () => {
    const read = reader();
    const stayed = judgePinchPair({ out: read('out', 'g1: zoom ratio=1.0 range=1.0..10.0 requests=3'), back: read('back', back()), pictureZoom: 1 });
    assert.deepEqual(stayed.problems, ['the outward pinch ended at the ratio 1, not near 2']);
    const picture = judgePinchPair({ out: read('out', out()), back: read('back', back()), pictureZoom: 1 });
    assert.deepEqual(picture.problems, ['the picture was logged with the zoom 1, the pinch before it ended at 2']);
    const notBack = judgePinchPair({ out: read('out', out()), back: read('back', out()), pictureZoom: 2 });
    assert.deepEqual(notBack.problems, ['the pinch back ended at the ratio 2, not near 1']);
    const fixed = reader();
    const wrongPicture = judgePinchPair({ out: fixed('out', FIXED), back: fixed('back', FIXED), pictureZoom: 2 });
    assert.deepEqual(wrongPicture.problems, ['the picture was logged with the zoom 2, the lens is at 1']);
  });
});

describe('the readings recorded on the four emulators of the second correction (25 December 2026) are still accepted', () => {
  // The "pinch ended" lines of the example-app runs as their logcat files have them, inside the
  // time of each run. In the order the run sends its pinches into a preview with enableZoom:
  // in front out and back, behind out and back, the one zoom-kept starts from, and - where a
  // larger still stream was on offer - the one before the large request.
  const VERIFIED = { verifiedEmulator: true };
  const at = (rest) => `12-26 01:05:22.427 I/CameraXPreviewSession( 3605): pinch ended on ${rest}`;
  const fixedLine = 'g1: zoom ratio=1.0 range=1.0..1.0 requests=0 (this lens does not zoom)';
  const RECORDED = {
    'API 36, scene camera': [fixedLine, fixedLine, fixedLine, fixedLine, fixedLine],
    'API 34, scene camera': [fixedLine, fixedLine, fixedLine, fixedLine, fixedLine],
    'API 36, default cameras': [
      'g1: zoom ratio=2.0 range=1.0..10.0 requests=8',
      'g1: zoom ratio=1.0 range=1.0..10.0 requests=8',
      'g1: zoom ratio=2.0 range=1.0..10.0 requests=8',
      'g1: zoom ratio=1.0 range=1.0..10.0 requests=8',
      'g1: zoom ratio=2.0 range=1.0..10.0 requests=8',
      'g1: zoom ratio=2.0 range=1.0..10.0 requests=7',
    ],
    'API 32, default cameras': [
      'g1: zoom ratio=2.0 range=1.0..10.0 requests=8',
      'g1: zoom ratio=1.0 range=1.0..10.0 requests=8',
      'g1: zoom ratio=2.0 range=1.0..10.0 requests=8',
      'g1: zoom ratio=1.0 range=1.0..10.0 requests=8',
      'g1: zoom ratio=2.0 range=1.0..10.0 requests=8',
      'g1: zoom ratio=2.0 range=1.0..10.0 requests=8',
    ],
  };

  for (const [device, lines] of Object.entries(RECORDED)) {
    it(device, () => {
      const ledger = createLensLedger();
      const read = (where, text) => ledger.note('rear', where, classifyZoomReading({ input: AVAILABLE, box: BOX, readings: [parsePinchEnd(at(text))] }));
      const zooms = lines[0].includes('1.0..10.0');
      const inFront = judgePinchPair({ out: read('in-front out', lines[0]), back: read('in-front back', lines[1]), pictureZoom: zooms ? 2 : 1 });
      const behind = judgePinchPair({ out: read('behind out', lines[2]), back: read('behind back', lines[3]) });
      assert.deepEqual(inFront, { pass: true, lensZooms: zooms, problems: [] });
      assert.deepEqual(behind, { pass: true, lensZooms: zooms, problems: [] });
      const kept = zoomCheckPlan(read('gestures/zoom-kept', lines[4]), VERIFIED);
      assert.deepEqual([kept.action, kept.measured], [zooms ? 'run' : 'skip', true]);
      if (lines[5]) {
        const lens = read('zoomed-large-request/full', lines[5]);
        assert.equal(zoomCheckPlan(lens, VERIFIED).action, 'run');
        assert.equal(lens.reading.ratio, 2);
        assert.ok(lens.reading.requests >= 1);
      }
    });
  }
});

describe('unreadableStillStreams', () => {
  const bound = { stillSizesOnOffer: '[1280x720 1280x960 640x480]', rotationDegrees: '90', R: '660x880', still: '1280x960', stillCrop: '(0, 0)-(1280, 960)' };
  const parsed = (fields) => ({
    sizes: parseSizes(fields.stillSizesOnOffer),
    rotationDegrees: Number(fields.rotationDegrees),
    rectangle: fields.R ? { width: 660, height: 880 } : null,
    bound: fields.still ? { width: 1280, height: 960 } : null,
    boundCrop: fields.stillCrop ? { left: 0, top: 0, width: 1280, height: 960 } : null,
  });

  it('has nothing to say when the session logged everything', () => {
    assert.equal(unreadableStillStreams(bound, parsed(bound)), null);
  });

  it('names what the line does not give - "no larger stream" may only be concluded from a list that was read', () => {
    for (const [missing, pattern] of [
      [{ stillSizesOnOffer: undefined }, /does not give stillSizesOnOffer=null$/],
      [{ stillSizesOnOffer: '1280x720 640x480' }, /stillSizesOnOffer="1280x720 640x480"$/],
      [{ stillSizesOnOffer: '[]' }, /stillSizesOnOffer="\[\]"$/],
      [{ rotationDegrees: undefined }, /rotationDegrees=null$/],
      [{ rotationDegrees: '45' }, /rotationDegrees="45"$/],
      [{ R: undefined }, /R=null$/],
      [{ still: undefined }, /still=null$/],
      [{ stillCrop: undefined }, /stillCrop=null$/],
    ]) {
      const fields = { ...bound, ...missing };
      assert.match(unreadableStillStreams(fields, parsed(fields)), pattern);
    }
    assert.match(unreadableStillStreams({}, parsed({})), /stillSizesOnOffer=null, rotationDegrees=null, R=null, still=null, stillCrop=null$/);
    assert.match(unreadableStillStreams(undefined, undefined), /stillSizesOnOffer=null/);
  });
});
