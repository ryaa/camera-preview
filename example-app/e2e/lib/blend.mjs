// How opaque the preview is on screen, measured from screenshots.
//
// A view drawn with alpha `a` over whatever lies behind it shows, at every pixel,
//
//   shown = a · full + (1 − a) · behind
//
// where `full` is the view at alpha 1 and `behind` is the same place with the view at alpha 0. With
// three screenshots - one of each - `a` follows. The mean colour of the rectangle is used instead of
// single pixels, so that a camera picture that moves a little between the screenshots does not
// matter much; with a picture that does not move, the pixels themselves are compared as well.

/**
 * Mean colour of a rectangle, on a grid of every `step`-th pixel.
 *
 * @param {{ width: number, height: number, at: (x: number, y: number) => number[] }} image
 * @param {{ left: number, top: number, width: number, height: number }} box
 * @param {{ step?: number, inset?: number, skipRows?: Set<number> }} [options]
 *   `inset` leaves a margin inside the box out (its edge is half a pixel of something else);
 *   `skipRows` are rows something else draws on (the status bar's icons, the gesture handle)
 * @returns {{ color: number[], pixels: number }}
 */
export function meanColor(image, box, { step = 4, inset = 0, skipRows = new Set() } = {}) {
  const sum = [0, 0, 0];
  let pixels = 0;
  for (let y = box.top + inset; y < box.top + box.height - inset; y += step) {
    if (skipRows.has(y) || y < 0 || y >= image.height) {
      continue;
    }
    for (let x = box.left + inset; x < box.left + box.width - inset; x += step) {
      if (x < 0 || x >= image.width) {
        continue;
      }
      const pixel = image.at(x, y);
      sum[0] += pixel[0];
      sum[1] += pixel[1];
      sum[2] += pixel[2];
      pixels += 1;
    }
  }
  return { color: pixels > 0 ? sum.map((value) => value / pixels) : [0, 0, 0], pixels };
}

/** The share of a rectangle's pixels (same grid, same options) for which `matches(rgb)` holds. */
export function shareMatching(image, box, matches, { step = 4, inset = 0, skipRows = new Set() } = {}) {
  let hits = 0;
  let pixels = 0;
  for (let y = box.top + inset; y < box.top + box.height - inset; y += step) {
    if (skipRows.has(y) || y < 0 || y >= image.height) {
      continue;
    }
    for (let x = box.left + inset; x < box.left + box.width - inset; x += step) {
      if (x < 0 || x >= image.width) {
        continue;
      }
      pixels += 1;
      if (matches(image.at(x, y))) {
        hits += 1;
      }
    }
  }
  return pixels > 0 ? hits / pixels : 0;
}

/**
 * How different two pictures are inside a rectangle: the mean difference of their pixels, per
 * channel, in levels. Near zero for two screenshots of a picture that stands still.
 */
export function pixelDifference(a, b, box, { step = 4, inset = 0, skipRows = new Set() } = {}) {
  let sum = 0;
  let values = 0;
  for (let y = box.top + inset; y < box.top + box.height - inset; y += step) {
    if (skipRows.has(y)) {
      continue;
    }
    for (let x = box.left + inset; x < box.left + box.width - inset; x += step) {
      const p = a.at(x, y);
      const q = b.at(x, y);
      sum += Math.abs(p[0] - q[0]) + Math.abs(p[1] - q[1]) + Math.abs(p[2] - q[2]);
      values += 3;
    }
  }
  return values > 0 ? sum / values : Infinity;
}

/** The largest difference between two colours in any channel. */
export const colorDistance = (a, b) => Math.max(Math.abs(a[0] - b[0]), Math.abs(a[1] - b[1]), Math.abs(a[2] - b[2]));

/**
 * The alpha that explains `shown` as a mix of `full` and `behind`, three mean colours.
 *
 * @returns {{ alpha: number|null, contrast: number }} `contrast` is how far `full` is from `behind`;
 *   under `minContrast` the two cannot be told apart and there is nothing to measure (alpha null)
 */
export function alphaFromMeans({ shown, behind, full }, { minContrast = 20 } = {}) {
  let numerator = 0;
  let denominator = 0;
  for (let channel = 0; channel < 3; channel++) {
    const span = full[channel] - behind[channel];
    numerator += (shown[channel] - behind[channel]) * span;
    denominator += span * span;
  }
  const contrast = Math.sqrt(denominator);
  return { alpha: contrast >= minContrast ? numerator / denominator : null, contrast };
}

/**
 * The same, fitted over the pixels of the rectangle in three screenshots of a picture that does not
 * move, with what is left unexplained: the mean distance, in levels, between each pixel shown and
 * the mix the fitted alpha predicts for it.
 *
 * @returns {{ alpha: number|null, residual: number|null, pixels: number }}
 */
export function alphaFromPixels({ shown, behind, full }, box, { step = 4, inset = 0, skipRows = new Set() } = {}) {
  let numerator = 0;
  let denominator = 0;
  const samples = [];
  for (let y = box.top + inset; y < box.top + box.height - inset; y += step) {
    if (skipRows.has(y)) {
      continue;
    }
    for (let x = box.left + inset; x < box.left + box.width - inset; x += step) {
      const s = shown.at(x, y);
      const k = behind.at(x, y);
      const f = full.at(x, y);
      for (let channel = 0; channel < 3; channel++) {
        const span = f[channel] - k[channel];
        numerator += (s[channel] - k[channel]) * span;
        denominator += span * span;
      }
      samples.push([s, k, f]);
    }
  }
  if (samples.length === 0 || denominator === 0) {
    return { alpha: null, residual: null, pixels: samples.length };
  }
  const alpha = numerator / denominator;
  let unexplained = 0;
  for (const [s, k, f] of samples) {
    for (let channel = 0; channel < 3; channel++) {
      unexplained += Math.abs(s[channel] - (alpha * f[channel] + (1 - alpha) * k[channel]));
    }
  }
  return { alpha, residual: unexplained / (samples.length * 3), pixels: samples.length };
}
