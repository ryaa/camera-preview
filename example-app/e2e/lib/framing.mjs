// Decides how a photo is to be compared with the preview on screen.
//
// By default the whole photo is compared with the whole visible preview: the photo is the picture
// of the rectangle the plugin laid out, and that rectangle is what is on screen.
//
// There is one situation in which it is not, and it is recorded as an exception instead of being
// accepted wherever it turns up: a rectangle that is larger than the window. After a turn of the
// device the rule recorded for the old backend - kept for now, decision D19 - fixes the rectangle at
// its exchanged sides, and on a display whose landscape window is narrower than that (a camera
// cutout) part of the rectangle is off screen. The photo then shows more than the preview does.
//
// An exception names the device configuration, the case, the captures, the two sizes, and how far
// the rectangle reaches beyond what is visible at each edge. Only a clipping that matches an entry
// - same device, same case, same edge, same amount within a few pixels of rounding - is treated as
// the known one: the visible part is compared, and the difference of the whole photo is reported as
// a named change. Any other clipping - on another device or case, at another edge, larger or
// smaller - fails.
import { readFileSync } from 'node:fs';

const EDGES = ['left', 'top', 'right', 'bottom'];

/** Rounding of a density-scaled layout: a pixel either way at each edge. */
export const ROUNDING_PX = 2;

/**
 * How far the rectangle the plugin laid out reaches beyond the visible preview, per edge, in
 * screen pixels. Negative means the visible preview reaches beyond the rectangle.
 *
 * @param {{ left: number, top: number, width: number, height: number }} rectangle on screen
 * @param {{ left: number, top: number, width: number, height: number }} visible measured on screen
 */
export function overflowOf(rectangle, visible) {
  return {
    left: visible.left - rectangle.left,
    top: visible.top - rectangle.top,
    right: rectangle.left + rectangle.width - (visible.left + visible.width),
    bottom: rectangle.top + rectangle.height - (visible.top + visible.height),
  };
}

/** The visible part of the rectangle as fractions of it: what part of the photo the preview shows. */
export function visiblePart(rectangle, overflow) {
  return {
    left: overflow.left / rectangle.width,
    top: overflow.top / rectangle.height,
    right: 1 - overflow.right / rectangle.width,
    bottom: 1 - overflow.bottom / rectangle.height,
  };
}

/** @returns {string[]} what is wrong with a list of exceptions; empty when it is usable */
export function validateExceptions(document) {
  const problems = [];
  const ids = new Set();
  for (const [index, entry] of (document?.exceptions ?? []).entries()) {
    const where = `exceptions[${index}]${entry.id ? ` (${entry.id})` : ''}`;
    if (!entry.id || ids.has(entry.id)) {
      problems.push(`${where}: every exception needs its own id`);
    }
    ids.add(entry.id);
    for (const key of ['decision', 'device', 'case', 'names', 'why']) {
      if (typeof entry[key] !== 'string' || entry[key] === '') {
        problems.push(`${where}: "${key}" is missing`);
      }
    }
    if (typeof entry.names === 'string' && !(entry.names.startsWith('^') && entry.names.endsWith('$'))) {
      problems.push(`${where}: "names" must be anchored with ^ and $`);
    }
    const sizes = [entry.rectangle, entry.visible].every((size) => Array.isArray(size) && size.length === 2 && size.every((n) => Number.isInteger(n) && n > 0));
    const overflow = entry.overflowPx;
    const edges = overflow && EDGES.every((edge) => Number.isInteger(overflow[edge]) && overflow[edge] >= 0);
    if (!sizes || !edges) {
      problems.push(`${where}: "rectangle", "visible" and "overflowPx" (left, top, right, bottom) must be whole numbers of pixels`);
      continue;
    }
    if (entry.rectangle[0] - entry.visible[0] !== overflow.left + overflow.right || entry.rectangle[1] - entry.visible[1] !== overflow.top + overflow.bottom) {
      problems.push(`${where}: the overflow does not add up to the difference between the rectangle and the visible size`);
    }
    if (EDGES.every((edge) => overflow[edge] === 0)) {
      problems.push(`${where}: an exception without any overflow is no exception`);
    }
    if (!Number.isInteger(entry.tolerancePx) || entry.tolerancePx < 0 || entry.tolerancePx > 4) {
      problems.push(`${where}: "tolerancePx" must be a whole number from 0 to 4: this is rounding, not a range of acceptable clippings`);
    }
  }
  return problems;
}

export function loadExceptions(path) {
  const document = JSON.parse(readFileSync(path, 'utf8'));
  const problems = validateExceptions(document);
  if (problems.length > 0) {
    throw new Error(`framing exceptions ${path} are not usable:\n  ${problems.join('\n  ')}`);
  }
  return document.exceptions;
}

/**
 * @param {object} observed
 * @param {string} observed.deviceKey e.g. "api34-1080x2400-420dpi"
 * @param {string} observed.caseId the runner's case
 * @param {string} observed.name the capture within the case
 * @param {{ width: number, height: number }} observed.rectangle the rectangle the plugin laid out
 * @param {{ width: number, height: number }} observed.visible the preview measured on screen
 * @param {{ left: number, top: number, right: number, bottom: number }} observed.overflow from overflowOf()
 * @param {object[]} exceptions from loadExceptions()
 * @returns {{ kind: 'whole' } | { kind: 'known-exception', exception: object, part: object } | { kind: 'unexpected', reason: string, nearest?: string }}
 */
export function classifyFraming(observed, exceptions = []) {
  const { deviceKey, caseId, name, rectangle, visible, overflow } = observed;
  if (EDGES.every((edge) => Math.abs(overflow[edge]) <= ROUNDING_PX)) {
    return { kind: 'whole' };
  }
  const describe = EDGES.filter((edge) => Math.abs(overflow[edge]) > ROUNDING_PX)
    .map((edge) => `${Math.abs(overflow[edge])} px ${overflow[edge] > 0 ? 'beyond' : 'short of'} the visible preview at the ${edge}`)
    .join(', ');
  const here = exceptions.filter((entry) => entry.device === deviceKey && entry.case === caseId && new RegExp(entry.names).test(name));
  if (here.length === 0) {
    const elsewhere = exceptions.find((entry) => entry.device === deviceKey || entry.case === caseId);
    return {
      kind: 'unexpected',
      reason: `the rectangle laid out (${rectangle.width}x${rectangle.height}) does not coincide with the preview on screen (${visible.width}x${visible.height}): ${describe}. No exception is recorded for ${deviceKey}, case ${caseId}, capture ${name}`,
      nearest: elsewhere?.id,
    };
  }
  for (const entry of here) {
    const within = (actual, wanted) => Math.abs(actual - wanted) <= entry.tolerancePx;
    const sameSizes = within(rectangle.width, entry.rectangle[0]) && within(rectangle.height, entry.rectangle[1]) && within(visible.width, entry.visible[0]) && within(visible.height, entry.visible[1]);
    const sameEdges = EDGES.every((edge) => within(overflow[edge], entry.overflowPx[edge]));
    if (sameSizes && sameEdges) {
      return { kind: 'known-exception', exception: entry, part: visiblePart(rectangle, overflow) };
    }
  }
  const entry = here[0];
  return {
    kind: 'unexpected',
    reason:
      `the rectangle laid out (${rectangle.width}x${rectangle.height}) does not coincide with the preview on screen (${visible.width}x${visible.height}): ${describe}. ` +
      `The exception recorded here (${entry.id}) is another clipping: rectangle ${entry.rectangle.join('x')}, visible ${entry.visible.join('x')}, ` +
      `${EDGES.filter((edge) => entry.overflowPx[edge] > 0).map((edge) => `${entry.overflowPx[edge]} px at the ${edge}`).join(', ')} (± ${entry.tolerancePx} px)`,
    nearest: entry.id,
  };
}
