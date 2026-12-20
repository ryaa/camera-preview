import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { expectedForOversizeRequest, isWideFamily, largestUsable, parseSizes, usablePart, visiblePart } from '../lib/still-streams.mjs';

// The still sizes the API 36 emulator's camera offered on 4 December 2026, in the logged order for a
// 16:9-family rectangle.
const EMULATOR = '[1280x720 1280x960 640x480 320x240 352x288]';

describe('parseSizes', () => {
  it('reads the list a session logs when it binds', () => {
    assert.deepEqual(parseSizes(EMULATOR), [
      { width: 1280, height: 720 },
      { width: 1280, height: 960 },
      { width: 640, height: 480 },
      { width: 320, height: 240 },
      { width: 352, height: 288 },
    ]);
  });

  it('gives nothing for anything else', () => {
    assert.deepEqual(parseSizes(undefined), []);
    assert.deepEqual(parseSizes('unknown'), []);
    assert.deepEqual(parseSizes('[]'), []);
  });
});

describe('visiblePart', () => {
  it('is the centre of the stream in the shape of the rectangle, in the stream’s own axes', () => {
    // A tall rectangle on a stream turned by 90 degrees: the full width, a band of the height.
    assert.deepEqual(visiblePart({ width: 1920, height: 1080 }, 90, { width: 1080, height: 2053 }), { width: 1920, height: 1010 });
    assert.deepEqual(visiblePart({ width: 4032, height: 3024 }, 90, { width: 1080, height: 2053 }), { width: 4032, height: 2121 });
    // The same rectangle on a stream that is not turned: a narrow column.
    assert.deepEqual(visiblePart({ width: 1920, height: 1080 }, 0, { width: 1080, height: 2053 }), { width: 568, height: 1080 });
    // A half turn exchanges nothing.
    assert.deepEqual(visiblePart({ width: 1920, height: 1080 }, 180, { width: 1080, height: 2053 }), { width: 568, height: 1080 });
  });

  it('is the whole stream when the shapes agree', () => {
    assert.deepEqual(visiblePart({ width: 1280, height: 960 }, 0, { width: 400, height: 300 }), { width: 1280, height: 960 });
    assert.deepEqual(visiblePart({ width: 1280, height: 960 }, 90, { width: 300, height: 400 }), { width: 1280, height: 960 });
  });
});

describe('usablePart', () => {
  it('counts a size of another shape for its middle in the shape of the preview’s family', () => {
    // Measured on the API 36 emulator on 4 December 2026: next to a 16:9 preview stream the 4:3 size
    // 1280x960 reported a visible part of 418 x 720 for this rectangle, as 1280x720 does - not the
    // 558 x 960 it would show alone.
    const rectangle = { width: 1032, height: 600 };
    assert.equal(isWideFamily(rectangle), true);
    assert.deepEqual(visiblePart({ width: 1280, height: 960 }, 90, rectangle), { width: 558, height: 960 });
    assert.deepEqual(usablePart({ width: 1280, height: 960 }, 90, rectangle), { width: 418, height: 720 });
    assert.deepEqual(usablePart({ width: 1280, height: 720 }, 90, rectangle), { width: 418, height: 720 });
  });

  it('is the visible part for a size of the family’s own shape', () => {
    assert.deepEqual(usablePart({ width: 1920, height: 1080 }, 90, { width: 1080, height: 2053 }), { width: 1920, height: 1010 });
    assert.deepEqual(usablePart({ width: 1280, height: 960 }, 90, { width: 600, height: 600 }), { width: 960, height: 960 });
    // A 16:9 size for a square rectangle (4:3 family): its 4:3 middle, 960x720, shows 720x720.
    assert.equal(isWideFamily({ width: 600, height: 600 }), false);
    assert.deepEqual(usablePart({ width: 1280, height: 720 }, 90, { width: 600, height: 600 }), { width: 720, height: 720 });
  });
});

describe('largestUsable', () => {
  it('takes the size that can be counted on for the most pixels of the rectangle, not the largest size', () => {
    const best = largestUsable(parseSizes('[1280x720 1280x960 640x480]'), 90, { width: 600, height: 600 });
    assert.deepEqual(best, { size: { width: 1280, height: 960 }, usable: { width: 960, height: 960 } });
  });

  it('keeps the first of several that count the same', () => {
    // A tall rectangle uses the full width of both 1280-wide sizes and the same band of each.
    const best = largestUsable(parseSizes(EMULATOR), 90, { width: 1280, height: 2688 });
    assert.deepEqual(best.size, { width: 1280, height: 720 });
    assert.deepEqual(best.usable, { width: 1280, height: 609 });
    const reversed = largestUsable(parseSizes('[1280x960 1280x720]'), 90, { width: 1280, height: 2688 });
    assert.deepEqual(reversed.size, { width: 1280, height: 960 });
  });

  it('gives null for an empty list', () => {
    assert.equal(largestUsable([], 90, { width: 10, height: 10 }), null);
  });
});

describe('expectedForOversizeRequest', () => {
  const sizes = parseSizes(EMULATOR);

  it('expects no rebind when the bound stream already shows the most', () => {
    const tall = expectedForOversizeRequest({ sizes, rotationDegrees: 90, rectangle: { width: 1280, height: 2688 }, bound: { width: 1280, height: 720 }, boundCrop: { width: 1280, height: 610 } });
    assert.equal(tall.rebind, false);
    assert.deepEqual(tall.to, { width: 1280, height: 720 });
  });

  it('expects none for a size of another shape that shows no more next to the preview stream (the measured case)', () => {
    const nearlyWide = expectedForOversizeRequest({ sizes, rotationDegrees: 90, rectangle: { width: 1032, height: 600 }, bound: { width: 1280, height: 720 }, boundCrop: { width: 418, height: 720 } });
    assert.equal(nearlyWide.rebind, false);
    // Nor when that size happens to be offered first.
    const otherOrder = expectedForOversizeRequest({ sizes: parseSizes('[1280x960 1280x720]'), rotationDegrees: 90, rectangle: { width: 1032, height: 600 }, bound: { width: 1280, height: 720 }, boundCrop: { width: 418, height: 720 } });
    assert.equal(otherOrder.rebind, false);
  });

  it('expects one when another size can be counted on for more of the rectangle', () => {
    // A square rectangle on a camera whose default 4:3 stream is 1600x1200 and that has 1856x1392 too.
    const square = expectedForOversizeRequest({ sizes: parseSizes('[1600x1200 1280x960 1856x1392 1920x1080]'), rotationDegrees: 90, rectangle: { width: 600, height: 600 }, bound: { width: 1600, height: 1200 }, boundCrop: { width: 1200, height: 1200 } });
    assert.equal(square.rebind, true);
    assert.deepEqual(square.to, { width: 1856, height: 1392 });
    assert.deepEqual(square.usable, { width: 1392, height: 1392 });
  });

  it('expects none when nothing is known', () => {
    assert.equal(expectedForOversizeRequest({ sizes: [], rotationDegrees: 0, rectangle: { width: 1, height: 1 }, bound: { width: 1, height: 1 }, boundCrop: { width: 1, height: 1 } }).rebind, false);
    assert.equal(expectedForOversizeRequest({ sizes, rotationDegrees: 0, rectangle: { width: 1, height: 1 }, bound: null, boundCrop: null }).rebind, false);
  });
});
