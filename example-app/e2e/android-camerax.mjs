// Checks that only make sense for the CameraX backend of the Android plugin: the size, quality,
// metadata and rotation contracts of still capture, what a sample is and how fast it comes, what a
// capture that asks for more pixels than the still stream holds does, readiness at the moment
// start() resolves, the preview stream that was selected, a burst with memory samples, and the
// controls of a running preview: flash modes, opacity, pinch and tap by real touches, what a
// session does to the orientation and the background of the activity that hosts it - also a session
// whose start failed - and that a stop() with nothing running leaves that activity alone.
//
//   adb install -r android/app/build/outputs/apk/debug/app-debug.apk
//   node e2e/android-camerax.mjs [--out <dir>] [--only size-default,burst] [--skip rotation]
//                                [--port 9222] [--burst 30] [--sample-seconds 60] [--label <text>]
//                                [--require-scene]
//                                [--host-owned orientation=<NAME>,background=<r>,<g>,<b>]
//
// The device. It is chosen once, before anything else is done - ANDROID_SERIAL, or the only device
// adb lists - and every adb command of the run names it from then on (`adb -s <serial>`,
// lib/adb.mjs pinDevice): when that device goes away in the middle of a run, its commands fail and
// the run says so; no other device that happens to be connected is ever used in its place. And it
// has to be a verified test emulator (lib/target.mjs): this run starts and stops the app, writes
// settings, sends touches and injects a fault, and does none of that to a phone or to a device
// whose properties it cannot read. Such a device ends the run with exit code 2 before it is touched.
//
// The instance. The run is pinned to one boot of that emulator, told by its boot id, and one guard
// in lib/adb.mjs stands in front of every adb command from then on: a command runs only on that
// instance, and an answer is taken only from it. An emulator that stops answering, another one
// that answers under the same serial (started on the same port), or one that does not say which
// boot it is, ends the run where it is found - before the next command, whether that would have
// read or written, in the set-up, in a case, in a wait and in the recovery after a failed case
// alike. The run then prints "the run stops here", asks nothing more of whatever answers, and ends
// with exit code 1. What it changed is put back only when the instance it changed is positively
// there again; otherwise that is reported as not put back. An app that dies on the same instance
// is no such thing: it is started again and the remaining cases run.
//
// What the run changes about the device, and how it is put back. Every run writes the two rotation
// settings; both are read first, and a run that cannot read one of them (as a value, or as the
// "null" of a setting that does not exist) ends with exit code 2 before it has written anything
// (lib/rotation.mjs). The case host-state also has the system refuse the camera to the app (the
// CAMERA app-op of its uid), to make a start fail for real (lib/camera-refusal.mjs). Each of these
// is registered with one clean-up registry BEFORE it is changed (lib/cleanup.mjs) and put back
// exactly - at the end of the check, at the end of the run, when the run fails, and when it is
// interrupted (SIGINT, exit code 130) or told to stop (SIGTERM, 143) - on the device it was read
// from and on no other. What was put back is read again; anything that is not as it was is printed
// when it happens, fails the run as the check cleanup/restored, and is printed again when a signal
// ends the run before its report.
//
// --host-owned is for the case redundant-stop and a host activity that sets an orientation request
// and a WebView background of its own (a test variant of the example app): the values measured
// before the stop() then have to be those, so that a stop() which wrongly puts the host back to
// the defaults is seen. Without it the case says what it cannot show.
//
// This run complements android-baseline.mjs and does not replace it: that run compares the backend
// with the recorded Camera1 behaviour, this one asserts what the new backend promises. It never reads
// or writes a snapshot. Like every run through the JavaScript bridge it observes what each call
// settled with; that the native side settles a call only once is shown by the plugin's unit tests.
//
// Picture content. A photo can have exactly the right dimensions and still show the wrong part of
// the frame, or show it turned or mirrored. That is checked when the camera looks at the test scene
// of lib/scene.mjs - a picture that does not move and has no symmetry:
//
//   node e2e/camera-scene.mjs /tmp/camera-scene.png
//   emulator -avd <name> -camera-back imagefile:/tmp/camera-scene.png -camera-front imagefile:/tmp/camera-scene.png
//
// The preview rectangle is cut out of a screenshot, the photo taken right after it is decoded by the
// WebView and turned as its EXIF orientation says, and the places of the scene's marks in the two are
// compared (lib/landmarks.mjs). A sample is compared in the same way - it has no EXIF, and it is
// never mirrored, so a front camera's sample is compared after mirroring it, like that camera's
// EXIF-preserving photo. The whole photo is compared; a rectangle that reaches beyond the
// preview on screen fails unless it is a recorded exception (lib/framing.mjs), in which case the
// whole-photo difference is reported as a named change and the visible part is checked separately.
// Each pair is kept: <case>-<name>-preview.png, <case>-<name>.jpg and <case>-<name>-landmarks.json
// with the bounds and the result. With any other camera picture these checks are reported as not
// run; --require-scene makes a missing scene a failure instead.
import { createHash } from 'node:crypto';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

import { isTargetLost } from './lib/adb.mjs';
import { waitForBackdrop } from './lib/backdrop.mjs';
import { refuseCamera, verifyTestEmulator } from './lib/camera-refusal.mjs';
import { createCleanup } from './lib/cleanup.mjs';
import { alphaFromMeans, alphaFromPixels, colorDistance, meanColor, pixelDifference, shareMatching } from './lib/blend.mjs';
import { connect } from './lib/cdp.mjs';
import { attachHarness } from './lib/harness-client.mjs';
import { judgeFailedStart, judgeRecovery, judgeRedundantStop, parseHostOwned } from './lib/host-contract.mjs';
import { describeMp4, extensionFor, inspectImage } from './lib/image-info.mjs';
import { jpegDetails } from './lib/jpeg-details.mjs';
import { classifyFraming, loadExceptions, overflowOf } from './lib/framing.mjs';
import { compareMarks, compareWithControls, findMarks, marksInPart, mirrored, oriented, withoutExif } from './lib/landmarks.mjs';
import { coarse, middlePart, unlikeness } from './lib/likeness.mjs';
import { describeMicrophone, manageMicrophone } from './lib/microphone.mjs';
import { LATE_ADMISSION, judgeLateAdmission, overlapAdmission } from './lib/permission-overlap.mjs';
import { boundingBox, colorVariety, cropImage, decodePng, encodePng, isColor, isNotColor } from './lib/png.mjs';
import { CYCLES, END_OF_LIST, collectRecordingCycles, describeEnd, describeGrowth, fileNameOf, judgeSettlements, linesAfterMark, rawGrowth, readProcess, recorderLedger, recordingStory, reportRecordingCycles } from './lib/recording.mjs';
import { createReport } from './lib/report.mjs';
import { rememberRotation, restoreRotationVerified } from './lib/rotation.mjs';
import { expectedForOversizeRequest, parseSizes } from './lib/still-streams.mjs';
import { pinTestEmulator } from './lib/target.mjs';
import { createTouch } from './lib/touch.mjs';
import { frameContent, playInWebView } from './lib/video-playback.mjs';
import { FIXED_RANGE_EPSILON, classifyZoomReading, createLensLedger, judgePinchPair, parsePinchEnd, pinchInput, pinchPlan, unreadableStillStreams, zoomCheckPlan } from './lib/zoom-reading.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const argv = process.argv.slice(2);
const option = (name, fallback) => {
  const index = argv.indexOf(`--${name}`);
  return index >= 0 ? argv[index + 1] : fallback;
};
const list = (name) => (option(name, '') || '').split(',').filter(Boolean);

const appId = option('app-id') ?? readFileSync(join(here, '..', 'capacitor.config.ts'), 'utf8').match(/appId:\s*'([^']+)'/)?.[1];
const outDir = resolve(option('out', join(here, 'out', 'android-camerax')));
const port = Number(option('port', '9222'));
const only = list('only');
const skip = list('skip');
const burstLength = Number(option('burst', '30'));
const sampleSeconds = Number(option('sample-seconds', '60'));
const label = option('label', '');
const requireScene = argv.includes('--require-scene');
/** What the host activity sets for itself (a test variant of the example app); null for the app as it is. */
let hostOwned = null;
try {
  hostOwned = parseHostOwned(option('host-owned'));
} catch (error) {
  // Before anything is asked of the device.
  console.error(`android-camerax: ${error.message}`);
  process.exit(2);
}
/**
 * The one device of this run: chosen and verified here, before anything is asked of it that could
 * change it. `device` is the adb wrapper pinned to it - there is no other way to adb in this file.
 */
let target;
try {
  target = pinTestEmulator();
} catch (error) {
  console.error(`android-camerax: ${error.message}`);
  process.exit(2);
}
const { device } = target;
/** What the run verified about the device, for the checks that depend on what it is. */
const VERIFIED = { verifiedEmulator: target.emulator.verified };
const { sleep } = device;

const MAGENTA = [255, 0, 255];
const MAGENTA_CSS = 'rgb(255, 0, 255)';
const LOG_TAG = 'CameraXPreviewSession';
const BACKEND_MARKER = 'backend=camerax stage=3c';
/** The ceiling of a capture without usable size arguments: strictly fewer pixels than this. */
const DEFAULT_PIXEL_BUDGET = 2048 * 1024;
const QUALITY_MESSAGE = 'quality must be between 0 and 100';
/** A sample that has to start the analysis stream resolves within this (design revision 3, E.2). */
const COLD_SAMPLE_GATE_MS = 500;
/**
 * How far the place of a mark in the photo may be from its place in the preview, as a fraction of
 * the picture's width (horizontally) and height (vertically).
 */
const LANDMARK_TOLERANCE = 0.01;
const fileSafe = (name) => name.replace(/[^A-Za-z0-9._-]+/g, '_');
/** The recorded cases in which a photo shows more than the preview on screen; see lib/framing.mjs. */
const framingExceptions = loadExceptions(join(here, 'expected-changes', 'android-camerax-framing-exceptions.json'));

/**
 * Everything the run changes about the device is registered here before it is changed, and put back
 * from here: at the end of a check, at the end of the run and when a signal ends it (lib/cleanup.mjs).
 */
const cleanup = createCleanup();

mkdirSync(outDir, { recursive: true });
const report = createReport({ kind: 'android-camerax', title: `Example app — Android CameraX backend checks${label ? ` (${label})` : ''}` });
let info;
try {
  info = device.deviceInfo();
} catch (error) {
  // Nothing has been written to the device yet.
  console.error(`android-camerax: ${error.message}`);
  process.exit(2);
}
const deviceKey = `api${info.sdk}-${info.widthPx}x${info.heightPx}-${info.densityDpi}dpi`;
const measurements = {};

let page;
let harness;
let environment;
/**
 * Where the WebView is in a screenshot and which rows the system draws on, per display rotation
 * (0 = portrait, 1 = landscape, 3 = reverse landscape). Taken once, before any preview exists: a preview in front of the
 * page would be mistaken for something the system drew.
 */
const frames = {};
let frame;

// ------------------------------------------------------------------ app, screen and log helpers

async function attach() {
  await device.forwardWebView(appId, port);
  page = await connect(port, { urlPattern: /localhost/ });
  // The connection goes through the forwarded port to whatever answers as the serial, without
  // passing adb again. Before the page behind it is asked or told anything: still the instance?
  device.verifyInstance();
  harness = await attachHarness(page);
  await harness.setPolling(false);
  await harness.setAutoStop(false);
  environment = await harness.environment();
}

/** Finds the WebView and the rows the system draws on, in a screenshot of a one-colour page. */
async function calibrate() {
  await harness.setChromeHidden(true);
  await harness.setBackdrop(MAGENTA_CSS);
  await waitForBackdrop(page, true);
  await sleep(700);
  const image = decodePng(device.screenshot());
  const box = boundingBox(image, isColor(MAGENTA, 24), 2);
  const rows = new Set();
  if (box) {
    const backdrop = isColor(MAGENTA, 24);
    for (let y = box.top; y <= box.bottom; y++) {
      for (let x = box.left; x <= box.right; x += 2) {
        if (!backdrop(image.at(x, y))) {
          rows.add(y);
          break;
        }
      }
    }
  }
  await harness.setBackdrop(null);
  await harness.setChromeHidden(false);
  return { box, rows };
}

async function screenshot(name, { backdrop = null } = {}) {
  await harness.setChromeHidden(true);
  await harness.setBackdrop(backdrop);
  // The page renders the change when it next gets to it; on a busy device that can take longer
  // than the pause below, and a screenshot taken before then measures nothing.
  await waitForBackdrop(page, backdrop !== null);
  await sleep(700);
  const bytes = device.screenshot();
  await harness.setBackdrop(null);
  await harness.setChromeHidden(false);
  writeFileSync(join(outDir, `${name}.png`), bytes);
  return decodePng(bytes);
}

/**
 * The native preview's rectangle in screenshot pixels, measured against a one-colour page. Works
 * only for a preview in front of the page (toBack: false): behind the page it is covered.
 */
async function measurePreview(name, calibration = frame) {
  const image = await screenshot(name, { backdrop: MAGENTA_CSS });
  const { box, rows } = calibration;
  const candidates = {
    width: image.width,
    height: image.height,
    at: (x, y) => (x < box.left || x > box.right || y < box.top || y > box.bottom || rows.has(y) ? MAGENTA : image.at(x, y)),
  };
  const measured = boundingBox(candidates, isNotColor(MAGENTA, 24), 2);
  lastShot = { name, box: measured, image, calibration };
  return measured;
}

/** The screenshot the preview rectangle was last measured in: what the preview showed then. */
let lastShot = null;

/**
 * A screenshot of a preview that lies BEHIND the page (toBack: true), as the BOSS811 application
 * uses it: the page is made transparent and its controls are hidden. The rectangle cannot be
 * measured in such a screenshot, so the one measured for the same options in front of the page is
 * used; that the two sessions have the same rectangle is checked from what they logged.
 */
async function screenshotBehindPage(name, box, calibration = frame) {
  const image = await screenshot(name);
  lastShot = { name, box, image, calibration };
  return lastShot;
}

/** The rows of a preview rectangle that the system draws on, as bands in fractions of its height. */
function systemBands({ box, calibration }) {
  const rows = [...calibration.rows].filter((y) => y >= box.top && y <= box.bottom).sort((a, b) => a - b);
  const bands = [];
  for (const y of rows) {
    const last = bands.at(-1);
    if (last && y - last.end <= 3) {
      last.end = y;
    } else {
      bands.push({ start: y, end: y });
    }
  }
  const pad = 0.004;
  return bands.map((band) => ({ top: (band.start - box.top) / box.height - pad, bottom: (band.end + 1 - box.top) / box.height + pad }));
}

/**
 * The pixels of a JPEG as they are encoded. The WebView decodes them; the EXIF segment is removed
 * first, so that the decoder cannot turn the picture by itself - the orientation is applied here,
 * from the tag this script read.
 */
async function decodeJpeg(bytes) {
  const png = await page.evaluate(`(async () => {
    const binary = atob(${JSON.stringify(withoutExif(bytes).toString('base64'))});
    const data = new Uint8Array(binary.length);
    for (let index = 0; index < binary.length; index++) {
      data[index] = binary.charCodeAt(index);
    }
    const bitmap = await createImageBitmap(new Blob([data], { type: 'image/jpeg' }));
    const canvas = document.createElement('canvas');
    canvas.width = bitmap.width;
    canvas.height = bitmap.height;
    canvas.getContext('2d').drawImage(bitmap, 0, 0);
    const url = canvas.toDataURL('image/png');
    return url.slice(url.indexOf(',') + 1);
  })()`);
  return decodePng(Buffer.from(png, 'base64'));
}

/**
 * Compares the preview in the last measured screenshot with a photo taken right after it: the marks
 * of the test scene must be at the same places in both. Keeps the pair - the preview as a PNG next
 * to the photo's JPEG - and the bounds and result as JSON.
 *
 * The front camera's preview is a mirror image. Its normalised photo is mirrored the same way; its
 * EXIF-preserving photo holds the sensor's pixels, which are not mirrored, so that photo is compared
 * after mirroring it - and the unmirrored one must then fail, which the controls check.
 *
 * @returns {Promise<boolean|null>} whether the photo matched; null when there was no scene to compare
 */
async function landmarks(t, name, capture, { front = false, exifPreserving = true, id = `${name}/landmarks`, what = name, shot = lastShot, origin = { x: 0, y: 0 }, picture = 'photo', bound = null } = {}) {
  const title = `${what}: the scene's marks are at the same places in the preview on screen and in the whole ${picture} as displayed, within ${LANDMARK_TOLERANCE * 100} % of its width and height; the same ${picture} mirrored, upside down, shifted by 5 % or enlarged by 8 % is rejected`;
  if (!shot?.box || (!capture?.decoded && (!capture?.bytes || capture.image?.format !== 'jpeg'))) {
    t.check({ id, title, pass: false, actual: { reason: 'no preview rectangle or no JPEG to compare', outcome: capture?.record?.outcome, error: capture?.record?.error } });
    return false;
  }
  const stem = `${t.id}-${fileSafe(name)}`;
  const preview = cropImage(shot.image, shot.box);
  writeFileSync(join(outDir, `${stem}-preview.png`), encodePng(preview));
  const previewMarks = findMarks(preview);
  if (previewMarks.length < 3) {
    const reason = `the preview does not show the test scene (${previewMarks.length} marks found): start the emulator with -camera-back imagefile:<scene> -camera-front imagefile:<scene>, the scene written by e2e/camera-scene.mjs`;
    if (requireScene) {
      t.check({ id, title, pass: false, actual: { reason } });
      return false;
    }
    t.skip({ id, title, reason });
    return null;
  }

  // A frame of a recording comes decoded, as the player shows it; a photo is decoded here.
  const encoded = capture.decoded ?? (await decodeJpeg(capture.bytes));
  const shown = oriented(encoded, capture.image.orientation ?? 1);
  const mirrorOfPreview = front && exifPreserving;
  const photoMarks = findMarks(mirrorOfPreview ? mirrored(shown) : shown);
  const bands = systemBands(shot);
  const options = { tolerance: LANDMARK_TOLERANCE, bands };
  const decodedAsInspected = encoded.width === capture.image.encodedWidth && encoded.height === capture.image.encodedHeight;

  // Where the rectangle the plugin laid out is on screen, against the preview that is visible
  // there. Normally the two coincide and the whole photo is compared. A rectangle that reaches
  // beyond what is visible is accepted only as a recorded exception (lib/framing.mjs).
  // The rectangle is the one of the session the screenshot was taken of: the caller says which,
  // when the session has bound anew since.
  const laidOut = size((bound ?? boundLine()).R);
  const density = info.densityDpi / 160;
  let overflow = null;
  let framing = { kind: 'whole' };
  if (laidOut) {
    const onScreen = {
      left: shot.calibration.box.left + Math.trunc(origin.x * density),
      top: shot.calibration.box.top + Math.trunc(origin.y * density),
      width: laidOut.width,
      height: laidOut.height,
    };
    overflow = overflowOf(onScreen, shot.box);
    framing = classifyFraming({ deviceKey, caseId: t.id, name, rectangle: laidOut, visible: { width: shot.box.width, height: shot.box.height }, overflow }, framingExceptions);
  }

  // The whole photo against the whole visible preview: always computed, always reported.
  const whole = compareWithControls(previewMarks, photoMarks, options);
  const wholePass = whole.pass && whole.controlsRejected && decodedAsInspected;
  const displaced = whole.unmatched.filter((entry) => entry.in === 'preview' && entry.nearestInPicture).map((entry) => entry.nearestInPicture.distance);
  const summary = {
    relation:
      picture === 'sample'
        ? mirrorOfPreview
          ? 'the sample mirrored (front camera: the preview is a mirror image, a sample is not)'
          : 'the sample as it is'
        : picture === 'video frame'
          ? mirrorOfPreview
            ? 'the frame mirrored (front camera: the preview is a mirror image, the recording is not)'
            : 'the frame as it is played'
          : mirrorOfPreview
          ? 'the photo mirrored (front camera, EXIF-preserving: the preview is a mirror image, the photo is not)'
          : 'the photo as displayed',
    marksCompared: whole.compared,
    worstDistance: whole.worst,
    meanDistance: whole.mean,
    tolerance: LANDMARK_TOLERANCE,
    unmatched: whole.unmatched.slice(0, 4),
    unmatchedCount: whole.unmatched.length,
    largestDisplacementOfAnUnmatchedMark: displaced.length > 0 ? Math.max(...displaced) : null,
    controls: whole.controls,
    preview: [preview.width, preview.height],
    photoAsDisplayed: [shown.width, shown.height],
    rectangleLaidOut: laidOut && [laidOut.width, laidOut.height],
    rectangleBeyondThePreviewPx: overflow,
    orientation: capture.image.orientation ?? null,
  };
  const record = {
    preview: { file: `${stem}-preview.png`, screenshot: `${shot.name}.png`, boundsInScreenshot: shot.box, systemBands: bands, marks: previewMarks.length },
    photo: { file: capture.file ?? `${stem}.jpg`, encoded: [encoded.width, encoded.height], exifOrientation: capture.image.orientation ?? null, displayed: [shown.width, shown.height], mirroredForComparison: mirrorOfPreview, marks: photoMarks.length },
    framing: { kind: framing.kind, rectangleLaidOut: laidOut && [laidOut.width, laidOut.height], rectangleBeyondThePreviewPx: overflow, exception: framing.exception?.id ?? null, reason: framing.reason ?? null },
    wholePhoto: whole,
  };
  const measurement = { case: t.id, name, picture, framing: framing.kind === 'known-exception' ? framing.exception.id : framing.kind, wholePhotoMatches: wholePass, compared: whole.compared, worst: whole.worst, mean: whole.mean, preview: summary.preview, photo: summary.photoAsDisplayed, orientation: summary.orientation, mirroredForComparison: mirrorOfPreview, rectangleBeyondThePreviewPx: overflow };
  let pass;

  if (framing.kind === 'whole') {
    pass = wholePass;
    t.check({ id, title, pass, actual: summary });
  } else if (framing.kind === 'unexpected') {
    // A clipping nobody recorded: it fails, whatever the comparison of the visible part would say.
    pass = false;
    t.check({ id, title, pass, actual: { reason: framing.reason, ...summary } });
  } else {
    // The recorded exception. The whole photo does not match the preview here, and that is
    // reported under the decision the exception names - not passed over. What is checked instead
    // is that the visible preview matches the part of the photo that corresponds to it, and that
    // the same part taken at the opposite edge, or for twice the overflow, does not.
    const exception = framing.exception;
    const edges = Object.entries(exception.overflowPx).filter(([, px]) => px > 0).map(([edge, px]) => `${px} px at the ${edge}`).join(', ');
    t.check({
      id,
      title,
      pass: wholePass,
      actual: {
        ...summary,
        recordedException: { id: exception.id, decision: exception.decision, overflow: edges, shareOfTheRectangle: { width: (laidOut.width - shot.box.width) / laidOut.width, height: (laidOut.height - shot.box.height) / laidOut.height } },
      },
    });
    if (wholePass) {
      t.check({
        id: `${id}-exception-not-observed`,
        title: `${what}: the recorded exception ${exception.id} says that the whole photo differs from the preview here`,
        pass: false,
        actual: 'the whole photo matched the preview although the rectangle was measured as reaching beyond it',
      });
    } else {
      report.markChanged(`${t.id}/${id}`, exception.decision);
    }

    const part = framing.part;
    const opposite = { left: 1 - part.right, top: 1 - part.bottom, right: 1 - part.left, bottom: 1 - part.top };
    const doubled = { left: 2 * part.left, top: 2 * part.top, right: 1 - 2 * (1 - part.right), bottom: 1 - 2 * (1 - part.bottom) };
    const visible = compareWithControls(previewMarks, marksInPart(photoMarks, part), options);
    const atTheOppositeEdge = compareMarks(previewMarks, marksInPart(photoMarks, opposite), options);
    const withTwiceTheOverflow = compareMarks(previewMarks, marksInPart(photoMarks, doubled), options);
    pass = visible.pass && visible.controlsRejected && decodedAsInspected && !atTheOppositeEdge.pass && !withTwiceTheOverflow.pass;
    t.check({
      id: `${id}-visible-region`,
      title: `${what}: recorded exception ${exception.id} (${exception.decision}) - the rectangle reaches ${edges} beyond the window; the preview on screen matches the part of the photo that corresponds to it, within ${LANDMARK_TOLERANCE * 100} %, and does not match that part taken at the opposite edge or for twice the overflow`,
      pass,
      actual: {
        marksCompared: visible.compared,
        worstDistance: visible.worst,
        meanDistance: visible.mean,
        unmatched: visible.unmatched.slice(0, 4),
        controls: visible.controls,
        partOfThePhoto: part,
        oppositeEdgeMatches: atTheOppositeEdge.pass,
        twiceTheOverflowMatches: withTwiceTheOverflow.pass,
        wholePhotoMatches: wholePass,
      },
    });
    record.visibleRegion = { part, result: visible, oppositeEdgeMatches: atTheOppositeEdge.pass, twiceTheOverflowMatches: withTwiceTheOverflow.pass };
    Object.assign(measurement, { visibleRegionMatches: pass, visibleCompared: visible.compared, visibleWorst: visible.worst });
  }

  writeFileSync(join(outDir, `${stem}-landmarks.json`), `${JSON.stringify(record, null, 1)}\n`);
  (measurements.landmarks ??= []).push({ ...measurement, pass });
  return pass;
}

/** The rotation the display has now: 0, 1, 2 or 3 (quarter turns), or null when it cannot be read. */
function displayRotation() {
  const text = device.tryShell('dumpsys window displays | grep -m1 -o "mRotation=[0-9]"').replace(/\D/g, '');
  return text === '' ? null : Number(text);
}

async function rotateTo(rotation) {
  device.shell(`settings put system user_rotation ${rotation}`);
  const wantLandscape = rotation === 1 || rotation === 3;
  for (let attempt = 0; attempt < 30; attempt++) {
    await sleep(200);
    const size = await page.evaluate('({ width: window.innerWidth, height: window.innerHeight })');
    if (size.width > size.height === wantLandscape) {
      break;
    }
  }
  await sleep(1800);
}

/** Every line the backend has logged so far, oldest first. */
function backendLog() {
  return device
    .adbRaw(['logcat', '-d', '-v', 'time', '-s', `${LOG_TAG}:V`])
    .toString('utf8')
    .split('\n')
    .filter((line) => line.includes(LOG_TAG));
}

/** The lines that tell when each recorder was created, ended and released, the backend's and CameraX's own. */
const recorderLog = () => device.adbRaw(['logcat', '-d', '-v', 'time', '-s', `${LOG_TAG}:V`, 'Recorder:D']).toString('utf8').split('\n');

const lastLine = (pattern) => backendLog().filter((line) => pattern.test(line)).at(-1) ?? null;

/** Reads `key=value` fields of one log line; a value runs to the next ` key=` or the end. */
function fields(line) {
  const result = {};
  if (!line) {
    return result;
  }
  const text = line.slice(line.indexOf(`${LOG_TAG}`));
  const pattern = /(\w+)=((?:\([^)]*\)-\([^)]*\))|\[[^\]]*\]|\S+)/g;
  for (let match = pattern.exec(text); match; match = pattern.exec(text)) {
    // "crop" appears once per stream; keep them apart by the stream named just before.
    const key = match[1] === 'crop' && result.lastStream ? `${result.lastStream}Crop` : match[1];
    if (['preview', 'still', 'analysis', 'stream', 'source'].includes(match[1])) {
      result.lastStream = match[1];
    }
    if (!(key in result)) {
      result[key] = match[2];
    }
  }
  delete result.lastStream;
  return result;
}

const size = (text) => {
  const match = /^(\d+)x(\d+)$/.exec(text ?? '');
  return match ? { width: Number(match[1]), height: Number(match[2]) } : null;
};
const rect = (text) => {
  const match = /^\((-?\d+), (-?\d+)\)-\((-?\d+), (-?\d+)\)$/.exec(text ?? '');
  return match ? { left: Number(match[1]), top: Number(match[2]), width: Number(match[3]) - Number(match[1]), height: Number(match[4]) - Number(match[2]) } : null;
};
const boundLine = () => fields(lastLine(/ bound g=/));
const captureLine = () => fields(lastLine(/ capture \d+ g=/));
const sampleLine = () => lastLine(/ sample \d+ g=/);
/** The times the backend logged for a sample: admission to frame, copy, encode, admission to delivery. */
function sampleTimes(line) {
  const match = /ms\[frame=(-?\d+) copy=(\d+) encode=(\d+) total=(\d+)\]/.exec(line ?? '');
  return match ? { frame: Number(match[1]), copy: Number(match[2]), encode: Number(match[3]), total: Number(match[4]) } : null;
}
const countLines = (pattern) => backendLog().filter((line) => pattern.test(line)).length;
const within = (actual, wanted, fraction) => actual !== null && Math.abs(actual - wanted) <= wanted * fraction;
const aspectOf = (image) => (image?.displayWidth ? image.displayWidth / image.displayHeight : null);

/** How far the frame must be turned clockwise, from the sensor orientation and the display rotation. */
const frameRotation = (sensor, displayDegrees, front) => (front ? (sensor + displayDegrees) % 360 : (sensor - displayDegrees + 360) % 360);
const exifCodeFor = (degrees) => ({ 0: 1, 90: 6, 180: 3, 270: 8 })[degrees];

function memory() {
  const text = device.tryShell(`dumpsys meminfo ${appId}`);
  const number = (pattern) => {
    const match = pattern.exec(text);
    return match ? Number(match[1]) : null;
  };
  return {
    javaHeapKb: number(/Java Heap:\s+(\d+)/),
    nativeHeapKb: number(/Native Heap:\s+(\d+)/),
    graphicsKb: number(/Graphics:\s+(\d+)/),
    totalPssKb: number(/TOTAL PSS:\s+(\d+)/) ?? number(/TOTAL:\s+(\d+)/),
  };
}

// ------------------------------------------------------------------ controls: log marks, touches, pixels

let marks = 0;
/** Writes a line of its own to the device log; what the backend logs afterwards comes after it. */
function logMark() {
  const mark = `runner-mark-${process.pid}-${++marks}`;
  device.shell(`log -t ${LOG_TAG} ${mark}`);
  return mark;
}

/**
 * The backend's lines since a mark, oldest first. A mark that is no longer in the device log is an
 * error: "nothing was logged since" must never be read from a log that has lost its beginning.
 */
function logSince(mark, pattern = /./) {
  const after = linesAfterMark(backendLog(), mark);
  if (after === null) {
    throw new Error(`the log mark ${mark} is gone from the device log; what was logged after it cannot be told`);
  }
  return after.filter((line) => pattern.test(line));
}

/** Waits for a line after the mark; null when the backend has not logged one within the time. */
async function awaitLog(mark, pattern, timeoutMs = 5000) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    const line = logSince(mark, pattern).at(-1);
    if (line || Date.now() > deadline) {
      return line ?? null;
    }
    await sleep(150);
  }
}

// Whether the device is an emulator is the fact the run verified at its start, not a second reading.
const touch = createTouch(device, { width: info.widthPx, height: info.heightPx }, { emulator: target.emulator.verified });
/** The zoom range each lens was measured with, so that two measurements that contradict each other are seen. */
const lensLedger = createLensLedger();
/**
 * What one pinch INSIDE the preview of a session with enableZoom told the run: every line it
 * logged is judged, and the verdict is entered in the history of the lens. Every such pinch of the
 * run goes through here - the outward pinch and the pinch back in front of the page and behind it,
 * the one zoom-kept starts from, and the one before a large request - so that a lens which zoomed
 * in one of them and is "fixed" in another is seen, whichever came first.
 *
 * @param {string} where which pinch, for the message when two of them contradict each other
 * @param {{ kind: string, reason: string|null }} input pinchInput(): whether a pinch can be sent
 * @param {object|null} box the preview rectangle the pinch was aimed at
 * @param {{ pinch: Array<object|null> }|null} observed what gesture() read; null when no pinch was sent
 */
const readPinch = (where, input, box, observed) => lensLedger.note('rear', where, classifyZoomReading({ input, box, readings: observed?.pinch ?? null }));
/** A point of the page, in CSS pixels, as a point of the display. */
const pagePoint = (x, y) => ({ x: frame.box.left + x * environment.devicePixelRatio, y: frame.box.top + y * environment.devicePixelRatio });
/** A point of a rectangle measured in a screenshot, by fractions of its width and height. */
const inBox = (box, fx, fy) => ({ x: box.left + box.width * fx, y: box.top + box.height * fy });

function focusRequest(line) {
  const match = / focus g(\d+) at view (-?\d+),(-?\d+) of (\d+)x(\d+) (requested|not requested)/.exec(line ?? '');
  return match ? { generation: Number(match[1]), x: Number(match[2]), y: Number(match[3]), width: Number(match[4]), height: Number(match[5]), requested: match[6] === 'requested' } : null;
}

/** One gesture, and what the backend logged because of it. */
async function gesture(act, { settleMs = 900 } = {}) {
  const mark = logMark();
  await act();
  await sleep(settleMs);
  const lines = logSince(mark);
  return {
    focus: lines.filter((line) => / focus g\d+ at view /.test(line)).map(focusRequest),
    focusAnswers: lines.filter((line) => / focus g\d+ (completed|not completed)/.test(line)).map((line) => line.replace(/^.* focus g\d+ /, '')),
    // Read by lib/zoom-reading.mjs: a line whose numbers cannot be used is kept and marked, not dropped.
    pinch: lines.filter((line) => / pinch ended on /.test(line)).map(parsePinchEnd),
    zoomRequests: lines.filter((line) => / zoom g\d+ pinch ratio=/.test(line)).length,
  };
}

const tapAt = (point) => gesture(() => touch.tap(point.x, point.y));
const pinchAt = (center, fromSpan, toSpan) => gesture(() => touch.pinch({ center, fromSpan, toSpan, steps: 8 }), { settleMs: 1200 });
/** Whether a focus request was logged for the point of the rectangle that was tapped, within 4 px. */
const focusedAt = (requests, box, fx, fy) =>
  requests.length === 1 &&
  Math.abs(requests[0].x - box.width * fx) <= 4 &&
  Math.abs(requests[0].y - box.height * fy) <= 4 &&
  Math.abs(requests[0].width - box.width) <= 2 &&
  Math.abs(requests[0].height - box.height) <= 2;

/**
 * A panel of the page's own making for the touch cases: a button, a text field and enough content
 * to scroll, at a fixed place given in CSS pixels. It is ordinary HTML in the app's WebView; what a
 * real touch does to it is what it would do to any page.
 */
async function installProbe(rect) {
  await page.evaluate(`(() => {
    document.getElementById('cph-touch-probe')?.remove();
    const probe = document.createElement('div');
    probe.id = 'cph-touch-probe';
    probe.style.cssText = 'position:fixed;left:${rect.left}px;top:${rect.top}px;width:${rect.width}px;height:${rect.height}px;z-index:2147483647;overflow-y:auto;background:rgba(255,255,255,0.88);touch-action:pan-y;box-sizing:border-box';
    probe.innerHTML = '<button id="cph-probe-button" type="button" style="display:block;width:100%;height:56px">probe button</button>' +
      '<input id="cph-probe-input" type="text" style="display:block;width:100%;height:48px;box-sizing:border-box">' +
      '<div style="height:1600px"></div>';
    document.body.appendChild(probe);
    if (!window.__cphProbe) {
      window.__cphProbe = { clicks: 0, pageClicks: [] };
      document.addEventListener('click', (event) => window.__cphProbe.pageClicks.push({ x: Math.round(event.clientX), y: Math.round(event.clientY) }), true);
    }
    window.__cphProbe.clicks = 0;
    window.__cphProbe.pageClicks.length = 0;
    probe.querySelector('button').addEventListener('click', () => { window.__cphProbe.clicks += 1; });
  })()`);
  await sleep(300);
}

const probeState = () =>
  page.evaluate(`(() => {
    const probe = document.getElementById('cph-touch-probe');
    if (!probe) {
      return null;
    }
    const input = probe.querySelector('input');
    return { clicks: window.__cphProbe.clicks, pageClicks: window.__cphProbe.pageClicks.slice(), scrollTop: Math.round(probe.scrollTop), inputFocused: document.activeElement === input, value: input.value, documentHasFocus: document.hasFocus() };
  })()`);

async function removeProbe() {
  await page.evaluate(`(() => { document.activeElement?.blur?.(); document.getElementById('cph-touch-probe')?.remove(); })()`);
  await sleep(500);
}

/** The middle of an element of the page, as a point of the display; null when there is none. */
async function elementPoint(selector, { fx = 0.5, fy = 0.5 } = {}) {
  const at = await page.evaluate(`(() => {
    const element = document.querySelector(${JSON.stringify(selector)});
    if (!element) {
      return null;
    }
    const r = element.getBoundingClientRect();
    return r.width > 0 && r.height > 0 ? { x: r.left + r.width * ${fx}, y: r.top + r.height * ${fy} } : null;
  })()`);
  return at && pagePoint(at.x, at.y);
}

const insideBox = (box, point) => point.x >= box.left && point.x <= box.right && point.y >= box.top && point.y <= box.bottom;

/** A plugin call made straight through the bridge: for arguments the app's own form would never send. */
const rawCall = (method, args) =>
  page.evaluate(
    `(async () => {
      const call = window.Capacitor.nativePromise('CameraPreview', ${JSON.stringify(method)}, ${JSON.stringify(args)});
      const unsettled = new Promise((resolve) => setTimeout(() => resolve({ outcome: 'unsettled' }), 5000));
      return Promise.race([call.then(() => ({ outcome: 'resolved' }), (error) => ({ outcome: 'rejected', error: String(error?.message ?? error) })), unsettled]);
    })()`,
    { timeoutMs: 10_000 },
  );

/** The orientation the activity on top asks for, as the system reports it; null when it does not say. */
const requestedOrientation = () => /mCurrentAppOrientation=(\w+)/.exec(device.tryShell('dumpsys activity activities | grep -m1 mCurrentAppOrientation'))?.[1] ?? null;

/**
 * The WebView's own background: what a screenshot shows when the page is transparent and nothing is
 * behind it. The rows the system draws on - the status bar's clock and icons, the gesture handle -
 * are left out of the colour and of the count of distinct colours alike: they are not the WebView's,
 * and a sample on the edge of a clock digit made a white page count three colours instead of two.
 */
async function webViewBackground(name) {
  const image = await screenshot(name);
  return { color: meanColor(image, frame.box, { inset: 4, skipRows: frame.rows, step: 8 }).color.map(Math.round), distinctColours: colorVariety(image, frame.box, 24, { skipRows: frame.rows }) };
}

/** Leaves the app by HOME and comes back; resolves when the preview is ready again (or not, after 6 s). */
async function leaveAndReturn() {
  device.shell('input keyevent KEYCODE_HOME');
  await sleep(1500);
  device.launch(appId);
  const samples = await harness.sampleReadiness(24, 250);
  await sleep(300);
  return samples.some((sample) => sample.value === true);
}

// ------------------------------------------------------------------ cases

const cases = [];
const defineCase = (id, title, run) => cases.push({ id, title, run });
const FULL = { toBack: true };

function context(id) {
  return {
    id,
    check: (check) => report.check({ type: 'camerax', ...check, id: `${id}/${check.id}` }),
    skip: (entry) => report.skip({ type: 'camerax', ...entry, id: `${id}/${entry.id}` }),
    note: (text) => report.note(`${id}: ${text}`),
    /** One plugin call; an image result is read from its bytes on the host and kept as a file. */
    async call(name, method, args) {
      return this.adopt(name, await harness.call(method, args));
    },
    /** The same for a call record that was obtained another way. */
    async adopt(name, record) {
      let image = null;
      let bytes = null;
      if (record.image) {
        bytes = await harness.imageBytes(record.id);
        if (bytes) {
          image = inspectImage(bytes);
          writeFileSync(join(outDir, `${id}-${name.replace(/[^A-Za-z0-9._-]+/g, '_')}.${extensionFor(image.format)}`), bytes);
        }
      }
      return { record, image, bytes };
    },
    async start(args) {
      const record = await harness.call('start', args);
      if (record.outcome !== 'resolved') {
        throw new Error(`start(${JSON.stringify(args)}) ${record.outcome}: ${record.error}`);
      }
      return record;
    },
    stop: () => harness.call('stop'),
  };
}

defineCase('backend', 'The CameraX backend is the one that runs (CX-03)', async (t) => {
  await t.start({ position: 'rear', ...FULL });
  const marker = lastLine(new RegExp(`session created ${BACKEND_MARKER}`));
  t.check({
    id: 'marker',
    title: `Starting the preview logs "${BACKEND_MARKER}"`,
    pass: marker !== null,
    actual: marker?.trim() ?? null,
  });
  const bound = boundLine();
  t.check({
    id: 'bound',
    title: 'The session logs what it bound: use-case set, rectangle, streams and crops',
    pass: !!bound.configuration && !!size(bound.preview) && !!size(bound.still) && !!rect(bound.stillCrop),
    actual: bound,
  });
  measurements.installed = {
    path: device.tryShell(`pm path ${appId}`),
    sha256: device.tryShell(`sha256sum $(pm path ${appId} | head -1 | cut -d: -f2) 2>/dev/null`).split(/\s+/)[0] || null,
    version: device.tryShell(`dumpsys package ${appId} | grep -m2 -E "versionName|lastUpdateTime"`).replace(/\s+/g, ' '),
  };
  await t.stop();
});

defineCase('screenshot-at-resolve', 'The preview shows camera content when start() resolves (GEN-I07)', async (t) => {
  const started = await t.start({ position: 'rear', ...FULL });
  // As soon as the call has resolved: no settling time, the page hidden and left transparent.
  await harness.setChromeHidden(true);
  const bytes = device.screenshot();
  await harness.setChromeHidden(false);
  writeFileSync(join(outDir, 'screenshot-at-resolve.png'), bytes);
  const variety = colorVariety(decodePng(bytes), frame.box);
  t.check({
    id: 'content',
    title: 'A screenshot taken right after start() resolved shows a camera image, not a blank rectangle',
    pass: variety >= 8,
    actual: { distinctColours: variety, startMs: started.durationMs },
  });
  const ready = await harness.call('isCameraStarted');
  t.check({ id: 'ready', title: 'isCameraStarted() is true once start() has resolved', pass: ready.result?.value === true, actual: ready.result });
  await t.stop();
});

/** Camera1 baseline sizes of the same configuration, from the recorded snapshot; reported, never compared. */
function baselineSize(caseId) {
  try {
    const snapshot = JSON.parse(readFileSync(join(here, 'baseline', `android-${deviceKey}.json`), 'utf8'));
    return snapshot[caseId]?.capture?.image?.encoded ?? null;
  } catch {
    return null;
  }
}

defineCase('size-default', 'A capture without size arguments (SIZE-E01)', async (t) => {
  const table = [];
  for (const position of ['rear', 'front']) {
    for (const exifPreserving of [true, false]) {
      for (const storeToFile of [false, true]) {
        const name = `${position}-${exifPreserving ? 'exif' : 'normalised'}-${storeToFile ? 'file' : 'base64'}`;
        await t.start({ position, toBack: false, storeToFile, disableExifHeaderStripping: exifPreserving });
        const box = await measurePreview(`size-default-${name}-rect`);
        const capture = await t.call(name, 'capture', {});
        const { record, image } = capture;
        const logged = captureLine();
        const bound = boundLine();
        const pixels = image ? image.encodedWidth * image.encodedHeight : null;
        const wanted = box ? box.width / box.height : null;
        t.check({
          id: `${name}/under-ceiling`,
          title: `${name}: the picture has fewer than ${DEFAULT_PIXEL_BUDGET} pixels`,
          pass: record.outcome === 'resolved' && pixels !== null && pixels < DEFAULT_PIXEL_BUDGET,
          actual: record.error ?? { encoded: [image?.encodedWidth, image?.encodedHeight], pixels },
        });
        t.check({
          id: `${name}/aspect`,
          title: `${name}: the picture as displayed has the aspect of the preview rectangle measured on screen, within 1 %`,
          pass: wanted !== null && within(aspectOf(image), wanted, 0.01),
          actual: { rectangle: box && [box.width, box.height], displayed: [image?.displayWidth, image?.displayHeight] },
        });
        t.check({
          id: `${name}/kind`,
          title: `${name}: the result is ${storeToFile ? 'a file path' : 'base64 data'} and a JPEG ${exifPreserving ? 'with' : 'without'} an EXIF block`,
          pass: image?.format === 'jpeg' && record.image?.classification.detected.kind === (storeToFile ? 'file' : 'base64') && image.hasExif === exifPreserving,
          actual: { kind: record.image?.classification.detected.kind, format: image?.format, hasExif: image?.hasExif },
        });
        await landmarks(t, name, capture, { front: position === 'front', exifPreserving });
        const camera1 = baselineSize({ 'rear-exif-base64': 'A', 'rear-normalised-base64': 'B', 'front-exif-base64': 'C', 'front-normalised-base64': 'D', 'rear-exif-file': 'G' }[name]);
        table.push({ name, stream: logged.stream ?? bound.still, crop: logged.crop, encoded: image && `${image.encodedWidth}x${image.encodedHeight}`, camera1 });
        await t.stop();
      }
    }
  }
  measurements.defaultSizes = table;
  // A difference from Camera1 is expected and reported; only the ceiling and the shape are judged.
  t.note(`bound stream and encoded size next to the recorded Camera1 size: ${JSON.stringify(table)}`);
});

defineCase('size-arguments', 'capture() width and height (SIZE-E02 to SIZE-E05)', async (t) => {
  await t.start({ position: 'rear', toBack: false, disableExifHeaderStripping: false });
  const box = await measurePreview('size-arguments-rect');
  const wanted = box.width / box.height;
  const dims = (image) => (image ? `${image.encodedWidth}x${image.encodedHeight}` : null);
  const plain = (await t.call('none', 'capture', {})).image;

  const widthOnly = (await t.call('width-only', 'capture', { width: 640 })).image;
  const heightOnly = (await t.call('height-only', 'capture', { height: 480 })).image;
  t.check({
    id: 'one-dimension',
    title: 'capture({ width }) and capture({ height }) return the same size as capture({}) (SIZE-E02)',
    pass: !!plain && dims(widthOnly) === dims(plain) && dims(heightOnly) === dims(plain),
    actual: { none: dims(plain), widthOnly: dims(widthOnly), heightOnly: dims(heightOnly) },
  });

  // Half of the default size has exactly its aspect when both edges are even.
  const even = plain && plain.encodedWidth % 2 === 0 && plain.encodedHeight % 2 === 0;
  if (even) {
    const half = { width: plain.encodedWidth / 2, height: plain.encodedHeight / 2 };
    const exact = (await t.call('exact-aspect', 'capture', half)).image;
    t.check({
      id: 'exact-aspect',
      title: 'Both dimensions with the rectangle’s aspect and within the stream return exactly those dimensions (SIZE-E03)',
      pass: dims(exact) === `${half.width}x${half.height}`,
      actual: { requested: half, encoded: dims(exact) },
    });
  } else {
    t.skip({ id: 'exact-aspect', title: 'Both dimensions with the rectangle’s aspect return exactly those dimensions (SIZE-E03)', reason: `the default size ${dims(plain)} has an odd edge, so no smaller size has exactly its aspect` });
  }

  const fitted = await t.call('640x480', 'capture', { width: 640, height: 480 });
  const landscape = fitted.image;
  const portrait = (await t.call('480x640', 'capture', { width: 480, height: 640 })).image;
  const longEdge = landscape ? Math.max(landscape.encodedWidth, landscape.encodedHeight) : null;
  const shortEdge = landscape ? Math.min(landscape.encodedWidth, landscape.encodedHeight) : null;
  t.check({
    id: 'fit-inside',
    title: 'capture({ width: 640, height: 480 }) fits inside the box and keeps the rectangle’s aspect (SIZE-E04, shape only)',
    pass: !!landscape && longEdge <= 640 && shortEdge <= 480 && (longEdge === 640 || shortEdge === 480) && within(aspectOf(landscape), wanted, 0.02),
    actual: { encoded: dims(landscape), rectangle: [box.width, box.height] },
  });
  await landmarks(t, '640x480', fitted, {
    exifPreserving: false,
    id: 'fit-inside-landmarks',
    what: 'capture({ width: 640, height: 480 }) (SIZE-E04, content)',
  });
  t.check({
    id: 'orientation-agnostic',
    title: 'A portrait and a landscape request of the same numbers return identical dimensions (SIZE-E05)',
    pass: !!landscape && dims(landscape) === dims(portrait),
    actual: { landscape: dims(landscape), portrait: dims(portrait) },
  });

  // A request for more than the still stream holds can change the stream for the rest of the
  // session; it has a case of its own, large-request (SIZE-E06).

  const negative = (await t.call('negative', 'capture', { width: -1, height: -1 })).image;
  const zero = (await t.call('zero', 'capture', { width: 0, height: 0 })).image;
  t.check({
    id: 'zero-and-negative',
    title: 'Zero and negative dimensions behave exactly as no dimension',
    pass: !!plain && dims(negative) === dims(plain) && dims(zero) === dims(plain),
    actual: { negative: dims(negative), zero: dims(zero), none: dims(plain) },
  });
  await t.stop();
});

defineCase('large-request', 'A capture that asks for more pixels than the still stream holds (SIZE-E06, D11b)', async (t) => {
  const REQUEST = { width: 8000, height: 6000 };
  const dims = (image) => (image ? `${image.encodedWidth}x${image.encodedHeight}` : null);
  const pixelsOf = (image) => (image ? image.encodedWidth * image.encodedHeight : null);
  const rebindLines = () => countLines(/ generation g\d+ STILL_STREAM /);
  const generationLines = () => countLines(/ generation g\d+ /);
  const table = [];
  let rebound = null;
  for (const [name, rectangle] of [
    ['full', {}],
    ['square', { x: 40, y: 120, width: 200, height: 200 }],
    // A little less elongated than 16:9: a 16:9 stream loses its sides to it, a 4:3 stream of the
    // same width does not, so a camera that has both can give this rectangle more than its default.
    ['nearly-16-9', { x: 8, y: 120, width: 344, height: 200 }],
    // Upright and exactly 3:4: on an upright display a 4:3 stream shows all of itself in it. On a
    // camera with a 4:3 size above the default ceiling the large picture is then above the
    // ceiling too, and the capture without dimensions that follows has to be scaled down under it.
    ['three-by-four', { x: 40, y: 120, width: 180, height: 240 }],
  ]) {
    await t.start({ position: 'rear', toBack: false, disableExifHeaderStripping: false, ...rectangle });
    const box = await measurePreview(`large-request-${name}-rect`);
    const before = boundLine();
    const wanted = box ? box.width / box.height : null;
    const plain = await t.call(`${name}-default-before`, 'capture', {});
    // What the rule says has to happen on this camera, worked out on the host from what the
    // session logged when it bound.
    const expected = expectedForOversizeRequest({
      sizes: parseSizes(before.stillSizesOnOffer),
      rotationDegrees: Number(before.rotationDegrees),
      rectangle: size(before.R),
      bound: size(before.still),
      boundCrop: rect(before.stillCrop),
    });
    const linesBefore = rebindLines();
    const generationsBefore = generationLines();

    // The first large request; isCameraStarted() is sampled while it is pending (logged, not judged).
    const probe = await harness.callWithReadinessProbe('capture', REQUEST);
    const first = await t.adopt(`${name}-large`, probe.record);
    const firstLine = captureLine();
    const after = boundLine();
    const rebindsAfterFirst = rebindLines() - linesBefore;
    const repeat = await t.call(`${name}-large-repeat`, 'capture', REQUEST);
    const repeatLine = captureLine();
    const rebindsAfterRepeat = rebindLines() - linesBefore;
    const defaultAfter = await t.call(`${name}-default-after`, 'capture', {});
    // Every generation the session began since the first large request, for whatever reason.
    const generationsBegun = generationLines() - generationsBefore;

    const crop = rect(after.stillCrop);
    const turned = [90, 270].includes(Number(after.rotationDegrees));
    const visible = crop && (turned ? `${crop.height}x${crop.width}` : `${crop.width}x${crop.height}`);
    const longEdge = first.image ? Math.max(first.image.encodedWidth, first.image.encodedHeight) : null;
    const shortEdge = first.image ? Math.min(first.image.encodedWidth, first.image.encodedHeight) : null;
    const row = {
      name,
      rectangle: before.R,
      sizesOnOffer: before.stillSizesOnOffer,
      defaultStream: before.still,
      defaultCrop: before.stillCrop,
      defaultPicture: dims(plain.image),
      expected: expected.rebind ? `rebind to ${expected.to.width}x${expected.to.height} (counted on for ${expected.usable.width}x${expected.usable.height})` : 'no rebind: no size on offer can be counted on for more of this rectangle',
      rebindsAfterFirst,
      rebindsAfterRepeat,
      generationsBegun,
      streamAfter: after.still,
      cropAfter: after.stillCrop,
      generationBefore: before.g,
      generationAfter: after.g,
      largePicture: dims(first.image),
      largePixels: pixelsOf(first.image),
      repeatPicture: dims(repeat.image),
      firstCallMs: first.record.durationMs,
      repeatCallMs: repeat.record.durationMs,
      waitedForStillStreamMs: Number(firstLine.waitedForStillStreamMs),
      isCameraStartedWhilePending: probe.pendingSamples,
      defaultPictureAfter: dims(defaultAfter.image),
      defaultPixelsAfter: pixelsOf(defaultAfter.image),
      largeIsAboveTheDefaultCeiling: pixelsOf(first.image) >= DEFAULT_PIXEL_BUDGET,
      requirementAfter: firstLine.stillRequirement,
    };
    table.push(row);

    t.check({
      id: `${name}/rebinds`,
      title: `${name}: capture({ width: 8000, height: 6000 }) binds another still stream exactly when a size on offer can be counted on for more of the rectangle than the bound one shows - then once, to that size - and the repeat never does`,
      pass:
        rebindsAfterFirst === (expected.rebind ? 1 : 0) &&
        rebindsAfterRepeat === rebindsAfterFirst &&
        generationsBegun === rebindsAfterFirst &&
        (!expected.rebind || after.still === `${expected.to.width}x${expected.to.height}`) &&
        firstLine.stillRequirement === '8000x6000',
      actual: row,
    });
    t.check({
      id: `${name}/picture`,
      title: `${name}: the picture lies inside the box, has the rectangle's aspect within 2 %, is the whole visible part of the still stream that is bound afterwards - never enlarged - and has ${expected.rebind ? 'more pixels than' : 'the size of'} the default picture before; the repeat has the same size`,
      pass:
        first.record.outcome === 'resolved' &&
        !!first.image &&
        longEdge <= REQUEST.width &&
        shortEdge <= REQUEST.height &&
        wanted !== null &&
        within(aspectOf(first.image), wanted, 0.02) &&
        dims(first.image) === visible &&
        dims(repeat.image) === dims(first.image) &&
        (expected.rebind ? pixelsOf(first.image) > pixelsOf(plain.image) : dims(first.image) === dims(plain.image)),
      actual: first.record.error ?? { picture: dims(first.image), visiblePartOfTheBoundStream: visible, rectangle: box && [box.width, box.height], before: dims(plain.image), repeat: dims(repeat.image) },
    });
    if (expected.rebind) {
      const log = backendLog();
      const at = (pattern) => log.findLastIndex((line) => pattern.test(line));
      const parked = at(new RegExp(`capture parked for g${after.g}\\b`));
      const ready = at(new RegExp(`ready g${after.g}\\.`));
      const resumed = at(new RegExp(`capture resumed on g${after.g}\\b`));
      t.check({
        id: `${name}/waited`,
        title: `${name}: the call was held while the larger stream was bound and went ahead when that generation was ready - parked, ready, resumed, in this order - and the wait is logged with the capture; the repeat did not wait`,
        pass: parked >= 0 && ready > parked && resumed > ready && Number(firstLine.waitedForStillStreamMs) >= 0 && Number(repeatLine.waitedForStillStreamMs) === -1 && firstLine.g === after.g,
        actual: { order: { parked, ready, resumed }, waitedForStillStreamMs: firstLine.waitedForStillStreamMs, repeatWaited: repeatLine.waitedForStillStreamMs, firstCallMs: first.record.durationMs, isCameraStartedWhilePending: probe.pendingSamples },
      });
      rebound ??= { name, rectangle };
    } else {
      const refused = lastLine(/offers no still stream that would give more/);
      const supplied = lastLine(/asks for more than this camera supplies/);
      t.check({
        id: `${name}/reported`,
        title: `${name}: the backend logs that this camera has no still stream that would give more, without interrupting the preview, and reports the visible part and the picture size it returned instead`,
        pass:
          refused !== null &&
          supplied !== null &&
          /8000x6000/.test(supplied) &&
          !!first.image &&
          supplied.includes(`encoded ${first.image.encodedWidth}x${first.image.encodedHeight}`) &&
          firstLine.limitedByCrop === 'true' &&
          Number(firstLine.waitedForStillStreamMs) === -1 &&
          generationsBegun === 0,
        actual: { noRebind: refused?.replace(/^.*capture: /, '') ?? null, supplied: supplied?.replace(/^.*capture \d+: /, '') ?? null, limitedByCrop: firstLine.limitedByCrop, generationsBegun, isCameraStartedWhilePending: probe.pendingSamples },
      });
    }
    t.check({
      id: `${name}/default-afterwards`,
      title: `${name}: a capture without both dimensions afterwards has fewer than ${DEFAULT_PIXEL_BUDGET} pixels and the rectangle's aspect, within 2 %`,
      pass: defaultAfter.record.outcome === 'resolved' && pixelsOf(defaultAfter.image) < DEFAULT_PIXEL_BUDGET && wanted !== null && within(aspectOf(defaultAfter.image), wanted, 0.02),
      actual: defaultAfter.record.error ?? { picture: dims(defaultAfter.image), pixels: pixelsOf(defaultAfter.image), before: dims(plain.image), largePicture: dims(first.image), largePixels: pixelsOf(first.image), scaledDown: dims(defaultAfter.image) !== visible },
    });
    await landmarks(t, `${name}-large`, first, {
      exifPreserving: false,
      id: `${name}/landmarks`,
      what: `${name}: capture({ width: 8000, height: 6000 })`,
      origin: { x: rectangle.x ?? 0, y: rectangle.y ?? 0 },
    });
    await t.stop();
  }
  measurements.largeRequest = table;
  t.note(`large request per rectangle (reported; the checks above are judged): ${JSON.stringify(table)}`);

  const stopTitle = 'stop() while a capture waits for the larger still stream: the capture rejects with "camera stopped before the capture completed", stop() resolves, and a new session captures';
  if (!rebound) {
    t.skip({
      id: 'stop-during-the-wait',
      title: stopTitle,
      reason: 'no still size on offer on this device can be counted on for more of any of the four rectangles than its default stream shows, so no capture waits for a larger stream here; the instrumented tests force that wait and end it by stop, pause and destruction (CameraXStillStreamUpgradeTest, upg04)',
    });
    return;
  }
  await t.start({ position: 'rear', toBack: false, disableExifHeaderStripping: false, ...rebound.rectangle });
  // Both calls are issued in one turn of the page: the capture first, stop() right behind it.
  const both = await page.evaluate(
    `(async () => {
      const harness = window.__cameraPreviewHarness;
      const capture = harness.call('capture', ${JSON.stringify(REQUEST)});
      const stop = await harness.call('stop');
      return { capture: await capture, stop };
    })()`,
    { timeoutMs: 30_000 },
  );
  await t.start({ position: 'rear', ...FULL });
  const next = await t.call('after-stop-during-the-wait', 'capture', {});
  t.check({
    id: 'stop-during-the-wait',
    title: `${stopTitle} (rectangle ${rebound.name})`,
    pass: both.capture.outcome === 'rejected' && both.capture.error === 'camera stopped before the capture completed' && both.stop.outcome === 'resolved' && next.record.outcome === 'resolved',
    actual: { capture: both.capture.error ?? both.capture.outcome, stop: both.stop.error ?? both.stop.outcome, next: next.record.error ?? next.record.outcome },
  });
  await t.stop();
});

defineCase('footer', 'The BOSS811 footer preset: paddingBottom 56 with the height omitted (C2, content)', async (t) => {
  const table = [];
  for (const position of ['rear', 'front']) {
    for (const exifPreserving of [true, false]) {
      const name = `${position}-${exifPreserving ? 'exif' : 'normalised'}`;
      const options = { position, paddingBottom: 56, disableExifHeaderStripping: exifPreserving, disableAudio: true };

      // In front of the page, where the rectangle can be measured.
      await t.start({ ...options, toBack: false });
      const box = await measurePreview(`footer-${name}-rect`);
      const inFront = boundLine();
      const capture = await t.call(name, 'capture', { quality: 85 });
      const density = Number(inFront.density) || info.densityDpi / 160;
      const footerPx = box ? frame.box.bottom - box.bottom : null;
      t.check({
        id: `${name}/rectangle`,
        title: `${name}: the preview ends 56 dp above the bottom edge of the WebView and the photo has the rectangle's aspect, within 1 %`,
        pass: !!box && Math.abs(footerPx - 56 * density) <= 3 && within(aspectOf(capture.image), box.width / box.height, 0.01),
        actual: { rectangle: box && [box.width, box.height], footerPx, expectedFooterPx: 56 * density, displayed: [capture.image?.displayWidth, capture.image?.displayHeight], encoded: [capture.image?.encodedWidth, capture.image?.encodedHeight] },
      });
      await landmarks(t, name, capture, { front: position === 'front', exifPreserving });
      // A sample does not depend on the EXIF mode: one per camera.
      if (exifPreserving) {
        const sample = await t.call(`${position}-sample`, 'captureSample', { quality: 85 });
        t.check({
          id: `${position}-sample/rectangle`,
          title: `${position}: a sample of the footer preview has the rectangle's aspect, within 2 %, and no EXIF`,
          pass: sample.record.outcome === 'resolved' && !!box && within(aspectOf(sample.image), box.width / box.height, 0.02) && sample.image?.hasExif === false,
          actual: sample.record.error ?? { rectangle: box && [box.width, box.height], encoded: [sample.image?.encodedWidth, sample.image?.encodedHeight] },
        });
        await landmarks(t, `${position}-sample`, sample, { front: position === 'front', exifPreserving: true, picture: 'sample', what: `${position}, sample` });
      }
      await t.stop();

      // Behind the page, as the application uses it: the same rectangle, seen through the page.
      await t.start({ ...options, toBack: true });
      const behind = boundLine();
      await screenshotBehindPage(`footer-${name}-behind-page`, box);
      const captureBehind = await t.call(`${name}-behind-page`, 'capture', { quality: 85 });
      t.check({
        id: `${name}/behind-page/same-rectangle`,
        title: `${name}, toBack: true: the session logs the same rectangle and the same streams as in front of the page`,
        pass: !!behind.R && behind.R === inFront.R && behind.still === inFront.still && behind.stillCrop === inFront.stillCrop && behind.preview === inFront.preview,
        actual: { inFront: { R: inFront.R, preview: inFront.preview, still: inFront.still, stillCrop: inFront.stillCrop }, behind: { R: behind.R, preview: behind.preview, still: behind.still, stillCrop: behind.stillCrop } },
      });
      await landmarks(t, `${name}-behind-page`, captureBehind, { front: position === 'front', exifPreserving, what: `${name}, toBack: true` });
      if (exifPreserving) {
        const sampleBehind = await t.call(`${position}-sample-behind-page`, 'captureSample', { quality: 85 });
        await landmarks(t, `${position}-sample-behind-page`, sampleBehind, { front: position === 'front', exifPreserving: true, picture: 'sample', what: `${position}, sample, toBack: true` });
      }
      table.push({ name, rectangle: inFront.R, still: inFront.still, stillCrop: inFront.stillCrop, encoded: capture.image && `${capture.image.encodedWidth}x${capture.image.encodedHeight}` });
      await t.stop();
    }
  }
  measurements.footer = table;
});

defineCase('quality', 'capture() quality (Q-E01, Q-E03, D17)', async (t) => {
  for (const exifPreserving of [true, false]) {
    for (const storeToFile of [false, true]) {
      const name = `${exifPreserving ? 'exif' : 'normalised'}-${storeToFile ? 'file' : 'base64'}`;
      await t.start({ position: 'rear', ...FULL, storeToFile, disableExifHeaderStripping: exifPreserving });
      const shots = [];
      for (const [shot, args] of [
        ['20', { quality: 20 }],
        ['100', { quality: 100 }],
        ['20-again', { quality: 20 }],
        ['omitted', {}],
      ]) {
        const { image, bytes } = await t.call(`${name}-q${shot}`, 'capture', args);
        shots.push({ shot, dims: image && `${image.encodedWidth}x${image.encodedHeight}`, bytes: bytes?.length ?? null, table: bytes ? jpegDetails(bytes).luminanceTable : null });
      }
      const [low, high, lowAgain, omitted] = shots;
      const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);
      t.check({
        id: `${name}/sequence`,
        title: `${name}: 20, 100, 20, omitted in one session — same dimensions, bytes(20) < bytes(omitted) < bytes(100), the quantisation table differs between 20 and 100 and is the same for both 20s`,
        pass:
          shots.every((entry) => entry.dims && entry.dims === low.dims) &&
          low.bytes < omitted.bytes &&
          omitted.bytes < high.bytes &&
          !!low.table &&
          !same(low.table, high.table) &&
          same(low.table, lowAgain.table) &&
          !same(omitted.table, low.table) &&
          !same(omitted.table, high.table),
        actual: shots.map((entry) => ({ shot: entry.shot, dims: entry.dims, bytes: entry.bytes, firstCoefficients: entry.table?.slice(0, 4) })),
      });
      const zero = await t.call(`${name}-q0`, 'capture', { quality: 0 });
      t.check({
        id: `${name}/zero`,
        title: `${name}: quality 0 resolves a decodable JPEG (Q-E03)`,
        pass: zero.record.outcome === 'resolved' && zero.image?.format === 'jpeg' && zero.image.encodedWidth > 0 && zero.bytes.length < low.bytes,
        actual: zero.record.error ?? { dims: `${zero.image?.encodedWidth}x${zero.image?.encodedHeight}`, bytes: zero.bytes?.length },
      });
      await t.stop();
    }
  }

  await t.start({ position: 'rear', ...FULL });
  const answers = {};
  for (const quality of [101, -1, 1000]) {
    const { record } = await t.call(`out-of-range-${quality}`, 'capture', { quality });
    answers[quality] = record.outcome === 'rejected' ? record.error : record.outcome;
  }
  const after = await t.call('after-rejections', 'capture', { quality: 100 });
  t.check({
    id: 'out-of-range',
    title: `A quality outside 0–100 rejects with "${QUALITY_MESSAGE}", nothing is clamped, and the next capture works (D17)`,
    pass: Object.values(answers).every((answer) => answer === QUALITY_MESSAGE) && after.record.outcome === 'resolved',
    actual: { answers, next: after.record.outcome },
  });
  await t.stop();
});

defineCase('sample', 'captureSample(): one frame of the preview stream, cut to the rectangle and upright (D1, SMP-I06)', async (t) => {
  const table = [];
  for (const position of ['rear', 'front']) {
    for (const storeToFile of [false, true]) {
      const name = `${position}-${storeToFile ? 'store-to-file' : 'base64'}`;
      await t.start({ position, toBack: false, storeToFile });
      const box = await measurePreview(`sample-${name}-rect`);
      const bound = boundLine();
      // The first sample of the session: it has to start the analysis stream.
      const sample = await t.call(name, 'captureSample', {});
      const { record, image } = sample;
      const line = sampleLine();
      const logged = fields(line);
      const crop = rect(logged.sourceCrop);
      const turned = [90, 270].includes(Number(logged.rotationDegrees));
      const visible = crop && (turned ? `${crop.height}x${crop.width}` : `${crop.width}x${crop.height}`);
      const encoded = image && `${image.encodedWidth}x${image.encodedHeight}`;
      t.check({
        id: `${name}/kind`,
        title: `${name}: the result is base64 data${storeToFile ? ' although storeToFile is true' : ''}, a JPEG without an EXIF block`,
        pass: record.outcome === 'resolved' && image?.format === 'jpeg' && record.image?.classification.detected.kind === 'base64' && image.hasExif === false,
        actual: record.error ?? { kind: record.image?.classification.detected.kind, format: image?.format, hasExif: image?.hasExif },
      });
      t.check({
        id: `${name}/region`,
        title: `${name}: the sample is the visible region of a frame of the analysis stream, turned upright - the region the session bound for the rectangle - and is not mirrored`,
        pass: !!encoded && encoded === visible && encoded === logged.encoded && logged.sourceCrop === bound.analysisCrop && logged.source === 'analysis' && logged.mirroredBack === 'false',
        actual: { encoded, visibleRegionTurned: visible, loggedCrop: logged.sourceCrop, boundCrop: bound.analysisCrop, frame: logged.frame, frameTurnedBy: logged.rotationDegrees, source: logged.source },
      });
      t.check({
        id: `${name}/aspect`,
        title: `${name}: the sample has the aspect of the preview rectangle measured on screen, within 2 %`,
        pass: !!box && within(aspectOf(image), box.width / box.height, 0.02),
        actual: { rectangle: box && [box.width, box.height], encoded },
      });
      await landmarks(t, name, sample, { front: position === 'front', exifPreserving: true, picture: 'sample' });

      // Three more inside the window in which the stream stays active.
      const warm = [];
      for (let index = 0; index < 3; index++) {
        await sleep(150);
        const next = await harness.call('captureSample', {});
        const nextLine = sampleLine();
        warm.push({ outcome: next.outcome, callMs: next.durationMs, ...sampleTimes(nextLine), analyzerInstalledForIt: fields(nextLine).analyzerInstalledForIt });
      }
      // Longer than the idle window: the stream is released, and the next sample starts it again.
      const releasesBefore = countLines(/ analyzer released on g/);
      await sleep(3600);
      const released = countLines(/ analyzer released on g/) - releasesBefore;
      const again = await harness.call('captureSample', {});
      const againLine = sampleLine();
      table.push({
        name,
        analysis: bound.analysis,
        crop: logged.sourceCrop,
        frameTurnedBy: logged.rotationDegrees,
        encoded,
        bytes: sample.bytes?.length ?? null,
        first: { outcome: record.outcome, callMs: record.durationMs, ...sampleTimes(line), analyzerInstalledForIt: logged.analyzerInstalledForIt },
        insideTheWindow: warm,
        releasedWhileIdle: released,
        afterIdle: { outcome: again.outcome, callMs: again.durationMs, ...sampleTimes(againLine), analyzerInstalledForIt: fields(againLine).analyzerInstalledForIt },
      });
      await t.stop();
    }
  }
  measurements.samples = table;
  t.check({
    id: 'stream-started-and-released',
    title: 'The first sample of a session installs the analyzer, the samples that follow at once find it installed, it is released once after the stream has been idle, and the next sample installs it again',
    pass: table.length === 4 && table.every((row) => row.first.analyzerInstalledForIt === 'true' && row.insideTheWindow.every((entry) => entry.outcome === 'resolved' && entry.analyzerInstalledForIt === 'false') && row.releasedWhileIdle === 1 && row.afterIdle.outcome === 'resolved' && row.afterIdle.analyzerInstalledForIt === 'true'),
    actual: table.map((row) => ({ name: row.name, first: row.first.analyzerInstalledForIt, insideTheWindow: row.insideTheWindow.map((entry) => entry.analyzerInstalledForIt), releasedWhileIdle: row.releasedWhileIdle, afterIdle: row.afterIdle.analyzerInstalledForIt })),
  });
  // Two times are taken for each sample: what the backend logged from the admission of the call to
  // the delivery of its result, and what the page saw, which adds the bridge, the transfer of the
  // base64 text and the harness's own bookkeeping. The gate of the design (revision 3, E.2 and
  // SMP-I06) is on the backend's time. The page's time is what the recorded Camera1 figures are, so
  // it is reported next to them - and whenever it is above the gate that is said, not passed over.
  const cold = table.flatMap((row) => [
    { name: row.name, which: 'first of the session', backendMs: row.first.total, admissionToFrameMs: row.first.frame, pageMs: row.first.callMs, outcome: row.first.outcome },
    { name: row.name, which: 'first after an idle release', backendMs: row.afterIdle.total, admissionToFrameMs: row.afterIdle.frame, pageMs: row.afterIdle.callMs, outcome: row.afterIdle.outcome },
  ]);
  const slowForThePage = cold.filter((entry) => entry.pageMs > COLD_SAMPLE_GATE_MS);
  t.check({
    id: 'cold-within-gate',
    title: `A sample that has to start the analysis stream - the first of each session and the first after an idle release - is delivered by the backend within ${COLD_SAMPLE_GATE_MS} ms of its admission (SMP-I06)`,
    pass: cold.length === 8 && cold.every((entry) => entry.outcome === 'resolved' && Number.isFinite(entry.backendMs) && entry.backendMs <= COLD_SAMPLE_GATE_MS),
    actual: { cold, aboveTheGateAsThePageSawIt: slowForThePage.length },
  });
  measurements.coldSamples = { gateMs: COLD_SAMPLE_GATE_MS, cold, aboveTheGateAsThePageSawIt: slowForThePage };
  t.note(
    `cold samples as the page saw them: ${cold.map((entry) => entry.pageMs).join(', ')} ms; ${slowForThePage.length} of ${cold.length} above ${COLD_SAMPLE_GATE_MS} ms` +
      (slowForThePage.length > 0 ? ` (${slowForThePage.map((entry) => `${entry.name}, ${entry.which}: ${entry.pageMs} ms, of which the backend ${entry.backendMs} ms`).join('; ')})` : '') +
      '. Camera1 on the same emulator profiles, as the page saw it (design revision 3, P.2): first call after start() 109 ms on API 32 and 119 ms on API 36; a later call 65 ms and 55 ms. Emulator timings, indicative only.',
  );
  t.note(`sample timings (reported; only the checks above are judged): ${JSON.stringify(table)}`);
});

defineCase('sample-quality', 'captureSample() quality (Q-E02, D17)', async (t) => {
  await t.start({ position: 'rear', ...FULL });
  const shots = [];
  for (const [shot, args] of [
    ['20', { quality: 20 }],
    ['100', { quality: 100 }],
    ['20-again', { quality: 20 }],
    ['omitted', {}],
  ]) {
    const { record, image, bytes } = await t.call(`q${shot}`, 'captureSample', args);
    shots.push({ shot, outcome: record.outcome, dims: image && `${image.encodedWidth}x${image.encodedHeight}`, bytes: bytes?.length ?? null, table: bytes ? jpegDetails(bytes).luminanceTable : null, loggedQuality: fields(sampleLine()).quality });
  }
  const [low, high, lowAgain, omitted] = shots;
  const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);
  t.check({
    id: 'sequence',
    title: '20, 100, 20, omitted in one session — same dimensions, bytes(20) < bytes(omitted) < bytes(100), the quantisation table differs between 20 and 100 and is the same for both 20s; an omitted quality is 85',
    pass:
      shots.every((entry) => entry.outcome === 'resolved' && entry.dims && entry.dims === low.dims) &&
      low.bytes < omitted.bytes &&
      omitted.bytes < high.bytes &&
      !!low.table &&
      !same(low.table, high.table) &&
      same(low.table, lowAgain.table) &&
      !same(omitted.table, low.table) &&
      !same(omitted.table, high.table) &&
      same(shots.map((entry) => entry.loggedQuality), ['20', '100', '20', '85']),
    actual: shots.map((entry) => ({ shot: entry.shot, dims: entry.dims, bytes: entry.bytes, firstCoefficients: entry.table?.slice(0, 4), loggedQuality: entry.loggedQuality })),
  });
  const zero = await t.call('q0', 'captureSample', { quality: 0 });
  t.check({
    id: 'zero',
    title: 'quality 0 resolves a decodable JPEG',
    pass: zero.record.outcome === 'resolved' && zero.image?.format === 'jpeg' && zero.image.encodedWidth > 0 && zero.bytes.length < low.bytes,
    actual: zero.record.error ?? { dims: `${zero.image?.encodedWidth}x${zero.image?.encodedHeight}`, bytes: zero.bytes?.length },
  });
  const answers = {};
  for (const quality of [101, -1, 1000]) {
    const { record } = await t.call(`out-of-range-${quality}`, 'captureSample', { quality });
    answers[quality] = record.outcome === 'rejected' ? record.error : record.outcome;
  }
  const after = await t.call('after-rejections', 'captureSample', { quality: 100 });
  t.check({
    id: 'out-of-range',
    title: `A quality outside 0–100 rejects with "${QUALITY_MESSAGE}", nothing is clamped, and the next sample works (D17)`,
    pass: Object.values(answers).every((answer) => answer === QUALITY_MESSAGE) && after.record.outcome === 'resolved',
    actual: { answers, next: after.record.outcome },
  });
  await t.stop();
});

/** The display rotations the device actually takes when asked, as [user_rotation, degrees]. */
const TURNS = [
  [0, 0],
  [1, 90],
  [3, 270],
];

/**
 * What the EXIF-preserving mode promises about the Orientation tag. The pixels are returned in the
 * order the camera delivered them and the tag is the rotation they still need - so what is
 * guaranteed is the picture as displayed, not the order of the encoded pixels:
 *
 *   - pixels in the sensor's order: the tag is the code of the frame's rotation (1, 6, 3 or 8);
 *   - a JPEG the camera had already turned: the tag is the code of what is left, usually 1.
 *
 * `left` is the rotation the backend logged for the capture; the tag has to be its code. Which of
 * the two forms it was is reported, not required. That the displayed picture is the right way up
 * is shown separately, by its shape and by the scene's marks.
 */
function orientationContract({ orientation, left, nominal }) {
  if (orientation === null || !Number.isFinite(left)) {
    return { holds: false, form: null };
  }
  return { holds: orientation === exifCodeFor(left), form: left === nominal ? 'sensor order' : 'turned by the camera' };
}

defineCase('metadata', 'EXIF in both modes at several display rotations (META-E01, META-E03, C3)', async (t) => {
  for (const position of ['rear', 'front']) {
    for (const exifPreserving of [true, false]) {
      const name = `${position}-${exifPreserving ? 'exif' : 'normalised'}`;
      await t.start({ position, toBack: false, disableExifHeaderStripping: exifPreserving });
      const rows = [];
      try {
        for (const [turn, degrees] of TURNS) {
          await rotateTo(turn);
          const actualTurn = displayRotation();
          await measurePreview(`metadata-${name}-turn${degrees}-rect`, frames[turn]);
          const capture = await t.call(`${name}-turn${degrees}`, 'capture', {});
          const { record, image, bytes } = capture;
          const logged = captureLine();
          const sensor = Number(boundLine().sensor);
          const nominal = frameRotation(sensor, degrees, position === 'front');
          const details = bytes ? jpegDetails(bytes) : {};
          const left = Number(logged.rotationDegrees);
          const contract = orientationContract({ orientation: image?.orientation ?? null, left, nominal });
          const upright = actualTurn === turn ? await landmarks(t, `${name}-turn${degrees}`, capture, { front: position === 'front', exifPreserving, id: `${name}/turn${degrees}/landmarks`, what: `${name}, display turned by ${degrees}°` }) : null;
          rows.push({
            degrees,
            displayTurned: actualTurn === turn,
            outcome: record.outcome,
            orientation: image?.orientation ?? null,
            frameRotation: nominal,
            rotationLeft: left,
            geometry: logged.geometry ?? null,
            tagIsCodeOfRotationLeft: contract.holds,
            form: contract.form,
            hasExif: image?.hasExif ?? null,
            encoded: image && `${image.encodedWidth}x${image.encodedHeight}`,
            displayed: image && `${image.displayWidth}x${image.displayHeight}`,
            pixelDimensions: details.pixelXDimension ? `${details.pixelXDimension}x${details.pixelYDimension}` : null,
            thumbnail: image?.hasThumbnail ?? null,
            marksMatchPreview: upright,
          });
        }
      } finally {
        await rotateTo(0);
      }
      const turned = rows.filter((row) => row.displayTurned);
      if (exifPreserving) {
        t.check({
          id: `${name}/orientation`,
          title: `${name}: at every display rotation the Orientation tag is the code of the rotation the delivered pixels still need - the frame's rotation for pixels in sensor order; PixelX/YDimension equal the encoded size; no thumbnail (META-E01)`,
          pass:
            turned.length >= 2 &&
            turned.every((row) => row.outcome === 'resolved' && row.hasExif === true && row.tagIsCodeOfRotationLeft && row.pixelDimensions === row.encoded && row.thumbnail === false),
          actual: rows,
        });
      } else {
        t.check({
          id: `${name}/no-exif`,
          title: `${name}: no EXIF segment at any display rotation — including the landscape rear capture, which kept its EXIF under Camera1 (META-E03, D14)`,
          pass: turned.length >= 2 && turned.every((row) => row.outcome === 'resolved' && row.hasExif === false),
          actual: rows,
        });
      }
      t.check({
        id: `${name}/upright-shape`,
        title: `${name}: as displayed, the picture is taller than wide in portrait and wider than tall in landscape`,
        pass: turned.every((row) => {
          const [width, height] = (row.displayed ?? '0x0').split('x').map(Number);
          return row.degrees === 0 ? height > width : width > height;
        }),
        actual: rows.map((row) => ({ degrees: row.degrees, displayed: row.displayed })),
      });
      // The frame that needs a half turn: its size is the same turned or not, so only the content
      // can show that it came out the right way up.
      const halfTurn = rows.find((row) => row.frameRotation === 180);
      const halfTurnTitle = `${name}: a frame that needs a half turn is displayed the right way up (a JPEG that needs a 180° correction; reverse landscape for this camera)`;
      if (!halfTurn || !halfTurn.displayTurned || halfTurn.marksMatchPreview === null) {
        t.skip({
          id: `${name}/half-turn-frame`,
          title: halfTurnTitle,
          reason: !halfTurn ? 'none of the display rotations gives this camera a frame rotation of 180°' : !halfTurn.displayTurned ? 'the device did not take the display rotation' : 'the camera does not show the test scene',
        });
      } else {
        t.check({
          id: `${name}/half-turn-frame`,
          title: halfTurnTitle,
          pass: halfTurn.outcome === 'resolved' && halfTurn.marksMatchPreview === true && (!exifPreserving || halfTurn.tagIsCodeOfRotationLeft),
          actual: { display: halfTurn.degrees, frameRotation: halfTurn.frameRotation, rotationLeft: halfTurn.rotationLeft, orientation: halfTurn.orientation, geometry: halfTurn.geometry, form: halfTurn.form, marksMatchPreview: halfTurn.marksMatchPreview },
        });
      }
      await t.stop();
    }
  }
  // Not the same thing as the half-turn frame above: here the DISPLAY would be upside down.
  t.skip({
    id: 'display-180',
    title: 'The same with the display itself turned by 180° (upside-down portrait)',
    reason: 'the emulator does not turn its display upside down when asked (user_rotation 2); the session-level instrumented tests cover that display rotation with an override',
  });
});

defineCase('rotation', 'A fixed-size rectangle while the device is turned: capture and sample (GEO-E01, C13)', async (t) => {
  const rectangles = [
    ['wide', { x: 40, y: 120, width: 300, height: 200 }],
    ['square', { x: 40, y: 120, width: 200, height: 200 }],
  ];
  for (const position of ['rear', 'front']) {
    for (const [shape, rectangle] of rectangles) {
      // The rear camera's checks keep the names they have always had.
      const name = position === 'rear' ? shape : `front-${shape}`;
      const front = position === 'front';
      await t.start({ position, toBack: false, ...rectangle });
      const rows = [];
      try {
        for (const [step, turn, degrees] of [
          ['portrait', 0, 0],
          ['landscape', 1, 90],
          ['portrait-again', 0, 0],
        ]) {
          await rotateTo(turn);
          // The rectangle as it is on screen after the turn - placed by the rule recorded for the
          // old backend, which this stage keeps - is what the photo and the sample are compared with.
          const box = await measurePreview(`rotation-${name}-${step}-rect`, frames[turn]);
          const before = boundLine();
          const capture = await t.call(`${name}-${step}`, 'capture', {});
          const { record, image } = capture;
          const logged = captureLine();
          const sensor = Number(before.sensor);
          const nominal = frameRotation(sensor, degrees, front);
          const left = Number(logged.rotationDegrees);
          const contract = orientationContract({ orientation: image?.orientation ?? null, left, nominal });
          const marksMatchPreview = await landmarks(t, `${name}-${step}`, capture, { front, id: `${name}/${step}/landmarks`, what: `${name} rectangle, ${step}`, origin: { x: rectangle.x, y: rectangle.y } });
          // The sample of the same view, right after the photo.
          const sample = await t.call(`${name}-${step}-sample`, 'captureSample', {});
          const sampled = fields(sampleLine());
          const sampleMatchesPreview = await landmarks(t, `${name}-${step}-sample`, sample, {
            front,
            exifPreserving: true,
            picture: 'sample',
            id: `${name}/${step}/sample-landmarks`,
            what: `${name} rectangle, ${step}, sample`,
            origin: { x: rectangle.x, y: rectangle.y },
          });
          rows.push({
            step,
            rectangle: box && [box.width, box.height],
            outcome: record.outcome,
            error: record.error,
            displayed: image && [image.displayWidth, image.displayHeight],
            orientation: image?.orientation ?? null,
            frameRotation: nominal,
            rotationLeft: left,
            tagIsCodeOfRotationLeft: contract.holds,
            form: contract.form,
            viewPortRotation: before.viewPortRotation,
            generation: logged.g,
            marksMatchPreview,
            sample: {
              outcome: sample.record.outcome,
              error: sample.record.error,
              encoded: sample.image && [sample.image.encodedWidth, sample.image.encodedHeight],
              hasExif: sample.image?.hasExif ?? null,
              frameTurnedBy: Number(sampled.rotationDegrees),
              generation: sampled.g,
              marksMatchPreview: sampleMatchesPreview,
            },
          });
        }
      } finally {
        await rotateTo(0);
      }
      t.check({
        id: `${name}/aspect`,
        title: `${name}: after each turn the capture has the aspect of the rectangle measured on screen, within 2 %`,
        pass: rows.every((row) => row.outcome === 'resolved' && row.rectangle && within(row.displayed[0] / row.displayed[1], row.rectangle[0] / row.rectangle[1], 0.02)),
        actual: rows,
      });
      t.check({
        id: `${name}/orientation-follows-display`,
        title: `${name}: after each turn the session is bound again for the new display rotation and the Orientation tag is the code of the rotation the delivered pixels then need — also when the rectangle kept its dimensions (C13)`,
        pass:
          rows.every((row) => row.tagIsCodeOfRotationLeft) &&
          new Set(rows.map((row) => row.generation)).size === rows.length &&
          rows[0].viewPortRotation !== rows[1].viewPortRotation &&
          rows[0].viewPortRotation === rows[2].viewPortRotation,
        actual: rows.map((row) => ({ step: row.step, orientation: row.orientation, frameRotation: row.frameRotation, rotationLeft: row.rotationLeft, form: row.form, viewPortRotation: row.viewPortRotation, generation: row.generation })),
      });
      t.check({
        id: `${name}/sample-follows-display`,
        title: `${name}: after each turn a sample has the aspect of the rectangle measured on screen, within 2 %, comes from the generation bound for that display rotation, is turned by that generation's frame rotation, and carries no EXIF (GEO-E01, sample)`,
        pass: rows.every(
          (row) =>
            row.sample.outcome === 'resolved' &&
            row.rectangle &&
            row.sample.encoded &&
            within(row.sample.encoded[0] / row.sample.encoded[1], row.rectangle[0] / row.rectangle[1], 0.02) &&
            row.sample.generation === row.generation &&
            row.sample.frameTurnedBy === row.frameRotation &&
            row.sample.hasExif === false,
        ),
        actual: rows.map((row) => ({ step: row.step, rectangle: row.rectangle, frameRotation: row.frameRotation, generation: row.generation, sample: row.sample })),
      });
      await t.stop();
    }
  }
});

defineCase('preview-stream', 'The preview stream that is selected for a tall rectangle, in both orientations', async (t) => {
  const rows = [];
  for (const [name, args] of [
    ['full-screen', { position: 'rear', ...FULL }],
    ['footer', { position: 'rear', ...FULL, paddingBottom: 56 }],
    ['front-full-screen', { position: 'front', ...FULL }],
  ]) {
    await t.start(args);
    try {
      for (const [turn, degrees] of [
        [0, 0],
        [1, 90],
      ]) {
        await rotateTo(turn);
        const bound = boundLine();
        const rectangle = size(bound.R);
        const preview = size(bound.preview);
        const still = size(bound.still);
        const crop = rect(bound.previewCrop);
        const sensor = Number(bound.sensor);
        const turned = [90, 270].includes(frameRotation(sensor, degrees, args.position === 'front'));
        const cropAsDisplayed = crop && (turned ? crop.height / crop.width : crop.width / crop.height);
        rows.push({
          name,
          display: degrees,
          rectangle: bound.R,
          density: bound.density,
          sensor,
          viewPortRotation: bound.viewPortRotation,
          family: bound.family,
          previewSelector: bound.previewSelector,
          preview: bound.preview,
          previewCrop: bound.previewCrop,
          still: bound.still,
          stillCrop: bound.stillCrop,
          analysis: bound.analysis,
          configuration: bound.configuration,
          cropMatchesRectangle: !!rectangle && within(cropAsDisplayed, rectangle.width / rectangle.height, 0.02),
          previewInStillFamily: !!preview && !!still && Math.abs(preview.width / preview.height - still.width / still.height) < 0.02,
        });
      }
    } finally {
      await rotateTo(0);
    }
    await t.stop();
  }
  measurements.previewStreams = rows;
  t.check({
    id: 'crop-axes',
    title: 'The part of the preview stream that is shown has the rectangle’s shape once its axes are expressed in display axes, in portrait and in landscape',
    pass: rows.length === 6 && rows.every((row) => row.cropMatchesRectangle),
    actual: rows.map((row) => ({ name: row.name, display: row.display, rectangle: row.rectangle, preview: row.preview, previewCrop: row.previewCrop })),
  });
  t.check({
    id: 'family',
    title: 'The preview stream has the aspect family of the still stream chosen for the rectangle, not 4:3 regardless of the view',
    pass: rows.every((row) => row.previewInStillFamily),
    actual: rows.map((row) => ({ name: row.name, display: row.display, family: row.family, preview: row.preview, still: row.still })),
  });
});

defineCase('sample-rate', `Five samples a second for ${sampleSeconds} s (SMP-I05)`, async (t) => {
  // A camera client that does not give its images back makes the image reader complain in the device log.
  const queueWarnings = () =>
    device
      .adbRaw(['logcat', '-d', '-v', 'brief'])
      .toString('utf8')
      .split('\n')
      .filter((line) => /maxImages|Unable to acquire a buffer item|Too many images/.test(line)).length;
  await t.start({ position: 'rear', ...FULL });
  const warningsBefore = queueWarnings();
  // Counted from a mark: over a minute the device log can lose its oldest lines, and a difference of two counts with them.
  const mark = logMark();
  const total = sampleSeconds * 5;
  const outcomes = {};
  const callMs = [];
  const started = Date.now();
  for (let index = 0; index < total; index++) {
    const wait = started + index * 200 - Date.now();
    if (wait > 0) {
      await sleep(wait);
    }
    const record = await harness.call('captureSample', { quality: 85 });
    const outcome = record.outcome === 'resolved' ? 'resolved' : `${record.outcome}: ${record.error}`;
    outcomes[outcome] = (outcomes[outcome] ?? 0) + 1;
    callMs.push(record.durationMs);
  }
  const elapsedMs = Date.now() - started;
  const sorted = [...callMs].sort((a, b) => a - b);
  const result = {
    asked: total,
    outcomes,
    elapsedMs,
    perSecond: Math.round((total * 10_000) / elapsedMs) / 10,
    medianCallMs: sorted[Math.floor(sorted.length / 2)] ?? null,
    slowestCallMs: sorted.at(-1) ?? null,
    analyzerInstalls: logSince(mark, / analyzer installed on g/).length,
    imageQueueWarnings: queueWarnings() - warningsBefore,
  };
  measurements.sampleRate = result;
  t.check({
    id: 'all-resolve',
    title: `All ${total} samples resolve, with one analyzer installed once for all of them`,
    pass: outcomes.resolved === total && result.analyzerInstalls === 1,
    actual: result,
  });
  t.check({
    id: 'no-image-queue-warnings',
    title: 'The device log has no image-queue warning from the run: every frame was given back',
    pass: result.imageQueueWarnings === 0,
    actual: { imageQueueWarnings: result.imageQueueWarnings },
  });
  await t.stop();
});

/** The memory readings the backend logs for a capture, taken inside the process while its bitmaps exist. */
function loggedMemory(line) {
  const match = /mem\[pixelsKb=(\d+) javaKb=(\d+) nativeKb=(\d+) javaStartKb=(\d+) nativeStartKb=(\d+)\]/.exec(line ?? '');
  if (!match) {
    return null;
  }
  const [pixelsKb, javaKb, nativeKb, javaStartKb, nativeStartKb] = match.slice(1).map(Number);
  return { pixelsKb, javaKb, nativeKb, heapGrowthKb: javaKb + nativeKb - (javaStartKb + nativeStartKb) };
}

defineCase('burst', `${burstLength} captures in a row with the footer options, in each EXIF mode (SIZE-E07)`, async (t) => {
  measurements.burst = {};
  for (const exifPreserving of [true, false]) {
    const name = exifPreserving ? 'exif' : 'normalised';
    // One series over the whole life of the preview: before it exists, while it runs, through the
    // burst, after the burst, and after stop().
    const lifecycle = [];
    const sample = (stage, extra = {}) => lifecycle.push({ stage, ...memory(), ...extra });
    sample('before start');
    await t.start({ position: 'rear', toBack: true, paddingBottom: 56, disableExifHeaderStripping: exifPreserving, disableAudio: true });
    await sleep(1500);
    sample('preview running');
    const durations = [];
    const shotMs = [];
    const processMs = [];
    const inProcess = [];
    let resolved = 0;
    let captureGeometry = null;
    for (let index = 1; index <= burstLength; index++) {
      const record = await harness.call('capture', { quality: 85 });
      if (record.outcome === 'resolved') {
        resolved++;
      }
      durations.push(record.durationMs);
      const line = lastLine(/ capture \d+ g=/);
      const logged = fields(line);
      const timing = /\[shot=(\d+) decode=(\d+) transform=(\d+) encode=(\d+) metadata=(\d+) process=(\d+) total=(\d+)\]/.exec(line ?? '');
      if (timing) {
        shotMs.push(Number(timing[1]));
        processMs.push(Number(timing[6]));
      }
      const peak = loggedMemory(line);
      if (peak) {
        inProcess.push(peak);
      }
      captureGeometry ??= { source: logged.source, crop: logged.sourceCrop ?? logged.crop, decoded: logged.decoded, encoded: logged.encoded, sourceBytes: Number(logged.sourceBytes), bytes: Number(logged.bytes) };
      if (index % 5 === 0) {
        sample(`after capture ${index}`, { captures: index, encoded: logged.encoded });
      }
    }
    await sleep(3000);
    sample('burst settled');
    await t.stop();
    await sleep(1000);
    sample('after stop');
    await sleep(5000);
    sample('after stop, settled');

    const median = (values) => [...values].sort((a, b) => a - b)[Math.floor(values.length / 2)] ?? null;
    const heaps = (entry) => entry.javaHeapKb + entry.nativeHeapKb;
    const incomplete = lifecycle.filter((entry) => entry.javaHeapKb === null || entry.nativeHeapKb === null);
    // Growth is judged on the Java and native heaps between the first sample taken after a warm-up
    // of ten captures and the last sample of the burst.
    const during = lifecycle.filter((entry) => entry.captures >= 10);
    const growthKb = incomplete.length === 0 && during.length >= 2 ? heaps(during.at(-1)) - heaps(during[0]) : null;
    const monotonic = incomplete.length === 0 && during.length >= 3 && during.every((entry, index) => index === 0 || heaps(entry) > heaps(during[index - 1]));

    // What the processing holds at its largest: read inside the process at the moment the decoded
    // region and the output bitmap both exist.
    const [decodedWidth, decodedHeight] = (captureGeometry?.decoded ?? '').split('x').map(Number);
    const [encodedWidth, encodedHeight] = (captureGeometry?.encoded ?? '').split('x').map(Number);
    // Design revision 3, B.6: the decoded region as a bitmap; in normalised mode (or when the
    // picture is scaled) a second bitmap of the output's size next to it; 4 bytes a pixel.
    const secondBitmap = !exifPreserving || decodedWidth !== encodedWidth || decodedHeight !== encodedHeight;
    const designedPixelsKb = decodedWidth && encodedWidth ? Math.round((decodedWidth * decodedHeight * 4 + (secondBitmap ? encodedWidth * encodedHeight * 4 : 0)) / 1024) : null;
    const peak =
      inProcess.length > 0
        ? {
            captures: inProcess.length,
            bitmapsKbMax: Math.max(...inProcess.map((entry) => entry.pixelsKb)),
            heapGrowthAtPeakKbMedian: median(inProcess.map((entry) => entry.heapGrowthKb)),
            heapGrowthAtPeakKbMax: Math.max(...inProcess.map((entry) => entry.heapGrowthKb)),
            javaPlusNativeAtPeakKbMax: Math.max(...inProcess.map((entry) => entry.javaKb + entry.nativeKb)),
            designedBitmapsKb: designedPixelsKb,
            sourceJpegKb: Math.round(captureGeometry.sourceBytes / 1024),
            encodedKb: Math.round(captureGeometry.bytes / 1024),
          }
        : null;

    measurements.burst[name] = { captures: burstLength, resolved, medianCallMs: median(durations), maxCallMs: Math.max(...durations), medianShotMs: median(shotMs), medianProcessMs: median(processMs), lifecycle, growthKbAfterWarmUp: growthKb, capture: captureGeometry, inProcessPeak: peak };
    t.check({
      id: `${name}/all-resolve`,
      title: `${name}: all ${burstLength} captures resolve`,
      pass: resolved === burstLength,
      actual: { resolved, medianCallMs: median(durations), maxCallMs: Math.max(...durations) },
    });

    const series = lifecycle.map((entry) => [entry.stage, entry.javaHeapKb, entry.nativeHeapKb, entry.graphicsKb, entry.totalPssKb]);
    const growthTitle = `${name}: Java plus native heap does not grow at every sample from capture 10 to capture ${burstLength}, and grows by less than 16 MB over that span`;
    if (incomplete.length > 0 || growthKb === null) {
      // A reading that is missing is not a reading of zero: nothing is concluded from this series.
      t.skip({
        id: `${name}/no-monotonic-growth`,
        title: growthTitle,
        status: 'blocked',
        reason: `inconclusive: ${incomplete.length} of ${lifecycle.length} samples have no Java or native heap reading (${incomplete.map((entry) => entry.stage).join(', ') || 'too few samples'}); series ${JSON.stringify(series)}`,
      });
    } else {
      t.check({
        id: `${name}/no-monotonic-growth`,
        title: growthTitle,
        pass: !monotonic && growthKb < 16 * 1024,
        actual: { growthKbAfterWarmUp: growthKb, everySampleLarger: monotonic, 'stage, javaHeapKb, nativeHeapKb, graphicsKb, totalPssKb': series },
      });
    }

    const stage = (label) => lifecycle.find((entry) => entry.stage === label);
    const lifecycleTitle = `${name}: memory over the life of the preview - after stop() the Java plus native heap is back within 8 MB of its level before the burst, and the process is smaller than while the preview ran`;
    const running = stage('preview running');
    const stopped = stage('after stop, settled');
    if (incomplete.length > 0 || running.totalPssKb === null || stopped.totalPssKb === null) {
      t.skip({ id: `${name}/lifecycle`, title: lifecycleTitle, status: 'blocked', reason: `inconclusive: a memory reading is missing; series ${JSON.stringify(series)}` });
    } else {
      t.check({
        id: `${name}/lifecycle`,
        title: lifecycleTitle,
        pass: heaps(stopped) - heaps(running) < 8 * 1024 && stopped.totalPssKb < running.totalPssKb,
        actual: { heapsAfterStopMinusRunningKb: heaps(stopped) - heaps(running), pssAfterStopMinusRunningKb: stopped.totalPssKb - running.totalPssKb, 'stage, javaHeapKb, nativeHeapKb, graphicsKb, totalPssKb': series },
      });
    }

    const peakTitle = `${name}: during decode and transform the plugin holds the bitmaps the design allows for and no more (design revision 3, B.6: the decoded region${exifPreserving ? '' : ' and the turned output'}, 4 bytes a pixel)`;
    if (!peak || peak.captures < burstLength || designedPixelsKb === null) {
      t.skip({
        id: `${name}/peak-during-processing`,
        title: peakTitle,
        status: 'blocked',
        reason: `unresolved: the backend logged in-process memory readings for ${peak?.captures ?? 0} of ${burstLength} captures`,
      });
    } else {
      t.check({
        id: `${name}/peak-during-processing`,
        title: peakTitle,
        pass: peak.bitmapsKbMax <= designedPixelsKb + 16,
        actual: peak,
      });
    }
    await sleep(1000);
  }
  t.note(
    'burst memory: the lifecycle series is read with dumpsys meminfo between calls; the peak during decode and transform is read inside the process (bitmap bytes, used Java heap, allocated native heap, each against the reading at the start of the same capture). ' +
      'The process-wide peak (PSS) inside that window of some tens of milliseconds is not measured: it cannot be sampled from outside in time.',
  );
  t.note(`burst timings and memory (reported; only the checks above are judged): ${JSON.stringify(measurements.burst)}`);
});

// ------------------------------------------------------------------ cases: flash, opacity, gestures, host state

const NOT_RUNNING = 'Camera is not running';
const sameJson = (a, b) => JSON.stringify(a) === JSON.stringify(b);
const brief = (record) => record.error ?? record.outcome;
/** Whether the lens of the session that started after `mark` has a flash unit, as the session logged it. */
const flashBound = (mark) => fields(logSince(mark, / flash bound g\d+ /).at(-1));

defineCase('flash', 'Flash modes on each lens: the list, every mode, wrong values, a flip, a new session and a pause (D6)', async (t) => {
  const MODES = ['off', 'auto', 'on', 'torch'];
  const table = [];

  const idle = { query: await harness.call('getSupportedFlashModes'), set: await harness.call('setFlashMode', { flashMode: 'off' }) };
  t.check({
    id: 'not-running',
    title: `Without a preview getSupportedFlashModes() and setFlashMode() reject with "${NOT_RUNNING}"`,
    pass: idle.query.outcome === 'rejected' && idle.query.error === NOT_RUNNING && idle.set.outcome === 'rejected' && idle.set.error === NOT_RUNNING,
    actual: { getSupportedFlashModes: brief(idle.query), setFlashMode: brief(idle.set) },
  });

  const units = {};
  for (const position of ['rear', 'front']) {
    const startMark = logMark();
    await t.start({ position, ...FULL });
    const bound = flashBound(startMark);
    const unit = bound.flashUnit === 'true';
    units[position] = unit;
    const query = await harness.call('getSupportedFlashModes');
    const reported = query.result?.result ?? null;
    t.check({
      id: `${position}/reported`,
      title: `${position}: getSupportedFlashModes() resolves with off, auto, on, torch when the lens has a flash unit and with an empty list when it has none; the session begins with the flash off`,
      pass: query.outcome === 'resolved' && sameJson(reported, unit ? MODES : []) && bound.mode === 'off' && bound.lens === position,
      actual: { reported: query.error ?? reported, logged: bound },
    });

    // Each mode, and a picture taken in it. The still modes first, the torch after them, then off -
    // so that the torch is switched on from a still mode and off again.
    const rows = {};
    for (const mode of ['auto', 'on', 'torch', 'off']) {
      const mark = logMark();
      const set = await harness.call('setFlashMode', { flashMode: mode });
      const logged = fields(logSince(mark, / flash set g\d+ /).at(-1)).mode ?? null;
      const capture = await t.call(`${position}-${mode}`, 'capture', {});
      rows[mode] = { outcome: set.outcome, error: set.error ?? null, ms: set.durationMs, logged, picture: capture.record.error ?? capture.image?.format ?? capture.record.outcome, pictureFlash: captureLine().flash ?? null };
    }
    t.check({
      id: `${position}/modes`,
      title: unit
        ? `${position}: setFlashMode() resolves for each of the four modes, and the session logs the mode as set`
        : `${position}: the lens has no flash unit - setFlashMode() rejects each mode with "Flash mode not recognised: <mode>" and sets nothing`,
      pass: MODES.every((mode) =>
        unit ? rows[mode].outcome === 'resolved' && rows[mode].logged === mode : rows[mode].outcome === 'rejected' && rows[mode].error === `Flash mode not recognised: ${mode}` && rows[mode].logged === null,
      ),
      actual: rows,
    });
    t.check({
      id: `${position}/pictures`,
      title: `${position}: a capture resolves with a JPEG in every mode and is logged with the mode in force (${unit ? 'the one just set' : 'off'}); that the flash fired or the torch was lit is not shown by this`,
      pass: MODES.every((mode) => rows[mode].picture === 'jpeg' && rows[mode].pictureFlash === (unit ? mode : 'off')),
      actual: Object.fromEntries(MODES.map((mode) => [mode, { picture: rows[mode].picture, flash: rows[mode].pictureFlash }])),
    });

    // Values that are no mode. With a flash unit a mode is set first: it must still be in force afterwards.
    if (unit) {
      await harness.call('setFlashMode', { flashMode: 'on' });
    }
    const wrong = {
      strobe: await harness.call('setFlashMode', { flashMode: 'strobe' }),
      'red-eye': await harness.call('setFlashMode', { flashMode: 'red-eye' }),
      Torch: await harness.call('setFlashMode', { flashMode: 'Torch' }),
      empty: await harness.call('setFlashMode', { flashMode: '' }),
      missing: await rawCall('setFlashMode', {}),
      number: await rawCall('setFlashMode', { flashMode: 1 }),
    };
    const afterWrong = await t.call(`${position}-after-wrong-values`, 'capture', {});
    const flashAfterWrong = captureLine().flash ?? null;
    t.check({
      id: `${position}/wrong-values`,
      title: `${position}: a value that is no mode rejects with "Flash mode not recognised: <value>", a missing or empty one with "flashMode required parameter is missing", and the mode in force stays (${unit ? 'on' : 'off'})`,
      pass:
        ['strobe', 'red-eye', 'Torch'].every((value) => wrong[value].outcome === 'rejected' && wrong[value].error === `Flash mode not recognised: ${value}`) &&
        ['empty', 'missing'].every((value) => wrong[value].outcome === 'rejected' && wrong[value].error === 'flashMode required parameter is missing') &&
        wrong.number.outcome === 'rejected' &&
        afterWrong.record.outcome === 'resolved' &&
        flashAfterWrong === (unit ? 'on' : 'off'),
      actual: { ...Object.fromEntries(Object.entries(wrong).map(([value, record]) => [value, brief(record)])), pictureAfterwards: afterWrong.record.error ?? afterWrong.record.outcome, flashAfterwards: flashAfterWrong },
    });

    // Two changes issued in one turn of the page. Which of them the camera sees first is decided
    // on the device; what must hold is that both settle and that the picture afterwards is logged
    // with a mode one of them asked for. The order itself is shown by the instrumented tests.
    if (unit) {
      const both = await page.evaluate(
        `(async () => {
          const harness = window.__cameraPreviewHarness;
          const first = harness.call('setFlashMode', { flashMode: 'torch' });
          const second = harness.call('setFlashMode', { flashMode: 'auto' });
          return { first: await first, second: await second };
        })()`,
        { timeoutMs: 30_000 },
      );
      const afterBoth = await t.call(`${position}-after-two-changes`, 'capture', {});
      const flashAfterBoth = captureLine().flash ?? null;
      const secondOutcome = both.second.outcome === 'resolved' ? 'resolved' : both.second.error;
      t.check({
        id: `${position}/two-changes-at-once`,
        title: `${position}: torch and then auto asked for in one turn - both calls settle (the second resolves, or rejects with "A flash mode change is already in progress"), and the next picture is logged with the mode that was accepted last`,
        pass:
          both.first.outcome === 'resolved' &&
          (secondOutcome === 'resolved' || secondOutcome === 'A flash mode change is already in progress') &&
          afterBoth.record.outcome === 'resolved' &&
          flashAfterBoth === (secondOutcome === 'resolved' ? 'auto' : 'torch'),
        actual: { torch: brief(both.first), auto: brief(both.second), flashOfTheNextPicture: flashAfterBoth },
      });
      await harness.call('setFlashMode', { flashMode: 'off' });
    }
    table.push({ position, flashUnit: unit, reported, modes: rows });
    await t.stop();
  }

  // A flip: the list is the new lens's, and the mode starts again at off.
  const flipMark = logMark();
  await t.start({ position: 'rear', ...FULL });
  if (units.rear) {
    await harness.call('setFlashMode', { flashMode: 'on' });
  }
  const beforeFlip = (await harness.call('getSupportedFlashModes')).result?.result ?? null;
  const flip = await harness.call('flip');
  const boundAfterFlip = fields(logSince(flipMark, / flash bound g\d+ .* lens=front/).at(-1));
  const afterFlip = (await harness.call('getSupportedFlashModes')).result?.result ?? null;
  const flipped = await t.call('after-flip', 'capture', {});
  const flashAfterFlip = captureLine().flash ?? null;
  t.check({
    id: 'flip',
    title: 'flip(): the list is asked of the new lens, and the flash mode is off again whatever it was before',
    pass: flip.outcome === 'resolved' && sameJson(beforeFlip, units.rear ? MODES : []) && sameJson(afterFlip, units.front ? MODES : []) && boundAfterFlip.mode === 'off' && flipped.record.outcome === 'resolved' && flashAfterFlip === 'off',
    actual: { flip: brief(flip), rearBefore: beforeFlip, setBeforeTheFlip: units.rear ? 'on' : 'nothing (no flash unit)', frontAfter: afterFlip, logged: boundAfterFlip, flashOfTheNextPicture: flashAfterFlip },
  });
  await t.stop();

  // A new session starts at off, whatever the one before ended with.
  await t.start({ position: 'rear', ...FULL });
  const leftBehind = units.rear ? await harness.call('setFlashMode', { flashMode: 'auto' }) : null;
  await t.stop();
  const againMark = logMark();
  await t.start({ position: 'rear', ...FULL });
  const boundAgain = flashBound(againMark);
  const first = await t.call('new-session', 'capture', {});
  const title = 'A new session begins with the flash off, whatever the session before it was left with';
  if (units.rear) {
    t.check({ id: 'new-session', title, pass: leftBehind.outcome === 'resolved' && boundAgain.mode === 'off' && captureLine().flash === 'off' && first.record.outcome === 'resolved', actual: { leftWith: brief(leftBehind), logged: boundAgain, flashOfTheFirstPicture: captureLine().flash ?? null } });
  } else {
    t.skip({ id: 'new-session', title, reason: 'the rear lens of this device has no flash unit, so no mode other than off can be left behind; shown by the instrumented test fl02 on a seam and to be confirmed on a phone' });
  }

  // Away and back. A still mode and the torch are the session's: they are in force again after a
  // resume, the torch through a new request to the camera.
  const pauseTitle = 'HOME and back: the flash mode is still the session\'s - a still mode is bound again, the torch is asked for again and answered';
  if (units.rear) {
    const still = await harness.call('setFlashMode', { flashMode: 'on' });
    const stillMark = logMark();
    const readyAfterStill = await leaveAndReturn();
    const boundAfterStill = flashBound(stillMark);
    const torch = await harness.call('setFlashMode', { flashMode: 'torch' });
    const torchMark = logMark();
    const readyAfterTorch = await leaveAndReturn();
    const released = logSince(torchMark, / torch released on g\d+/).length;
    const restored = await awaitLog(torchMark, / torch restored on g\d+/);
    const picture = await t.call('after-resume', 'capture', {});
    const off = await harness.call('setFlashMode', { flashMode: 'off' });
    t.check({
      id: 'pause-resume',
      title: pauseTitle,
      pass: still.outcome === 'resolved' && readyAfterStill && boundAfterStill.mode === 'on' && torch.outcome === 'resolved' && readyAfterTorch && released >= 1 && restored !== null && picture.record.outcome === 'resolved' && captureLine().flash === 'torch' && off.outcome === 'resolved',
      actual: { on: brief(still), boundAfterResume: boundAfterStill, torch: brief(torch), torchReleasedOnPause: released, torchRestored: restored?.replace(/^.*: /, '') ?? null, flashOfThePictureAfterwards: captureLine().flash ?? null, off: brief(off) },
    });
  } else {
    t.skip({ id: 'pause-resume', title: pauseTitle, reason: 'the rear lens of this device has no flash unit; shown by the instrumented tests fl02 (still modes) and fl03 (torch, on a camera that has one)' });
  }
  await t.stop();
  measurements.flash = table;
  t.note(`flash per lens (reported; the checks above are judged): ${JSON.stringify(table)}`);
});

defineCase('opacity', 'setOpacity(): settlement and the alpha on screen, in front of and behind the page, with and without enableOpacity (C1)', async (t) => {
  // A rectangle with a margin on every side, so that the page around the preview is in the picture too.
  const RECT = { x: 40, y: 120, width: 240, height: 320 };
  const skipRows = frame.rows;
  const magenta = isColor(MAGENTA, 24);
  const table = [];

  const idle = await harness.call('setOpacity', { opacity: 0.5 });
  t.check({ id: 'not-running', title: `Without a preview setOpacity() rejects with "${NOT_RUNNING}"`, pass: idle.outcome === 'rejected' && idle.error === NOT_RUNNING, actual: brief(idle) });

  /** setOpacity() through the app, with what the session logged for it. */
  const set = async (value) => {
    const mark = logMark();
    const record = await harness.call('setOpacity', { opacity: value });
    const line = logSince(mark, / opacity alpha=/).at(-1) ?? null;
    return { outcome: record.outcome, error: record.error ?? null, ms: record.durationMs, applied: line ? Number(/alpha=(-?[\d.]+)/.exec(line)[1]) : null };
  };
  /** The mean colour of a decoded JPEG, for "this picture is not dimmed". */
  const pictureMean = async (capture) => (capture.bytes ? meanColor(await decodeJpeg(capture.bytes), { left: 0, top: 0, width: capture.image.encodedWidth, height: capture.image.encodedHeight }, { step: 8 }).color : null);
  /** The share of the WebView outside the preview rectangle that shows the page's one colour at full strength. */
  const pageShare = (image, box) =>
    shareMatching({ width: image.width, height: image.height, at: (x, y) => (box && x >= box.left - 2 && x <= box.right + 2 && y >= box.top - 2 && y <= box.bottom + 2 ? MAGENTA : image.at(x, y)) }, frame.box, magenta, { skipRows, inset: 2 });

  for (const position of ['rear', 'front']) {
    for (const enableOpacity of [true, false]) {
      let box = null;
      let rectangleInFront = null;
      for (const toBack of [false, true]) {
        const name = `${position}-${toBack ? 'behind' : 'in-front'}-${enableOpacity ? 'enabled' : 'not-enabled'}`;
        const startMark = logMark();
        await t.start({ position, toBack, ...RECT, ...(enableOpacity ? { enableOpacity: true } : {}) });
        const created = fields(logSince(startMark, / session created /).at(-1));
        // In front of the page the page behind the preview is one colour; behind the page the page is made transparent.
        const shoot = (step) => screenshot(`opacity-${name}-${step}`, toBack ? {} : { backdrop: MAGENTA_CSS });
        let first;
        if (toBack) {
          first = await shoot('initial');
        } else {
          box = await measurePreview(`opacity-${name}-initial`);
          rectangleInFront = boundLine().R;
          first = lastShot.image;
        }
        const sameRectangle = !toBack || boundLine().R === rectangleInFront;
        if (!box || !sameRectangle) {
          t.check({ id: `${name}/rectangle`, title: `${name}: the preview rectangle is found on screen${toBack ? ' (the one measured in front of the page, which this session must log too)' : ''}`, pass: false, actual: { box, logged: boundLine().R, inFront: rectangleInFront } });
          await t.stop();
          continue;
        }
        const mean = (image) => meanColor(image, box, { inset: 3, skipRows }).color;
        const round = (color) => color.map((value) => Math.round(value * 10) / 10);

        const half = await set(0.5);
        const shownHalf = await shoot('at-0.5');
        const pageAtHalf = enableOpacity ? pageShare(toBack ? await screenshot(`opacity-${name}-page-at-0.5`, { backdrop: MAGENTA_CSS }) : shownHalf, toBack ? null : box) : null;
        const zero = await set(0);
        const shownZero = await shoot('at-0');
        const ready = await harness.call('isCameraStarted');
        const sampleAtZero = await t.call(`${name}-sample-at-0`, 'captureSample', { quality: 85 });
        const captureAtZero = await t.call(`${name}-capture-at-0`, 'capture', {});
        const one = await set(1);
        const shownOne = await shoot('at-1');

        // The picture at alpha 1, before and after, some seconds apart: only when the two are the
        // same picture does the scene stand still, and only then are the pixels themselves compared
        // and the narrow limits used. A camera whose picture drifts gets the mean colours and wide limits.
        const full = mean(first).map((value, channel) => (value + mean(shownOne)[channel]) / 2);
        const stillness = { meanColour: colorDistance(mean(first), mean(shownOne)), pixels: pixelDifference(first, shownOne, box, { inset: 3, skipRows }) };
        const stationary = stillness.meanColour <= 1 && stillness.pixels <= 2;
        const tolerance = stationary ? 0.04 : 0.12;
        const byMeans = alphaFromMeans({ shown: mean(shownHalf), behind: mean(shownZero), full });
        const byPixels = stationary ? alphaFromPixels({ shown: shownHalf, behind: shownZero, full: shownOne }, box, { inset: 3, skipRows }) : null;
        const measured = byPixels?.alpha ?? byMeans.alpha;
        const row = {
          name,
          logged: { enableOpacity: created.enableOpacity, toBack: created.toBack },
          settled: { '0.5': half, 0: zero, 1: one },
          sceneStandsStill: stationary,
          betweenTheTwoPicturesAtFullStrength: { meanColourLevels: Math.round(stillness.meanColour * 10) / 10, meanPixelLevels: Math.round(stillness.pixels * 10) / 10 },
          meanColour: { atStart: round(mean(first)), 'at 0.5': round(mean(shownHalf)), 'at 0': round(mean(shownZero)), 'at 1': round(mean(shownOne)) },
          alphaAtHalf: { fromMeanColours: byMeans.alpha, contrast: Math.round(byMeans.contrast), fromPixels: byPixels?.alpha ?? null, unexplainedLevels: byPixels?.residual ?? null },
          distinctColoursAtZero: colorVariety(shownZero, box),
          distinctColoursAtOne: colorVariety(shownOne, box),
        };
        table.push(row);

        t.check({
          id: `${name}/settles`,
          title: `${name}: setOpacity() resolves for 0.5, 0 and 1${enableOpacity ? ', and the session logs each alpha as applied' : ', and the session applies none of them (started without enableOpacity)'}`,
          pass:
            created.enableOpacity === String(enableOpacity) &&
            [half, zero, one].every((entry) => entry.outcome === 'resolved') &&
            (enableOpacity ? half.applied === 0.5 && zero.applied === 0 && one.applied === 1 : [half, zero, one].every((entry) => entry.applied === null)),
          actual: row.settled,
        });

        if (enableOpacity) {
          const flatAtZero = toBack ? colorVariety(shownZero, box) <= 2 : shareMatching(shownZero, box, magenta, { inset: 3, skipRows }) >= 0.995;
          t.check({
            id: `${name}/alpha`,
            title: `${name}: on screen the preview is half as strong at 0.5 (alpha ${0.5 - tolerance} to ${0.5 + tolerance}, from ${stationary ? 'the pixels of three screenshots of a picture that stands still' : 'the mean colours of three screenshots'}), gone at 0 (${toBack ? 'one flat colour where it was' : 'the page behind it shows at full strength'}) and back at 1`,
            pass: measured !== null && Math.abs(measured - 0.5) <= tolerance && flatAtZero && colorDistance(mean(first), mean(shownOne)) <= (stationary ? 3 : 25) && colorVariety(shownOne, box) >= 8,
            actual: { ...row.alphaAtHalf, meanColour: row.meanColour, distinctColoursAtZero: row.distinctColoursAtZero, distinctColoursAtOne: row.distinctColoursAtOne, sceneStandsStill: stationary },
          });
          t.check({
            id: `${name}/page-not-dimmed`,
            title: `${name}: at 0.5 the page ${toBack ? 'above the preview' : 'around the preview'} is drawn at full strength - the alpha is the preview's, not the WebView's`,
            pass: pageAtHalf >= 0.995,
            actual: { shareOfThePageAtFullStrength: pageAtHalf },
          });
          // Stills and samples come from the camera, not from the view: they are as bright at alpha 0 as at 1.
          const captureAtOne = await t.call(`${name}-capture-at-1`, 'capture', {});
          const sampleAtOne = await t.call(`${name}-sample-at-1`, 'captureSample', { quality: 85 });
          const means = { captureAtZero: await pictureMean(captureAtZero), captureAtOne: await pictureMean(captureAtOne), sampleAtZero: await pictureMean(sampleAtZero), sampleAtOne: await pictureMean(sampleAtOne) };
          const allowed = stationary ? 6 : 30;
          t.check({
            id: `${name}/alive-at-zero`,
            title: `${name}: at alpha 0 isCameraStarted() is true, and a capture and a sample resolve with pictures as bright as at alpha 1 (mean colour within ${allowed} levels) - nothing but the view is dimmed`,
            pass:
              ready.result?.value === true &&
              Object.values(means).every((value) => value !== null) &&
              colorDistance(means.captureAtZero, means.captureAtOne) <= allowed &&
              colorDistance(means.sampleAtZero, means.sampleAtOne) <= allowed,
            actual: { isCameraStarted: ready.result ?? ready.error, capture: brief(captureAtZero.record), sample: brief(sampleAtZero.record), meanColour: Object.fromEntries(Object.entries(means).map(([key, value]) => [key, value && round(value)])) },
          });
        } else {
          const allowed = stationary ? 3 : 25;
          t.check({
            id: `${name}/unchanged`,
            title: `${name}: without enableOpacity the preview on screen is the same after setOpacity(0.5) and setOpacity(0) (mean colour within ${allowed} levels of the picture at the start, still a camera picture)`,
            pass: colorDistance(mean(shownHalf), full) <= allowed && colorDistance(mean(shownZero), full) <= allowed && colorVariety(shownZero, box) >= 8 && ready.result?.value === true && captureAtZero.record.outcome === 'resolved' && sampleAtZero.record.outcome === 'resolved',
            actual: { meanColour: row.meanColour, distinctColoursAfterZero: row.distinctColoursAtZero, isCameraStarted: ready.result ?? ready.error },
          });
        }

        // Once, on the rear camera in front of the page: values the form would not send, a flip and a new session.
        if (enableOpacity && !toBack && position === 'rear') {
          const odd = {};
          for (const [label, args, wanted] of [
            ['2', { opacity: 2 }, 1],
            ['-0.5', { opacity: -0.5 }, 0],
            ['"0.5" (a string)', { opacity: '0.5' }, 1],
            ['null', { opacity: null }, 1],
            ['missing', {}, 1],
          ]) {
            const mark = logMark();
            const record = await rawCall('setOpacity', args);
            const line = logSince(mark, / opacity alpha=/).at(-1) ?? null;
            odd[label] = { outcome: record.error ?? record.outcome, applied: line ? Number(/alpha=(-?[\d.]+)/.exec(line)[1]) : null, wanted };
          }
          t.check({
            id: `${name}/odd-values`,
            title: `${name}: a value outside 0 to 1 is brought to the nearer end, and a value that is no number or is missing means 1; each call resolves`,
            pass: Object.values(odd).every((entry) => entry.outcome === 'resolved' && entry.applied === entry.wanted),
            actual: odd,
          });

          // The alpha belongs to the session: the view of the other lens has it too.
          await set(0.5);
          const flip = await harness.call('flip');
          const flippedHalf = await shoot('flipped-at-0.5');
          await set(0);
          const flippedZero = await shoot('flipped-at-0');
          await set(1);
          const flippedOne = await shoot('flipped-at-1');
          const afterFlip = alphaFromMeans({ shown: mean(flippedHalf), behind: mean(flippedZero), full: mean(flippedOne) });
          t.check({
            id: `${name}/kept-over-a-flip`,
            title: `${name}: the alpha set before a flip() is the alpha of the preview after it (0.5 within 0.12, from the mean colours of three screenshots)`,
            pass: flip.outcome === 'resolved' && afterFlip.alpha !== null && Math.abs(afterFlip.alpha - 0.5) <= 0.12,
            actual: { flip: brief(flip), alpha: afterFlip.alpha, contrast: Math.round(afterFlip.contrast) },
          });

          // And it ends with the session: the next one is fully opaque again.
          await set(0.5);
          await t.stop();
          await t.start({ position, toBack, ...RECT, enableOpacity: true });
          const fresh = await shoot('new-session');
          const inNewSession = alphaFromMeans({ shown: mean(fresh), behind: mean(shownZero), full });
          t.check({
            id: `${name}/new-session`,
            title: `${name}: a session that was stopped at 0.5 leaves nothing behind - the next session's preview is fully opaque (alpha at least ${stationary ? 0.96 : 0.85})`,
            pass: inNewSession.alpha !== null && inNewSession.alpha >= (stationary ? 0.96 : 0.85),
            actual: { alpha: inNewSession.alpha, meanColour: round(mean(fresh)), meanColourAtOneBefore: round(full) },
          });
        }
        await t.stop();
      }
    }
  }
  measurements.opacity = table;
  t.note(`opacity per session (reported; the checks above are judged): ${JSON.stringify(table)}`);
});

defineCase('gestures', 'enableZoom: pinch to zoom and tap to focus by real touches, in front of and behind the page, and not without the option (C7)', async (t) => {
  // In front of the page: a rectangle with a margin on every side, so that there is a page to touch around it.
  const RECT = { x: 40, y: 120, width: 240, height: 320 };
  const pinching = pinchInput(touch.pinchSupport());
  const pinchable = pinchPlan(pinching, VERIFIED);
  const canPinch = pinchable.action === 'run';
  const noPinch = `a two-finger gesture cannot be sent to this device (${pinchable.reason}); the instrumented tests gs02 to gs08 inject pinches`;
  if (pinchable.action === 'fail') {
    // An emulator takes a pinch through its console, and this run only works on a verified
    // emulator. Not finding its touch screen - or anything else that says no pinch can be sent - is
    // a fault of the run, not a property of the device: the pinch checks below are left out, and
    // that is a failure.
    t.check({ id: 'pinch-input', title: 'A two-finger gesture can be sent to this emulator: its touch screen is found (without it the pinch checks of this case are left out)', pass: false, actual: { reason: pinchable.reason, support: touch.pinchSupport() } });
  }
  const table = {};
  const near = (actual, wanted) => Math.abs(actual - wanted) <= wanted * 0.08;
  /** The soft keyboard takes BACK for itself: it must be gone before BACK is meant for the app. */
  const keyboardShown = () => /mInputShown=true/.test(device.tryShell('dumpsys input_method | grep -m1 mInputShown'));
  async function closeKeyboard() {
    await page.evaluate('document.activeElement?.blur?.()');
    await sleep(700);
    if (keyboardShown()) {
      touch.back();
      await sleep(700);
    }
    return !keyboardShown();
  }
  /** BACK, and whether the app's own handler saw it and stopped the preview. */
  async function backStopsThePreview() {
    await harness.clearLog();
    touch.back();
    let stopped = false;
    for (let attempt = 0; attempt < 20 && !stopped; attempt++) {
      await sleep(250);
      stopped = (await harness.call('isCameraStarted')).result?.value === false;
    }
    const log = await harness.log();
    return { stopped, handled: log.some((entry) => entry.kind === 'lifecycle' && /hardware back: stopping the preview/.test(entry.text ?? '')), appStillInFront: device.tryShell('dumpsys window | grep -m1 mCurrentFocus').includes(appId) };
  }

  // ---- (a) without enableZoom nothing happens
  let startMark = logMark();
  await t.start({ position: 'rear', toBack: false, ...RECT });
  let created = fields(logSince(startMark, / session created /).at(-1));
  let box = await measurePreview('gestures-off-rect');
  await harness.setChromeHidden(true);
  if (box) {
    const tap = await tapAt(inBox(box, 0.25, 0.3));
    const pinch = canPinch ? await pinchAt(inBox(box, 0.5, 0.5), box.width * 0.25, box.width * 0.5) : null;
    t.check({
      id: 'off/nothing-happens',
      title: 'Without enableZoom a tap and a pinch inside the preview ask the camera for nothing: no focus request, no zoom request',
      pass: created.enableZoom === 'false' && tap.focus.length === 0 && (!pinch || (pinch.pinch.length === 0 && pinch.zoomRequests === 0)),
      actual: { logged: { enableZoom: created.enableZoom }, tap, pinch: pinch ?? noPinch },
    });
  } else {
    t.check({ id: 'off/nothing-happens', title: 'Without enableZoom: the preview rectangle is found on screen', pass: false, actual: { box } });
  }
  await harness.setChromeHidden(false);
  await t.stop();

  // ---- (b) in front of the page
  startMark = logMark();
  await t.start({ position: 'rear', toBack: false, enableZoom: true, ...RECT });
  created = fields(logSince(startMark, / session created /).at(-1));
  box = await measurePreview('gestures-in-front-rect');
  if (!box) {
    t.check({ id: 'in-front/rectangle', title: 'In front of the page: the preview rectangle is found on screen', pass: false, actual: { box } });
    await t.stop();
  } else {
    await harness.setChromeHidden(true);
    // The panel sits below the preview, outside it.
    await installProbe({ left: RECT.x, top: RECT.y + RECT.height + 16, width: RECT.width, height: 150 });
    const first = await tapAt(inBox(box, 0.25, 0.3));
    const second = await tapAt(inBox(box, 0.8, 0.75));
    t.check({
      id: 'in-front/tap-focuses',
      title: 'In front of the page: a tap inside the preview asks for focus and exposure at the point of the view that was touched (two taps, each within 4 px), or the camera says that it has none for that point',
      pass: created.enableZoom === 'true' && focusedAt(first.focus, box, 0.25, 0.3) && focusedAt(second.focus, box, 0.8, 0.75),
      actual: { first, second, rectangle: [box.width, box.height] },
    });
    measurements.focus = { inFront: { first: first.focus[0], answers: [...first.focusAnswers, ...second.focusAnswers] } };

    const beside = await tapAt({ x: box.right + 12 * environment.devicePixelRatio, y: box.top + box.height / 2 });
    const button = await tapAt(await elementPoint('#cph-probe-button'));
    const afterButton = await probeState();
    t.check({
      id: 'in-front/outside-is-the-pages',
      title: 'In front of the page: a tap beside the preview and a tap on a button of the page below it ask the camera for nothing, and the button is clicked',
      pass: beside.focus.length === 0 && button.focus.length === 0 && afterButton?.clicks === 1,
      actual: { beside: beside.focus, onTheButton: button.focus, buttonClicks: afterButton?.clicks ?? null },
    });

    // The text field of the page keeps the keyboard focus while the preview is touched.
    touch.tap(...Object.values(await elementPoint('#cph-probe-input')));
    await sleep(900);
    const focusedField = await probeState();
    const whileFocused = await tapAt(inBox(box, 0.5, 0.2));
    const stillFocused = await probeState();
    device.shell('input text 42');
    await sleep(700);
    const typed = await probeState();
    const keyboardClosed = await closeKeyboard();
    t.check({
      id: 'in-front/keyboard-focus',
      title: 'In front of the page: a text field of the page that has the focus keeps it when the preview is tapped - the tap still reaches the camera - and what is typed afterwards goes into the field',
      pass: focusedField?.inputFocused === true && whileFocused.focus.length === 1 && stillFocused?.inputFocused === true && stillFocused.documentHasFocus === true && typed?.value === '42' && keyboardClosed,
      actual: { focusedByTheTap: focusedField?.inputFocused, focusRequests: whileFocused.focus.length, focusedAfterTheTapOnThePreview: stillFocused?.inputFocused, documentHasFocus: stillFocused?.documentHasFocus, typed: typed?.value, keyboardClosed },
    });

    const drag = await gesture(() => touch.drag(inBox(box, 0.3, 0.3), inBox(box, 0.3, 0.7), 350));
    const longPress = await gesture(() => touch.press(...Object.values(inBox(box, 0.6, 0.4)), 900), { settleMs: 500 });
    t.check({
      id: 'in-front/not-a-tap',
      title: 'In front of the page: a drag and a long press inside the preview are no tap - no focus request',
      pass: drag.focus.length === 0 && longPress.focus.length === 0,
      actual: { drag: drag.focus, longPress: longPress.focus },
    });

    const pinchTitle = 'In front of the page: two fingers moving apart to twice their distance zoom in proportion, within the lens\'s range (a lens that does not zoom stays as it is and is asked for nothing); the pinch is no tap; a capture is logged with that ratio; pinching back returns';
    if (canPinch) {
      const out = await pinchAt(inBox(box, 0.5, 0.5), box.width * 0.25, box.width * 0.5);
      const outward = readPinch('gestures/in-front/pinch-zooms (the outward pinch)', pinching, box, out);
      const picture = await t.call('in-front-zoomed', 'capture', {});
      const pictureZoom = Number(captureLine().zoom);
      const back = await pinchAt(inBox(box, 0.5, 0.5), box.width * 0.5, box.width * 0.25);
      const returned = readPinch('gestures/in-front/pinch-zooms (the pinch back)', pinching, box, back);
      const outside = await pinchAt({ x: box.left + box.width / 2, y: box.bottom + 60 * environment.devicePixelRatio }, box.width * 0.25, box.width * 0.5);
      // Both pinches are judged from every line they logged and against the history of the lens;
      // a reading that is missing, not known or contradicted fails the check and is named in it.
      const pair = judgePinchPair({ out: outward, back: returned, pictureZoom });
      table.inFront = { out: outward.reading, pictureZoom, back: returned.reading, zoomRequests: [out.zoomRequests, back.zoomRequests], outside: outside.zoomRequests };
      t.check({
        id: 'in-front/pinch-zooms',
        title: pinchTitle,
        pass: out.focus.length === 0 && back.focus.length === 0 && picture.record.outcome === 'resolved' && pair.pass,
        actual: { ...table.inFront, lensZooms: pair.lensZooms, problems: pair.problems, linesLogged: [out.pinch.length, back.pinch.length], focusRequestsDuringThePinches: out.focus.length + back.focus.length, picture: brief(picture.record) },
      });
      t.check({
        id: 'in-front/pinch-outside',
        title: 'In front of the page: two fingers moving apart below the preview, on the page, ask the camera for nothing',
        pass: outside.pinch.length === 0 && outside.zoomRequests === 0 && outside.focus.length === 0,
        actual: outside,
      });
    } else {
      t.skip({ id: 'in-front/pinch-zooms', title: pinchTitle, reason: noPinch });
    }

    await removeProbe();
    const back = await backStopsThePreview();
    t.check({
      id: 'in-front/back',
      title: 'In front of the page: BACK reaches the app although the preview is on top and takes touches - the app\'s own handler stops the preview',
      pass: back.stopped && back.handled && back.appStillInFront,
      actual: back,
    });
    await harness.setChromeHidden(false);
    await t.stop();
  }

  // ---- (c) behind the page, as the BOSS811 application uses it: paddingBottom 56, no height
  const FOOTER = { position: 'rear', paddingBottom: 56, disableAudio: true };
  await t.start({ ...FOOTER, toBack: false });
  const footerBox = await measurePreview('gestures-footer-rect');
  const inFrontRectangle = boundLine().R;
  await t.stop();
  startMark = logMark();
  await t.start({ ...FOOTER, toBack: true, enableZoom: true });
  created = fields(logSince(startMark, / session created /).at(-1));
  if (!footerBox || boundLine().R !== inFrontRectangle) {
    t.check({ id: 'behind/rectangle', title: 'Behind the page: the session logs the rectangle that was measured in front of the page', pass: false, actual: { box: footerBox, inFront: inFrontRectangle, behind: boundLine().R } });
    await t.stop();
  } else {
    box = footerBox;
    await harness.setChromeHidden(true);
    // The panel lies over the preview this time: the page is above the camera picture.
    const PANEL = { left: 24, top: 220, width: 200, height: 200 };
    await installProbe(PANEL);
    const open = await tapAt(inBox(box, 0.8, 0.12));
    t.check({
      id: 'behind/tap-focuses',
      title: 'Behind the page (paddingBottom 56, height omitted, toBack: true): a tap on the page where the preview shows through asks for focus at the point of the view under it, within 4 px',
      pass: created.enableZoom === 'true' && created.toBack === 'true' && focusedAt(open.focus, box, 0.8, 0.12),
      actual: { tap: open, rectangle: [box.width, box.height] },
    });
    measurements.focus = { ...measurements.focus, behind: { first: open.focus[0], answers: open.focusAnswers } };

    const buttonPoint = await elementPoint('#cph-probe-button');
    const button = await tapAt(buttonPoint);
    const afterButton = await probeState();
    // A third of the way down the footer: clear of the preview above and of the system's own strip at the very bottom.
    const footerPoint = { x: box.left + box.width / 2, y: box.bottom + (frame.box.bottom - box.bottom) * 0.3 };
    const footer = await tapAt(footerPoint);
    const afterFooter = await probeState();
    const footerClick = afterFooter?.pageClicks.at(-1) ?? null;
    t.check({
      id: 'behind/page-keeps-its-touches',
      title: 'Behind the page: a button of the page over the preview is clicked by a tap (the camera, which is under it, is asked for focus at that point as well); a tap in the 56 dp footer below the preview is the page\'s alone - the page gets its click there and the camera is asked for nothing',
      pass: afterButton?.clicks === 1 && button.focus.length === 1 && insideBox(box, buttonPoint) && footer.focus.length === 0 && footerClick !== null && (afterFooter?.pageClicks.length ?? 0) === (afterButton?.pageClicks.length ?? 0) + 1 && Math.abs(pagePoint(footerClick.x, footerClick.y).y - footerPoint.y) <= 6,
      actual: { buttonClicks: afterButton?.clicks ?? null, focusRequestsForTheButton: button.focus, focusRequestsInTheFooter: footer.focus, clickInTheFooter: footerClick, footerHeightPx: frame.box.bottom - box.bottom },
    });

    const scroll = await gesture(async () => {
      const from = await elementPoint('#cph-touch-probe', { fy: 0.85 });
      const to = await elementPoint('#cph-touch-probe', { fy: 0.2 });
      touch.drag(from, to, 400);
    });
    const afterScroll = await probeState();
    await page.evaluate(`document.getElementById('cph-touch-probe').scrollTop = 0`);
    await sleep(300);
    touch.tap(...Object.values(await elementPoint('#cph-probe-input')));
    await sleep(900);
    const focusedField = await probeState();
    device.shell('input text 42');
    await sleep(700);
    const typed = await probeState();
    const keyboardClosed = await closeKeyboard();
    t.check({
      id: 'behind/scrolling-and-typing',
      title: 'Behind the page: a drag scrolls the page\'s panel and is no tap for the camera; a tap on the page\'s text field gives it the focus and what is typed goes into it',
      pass: afterScroll?.scrollTop > 0 && scroll.focus.length === 0 && focusedField?.inputFocused === true && typed?.value === '42' && keyboardClosed,
      actual: { scrolledByPx: afterScroll?.scrollTop ?? null, focusRequestsDuringTheDrag: scroll.focus.length, fieldFocused: focusedField?.inputFocused, typed: typed?.value, keyboardClosed },
    });

    const pinchTitle = 'Behind the page: two fingers moving apart on the page over the preview zoom the camera in proportion, within the lens\'s range; in the footer they ask for nothing';
    if (canPinch) {
      const center = inBox(box, 0.5, 0.72);
      const out = await pinchAt(center, box.width * 0.25, box.width * 0.5);
      const outward = readPinch('gestures/behind/pinch-zooms (the outward pinch)', pinching, box, out);
      const back = await pinchAt(center, box.width * 0.5, box.width * 0.25);
      const returned = readPinch('gestures/behind/pinch-zooms (the pinch back)', pinching, box, back);
      const inFooter = await pinchAt(footerPoint, box.width * 0.25, box.width * 0.5);
      // As in front of the page: both pinches, every line, the history of the lens.
      const pair = judgePinchPair({ out: outward, back: returned });
      table.behind = { out: outward.reading, back: returned.reading, zoomRequests: [out.zoomRequests, back.zoomRequests], inTheFooter: inFooter.zoomRequests };
      t.check({
        id: 'behind/pinch-zooms',
        title: pinchTitle,
        pass: out.focus.length === 0 && inFooter.pinch.length === 0 && inFooter.zoomRequests === 0 && pair.pass,
        actual: { ...table.behind, lensZooms: pair.lensZooms, problems: pair.problems, linesLogged: [out.pinch.length, back.pinch.length], linesLoggedInTheFooter: inFooter.pinch.length },
      });
    } else {
      t.skip({ id: 'behind/pinch-zooms', title: pinchTitle, reason: noPinch });
    }
    await removeProbe();

    // The app's own controls, with real touches: the Sample button of the dock, and its panel.
    await harness.setChromeHidden(false);
    await sleep(500);
    await harness.clearLog();
    const samplePoint = await elementPoint('[data-testid="dock-sample"]');
    const sampleTap = samplePoint ? await gesture(() => touch.tap(samplePoint.x, samplePoint.y), { settleMs: 2500 }) : null;
    const appLog = await harness.log();
    const sampled = appLog.filter((entry) => entry.method === 'captureSample' && entry.kind === 'resolved').length;
    const expectedFocus = samplePoint && insideBox(box, samplePoint) ? 1 : 0;
    t.check({
      id: 'behind/app-button',
      title: 'Behind the page: the app\'s own Sample button, tapped for real, takes a sample; the camera is asked for focus only when the button lies over the preview',
      pass: sampleTap !== null && sampled === 1 && sampleTap.focus.length === expectedFocus,
      actual: { samplesResolved: sampled, buttonOverThePreview: expectedFocus === 1, focusRequests: sampleTap?.focus ?? null },
    });
    const back = await backStopsThePreview();
    t.check({
      id: 'behind/back',
      title: 'Behind the page: BACK reaches the app - its own handler stops the preview',
      pass: back.stopped && back.handled && back.appStillInFront,
      actual: back,
    });
    await t.stop();
  }

  // ---- (d) the zoom belongs to the session and to the lens
  const keptTitle = 'The zoom ratio set by a pinch is asked of the camera again after the display is turned and after HOME and back, and is forgotten by a flip';
  await t.start({ position: 'rear', toBack: false, enableZoom: true, ...RECT });
  box = await measurePreview('gestures-kept-rect');
  const probing = canPinch && box ? await pinchAt(inBox(box, 0.5, 0.5), box.width * 0.25, box.width * 0.5) : null;
  // Two things that must not be mixed up: the lens reported a range without room in it (a measured
  // fact: nothing to keep), and the measurement itself did not happen or cannot be trusted - no
  // pinch could be sent, no rectangle, no line, no numbers, a range the camera did not give, a
  // reading that contradicts another one of the same lens (a failure). lib/zoom-reading.mjs.
  const lens = readPinch('gestures/zoom-kept', pinching, box, probing);
  const kept = zoomCheckPlan(lens, VERIFIED);
  const probe = lens.reading;
  table.lens = { kind: lens.kind, reason: lens.reason };
  if (kept.action === 'fail') {
    t.check({ id: 'zoom-kept', title: `${keptTitle} - for which the zoom range of the lens has to be read first`, pass: false, actual: { measurement: 'broken', reason: kept.reason, previewRectangle: box, pinch: probing } });
  } else if (kept.action === 'skip' && !kept.measured) {
    // Not on the verified emulator this run works on; kept for a target that is established not to be one.
    t.skip({ id: 'zoom-kept', title: keptTitle, reason: noPinch });
  } else if (kept.action === 'skip') {
    t.skip({ id: 'zoom-kept', title: keptTitle, reason: `the rear lens of this device does not zoom (measured: range ${probe.min}..${probe.max}, from the line the session logged when the pinch ended): there is no ratio to keep; shown by the instrumented test zm01 on a camera that zooms, and to be confirmed on a phone` });
  } else {
    const turnMark = logMark();
    await rotateTo(1);
    const afterTurn = await awaitLog(turnMark, / zoom restored on g\d+/);
    const turned = await t.call('zoom-after-turn', 'capture', {});
    const zoomAfterTurn = Number(captureLine().zoom);
    await rotateTo(0);
    const homeMark = logMark();
    const ready = await leaveAndReturn();
    const afterHome = await awaitLog(homeMark, / zoom restored on g\d+/);
    const resumed = await t.call('zoom-after-resume', 'capture', {});
    const zoomAfterHome = Number(captureLine().zoom);
    const flip = await harness.call('flip');
    const flipped = await t.call('zoom-after-flip', 'capture', {});
    const zoomAfterFlip = Number(captureLine().zoom);
    table.kept = { set: probe.ratio, afterTurn: zoomAfterTurn, afterHome: zoomAfterHome, afterFlip: zoomAfterFlip };
    t.check({
      id: 'zoom-kept',
      title: keptTitle,
      pass: probe.ratio - probe.min > FIXED_RANGE_EPSILON && afterTurn !== null && turned.record.outcome === 'resolved' && near(zoomAfterTurn, probe.ratio) && ready && afterHome !== null && resumed.record.outcome === 'resolved' && near(zoomAfterHome, probe.ratio) && flip.outcome === 'resolved' && flipped.record.outcome === 'resolved' && zoomAfterFlip === 1,
      actual: { ...table.kept, range: [probe.min, probe.max], restoredAfterTurn: afterTurn?.replace(/^.*: /, '') ?? null, restoredAfterHome: afterHome?.replace(/^.*: /, '') ?? null, flip: brief(flip) },
    });
  }
  device.tryShell('settings put system user_rotation 0');
  await t.stop();
  measurements.gestures = table;
  t.note(`gestures (reported; the checks above are judged): touch screen ${JSON.stringify(touch.describe())}; ${JSON.stringify(table)}; focus ${JSON.stringify(measurements.focus ?? null)}`);
});

defineCase('zoomed-large-request', 'A zoomed preview and a capture that needs a larger still stream: what the preview showed at the shutter is what the picture shows (C7 with D11b)', async (t) => {
  const REQUEST = { width: 8000, height: 6000 };
  const title = 'A capture({ width: 8000, height: 6000 }) from a zoomed preview binds the larger still stream once, with the zoom and the flash mode asked of the camera again before the shutter; the repeat and a capture without dimensions keep the zoom';
  const pinching = pinchInput(touch.pinchSupport());
  const pinchable = pinchPlan(pinching, VERIFIED);
  if (pinchable.action === 'skip') {
    // Not on the verified emulator this run works on; kept for a target that is established not to be one.
    t.skip({ id: 'zoom-survives-the-upgrade', title, reason: `a two-finger gesture cannot be sent to this device (${pinchable.reason}); the instrumented tests zm02 and fl11 cover the order` });
    return;
  }
  if (pinchable.action === 'fail') {
    t.check({ id: 'zoom-survives-the-upgrade', title: `${title} - for which a pinch has to be sent first`, pass: false, actual: { measurement: 'broken', reason: pinchable.reason, support: touch.pinchSupport() } });
    return;
  }
  const dims = (image) => (image ? `${image.encodedWidth}x${image.encodedHeight}` : null);
  const rebindLines = () => countLines(/ generation g\d+ STILL_STREAM /);
  let done = false;
  // Why a rectangle was left out. `reasons` are measured facts about the camera - no larger still
  // stream for this rectangle, a zoom range without room in it; with only those the check is
  // genuinely not possible here. `broken` are measurements that did not happen - a list that could
  // not be read, no rectangle on screen, no line or no numbers for the pinch - and those fail.
  const reasons = [];
  const broken = [];
  for (const [name, rectangle] of [
    ['full', {}],
    ['square', { x: 40, y: 120, width: 200, height: 200 }],
    ['nearly-16-9', { x: 8, y: 120, width: 344, height: 200 }],
    ['three-by-four', { x: 40, y: 120, width: 180, height: 240 }],
  ]) {
    const startMark = logMark();
    await t.start({ position: 'rear', toBack: false, enableZoom: true, disableExifHeaderStripping: false, ...rectangle });
    const before = boundLine();
    const unit = flashBound(startMark).flashUnit === 'true';
    const read = { sizes: parseSizes(before.stillSizesOnOffer), rotationDegrees: Number(before.rotationDegrees), rectangle: size(before.R), bound: size(before.still), boundCrop: rect(before.stillCrop) };
    const unreadable = unreadableStillStreams(before, read);
    if (unreadable) {
      broken.push(`${name}: ${unreadable}`);
      await t.stop();
      continue;
    }
    const expected = expectedForOversizeRequest(read);
    if (!expected.rebind) {
      reasons.push(`${name}: no still size on offer gives more of this rectangle (bound ${before.still}, on offer ${before.stillSizesOnOffer})`);
      await t.stop();
      continue;
    }
    let box = await measurePreview(`zoomed-large-request-${name}-wide`);
    const wideShot = lastShot;
    // The unzoomed picture first: what the zoomed one must NOT look like.
    const wide = await t.call(`${name}-wide`, 'capture', {});
    const pinch = box ? await pinchAt(inBox(box, 0.5, 0.5), box.width * 0.25, box.width * 0.5) : null;
    const lens = readPinch(`zoomed-large-request/${name}`, pinching, box, pinch);
    const zoomed = zoomCheckPlan(lens, VERIFIED);
    if (zoomed.action !== 'run') {
      // Only a range that was read and has no room in it is a fact about the camera; a range that
      // is missing, unknown or contradicted is a measurement that failed.
      (zoomed.action === 'skip' && zoomed.measured ? reasons : broken).push(`${name}: ${zoomed.reason}`);
      await t.stop();
      continue;
    }
    const pinched = lens.reading;
    const flash = unit ? await harness.call('setFlashMode', { flashMode: 'auto' }) : null;
    box = await measurePreview(`zoomed-large-request-${name}-pre-shutter`);
    const preShutter = lastShot;
    const linesBefore = rebindLines();
    const mark = logMark();
    const first = await t.call(`${name}-large`, 'capture', REQUEST);
    const firstLine = captureLine();
    const after = boundLine();
    const order = logSince(mark, / (generation g\d+ STILL_STREAM|zoom restored on g\d+|capture resumed on g\d+|flash bound g\d+)/).map((line) => line.replace(/^.*CameraXPreviewSession\(\s*\d+\): /, '').slice(0, 60));
    const restoredAt = order.findIndex((line) => /^zoom restored on/.test(line));
    const resumedAt = order.findIndex((line) => /^capture resumed on/.test(line));
    const flashAfter = fields(logSince(mark, / flash bound g\d+ /).at(-1));
    await measurePreview(`zoomed-large-request-${name}-replacement`);
    const replacement = lastShot;
    const repeat = await t.call(`${name}-large-repeat`, 'capture', REQUEST);
    const repeatLine = captureLine();
    const rebinds = rebindLines() - linesBefore;
    const plain = await t.call(`${name}-default-after`, 'capture', {});
    const plainLine = captureLine();
    const near = (actual) => Math.abs(Number(actual) - pinched.ratio) <= pinched.ratio * 0.08;
    const row = {
      rectangle: before.R,
      zoom: { set: pinched.ratio, range: [pinched.min, pinched.max], large: firstLine.zoom, repeat: repeatLine.zoom, default: plainLine.zoom },
      flash: { unit, set: flash ? brief(flash) : 'nothing (no flash unit)', large: firstLine.flash, boundAgain: flashAfter.mode ?? null },
      rebinds,
      streams: { before: before.still, after: after.still },
      pictures: { wide: dims(wide.image), large: dims(first.image), repeat: dims(repeat.image), default: dims(plain.image) },
      waitedForStillStreamMs: Number(firstLine.waitedForStillStreamMs),
      order,
    };
    t.check({
      id: 'zoom-survives-the-upgrade',
      title: `${title} (rectangle ${name})`,
      pass:
        pinched.ratio - pinched.min > FIXED_RANGE_EPSILON &&
        first.record.outcome === 'resolved' &&
        repeat.record.outcome === 'resolved' &&
        plain.record.outcome === 'resolved' &&
        rebinds === 1 &&
        after.still === `${expected.to.width}x${expected.to.height}` &&
        restoredAt >= 0 &&
        resumedAt > restoredAt &&
        Number(firstLine.waitedForStillStreamMs) >= 0 &&
        Number(repeatLine.waitedForStillStreamMs) === -1 &&
        near(firstLine.zoom) &&
        near(repeatLine.zoom) &&
        near(plainLine.zoom) &&
        (!unit || (flash.outcome === 'resolved' && firstLine.flash === 'auto' && flashAfter.mode === 'auto')) &&
        dims(repeat.image) === dims(first.image) &&
        !!first.image &&
        !!wide.image &&
        first.image.encodedWidth * first.image.encodedHeight > wide.image.encodedWidth * wide.image.encodedHeight,
      actual: first.record.error ?? row,
    });

    // What the pictures show. With the stationary test scene the marks are compared exactly; with
    // any other picture the layout of light and dark is, against the unzoomed picture as a control.
    const landmark = await landmarks(t, `${name}-large`, first, { exifPreserving: false, id: 'landmarks-pre-shutter', what: 'the large picture against the zoomed preview before the shutter', shot: preShutter, origin: { x: rectangle.x ?? 0, y: rectangle.y ?? 0 } });
    if (landmark !== null) {
      await landmarks(t, `${name}-large-repeat`, repeat, { exifPreserving: false, id: 'landmarks-replacement', what: 'the repeat against the preview on the larger stream', shot: replacement, origin: { x: rectangle.x ?? 0, y: rectangle.y ?? 0 } });
    }
    const grid = (shot) => coarse(cropImage(shot.image, shot.box));
    const picture = async (capture, part) => coarse(await decodeJpeg(capture.bytes), part ? { part } : {});
    const zoomedPreview = grid(preShutter);
    const likeness = {
      largeAgainstZoomedPreview: unlikeness(zoomedPreview, await picture(first)),
      repeatAgainstReplacementPreview: unlikeness(grid(replacement), await picture(repeat)),
      defaultAgainstReplacementPreview: unlikeness(grid(replacement), await picture(plain)),
      control_widePictureAgainstZoomedPreview: unlikeness(zoomedPreview, await picture(wide)),
      control_middleOfWidePictureAgainstZoomedPreview: unlikeness(zoomedPreview, await picture(wide, middlePart(pinched.ratio))),
      control_widePreviewAgainstZoomedPreview: unlikeness(zoomedPreview, grid(wideShot)),
    };
    const worst = Math.max(likeness.largeAgainstZoomedPreview, likeness.repeatAgainstReplacementPreview, likeness.defaultAgainstReplacementPreview);
    t.check({
      id: 'content',
      title: 'The large picture, its repeat and the capture without dimensions show what the zoomed preview showed: each is more like the preview next to it than the unzoomed picture is like the zoomed preview, by half at least (layout of light and dark on a 24 by 24 grid; the scene of this camera may move between a screenshot and a picture)',
      pass: worst <= likeness.control_widePictureAgainstZoomedPreview * 0.5 && likeness.control_widePictureAgainstZoomedPreview >= 6,
      actual: { ...likeness, zoom: pinched.ratio },
    });
    measurements.zoomedLargeRequest = { ...row, likeness };
    done = true;
    await t.stop();
    break;
  }
  if (broken.length > 0) {
    t.check({
      id: 'measurement',
      title: 'Every rectangle that was tried could be measured: the still sizes the session has on offer, the preview rectangle on screen, and the zoom range a pinch reports',
      pass: false,
      actual: { broken, measuredAndLeftOut: reasons },
    });
  }
  if (!done && broken.length === 0) {
    t.skip({
      id: 'zoom-survives-the-upgrade',
      title,
      reason: `no rectangle on this device has both a lens that zooms and a larger still stream to bind, as measured (${reasons.join('; ')}); the instrumented tests zm02 (a camera that zooms) and fl11, fl12, fl13 (seams) cover it, and it is to be confirmed on a phone`,
    });
  } else if (!done) {
    t.skip({
      id: 'zoom-survives-the-upgrade',
      title,
      status: 'blocked',
      reason: `not shown, and not because of the camera: a measurement failed (the failed check zoomed-large-request/measurement: ${broken.join('; ')})${reasons.length > 0 ? `; measured and left out: ${reasons.join('; ')}` : ''}`,
    });
  }
});

defineCase('host-state', 'The host after a session: the orientation lock and the background of the WebView (C5, C6)', async (t) => {
  const LOCKED = 'SCREEN_ORIENTATION_LOCKED';
  const background = (name) => webViewBackground(`host-state-${name}`);
  const waitForRotation = async (wanted) => {
    for (let attempt = 0; attempt < 20 && displayRotation() !== wanted; attempt++) {
      await sleep(250);
    }
    return displayRotation();
  };

  // A freshly started app: the WebView has the background Capacitor gave it and nothing was ever changed.
  page?.close();
  device.tryShell(`am force-stop ${appId}`);
  device.removeForward(port);
  device.launch(appId);
  await attach();
  await harness.reset();
  await sleep(1000);
  const pristine = await background('pristine');
  const before = requestedOrientation();
  if (before === null) {
    t.note('the system does not report the requested orientation of the activity on this device (dumpsys activity activities, mCurrentAppOrientation); the lock is judged by whether the display follows a turn');
  }
  const knows = before !== null;

  // ---- a locked session; a second start() and a second stop() are turned away and change nothing
  const lockedStart = await harness.call('start', { position: 'rear', toBack: true, lockAndroidOrientation: true });
  const whileLocked = requestedOrientation();
  const seenThrough = await background('during-a-session');
  await rotateTo(1);
  const heldAt = displayRotation();
  const duplicate = await harness.call('start', { position: 'rear', toBack: true });
  const afterDuplicate = requestedOrientation();
  const stop = await harness.call('stop');
  const followed = await waitForRotation(1);
  const afterStop = requestedOrientation();
  const redundant = await harness.call('stop');
  const afterRedundant = requestedOrientation();
  await rotateTo(0);
  t.check({
    id: 'lock/held-and-released',
    title: 'lockAndroidOrientation: the display stays as it was while the preview runs although the device is turned; a second start() rejects with "camera already started" and leaves the lock in place; stop() gives the activity back the orientation it asked for before, and the display follows the turn; a second stop() rejects with "camera already stopped" and changes nothing',
    pass:
      lockedStart.outcome === 'resolved' &&
      heldAt === 0 &&
      duplicate.outcome === 'rejected' &&
      duplicate.error === 'camera already started' &&
      stop.outcome === 'resolved' &&
      followed === 1 &&
      redundant.outcome === 'rejected' &&
      redundant.error === 'camera already stopped' &&
      (!knows || (whileLocked === LOCKED && afterDuplicate === LOCKED && afterStop === before && afterRedundant === before)),
    actual: { start: brief(lockedStart), requested: { before, whileLocked, afterTheRejectedStart: afterDuplicate, afterStop, afterTheRejectedStop: afterRedundant }, displayRotation: { turnedWhileLocked: heldAt, afterStop: followed }, secondStart: brief(duplicate), stop: brief(stop), secondStop: brief(redundant) },
  });

  // ---- a session without a lock; a start() WITH a lock that is turned away must not lock anything
  const plainStart = await harness.call('start', { position: 'rear', toBack: true });
  const rejectedLock = await harness.call('start', { position: 'rear', toBack: true, lockAndroidOrientation: true });
  const afterRejectedLock = requestedOrientation();
  await rotateTo(1);
  const freeAt = displayRotation();
  const plainStop = await harness.call('stop');
  const afterPlainStop = requestedOrientation();
  await rotateTo(0);
  t.check({
    id: 'lock/rejected-start-locks-nothing',
    title: 'A start() with lockAndroidOrientation that is rejected because a preview is running locks nothing: the display follows a turn, and stop() leaves the requested orientation as it was',
    pass: plainStart.outcome === 'resolved' && rejectedLock.outcome === 'rejected' && rejectedLock.error === 'camera already started' && freeAt === 1 && plainStop.outcome === 'resolved' && (!knows || (afterRejectedLock === before && afterPlainStop === before)),
    actual: { secondStart: brief(rejectedLock), requested: { before, afterTheRejectedStart: afterRejectedLock, afterStop: afterPlainStop }, displayRotationAfterTheTurn: freeAt },
  });

  // ---- sessions one after another, slowly and as fast as the page can issue them
  const repeated = [];
  for (let round = 0; round < 3; round++) {
    const start = await harness.call('start', { position: round % 2 ? 'front' : 'rear', toBack: true, lockAndroidOrientation: true, enableZoom: true, enableOpacity: true });
    const during = requestedOrientation();
    const end = await harness.call('stop');
    repeated.push({ start: brief(start), during, stop: brief(end), after: requestedOrientation() });
  }
  const rapid = await page.evaluate(
    `(async () => {
      const harness = window.__cameraPreviewHarness;
      const outcomes = [];
      for (let round = 0; round < 5; round++) {
        const start = harness.call('start', { position: 'rear', toBack: true, lockAndroidOrientation: true, enableZoom: true, enableOpacity: true });
        const stop = harness.call('stop');
        outcomes.push([(await start).outcome, (await stop).outcome]);
      }
      return outcomes;
    })()`,
    { timeoutMs: 120_000 },
  );
  const afterRapid = requestedOrientation();
  await rotateTo(1);
  const freeAfterRapid = displayRotation();
  await rotateTo(0);
  t.check({
    id: 'lock/repeated-sessions',
    title: 'Locked sessions one after another - three in turn, then five whose stop() is issued right behind the start() - leave the activity with the orientation it asked for before the first; every stop() resolves',
    pass: repeated.every((round) => round.start === 'resolved' && round.stop === 'resolved' && (!knows || (round.during === LOCKED && round.after === before))) && rapid.every(([, end]) => end === 'resolved') && freeAfterRapid === 1 && (!knows || afterRapid === before),
    actual: { before, inTurn: repeated, rapid, requestedAfterTheRapidOnes: afterRapid, displayFollowsATurnAfterwards: freeAfterRapid === 1 },
  });

  // ---- away and back: the session is the same one, so is its lock
  const pausedStart = await harness.call('start', { position: 'rear', toBack: true, lockAndroidOrientation: true });
  const ready = await leaveAndReturn();
  const afterReturn = requestedOrientation();
  const throughAgain = await background('after-return');
  const pausedStop = await harness.call('stop');
  const afterPausedStop = requestedOrientation();
  t.check({
    id: 'lock/pause-resume',
    title: 'HOME and back with a locked preview behind the page: the preview is ready again, still seen through the page and still locked; stop() releases the lock',
    pass: pausedStart.outcome === 'resolved' && ready && throughAgain.distinctColours >= 8 && pausedStop.outcome === 'resolved' && (!knows || (afterReturn === LOCKED && afterPausedStop === before)),
    actual: { readyAgain: ready, requested: { afterReturn, afterStop: afterPausedStop }, distinctColoursThroughThePage: throughAgain.distinctColours },
  });

  // ---- the WebView's background
  const restored = await background('after-the-sessions');
  t.check({
    id: 'background/restored',
    title: 'The WebView is seen through while a preview runs behind the page, and after stop() it has the background of a freshly started app again (the colour Capacitor is configured with, white when there is none) - after every session above',
    pass: seenThrough.distinctColours >= 8 && pristine.distinctColours <= 2 && restored.distinctColours <= 2 && colorDistance(pristine.color, restored.color) <= 2,
    actual: { freshApp: pristine, duringASession: seenThrough, afterTheSessions: restored },
  });

  measurements.hostState = { requestedOrientationBefore: before, background: { freshApp: pristine, afterTheSessions: restored }, failedStart: {} };

  // ---- a start that fails for good. The system is told to refuse the camera to the app's uid (an
  // app-op), which the permission check of start() does not see: the start is admitted, takes the
  // lock and the page, and gets no frame. What it owes the host then is in lib/host-contract.mjs,
  // letters (a) to (g); it is checked behind the page and in front of it. The device is changed for
  // this, so it is done to a verified test emulator only, and the mode is put back by the run's
  // clean-up registry - see lib/camera-refusal.mjs.
  const failTitle = 'A start() that fails after it was admitted (the system refuses the camera; no first frame within 10 s): what it leaves of the host, behind the page and in front of it';
  const emulator = verifyTestEmulator(device, target.serial);
  if (!emulator.verified) {
    t.skip({
      id: 'failed-start',
      title: failTitle,
      reason: `a start is made to fail by refusing the camera to the app, and that is done to a verified test emulator only - this device is not one (${emulator.reasons.join('; ')}). The bridge's clean-up of a start that fails at once is in CameraPreview.startCamera, the policy in HostStatePolicyTest`,
    });
    return;
  }
  // In front of the page: a rectangle with a margin on every side, so that there is a page to touch around it.
  const RECT = { x: 40, y: 120, width: 240, height: 320 };
  const startArgs = (mode) => (mode === 'in-front' ? { position: 'rear', toBack: false, enableZoom: true, lockAndroidOrientation: true, ...RECT } : { position: 'rear', toBack: true, enableZoom: true, lockAndroidOrientation: true });
  const settled = (record) => ({ outcome: record.outcome, error: record.error, durationMs: record.durationMs });
  const judged = (checks) => checks.forEach((check) => t.check({ id: check.id, title: `(${check.letter}) ${check.title}`, pass: check.pass, actual: check.actual }));
  /** One real tap on a button of the page that lies inside the rectangle the preview has, or had. */
  async function tapPageButton() {
    await harness.setChromeHidden(true);
    await installProbe({ left: RECT.x, top: RECT.y, width: RECT.width, height: 150 });
    const at = await elementPoint('#cph-probe-button');
    const tap = at ? await tapAt(at) : null;
    const state = await probeState();
    await removeProbe();
    await harness.setChromeHidden(false);
    return { clicks: at ? (state?.clicks ?? null) : null, tappedAt: at && { x: Math.round(at.x), y: Math.round(at.y) }, focusRequests: tap?.focus.length ?? null };
  }
  /** A capture that may never be answered by a session that is not running: recorded, not thrown. */
  async function pictureFrom(name) {
    try {
      const capture = await t.call(name, 'capture', {});
      return { outcome: capture.record.outcome, error: capture.record.error, hasImage: !!capture.image };
    } catch (error) {
      if (isTargetLost(error)) {
        throw error;
      }
      return { outcome: 'unsettled', error: String(error.message ?? error), hasImage: false };
    }
  }
  /** Refuses the camera, starts, and says why when that did not produce a failed start. */
  async function refusedStart(mode, seen, afterTheFailure) {
    let refusal = null;
    let why = null;
    try {
      refusal = refuseCamera({ device, serial: target.serial, appId, cleanup });
      if (!refusal.refused) {
        why = refusal.reason;
      } else {
        seen.appOpBefore = refusal.before.uidMode;
        seen.failed = settled(await harness.call('start', startArgs(mode)));
        if (seen.failed.outcome === 'resolved') {
          why = `the start resolved although the camera app-op of the app's uid was "ignore" (it was ${JSON.stringify(refusal.before.uidMode)}): this system image does not refuse the camera that way`;
          await harness.call('stop');
        } else {
          await afterTheFailure();
        }
      }
    } finally {
      // Here at the latest - and by the registry, when the run does not get this far.
      seen.appOpRestored = refusal?.restore() ?? null;
    }
    if (why !== null) {
      // A test emulator on which the fault cannot be injected is a run that has checked nothing of
      // (a) to (g): said as a failure, not passed over.
      t.check({ id: `failed-start/${mode}/camera-refused`, title: 'The camera is refused to the app for the length of the check, and given back afterwards', pass: false, actual: { reason: why, appOpRestored: seen.appOpRestored } });
    }
    return why === null;
  }

  for (const mode of ['behind', 'in-front']) {
    const seen = { mode, knows, before: requestedOrientation(), pristine };
    const failedAsMeant = await refusedStart(mode, seen, async () => {
      // Before any stop(): (b), (c), (d).
      const orientation = requestedOrientation();
      const shown = await background(`failed-start-${mode}-before-stop`);
      const tap = await tapPageButton();
      await rotateTo(1);
      const rotationAfterTurn = displayRotation();
      await rotateTo(0);
      seen.beforeStop = { orientation, background: shown, clicks: tap.clicks, tappedAt: tap.tappedAt, focusRequests: tap.focusRequests, rotationAfterTurn };
      seen.isCameraStartedAfterTheFailure = (await harness.call('isCameraStarted')).result?.value ?? null;
      // (a), then (e).
      seen.second = settled(await harness.call('start', startArgs(mode)));
      seen.afterSecond = requestedOrientation();
      seen.stop = settled(await harness.call('stop'));
      seen.afterStop = { orientation: requestedOrientation(), background: await background(`failed-start-${mode}-after-stop`) };
    });
    if (failedAsMeant) {
      // (f): the camera is available again.
      seen.again = settled(await harness.call('start', { position: 'rear', toBack: mode === 'behind' }));
      seen.picture = await pictureFrom(`after-a-failed-start-${mode}`);
      await harness.call('stop');
      judged(judgeFailedStart(seen));
    }
    measurements.hostState.failedStart[mode] = seen;
  }

  // ---- (g) the same failure, and no stop(): the camera comes back, the app is left and returned to.
  for (const mode of ['behind', 'in-front']) {
    const seen = { mode, knows, before: requestedOrientation(), pristine };
    const failedAsMeant = await refusedStart(mode, seen, async () => {
      seen.isCameraStartedAfterTheFailure = (await harness.call('isCameraStarted')).result?.value ?? null;
    });
    if (failedAsMeant) {
      const readyOnReturn = await leaveAndReturn();
      await sleep(1500);
      const afterReturn = { readyOnReturn, started: (await harness.call('isCameraStarted')).result?.value === true, orientation: requestedOrientation() };
      if (mode === 'in-front') {
        const box = await measurePreview(`host-state-failed-start-${mode}-recovered`);
        afterReturn.previewFound = box !== null;
        afterReturn.previewRectangle = box && [box.width, box.height];
        const tap = await tapPageButton();
        afterReturn.clicks = tap.clicks;
        afterReturn.focusRequests = tap.focusRequests;
      } else {
        afterReturn.background = await background(`failed-start-${mode}-recovered`);
      }
      afterReturn.picture = afterReturn.started ? await pictureFrom(`recovered-${mode}`) : { outcome: 'not asked', error: 'isCameraStarted() is not true', hasImage: false };
      seen.afterReturn = afterReturn;
      seen.stop = settled(await harness.call('stop'));
      seen.afterStop = { orientation: requestedOrientation(), background: await background(`failed-start-${mode}-recovered-after-stop`) };
      judged(judgeRecovery(seen));
    }
    measurements.hostState.failedStart[`${mode}-recovery`] = seen;
  }
});

defineCase('redundant-stop', 'A stop() with nothing running leaves the host as it is: the orientation the activity asks for and the background of the WebView (C5, C6)', async (t) => {
  // The reset this run makes before every case has itself called stop(): whatever a stop() without
  // a session does to the host has then happened already, and one more would change nothing that
  // can be seen. So the app is left by HOME and brought back first - a host that owns its
  // orientation request and its background sets them again when it resumes - and the host is
  // measured after that, right before the stop() and right after it.
  device.shell('input keyevent KEYCODE_HOME');
  await sleep(1500);
  device.launch(appId);
  await sleep(2500);
  const running = (await harness.call('isCameraStarted')).result?.value ?? null;
  const before = { orientation: requestedOrientation(), background: await webViewBackground('redundant-stop-before') };
  // Straight through the bridge: the plugin's own stop(), whatever the page thinks is running.
  const stop = await rawCall('stop', {});
  const orientationAtOnce = requestedOrientation();
  const after = { orientation: orientationAtOnce, background: await webViewBackground('redundant-stop-after'), orientationSettled: requestedOrientation() };
  const verdict = judgeRedundantStop({ before, after, stop, hostOwned });
  t.check({
    id: 'host-unchanged',
    title: `stop() with nothing running rejects with "camera already stopped" and changes neither the orientation the activity asks for nor the background of the WebView - measured after the app came back from the background, right before the stop() and right after it${hostOwned ? `; before the stop() the host has what it set for itself (${[hostOwned.orientation, hostOwned.background && `background ${hostOwned.background.join(',')}`].filter(Boolean).join(', ')})` : ''}`,
    pass: running === false && verdict.pass,
    actual: { isCameraStartedBefore: running, before, stop: stop.error ?? stop.outcome, after, hostOwned, problems: verdict.problems, notShown: verdict.cannotShow },
  });
  if (verdict.cannotShow) {
    t.skip({ id: 'host-owned', title: 'The same against a host that sets an orientation request and a WebView background of its own (--host-owned)', reason: verdict.cannotShow });
  }
  measurements.redundantStop = { before, after, stop: stop.error ?? stop.outcome, hostOwned };
});

// ------------------------------------------------------------------ cases: video recording (stage 3C)

const REC = {
  NOTHING: 'no video recording in progress',
  ALREADY: 'a video recording is already in progress',
  FLIP: 'a video recording is in progress',
  SAMPLE: 'captureSample is not available while recording',
  GEOMETRY: 'capture is not available until the recording stops: the preview geometry changed',
  NO_STILL: 'capture is not available while recording on this device',
  DENIED: 'Permission failed: user denied access to microphone.',
  CANCELLED: 'video recording was stopped before it started',
  NO_OUTPUT: 'video recording failed: the output file is missing or empty',
  UNDECLARED: 'the app does not declare the RECORD_AUDIO permission: add it to AndroidManifest.xml, or start the preview with disableAudio',
};

/** A plugin call straight through the bridge that says what it settled with, and after how long. */
const plugin = (method, args = {}, waitMs = 15_000) =>
  page.evaluate(
    `(async () => {
      const began = performance.now();
      const call = window.Capacitor.nativePromise('CameraPreview', ${JSON.stringify(method)}, ${JSON.stringify(args)});
      const unsettled = new Promise((resolve) => setTimeout(() => resolve({ outcome: 'unsettled' }), ${Number(waitMs)}));
      const settled = await Promise.race([call.then((value) => ({ outcome: 'resolved', value: value ?? null }), (error) => ({ outcome: 'rejected', error: String(error?.message ?? error) })), unsettled]);
      return { ...settled, ms: Math.round(performance.now() - began) };
    })()`,
    { timeoutMs: waitMs + 10_000 },
  );

/** Calls left pending in the page, made one right after the other in one turn of it: `pendingCall()` reads how each ended. */
const beginCalls = (calls) =>
  page.evaluate(
    `(() => {
      const pending = (window.__cphPending ??= {});
      for (const [key, method, args] of ${JSON.stringify(calls)}) {
        const began = performance.now();
        pending[key] = { outcome: 'pending' };
        window.Capacitor.nativePromise('CameraPreview', method, args).then(
          (value) => { pending[key] = { outcome: 'resolved', value: value ?? null, ms: Math.round(performance.now() - began) }; },
          (error) => { pending[key] = { outcome: 'rejected', error: String(error?.message ?? error), ms: Math.round(performance.now() - began) }; },
        );
      }
      return true;
    })()`,
  );
/** One call left pending, for a call that waits for a person. */
const beginCall = (key, method, args = {}) => beginCalls([[key, method, args]]);
async function pendingCall(key, timeoutMs = 8000) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    const state = await page.evaluate(`(window.__cphPending ?? {})[${JSON.stringify(key)}] ?? null`);
    if ((state && state.outcome !== 'pending') || Date.now() > deadline) {
      return state?.outcome === 'pending' ? { outcome: 'unsettled' } : (state ?? { outcome: 'unsettled' });
    }
    await sleep(150);
  }
}

let microphoneManager = null;
/** The app's microphone permission, changed only through here and put back when the run ends. */
const microphone = () => (microphoneManager ??= manageMicrophone({ device, serial: target.serial, appId, cleanup }));

/** Starts the app in a new process and attaches to it: withdrawing a permission ends the old one. */
async function relaunch() {
  page?.close();
  device.tryShell(`am force-stop ${appId}`);
  device.removeForward(port);
  device.launch(appId);
  await attach();
  await harness.reset();
}

/**
 * Makes the microphone permission what a case needs.
 *
 * @param {boolean} granted
 * @param {{ forDialog?: boolean }} [options] `forDialog`: the system has to show its dialog, so what
 *   it remembers of earlier answers is cleared as well. Without it only the grant is taken away
 * @returns {Promise<string|null>} null when it is so now; otherwise why it could not be made so
 */
async function microphoneAs(granted, { forDialog = false } = {}) {
  const manager = microphone();
  if (!manager.usable) {
    return manager.reason;
  }
  if (granted) {
    manager.grant();
  } else if (forDialog) {
    if (!manager.answerCanBeTakenBack) {
      return manager.whyAnAnswerStays;
    }
    manager.revokeForDialog();
    await relaunch();
  } else {
    manager.revoke();
    await relaunch();
  }
  const now = manager.state();
  return now.granted === granted ? null : `the microphone permission is ${describeMicrophone(now)} after it was ${granted ? 'granted' : 'withdrawn'}`;
}

/**
 * For a case that records with audio where it can: grants the microphone, or says why the case
 * records without audio instead (an app that does not declare the permission, a device that is not
 * a test emulator). A case that is about audio does not use this; it is skipped instead.
 */
async function audioWherePossible(t) {
  const reason = await microphoneAs(true);
  if (reason !== null) {
    t.note(`recorded without audio (disableAudio): ${reason}`);
  }
  return reason === null;
}

/** What has the window focus: the app's activity, or the system's permission dialog. */
const windowFocus = () => /mCurrentFocus=(.*)$/m.exec(device.tryShell('dumpsys window displays 2>/dev/null | grep mCurrentFocus'))?.[1]?.trim() ?? null;
const isPermissionDialog = (focus) => /GrantPermissionsActivity/.test(focus ?? '');
async function awaitFocus(wanted, timeoutMs = 6000) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    const focus = windowFocus();
    if (wanted(focus) || Date.now() > deadline) {
      return focus;
    }
    await sleep(200);
  }
}

/** Collects what an earlier case may have left with the plugin, so that a case begins with nothing recorded. */
async function drainRecording() {
  for (let attempt = 0; attempt < 4; attempt++) {
    const settled = await plugin('stopRecordVideo');
    if (settled.outcome === 'rejected' && /no video recording in progress|Camera is not running/.test(settled.error)) {
      return true;
    }
    await sleep(400);
  }
  return false;
}

/** Waits until isCameraStarted() says true. @returns {Promise<number|null>} after how many ms; null when it did not */
async function awaitReady(timeoutMs = 5000) {
  const began = Date.now();
  for (;;) {
    const probe = await harness.call('isCameraStarted');
    if (probe.outcome === 'resolved' && probe.result?.value === true) {
      return Date.now() - began;
    }
    if (Date.now() - began > timeoutMs) {
      return null;
    }
    await sleep(100);
  }
}

/** The names of the plugin's recordings in the app's cache directory. */
const videoFiles = () =>
  device
    .tryShell(`run-as ${appId} ls cache`)
    .split(/\s+/)
    .filter((name) => /^videoTmp(_\d+)?\.mp4$/.test(name))
    .sort();

/**
 * The recording calls of one case, with the mark in the device log they were made after: what the
 * page saw is compared with what the plugin logged that it settled.
 */
function recordingLedger(t) {
  const mark = logMark();
  const calls = { starts: [], stops: [] };
  const pathOf = (record) => record.video?.path ?? record.result?.videoFilePath ?? null;
  return {
    mark,
    calls,
    async start(args = {}) {
      const record = await harness.call('startRecordVideo', args);
      calls.starts.push({ outcome: record.outcome, error: record.error ?? null });
      return record;
    },
    async stop() {
      const record = await harness.call('stopRecordVideo');
      const path = pathOf(record);
      calls.stops.push({ outcome: record.outcome, error: record.error ?? null, path });
      return { record, path };
    },
    /** A call that was made another way. */
    add(kind, settled) {
      calls[kind].push({ outcome: settled.outcome, error: settled.error ?? null, path: settled.value?.videoFilePath ?? null });
      return settled;
    },
    story: () => recordingStory(logSince(mark)),
    lines: (pattern) => logSince(mark, pattern),
    settled(id = 'settled-once') {
      const story = recordingStory(logSince(mark));
      const verdict = judgeSettlements(story, calls);
      t.check({
        id,
        title: `Every startRecordVideo() (${calls.starts.length}) and stopRecordVideo() (${calls.stops.length}) of this case was settled by the plugin exactly once, with the outcome the page saw; no recording ended twice and no file was handed out twice (counted from the plugin's own log)`,
        pass: verdict.pass,
        actual: verdict.pass ? verdict.native : verdict,
      });
      return story;
    },
  };
}

const sha256 = (bytes) => createHash('sha256').update(bytes).digest('hex');
const rejectedWith = (record, message) => record.outcome === 'rejected' && record.error === message;

/**
 * A recorded file, judged from its bytes on the host and from the decoder of the app's WebView:
 * that the plugin resolved a path, that the file is not empty, or that a promise resolved, proves
 * none of this.
 *
 * @param {object} expected
 * @param {boolean} expected.audio whether the recording was asked to have audio
 * @param {[number, number]} expected.seconds the range its duration must be in
 * @param {number|null} expected.aspect width / height of the preview rectangle it was started in
 * @param {object|null} [expected.shot] the screenshot of the preview to compare a decoded frame with
 * @param {object|null} [expected.bound] the fields of the "bound" line that belongs to that screenshot
 * @param {{ x: number, y: number }} [expected.origin] where the rectangle was asked to be, in CSS pixels
 * @param {string|null} [expected.video] the video stream of the recording ("1280x720"), to tell a stream set of one shape from a mixed one
 */
async function judgeRecording(t, name, path, { audio, seconds, aspect, shot = null, bound = null, video: videoStreamText = null, front = false, origin = { x: 0, y: 0 } }) {
  const fileName = fileNameOf(path);
  t.check({
    id: `${name}/path`,
    title: `${name}: stopRecordVideo() resolved the absolute path of a file of the plugin's own in the app's cache directory, videoTmp[_n].mp4`,
    pass: fileName !== null,
    actual: path ?? null,
  });
  if (fileName === null) {
    return null;
  }
  let bytes = null;
  let readError = null;
  try {
    bytes = device.readAppFile(appId, path);
  } catch (error) {
    readError = String(error.message ?? error);
  }
  const details = bytes && bytes.length > 0 ? describeMp4(bytes) : null;
  const stem = `${t.id}-${fileSafe(name)}`;
  if (bytes && bytes.length > 0) {
    writeFileSync(join(outDir, `${stem}.mp4`), bytes);
  }
  const video = details?.video[0] ?? null;
  t.check({
    id: `${name}/container`,
    title: `${name}: the file is an MP4 with exactly one video track, which has samples and media data`,
    pass: !!details?.isMp4 && details.video.length === 1 && video.samples >= 5 && details.mediaBytes > 0,
    actual: readError ?? { bytes: bytes?.length ?? null, mediaBytes: details?.mediaBytes ?? null, video: details?.video ?? null, other: details?.other ?? null },
  });
  t.check({
    id: `${name}/audio-track`,
    title: audio ? `${name}: the file has one audio track, with samples` : `${name}: the file has no audio track`,
    pass: !!details && (audio ? details.audio.length === 1 && details.audio[0].samples > 0 : details.audio.length === 0),
    actual: details?.audio ?? null,
  });
  t.check({
    id: `${name}/duration`,
    title: `${name}: the video track is between ${seconds[0].toFixed(2)} and ${seconds[1].toFixed(2)} s long`,
    pass: !!video && video.durationSeconds >= seconds[0] && video.durationSeconds <= seconds[1],
    actual: { videoSeconds: video?.durationSeconds ?? null, fileSeconds: details?.durationSeconds ?? null, samples: video?.samples ?? null },
  });
  t.check({
    id: `${name}/shape`,
    title: `${name}: the picture as it is played (the track's size with its rotation applied) has the shape of the preview rectangle the recording was started in, within 2 %`,
    pass: !!video && aspect !== null && within(video.displayWidth / video.displayHeight, aspect, 0.02),
    actual: { encoded: video && [video.width, video.height], rotation: video?.rotation ?? null, displayed: video && [video.displayWidth, video.displayHeight], rectangleAspect: aspect },
  });

  const playback = await playInWebView(page, path, { fractions: [0.5] });
  const played = playback.ok ? playback.frames[0] : null;
  const content = played ? frameContent(played.image) : null;
  if (played) {
    writeFileSync(join(outDir, `${stem}-frame.png`), played.pngBytes);
  }
  t.check({
    id: `${name}/plays`,
    title: `${name}: the app's WebView plays the file from the URL Capacitor gives it: it loads, seeks to the middle, decodes a frame there that shows a picture and has the size of the track as displayed, and its clock advances while it plays`,
    pass:
      playback.ok &&
      content.isPicture &&
      playback.played.advancedSeconds > 0.2 &&
      (playback.played.decodedVideoFrames ?? 1) > 0 &&
      playback.width === video?.displayWidth &&
      playback.height === video?.displayHeight &&
      Math.abs(playback.durationSeconds - (details?.durationSeconds ?? 0)) < 0.3,
    actual: playback.ok ? { size: [playback.width, playback.height], durationSeconds: playback.durationSeconds, frameAtSeconds: played.timeSeconds, frameColours: content.distinct, played: playback.played } : playback.error,
  });
  const previewStream = size(bound?.preview);
  const videoStream = size(videoStreamText);
  const mixedShapes = !!previewStream && !!videoStream && !within(previewStream.width / previewStream.height, videoStream.width / videoStream.height, 0.01);
  if (shot && played && !mixedShapes) {
    await landmarks(
      t,
      name,
      { decoded: played.image, file: `${stem}-frame.png`, image: { format: 'frame', encodedWidth: played.image.width, encodedHeight: played.image.height, orientation: 1 }, record: { outcome: 'resolved' } },
      { front, exifPreserving: true, shot, bound, origin, picture: 'video frame' },
    );
  } else if (shot && played) {
    // The preview stream and the video stream have different shapes. CameraX cuts both to one
    // field on the understanding that a camera takes each of its streams from the centre of its
    // sensor. A camera that does not - the emulator's cuts its 16:9 stream from the edge of its
    // 4:3 picture - shows another part of the scene in the file than in the preview. Which camera
    // this is cannot be told from here, so the comparison is measured and reported, not judged.
    const previewMarks = findMarks(cropImage(shot.image, shot.box));
    const frameMarks = findMarks(front ? mirrored(played.image) : played.image);
    const compared = previewMarks.length >= 3 ? compareMarks(previewMarks, frameMarks, { tolerance: LANDMARK_TOLERANCE, bands: systemBands(shot) }) : null;
    const displaced = compared ? compared.unmatched.filter((entry) => entry.in === 'preview' && entry.nearestInPicture).map((entry) => entry.nearestInPicture.distance) : [];
    const measured = compared ? { frameMatchesThePreview: compared.pass, compared: compared.compared, unmatched: compared.unmatched.length, largestDisplacement: displaced.length > 0 ? Math.max(...displaced) : null } : { frameMatchesThePreview: null };
    (measurements.mixedStreamShapes ??= []).push({ case: t.id, name, previewStream: bound.preview, videoStream: videoStreamText, ...measured });
    t.skip({
      id: `${name}/landmarks`,
      title: `${name}: the scene's marks are at the same places in the preview on screen during the recording and in a frame of the file`,
      reason: `not judged: the preview stream (${bound.preview}) and the video stream (${videoStreamText}) have different shapes, and whether they show one field depends on where this camera takes each stream from (P2). Measured here: ${compared ? (compared.pass ? `the frame matches the preview (${compared.compared} marks)` : `the frame shows another part of the scene (${compared.unmatched.length} marks not at their places, the largest displacement ${measured.largestDisplacement?.toFixed(3)} of the frame)`) : 'no test scene in the preview'}`,
    });
  }
  (measurements.recordings ??= []).push({
    case: t.id,
    name,
    file: fileName,
    bytes: bytes?.length ?? null,
    sha256: bytes ? sha256(bytes) : null,
    video,
    audio: details?.audio ?? null,
    playedInWebView: playback.ok ? { size: [playback.width, playback.height], durationSeconds: playback.durationSeconds, ...playback.played } : playback.error,
  });
  return { details, video, playback, bytes };
}

/**
 * Whether the preview shows the same part of the scene before a recording and during it. All
 * streams of a recording are cut to the field they share; where the video stream has another shape
 * than the idle preview stream, that field is not the idle preview's. Where the shapes are the same
 * the field must be the same, and that is checked; where they differ, what was measured is reported.
 */
function judgeField(t, id, what, idle, set, before, during) {
  const idleStream = size(idle.preview);
  const videoStream = size(set.video);
  const sameShape = !!idleStream && !!videoStream && within(idleStream.width / idleStream.height, videoStream.width / videoStream.height, 0.01);
  const marksBefore = before?.box ? findMarks(cropImage(before.image, before.box)) : [];
  const marksDuring = during?.box ? findMarks(cropImage(during.image, during.box)) : [];
  const title = `${what}: the idle preview stream (${idle.preview}) and the video stream (${set.video}) have the same shape, and the preview shows the same part of the scene during the recording as before it, within ${LANDMARK_TOLERANCE * 100} %`;
  if (marksBefore.length < 3 || marksDuring.length < 3) {
    const reason = `the preview does not show the test scene (${marksBefore.length} and ${marksDuring.length} marks found)`;
    if (requireScene) {
      t.check({ id, title, pass: false, actual: { reason } });
    } else {
      t.skip({ id, title, reason });
    }
    return null;
  }
  const compared = compareWithControls(marksBefore, marksDuring, { tolerance: LANDMARK_TOLERANCE, bands: systemBands(before) });
  const same = compared.pass && compared.controlsRejected;
  (measurements.recordingField ??= []).push({ case: t.id, what, idlePreviewStream: idle.preview, videoStream: set.video, sameStreamShape: sameShape, sameField: same, compared: compared.compared, worst: compared.worst, unmatched: compared.unmatched.length });
  if (sameShape) {
    t.check({ id, title, pass: same, actual: { marksCompared: compared.compared, worstDistance: compared.worst, unmatched: compared.unmatched.length } });
  } else {
    t.note(`${what}: the preview shows ${same ? 'the same' : 'another'} part of the scene during the recording than before it - the idle preview stream is ${idle.preview}, the video stream ${set.video}, and the streams of a recording are cut to the field they share (${compared.unmatched.length} of the scene's marks moved by more than ${LANDMARK_TOLERANCE * 100} %); the frames of the file are compared with the preview as it is during the recording`);
  }
  return same;
}

/** withFlash: what the recording did about its light, against whether the lens in use has a flash unit. */
function judgeLight(t, id, lens, flashUnit, light) {
  const lit = light.filter((line) => line.startsWith('light requested')).length;
  const released = light.filter((line) => line.startsWith('light released')).length;
  t.check({
    id,
    title: `withFlash on the ${lens} lens: on a lens with a flash unit the light is asked for once, after the recorder started, and given up once when the recording ended; on a lens without one the recording says so and records`,
    pass: flashUnit === 'true' ? lit === 1 && released === 1 : sameJson(light, ['no light, this lens has no flash unit']),
    actual: { flashUnit, light },
  });
  if (flashUnit !== 'true') {
    t.note(`withFlash could not light anything: the ${lens} lens of this device has no flash unit (a device capability; the torch itself is checked with seams by CameraXRecordingTest.r11 and on hardware in stage 4)`);
  }
}

/** The fields of the last "bound" line of a generation that was opened for the given reason, since a mark. */
const boundFor = (mark, reason) => fields(logSince(mark, new RegExp(` bound g=\\d+ .* reason=${reason} `)).at(-1));
const generationsSince = (mark) => logSince(mark, / generation g\d+ /).length;
/** The crop of a stream as it is displayed: turned by the stream's rotation. */
const displayedAspect = (crop, degrees) => (crop ? (degrees % 180 === 0 ? crop.width / crop.height : crop.height / crop.width) : null);

defineCase('recording', 'A recording with audio from start to stop: the calls refused meanwhile, a still taken meanwhile, and the file as it plays (REC-E01, REC-E08)', async (t) => {
  const unusable = await microphoneAs(true);
  if (unusable !== null) {
    t.skip({ id: 'audio', title: 'A recording with audio needs the microphone permission', reason: unusable });
    return;
  }
  await drainRecording();
  await t.start({ position: 'rear', toBack: false, disableExifHeaderStripping: true });
  const ledger = recordingLedger(t);
  const box = await measurePreview('recording-rect');
  const shot = lastShot;
  const idle = boundLine();
  const aspect = box ? box.width / box.height : null;

  const nothing = await ledger.stop();
  t.check({
    id: 'stop-with-nothing',
    title: `stopRecordVideo() with a preview running and nothing recorded rejects "${REC.NOTHING}"`,
    pass: rejectedWith(nothing.record, REC.NOTHING),
    actual: brief(nothing.record),
  });

  // The legacy fields of the record options are accepted and used for nothing.
  const started = await ledger.start({ position: 'front', width: 320, height: 240 });
  const startedAt = Date.now();
  const atStart = ledger.story();
  const recording = atStart.recordings.at(-1) ?? null;
  const set = recording?.set.at(-1) ?? {};
  const recordingBound = boundFor(ledger.mark, 'RECORDING');
  t.check({
    id: 'start',
    title: 'startRecordVideo() resolves without a payload, after the recorder reported its Start: the states PREPARING, STARTING, RECORDING in that order, one Start event',
    pass: started.outcome === 'resolved' && (started.result === undefined || started.result === null || sameJson(started.result, {})) && sameJson(recording?.states, ['PREPARING', 'STARTING', 'RECORDING']) && recording.startEvents === 1 && recording.startResolved === 1,
    actual: started.error ?? { result: started.result ?? null, ms: started.durationMs, states: recording?.states, startEvents: recording?.startEvents },
  });
  t.check({
    id: 'audio-requested',
    title: 'The recording was started with audio: the preview was not started with disableAudio and the microphone is granted',
    pass: recording?.audio === true,
    actual: { audio: recording?.audio ?? null, microphone: describeMicrophone(microphone().state()) },
  });
  const videoSize = size(set.video);
  const videoCrop = rect(set.videoCrop);
  t.check({
    id: 'set',
    title: 'What was bound for the recording is logged: the use-case set (R0 with a still stream, or R1 without), the video stream and its crop, and a quality the camera offers - none of them asked for by the caller; the crop as displayed has the shape of the rectangle within 1 %',
    pass:
      ['R0', 'R1'].includes(set.configuration) &&
      !!videoSize &&
      !!videoCrop &&
      !!set.quality &&
      (set.qualitiesOffered ?? '').split(',').some((offered) => offered.startsWith(`${set.quality}:`)) &&
      set.R === idle.R &&
      !!size(set.R) &&
      within(displayedAspect(videoCrop, Number(set.videoRotationDegrees)), size(set.R).width / size(set.R).height, 0.01),
    actual: set,
  });
  t.check({
    id: 'lens-and-size-ignored',
    title: 'position, width and height of the record options change nothing: the lens in use (rear) records, in the rectangle of the preview',
    pass: recordingBound.lens === 'rear' && recordingBound.R === idle.R && logSince(ledger.mark, /session created /).length === 0,
    actual: { lens: recordingBound.lens, R: recordingBound.R, idleR: idle.R },
  });
  measurements.recordingSet = { ...set, lens: recordingBound.lens, sensor: recordingBound.sensor };
  // What the preview shows while it records: the picture the file and a still taken now are compared with.
  await measurePreview('recording-rect-while-recording');
  const recordingShot = lastShot;
  judgeField(t, 'same-field', 'full-screen rectangle', idle, set, shot, recordingShot);

  const second = await ledger.start({});
  const flip = await harness.call('flip');
  const sample = await harness.call('captureSample', { quality: 85 });
  t.check({
    id: 'refused-meanwhile',
    title: `While it records: a second startRecordVideo() rejects "${REC.ALREADY}", flip() rejects "${REC.FLIP}" and captureSample() rejects "${REC.SAMPLE}"; the recording goes on`,
    pass: rejectedWith(second, REC.ALREADY) && rejectedWith(flip, REC.FLIP) && rejectedWith(sample, REC.SAMPLE) && ledger.story().recordings.at(-1)?.ended.length === 0,
    actual: { secondStart: brief(second), flip: brief(flip), captureSample: brief(sample) },
  });

  const generations = generationsSince(ledger.mark);
  if (set.configuration === 'R0') {
    const still = await t.call('still-meanwhile', 'capture', {});
    const pixels = still.image ? still.image.encodedWidth * still.image.encodedHeight : null;
    t.check({
      id: 'still-meanwhile',
      title: `capture() while it records resolves a JPEG from the still stream that is bound: fewer than ${DEFAULT_PIXEL_BUDGET} pixels, the shape of the rectangle within 1 %, and no generation is opened for it`,
      pass: still.record.outcome === 'resolved' && still.image?.format === 'jpeg' && pixels < DEFAULT_PIXEL_BUDGET && within(aspectOf(still.image), aspect, 0.01) && generationsSince(ledger.mark) === generations,
      actual: still.record.error ?? { encoded: [still.image?.encodedWidth, still.image?.encodedHeight], displayed: [still.image?.displayWidth, still.image?.displayHeight], stream: captureLine().stream },
    });
    await landmarks(t, 'still-meanwhile', still, { front: false, exifPreserving: true, shot: recordingShot, bound: recordingBound });
    const large = await t.call('large-meanwhile', 'capture', { width: 4000, height: 3000 });
    const crop = rect(recordingBound.stillCrop);
    t.check({
      id: 'large-meanwhile',
      title: 'capture({ width: 4000, height: 3000 }) while it records resolves from the same stream: nothing is rebound, nothing is scaled up beyond the crop of that stream, and the recording goes on',
      pass:
        large.record.outcome === 'resolved' &&
        !!crop &&
        large.image.encodedWidth * large.image.encodedHeight <= crop.width * crop.height &&
        generationsSince(ledger.mark) === generations &&
        ledger.story().recordings.at(-1)?.ended.length === 0,
      actual: large.record.error ?? { encoded: [large.image?.encodedWidth, large.image?.encodedHeight], cropOfTheStillStream: crop && [crop.width, crop.height], generationsOpened: generationsSince(ledger.mark) - generations },
    });
  } else {
    const refused = await harness.call('capture', {});
    t.check({
      id: 'still-meanwhile-unavailable',
      title: `This camera records without a still stream (R1): capture() while it records rejects "${REC.NO_STILL}", and the recording goes on`,
      pass: rejectedWith(refused, REC.NO_STILL) && ledger.story().recordings.at(-1)?.ended.length === 0,
      actual: brief(refused),
    });
    t.note('a still during a recording is not available on this device: the camera did not take Preview + VideoCapture + ImageCapture (a device capability, not a failure)');
  }

  await sleep(Math.max(0, 3000 - (Date.now() - startedAt)));
  const stopAt = Date.now();
  const stopped = await ledger.stop();
  const elapsed = (stopAt - startedAt) / 1000;
  t.check({
    id: 'stop',
    title: 'stopRecordVideo() resolves { videoFilePath } and nothing else',
    pass: stopped.record.outcome === 'resolved' && sameJson(Object.keys(stopped.record.result ?? {}), ['videoFilePath']) && typeof stopped.record.result.videoFilePath === 'string',
    actual: stopped.record.error ?? stopped.record.result,
  });
  // What Camera1 served and an app relies on: a picture asked for as soon as the stop has resolved.
  const atOnce = await t.call('still-at-once', 'capture', {});
  t.check({
    id: 'capture-at-once',
    title: 'A capture() made as soon as stopRecordVideo() has resolved is served: the stop call is answered when the idle preview is back (Camera1 served it; case R of the baseline run)',
    pass: atOnce.record.outcome === 'resolved' && within(aspectOf(atOnce.image), aspect, 0.01),
    actual: atOnce.record.error ?? [atOnce.image?.displayWidth, atOnce.image?.displayHeight],
  });
  const readyAfterMs = await awaitReady(5000);
  const again = await ledger.stop();
  t.check({
    id: 'stop-twice',
    title: `A second stopRecordVideo() rejects "${REC.NOTHING}"`,
    pass: rejectedWith(again.record, REC.NOTHING),
    actual: brief(again.record),
  });
  const restored = boundFor(ledger.mark, 'RECORDING_END');
  t.check({
    id: 'idle-restored',
    title: 'After the stop the idle use cases are bound again without a new preview: the same set, still stream and analysis stream as before the recording, and isCameraStarted() is true again within 5 s',
    pass: readyAfterMs !== null && restored.configuration === idle.configuration && restored.still === idle.still && restored.analysis === idle.analysis && restored.R === idle.R && logSince(ledger.mark, /session created /).length === 0,
    actual: { readyAfterMs, before: { configuration: idle.configuration, still: idle.still, analysis: idle.analysis }, after: { configuration: restored.configuration, still: restored.still, analysis: restored.analysis } },
  });
  measurements.recordingIdleReadyAfterStopMs = readyAfterMs;
  t.note(`stopRecordVideo() is answered when the idle use cases show frames again; after the picture that followed it at once, isCameraStarted() was true within ${readyAfterMs} ms`);

  const sampleAfter = await t.call('sample-after', 'captureSample', { quality: 85 });
  const stillAfter = await t.call('still-after', 'capture', {});
  t.check({
    id: 'usable-after',
    title: 'After the recording captureSample() and capture() resolve pictures of the rectangle again',
    pass: sampleAfter.record.outcome === 'resolved' && stillAfter.record.outcome === 'resolved' && within(aspectOf(sampleAfter.image), aspect, 0.01) && within(aspectOf(stillAfter.image), aspect, 0.01),
    actual: { sample: sampleAfter.record.error ?? [sampleAfter.image?.displayWidth, sampleAfter.image?.displayHeight], still: stillAfter.record.error ?? [stillAfter.image?.displayWidth, stillAfter.image?.displayHeight] },
  });
  await landmarks(t, 'still-after', stillAfter, { front: false, exifPreserving: true, shot, bound: idle });

  await judgeRecording(t, 'file', stopped.path, { audio: true, seconds: [Math.max(0.5, elapsed - 0.5), elapsed + 0.5], aspect, shot: recordingShot, bound: recordingBound, video: set.video });
  const story = ledger.settled();
  const end = describeEnd(story.recordings.at(-1));
  t.check({
    id: 'ended-once',
    title: 'One recording was made: it ended in FINALIZING with ERROR_NONE and the file the stop resolved, kept for nobody, and the idle use cases were bound once',
    pass: story.recordings.length === 1 && end.endedIn === 'FINALIZING' && end.finalize === 'ERROR_NONE' && end.file === fileNameOf(stopped.path) && end.retained === false && story.idleRestores === 1,
    actual: { recordings: story.recordings.length, ...end, idleRestores: story.idleRestores },
  });
  await t.stop();
});

defineCase('recording-silent', 'disableAudio: a recording without an audio track and without a word about the microphone, on the front camera with withFlash (REC-E07)', async (t) => {
  // Without the permission, where that can be arranged: a recording that asked for it would show.
  const manager = microphone();
  const withdrawn = manager.usable ? await microphoneAs(false) : manager.reason;
  if (withdrawn !== null) {
    t.note(`the microphone permission was left as it is (${describeMicrophone(manager.state())}): ${withdrawn}`);
  }
  await drainRecording();
  const before = manager.state();
  await t.start({ position: 'front', toBack: false, disableAudio: true, disableExifHeaderStripping: true });
  const ledger = recordingLedger(t);
  const box = await measurePreview('recording-silent-rect');
  const shot = lastShot;
  const idle = boundLine();
  const flashUnit = fields(lastLine(/ flash bound g\d+ /)).flashUnit;

  const started = await ledger.start({ withFlash: true });
  const startedAt = Date.now();
  const focus = windowFocus();
  const recording = ledger.story().recordings.at(-1) ?? null;
  t.check({
    id: 'no-request',
    title: 'startRecordVideo() of a preview started with disableAudio resolves without asking for the microphone: no permission dialog, no wait for an answer, the permission as it was',
    pass: started.outcome === 'resolved' && recording?.audio === false && !recording.states.includes('AWAITING_PERMISSION') && !isPermissionDialog(focus) && sameJson(manager.state(), before),
    actual: started.error ?? { audio: recording?.audio, states: recording?.states, focus, microphone: describeMicrophone(manager.state()) },
  });
  await measurePreview('recording-silent-rect-while-recording');
  const recordingShot = lastShot;
  const recordingBound = boundFor(ledger.mark, 'RECORDING');
  judgeField(t, 'same-field', 'full-screen rectangle, front camera', idle, recording?.set.at(-1) ?? {}, shot, recordingShot);
  await sleep(Math.max(0, 2000 - (Date.now() - startedAt)));
  const stopAt = Date.now();
  const stopped = await ledger.stop();
  const elapsed = (stopAt - startedAt) / 1000;
  await awaitReady(5000);
  await judgeRecording(t, 'file', stopped.path, { audio: false, seconds: [Math.max(0.5, elapsed - 0.5), elapsed + 0.5], aspect: box ? box.width / box.height : null, shot: recordingShot, bound: recordingBound, video: recording?.set.at(-1)?.video ?? null, front: true });

  const story = ledger.settled();
  judgeLight(t, 'with-flash', 'front', flashUnit, story.recordings.at(-1)?.light ?? []);
  const end = describeEnd(story.recordings.at(-1));
  t.check({
    id: 'audio-state',
    title: 'The recorder reports that audio was disabled for this recording (AudioStats state 1), not that a source failed or was silenced',
    pass: end.finalize === 'ERROR_NONE' && end.audioState === 1,
    actual: end,
  });
  await t.stop();
});

defineCase('recording-limit', 'maxDuration 1500: the recording ends by itself, the preview works meanwhile, and the file is collected later, once (REC-E02, REC-E10)', async (t) => {
  const audio = await audioWherePossible(t);
  await drainRecording();
  await t.start({ position: 'rear', toBack: false, disableAudio: !audio, disableExifHeaderStripping: true });
  const ledger = recordingLedger(t);
  const box = await measurePreview('recording-limit-rect');
  const shot = lastShot;
  const idle = boundLine();
  const aspect = box ? box.width / box.height : null;
  const filesBefore = videoFiles();
  const flashUnit = fields(lastLine(/ flash bound g\d+ /)).flashUnit;

  const started = await ledger.start({ maxDuration: 1500, withFlash: true });
  const startedAt = Date.now();
  const endLine = await awaitLog(ledger.mark, /recording #\d+ ended in /, 8000);
  const endedAfterMs = Date.now() - startedAt;
  const ended = ledger.story();
  const end = describeEnd(ended.recordings.at(-1));
  t.check({
    id: 'ends-by-itself',
    title: 'A recording started with maxDuration 1500 ends by itself: the recorder finalises it with ERROR_DURATION_LIMIT_REACHED while RECORDING, nobody asked for a stop, and its file is kept for the next stopRecordVideo()',
    pass: started.outcome === 'resolved' && endLine !== null && end.endedIn === 'RECORDING' && end.finalize === 'ERROR_DURATION_LIMIT_REACHED' && end.retained === true && end.file !== null && ended.recordings.at(-1).stopRequested.length === 0 && ledger.calls.stops.length === 0,
    actual: started.error ?? { ...end, endedAfterMs, maxDurationMs: ended.recordings.at(-1)?.maxDurationMs },
  });

  // Before anything is collected, and without a new preview: the preview is ready and gives pictures.
  const readyAfterMs = await awaitReady(5000);
  const sample = await t.call('sample-before-collecting', 'captureSample', { quality: 85 });
  const still = await t.call('still-before-collecting', 'capture', {});
  const stillPixels = still.image ? still.image.encodedWidth * still.image.encodedHeight : null;
  t.check({
    id: 'preview-works-before-collecting',
    title: 'With the recording ended and not collected, and no stop() or start() in between: isCameraStarted() is true, captureSample() and capture() resolve pictures of the rectangle (within 1 %), the still under the default budget',
    pass:
      readyAfterMs !== null &&
      sample.record.outcome === 'resolved' &&
      still.record.outcome === 'resolved' &&
      within(aspectOf(sample.image), aspect, 0.01) &&
      within(aspectOf(still.image), aspect, 0.01) &&
      stillPixels < DEFAULT_PIXEL_BUDGET &&
      logSince(ledger.mark, /session created /).length === 0 &&
      ledger.calls.stops.length === 0,
    actual: { readyAfterMs, sample: sample.record.error ?? [sample.image?.displayWidth, sample.image?.displayHeight], still: still.record.error ?? [still.image?.displayWidth, still.image?.displayHeight], stillPixels },
  });
  await landmarks(t, 'still-before-collecting', still, { front: false, exifPreserving: true, shot, bound: idle });
  const restored = boundFor(ledger.mark, 'RECORDING_END');
  t.check({
    id: 'idle-restored',
    title: 'The idle use cases were bound again when the recording ended by itself: the same set, still stream and analysis stream as before it',
    pass: restored.configuration === idle.configuration && restored.still === idle.still && restored.analysis === idle.analysis,
    actual: { before: { configuration: idle.configuration, still: idle.still, analysis: idle.analysis }, after: { configuration: restored.configuration, still: restored.still, analysis: restored.analysis } },
  });

  await sleep(Math.max(0, 4300 - (Date.now() - startedAt)));
  const waitedMs = Date.now() - startedAt;
  const collected = await ledger.stop();
  const again = await ledger.stop();
  t.check({
    id: 'collected-later-once',
    title: `stopRecordVideo() at least 4 s after the start resolves the kept file at once, and the next one rejects "${REC.NOTHING}"`,
    pass: waitedMs >= 4000 && collected.record.outcome === 'resolved' && fileNameOf(collected.path) === end.file && collected.record.durationMs < 1000 && rejectedWith(again.record, REC.NOTHING),
    actual: { waitedMs, first: collected.record.error ?? { path: collected.path, ms: collected.record.durationMs }, second: brief(again.record) },
  });
  // No frame is compared with the preview here: a screenshot of the preview does not fit into 1.5 s of recording.
  await judgeRecording(t, 'file', collected.path, { audio, seconds: [1.0, 2.5], aspect });
  const story = ledger.settled();
  const created = videoFiles().filter((name) => !filesBefore.includes(name));
  t.check({
    id: 'one-file',
    title: 'The recording left one file, the one that was collected, and it was collected through the kept outcome',
    pass: sameJson(created, [fileNameOf(collected.path)]) && sameJson(story.collected, [`file ${end.file}`]) && story.recordings.length === 1,
    actual: { created, collected: story.collected },
  });
  judgeLight(t, 'with-flash', 'rear', flashUnit, story.recordings.at(-1)?.light ?? []);
  await t.stop();
});

defineCase('recording-preview-stop', 'stop() during a recording, then stopRecordVideo(): the file is kept; the calls without a preview; unique names (REC-E04)', async (t) => {
  const audio = await audioWherePossible(t);
  await drainRecording();
  const ledger = recordingLedger(t);
  const filesBefore = videoFiles();

  const stopWithout = await ledger.stop();
  const startWithout = await ledger.start({});
  t.check({
    id: 'without-a-preview',
    title: `Without a preview, and nothing kept: startRecordVideo() and stopRecordVideo() both reject "${NOT_RUNNING}"`,
    pass: rejectedWith(stopWithout.record, NOT_RUNNING) && rejectedWith(startWithout, NOT_RUNNING),
    actual: { stopRecordVideo: brief(stopWithout.record), startRecordVideo: brief(startWithout) },
  });

  await t.start({ position: 'rear', ...FULL, disableAudio: !audio });
  const laidOut = size(boundLine().R);
  const aspect = laidOut ? laidOut.width / laidOut.height : null;
  await ledger.start({});
  await sleep(1500);
  const first = await ledger.stop();
  await awaitReady(5000);
  const firstBytes = first.path ? device.readAppFile(appId, first.path) : null;

  // stop() while it records, and the calls made at once: the recorder is still finalising.
  const second = await ledger.start({});
  const secondAt = Date.now();
  await sleep(1500);
  const previewStop = await harness.call('stop');
  const stoppedAfter = (Date.now() - secondAt) / 1000;
  const running = await harness.call('isCameraStarted');
  const atOnce = await ledger.start({});
  const collected = await ledger.stop();
  const afterSecond = ledger.story();
  const secondEnd = describeEnd(afterSecond.recordings.at(-1));
  t.check({
    id: 'kept-across-stop',
    title: `stop() while it records resolves at once and ends the recording: the recorder is asked to stop before the preview is taken down, and stop() does not wait for it. A startRecordVideo() made at once is turned away ("${REC.ALREADY}" while the recorder finalises, "${NOT_RUNNING}" when it has), and stopRecordVideo() resolves the file`,
    pass:
      second.outcome === 'resolved' &&
      previewStop.outcome === 'resolved' &&
      running.result?.value === false &&
      sameJson(afterSecond.recordings.at(-1)?.stopRequested, ['stop']) &&
      (rejectedWith(atOnce, REC.ALREADY) || rejectedWith(atOnce, NOT_RUNNING)) &&
      collected.record.outcome === 'resolved' &&
      fileNameOf(collected.path) === secondEnd.file,
    actual: { stop: brief(previewStop), stopMs: previewStop.durationMs, isCameraStarted: running.result?.value, stopRequested: afterSecond.recordings.at(-1)?.stopRequested, startAtOnce: brief(atOnce), stopRecordVideo: collected.record.error ?? collected.path, ...secondEnd },
  });
  await judgeRecording(t, 'file-after-preview-stop', collected.path, { audio, seconds: [Math.max(0.5, stoppedAfter - 0.7), stoppedAfter + 0.7], aspect });

  // The same with nobody waiting: the outcome is kept, a start that is turned away does not cost
  // it, and it is collected with no preview running.
  await t.start({ position: 'rear', ...FULL, disableAudio: !audio });
  const third = await ledger.start({});
  await sleep(1500);
  const endMark = logMark();
  await harness.call('stop');
  const endLine = await awaitLog(endMark, /recording #\d+ ended in /, 8000);
  const competing = await ledger.start({});
  const kept = await ledger.stop();
  const nothingLeft = await ledger.stop();
  const afterThird = ledger.story();
  const thirdEnd = describeEnd(afterThird.recordings.at(-1));
  t.check({
    id: 'kept-without-a-preview',
    title: `A recording that ended at stop() with nobody waiting is kept: with no preview a startRecordVideo() rejects "${NOT_RUNNING}" and costs nothing, stopRecordVideo() resolves the kept file, and the next one rejects "${NOT_RUNNING}"`,
    pass:
      third.outcome === 'resolved' &&
      endLine !== null &&
      thirdEnd.retained === true &&
      rejectedWith(competing, NOT_RUNNING) &&
      kept.record.outcome === 'resolved' &&
      fileNameOf(kept.path) === thirdEnd.file &&
      afterThird.collected.includes(`file ${thirdEnd.file}`) &&
      rejectedWith(nothingLeft.record, NOT_RUNNING),
    actual: { ...thirdEnd, competingStart: brief(competing), stopRecordVideo: kept.record.error ?? kept.path, collected: afterThird.collected, next: brief(nothingLeft.record) },
  });

  // A new preview at once takes a picture: nothing of the recordings is in its way.
  await t.start({ position: 'rear', ...FULL, disableAudio: !audio });
  const stillAfter = await t.call('still-after', 'capture', {});
  const names = [first.path, collected.path, kept.path].map(fileNameOf);
  const firstNow = first.path ? device.readAppFile(appId, first.path) : null;
  t.check({
    id: 'unique-and-untouched',
    title: 'Three recordings gave three files with three names, none of them a name that existed before; the first file handed out is byte for byte what it was; a preview started at once takes a picture',
    pass:
      names.every((name) => name !== null && !filesBefore.includes(name)) &&
      new Set(names).size === 3 &&
      !!firstBytes &&
      !!firstNow &&
      sha256(firstBytes) === sha256(firstNow) &&
      stillAfter.record.outcome === 'resolved',
    actual: { names, existedBefore: filesBefore, firstFile: firstBytes && { bytes: firstBytes.length, sha256Before: sha256(firstBytes), sha256After: firstNow && sha256(firstNow) }, stillAfter: brief(stillAfter.record) },
  });
  ledger.settled();
  await t.stop();
});

defineCase('recording-home', 'HOME during a recording: it ends there, the preview comes back by itself, and stopRecordVideo() then gives the file (REC-E03)', async (t) => {
  const audio = await audioWherePossible(t);
  await drainRecording();
  await t.start({ position: 'rear', ...FULL, disableAudio: !audio });
  const ledger = recordingLedger(t);
  const laidOut = size(boundLine().R);
  const started = await ledger.start({});
  const startedAt = Date.now();
  await sleep(1800);
  const leftAfter = (Date.now() - startedAt) / 1000;
  const back = await leaveAndReturn();
  const away = ledger.story();
  const end = describeEnd(away.recordings.at(-1));
  t.check({
    id: 'ended-at-the-pause',
    title: 'The pause asks the recorder to stop, and does not wait for it; the recording ends with its file, kept for the next stopRecordVideo(); after the return the preview is ready again without a start()',
    pass: started.outcome === 'resolved' && sameJson(away.recordings.at(-1)?.stopRequested, ['pause']) && end.file !== null && end.retained === true && back && logSince(ledger.mark, /session created /).length === 0,
    actual: started.error ?? { stopRequested: away.recordings.at(-1)?.stopRequested, ...end, previewReadyAfterReturn: back },
  });
  const collected = await ledger.stop();
  const again = await ledger.stop();
  const still = await t.call('still-after', 'capture', {});
  t.check({
    id: 'collected-after-return',
    title: `After the return stopRecordVideo() resolves the file, the next one rejects "${REC.NOTHING}", and capture() resolves`,
    pass: collected.record.outcome === 'resolved' && fileNameOf(collected.path) === end.file && rejectedWith(again.record, REC.NOTHING) && still.record.outcome === 'resolved',
    actual: { stopRecordVideo: collected.record.error ?? collected.path, next: brief(again.record), capture: brief(still.record) },
  });
  await judgeRecording(t, 'file', collected.path, { audio, seconds: [Math.max(0.5, leftAfter - 0.7), leftAfter + 1.2], aspect: laidOut ? laidOut.width / laidOut.height : null });
  ledger.settled();
  await t.stop();
});

defineCase('recording-rotation', 'The device is turned while it records: the recording keeps the geometry it started with, the preview stays, and the turn is applied when it ends (REC-E05, GEO-E02, D13)', async (t) => {
  const audio = await audioWherePossible(t);
  const variants = [
    ['full', {}, 'the full-screen rectangle, whose shape changes with the turn'],
    ['fixed', { x: 40, y: 60, width: 160, height: 284 }, 'a 160 x 284 rectangle, whose dimensions stay as they are: only the display rotation changes'],
  ];
  for (const [name, rectangle, what] of variants) {
    await drainRecording();
    await t.start({ position: 'rear', toBack: false, disableAudio: !audio, disableExifHeaderStripping: true, ...rectangle });
    const ledger = recordingLedger(t);
    try {
      const box = await measurePreview(`recording-rotation-${name}-upright`);
      const shot = lastShot;
      const idle = boundLine();
      const started = await ledger.start({});
      const startedAt = Date.now();
      const set = ledger.story().recordings.at(-1)?.set.at(-1) ?? {};
      const generations = generationsSince(ledger.mark);
      const recordingBound = boundFor(ledger.mark, 'RECORDING');
      await measurePreview(`recording-rotation-${name}-upright-while-recording`);
      const recordingShot = lastShot;
      judgeField(t, `${name}/same-field`, `${name} (${what})`, idle, set, shot, recordingShot);

      await rotateTo(1);
      frame = frames[1];
      const followed = logSince(ledger.mark, /the preview follows the display to rotation 1, the recording keeps 0/).length;
      const refused = await harness.call('capture', {});
      const turnedBox = await measurePreview(`recording-rotation-${name}-turned`);
      const turnedContent = turnedBox ? frameContent(cropImage(lastShot.image, turnedBox)) : null;
      const during = ledger.story().recordings.at(-1);
      t.check({
        id: `${name}/turned`,
        title: `${name} (${what}): turned to landscape while it records - no generation is opened, the preview follows the display and still shows a picture, the recording goes on, and capture() rejects "${REC.GEOMETRY}"`,
        pass: started.outcome === 'resolved' && displayRotation() === 1 && generationsSince(ledger.mark) === generations && followed === 1 && rejectedWith(refused, REC.GEOMETRY) && during?.ended.length === 0 && turnedContent?.isPicture === true,
        actual: started.error ?? { displayRotation: displayRotation(), generationsOpened: generationsSince(ledger.mark) - generations, previewFollowed: followed, capture: brief(refused), recordingEnded: during?.ended.length, previewColours: turnedContent?.distinct ?? null, previewOnScreen: turnedBox && [turnedBox.width, turnedBox.height] },
      });

      await rotateTo(0);
      frame = frames[0];
      if (set.configuration === 'R0') {
        const upright = await t.call(`${name}-still-turned-back`, 'capture', {});
        t.check({
          id: `${name}/turned-back`,
          title: `${name}: turned back while it still records, the geometry is the recording's again and capture() resolves a picture of the rectangle; still no generation was opened`,
          pass: upright.record.outcome === 'resolved' && within(aspectOf(upright.image), box.width / box.height, 0.01) && generationsSince(ledger.mark) === generations,
          actual: upright.record.error ?? { displayed: [upright.image?.displayWidth, upright.image?.displayHeight], generationsOpened: generationsSince(ledger.mark) - generations },
        });
      }

      await rotateTo(1);
      frame = frames[1];
      await sleep(Math.max(0, 2500 - (Date.now() - startedAt)));
      const stopAt = Date.now();
      const stopped = await ledger.stop();
      const elapsed = (stopAt - startedAt) / 1000;
      const readyAfterMs = await awaitReady(6000);
      const restored = boundFor(ledger.mark, 'RECORDING_END');
      const restoredR = size(restored.R);
      const stillTurned = await t.call(`${name}-still-after-turned`, 'capture', {});
      const sampleTurned = await t.call(`${name}-sample-after-turned`, 'captureSample', { quality: 85 });
      t.check({
        id: `${name}/applied-at-the-end`,
        title: `${name}: stopped while turned - one idle generation is opened, for the display as it is now (view port rotation 1), and capture() and captureSample() resolve pictures of the rectangle as it is now, within 1 %`,
        pass:
          stopped.record.outcome === 'resolved' &&
          readyAfterMs !== null &&
          generationsSince(ledger.mark) === generations + 1 &&
          restored.viewPortRotation === '1' &&
          !!restoredR &&
          stillTurned.record.outcome === 'resolved' &&
          sampleTurned.record.outcome === 'resolved' &&
          within(aspectOf(stillTurned.image), restoredR.width / restoredR.height, 0.01) &&
          within(aspectOf(sampleTurned.image), restoredR.width / restoredR.height, 0.01),
        actual: stopped.record.error ?? { readyAfterMs, generationsOpened: generationsSince(ledger.mark) - generations, viewPortRotation: restored.viewPortRotation, R: restored.R, still: stillTurned.record.error ?? [stillTurned.image?.displayWidth, stillTurned.image?.displayHeight], sample: sampleTurned.record.error ?? [sampleTurned.image?.displayWidth, sampleTurned.image?.displayHeight] },
      });

      await rotateTo(0);
      frame = frames[0];
      await awaitReady(6000);
      const stillAfter = await t.call(`${name}-still-after`, 'capture', {});
      t.check({
        id: `${name}/upright-again`,
        title: `${name}: turned back with nothing recording, the view port follows as it always did and capture() resolves a picture of the upright rectangle`,
        pass: stillAfter.record.outcome === 'resolved' && within(aspectOf(stillAfter.image), box.width / box.height, 0.01) && boundLine().viewPortRotation === '0',
        actual: stillAfter.record.error ?? { displayed: [stillAfter.image?.displayWidth, stillAfter.image?.displayHeight], viewPortRotation: boundLine().viewPortRotation },
      });
      // The file: the shape and the picture of the preview at the moment the recording started.
      await judgeRecording(t, `${name}/file`, stopped.path, { audio, seconds: [Math.max(0.5, elapsed - 0.6), elapsed + 0.6], aspect: box.width / box.height, shot: recordingShot, bound: recordingBound, video: set.video, origin: { x: rectangle.x ?? 0, y: rectangle.y ?? 0 } });
      ledger.settled(`${name}/settled-once`);
    } finally {
      frame = frames[0];
      device.tryShell('settings put system user_rotation 0');
    }
    await t.stop();
    await sleep(800);
  }
});

defineCase('recording-square', 'A square rectangle, whose idle streams may have another shape than the video stream: what the preview, a still and the file show (P2)', async (t) => {
  const audio = await audioWherePossible(t);
  await drainRecording();
  const rectangle = { x: 40, y: 120, width: 200, height: 200 };
  await t.start({ position: 'rear', toBack: false, disableAudio: !audio, disableExifHeaderStripping: true, ...rectangle });
  const ledger = recordingLedger(t);
  const box = await measurePreview('recording-square-rect');
  const shot = lastShot;
  const idle = boundLine();
  const started = await ledger.start({});
  const startedAt = Date.now();
  const set = ledger.story().recordings.at(-1)?.set.at(-1) ?? {};
  const recordingBound = boundFor(ledger.mark, 'RECORDING');
  await measurePreview('recording-square-rect-while-recording');
  const recordingShot = lastShot;
  t.check({
    id: 'start',
    title: 'A recording starts in a square rectangle: the video crop as displayed is square within 1 %',
    pass: started.outcome === 'resolved' && within(displayedAspect(rect(set.videoCrop), Number(set.videoRotationDegrees)), 1, 0.01),
    actual: started.error ?? set,
  });
  judgeField(t, 'same-field', 'square rectangle', idle, set, shot, recordingShot);
  if (set.configuration === 'R0') {
    const still = await t.call('still-meanwhile', 'capture', {});
    t.check({
      id: 'still-meanwhile',
      title: 'capture() while it records resolves a square picture',
      pass: still.record.outcome === 'resolved' && within(aspectOf(still.image), 1, 0.01),
      actual: still.record.error ?? [still.image?.displayWidth, still.image?.displayHeight],
    });
    // The still and the preview are compared whatever the video stream is: what is on screen while it records is what a picture taken then shows.
    await landmarks(t, 'still-meanwhile', still, { front: false, exifPreserving: true, shot: recordingShot, bound: recordingBound, origin: rectangle });
  }
  await sleep(Math.max(0, 2500 - (Date.now() - startedAt)));
  const stopAt = Date.now();
  const stopped = await ledger.stop();
  const elapsed = (stopAt - startedAt) / 1000;
  const readyAfterMs = await awaitReady(5000);
  const restored = boundFor(ledger.mark, 'RECORDING_END');
  const stillAfter = await t.call('still-after', 'capture', {});
  t.check({
    id: 'idle-restored',
    title: 'After the stop the idle use cases are bound as before the recording - the same set, preview, still and analysis streams - and capture() resolves a square picture that matches the preview as it was before the recording',
    pass: readyAfterMs !== null && restored.configuration === idle.configuration && restored.preview === idle.preview && restored.still === idle.still && restored.analysis === idle.analysis && stillAfter.record.outcome === 'resolved' && within(aspectOf(stillAfter.image), 1, 0.01),
    actual: { readyAfterMs, before: { preview: idle.preview, still: idle.still, analysis: idle.analysis }, after: { preview: restored.preview, still: restored.still, analysis: restored.analysis }, still: brief(stillAfter.record) },
  });
  await landmarks(t, 'still-after', stillAfter, { front: false, exifPreserving: true, shot, bound: idle, origin: rectangle });
  await judgeRecording(t, 'file', stopped.path, { audio, seconds: [Math.max(0.5, elapsed - 0.5), elapsed + 0.5], aspect: box ? box.width / box.height : null, shot: recordingShot, bound: recordingBound, video: set.video, origin: rectangle });
  ledger.settled();
  await t.stop();
});

/** The process of the app, or null. */
const processOf = () => device.tryShell(`pidof ${appId}`).trim().split(/\s+/)[0] || null;

/** What the app's process holds: counted before, between and after a row of recordings. A dump that cannot be read is named in it. */
function processResources() {
  const pid = processOf();
  // Each list ends with a line of its own: one that breaks off is not taken for a short one. A thread
  // or a descriptor that goes away while the list is made is not a list that broke off.
  const asApp = (command) => (pid ? device.tryShell(`run-as ${appId} sh -c '${command}'`) : '');
  const threads = asApp(`for t in /proc/${pid}/task/*; do cat $t/comm; done 2>/dev/null; echo ${END_OF_LIST}`);
  const descriptors = asApp(`ls -l /proc/${pid}/fd 2>/dev/null; echo ${END_OF_LIST}`);
  const maps = asApp(`cat /proc/${pid}/maps && echo ${END_OF_LIST}`);
  const camera = device.tryShell('dumpsys media.camera');
  return { ...readProcess({ pid, pidAfter: processOf(), threads, descriptors, maps, camera, appId }), ...memory() };
}

/**
 * REC-E09: two recordings to warm up and ten more, and what the process holds. The twelve
 * recordings that were asked for are the ones that are judged: each is followed through the device
 * log from its own mark, and one the log knows too little about makes the evidence incomplete, not
 * the row shorter.
 *
 * The series is made by collectRecordingCycles() and judged by judgeRecordingCycles()
 * (lib/recording.mjs), which the helper tests run as they are: this function makes the device
 * calls, and reports what those two return through reportRecordingCycles(). It decides nothing
 * about the evidence itself.
 *
 * @param {object} t
 * @param {{ audio: boolean, limitMs?: number, fresh?: boolean }} how `limitMs`: each recording ends by its maxDuration and is
 *   collected afterwards, instead of being stopped; `fresh`: in a process that has not recorded before
 */
async function recordingCycles(t, { audio, limitMs = 0, fresh = false }) {
  if (fresh) {
    // Recordings are counted from one in it, and nothing of an earlier case is in its process.
    const former = processOf();
    await relaunch();
    const pid = processOf();
    if (pid === null || pid === former) {
      throw new Error(`the app was not started in a process of its own (${former} before, ${pid} after)`);
    }
  }
  await drainRecording();
  await t.start({ position: 'rear', ...FULL, disableAudio: !audio });
  const ledger = recordingLedger(t);
  const laidOut = size(boundLine().R);
  const aspect = laidOut ? laidOut.width / laidOut.height : null;
  let last = null;
  const observed = await collectRecordingCycles({
    snapshot: processResources,
    mark: logMark,
    log: recorderLog,
    sleep,
    record: async (cycle, mark) => {
      const started = await ledger.start(limitMs > 0 ? { maxDuration: limitMs } : {});
      let endedByItself = null;
      if (limitMs > 0) {
        // How long a recorder takes to its limit depends on the machine; that it gets there is judged.
        endedByItself = started.outcome === 'resolved' ? (await awaitLog(mark, /recording #\d+ ended in RECORDING /, 20_000)) !== null : false;
      } else {
        await sleep(1200);
      }
      const stopped = await ledger.stop();
      const readyAfterMs = await awaitReady(6000);
      let details = null;
      if (stopped.path) {
        const bytes = device.readAppFile(appId, stopped.path);
        details = bytes.length > 0 ? describeMp4(bytes) : null;
      }
      const video = details?.video[0] ?? null;
      last = stopped.path;
      return {
        start: brief(started),
        ...(limitMs > 0 ? { endedByItself } : {}),
        stop: stopped.record.error ?? fileNameOf(stopped.path),
        readyAfterMs,
        seconds: video?.durationSeconds ?? null,
        samples: video?.samples ?? null,
        audioTracks: details?.audio.length ?? null,
        good: started.outcome === 'resolved' && endedByItself !== false && stopped.record.outcome === 'resolved' && readyAfterMs !== null && !!video && video.samples >= 5 && video.durationSeconds >= 0.7 && video.durationSeconds <= 3 && within(video.displayWidth / video.displayHeight, aspect, 0.02) && details.audio.length === (audio ? 1 : 0),
      };
    },
  });
  const { rows, attempts, beforeEach, warm, end } = observed;
  const counted = rows.slice(CYCLES.warmUp);
  const names = counted.map((row) => row.stop);
  t.check({
    id: 'ten-files',
    title: `Each of the ten recordings started, ${limitMs > 0 ? `ended by itself at maxDuration ${limitMs} and was collected` : 'stopped'} with a file of its own name, left the preview ready again, and its file has a video track of 0.7 to 3 s with samples, the shape of the rectangle, and the audio track that was asked for`,
    pass: counted.length === 10 && counted.every((row) => row.good) && new Set(names).size === 10,
    actual: rows,
  });
  // The four checks about the evidence, the known difference P1 and the notes about P4: all of it decided in lib/recording.mjs.
  const { missingEvidence, early, growth, recorders, release } = reportRecordingCycles(t, observed, {
    sdk: info.sdk,
    verifiedEmulator: VERIFIED.verifiedEmulator,
    markChanged: (id, decision) => report.markChanged(id, decision),
  });
  const still = await t.call('still-after', 'capture', {});
  const decoded = still.bytes ? await decodeJpeg(still.bytes) : null;
  const crashes = device
    .adbRaw(['logcat', '-d', '-v', 'time', '-s', 'AndroidRuntime:E', 'ActivityManager:E'])
    .toString('utf8')
    .split('\n')
    .filter((line) => line.includes(appId) && /FATAL EXCEPTION|ANR in /.test(line));
  t.check({
    id: 'alive-after',
    title: 'Afterwards capture() resolves a picture that is not one colour, and the device log holds no crash and no ANR of the app',
    pass: still.record.outcome === 'resolved' && !!decoded && frameContent(decoded).isPicture && crashes.length === 0,
    actual: { capture: brief(still.record), colours: decoded ? frameContent(decoded).distinct : null, crashes },
  });
  if (last) {
    await judgeRecording(t, 'last-file', last, { audio, seconds: [0.7, 3], aspect });
  }
  ledger.settled();
  // What was measured goes on through the end of the preview. Nothing is judged by it.
  const teardown = [{ afterStopMs: null, ...processResources() }];
  await t.stop();
  const stoppedAt = Date.now();
  for (const wait of [0, 2000, 3000]) {
    await sleep(wait);
    teardown.push({ afterStopMs: Date.now() - stoppedAt, ...processResources() });
  }
  const afterTeardown = rawGrowth(end, teardown.at(-1));
  t.note(`measured differences: the first two recordings: ${describeGrowth(early)}; the ten after them: ${describeGrowth(growth.raw)}; from there to ${teardown.at(-1).afterStopMs} ms after the stop of the preview: ${describeGrowth(afterTeardown)}`);
  (measurements.recordingCycles ??= {})[t.id] = { audio, limitMs, fresh, baseline: beforeEach[0], afterWarmUp: warm, afterTen: end, evidence: missingEvidence, earlyCycles: early, growth, rows, attempts, recorders, release, beforeEach, teardown, teardownGrowth: afterTeardown };
}

defineCase('recording-cycles', 'Ten recordings in a row after two to warm up: ten playable files, and no growth in threads, file descriptors or camera clients (REC-E09)', async (t) => {
  await recordingCycles(t, { audio: await audioWherePossible(t) });
});

for (const [name, how] of [
  ['manual-audio', { audio: true }],
  ['manual-silent', { audio: false }],
  ['limit-audio', { audio: true, limitMs: 1200 }],
  ['limit-silent', { audio: false, limitMs: 1200 }],
]) {
  defineCase(`recording-cycles-${name}`, `The same from the first recording of a process that was started for it: ${how.limitMs ? `each ends by its maxDuration of ${how.limitMs} ms` : 'each is stopped'}, ${how.audio ? 'with' : 'without'} audio (REC-E09)`, async (t) => {
    const refusal = how.audio ? await microphoneAs(true) : null;
    if (refusal !== null) {
      t.skip({ id: 'all', title: 'Twelve recordings with audio', reason: refusal });
      return;
    }
    await recordingCycles(t, { ...how, fresh: true });
  });
}

/**
 * Withdraws the microphone permission so that the system will show its dialog; a skip with the
 * reason where the dialog could not be shown, or where what an answer leaves on the permission -
 * or what an earlier answer left, which has to be cleared first - could not be put back.
 */
async function dialogCanBeAnswered(t) {
  const manager = microphone();
  if (manager.usable && !manager.answerCanBeTakenBack) {
    t.skip({
      id: 'dialog',
      title: 'The permission dialog is answered only where the answer can be taken back afterwards',
      reason: `${manager.whyAnAnswerStays}; the request, the denial and the grant are checked on the images that have the command, and with seams by RecordingControllerTest (recU07) and CameraXRecordingTest (r06, r07)`,
    });
    return false;
  }
  const unusable = await microphoneAs(false, { forDialog: true });
  if (unusable !== null) {
    t.skip({ id: 'dialog', title: 'The permission dialog can be shown only where the microphone permission can be withdrawn', reason: unusable });
    return false;
  }
  return true;
}

defineCase('recording-permission', 'The microphone permission, asked for by the plugin at the recording: denied, then granted, with calls made while the dialog is up (REC-E06)', async (t) => {
  const manager = microphone();
  if (!(await dialogCanBeAnswered(t))) {
    return;
  }
  await drainRecording();
  const filesBefore = videoFiles();
  await t.start({ position: 'rear', ...FULL });
  const ledger = recordingLedger(t);
  const focusAtPreview = windowFocus();
  t.check({
    id: 'preview-without-microphone',
    title: 'A preview starts with the camera permission alone: nothing is asked about the microphone when it starts',
    pass: !isPermissionDialog(focusAtPreview) && manager.state().granted === false && (await awaitReady(3000)) !== null,
    actual: { focus: focusAtPreview, microphone: describeMicrophone(manager.state()) },
  });

  // Denied.
  await beginCall('denied', 'startRecordVideo', {});
  const dialog = await awaitFocus(isPermissionDialog);
  const waiting = ledger.story().recordings.at(-1);
  const duplicate = ledger.add('starts', await plugin('startRecordVideo', {}, 5000));
  const flip = await plugin('flip', {}, 5000);
  const sample = await plugin('captureSample', { quality: 85 }, 5000);
  t.check({
    id: 'dialog',
    title: `The first startRecordVideo() that records audio shows the system's permission dialog and waits (AWAITING_PERMISSION); while it is up a second startRecordVideo() rejects "${REC.ALREADY}", flip() rejects "${REC.FLIP}" and captureSample() rejects "${REC.SAMPLE}"`,
    pass: isPermissionDialog(dialog) && sameJson(waiting?.states, ['AWAITING_PERMISSION']) && rejectedWith(duplicate, REC.ALREADY) && rejectedWith(flip, REC.FLIP) && rejectedWith(sample, REC.SAMPLE),
    actual: { focus: dialog, states: waiting?.states, secondStart: brief(duplicate), flip: brief(flip), captureSample: brief(sample) },
  });
  const deniedButton = isPermissionDialog(dialog) ? device.tapByText(/^Don.t allow$/i) : null;
  const denied = ledger.add('starts', await pendingCall('denied'));
  await awaitFocus((focus) => !isPermissionDialog(focus));
  const readyAfterDenial = await awaitReady(6000);
  const stillAfterDenial = await t.call('still-after-denial', 'capture', {});
  const stopAfterDenial = await ledger.stop();
  t.check({
    id: 'denied',
    title: `"Don't allow": the start rejects "${REC.DENIED}"; the preview is ready again without a start(), capture() resolves, no file was made, and stopRecordVideo() rejects "${REC.NOTHING}"`,
    pass:
      deniedButton !== null &&
      rejectedWith(denied, REC.DENIED) &&
      readyAfterDenial !== null &&
      stillAfterDenial.record.outcome === 'resolved' &&
      sameJson(videoFiles(), filesBefore) &&
      rejectedWith(stopAfterDenial.record, REC.NOTHING) &&
      manager.state().granted === false &&
      logSince(ledger.mark, /session created /).length === 0,
    actual: { tapped: deniedButton, start: brief(denied), readyAfterMs: readyAfterDenial, capture: brief(stillAfterDenial.record), files: videoFiles(), stopRecordVideo: brief(stopAfterDenial.record), microphone: describeMicrophone(manager.state()) },
  });

  // Granted.
  await beginCall('granted', 'startRecordVideo', {});
  const secondDialog = await awaitFocus(isPermissionDialog);
  const grantedButton = isPermissionDialog(secondDialog) ? device.tapByText(/^While using the app$/i) : null;
  const granted = ledger.add('starts', await pendingCall('granted', 12_000));
  const grantedAt = Date.now();
  const recording = ledger.story().recordings.at(-1);
  t.check({
    id: 'granted',
    title: '"While using the app": the same start goes on when the app is resumed and its preview is ready - AWAITING_PERMISSION, PREPARING, STARTING, RECORDING - and resolves, with audio',
    pass: grantedButton !== null && granted.outcome === 'resolved' && sameJson(recording?.states, ['AWAITING_PERMISSION', 'PREPARING', 'STARTING', 'RECORDING']) && recording.audio === true && manager.state().granted === true,
    actual: { focus: secondDialog, tapped: grantedButton, start: brief(granted), states: recording?.states, microphone: describeMicrophone(manager.state()) },
  });
  await sleep(1800);
  const stopAt = Date.now();
  const stopped = await ledger.stop();
  await awaitReady(5000);
  const laidOut = size(boundLine().R);
  if (granted.outcome === 'resolved') {
    const elapsed = (stopAt - grantedAt) / 1000;
    await judgeRecording(t, 'file-after-grant', stopped.path, { audio: true, seconds: [Math.max(0.5, elapsed - 0.5), elapsed + 1.0], aspect: laidOut ? laidOut.width / laidOut.height : null });
  }

  // With the permission there is nothing to ask.
  const third = await ledger.start({});
  const focusAtThird = windowFocus();
  const thirdStates = ledger.story().recordings.at(-1)?.states;
  await sleep(1200);
  const thirdStopped = await ledger.stop();
  const permissions = await plugin('checkPermissions', {}, 5000);
  t.check({
    id: 'not-asked-again',
    title: 'With the permission granted the next startRecordVideo() resolves without a dialog and without waiting for an answer, and records; the permissions the plugin itself declares and reports are still the camera alone',
    pass: third.outcome === 'resolved' && !isPermissionDialog(focusAtThird) && sameJson(thirdStates, ['PREPARING', 'STARTING', 'RECORDING']) && thirdStopped.record.outcome === 'resolved' && permissions.outcome === 'resolved' && sameJson(Object.keys(permissions.value ?? {}), ['camera']),
    actual: { start: brief(third), focus: focusAtThird, states: thirdStates, stop: thirdStopped.record.error ?? fileNameOf(thirdStopped.path), checkPermissions: permissions.value ?? permissions.error },
  });
  ledger.settled();
  await t.stop();
});

/**
 * A scenario of recording-permission-overlap in the order it is not written for: the stop and the
 * second start were made before the dialog of the first start paused the activity, and run when the
 * camera had been retired for it. The second start is then answered as any start without a camera,
 * and the answer of the dialog is nobody's. What that order requires is checked here; with all of
 * it the scenario is reported as `precondition not met — late admission`, by itself and not as a
 * pass, and with any of it broken it fails.
 */
async function lateAdmission(t, { answer, title, ledger, first, cancel, firstDialog, admission }) {
  const denied = answer === 'denied';
  const ignored = /a microphone permission answer with no recording waiting for it; ignored/;
  const asks = /recording #\d+ asks for the microphone/;
  const second = ledger.add('starts', await pendingCall('second', 5000));
  const answerTapped = isPermissionDialog(firstDialog) ? device.tapByText(denied ? /^Don.t allow$/i : /^While using the app$/i) : null;
  await awaitFocus((focus) => !isPermissionDialog(focus));
  const readyAgainMs = await awaitReady(6000);
  // Read before anything else is asked of the plugin.
  const beforeFresh = {
    answersIgnored: ledger.lines(ignored).length,
    accepted: ledger.story().recordings.length,
    requests: ledger.lines(asks).length,
    dialogUp: isPermissionDialog(windowFocus()),
    microphoneGranted: microphone().state().granted,
  };
  const idleStop = (await ledger.stop()).record;
  const idleSample = await plugin('captureSample', { quality: 85 }, 5000);

  // A start of the page now that the preview is back.
  await beginCall('fresh', 'startRecordVideo', {});
  let freshFocus = null;
  let freshTapped = null;
  if (denied) {
    // The system has an answer for the cancelled start only: this one is asked about.
    freshFocus = await awaitFocus(isPermissionDialog);
    freshTapped = isPermissionDialog(freshFocus) ? device.tapByText(/^While using the app$/i) : null;
  }
  const fresh = ledger.add('starts', await pendingCall('fresh', 15_000));
  const startedAt = Date.now();
  if (!denied) {
    freshFocus = windowFocus();
  }
  const story = ledger.story();
  const freshRecording = story.recordings.length === 2 ? { audio: story.recordings[1].audio, states: story.recordings[1].states } : null;
  const afterFresh = { accepted: story.recordings.length, requests: ledger.lines(asks).length, answersIgnored: ledger.lines(ignored).length };
  await sleep(1500);
  const stopAt = Date.now();
  const stopped = await ledger.stop();
  await awaitReady(5000);

  const verdict = judgeLateAdmission(
    { answer, first, cancel, second, answerTapped, readyAgainMs, beforeFresh, idleStop, idleSample, fresh, freshDialogUp: isPermissionDialog(freshFocus), freshTapped, freshRecording, afterFresh, freshStop: stopped.record },
    { cancelled: REC.CANCELLED, nothing: REC.NOTHING, notRunning: NOT_RUNNING, sampleRefused: REC.SAMPLE },
  );
  const entry = {
    id: answer,
    title: `${title}. The first start rejects "${REC.CANCELLED}" and the stop "${REC.NOTHING}". In the late order - the second start run after the camera was retired for the dialog - it rejects "${NOT_RUNNING}" instead, the answer is ignored once, and a start made when the preview is back records with audio`,
    actual: {
      admission,
      violated: verdict.violated,
      firstDialog,
      answerTapped,
      first: brief(first),
      cancel: brief(cancel),
      second: brief(second),
      readyAgainMs,
      beforeFresh,
      idleStop: brief(idleStop),
      idleSample: brief(idleSample),
      freshFocus,
      freshTapped,
      fresh: brief(fresh),
      freshRecording,
      afterFresh,
      freshStop: stopped.record.error ?? fileNameOf(stopped.path),
      microphone: describeMicrophone(microphone().state()),
    },
  };
  if (verdict.held) {
    t.skip({ ...entry, status: LATE_ADMISSION, reason: `${admission.reason}; everything that order requires held` });
  } else {
    t.check({ ...entry, pass: false });
  }
  if (fresh.outcome === 'resolved') {
    const laidOut = size(boundLine().R);
    const elapsed = (stopAt - startedAt) / 1000;
    await judgeRecording(t, `file-${answer}`, stopped.path, { audio: true, seconds: [Math.max(0.5, elapsed - 0.5), elapsed + 1.0], aspect: laidOut ? laidOut.width / laidOut.height : null });
  }
  ledger.settled(`settled-once-${answer}`);
  await t.stop();
}

defineCase('recording-permission-overlap', 'A start that is cancelled while its microphone request is on its way, and another start right behind it: the second one gets an answer of its own (REC-E06)', async (t) => {
  // The page makes the three calls in one turn, before the dialog of the first start is there: the
  // system has one permission dialog at a time and turns a second request away at once.
  const starts = [
    ['first', 'startRecordVideo', {}],
    ['cancel', 'stopRecordVideo', {}],
    ['second', 'startRecordVideo', {}],
  ];
  for (const [answer, title] of [
    ['denied', 'The dialog of the cancelled start is answered "Don\'t allow": the second start is not rejected for it, the system asks again for the second one, and with "While using the app" that one records with audio'],
    ['granted', 'The dialog of the cancelled start is answered "While using the app": the second start goes on without another dialog and records with audio'],
  ]) {
    if (!(await dialogCanBeAnswered(t))) {
      return;
    }
    await drainRecording();
    await t.start({ position: 'rear', ...FULL });
    const ledger = recordingLedger(t);
    await beginCalls(starts);
    const firstDialog = await awaitFocus(isPermissionDialog);
    const first = ledger.add('starts', await pendingCall('first'));
    const cancel = ledger.add('stops', await pendingCall('cancel'));
    // In which order the main thread ran the three calls and the pause that the dialog brings: read
    // from the plugin's log of this scenario while the dialog is still up, never from how the second
    // start ended. A call that Capacitor received before the pause can be run after the camera was
    // retired for it; the retirement is the last line the order is told from.
    await awaitLog(ledger.mark, /retired g\d+/, 6000);
    const admission = overlapAdmission(ledger.lines(/./));
    if (admission.order === 'late') {
      await lateAdmission(t, { answer, title, ledger, first, cancel, firstDialog, admission });
      continue;
    }
    const firstTap = isPermissionDialog(firstDialog) ? device.tapByText(answer === 'denied' ? /^Don.t allow$/i : /^While using the app$/i) : null;
    let secondDialog = null;
    let secondTap = null;
    let whileAsked = null;
    if (answer === 'denied') {
      // The dialog of the second start replaces the one that was answered: what tells them apart is the log.
      await awaitLog(ledger.mark, /recording #\d+ is not what the microphone was denied for/, 6000);
      await sleep(800);
      secondDialog = await awaitFocus(isPermissionDialog);
      whileAsked = await page.evaluate(`window.__cphPending?.second?.outcome ?? null`);
      secondTap = isPermissionDialog(secondDialog) ? device.tapByText(/^While using the app$/i) : null;
    }
    const second = ledger.add('starts', await pendingCall('second', 15_000));
    const startedAt = Date.now();
    const recordings = ledger.story().recordings;
    const requests = ledger.lines(/recording #\d+ asks for the microphone/).length;
    t.check({
      id: answer,
      title: `${title}. The first start rejects "${REC.CANCELLED}" and the stop "${REC.NOTHING}"`,
      pass:
        // An order that the log does not prove is not this one, whatever the calls were answered.
        admission.order === 'early' &&
        firstTap !== null &&
        rejectedWith(first, REC.CANCELLED) &&
        rejectedWith(cancel, REC.NOTHING) &&
        second.outcome === 'resolved' &&
        recordings.length === 2 &&
        recordings.at(-1).audio === true &&
        sameJson(recordings.at(-1).states, ['AWAITING_PERMISSION', 'PREPARING', 'STARTING', 'RECORDING']) &&
        (answer === 'denied' ? whileAsked === 'pending' && secondTap !== null && requests === 2 : requests === 1),
      actual: { admission, firstDialog, firstTap, first: brief(first), cancel: brief(cancel), secondDialog, whileAsked, secondTap, second: brief(second), requests, states: recordings.map((recording) => recording.states), microphone: describeMicrophone(microphone().state()) },
    });
    await sleep(1500);
    const stopAt = Date.now();
    const stopped = await ledger.stop();
    await awaitReady(5000);
    if (second.outcome === 'resolved') {
      const laidOut = size(boundLine().R);
      const elapsed = (stopAt - startedAt) / 1000;
      await judgeRecording(t, `file-${answer}`, stopped.path, { audio: true, seconds: [Math.max(0.5, elapsed - 0.5), elapsed + 1.0], aspect: laidOut ? laidOut.width / laidOut.height : null });
    }
    ledger.settled(`settled-once-${answer}`);
    await t.stop();
  }
});

defineCase('recording-lost-file', 'A video that was cut to nothing in the cache before it was collected: one rejection, and the next recording works (REC-E10)', async (t) => {
  const audio = await audioWherePossible(t);
  await drainRecording();
  await t.start({ position: 'rear', ...FULL, disableAudio: !audio });
  const ledger = recordingLedger(t);
  const started = await ledger.start({ maxDuration: 1000 });
  await awaitLog(ledger.mark, /recording #\d+ ended in \w+ .*\(retained\)/, 8000);
  await awaitReady(5000);
  const kept = describeEnd(ledger.story().recordings.at(-1));
  const path = kept.file ? `cache/${kept.file}` : null;
  const sizeOf = () => (path ? Number(device.tryShell(`run-as ${appId} stat -c %s ${path}`).trim() || NaN) : NaN);
  const before = sizeOf();
  if (path) {
    // The system may do this, and more, to any file of a cache directory at any time.
    device.tryShell(`run-as ${appId} sh -c ': > ${path}'`);
  }
  const after = sizeOf();
  const collected = await ledger.stop();
  const again = await ledger.stop();
  t.check({
    id: 'one-rejection',
    title: `A recording that ended by itself is finished and kept; its file is emptied before it is collected: stopRecordVideo() rejects "${REC.NO_OUTPUT}" and resolves no path, and the next one rejects "${REC.NOTHING}"`,
    pass: started.outcome === 'resolved' && kept.retained === true && kept.error === null && before > 0 && after === 0 && rejectedWith(collected.record, REC.NO_OUTPUT) && rejectedWith(again.record, REC.NOTHING),
    actual: { start: brief(started), kept, bytesBefore: before, bytesAfter: after, stop: brief(collected.record), nextStop: brief(again.record) },
  });
  const next = await ledger.start({});
  const startedAt = Date.now();
  await sleep(1500);
  const stopAt = Date.now();
  const stopped = await ledger.stop();
  await awaitReady(5000);
  t.check({
    id: 'next-recording',
    title: 'The next recording starts and its stop resolves a file',
    pass: next.outcome === 'resolved' && stopped.record.outcome === 'resolved',
    actual: { start: brief(next), stop: stopped.record.error ?? fileNameOf(stopped.path) },
  });
  const laidOut = size(boundLine().R);
  const elapsed = (stopAt - startedAt) / 1000;
  await judgeRecording(t, 'next-file', stopped.path, { audio, seconds: [Math.max(0.5, elapsed - 0.5), elapsed + 0.5], aspect: laidOut ? laidOut.width / laidOut.height : null });
  ledger.settled();
  await t.stop();
});

defineCase('recording-undeclared', 'An app that does not declare RECORD_AUDIO: the preview works, a recording with audio is refused with the reason, a recording with disableAudio records', async (t) => {
  const manager = microphone();
  if (!manager.before.readable || manager.before.declared) {
    t.skip({
      id: 'variant',
      title: 'This case is for the example app built without the RECORD_AUDIO permission in its manifest',
      reason: manager.before.readable ? 'the installed app declares RECORD_AUDIO' : 'the declared permissions of the installed app could not be read',
    });
    return;
  }
  await drainRecording();
  await t.start({ position: 'rear', ...FULL });
  const ledger = recordingLedger(t);
  const filesBefore = videoFiles();
  const refused = await ledger.start({});
  const focus = windowFocus();
  const ready = await awaitReady(3000);
  const still = await t.call('still-after-refusal', 'capture', {});
  t.check({
    id: 'refused-with-the-reason',
    title: `The preview starts with the camera permission alone; startRecordVideo() rejects "${REC.UNDECLARED}" at once, without a dialog and without a file; the preview stays ready and capture() resolves`,
    pass: rejectedWith(refused, REC.UNDECLARED) && !isPermissionDialog(focus) && ready !== null && still.record.outcome === 'resolved' && sameJson(videoFiles(), filesBefore),
    actual: { start: brief(refused), focus, readyAfterMs: ready, capture: brief(still.record), files: videoFiles() },
  });
  await t.stop();

  await t.start({ position: 'rear', ...FULL, disableAudio: true });
  const laidOut = size(boundLine().R);
  const started = await ledger.start({});
  const startedAt = Date.now();
  await sleep(1800);
  const stopAt = Date.now();
  const stopped = await ledger.stop();
  await awaitReady(5000);
  t.check({
    id: 'silent-records',
    title: 'The same app records with a preview started with disableAudio',
    pass: started.outcome === 'resolved' && stopped.record.outcome === 'resolved',
    actual: { start: brief(started), stop: stopped.record.error ?? stopped.path },
  });
  const elapsed = (stopAt - startedAt) / 1000;
  await judgeRecording(t, 'silent-file', stopped.path, { audio: false, seconds: [Math.max(0.5, elapsed - 0.5), elapsed + 0.5], aspect: laidOut ? laidOut.width / laidOut.height : null });
  ledger.settled();
  await t.stop();
});

/** Presses a control of the page as a finger would reach it: the element's own click, after it is in view. */
const press = (testId) =>
  page.evaluate(`(() => {
    const element = document.querySelector('[data-testid="${testId}"]');
    if (!element || element.disabled) {
      return element ? 'disabled' : 'missing';
    }
    element.scrollIntoView({ block: 'center' });
    element.click();
    return 'pressed';
  })()`);
const textOf = (testId) => page.evaluate(`document.querySelector('[data-testid="${testId}"]')?.textContent?.trim() ?? null`);
async function awaitText(testId, wanted, timeoutMs = 8000) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    const text = await textOf(testId);
    if (wanted(text) || Date.now() > deadline) {
      return text;
    }
    await sleep(150);
  }
}

defineCase('recording-ui', 'The page itself: Start recording, Stop recording and the result as the page plays it; a recording that ended by itself, or whose preview was stopped, is offered for collection; a start that is turned away leaves the page usable', async (t) => {
  const audio = await audioWherePossible(t);
  await drainRecording();
  await t.start({ position: 'rear', ...FULL, disableAudio: !audio });
  const mark = logMark();
  const tabBefore = await page.evaluate(`document.querySelector('.cph-tab[aria-current="page"]')?.getAttribute('data-testid') ?? null`);
  await press('tab-live');
  await sleep(300);
  const guidance = await textOf('record-audio');
  const micButton = await page.evaluate(`document.querySelector('[data-testid="request-microphone"]') !== null`);
  t.check({
    id: 'guidance',
    title: 'On Android the Recording panel says where the audio of a recording comes from, and no longer offers a button that asks the WebView for the microphone',
    pass: typeof guidance === 'string' && guidance.length > 0 && micButton === false,
    actual: { guidance, requestMicrophoneButton: micButton },
  });

  const pressedStart = await press('record-start');
  const state = await awaitText('record-state', (text) => text === 'recording');
  await sleep(1800);
  const pressedStop = await press('record-stop');
  // The page turns to its Results panel when a recording is delivered; the state is read after it.
  await sleep(600);
  await press('tab-results');
  const shown = await page.evaluate(
    `(async () => {
      const deadline = performance.now() + 8000;
      let video = null;
      while (performance.now() < deadline) {
        video = document.querySelector('video[data-testid="result-video"]');
        if (video && video.readyState >= 2) {
          break;
        }
        await new Promise((resolve) => setTimeout(resolve, 150));
      }
      if (!video) {
        return { present: false };
      }
      const from = video.currentTime;
      video.muted = true;
      let played = null;
      let playedWithinMs = null;
      try {
        await video.play();
        // On a busy device the player takes a while to show its first frames: what counts is that the clock moves.
        const asked = performance.now();
        while (video.currentTime - from <= 0.2 && !video.ended && performance.now() - asked < 5000) {
          await new Promise((resolve) => setTimeout(resolve, 50));
        }
        video.pause();
        played = video.currentTime - from;
        playedWithinMs = Math.round(performance.now() - asked);
      } catch (error) {
        played = String(error?.message ?? error);
      }
      return { present: true, src: video.currentSrc || video.src, readyState: video.readyState, width: video.videoWidth, height: video.videoHeight, durationSeconds: video.duration, advancedSeconds: played, playedWithinMs };
    })()`,
    { timeoutMs: 20_000 },
  );
  await press('tab-live');
  const stateAfter = await awaitText('record-state', (text) => text === 'idle');
  const story = recordingStory(logSince(mark));
  t.check({
    id: 'start-stop-play',
    title: 'Start recording shows the state "recording"; Stop recording returns it to "idle" and the Result panel holds a video element with the recorded file, which has a size, a duration and a clock that advances when it is played',
    pass:
      pressedStart === 'pressed' &&
      state === 'recording' &&
      pressedStop === 'pressed' &&
      stateAfter === 'idle' &&
      shown.present === true &&
      shown.width > 0 &&
      shown.height > 0 &&
      shown.durationSeconds > 1 &&
      typeof shown.advancedSeconds === 'number' &&
      shown.advancedSeconds > 0.2 &&
      story.starts.resolved.length === 1 &&
      story.stops.resolved.length === 1 &&
      /videoTmp(_\d+)?\.mp4/.test(shown.src ?? ''),
    actual: { pressedStart, state, pressedStop, stateAfter, video: shown, native: { startsResolved: story.starts.resolved.length, stopsResolved: story.stops.resolved, startsRejected: story.starts.rejected, stopsRejected: story.stops.rejected } },
  });

  // A recording that ends by itself: the page does not claim to know; it offers the collection.
  await awaitReady(5000);
  const limitMark = logMark();
  const limited = await harness.call('startRecordVideo', { maxDuration: 1500 });
  const ended = await awaitLog(limitMark, /recording #\d+ ended in RECORDING/, 8000);
  const hint = await awaitText('record-uncollected', (text) => typeof text === 'string' && text.length > 0, 4000);
  const stateMeanwhile = await textOf('record-state');
  const pressedCollect = await press('record-stop');
  await sleep(1000);
  await press('tab-live');
  const stateCollected = await awaitText('record-state', (text) => text === 'idle', 6000);
  const hintAfter = await textOf('record-uncollected');
  const collectedStory = recordingStory(logSince(limitMark));
  t.check({
    id: 'ended-by-itself',
    title: 'After maxDuration the page says that the recording may have ended and that Stop recording collects what it left - it shows no result of its own making; Stop recording then collects the kept file, once, and the hint goes',
    pass: limited.outcome === 'resolved' && ended !== null && typeof hint === 'string' && /maxDuration/.test(hint) && pressedCollect === 'pressed' && hintAfter === null && stateCollected === 'idle' && collectedStory.stops.resolved.length === 1 && collectedStory.collected.length === 1 && collectedStory.stops.rejected.length === 0,
    actual: { start: brief(limited), endedByItself: ended !== null, hint, stateMeanwhile, pressedCollect, hintAfter, stateCollected, native: { collected: collectedStory.collected, stopsResolved: collectedStory.stops.resolved, stopsRejected: collectedStory.stops.rejected } },
  });

  // The preview is stopped during a recording, with the page's own buttons: the page offers what
  // the recording left, and Stop recording collects it although no preview is running.
  const resultVideo = (otherThan) =>
    page.evaluate(
      `(async () => {
        const deadline = performance.now() + 8000;
        let video = null;
        while (performance.now() < deadline) {
          video = document.querySelector('video[data-testid="result-video"]');
          if (video && video.readyState >= 1 && (video.currentSrc || video.src) !== ${JSON.stringify(otherThan ?? '')}) {
            break;
          }
          await new Promise((resolve) => setTimeout(resolve, 150));
        }
        return video ? { present: true, src: video.currentSrc || video.src, width: video.videoWidth, height: video.videoHeight, durationSeconds: video.duration } : { present: false };
      })()`,
      { timeoutMs: 20_000 },
    );
  await press('tab-results');
  const before = await resultVideo(null);
  await press('tab-live');
  await awaitReady(5000);
  const stopMark = logMark();
  const pressedStartAgain = await press('record-start');
  const stateAgain = await awaitText('record-state', (text) => text === 'recording');
  await sleep(1500);
  const pressedPreviewStop = await press('dock-stop');
  const endedWithoutPreview = await awaitLog(stopMark, /recording #\d+ ended in FINALIZING/, 8000);
  await press('tab-live');
  const stopHint = await awaitText('record-uncollected', (text) => typeof text === 'string' && text.length > 0, 4000);
  const running = await harness.call('isCameraStarted');
  const pressedCollectKept = await press('record-stop');
  const resolvedKept = await awaitLog(stopMark, /recording: stop resolved /, 8000);
  await sleep(600);
  await press('tab-results');
  const kept = await resultVideo(before.present ? before.src : null);
  await press('tab-live');
  const stateKept = await awaitText('record-state', (text) => text === 'idle', 6000);
  const hintKept = await textOf('record-uncollected');
  const keptStory = recordingStory(logSince(stopMark));
  t.check({
    id: 'preview-stopped',
    title: 'Stop preview during a recording: the page says that what the recording left may be waiting; with no preview running, Stop recording collects the file once, the Result panel shows it as another video than before, and the hint goes',
    pass:
      pressedStartAgain === 'pressed' &&
      stateAgain === 'recording' &&
      pressedPreviewStop === 'pressed' &&
      endedWithoutPreview !== null &&
      typeof stopHint === 'string' &&
      /preview was stopped/.test(stopHint) &&
      running.result?.value === false &&
      pressedCollectKept === 'pressed' &&
      resolvedKept !== null &&
      kept.present === true &&
      /videoTmp(_\d+)?\.mp4/.test(kept.src ?? '') &&
      kept.src !== before.src &&
      kept.durationSeconds > 0.8 &&
      stateKept === 'idle' &&
      hintKept === null &&
      keptStory.starts.resolved.length === 1 &&
      keptStory.collected.length === 1 &&
      keptStory.stops.resolved.length === 1 &&
      keptStory.stops.rejected.length === 0,
    actual: { pressedStartAgain, stateAgain, pressedPreviewStop, endedWithoutPreview: endedWithoutPreview !== null, stopHint, isCameraStarted: brief(running), pressedCollectKept, before, kept, stateKept, hintKept, native: { collected: keptStory.collected, stopsResolved: keptStory.stops.resolved, stopsRejected: keptStory.stops.rejected } },
  });

  // A failure and the way out of it, with the page's own buttons: with no preview Start recording
  // is turned away and the page is idle again; after Start preview the next recording is ordinary.
  const pageLog = () => page.evaluate(`JSON.stringify(window.__cameraPreviewHarness.log().slice(-8))`);
  const pressedWithoutPreview = await press('record-start');
  await sleep(1200);
  const stateRefused = await textOf('record-state');
  const logRefused = await pageLog();
  // The page's Start preview uses the page's own options, which record audio; where this app
  // cannot be given the microphone the preview is started without audio instead.
  const pressedPreviewStart = audio ? await press('dock-start') : ((await t.start({ position: 'rear', ...FULL, disableAudio: true })), 'started-without-audio');
  const readyAgain = await awaitReady(10_000);
  await press('tab-live');
  const recoverMark = logMark();
  const pressedRecover = await press('record-start');
  const stateRecover = await awaitText('record-state', (text) => text === 'recording');
  await sleep(1500);
  const pressedRecoverStop = await press('record-stop');
  const resolvedRecover = await awaitLog(recoverMark, /recording: stop resolved /, 8000);
  await sleep(600);
  await press('tab-live');
  const stateRecovered = await awaitText('record-state', (text) => text === 'idle', 6000);
  const recoverStory = recordingStory(logSince(recoverMark));
  t.check({
    id: 'failure-and-recovery',
    title: 'With no preview running, Start recording is rejected with "Camera is not running" and the page is idle again; after Start preview the same buttons record and stop an ordinary recording',
    pass:
      pressedWithoutPreview === 'pressed' &&
      stateRefused === 'idle' &&
      /Camera is not running/.test(logRefused ?? '') &&
      (pressedPreviewStart === 'pressed' || pressedPreviewStart === 'started-without-audio') &&
      readyAgain !== null &&
      pressedRecover === 'pressed' &&
      stateRecover === 'recording' &&
      pressedRecoverStop === 'pressed' &&
      resolvedRecover !== null &&
      stateRecovered === 'idle' &&
      recoverStory.starts.resolved.length === 1 &&
      recoverStory.stops.resolved.length === 1 &&
      recoverStory.stops.rejected.length === 0,
    actual: { pressedWithoutPreview, stateRefused, refusedInThePageLog: /Camera is not running/.test(logRefused ?? ''), pressedPreviewStart, readyAgain, pressedRecover, stateRecover, pressedRecoverStop, stateRecovered, native: { startsResolved: recoverStory.starts.resolved.length, stopsResolved: recoverStory.stops.resolved, stopsRejected: recoverStory.stops.rejected } },
  });
  if (tabBefore) {
    await press(tabBefore);
  }
  await t.stop();
});

// ------------------------------------------------------------------ run

let exitCode = 1;
// The run switches automatic rotation off and turns the display. Both settings are put back when
// it ends, however it ends - by the registry that also puts the camera app-op back, which is what
// the signal handlers run. Registered before the first of them is written.
cleanup.installSignalHandlers();
// Both settings are read before anything about the device is changed - the app has not been
// started, nothing has been written. A setting that cannot be read, or whose answer is no value of
// that setting, cannot be put back: the run ends here, and the device is as it was found.
let rotationSettings;
try {
  rotationSettings = rememberRotation(device, { strict: true });
} catch (error) {
  console.error(`android-camerax: ${error.message}`);
  process.exit(2);
}
cleanup.register('display rotation settings', restoreRotationVerified(rotationSettings));
/** Puts back what is still changed; what could not be put back, or not be confirmed, is said and fails the run. */
function putBack(occasion) {
  cleanup.runAll(occasion);
  return cleanup.failures();
}
try {
  if (!device.isAppRunning(appId)) {
    device.launch(appId);
  }
  await attach();
  await harness.reset();
  // The display is turned by setting user_rotation, which the system follows only while automatic
  // rotation is off. A freshly booted emulator has it on. What both settings were is known (above).
  device.tryShell('settings put system accelerometer_rotation 0');
  device.tryShell('settings put system user_rotation 0');
  await sleep(500);
  frames[0] = await calibrate();
  for (const turn of [1, 3]) {
    await rotateTo(turn);
    if (displayRotation() !== turn) {
      throw new Error(`the device did not take display rotation ${turn} (it is at ${displayRotation()}); the rotation cases cannot run`);
    }
    frames[turn] = await calibrate();
  }
  await rotateTo(0);
  frame = frames[0];
  if (!frames[0].box || !frames[1].box || !frames[3].box) {
    throw new Error('the WebView could not be located in a screenshot');
  }
  report.note(`device ${info.model} (API ${info.sdk}, ${info.abi}, page size ${info.pageSize ?? 'unknown'}); display ${info.widthPx}x${info.heightPx} @ ${info.densityDpi} dpi; WebView at ${JSON.stringify(frame.box)}`);

  for (const testCase of cases) {
    if ((only.length > 0 && !only.includes(testCase.id)) || skip.includes(testCase.id)) {
      continue;
    }
    console.log(`\n${testCase.id} — ${testCase.title}`);
    try {
      await harness.reset();
      await testCase.run(context(testCase.id));
    } catch (error) {
      if (isTargetLost(error) || device.lost()) {
        // Not a case that failed: the emulator instance is gone or was replaced. Nothing below may
        // run - it would turn the display of, and start the app on, whatever answers now.
        throw device.lost() ?? error;
      }
      report.check({ id: `${testCase.id}/completed`, type: 'harness', title: 'The case ran to completion', pass: false, actual: String(error.message ?? error) });
      device.tryShell('settings put system user_rotation 0');
      if (!(await page.evaluate('1', { timeoutMs: 5000 }).catch(() => null))) {
        // The app is gone; start it again so that the remaining cases can run.
        page?.close();
        device.tryShell(`am force-stop ${appId}`);
        device.removeForward(port);
        device.launch(appId);
        await attach();
      } else {
        await harness.call('stop');
      }
    }
    if (device.lost()) {
      // Found inside a case that went on all the same: the run does not.
      throw device.lost();
    }
  }

  // Every recorder of the run, with what CameraX logged about its release: evidence for finding P4 of
  // stage 3C, not a check. A line that is missing here is an observation that is missing.
  const { rows, unmatched } = recorderLedger(recorderLog());
  const recorders = rows.filter((row) => row.state !== 'no recorder');
  if (recorders.length > 0 || unmatched.length > 0) {
    const inState = (state) => recorders.filter((row) => row.state === state);
    const named = (some) => (some.length > 0 ? ` (${some.map((row) => `#${row.recording} of process ${row.pid}, accepted ${row.accepted}${row.finalized ? `, finalised ${row.finalized}` : ''}${row.problems.length > 0 ? `: ${row.problems.join(', ')}` : ''}`).join('; ')})` : '');
    const [seen, unseen, unended, incomplete] = ['release seen', 'no release seen', 'never finalised', 'incomplete'].map(inState);
    measurements.recorders = { all: recorders.length, releaseSeen: seen.length, releaseNotSeen: unseen, neverFinalised: unended, incomplete, unmatched, ledger: rows };
    report.note(`recorders in this run's log: ${recorders.length}; release seen for ${seen.length}, not seen for ${unseen.length}${named(unseen)}, never finalised ${unended.length}${named(unended)}, logged incompletely ${incomplete.length}${named(incomplete)}; events that belong to no recording: ${unmatched.length}`);
  }
  writeFileSync(join(outDir, 'logcat.txt'), device.adbRaw(['logcat', '-d', '-v', 'time', '-s', `${LOG_TAG}:V`, 'CameraPreview:V', 'AndroidRuntime:E', 'Capacitor:E']));
  // Before the report is written, so that the report says whether the device is as it was.
  const notPutBack = putBack('the end of the run');
  report.check({
    id: 'cleanup/restored',
    type: 'harness',
    title: 'What the run changed about the device - the rotation settings, and the camera app-op where a start was made to fail - was put back and read back as it was before',
    pass: notPutBack.length === 0,
    actual: { device: target.serial, original: rotationSettings.original, results: cleanup.results() },
  });
  measurements.cleanup = cleanup.results();
  writeFileSync(join(outDir, 'measurements.json'), `${JSON.stringify(measurements, null, 1)}\n`);
  report.write(outDir, {
    device: `${info.model}, Android ${info.release} (API ${info.sdk}), ${info.abi}`,
    display: `${info.widthPx}x${info.heightPx} @ ${info.densityDpi} dpi`,
    pageSize: info.pageSize ?? 'unknown',
    appId,
    deviceKey,
    label,
  });
  exitCode = report.failed().length === 0 ? 0 : 1;
} catch (error) {
  if (isTargetLost(error)) {
    console.error(`android-camerax: the run stops here: ${error.message}. Nothing more is asked of whatever answers as ${target.serial}`);
  } else {
    console.error(`android-camerax: ${error.stack ?? error}`);
  }
  report.note(`run aborted: ${error.message ?? error}`);
  for (const failure of putBack('a run that was aborted')) {
    report.note(`NOT put back: ${failure.name}: ${failure.error}`);
  }
  report.write(outDir, { deviceKey });
} finally {
  // Nothing is left to do here after a run that got to its end; after anything else this is where
  // the device is put back. A failure to do so is never the quiet end of a run.
  const notPutBack = putBack('the end of the process');
  for (const failure of notPutBack) {
    console.error(`android-camerax: NOT put back: ${failure.name}: ${failure.error}`);
  }
  if (notPutBack.length > 0) {
    exitCode = 1;
  }
  page?.close();
  if (!device.lost()) {
    // The forwarded port belongs to the instance the run was pinned to; with that one gone there
    // is nothing of this run to remove from whatever answers under the serial now.
    try {
      device.removeForward(port);
    } catch (error) {
      console.error(`android-camerax: ${error.message}`);
      exitCode = 1;
    }
  }
}

process.exit(exitCode);
