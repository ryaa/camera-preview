// What a session owes the activity that hosts it, as verdicts on what a run observed. The run
// (android-camerax.mjs) does the observing - the orientation the activity asks for, the colour of
// the WebView's background, whether a tap reached a button of the page - and hands the observations
// to the functions here, which only judge. So the judging can be tested without a device, with the
// observations a correct plugin produces and with those of the behaviour it must no longer have.
//
// The contract of a start() that fails for good after it was admitted (the system refuses the
// camera: no first frame, the call rejects after about 10 s). BEFORE any stop():
//
//   (a) the failed session stays attached: a second start() rejects with "camera already started"
//       and stop() resolves (the compatibility rule X18);
//   (b) the orientation lock the start took is released: the activity asks for what it asked for
//       before the start, and the display follows a turn of the device;
//   (c) the WebView has the background of a freshly started app again;
//   (d) a tap on a button of the page inside the former preview rectangle reaches the page;
// and afterwards
//   (e) that stop() changes neither the orientation request nor the background;
//   (f) with the camera available again, start() works and capture() returns a picture;
//   (g) without any stop(): once the camera is available and the app comes back from the
//       background, the same session shows frames again and holds what it asked for - the lock, the
//       see-through page behind which it lies or the touches of the rectangle it lies in front of -
//       until stop() gives all of it back.
import { colorDistance } from './blend.mjs';

export const LOCKED = 'SCREEN_ORIENTATION_LOCKED';
export const UNSPECIFIED = 'SCREEN_ORIENTATION_UNSPECIFIED';
/** How far two measurements of one flat background may be apart, per colour distance of lib/blend.mjs. */
export const COLOR_TOLERANCE = 2;
/** A flat background has no more distinct colours than this; a camera picture seen through the page has at least SEEN_THROUGH. */
export const FLAT = 2;
export const SEEN_THROUGH = 8;
const FIRST_FRAME = /^camera preview did not deliver a first frame within \d+ms$/;

const flat = (background) => !!background && background.distinctColours <= FLAT;
const sameColor = (a, b) => !!a && !!b && colorDistance(a.color, b.color) <= COLOR_TOLERANCE;
const brief = (record) => (record ? (record.error ?? record.outcome) : null);

/**
 * Reads the value of --host-owned: what the HOST activity sets for itself, which no stop() may undo.
 *
 *   orientation=SCREEN_ORIENTATION_USER,background=42,127,63
 *
 * Either part may be left out. The orientation is a name as `dumpsys activity activities` prints it
 * (the prefix SCREEN_ORIENTATION_ may be left out); the background is red, green, blue from 0 to 255.
 * Values a plugin's own restore would produce cannot show anything and are refused.
 *
 * @returns {null | { orientation: string|null, background: number[]|null }} null when the option was not given
 */
export function parseHostOwned(text) {
  if (text === undefined || text === null || text === '') {
    return null;
  }
  const value = String(text).trim();
  const orientation = /(?:^|,)orientation=([A-Za-z_]+)(?=,|$)/.exec(value);
  const background = /(?:^|,)background=(\d{1,3}),(\d{1,3}),(\d{1,3})(?=,|$)/.exec(value);
  const rest = value.replace(orientation?.[0] ?? '', '').replace(background?.[0] ?? '', '');
  if ((!orientation && !background) || rest !== '') {
    throw new Error(`--host-owned "${value}" is not of the form orientation=<NAME>,background=<r>,<g>,<b> (either part may be left out)`);
  }
  let name = null;
  if (orientation) {
    name = orientation[1].toUpperCase();
    name = name.startsWith('SCREEN_ORIENTATION_') ? name : `SCREEN_ORIENTATION_${name}`;
    if (name === UNSPECIFIED || name === LOCKED) {
      throw new Error(`--host-owned orientation=${name}: that is what the plugin itself sets or goes back to, so it cannot show that the host's own request was left alone`);
    }
  }
  let color = null;
  if (background) {
    color = background.slice(1, 4).map(Number);
    if (color.some((part) => part > 255)) {
      throw new Error(`--host-owned background=${color.join(',')}: a colour part is from 0 to 255`);
    }
    if (color.every((part) => part === 255)) {
      throw new Error('--host-owned background=255,255,255: white is what a WebView has without any configuration, so it cannot show that the host\'s own colour was left alone');
    }
  }
  return { orientation: name, background: color };
}

/**
 * A stop() while nothing runs: it has to reject and to leave the host exactly as it was.
 *
 * @param {object} seen
 * @param {{ orientation: string|null, background: { color: number[], distinctColours: number } }} seen.before measured right before the stop()
 * @param {{ orientation: string|null, orientationSettled?: string|null, background: { color: number[], distinctColours: number } }} seen.after
 *   measured right after it; `orientationSettled` is the orientation read once more a moment later
 * @param {{ outcome: string, error?: string }} seen.stop what the stop() settled with
 * @param {{ orientation: string|null, background: number[]|null }|null} seen.hostOwned from parseHostOwned()
 * @returns {{ pass: boolean, problems: string[], hostIsDefault: boolean, cannotShow: string|null }}
 *   `cannotShow` says what a passing result does not establish when the host owns nothing of its own
 */
export function judgeRedundantStop({ before, after, stop, hostOwned }) {
  const problems = [];
  if (stop?.outcome !== 'rejected' || stop.error !== 'camera already stopped') {
    problems.push(`stop() with nothing running settled with ${JSON.stringify(brief(stop))}, not with the rejection "camera already stopped"`);
  }
  if (!before?.orientation || !after?.orientation) {
    problems.push(`the orientation the activity asks for could not be read (before: ${before?.orientation ?? null}, after: ${after?.orientation ?? null})`);
  } else if (after.orientation !== before.orientation) {
    problems.push(`the activity asked for ${before.orientation} before the stop() and asks for ${after.orientation} after it`);
  } else if (after.orientationSettled !== undefined && after.orientationSettled !== before.orientation) {
    problems.push(`the activity asked for ${before.orientation} before the stop() and asks for ${after.orientationSettled} a moment after it`);
  }
  if (!flat(before?.background) || !flat(after?.background)) {
    problems.push(`the WebView's background is not one flat colour (distinct colours before: ${before?.background?.distinctColours ?? null}, after: ${after?.background?.distinctColours ?? null}), so it cannot be compared`);
  } else if (!sameColor(before.background, after.background)) {
    problems.push(`the WebView's background was ${JSON.stringify(before.background.color)} before the stop() and is ${JSON.stringify(after.background.color)} after it`);
  }
  if (hostOwned?.orientation && before?.orientation !== hostOwned.orientation) {
    problems.push(`the host was to own the orientation ${hostOwned.orientation}; before the stop() the activity asked for ${before?.orientation ?? null}`);
  }
  if (hostOwned?.background && !(flat(before?.background) && colorDistance(before.background.color, hostOwned.background) <= COLOR_TOLERANCE)) {
    problems.push(`the host was to own the background ${JSON.stringify(hostOwned.background)}; before the stop() it was ${JSON.stringify(before?.background?.color ?? null)}`);
  }
  const owned = [hostOwned?.orientation ? 'orientation' : null, hostOwned?.background ? 'background' : null].filter(Boolean);
  const cannotShow =
    owned.length === 2
      ? null
      : `the host owns no ${owned.length === 0 ? 'orientation request or background' : owned[0] === 'orientation' ? 'background' : 'orientation request'} of its own here (the activity asks for ${before?.orientation ?? null}, the background is ${JSON.stringify(before?.background?.color ?? null)}): a stop() that wrongly put the host back to those very defaults would change nothing and pass. Run it against a host that sets its own, with --host-owned`;
  return { pass: problems.length === 0, problems, hostIsDefault: owned.length === 0, cannotShow };
}

const describeMode = (mode) => (mode === 'in-front' ? 'in front of the page (toBack: false, enableZoom: true)' : 'behind the page (toBack: true, enableZoom: true)');

/**
 * The verdicts on one start() that failed for good and on what followed it. See the head of this
 * file for the letters.
 *
 * @param {object} seen what the run observed, in the order it observed it
 * @param {'behind'|'in-front'} seen.mode where the preview was to lie
 * @param {boolean} seen.knows whether the system reports the orientation the activity asks for
 * @param {string|null} seen.before that orientation before the start
 * @param {{ color: number[], distinctColours: number }} seen.pristine the background of the freshly started app
 * @param {{ outcome: string, error?: string, durationMs?: number }} seen.failed the start that was to fail
 * @param {object} seen.beforeStop measured after the rejection and before any stop():
 *   `orientation`, `background`, `clicks` (of the page's button inside the former preview after one
 *   tap on it), `rotationAfterTurn` (the display's rotation after the device was turned to 1)
 * @param {{ outcome: string, error?: string }} seen.second a second start()
 * @param {string|null} seen.afterSecond the orientation after it
 * @param {{ outcome: string, error?: string }} seen.stop the stop() after the failure
 * @param {{ orientation: string|null, background: object }} seen.afterStop
 * @param {{ ok: boolean, error?: string }|null} seen.appOpRestored the registry's result of putting the camera app-op back
 * @param {{ outcome: string, error?: string }} seen.again the start() after the camera was given back
 * @param {{ outcome: string, error?: string, hasImage: boolean }} seen.picture a capture() from it
 * @returns {Array<{ id: string, letter: string, title: string, pass: boolean, actual: object }>}
 */
export function judgeFailedStart(seen) {
  const { mode, knows, before, pristine, failed, beforeStop, second, afterSecond, stop, afterStop, appOpRestored, again, picture } = seen;
  const where = describeMode(mode);
  const checks = [];
  const add = (id, letter, title, pass, actual) => checks.push({ id: `failed-start/${mode}/${id}`, letter, title: `A start() ${where} that the system refuses the camera: ${title}`, pass: !!pass, actual });

  add('rejects', 'a', 'it rejects with "camera preview did not deliver a first frame within <n>ms"', failed?.outcome === 'rejected' && FIRST_FRAME.test(failed.error ?? ''), { start: brief(failed), ms: failed?.durationMs ?? null });
  add(
    'lock-released',
    'b',
    'before any stop(), the orientation lock it took is released - the activity asks for what it asked for before the start, and the display follows a turn of the device',
    (!knows || beforeStop?.orientation === before) && beforeStop?.rotationAfterTurn === 1,
    { requested: { beforeTheStart: before, afterTheFailure: beforeStop?.orientation ?? null }, displayRotationAfterTheDeviceWasTurnedTo1: beforeStop?.rotationAfterTurn ?? null, reportedByTheSystem: knows },
  );
  add(
    'background-restored',
    'c',
    'before any stop(), the WebView has the background of a freshly started app again',
    flat(pristine) && flat(beforeStop?.background) && sameColor(pristine, beforeStop.background),
    { freshApp: pristine, afterTheFailure: beforeStop?.background ?? null },
  );
  add(
    'page-gets-the-tap',
    'd',
    'before any stop(), one real tap on a button of the page inside the former preview rectangle clicks that button',
    beforeStop?.clicks === 1,
    { buttonClicks: beforeStop?.clicks ?? null, tappedAt: beforeStop?.tappedAt ?? null },
  );
  add(
    'stays-attached',
    'a',
    'its session stays attached - a second start() rejects with "camera already started" and locks nothing - and stop() resolves',
    second?.outcome === 'rejected' && second.error === 'camera already started' && stop?.outcome === 'resolved' && (!knows || afterSecond === beforeStop?.orientation),
    { secondStart: brief(second), requestedAfterTheSecondStart: afterSecond ?? null, stop: brief(stop) },
  );
  add(
    'stop-changes-nothing',
    'e',
    'the stop() after it leaves the orientation request and the background exactly as they were measured before it',
    (!knows || (afterStop?.orientation ?? null) === (beforeStop?.orientation ?? null)) && flat(beforeStop?.background) === flat(afterStop?.background) && sameColor(beforeStop?.background, afterStop?.background),
    { requested: { beforeTheStop: beforeStop?.orientation ?? null, afterTheStop: afterStop?.orientation ?? null }, background: { beforeTheStop: beforeStop?.background ?? null, afterTheStop: afterStop?.background ?? null } },
  );
  add('camera-given-back', 'f', 'the camera app-op of the app is put back to exactly what it was and read back', appOpRestored?.ok === true, appOpRestored ?? null);
  add(
    'next-start-works',
    'f',
    'with the camera available again, start() resolves and capture() returns a picture',
    again?.outcome === 'resolved' && picture?.outcome === 'resolved' && picture.hasImage === true,
    { nextStart: brief(again), nextPicture: brief(picture), picture: picture?.hasImage ?? null },
  );
  return checks;
}

/**
 * The verdicts on a failed start that is never stopped: the camera comes back, the app is left by
 * HOME and returned to, and the same session has to run again (letter g).
 *
 * @param {object} seen
 * @param {'behind'|'in-front'} seen.mode
 * @param {boolean} seen.knows
 * @param {string|null} seen.before the orientation the activity asked for before the start
 * @param {{ color: number[], distinctColours: number }} seen.pristine
 * @param {{ outcome: string, error?: string }} seen.failed
 * @param {{ ok: boolean }|null} seen.appOpRestored
 * @param {object} seen.afterReturn `started` (isCameraStarted() after the return), `picture`
 *   ({ outcome, hasImage } of a capture() without a new start), `orientation`, and by mode:
 *   behind - `background` (what is seen through the page); in front - `previewFound` (the preview
 *   rectangle is on screen again) and `clicks` (of the page's button under the preview after one tap)
 * @param {{ outcome: string, error?: string }} seen.stop
 * @param {{ orientation: string|null, background: object }} seen.afterStop
 * @returns {Array<{ id: string, letter: string, title: string, pass: boolean, actual: object }>}
 */
export function judgeRecovery(seen) {
  const { mode, knows, before, pristine, failed, appOpRestored, afterReturn, stop, afterStop } = seen;
  const where = describeMode(mode);
  const checks = [];
  const add = (id, title, pass, actual) => checks.push({ id: `failed-start/${mode}/recovery/${id}`, letter: 'g', title: `A failed start() ${where} that is not stopped, once the camera is available and the app comes back from the background: ${title}`, pass: !!pass, actual });

  add(
    'shows-frames',
    'the same session runs again without a new start() - isCameraStarted() is true and capture() returns a picture',
    failed?.outcome === 'rejected' && FIRST_FRAME.test(failed.error ?? '') && appOpRestored?.ok === true && afterReturn?.started === true && afterReturn.picture?.outcome === 'resolved' && afterReturn.picture.hasImage === true,
    { failedStart: brief(failed), cameraGivenBack: appOpRestored?.ok ?? null, isCameraStarted: afterReturn?.started ?? null, picture: brief(afterReturn?.picture), image: afterReturn?.picture?.hasImage ?? null },
  );
  const layered = mode === 'in-front' ? afterReturn?.previewFound === true && afterReturn.clicks === 0 : !!afterReturn?.background && afterReturn.background.distinctColours >= SEEN_THROUGH;
  add(
    'holds-the-host-again',
    mode === 'in-front'
      ? 'the orientation is locked again, the preview is on screen and one tap inside it no longer reaches the button of the page under it'
      : 'the orientation is locked again and the preview is seen through the page',
    (!knows || afterReturn?.orientation === LOCKED) && layered,
    mode === 'in-front'
      ? { requested: afterReturn?.orientation ?? null, previewFoundOnScreen: afterReturn?.previewFound ?? null, buttonClicks: afterReturn?.clicks ?? null, focusRequests: afterReturn?.focusRequests ?? null }
      : { requested: afterReturn?.orientation ?? null, distinctColoursThroughThePage: afterReturn?.background?.distinctColours ?? null },
  );
  add(
    'stop-gives-back',
    'stop() resolves and gives the activity back the orientation it asked for before the start and the WebView the background of a freshly started app',
    stop?.outcome === 'resolved' && (!knows || afterStop?.orientation === before) && flat(pristine) && flat(afterStop?.background) && sameColor(pristine, afterStop.background),
    { stop: brief(stop), requested: { beforeTheStart: before, afterStop: afterStop?.orientation ?? null }, background: { freshApp: pristine, afterStop: afterStop?.background ?? null } },
  );
  return checks;
}
