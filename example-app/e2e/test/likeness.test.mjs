// Tests of the coarse picture comparison (e2e/lib/likeness.mjs). Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { coarse, middlePart, unlikeness } from '../lib/likeness.mjs';

/** A scene without symmetry, defined on the unit square, so that it can be drawn at any size and zoom. */
const brightness = (u, v) => 128 + 90 * Math.sin(7 * u + 2 * v) * Math.cos(5 * v - u) + 30 * (u > 0.6 && v < 0.3 ? 1 : 0);
/** The scene drawn `width` × `height`, showing only its middle 1/zoom, with a brightness offset. */
const draw = (width, height, { zoom = 1, offset = 0 } = {}) => ({
  width,
  height,
  at: (x, y) => {
    const u = 0.5 + ((x + 0.5) / width - 0.5) / zoom;
    const v = 0.5 + ((y + 0.5) / height - 0.5) / zoom;
    const value = Math.max(0, Math.min(255, brightness(u, v) + offset));
    return [value, value, value];
  },
});

describe('coarse', () => {
  it('reduces a picture to the grid asked for, whatever its size', () => {
    assert.equal(coarse(draw(300, 400)).length, 24 * 24);
    assert.equal(coarse(draw(64, 48), { size: 8 }).length, 64);
  });

  it('gives a flat picture one value everywhere', () => {
    const cells = coarse({ width: 50, height: 50, at: () => [10, 200, 30] }, { size: 4 });
    for (const cell of cells) {
      assert.ok(Math.abs(cell - (0.299 * 10 + 0.587 * 200 + 0.114 * 30)) < 1e-9);
    }
  });
});

describe('unlikeness', () => {
  it('is small for the same view at another size and another exposure', () => {
    const preview = coarse(draw(240, 320, { zoom: 2 }));
    const photo = coarse(draw(1200, 1600, { zoom: 2, offset: 12 }));
    assert.ok(unlikeness(preview, photo) < 2, `unlikeness ${unlikeness(preview, photo)}`);
  });

  it('is large for the same scene at another zoom', () => {
    const preview = coarse(draw(240, 320, { zoom: 2 }));
    const wide = coarse(draw(1200, 1600, { zoom: 1 }));
    assert.ok(unlikeness(preview, wide) > 15, `unlikeness ${unlikeness(preview, wide)}`);
  });

  it('finds the zoomed view again in the middle of the wide picture', () => {
    const preview = coarse(draw(240, 320, { zoom: 2 }));
    const middleOfWide = coarse(draw(1200, 1600, { zoom: 1 }), { part: middlePart(2) });
    assert.ok(unlikeness(preview, middleOfWide) < 2, `unlikeness ${unlikeness(preview, middleOfWide)}`);
  });

  it('refuses grids of different sizes', () => {
    assert.throws(() => unlikeness(coarse(draw(40, 40), { size: 4 }), coarse(draw(40, 40), { size: 8 })), /same size/);
    assert.throws(() => unlikeness([], []), /same size/);
  });
});

describe('middlePart', () => {
  it('is the whole picture at ratio 1 and its middle half at ratio 2', () => {
    assert.deepEqual(middlePart(1), { left: 0, top: 0, right: 1, bottom: 1 });
    assert.deepEqual(middlePart(2), { left: 0.25, top: 0.25, right: 0.75, bottom: 0.75 });
  });
});
