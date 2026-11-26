// Compares what a preview shows with what a photo contains, by the places of the marks of the test
// scene (lib/scene.mjs) in each of them.
//
// A photo can have exactly the expected dimensions and still be wrong: cut from another part of the
// frame, zoomed, turned or mirrored. The marks of the scene are at places that follow no pattern, so
// any of these moves them away from where the preview shows them. The comparison is done in
// fractions of the picture's own width and height, which makes it independent of the two images'
// resolutions.
//
// An image is anything with `width`, `height` and `at(x, y) -> [r, g, b]`.

/** A mark of the scene is the only thing in it with blue: blue is high and well above red and green. */
export const isMarkColor = ([r, g, b]) => b >= 150 && b - Math.max(r, g) >= 20;

/** The smallest mark that counts, as a fraction of the image's area; smaller specks are noise. */
const MIN_AREA = 0.0001;

/**
 * Finds the marks in an image: connected groups of mark-coloured pixels.
 *
 * @returns {Array<{ x: number, y: number, area: number, left: number, top: number, right: number,
 *   bottom: number, color: number[] }>} centre, area and bounding box as fractions of the image
 *   (0 … 1), and the mark's mean colour; sorted from top to bottom, then left to right
 */
export function findMarks(image, { minArea = MIN_AREA } = {}) {
  const { width, height } = image;
  const mask = new Uint8Array(width * height);
  for (let y = 0; y < height; y++) {
    for (let x = 0; x < width; x++) {
      if (isMarkColor(image.at(x, y))) {
        mask[y * width + x] = 1;
      }
    }
  }

  const marks = [];
  const stack = new Int32Array(width * height);
  for (let start = 0; start < mask.length; start++) {
    if (mask[start] !== 1) {
      continue;
    }
    let size = 0;
    let top = 0;
    stack[top++] = start;
    mask[start] = 2;
    let sumX = 0;
    let sumY = 0;
    let minX = width;
    let maxX = -1;
    let minY = height;
    let maxY = -1;
    const sum = [0, 0, 0];
    while (top > 0) {
      const index = stack[--top];
      const x = index % width;
      const y = (index - x) / width;
      size++;
      sumX += x;
      sumY += y;
      minX = Math.min(minX, x);
      maxX = Math.max(maxX, x);
      minY = Math.min(minY, y);
      maxY = Math.max(maxY, y);
      const [r, g, b] = image.at(x, y);
      sum[0] += r;
      sum[1] += g;
      sum[2] += b;
      if (x > 0 && mask[index - 1] === 1) {
        mask[index - 1] = 2;
        stack[top++] = index - 1;
      }
      if (x < width - 1 && mask[index + 1] === 1) {
        mask[index + 1] = 2;
        stack[top++] = index + 1;
      }
      if (y > 0 && mask[index - width] === 1) {
        mask[index - width] = 2;
        stack[top++] = index - width;
      }
      if (y < height - 1 && mask[index + width] === 1) {
        mask[index + width] = 2;
        stack[top++] = index + width;
      }
    }
    if (size / (width * height) >= minArea) {
      marks.push({
        x: (sumX / size + 0.5) / width,
        y: (sumY / size + 0.5) / height,
        area: size / (width * height),
        left: minX / width,
        top: minY / height,
        right: (maxX + 1) / width,
        bottom: (maxY + 1) / height,
        color: sum.map((value) => Math.round(value / size)),
      });
    }
  }
  return marks.sort((a, b) => a.y - b.y || a.x - b.x);
}

/**
 * The image as a viewer shows it for an EXIF orientation code: 1 as it is, 3 turned by half a turn,
 * 6 turned a quarter clockwise, 8 a quarter anticlockwise; 2, 4, 5 and 7 are those four mirrored.
 */
export function oriented(image, orientation) {
  const { width, height } = image;
  switch (orientation) {
    case 2:
      return { width, height, at: (x, y) => image.at(width - 1 - x, y) };
    case 3:
      return { width, height, at: (x, y) => image.at(width - 1 - x, height - 1 - y) };
    case 4:
      return { width, height, at: (x, y) => image.at(x, height - 1 - y) };
    case 5:
      return { width: height, height: width, at: (x, y) => image.at(y, x) };
    case 6:
      return { width: height, height: width, at: (x, y) => image.at(y, height - 1 - x) };
    case 7:
      return { width: height, height: width, at: (x, y) => image.at(width - 1 - y, height - 1 - x) };
    case 8:
      return { width: height, height: width, at: (x, y) => image.at(width - 1 - y, x) };
    default:
      return image;
  }
}

/** The image mirrored left to right. */
export const mirrored = (image) => oriented(image, 2);

/** The same marks as another view of the picture would show them. Used for the negative controls. */
export function movedMarks(marks, kind) {
  const move = (mark, x, y) => {
    const dx = x - mark.x;
    const dy = y - mark.y;
    return { ...mark, x, y, left: mark.left + dx, right: mark.right + dx, top: mark.top + dy, bottom: mark.bottom + dy };
  };
  switch (kind) {
    case 'mirrored':
      return marks.map((mark) => ({ ...mark, x: 1 - mark.x, left: 1 - mark.right, right: 1 - mark.left }));
    case 'upside-down':
      return marks.map((mark) => ({ ...mark, x: 1 - mark.x, y: 1 - mark.y, left: 1 - mark.right, right: 1 - mark.left, top: 1 - mark.bottom, bottom: 1 - mark.top }));
    case 'shifted':
      // Five per cent of the width to the right: a crop taken off-centre.
      return marks.map((mark) => move(mark, mark.x + 0.05, mark.y));
    case 'enlarged':
      // Eight per cent larger about the centre: a crop that is too tight.
      return marks.map((mark) => move(mark, 0.5 + (mark.x - 0.5) * 1.08, 0.5 + (mark.y - 0.5) * 1.08));
    default:
      throw new Error(`unknown control ${kind}`);
  }
}

export const CONTROLS = ['mirrored', 'upside-down', 'shifted', 'enlarged'];

/**
 * The marks of a picture as they lie in a part of it. `part` gives the part's edges as fractions of
 * the whole picture ({ left, top, right, bottom }, 0 … 1). Used when the preview on screen shows
 * only a part of the rectangle the photo was taken of. Marks that lie wholly outside the part are
 * dropped; one that is cut by an edge keeps a box that reaches past 0 or 1 and is then left out of a
 * comparison like any other mark at the border.
 */
export function marksInPart(marks, part) {
  const width = part.right - part.left;
  const height = part.bottom - part.top;
  return marks
    .map((mark) => ({
      ...mark,
      x: (mark.x - part.left) / width,
      y: (mark.y - part.top) / height,
      left: (mark.left - part.left) / width,
      right: (mark.right - part.left) / width,
      top: (mark.top - part.top) / height,
      bottom: (mark.bottom - part.top) / height,
      area: mark.area / (width * height),
    }))
    .filter((mark) => mark.right > 0 && mark.left < 1 && mark.bottom > 0 && mark.top < 1);
}

const touches = (mark, margin) => mark.left < margin || mark.top < margin || mark.right > 1 - margin || mark.bottom > 1 - margin;
const inBand = (mark, bands) => bands.some((band) => mark.bottom > band.top && mark.top < band.bottom);

/**
 * Compares the marks of a preview with the marks of a photo.
 *
 * Every mark that lies clear of the border in one image must be found in the other at the same
 * place - the same fraction of the width and of the height, within `tolerance` - and with a similar
 * size. Marks at the border are cut off differently by a difference of a pixel and are left out, as
 * are marks under something the system draws over the preview (`bands`, as fractions of the height).
 *
 * @param {object} [options]
 * @param {number} [options.tolerance] largest accepted distance between the two places of a mark,
 *   as a fraction of the picture's width (horizontally) and height (vertically)
 * @param {number} [options.margin] marks closer to the border than this are not compared
 * @param {Array<{ top: number, bottom: number }>} [options.bands] horizontal bands of the preview
 *   that are not camera content
 * @returns {{ pass: boolean, compared: number, worst: number, mean: number, tolerance: number,
 *   unmatched: object[], pairs: object[], marks: { preview: number, picture: number } }}
 */
export function compareMarks(previewMarks, pictureMarks, { tolerance = 0.01, margin = 0.02, bands = [], minimum = 3 } = {}) {
  const usable = (mark) => !touches(mark, margin) && !inBand(mark, bands);
  const pairs = [];
  const unmatched = [];
  const nearest = (mark, candidates) => {
    let best = null;
    let bestDistance = Infinity;
    for (const candidate of candidates) {
      const distance = Math.max(Math.abs(candidate.x - mark.x), Math.abs(candidate.y - mark.y));
      if (distance < bestDistance) {
        best = candidate;
        bestDistance = distance;
      }
    }
    return { best, distance: bestDistance };
  };
  const similarSize = (a, b) => {
    const ratio = a.area / b.area;
    return ratio > 0.6 && ratio < 1 / 0.6;
  };
  const round = (value) => Math.round(value * 10000) / 10000;
  const place = (mark) => ({ x: round(mark.x), y: round(mark.y), area: round(mark.area) });

  for (const mark of previewMarks.filter(usable)) {
    const { best, distance } = nearest(mark, pictureMarks);
    if (best && distance <= tolerance && similarSize(mark, best)) {
      pairs.push({ preview: place(mark), picture: place(best), dx: round(best.x - mark.x), dy: round(best.y - mark.y) });
    } else {
      unmatched.push({ in: 'preview', ...place(mark), nearestInPicture: best ? { ...place(best), distance: round(distance) } : null });
    }
  }
  // The other way round: nothing clear of the border in the photo that the preview does not show.
  for (const mark of pictureMarks.filter(usable)) {
    const { best, distance } = nearest(mark, previewMarks);
    if (!(best && distance <= tolerance && similarSize(mark, best))) {
      unmatched.push({ in: 'picture', ...place(mark), nearestInPreview: best ? { ...place(best), distance: round(distance) } : null });
    }
  }

  const distances = pairs.map((pair) => Math.max(Math.abs(pair.dx), Math.abs(pair.dy)));
  const worst = distances.length > 0 ? Math.max(...distances) : null;
  const mean = distances.length > 0 ? distances.reduce((sum, value) => sum + value, 0) / distances.length : null;
  return {
    pass: unmatched.length === 0 && pairs.length >= minimum,
    compared: pairs.length,
    worst: worst === null ? null : round(worst),
    mean: mean === null ? null : round(mean),
    tolerance,
    unmatched,
    pairs,
    marks: { preview: previewMarks.length, picture: pictureMarks.length },
  };
}

/**
 * The comparison together with its negative controls: the same photo's marks mirrored, turned
 * upside down, shifted by 5 % and enlarged by 8 % must each fail, or the comparison could not have
 * told a wrong photo from a right one in this view.
 */
export function compareWithControls(previewMarks, pictureMarks, options) {
  const result = compareMarks(previewMarks, pictureMarks, options);
  const controls = {};
  for (const kind of CONTROLS) {
    const control = compareMarks(previewMarks, movedMarks(pictureMarks, kind), options);
    controls[kind] = { rejected: !control.pass, compared: control.compared, unmatched: control.unmatched.length };
  }
  return { ...result, controls, controlsRejected: CONTROLS.every((kind) => controls[kind].rejected) };
}

/** Removes the EXIF segment of a JPEG, so that a decoder cannot apply an orientation by itself. */
export function withoutExif(bytes) {
  const parts = [bytes.subarray(0, 2)];
  let offset = 2;
  while (offset + 4 <= bytes.length && bytes[offset] === 0xff) {
    const marker = bytes[offset + 1];
    if (marker === 0xda || marker === 0xd9) {
      break;
    }
    const length = bytes.readUInt16BE(offset + 2);
    const isExif = marker === 0xe1 && bytes.toString('latin1', offset + 4, offset + 10) === 'Exif\0\0';
    if (!isExif) {
      parts.push(bytes.subarray(offset, offset + 2 + length));
    }
    offset += 2 + length;
  }
  parts.push(bytes.subarray(offset));
  return Buffer.concat(parts);
}
