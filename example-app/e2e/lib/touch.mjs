// Real touches for the gesture cases of android-camerax.mjs.
//
// A tap, a drag and BACK go through `input`, which is what the system offers. A two-finger pinch
// does not exist there. On an emulator it is sent through the emulator's console instead
// (`adb emu event send`), as the events of the virtual touch screen itself (multi-touch protocol B):
// the system reads them like fingers on the glass. Writing to the event device from the shell
// (`sendevent`) is not an alternative - SELinux refuses it, and a release image has no root.
// On a device that is not an emulator no pinch can be sent from here; the caller is told so.
//
// The functions that build a gesture are pure, so that what is sent can be checked without a device.

const EV_SYN = 0;
const EV_ABS = 3;
const SYN_REPORT = 0;
const ABS_MT_SLOT = 0x2f;
const ABS_MT_TOUCH_MAJOR = 0x30;
const ABS_MT_POSITION_X = 0x35;
const ABS_MT_POSITION_Y = 0x36;
const ABS_MT_TRACKING_ID = 0x39;
const ABS_MT_PRESSURE = 0x3a;

/**
 * Finds the touch screen in the output of `getevent -lp`.
 *
 * An emulator has one multi-touch device per possible display; the first display's is the one whose
 * name ends in `_1`. Any other device with both position axes is taken when there is only one.
 *
 * @returns {{ path: string, name: string, x: { min: number, max: number }, y: { min: number, max: number }, pressure: boolean, touchMajor: boolean } | null}
 */
export function parseTouchDevice(text) {
  const devices = [];
  let current = null;
  for (const line of String(text ?? '').split('\n')) {
    const added = /^add device \d+: (\S+)/.exec(line);
    if (added) {
      current = { path: added[1], name: '', x: null, y: null, pressure: false, touchMajor: false };
      devices.push(current);
      continue;
    }
    if (!current) {
      continue;
    }
    const name = /^\s+name:\s+"([^"]*)"/.exec(line);
    if (name) {
      current.name = name[1];
      continue;
    }
    const axis = /ABS_MT_(POSITION_X|POSITION_Y|PRESSURE|TOUCH_MAJOR)\s*: value -?\d+, min (-?\d+), max (-?\d+)/.exec(line);
    if (axis) {
      const range = { min: Number(axis[2]), max: Number(axis[3]) };
      if (axis[1] === 'POSITION_X') {
        current.x = range;
      } else if (axis[1] === 'POSITION_Y') {
        current.y = range;
      } else if (axis[1] === 'PRESSURE') {
        current.pressure = true;
      } else {
        current.touchMajor = true;
      }
    }
  }
  const screens = devices.filter((device) => device.x && device.y && device.x.max > device.x.min && device.y.max > device.y.min);
  return screens.find((device) => /multi_touch_1$/.test(device.name)) ?? (screens.length === 1 ? screens[0] : null);
}

/** A display position, in pixels of the display in its natural orientation, as the device's own value. */
export function toDeviceUnits(px, sizePx, range) {
  const value = range.min + Math.round((px * (range.max - range.min + 1)) / sizePx);
  return Math.max(range.min, Math.min(range.max, value));
}

/**
 * The events of two fingers that go down `fromSpan` apart around `center`, move in `steps` equal
 * steps until they are `toSpan` apart, and are lifted. The fingers stay on one line, which is
 * horizontal unless `vertical` is set. Each entry is [type, code, value].
 *
 * @param {{ center: { x: number, y: number }, fromSpan: number, toSpan: number, steps?: number, vertical?: boolean,
 *           display: { width: number, height: number }, device: ReturnType<typeof parseTouchDevice> }} gesture
 *           all lengths in display pixels, natural orientation
 * @returns {{ frames: number[][][], fingers: Array<{ from: { x: number, y: number }, to: { x: number, y: number } }> }}
 *           the events grouped by report: two reports for the fingers going down, one per step, two for lifting them
 */
export function pinchGesture({ center, fromSpan, toSpan, steps = 8, vertical = false, display, device }) {
  if (!device) {
    throw new Error('touch: no touch screen device');
  }
  if (!(fromSpan > 0) || !(toSpan > 0) || !(steps >= 1)) {
    throw new Error('touch: a pinch needs two positive spans and at least one step');
  }
  const at = (span, side) => ({
    x: center.x + (vertical ? 0 : (side * span) / 2),
    y: center.y + (vertical ? (side * span) / 2 : 0),
  });
  const fingers = [-1, 1].map((side) => ({ from: at(fromSpan, side), to: at(toSpan, side) }));
  for (const finger of fingers) {
    for (const point of [finger.from, finger.to]) {
      if (point.x < 0 || point.y < 0 || point.x >= display.width || point.y >= display.height) {
        throw new Error(`touch: the pinch leaves the display at ${JSON.stringify(point)}`);
      }
    }
  }
  const position = (point) => [
    [EV_ABS, ABS_MT_POSITION_X, toDeviceUnits(point.x, display.width, device.x)],
    [EV_ABS, ABS_MT_POSITION_Y, toDeviceUnits(point.y, display.height, device.y)],
  ];
  const contact = () => [...(device.touchMajor ? [[EV_ABS, ABS_MT_TOUCH_MAJOR, 8]] : []), ...(device.pressure ? [[EV_ABS, ABS_MT_PRESSURE, 512]] : [])];
  const report = [EV_SYN, SYN_REPORT, 0];
  const frames = [];
  fingers.forEach((finger, slot) => {
    frames.push([[EV_ABS, ABS_MT_SLOT, slot], [EV_ABS, ABS_MT_TRACKING_ID, slot + 1], ...position(finger.from), ...contact(), report]);
  });
  for (let step = 1; step <= steps; step++) {
    const frame = [];
    fingers.forEach((finger, slot) => {
      const point = {
        x: finger.from.x + ((finger.to.x - finger.from.x) * step) / steps,
        y: finger.from.y + ((finger.to.y - finger.from.y) * step) / steps,
      };
      frame.push([EV_ABS, ABS_MT_SLOT, slot], ...position(point));
    });
    frame.push(report);
    frames.push(frame);
  }
  fingers.forEach((_, slot) => {
    frames.push([[EV_ABS, ABS_MT_SLOT, slot], [EV_ABS, ABS_MT_TRACKING_ID, -1], report]);
  });
  return { frames, fingers };
}

/**
 * The console commands that send the frames, one command a report: the arguments of `adb`.
 */
export function consoleCommands(frames) {
  return frames.map((frame) => {
    for (const event of frame) {
      if (event.length !== 3 || !event.every(Number.isInteger)) {
        throw new Error(`touch: ${JSON.stringify(event)} is not an event of three whole numbers`);
      }
    }
    return ['emu', 'event', 'send', ...frame.map((event) => event.join(':'))];
  });
}

/**
 * The touch screen of the device `adb` talks to.
 *
 * Whether that device is an emulator is not read here. The run that creates this has established
 * it once, for the device it is pinned to, from the serial and four properties (lib/target.mjs),
 * and passes it in: `emulator` true or false. A second, weaker reading here - one property, read
 * through a call that answers a failure with the empty string - used to turn "the read failed"
 * into "not an emulator", and with that a pinch that could not be sent into a check that was
 * quietly left out. Without the fact nothing is assumed: `emulator` is then null, which is
 * "not established", and no pinch is sent.
 *
 * @param {{ adb: (args: string[]) => string, shell: (command: string) => string, tryShell: (command: string) => string, sleep: (ms: number) => Promise<void> }} device lib/adb.mjs
 * @param {{ width: number, height: number }} display in pixels, natural orientation
 * @param {{ emulator?: boolean }} [facts] what the run verified about the device
 */
export function createTouch(device, display, { emulator: verified } = {}) {
  let screen;
  const emulator = verified === true ? true : verified === false ? false : null;
  const touchScreen = () => {
    if (screen === undefined) {
      screen = parseTouchDevice(device.tryShell('getevent -lp 2>/dev/null'));
    }
    return screen;
  };
  const isEmulator = () => emulator === true;
  const whole = (value) => Math.round(value);
  return {
    /** Whether a pinch can be sent at all; a tap and a drag always can. */
    canPinch: () => isEmulator() && touchScreen() !== null,
    /** Why not, for a report. */
    whyNoPinch: () =>
      emulator === null
        ? 'whether the device is an emulator was not established: no pinch is sent to a device nobody has verified'
        : !isEmulator()
          ? 'the device is not an emulator: there is no console to send touch-screen events through'
          : touchScreen() === null
            ? 'no touch screen was found in the output of getevent -lp'
            : null,
    /**
     * The two facts behind canPinch(), kept apart: a device that is no emulator cannot be sent a
     * pinch at all, an emulator whose touch screen was not found could and the run failed to find
     * out how, and a device of which nobody has said what it is (`emulator` null) is neither
     * (lib/zoom-reading.mjs tells the three apart).
     */
    pinchSupport: () => ({ emulator, touchScreen: touchScreen() !== null }),
    describe: () => touchScreen() && { path: touchScreen().path, name: touchScreen().name, x: touchScreen().x, y: touchScreen().y },
    tap: (x, y) => device.shell(`input tap ${whole(x)} ${whole(y)}`),
    /** A finger that goes down, moves and is lifted; `durationMs` long, so that it is no fling of zero length. */
    drag: (from, to, durationMs = 300) => device.shell(`input swipe ${whole(from.x)} ${whole(from.y)} ${whole(to.x)} ${whole(to.y)} ${whole(durationMs)}`),
    /** A finger that stays down for `durationMs` without moving: a long press, not a tap. */
    press: (x, y, durationMs) => device.shell(`input swipe ${whole(x)} ${whole(y)} ${whole(x)} ${whole(y)} ${whole(durationMs)}`),
    back: () => device.shell('input keyevent 4'),
    /**
     * Two fingers; lengths in display pixels of the natural orientation. The fingers rest for a
     * moment before they move and before they are lifted. Resolves to where the fingers were.
     */
    async pinch(gesture, { pauseMs = 20, holdMs = 120 } = {}) {
      if (!isEmulator()) {
        throw new Error(emulator === null ? 'touch: whether the device is an emulator was not established; a pinch is sent to a verified emulator only' : 'touch: a pinch can only be sent to an emulator');
      }
      const built = pinchGesture({ ...gesture, display, device: touchScreen() });
      const commands = consoleCommands(built.frames);
      const send = async () => {
        for (const [index, command] of commands.entries()) {
          device.adb(command);
          await device.sleep(index === 1 || index === commands.length - 3 ? holdMs : pauseMs);
        }
      };
      // The events go through the emulator's console, which cannot carry the check of the
      // instance a pinned device makes (lib/adb.mjs). It is made once before the first event and
      // once after the last - not before each: that would stretch the gesture between two events.
      await (typeof device.timed === 'function' ? device.timed(send) : send());
      return built.fingers;
    },
  };
}
