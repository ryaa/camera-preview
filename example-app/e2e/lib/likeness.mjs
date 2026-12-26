// A coarse comparison of two pictures of the same view that were not taken at the same moment and
// do not have the same size - a preview cut out of a screenshot and a photo, for example.
//
// Each picture is reduced to a small grid of mean brightness; what is compared is where it is light
// and where it is dark, not single pixels. That is enough to tell a photo that shows what the
// preview showed from one that shows more or less of the scene (another zoom), and it does not
// need the scene to stand still. It is no substitute for the landmark comparison of
// lib/landmarks.mjs, which needs the stationary test scene and is exact.

/**
 * The picture as `size` × `size` cells of mean brightness (0–255), row by row.
 *
 * @param {{ width: number, height: number, at: (x: number, y: number) => number[] }} image
 * @param {{ size?: number, part?: { left: number, top: number, right: number, bottom: number } }} [options]
 *   `part` cuts the picture first, in fractions of its width and height
 */
export function coarse(image, { size = 24, part = { left: 0, top: 0, right: 1, bottom: 1 } } = {}) {
  const left = part.left * image.width;
  const top = part.top * image.height;
  const width = (part.right - part.left) * image.width;
  const height = (part.bottom - part.top) * image.height;
  const cells = new Array(size * size);
  const samples = 4;
  for (let row = 0; row < size; row++) {
    for (let column = 0; column < size; column++) {
      let sum = 0;
      for (let v = 0; v < samples; v++) {
        for (let u = 0; u < samples; u++) {
          const x = Math.min(image.width - 1, Math.max(0, Math.floor(left + ((column + (u + 0.5) / samples) * width) / size)));
          const y = Math.min(image.height - 1, Math.max(0, Math.floor(top + ((row + (v + 0.5) / samples) * height) / size)));
          const [r, g, b] = image.at(x, y);
          sum += 0.299 * r + 0.587 * g + 0.114 * b;
        }
      }
      cells[row * size + column] = sum / (samples * samples);
    }
  }
  return cells;
}

/**
 * How unlike two such grids are: the mean difference of their cells, in brightness levels, after
 * the overall brightness of each has been taken away (an exposure change is not a framing change).
 */
export function unlikeness(a, b) {
  if (a.length !== b.length || a.length === 0) {
    throw new Error('likeness: the two grids do not have the same size');
  }
  const mean = (cells) => cells.reduce((sum, value) => sum + value, 0) / cells.length;
  const meanA = mean(a);
  const meanB = mean(b);
  let sum = 0;
  for (let index = 0; index < a.length; index++) {
    sum += Math.abs(a[index] - meanA - (b[index] - meanB));
  }
  return sum / a.length;
}

/** The middle of a picture that a zoom by `ratio` shows, as a `part` for coarse(). */
export function middlePart(ratio) {
  const share = 1 / ratio;
  return { left: (1 - share) / 2, top: (1 - share) / 2, right: (1 + share) / 2, bottom: (1 + share) / 2 };
}
