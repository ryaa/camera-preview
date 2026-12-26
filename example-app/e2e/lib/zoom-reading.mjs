// What a pinch told the run about the lens. The session logs one line when two fingers are lifted:
//
//   pinch ended on g7: zoom ratio=2.0 range=1.0..10.0 requests=6
//
// and, when the camera gave it no zoom state to read a range from:
//
//   pinch ended on g7: zoom ratio=1.0 range=unknown requests=0 (the camera reported no zoom state)
//
// A check that needs a lens that zooms may be left out when the lens does not: a MEASURED range
// whose ends are the same. It may not be left out because the measurement itself went wrong - the
// preview rectangle was not found, no line was logged, a number in it is no number, the camera
// did not say, two readings of one lens contradict each other. Those look the same to a careless
// reader ("no range, so no zoom") and are the opposite: the first says something about the camera,
// the others say that the run has seen nothing. This file keeps them apart:
//
//   unsupported  the device is established NOT to be an emulator: no two-finger gesture can be sent
//   broken       a gesture could be sent - or nobody established whether it could - and what came
//                back cannot be read, is not known, or contradicts another reading: a failure
//   fixed        the lens reported a range with equal ends: nothing to zoom, a genuine skip
//   zooms        a readable range with room in it, and a ratio inside it
//
// A CameraX run only ever works on a verified test emulator (lib/target.mjs), so "unsupported"
// cannot be the truth there: zoomCheckPlan() and pinchPlan() make a failure of it.
//
// Every pinch a run sends into the preview of a session with enableZoom goes through this file in
// the same way, wherever in the run it is sent: each line it logged is read (parsePinchEnd), all
// of them are judged together (classifyZoomReading - the place of a line among them decides
// nothing), and the verdict is entered in the history of the lens (createLensLedger), where a
// lens that zoomed a minute ago and is "fixed" now is seen. What an outward pinch and the pinch
// back establish together is judged by judgePinchPair. A pinch outside the preview, or into a
// session without enableZoom, must log nothing at all; that is the cases' own check.

/** Two ends of a range closer than this are the same ratio. */
export const FIXED_RANGE_EPSILON = 0.005;

const PINCH_END = / pinch ended on g(\S+): zoom ratio=(\S+) range=(\S+?)\.\.(\S+) requests=(\S+)/;
/** The session's own word for "the camera gave no zoom state": not a range, and not a lens without zoom. */
const PINCH_END_UNKNOWN = / pinch ended on g(\S+): zoom ratio=(\S+) range=unknown requests=(\S+)/;
export const UNKNOWN_RANGE = 'the session logged range=unknown: the camera reported no zoom state, so the zoom range of the lens was not measured';
const decimal = (text) => (/^\d+(\.\d+)?$/.test(text ?? '') ? Number(text) : NaN);
const whole = (text) => (/^\d+$/.test(text ?? '') ? Number(text) : NaN);

/**
 * Reads the line a session logs when a pinch ends.
 *
 * @returns {null | { generation: number, ratio: number, min: number, max: number, requests: number, malformed: string|null, text?: string, unknown?: true }}
 *   null when the line is not about the end of a pinch; `malformed` says what cannot be used
 *   (and `text` is then the line as it was logged); `unknown` is set when the session itself said
 *   that the range is not known - min and max are then no numbers, never 1 and 1
 */
export function parsePinchEnd(line) {
  const text = String(line ?? '');
  if (!/ pinch ended on /.test(text)) {
    return null;
  }
  const shown = text.slice(text.indexOf('pinch ended on'));
  const unknown = PINCH_END_UNKNOWN.exec(text);
  if (unknown) {
    return { generation: whole(unknown[1]), ratio: decimal(unknown[2]), min: NaN, max: NaN, requests: whole(unknown[3]), malformed: UNKNOWN_RANGE, text: shown, unknown: true };
  }
  const match = PINCH_END.exec(text);
  if (!match) {
    return { generation: NaN, ratio: NaN, min: NaN, max: NaN, requests: NaN, malformed: 'the line does not have the form "pinch ended on g<n>: zoom ratio=<r> range=<min>..<max> requests=<n>"', text: shown };
  }
  const reading = { generation: whole(match[1]), ratio: decimal(match[2]), min: decimal(match[3]), max: decimal(match[4]), requests: whole(match[5]), malformed: null };
  const wrong = [];
  for (const key of ['generation', 'ratio', 'min', 'max', 'requests']) {
    if (!Number.isFinite(reading[key])) {
      wrong.push(`${key} is not a number`);
    }
  }
  if (wrong.length === 0) {
    if (reading.min <= 0) {
      wrong.push(`the range starts at ${reading.min}`);
    }
    if (reading.max < reading.min) {
      wrong.push(`the range ${reading.min}..${reading.max} ends before it starts`);
    }
    const slack = Math.max(reading.max, 1) * 0.01;
    if (reading.ratio < reading.min - slack || reading.ratio > reading.max + slack) {
      wrong.push(`the ratio ${reading.ratio} is outside the range ${reading.min}..${reading.max}`);
    }
  }
  if (wrong.length > 0) {
    reading.malformed = wrong.join('; ');
    reading.text = shown;
  }
  return reading;
}

/**
 * Whether a two-finger gesture can be sent to the device.
 *
 * @param {{ emulator: boolean|null, touchScreen: boolean }} support from createTouch().pinchSupport();
 *   `emulator` is what the run verified about its target: true, false, or null when nobody said
 * @returns {{ kind: 'available'|'unsupported'|'broken', reason: string|null }}
 */
export function pinchInput(support) {
  if (support?.emulator === false) {
    return { kind: 'unsupported', reason: 'the device is not an emulator: there is no console to send touch-screen events through' };
  }
  if (support?.emulator !== true) {
    // Not "no": nobody knows. A read that failed says nothing about the device.
    return { kind: 'broken', reason: 'whether the device is an emulator was not established, so whether a two-finger gesture can be sent to it is not known' };
  }
  if (!support.touchScreen) {
    return { kind: 'broken', reason: 'the device is an emulator, yet no touch screen was found in the output of getevent -lp: the pinch that it could take cannot be sent' };
  }
  return { kind: 'available', reason: null };
}

const sameEnd = (a, b) => Math.abs(a - b) <= FIXED_RANGE_EPSILON;
const range = (reading) => `${reading.min}..${reading.max}`;

/**
 * What one pinch inside the preview established.
 *
 * @param {object} observation
 * @param {{ kind: string, reason: string|null }} observation.input from pinchInput()
 * @param {{ width: number, height: number }|null} observation.box the preview rectangle as measured on screen
 * @param {Array<object|null>|null} observation.readings the "pinch ended" lines logged for the
 *   pinch, each read by parsePinchEnd(); null or empty when none was logged
 * @returns {{ kind: 'unsupported'|'broken'|'fixed'|'zooms', reason: string, reading: object|null }}
 */
export function classifyZoomReading({ input, box, readings }) {
  if (input?.kind === 'unsupported') {
    return { kind: 'unsupported', reason: input.reason, reading: null };
  }
  if (input?.kind !== 'available') {
    return { kind: 'broken', reason: input?.reason ?? 'whether a two-finger gesture can be sent was not established', reading: null };
  }
  if (!box || !(box.width > 0) || !(box.height > 0)) {
    return { kind: 'broken', reason: 'the preview rectangle was not found on screen, so no pinch could be aimed at it and the lens was not asked', reading: null };
  }
  const logged = Array.isArray(readings) ? readings.filter(Boolean) : [];
  if (logged.length === 0) {
    return { kind: 'broken', reason: 'two fingers moved apart inside the preview and the session logged no "pinch ended" line: the zoom range was not read', reading: null };
  }
  const several = logged.length > 1 ? `the session logged ${logged.length} "pinch ended" lines for one pinch` : null;
  // Every line is judged, in whatever order they were logged: one line that cannot be used, does
  // not know the range, gives another range or contradicts itself leaves no measurement, whether
  // it is the first or the last.
  for (const reading of logged) {
    if (reading.unknown && !several) {
      return { kind: 'broken', reason: `${UNKNOWN_RANGE}: ${reading.text ?? ''}`.trim(), reading };
    }
    if (reading.malformed) {
      const what = several ? `${several} and one of them cannot be used (${reading.malformed})` : `the "pinch ended" line cannot be used (${reading.malformed})`;
      return { kind: 'broken', reason: `${what}: ${reading.text ?? ''}`.trim(), reading };
    }
  }
  const first = logged[0];
  // One pinch, one session, one lens, one range.
  for (const other of logged.slice(1)) {
    if (other.generation !== first.generation) {
      return { kind: 'broken', reason: `${several} and they come from different sessions (g${first.generation} and g${other.generation}): which of them the pinch went to is not known`, reading: first };
    }
    if (!sameEnd(other.min, first.min) || !sameEnd(other.max, first.max)) {
      return { kind: 'broken', reason: `${several} and they give different zoom ranges (${range(first)} and ${range(other)}): the measurements contradict each other`, reading: first };
    }
  }
  // What the pinch ended in is what its last line says; what it asked of the camera, all of them.
  const last = logged.at(-1);
  const reading = several ? { ...last, requests: logged.reduce((sum, entry) => sum + entry.requests, 0), lines: logged.length } : last;
  if (first.max - first.min <= FIXED_RANGE_EPSILON) {
    // The session asks the camera for no ratio on a lens without room; a line that says both is no measurement.
    const asked = logged.find((entry) => entry.requests > 0);
    if (asked) {
      const what = several ? `${several} with the fixed zoom range ${range(first)}, and one of them counts ${asked.requests} zoom request(s)` : `the "pinch ended" line gives the fixed zoom range ${range(first)} and ${asked.requests} zoom request(s)`;
      return { kind: 'broken', reason: `${what} made during the pinch: the two contradict each other`, reading: asked };
    }
    return { kind: 'fixed', reason: `the lens reports the fixed zoom range ${range(first)}`, reading };
  }
  return { kind: 'zooms', reason: `the lens zooms from ${first.min} to ${first.max}`, reading };
}

/**
 * Remembers what each lens was measured as, so that a second measurement of the same lens in the
 * same run that says the opposite - "fixed" after "zooms", another range - is seen for what it
 * is: one of the two is wrong, and neither is a reason to leave a check out.
 */
export function createLensLedger() {
  const measured = new Map();
  return {
    /**
     * @param {string} lens which lens: "rear", "front"
     * @param {string} where which check measured it, for the message
     * @param {{ kind: string, reason: string, reading: object|null }} verdict from classifyZoomReading()
     * @returns {{ kind: string, reason: string, reading: object|null }} the verdict, or a broken one
     *   that names both measurements when this one contradicts an earlier one of the same lens
     */
    note(lens, where, verdict) {
      if (verdict?.kind !== 'fixed' && verdict?.kind !== 'zooms') {
        return verdict;
      }
      const earlier = measured.get(lens);
      if (!earlier) {
        measured.set(lens, { where, kind: verdict.kind, min: verdict.reading.min, max: verdict.reading.max });
        return verdict;
      }
      if (earlier.kind !== verdict.kind || !sameEnd(earlier.min, verdict.reading.min) || !sameEnd(earlier.max, verdict.reading.max)) {
        return {
          kind: 'broken',
          reason: `the ${lens} lens was measured twice in this run and the measurements contradict each other: ${earlier.where} read the range ${earlier.min}..${earlier.max} (${earlier.kind}), ${where} reads ${range(verdict.reading)} (${verdict.kind})`,
          reading: verdict.reading,
        };
      }
      return verdict;
    },
  };
}

/**
 * What an outward pinch and the pinch back, both inside the preview of one session with enableZoom,
 * establish together. Both are judged: a return whose range is not known is no return, also when
 * the outward pinch was read without fault.
 *
 * @param {object} pair
 * @param {{ kind: string, reason: string, reading: object|null }} pair.out the outward pinch, as
 *   classifyZoomReading() read it and the lens history (createLensLedger) passed it on
 * @param {{ kind: string, reason: string, reading: object|null }} pair.back the pinch back, the same
 * @param {number} [pair.pictureZoom] the ratio a picture taken between the two was logged with;
 *   leave it out when no picture was taken
 * @param {number} [pair.factor] by how much the fingers moved apart, and together again
 * @returns {{ pass: boolean, lensZooms: boolean|null, problems: string[] }} `problems` names what
 *   is wrong - a measurement that is missing, not known or contradictory first; `lensZooms` is null
 *   when that could not be established
 */
export function judgePinchPair({ out, back, pictureZoom, factor = 2 }) {
  const measured = (verdict) => verdict?.kind === 'fixed' || verdict?.kind === 'zooms';
  const problems = [];
  if (!measured(out)) {
    problems.push(`the outward pinch was not measured: ${out?.reason ?? 'no reading of it was passed on'}`);
  }
  if (!measured(back)) {
    problems.push(`the pinch back was not measured: ${back?.reason ?? 'no reading of it was passed on'}`);
  }
  if (problems.length > 0) {
    return { pass: false, lensZooms: null, problems };
  }
  if (out.kind !== back.kind) {
    // The lens history turns this into a broken reading of the second; said here all the same.
    return { pass: false, lensZooms: null, problems: [`the outward pinch found a lens that ${out.kind === 'zooms' ? 'zooms' : 'does not zoom'} (${range(out.reading)}), the pinch back one that ${back.kind === 'zooms' ? 'zooms' : 'does not'} (${range(back.reading)}): the measurements contradict each other`] };
  }
  const near = (actual, wanted) => Math.abs(actual - wanted) <= wanted * 0.08;
  const within = (ratio, reading) => Math.min(reading.max, Math.max(reading.min, ratio));
  const withPicture = pictureZoom !== undefined;
  if (out.kind === 'zooms') {
    const wantedOut = within(factor, out.reading);
    if (!near(out.reading.ratio, wantedOut)) {
      problems.push(`the outward pinch ended at the ratio ${out.reading.ratio}, not near ${wantedOut}`);
    }
    if (!(out.reading.requests >= 1)) {
      problems.push('the outward pinch asked the camera for no ratio');
    }
    if (withPicture && !near(pictureZoom, out.reading.ratio)) {
      problems.push(`the picture was logged with the zoom ${pictureZoom}, the pinch before it ended at ${out.reading.ratio}`);
    }
    const wantedBack = within(out.reading.ratio / factor, back.reading);
    if (!near(back.reading.ratio, wantedBack)) {
      problems.push(`the pinch back ended at the ratio ${back.reading.ratio}, not near ${wantedBack}`);
    }
  } else {
    // A lens without room: it stays where it is and is asked for nothing - by either pinch
    // (classifyZoomReading has already refused a fixed range with zoom requests).
    for (const [name, verdict] of [
      ['the outward pinch', out],
      ['the pinch back', back],
    ]) {
      if (verdict.reading.ratio !== verdict.reading.min || verdict.reading.requests !== 0) {
        problems.push(`${name} on a lens that does not zoom (${range(verdict.reading)}) ended at the ratio ${verdict.reading.ratio} with ${verdict.reading.requests} zoom request(s)`);
      }
    }
    if (withPicture && pictureZoom !== out.reading.ratio) {
      problems.push(`the picture was logged with the zoom ${pictureZoom}, the lens is at ${out.reading.ratio}`);
    }
  }
  return { pass: problems.length === 0, lensZooms: out.kind === 'zooms', problems };
}

/**
 * What a check that needs to send a pinch does, before it sends one.
 *
 *   run   a pinch can be sent
 *   skip  the device is established not to be an emulator - and the run is not one that only
 *         works on a verified emulator. The CameraX run is (lib/target.mjs): it never gets "skip"
 *   fail  everything else: the touch screen was not found, nobody established what the device is,
 *         or the device the run verified as an emulator is said not to be one
 *
 * @param {{ kind: string, reason: string|null }} input from pinchInput()
 * @param {{ verifiedEmulator?: boolean }} [target] what the run verified about its device
 * @returns {{ action: 'run'|'skip'|'fail', reason: string|null }}
 */
export function pinchPlan(input, { verifiedEmulator = false } = {}) {
  if (input?.kind === 'available') {
    return { action: 'run', reason: null };
  }
  if (input?.kind === 'unsupported') {
    return verifiedEmulator
      ? { action: 'fail', reason: `the run verified its device as a test emulator, and the pinch input says that it is none (${input.reason}): the two contradict each other` }
      : { action: 'skip', reason: input.reason };
  }
  return { action: 'fail', reason: input?.reason ?? 'whether a two-finger gesture can be sent was not established' };
}

/**
 * What a check that needs a lens that zooms does with what a pinch established.
 *
 *   run   the lens zooms
 *   skip  the lens was MEASURED not to zoom: the one genuine reason to leave the check out on a
 *         device that can be sent a pinch (or the device is established not to be an emulator, for
 *         a run that may work on one)
 *   fail  the measurement is missing, unknown or contradictory
 *
 * @param {{ kind: string, reason: string, reading: object|null }} lens from classifyZoomReading()
 * @param {{ verifiedEmulator?: boolean }} [target] what the run verified about its device
 * @returns {{ action: 'run'|'skip'|'fail', reason: string, measured: boolean }} `measured` says
 *   whether a skip rests on a reading of the lens
 */
export function zoomCheckPlan(lens, { verifiedEmulator = false } = {}) {
  if (lens?.kind === 'zooms') {
    return { action: 'run', reason: lens.reason, measured: true };
  }
  if (lens?.kind === 'fixed') {
    return { action: 'skip', reason: lens.reason, measured: true };
  }
  if (lens?.kind === 'unsupported') {
    const plan = pinchPlan({ kind: 'unsupported', reason: lens.reason }, { verifiedEmulator });
    return { action: plan.action, reason: plan.reason, measured: false };
  }
  return { action: 'fail', reason: lens?.reason ?? 'the zoom range of the lens was not measured', measured: false };
}

/**
 * Whether the facts a session logged when it bound are enough to say which still stream a large
 * request has to move to. "No larger stream" may only be concluded from a list that was read.
 *
 * @param {object} bound the fields of the session's " bound g=" line
 * @param {object} parsed what the run read from them: sizes, rotationDegrees, rectangle, bound, boundCrop
 * @returns {string|null} what is missing; null when everything was read
 */
export function unreadableStillStreams(bound, parsed) {
  const missing = [];
  if (!Array.isArray(parsed?.sizes) || parsed.sizes.length === 0) {
    missing.push(`stillSizesOnOffer=${JSON.stringify(bound?.stillSizesOnOffer ?? null)}`);
  }
  if (![0, 90, 180, 270].includes(parsed?.rotationDegrees)) {
    missing.push(`rotationDegrees=${JSON.stringify(bound?.rotationDegrees ?? null)}`);
  }
  if (!parsed?.rectangle) {
    missing.push(`R=${JSON.stringify(bound?.R ?? null)}`);
  }
  if (!parsed?.bound) {
    missing.push(`still=${JSON.stringify(bound?.still ?? null)}`);
  }
  if (!parsed?.boundCrop) {
    missing.push(`stillCrop=${JSON.stringify(bound?.stillCrop ?? null)}`);
  }
  return missing.length === 0 ? null : `the session's "bound" line does not give ${missing.join(', ')}`;
}
