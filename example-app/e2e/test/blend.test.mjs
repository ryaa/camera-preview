// Tests of the opacity measurement (e2e/lib/blend.mjs). Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { alphaFromMeans, alphaFromPixels, colorDistance, meanColor, pixelDifference, shareMatching } from '../lib/blend.mjs';

/** An image whose pixels are computed. */
const picture = (width, height, at) => ({ width, height, at });
const flat = (color) => picture(40, 40, () => color);
/** A picture with structure: something a mean alone would not tell from a flat grey. */
const scene = picture(40, 40, (x, y) => [(x * 6) % 256, (y * 6) % 256, ((x + y) * 3) % 256]);
const mix = (alpha, full, behind) => picture(40, 40, (x, y) => full.at(x, y).map((value, channel) => Math.round(alpha * value + (1 - alpha) * behind.at(x, y)[channel])));
const BOX = { left: 4, top: 4, width: 32, height: 32 };
const MAGENTA = [255, 0, 255];

describe('meanColor', () => {
  it('averages the rectangle and nothing outside it', () => {
    const image = picture(40, 40, (x, y) => (x >= 4 && x < 36 && y >= 4 && y < 36 ? [100, 50, 0] : [255, 255, 255]));
    assert.deepEqual(meanColor(image, BOX, { step: 1 }), { color: [100, 50, 0], pixels: 32 * 32 });
  });

  it('leaves the rows out that something else draws on, and the margin when asked', () => {
    const image = picture(40, 40, (x, y) => (y === 10 ? [0, 0, 0] : [200, 200, 200]));
    assert.notDeepEqual(meanColor(image, BOX, { step: 1 }).color, [200, 200, 200]);
    assert.deepEqual(meanColor(image, BOX, { step: 1, skipRows: new Set([10]) }).color, [200, 200, 200]);
    assert.equal(meanColor(image, BOX, { step: 1, inset: 2 }).pixels, 28 * 28);
  });

  it('reports no pixels for a rectangle that is not in the image', () => {
    assert.equal(meanColor(flat([1, 2, 3]), { left: 100, top: 100, width: 10, height: 10 }).pixels, 0);
  });
});

describe('shareMatching', () => {
  it('counts the pixels that match', () => {
    const image = picture(40, 40, (x) => (x < 20 ? MAGENTA : [0, 0, 0]));
    const magenta = (pixel) => colorDistance(pixel, MAGENTA) <= 8;
    assert.equal(shareMatching(image, { left: 0, top: 0, width: 40, height: 40 }, magenta, { step: 1 }), 0.5);
    assert.equal(shareMatching(flat(MAGENTA), BOX, magenta), 1);
    assert.equal(shareMatching(flat([0, 0, 0]), BOX, magenta), 0);
  });
});

describe('pixelDifference', () => {
  it('is zero for the same picture and large for another with the same mean colour', () => {
    const shifted = picture(40, 40, (x, y) => scene.at((x + 20) % 40, y));
    assert.equal(pixelDifference(scene, scene, BOX, { step: 1 }), 0);
    assert.ok(pixelDifference(scene, shifted, BOX, { step: 1 }) > 20);
    assert.equal(pixelDifference(scene, scene, { left: 0, top: 0, width: 0, height: 0 }), Infinity);
  });
});

describe('alphaFromMeans', () => {
  const means = (alpha, full, behind) => ({
    shown: meanColor(mix(alpha, full, behind), BOX, { step: 1 }).color,
    behind: meanColor(behind, BOX, { step: 1 }).color,
    full: meanColor(full, BOX, { step: 1 }).color,
  });

  it('finds the alpha a picture was mixed with, over a page colour and over black', () => {
    for (const behind of [flat(MAGENTA), flat([0, 0, 0]), flat([255, 255, 255])]) {
      for (const alpha of [0, 0.25, 0.5, 0.75, 1]) {
        const measured = alphaFromMeans(means(alpha, scene, behind));
        assert.ok(Math.abs(measured.alpha - alpha) < 0.01, `alpha ${alpha}: measured ${measured.alpha}`);
      }
    }
  });

  it('measures nothing when the picture and what is behind it look the same', () => {
    const grey = flat([120, 120, 120]);
    const measured = alphaFromMeans(means(0.5, grey, flat([125, 121, 118])));
    assert.equal(measured.alpha, null);
    assert.ok(measured.contrast < 20);
  });

  it('tells a picture that was not dimmed from one at half strength', () => {
    const behind = flat(MAGENTA);
    assert.ok(alphaFromMeans(means(1, scene, behind)).alpha > 0.98);
    assert.ok(alphaFromMeans(means(0.5, scene, behind)).alpha < 0.52);
  });
});

describe('alphaFromPixels', () => {
  it('fits the alpha over the pixels and explains them', () => {
    const behind = flat(MAGENTA);
    const measured = alphaFromPixels({ shown: mix(0.5, scene, behind), behind, full: scene }, BOX, { step: 1 });
    assert.ok(Math.abs(measured.alpha - 0.5) < 0.005);
    assert.ok(measured.residual < 0.5);
    assert.equal(measured.pixels, 32 * 32);
  });

  it('leaves a large remainder when what is shown is another picture, not a mix', () => {
    const behind = flat(MAGENTA);
    const other = picture(40, 40, (x, y) => [(y * 11) % 256, (x * 7) % 256, 90]);
    const measured = alphaFromPixels({ shown: other, behind, full: scene }, BOX, { step: 1 });
    assert.ok(measured.residual > 20, `residual ${measured.residual}`);
  });

  it('has nothing to fit when full and behind are the same picture', () => {
    assert.deepEqual(alphaFromPixels({ shown: scene, behind: scene, full: scene }, BOX), { alpha: null, residual: null, pixels: 64 });
  });
});
