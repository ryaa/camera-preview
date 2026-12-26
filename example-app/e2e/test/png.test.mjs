// Tests of the distinct-colour count of e2e/lib/png.mjs, which decides whether a background is
// flat. Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { colorVariety } from '../lib/png.mjs';

const WHITE = [255, 255, 255, 255];
/** A white screen 1080 x 1920 with a status bar: grey shapes on the rows 20 to 59. */
const screen = (statusBar) => ({ width: 1080, height: 1920, at: (x, y) => (y >= 20 && y < 60 ? statusBar(x) : WHITE) });
const BOX = { left: 0, top: 0, width: 1080, height: 1920 };
const statusRows = new Set(Array.from({ length: 40 }, (_, index) => 20 + index));

describe('colorVariety', () => {
  it('counts the distinct colours among a grid of samples, 4 bits a channel', () => {
    assert.equal(colorVariety(screen(() => WHITE), BOX), 1);
    assert.equal(colorVariety(screen(() => [250, 250, 250, 255]), BOX), 1);
    assert.equal(colorVariety(screen(() => [102, 102, 102, 255]), BOX), 2);
    const noise = { width: 1080, height: 1920, at: (x, y) => [(x * 7) % 256, (y * 13) % 256, (x + y) % 256, 255] };
    assert.ok(colorVariety(noise, BOX) >= 8);
  });

  it('depends on what the status bar shows when its rows are counted', () => {
    // An icon, and the anti-aliased edge of a clock digit: one colour more than a minute earlier.
    const icons = (x) => (x > 140 && x < 180 ? [102, 102, 102, 255] : WHITE);
    const iconsAndDigitEdge = (x) => (x > 100 && x < 120 ? [155, 155, 155, 255] : icons(x));
    assert.equal(colorVariety(screen(icons), BOX), 2);
    assert.equal(colorVariety(screen(iconsAndDigitEdge), BOX), 3);
  });

  it('leaves the rows it is told to skip out of the count', () => {
    const iconsAndDigitEdge = (x) => (x > 100 && x < 120 ? [155, 155, 155, 255] : x > 140 && x < 180 ? [102, 102, 102, 255] : WHITE);
    assert.equal(colorVariety(screen(iconsAndDigitEdge), BOX, 24, { skipRows: statusRows }), 1);
    // Only those rows: a second colour on the page itself is still counted.
    const page = { width: 1080, height: 1920, at: (x, y) => (y >= 20 && y < 60 ? [102, 102, 102, 255] : y > 1000 ? [0, 0, 0, 255] : WHITE) };
    assert.equal(colorVariety(page, BOX, 24, { skipRows: statusRows }), 2);
    assert.equal(colorVariety(page, BOX, 24, { skipRows: new Set() }), 3);
  });
});
