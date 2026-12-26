// Tests of the touch gestures the CameraX runner sends (e2e/lib/touch.mjs). Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { consoleCommands, createTouch, parseTouchDevice, pinchGesture, toDeviceUnits } from '../lib/touch.mjs';

const axes = (max) => `
    events:
      ABS (0003): ABS_MT_SLOT           : value 0, min 0, max 10, fuzz 0, flat 0, resolution 0
                ABS_MT_TOUCH_MAJOR    : value 0, min 0, max 2147483647, fuzz 0, flat 0, resolution 0
                ABS_MT_POSITION_X     : value 0, min 0, max ${max}, fuzz 0, flat 0, resolution 0
                ABS_MT_POSITION_Y     : value 0, min 0, max ${max}, fuzz 0, flat 0, resolution 0
                ABS_MT_TRACKING_ID    : value 0, min 0, max 65535, fuzz 0, flat 0, resolution 0
                ABS_MT_PRESSURE       : value 0, min 0, max 1024, fuzz 0, flat 0, resolution 0
    input props:
      INPUT_PROP_DIRECT`;
const EMULATOR = `add device 1: /dev/input/event0
  name:     "gpio-keys"
  events:
    KEY (0001): KEY_VOLUMEDOWN        KEY_VOLUMEUP          KEY_POWER
add device 2: /dev/input/event10
  name:     "virtio_input_multi_touch_10"${axes(32767)}
add device 3: /dev/input/event1
  name:     "virtio_input_multi_touch_1"${axes(32767)}
add device 4: /dev/input/event11
  name:     "virtio_input_multi_touch_11"${axes(32767)}
add device 5: /dev/input/event12
  name:     "qwerty2"
`;
const SCREEN = { path: '/dev/input/event1', name: 'virtio_input_multi_touch_1', x: { min: 0, max: 32767 }, y: { min: 0, max: 32767 }, pressure: true, touchMajor: true };
const DISPLAY = { width: 1080, height: 1920 };
const X = 0x35;
const Y = 0x36;
const SLOT = 0x2f;
const TRACKING_ID = 0x39;

describe('parseTouchDevice', () => {
  it('takes the first display’s device of an emulator, not the tenth or eleventh', () => {
    assert.deepEqual(parseTouchDevice(EMULATOR), SCREEN);
  });

  it('takes the only device with both position axes when no name ends in _1', () => {
    const one = `add device 1: /dev/input/event3\n  name:     "sec_touchscreen"${axes(4095)}\nadd device 2: /dev/input/event0\n  name:     "gpio-keys"\n`;
    assert.equal(parseTouchDevice(one).path, '/dev/input/event3');
    assert.deepEqual(parseTouchDevice(one).x, { min: 0, max: 4095 });
  });

  it('does not guess between several unnamed candidates, and finds nothing in nothing', () => {
    const two = `add device 1: /dev/input/event3\n  name:     "a"${axes(4095)}\nadd device 2: /dev/input/event4\n  name:     "b"${axes(4095)}\n`;
    assert.equal(parseTouchDevice(two), null);
    assert.equal(parseTouchDevice(''), null);
    assert.equal(parseTouchDevice(undefined), null);
    assert.equal(parseTouchDevice('add device 1: /dev/input/event0\n  name:     "gpio-keys"\n'), null);
  });
});

describe('toDeviceUnits', () => {
  it('maps the display onto the whole range and never leaves it', () => {
    const range = { min: 0, max: 32767 };
    assert.equal(toDeviceUnits(0, 1080, range), 0);
    assert.equal(toDeviceUnits(540, 1080, range), 16384);
    assert.equal(toDeviceUnits(1080, 1080, range), 32767);
    assert.equal(toDeviceUnits(-5, 1080, range), 0);
    assert.equal(toDeviceUnits(270, 1080, { min: 100, max: 1179 }), 370);
  });
});

describe('pinchGesture', () => {
  const pinch = (overrides = {}) => pinchGesture({ center: { x: 540, y: 960 }, fromSpan: 200, toSpan: 400, steps: 4, display: DISPLAY, device: SCREEN, ...overrides });
  const values = (frame, code) => frame.filter((event) => event[0] === 3 && event[1] === code).map((event) => event[2]);

  it('puts two fingers down, moves both in every step and lifts both', () => {
    const { frames, fingers } = pinch();

    assert.equal(frames.length, 2 + 4 + 2);
    assert.deepEqual(fingers, [
      { from: { x: 440, y: 960 }, to: { x: 340, y: 960 } },
      { from: { x: 640, y: 960 }, to: { x: 740, y: 960 } },
    ]);
    // Down: one finger per report, each in its own slot with its own tracking id.
    assert.deepEqual(values(frames[0], SLOT), [0]);
    assert.deepEqual(values(frames[0], TRACKING_ID), [1]);
    assert.deepEqual(values(frames[1], SLOT), [1]);
    assert.deepEqual(values(frames[1], TRACKING_ID), [2]);
    // Every report ends with SYN_REPORT and nothing follows it.
    for (const frame of frames) {
      assert.deepEqual(frame.at(-1), [0, 0, 0]);
      assert.equal(frame.filter((event) => event[0] === 0).length, 1);
    }
    // Moves: both slots in one report.
    for (const frame of frames.slice(2, 6)) {
      assert.deepEqual(values(frame, SLOT), [0, 1]);
      assert.equal(values(frame, X).length, 2);
      assert.equal(values(frame, TRACKING_ID).length, 0);
    }
    // Up: the tracking id is withdrawn, slot by slot.
    assert.deepEqual(frames.at(-2), [[3, SLOT, 0], [3, TRACKING_ID, -1], [0, 0, 0]]);
    assert.deepEqual(frames.at(-1), [[3, SLOT, 1], [3, TRACKING_ID, -1], [0, 0, 0]]);
  });

  it('ends exactly at the wanted span and grows by equal steps', () => {
    const { frames } = pinch();
    const spans = frames.slice(2, 6).map((frame) => {
      const [left, right] = values(frame, X);
      return right - left;
    });
    const unit = 32768 / 1080;
    assert.deepEqual(
      spans.map((span) => Math.round(span / unit)),
      [250, 300, 350, 400],
    );
    // The line does not move: both fingers keep the centre's row.
    for (const frame of frames.slice(0, 6)) {
      for (const y of values(frame, Y)) {
        assert.equal(y, toDeviceUnits(960, 1920, SCREEN.y));
      }
    }
  });

  it('pinches inwards and along the other axis as asked', () => {
    const { fingers, frames } = pinch({ fromSpan: 600, toSpan: 300, vertical: true });
    assert.deepEqual(fingers[0], { from: { x: 540, y: 660 }, to: { x: 540, y: 810 } });
    assert.deepEqual(fingers[1], { from: { x: 540, y: 1260 }, to: { x: 540, y: 1110 } });
    const [top, bottom] = values(frames[5], Y);
    assert.equal(Math.round((bottom - top) / (32768 / 1920)), 300);
  });

  it('leaves out the contact values a device does not have', () => {
    const plain = pinch({ device: { ...SCREEN, pressure: false, touchMajor: false } });
    assert.equal(plain.frames[0].length, 5);
    assert.equal(pinch().frames[0].length, 7);
  });

  it('refuses a gesture that leaves the display, has no span or has no device', () => {
    assert.throws(() => pinch({ center: { x: 100, y: 960 }, toSpan: 400 }), /leaves the display/);
    assert.throws(() => pinch({ center: { x: 540, y: 1900 }, vertical: true }), /leaves the display/);
    assert.throws(() => pinch({ fromSpan: 0 }), /two positive spans/);
    assert.throws(() => pinch({ steps: 0 }), /at least one step/);
    assert.throws(() => pinch({ device: null }), /no touch screen device/);
  });
});

describe('consoleCommands', () => {
  it('sends one console command a report, each event as type:code:value', () => {
    const commands = consoleCommands([
      [[3, SLOT, 0], [3, TRACKING_ID, 1], [3, X, 5], [0, 0, 0]],
      [[3, SLOT, 0], [3, TRACKING_ID, -1], [0, 0, 0]],
    ]);
    assert.deepEqual(commands, [
      ['emu', 'event', 'send', '3:47:0', '3:57:1', '3:53:5', '0:0:0'],
      ['emu', 'event', 'send', '3:47:0', '3:57:-1', '0:0:0'],
    ]);
  });

  it('sends whole numbers and nothing else', () => {
    assert.throws(() => consoleCommands([[[3, X, 5.5]]]), /three whole numbers/);
    assert.throws(() => consoleCommands([[[3, X, '5; kill']]]), /three whole numbers/);
    assert.throws(() => consoleCommands([[[3, X]]]), /three whole numbers/);
  });
});

describe('createTouch', () => {
  /**
   * @param {string} getevent what `getevent -lp` prints
   * @param {{ qemu?: string }} [answers] what a `getprop` prints: "1" on an emulator, an empty
   *   line on a phone, and nothing at all ('') when the read itself failed
   */
  function fakeDevice(getevent, { qemu = '1\n' } = {}) {
    const commands = [];
    const sleeps = [];
    return {
      commands,
      sleeps,
      adb(args) {
        commands.push(`adb ${args.join(' ')}`);
        return 'OK';
      },
      shell(command) {
        commands.push(command);
        return '';
      },
      tryShell(command) {
        commands.push(command);
        if (command.startsWith('getevent')) {
          return getevent;
        }
        return command.startsWith('getprop') ? qemu : '';
      },
      sleep(ms) {
        sleeps.push(ms);
        return Promise.resolve();
      },
    };
  }

  it('sends a tap, a drag, a long press and BACK through input, in whole pixels', () => {
    const device = fakeDevice(EMULATOR);
    const touch = createTouch(device, DISPLAY, { emulator: true });

    touch.tap(100.4, 200.6);
    touch.drag({ x: 10, y: 20 }, { x: 10, y: 400.2 }, 250);
    touch.press(50, 60, 900);
    touch.back();

    assert.deepEqual(device.commands, ['input tap 100 201', 'input swipe 10 20 10 400 250', 'input swipe 50 60 50 60 900', 'input keyevent 4']);
  });

  it('sends a pinch through the emulator console, resting before the move and before the lift', async () => {
    const device = fakeDevice(EMULATOR);
    const touch = createTouch(device, DISPLAY, { emulator: true });

    assert.equal(touch.canPinch(), true);
    assert.equal(touch.whyNoPinch(), null);
    assert.deepEqual(touch.pinchSupport(), { emulator: true, touchScreen: true });
    const fingers = await touch.pinch({ center: { x: 540, y: 960 }, fromSpan: 200, toSpan: 400, steps: 2 });
    await touch.pinch({ center: { x: 540, y: 960 }, fromSpan: 400, toSpan: 200, steps: 2 });

    assert.equal(device.commands.filter((command) => command.startsWith('getevent')).length, 1);
    const sent = device.commands.filter((command) => command.startsWith('adb emu event send '));
    // Two fingers down, two steps, two fingers up - twice.
    assert.equal(sent.length, 12);
    assert.match(sent[0], /^adb emu event send 3:47:0 3:57:1 3:53:\d+ 3:54:\d+ 3:48:8 3:58:512 0:0:0$/);
    assert.equal(sent[5], 'adb emu event send 3:47:1 3:57:-1 0:0:0');
    assert.deepEqual(device.sleeps.slice(0, 6), [20, 120, 20, 120, 20, 20]);
    assert.equal(fingers.length, 2);
    assert.deepEqual(touch.describe(), { path: '/dev/input/event1', name: 'virtio_input_multi_touch_1', x: SCREEN.x, y: SCREEN.y });
  });

  it('says that it cannot pinch without a recognisable touch screen, and sends nothing', async () => {
    const device = fakeDevice('');
    const touch = createTouch(device, DISPLAY, { emulator: true });

    assert.equal(touch.canPinch(), false);
    assert.match(touch.whyNoPinch(), /no touch screen was found/);
    // An emulator that could take a pinch, and no way found to send it: not the same as a phone.
    assert.deepEqual(touch.pinchSupport(), { emulator: true, touchScreen: false });
    assert.equal(touch.describe(), null);
    await assert.rejects(() => touch.pinch({ center: { x: 540, y: 960 }, fromSpan: 200, toSpan: 400 }), /no touch screen device/);
    assert.equal(device.commands.filter((command) => command.startsWith('adb ')).length, 0);
  });

  it('never sends console commands to a device that is not an emulator', async () => {
    const device = fakeDevice(EMULATOR, { qemu: '\n' });
    const touch = createTouch(device, DISPLAY, { emulator: false });

    assert.equal(touch.canPinch(), false);
    assert.match(touch.whyNoPinch(), /not an emulator/);
    assert.deepEqual(touch.pinchSupport(), { emulator: false, touchScreen: true });
    await assert.rejects(() => touch.pinch({ center: { x: 540, y: 960 }, fromSpan: 200, toSpan: 400 }), /only be sent to an emulator/);
    assert.equal(device.commands.filter((command) => command.startsWith('adb ')).length, 0);
    // A tap still works there.
    touch.tap(1, 2);
    assert.equal(device.commands.at(-1), 'input tap 1 2');
  });

  it('takes what the run verified about its device: a property read that fails does not make an emulator a phone', async () => {
    // An emulator with a touch screen that can be found, on which every `getprop` answers nothing
    // at all - adb failed for a moment. What the device is was established before, by the run.
    const device = fakeDevice(EMULATOR, { qemu: '' });
    const touch = createTouch(device, DISPLAY, { emulator: true });

    assert.deepEqual(touch.pinchSupport(), { emulator: true, touchScreen: true });
    assert.equal(touch.canPinch(), true);
    assert.equal(touch.whyNoPinch(), null);
    await touch.pinch({ center: { x: 540, y: 960 }, fromSpan: 200, toSpan: 400, steps: 2 });

    assert.equal(device.commands.filter((command) => command.startsWith('adb emu event send ')).length, 6);
    // The device is not asked a second time what it is.
    assert.deepEqual(device.commands.filter((command) => command.startsWith('getprop')), []);
  });

  it('assumes nothing without that fact: a device nobody verified is neither an emulator nor a phone, and is sent no pinch', async () => {
    for (const qemu of ['1\n', '\n', '']) {
      const device = fakeDevice(EMULATOR, { qemu });
      const touch = createTouch(device, DISPLAY);

      // Not `false`: that would say that the device is a phone, and would leave a check out.
      assert.deepEqual(touch.pinchSupport(), { emulator: null, touchScreen: true }, JSON.stringify(qemu));
      assert.equal(touch.canPinch(), false);
      assert.match(touch.whyNoPinch(), /whether the device is an emulator was not established/);
      await assert.rejects(() => touch.pinch({ center: { x: 540, y: 960 }, fromSpan: 200, toSpan: 400 }), /was not established; a pinch is sent to a verified emulator only/);
      assert.equal(device.commands.filter((command) => command.startsWith('adb ')).length, 0);
      assert.deepEqual(device.commands.filter((command) => command.startsWith('getprop')), []);
    }
  });

  it('keeps a device the run established not to be an emulator at that, whatever one of its properties says', async () => {
    const device = fakeDevice(EMULATOR, { qemu: '1\n' });
    const touch = createTouch(device, DISPLAY, { emulator: false });

    assert.deepEqual(touch.pinchSupport(), { emulator: false, touchScreen: true });
    assert.equal(touch.canPinch(), false);
    await assert.rejects(() => touch.pinch({ center: { x: 540, y: 960 }, fromSpan: 200, toSpan: 400 }), /only be sent to an emulator/);
    assert.equal(device.commands.filter((command) => command.startsWith('adb ')).length, 0);
  });
});
