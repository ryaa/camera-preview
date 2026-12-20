// Checks that only make sense for the CameraX backend of the Android plugin: the size, quality,
// metadata and rotation contracts of still capture, what a sample is and how fast it comes, what a
// capture that asks for more pixels than the still stream holds does, readiness at the moment
// start() resolves, the preview stream that was selected, and a burst with memory samples.
//
//   adb install -r android/app/build/outputs/apk/debug/app-debug.apk
//   node e2e/android-camerax.mjs [--out <dir>] [--only size-default,burst] [--skip rotation]
//                                [--port 9222] [--burst 30] [--sample-seconds 60] [--label <text>]
//                                [--require-scene]
//
// The device is chosen like plain adb does (ANDROID_SERIAL, or the only one connected).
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
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

import * as device from './lib/adb.mjs';
import { waitForBackdrop } from './lib/backdrop.mjs';
import { connect } from './lib/cdp.mjs';
import { attachHarness } from './lib/harness-client.mjs';
import { extensionFor, inspectImage } from './lib/image-info.mjs';
import { jpegDetails } from './lib/jpeg-details.mjs';
import { classifyFraming, loadExceptions, overflowOf } from './lib/framing.mjs';
import { compareMarks, compareWithControls, findMarks, marksInPart, mirrored, oriented, withoutExif } from './lib/landmarks.mjs';
import { boundingBox, colorVariety, cropImage, decodePng, encodePng, isColor, isNotColor } from './lib/png.mjs';
import { createReport } from './lib/report.mjs';
import { rememberRotation, restoreOnSignals } from './lib/rotation.mjs';
import { expectedForOversizeRequest, parseSizes } from './lib/still-streams.mjs';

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
const { sleep } = device;

const MAGENTA = [255, 0, 255];
const MAGENTA_CSS = 'rgb(255, 0, 255)';
const LOG_TAG = 'CameraXPreviewSession';
const BACKEND_MARKER = 'backend=camerax stage=3a';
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

mkdirSync(outDir, { recursive: true });
const report = createReport({ kind: 'android-camerax', title: `Example app — Android CameraX backend checks${label ? ` (${label})` : ''}` });
const info = device.deviceInfo();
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
async function landmarks(t, name, capture, { front = false, exifPreserving = true, id = `${name}/landmarks`, what = name, shot = lastShot, origin = { x: 0, y: 0 }, picture = 'photo' } = {}) {
  const title = `${what}: the scene's marks are at the same places in the preview on screen and in the whole ${picture} as displayed, within ${LANDMARK_TOLERANCE * 100} % of its width and height; the same ${picture} mirrored, upside down, shifted by 5 % or enlarged by 8 % is rejected`;
  if (!shot?.box || !capture?.bytes || capture.image?.format !== 'jpeg') {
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

  const encoded = await decodeJpeg(capture.bytes);
  const shown = oriented(encoded, capture.image.orientation ?? 1);
  const mirrorOfPreview = front && exifPreserving;
  const photoMarks = findMarks(mirrorOfPreview ? mirrored(shown) : shown);
  const bands = systemBands(shot);
  const options = { tolerance: LANDMARK_TOLERANCE, bands };
  const decodedAsInspected = encoded.width === capture.image.encodedWidth && encoded.height === capture.image.encodedHeight;

  // Where the rectangle the plugin laid out is on screen, against the preview that is visible
  // there. Normally the two coincide and the whole photo is compared. A rectangle that reaches
  // beyond what is visible is accepted only as a recorded exception (lib/framing.mjs).
  const laidOut = size(boundLine().R);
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
    photo: { file: `${stem}.jpg`, encoded: [encoded.width, encoded.height], exifOrientation: capture.image.orientation ?? null, displayed: [shown.width, shown.height], mirroredForComparison: mirrorOfPreview, marks: photoMarks.length },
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
  const installsBefore = countLines(/ analyzer installed on g/);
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
    analyzerInstalls: countLines(/ analyzer installed on g/) - installsBefore,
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

// ------------------------------------------------------------------ run

let exitCode = 1;
// The run switches automatic rotation off and turns the display. Both settings are put back when
// it ends, however it ends.
const rotationSettings = rememberRotation(device);
restoreOnSignals(rotationSettings.restore);
try {
  if (!device.isAppRunning(appId)) {
    device.launch(appId);
  }
  await attach();
  await harness.reset();
  // The display is turned by setting user_rotation, which the system follows only while automatic
  // rotation is off. A freshly booted emulator has it on.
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
  }

  writeFileSync(join(outDir, 'logcat.txt'), device.adbRaw(['logcat', '-d', '-v', 'time', '-s', `${LOG_TAG}:V`, 'CameraPreview:V', 'AndroidRuntime:E', 'Capacitor:E']));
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
  console.error(`android-camerax: ${error.stack ?? error}`);
  report.note(`run aborted: ${error.message ?? error}`);
  report.write(outDir, { deviceKey });
} finally {
  rotationSettings.restore();
  page?.close();
  device.removeForward(port);
}

process.exit(exitCode);
