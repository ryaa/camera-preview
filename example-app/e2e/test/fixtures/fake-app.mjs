// A stand-in for the example app behind the stand-in page (fake-page.mjs), for the tests that let
// android-camerax.mjs run whole cases without a device: it answers the harness calls a case makes -
// start, stop, capture, flip, isCameraStarted - keeps what a session would log, and tells the
// simulated adb (fake-adb.mjs) which preview rectangle a screenshot has to show.
//
// It is as much of the app as the cases about the DEVICE and about PINCHES need, and no more: there
// is no camera picture, a capture has no image, a tap is not delivered to the page. Checks that
// need those fail in such a run, and the tests using this do not read them.
//
// Two files in the folder of the simulated adb connect the two halves:
//
//   app-state.json   written here: whether a session runs, its rectangle in CSS pixels, and how
//                    many two-finger gestures the device had seen when it started (a session's
//                    zoom is its own);
//   app-log.jsonl    written here: the lines the session logged, with their time. `logcat` of the
//                    simulated adb prints them among the device's own lines, by time;
//
// and the devices' file of the simulated adb is read here: the display rotation (the page is as
// wide as the display is), how often BACK was pressed, and the zoom ratio the last scripted
// "pinch ended" line set.
import { appendFileSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

import { startFakePage } from './fake-page.mjs';

/** A touch screen as an emulator lists it: what the run needs to send a two-finger gesture. */
export const TOUCH_SCREEN = `add device 1: /dev/input/event1
  name:     "virtio_input_multi_touch_1"
    events:
      ABS (0003): ABS_MT_SLOT           : value 0, min 0, max 9, fuzz 0, flat 0, resolution 0
                ABS_MT_POSITION_X     : value 0, min 0, max 32767, fuzz 0, flat 0, resolution 0
                ABS_MT_POSITION_Y     : value 0, min 0, max 32767, fuzz 0, flat 0, resolution 0
                ABS_MT_TRACKING_ID    : value 0, min 0, max 65535, fuzz 0, flat 0, resolution 0
`;
export const SCREEN = { width: 1080, height: 1920, statusBar: 66 };

const clock = () => performance.timeOrigin + performance.now();

/**
 * @param {object} options
 * @param {string} options.dir the folder of the simulated adb (fake-adb-kit.mjs, `dir`)
 * @param {string} options.serial the device the app runs on
 * @param {{ width: number, height: number, statusBar: number }} [options.screen] as the device has it
 * @param {number} [options.dpr] device pixels per CSS pixel
 * @param {{ sizes: string, bound: string, crop: string }} [options.still] what a session logs about
 *   its still stream when it binds: the sizes on offer, the one bound, the part of it that is shown
 * @returns {Promise<object>} the page of fake-page.mjs, and `calls`: every harness call as [method, args]
 */
export async function startFakeApp({ dir, serial, screen = SCREEN, dpr = 2.75, still = { sizes: '[1280x960 1280x720 640x480]', bound: '1280x960', crop: '(0, 0)-(1280, 960)' } }) {
  const calls = [];
  let started = false;
  let generation = 0;
  let captures = 0;
  let nextId = 0;
  let pinchesAtStart = 0;
  let backAtStart = 0;
  let appLog = [];
  let lastDevice = {};

  /** The device as the simulated adb has it now. The file is rewritten by every adb command: read again when it is caught half written. */
  const device = () => {
    for (let attempt = 0; attempt < 20; attempt++) {
      try {
        lastDevice = JSON.parse(readFileSync(join(dir, 'devices.json'), 'utf8')).devices[serial] ?? lastDevice;
        break;
      } catch {
        // Half written; the next read finds it whole.
      }
    }
    return lastDevice;
  };
  const turned = () => ['1', '3'].includes(String(device().settings?.user_rotation ?? '0'));
  const pageSize = () => {
    const width = Math.round((turned() ? screen.height : screen.width) / dpr);
    const height = Math.round(((turned() ? screen.width : screen.height) - screen.statusBar) / dpr);
    return { width, height };
  };
  const logged = (text) => appendFileSync(join(dir, 'app-log.jsonl'), `${JSON.stringify({ at: clock(), text })}\n`);
  const publish = (preview = null, toBack = false) => {
    const file = join(dir, 'app-state.json');
    writeFileSync(`${file}.next`, JSON.stringify({ started, preview, toBack, dpr, pinchesAtStart }));
    renameSync(`${file}.next`, file);
  };
  publish();

  const record = (method, args, outcome, extra = {}) => ({ id: ++nextId, method, args: args ?? null, outcome, durationMs: 5, ...extra });
  const zoom = () => ((device().pinches?.sent ?? 0) > pinchesAtStart ? (device().zoom ?? '1.0') : '1.0');

  function call(method, args) {
    calls.push([method, args ?? null]);
    if (method === 'start') {
      if (started) {
        return record(method, args, 'rejected', { error: 'camera already started' });
      }
      started = true;
      generation += 1;
      pinchesAtStart = device().pinches?.sent ?? 0;
      backAtStart = device().backPresses ?? 0;
      const page = pageSize();
      const x = args?.x ?? 0;
      const y = args?.y ?? 0;
      const preview = { x, y, width: args?.width ?? page.width - x, height: args?.height ?? page.height - y - (args?.paddingBottom ?? 0) };
      publish(preview, args?.toBack === true);
      logged(`session created backend=camerax stage=3c g=${generation} position=${args?.position ?? 'rear'} toBack=${args?.toBack === true} enableZoom=${args?.enableZoom === true}`);
      logged(`bound g=${generation} configuration=PREVIEW+STILL R=${Math.round(preview.width * dpr)}x${Math.round(preview.height * dpr)} preview=1280x960 crop=(0, 0)-(1280, 960) still=${still.bound} crop=${still.crop} stillSizesOnOffer=${still.sizes} rotationDegrees=90`);
      logged(`flash bound g${generation} mode=off flashUnit=false`);
      return record(method, args, 'resolved');
    }
    if (method === 'stop') {
      if (!started) {
        return record(method, args, 'rejected', { error: 'camera already stopped' });
      }
      started = false;
      publish();
      return record(method, args, 'resolved');
    }
    if (method === 'isCameraStarted') {
      if (started && (device().backPresses ?? 0) > backAtStart) {
        // BACK was pressed since the start: the app's own handler stops the preview.
        started = false;
        publish();
        appLog.push({ kind: 'lifecycle', text: 'hardware back: stopping the preview' });
      }
      return record(method, args, 'resolved', { result: { value: started } });
    }
    if (!started) {
      return record(method, args, 'rejected', { error: 'camera is not running' });
    }
    if (method === 'capture') {
      captures += 1;
      logged(`capture ${captures} g=${generation} zoom=${zoom()} flash=off waitedForStillStreamMs=-1`);
      return record(method, args, 'resolved', { result: {} });
    }
    if (method === 'flip') {
      // Another lens: the zoom of the first is forgotten.
      generation += 1;
      pinchesAtStart = device().pinches?.sent ?? 0;
      return record(method, args, 'resolved');
    }
    return record(method, args, 'resolved', { result: {} });
  }

  function answer(expression) {
    const member = /^window\.__cameraPreviewHarness\.(\w+)\(([\s\S]*)\)$/.exec(expression);
    if (member) {
      const args = JSON.parse(`[${member[2].replace(/\bundefined\b/g, 'null')}]`);
      switch (member[1]) {
        case 'call':
          return call(args[0], args[1]);
        case 'environment':
          return { devicePixelRatio: dpr, platform: 'android' };
        case 'log':
          return appLog.slice();
        case 'clearLog':
          appLog = [];
          return null;
        case 'reset':
          if (started) {
            call('stop');
          }
          return null;
        default:
          return null;
      }
    }
    if (expression.includes('window.innerWidth')) {
      return pageSize();
    }
    if (expression.includes('samples.push')) {
      // sampleReadiness(): one sample is enough to say whether the preview is ready.
      return [{ atMs: 0, value: started, visibility: 'visible' }];
    }
    if (expression.includes('getBoundingClientRect')) {
      // An element of the page: somewhere in its upper half.
      return { x: 120, y: 300 };
    }
    return undefined;
  }

  const page = await startFakePage({ answer });
  return { ...page, calls, isStarted: () => started };
}
