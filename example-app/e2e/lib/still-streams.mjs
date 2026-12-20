// What a camera's still sizes mean for one preview rectangle: which part of each the rectangle
// shows, what each can be counted on for next to the preview stream, and which size a session moves
// to when a capture asks for more pixels than any of them holds. The plugin decides this itself
// (StillStreamSelection.java); this is the same arithmetic on the host, written from the rule and
// not from that code, so that a run can say beforehand whether a large request has to bind another
// still stream on the device at hand - and then check that the plugin did exactly that.

/** Reads the list a session logs when it binds: "[1280x720 1280x960 640x480]". */
export function parseSizes(text) {
  const inner = /^\[(.*)\]$/.exec((text ?? '').trim());
  if (!inner) {
    return [];
  }
  return inner[1]
    .split(/\s+/)
    .map((entry) => /^(\d+)x(\d+)$/.exec(entry))
    .filter(Boolean)
    .map((match) => ({ width: Number(match[1]), height: Number(match[2]) }));
}

/**
 * The part of a stream that a view shows when the frame fills the view with one scale and is
 * centred: nothing is letterboxed, the overflow is cut symmetrically.
 *
 * @param {{ width: number, height: number }} size of the stream, in its own unrotated axes
 * @param {number} rotationDegrees how far a frame is turned clockwise to be upright: 0, 90, 180, 270
 * @param {{ width: number, height: number }} rectangle the preview rectangle, any unit
 * @returns {{ width: number, height: number }} in the stream's axes, whole pixels
 */
export function visiblePart(size, rotationDegrees, rectangle) {
  const turned = rotationDegrees === 90 || rotationDegrees === 270;
  const alongX = turned ? rectangle.height : rectangle.width;
  const alongY = turned ? rectangle.width : rectangle.height;
  if (size.width * alongY > size.height * alongX) {
    // The stream is wider than the view: its full height is shown, its sides are cut.
    return { width: Math.max(1, Math.min(size.width, Math.floor((size.height * alongX) / alongY))), height: size.height };
  }
  return { width: size.width, height: Math.max(1, Math.min(size.height, Math.floor((size.width * alongY) / alongX))) };
}

const pixels = (size) => size.width * size.height;

/** Whether a rectangle belongs to the 16:9 stream family (otherwise 4:3): its long edge over its short edge decides. */
export const isWideFamily = (rectangle) => Math.max(rectangle.width, rectangle.height) / Math.min(rectangle.width, rectangle.height) >= 1.7;

/**
 * What a size can be counted on for next to a preview stream of the rectangle's family. Every
 * stream of a session shows the same region of the sensor, so a still size of another shape cannot
 * contribute what the preview stream does not see: it is counted for the largest rectangle of the
 * family's shape inside it, and of that for the part the preview rectangle shows.
 */
export function usablePart(size, rotationDegrees, rectangle) {
  const [across, down] = isWideFamily(rectangle) ? [16, 9] : [4, 3];
  let { width, height } = size;
  if (width * down > height * across) {
    width = Math.max(1, Math.floor((height * across) / down));
  } else if (width * down < height * across) {
    height = Math.max(1, Math.floor((width * down) / across));
  }
  return visiblePart({ width, height }, rotationDegrees, rectangle);
}

/**
 * The size a session binds for a request no size can serve: the one with the largest usable part;
 * of several equally large, the first in the order they were offered.
 */
export function largestUsable(sizes, rotationDegrees, rectangle) {
  let best = null;
  let most = -1;
  for (const size of sizes) {
    const shown = pixels(usablePart(size, rotationDegrees, rectangle));
    if (shown > most) {
      most = shown;
      best = size;
    }
  }
  return best && { size: best, usable: usablePart(best, rotationDegrees, rectangle) };
}

/**
 * Whether a capture that asks for more than any size holds has to bind another still stream: when
 * the size with the largest usable part is not the one that is bound, and that part has more pixels
 * than the visible part the bound stream reports.
 *
 * @param {object} session
 * @param {Array<{ width: number, height: number }>} session.sizes on offer, in the logged order
 * @param {number} session.rotationDegrees of the still stream
 * @param {{ width: number, height: number }} session.rectangle
 * @param {{ width: number, height: number }} session.bound the still stream that is bound
 * @param {{ width: number, height: number }} session.boundCrop the visible part it reports
 * @returns {{ rebind: boolean, to: object|null, usable: object|null }}
 */
export function expectedForOversizeRequest({ sizes, rotationDegrees, rectangle, bound, boundCrop }) {
  const best = largestUsable(sizes, rotationDegrees, rectangle);
  if (!best || !bound || !boundCrop) {
    return { rebind: false, to: null, usable: null };
  }
  const same = best.size.width === bound.width && best.size.height === bound.height;
  return { rebind: !same && pixels(best.usable) > pixels(boundCrop), to: best.size, usable: best.usable };
}
