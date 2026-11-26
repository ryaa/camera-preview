// Tests of the framing classification (e2e/lib/framing.mjs) and of the recorded exceptions.
// Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { dirname, join } from 'node:path';
import { describe, it } from 'node:test';
import { fileURLToPath } from 'node:url';

import { classifyFraming, loadExceptions, overflowOf, ROUNDING_PX, validateExceptions, visiblePart } from '../lib/framing.mjs';

const EXCEPTIONS = loadExceptions(join(dirname(fileURLToPath(import.meta.url)), '..', 'expected-changes', 'android-camerax-framing-exceptions.json'));
const API34 = 'api34-1080x2400-420dpi';

/** What the runner measured on API 34 after a turn to landscape: the window starts at x = 128. */
const measured = (overrides = {}) => {
  const rectangleOnScreen = { left: 128, top: 0, width: 2400, height: 1080, ...overrides.rectangle };
  const visibleOnScreen = { left: 128, top: 0, width: 2272, height: 1080, ...overrides.visible };
  return {
    deviceKey: API34,
    caseId: 'metadata',
    name: 'rear-exif-turn90',
    rectangle: { width: rectangleOnScreen.width, height: rectangleOnScreen.height },
    visible: { width: visibleOnScreen.width, height: visibleOnScreen.height },
    overflow: overflowOf(rectangleOnScreen, visibleOnScreen),
    ...overrides.observed,
  };
};

describe('overflowOf', () => {
  it('says at which edge the rectangle reaches beyond what is visible, and by how much', () => {
    assert.deepEqual(overflowOf({ left: 128, top: 0, width: 2400, height: 1080 }, { left: 128, top: 0, width: 2272, height: 1080 }), { left: 0, top: 0, right: 128, bottom: 0 });
    assert.deepEqual(overflowOf({ left: 0, top: 0, width: 2400, height: 1080 }, { left: 128, top: 0, width: 2272, height: 1080 }), { left: 128, top: 0, right: 0, bottom: 0 });
    assert.deepEqual(overflowOf({ left: 0, top: 0, width: 1080, height: 2400 }, { left: 0, top: 0, width: 1080, height: 2300 }), { left: 0, top: 0, right: 0, bottom: 100 });
    assert.deepEqual(overflowOf({ left: 10, top: 20, width: 300, height: 200 }, { left: 10, top: 20, width: 300, height: 200 }), { left: 0, top: 0, right: 0, bottom: 0 });
  });

  it('gives the visible part of the rectangle as fractions of it', () => {
    const part = visiblePart({ width: 2400, height: 1080 }, { left: 0, top: 0, right: 128, bottom: 0 });
    assert.deepEqual(part, { left: 0, top: 0, right: 2272 / 2400, bottom: 1 });
  });
});

describe('classifyFraming', () => {
  it('compares the whole photo when the rectangle is what is on screen, within rounding', () => {
    assert.deepEqual(classifyFraming(measured({ visible: { width: 2400 } }), EXCEPTIONS), { kind: 'whole' });
    assert.deepEqual(classifyFraming(measured({ visible: { width: 2400 - ROUNDING_PX } }), EXCEPTIONS), { kind: 'whole' });
    // No exception is needed, and none is consulted, for a device that has none.
    assert.deepEqual(classifyFraming({ ...measured({ visible: { width: 2400 } }), deviceKey: 'api36-1280x2856-480dpi' }, []), { kind: 'whole' });
  });

  it('recognises the recorded cutout case: this device, this case, these captures, 128 px at the right', () => {
    for (const name of ['rear-exif-turn90', 'rear-normalised-turn270', 'front-exif-turn270', 'front-normalised-turn90']) {
      const result = classifyFraming(measured({ observed: { name } }), EXCEPTIONS);
      assert.equal(result.kind, 'known-exception', name);
      assert.equal(result.exception.id, 'd19-default-rectangle-after-turn-on-cutout-display');
      assert.equal(result.exception.decision, 'D19');
      assert.deepEqual(result.part, { left: 0, top: 0, right: 2272 / 2400, bottom: 1 });
    }
    // In reverse landscape the window starts at the screen's left edge; the overflow is the same.
    const reverse = measured({ rectangle: { left: 0 }, visible: { left: 0 } });
    assert.equal(classifyFraming(reverse, EXCEPTIONS).kind, 'known-exception');
    // Rounding: a pixel or two either way is still the recorded case.
    assert.equal(classifyFraming(measured({ visible: { width: 2271 } }), EXCEPTIONS).kind, 'known-exception');
    assert.equal(classifyFraming(measured({ visible: { width: 2274 } }), EXCEPTIONS).kind, 'known-exception');
  });

  it('fails a clipping that is new: another device, another case, another capture', () => {
    const elsewhere = classifyFraming({ ...measured(), deviceKey: 'api36-1280x2856-480dpi' }, EXCEPTIONS);
    assert.equal(elsewhere.kind, 'unexpected');
    assert.match(elsewhere.reason, /No exception is recorded for api36-1280x2856-480dpi, case metadata/);

    for (const caseId of ['size-default', 'footer', 'rotation', 'size-arguments']) {
      assert.equal(classifyFraming({ ...measured(), caseId }, EXCEPTIONS).kind, 'unexpected', caseId);
    }
    // The upright capture of the same case is not part of the exception.
    assert.equal(classifyFraming({ ...measured(), name: 'rear-exif-turn0' }, EXCEPTIONS).kind, 'unexpected');
    assert.equal(classifyFraming(measured(), []).kind, 'unexpected', 'without any recorded exception');
  });

  it('fails a clipping that is larger or smaller than the recorded one', () => {
    for (const width of [2200, 2100, 2000, 2268, 2277, 2336]) {
      const result = classifyFraming(measured({ visible: { width } }), EXCEPTIONS);
      assert.equal(result.kind, 'unexpected', `visible width ${width}`);
      assert.match(result.reason, /is another clipping/);
      assert.equal(result.nearest, 'd19-default-rectangle-after-turn-on-cutout-display');
    }
    // A larger rectangle with the same overflow is not the recorded case either.
    assert.equal(classifyFraming(measured({ rectangle: { width: 2500 }, visible: { width: 2372 } }), EXCEPTIONS).kind, 'unexpected');
  });

  it('fails a clipping at the wrong edge', () => {
    // The same 128 px, but cut off at the left.
    const left = measured({ rectangle: { left: 0 }, visible: { left: 128 } });
    assert.deepEqual(left.overflow, { left: 128, top: 0, right: 0, bottom: 0 });
    assert.equal(classifyFraming(left, EXCEPTIONS).kind, 'unexpected');
    // Split between both sides.
    assert.equal(classifyFraming(measured({ rectangle: { left: 64 } }), EXCEPTIONS).kind, 'unexpected');
    // At the bottom, in addition or instead.
    assert.equal(classifyFraming(measured({ visible: { height: 1000 } }), EXCEPTIONS).kind, 'unexpected');
    assert.equal(classifyFraming(measured({ visible: { width: 2400, height: 952 } }), EXCEPTIONS).kind, 'unexpected');
  });

  it('fails a visible preview that is larger than the rectangle', () => {
    const result = classifyFraming(measured({ rectangle: { width: 2200 }, visible: { width: 2272 } }), EXCEPTIONS);
    assert.equal(result.kind, 'unexpected');
    assert.match(result.reason, /short of the visible preview at the right/);
  });
});

describe('the recorded exceptions (e2e/expected-changes/android-camerax-framing-exceptions.json)', () => {
  it('are few, specific, and add up', () => {
    assert.equal(EXCEPTIONS.length, 1);
    const [entry] = EXCEPTIONS;
    assert.equal(entry.device, API34);
    assert.equal(entry.case, 'metadata');
    assert.deepEqual(entry.overflowPx, { left: 0, top: 0, right: 128, bottom: 0 });
    assert.equal(entry.rectangle[0] - entry.visible[0], 128);
    assert.ok(entry.tolerancePx <= ROUNDING_PX);
  });

  it('are refused when they are vague', () => {
    const base = JSON.parse(JSON.stringify(EXCEPTIONS[0]));
    const problems = (change) => validateExceptions({ exceptions: [{ ...base, ...change }] });

    assert.deepEqual(problems({}), []);
    assert.match(problems({ names: '.*' })[0], /anchored/);
    assert.match(problems({ tolerancePx: 40 })[0], /rounding, not a range/);
    assert.match(problems({ overflowPx: { left: 0, top: 0, right: 100, bottom: 0 } })[0], /does not add up/);
    assert.match(problems({ overflowPx: { left: 0, top: 0, right: 0, bottom: 0 }, visible: [2400, 1080] })[0], /no exception/);
    assert.match(problems({ device: '' })[0], /"device" is missing/);
    assert.match(problems({ decision: undefined })[0], /"decision" is missing/);
    assert.equal(validateExceptions({ exceptions: [base, base] }).length, 1, 'duplicate ids');
  });
});
