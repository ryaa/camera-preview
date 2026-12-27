// What the recording checks read from a file and from the device: the tracks of an MP4
// (lib/image-info.mjs describeMp4), whether a decoded frame is a picture (lib/video-playback.mjs)
// and the app's microphone permission (lib/microphone.mjs).
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { describeMp4, inspectMp4 } from '../lib/image-info.mjs';
import { RECORD_AUDIO, WHY_AN_ANSWER_MAY_STAY, WHY_AN_ANSWER_STAYS, WHY_THE_FIRST_ANSWER_WOULD_BE_LOST, describeMicrophone, manageMicrophone, parseMicrophone } from '../lib/microphone.mjs';
import { frameContent } from '../lib/video-playback.mjs';
import { createCleanup } from '../lib/cleanup.mjs';

// ------------------------------------------------------------------ a small MP4, built box by box

const u16 = (value) => {
  const buffer = Buffer.alloc(2);
  buffer.writeUInt16BE(value);
  return buffer;
};
const u32 = (value) => {
  const buffer = Buffer.alloc(4);
  buffer.writeUInt32BE(value >>> 0);
  return buffer;
};
const i32 = (value) => {
  const buffer = Buffer.alloc(4);
  buffer.writeInt32BE(value);
  return buffer;
};
const box = (type, ...parts) => {
  const body = Buffer.concat(parts);
  return Buffer.concat([u32(body.length + 8), Buffer.from(type, 'latin1'), body]);
};
const zeros = (count) => Buffer.alloc(count);
const ONE = 0x10000;
const MATRICES = {
  0: [ONE, 0, 0, ONE],
  90: [0, ONE, -ONE, 0],
  180: [-ONE, 0, 0, -ONE],
  270: [0, -ONE, ONE, 0],
};

function tkhd({ rotation = 0, width, height, matrix = MATRICES[rotation] }) {
  const [a, b, c, d] = matrix;
  return box(
    'tkhd',
    u32(0), // version 0, flags
    zeros(8), // creation, modification
    u32(1), // track id
    zeros(4),
    u32(0), // duration
    zeros(8),
    zeros(8), // layer, alternate group, volume, reserved
    i32(a),
    i32(b),
    i32(0),
    i32(c),
    i32(d),
    i32(0),
    i32(0),
    i32(0),
    i32(0x40000000),
    u32(width * 65536),
    u32(height * 65536),
  );
}

const mdhd = (timescale, duration) => box('mdhd', u32(0), zeros(8), u32(timescale), u32(duration), zeros(4));
const hdlr = (kind) => box('hdlr', u32(0), zeros(4), Buffer.from(kind, 'latin1'), zeros(12), Buffer.from('\0'));
const stsz = (samples) => box('stsz', u32(0), u32(0), u32(samples));
const videoEntry = (codec, width, height) => box(codec, zeros(6), u16(1), zeros(16), u16(width), u16(height), zeros(50));
const audioEntry = (codec, channels, rate) => box(codec, zeros(6), u16(1), zeros(8), u16(channels), u16(16), zeros(4), u16(rate), u16(0));
const stsd = (entry) => box('stsd', u32(0), u32(1), entry);
const trak = (header, kind, timescale, duration, entry, samples) =>
  box('trak', header, box('mdia', mdhd(timescale, duration), hdlr(kind), box('minf', box('stbl', stsd(entry), stsz(samples)))));
const mvhd = (timescale, duration) => box('mvhd', u32(0), zeros(8), u32(timescale), u32(duration), zeros(80));

function recording({ rotation = 0, width = 720, height = 1280, audio = true, mediaBytes = 4096, matrix } = {}) {
  const tracks = [trak(tkhd({ rotation, width, height, matrix }), 'vide', 90000, 135000, videoEntry('avc1', width, height), 45)];
  if (audio) {
    tracks.push(trak(tkhd({ width: 0, height: 0 }), 'soun', 48000, 72000, audioEntry('mp4a', 1, 48000), 70));
  }
  return Buffer.concat([box('ftyp', Buffer.from('mp42'), u32(0), Buffer.from('isommp42')), box('moov', mvhd(1000, 1500), ...tracks), box('mdat', zeros(mediaBytes))]);
}

describe('describeMp4: what a recording claims to be, track by track', () => {
  it('reads the video and the audio track: codec, coded size, samples, durations and the media bytes', () => {
    const info = describeMp4(recording());
    assert.equal(info.isMp4, true);
    assert.equal(info.durationSeconds, 1.5);
    assert.equal(info.mediaBytes, 4096);
    assert.deepEqual(info.video, [{ codec: 'avc1', width: 720, height: 1280, rotation: 0, displayWidth: 720, displayHeight: 1280, samples: 45, durationSeconds: 1.5 }]);
    assert.deepEqual(info.audio, [{ codec: 'mp4a', channels: 1, sampleRate: 48000, samples: 70, durationSeconds: 1.5 }]);
    assert.deepEqual(info.other, []);
  });

  it('a silent recording has no audio entry, and the older inspection agrees on the tracks', () => {
    const bytes = recording({ audio: false });
    assert.deepEqual(describeMp4(bytes).audio, []);
    assert.equal(describeMp4(bytes).video.length, 1);
    assert.deepEqual(inspectMp4(bytes).tracks, ['vide']);
    assert.deepEqual(inspectMp4(recording()).tracks, ['vide', 'soun']);
    assert.equal(inspectMp4(bytes).durationSeconds, 1.5);
  });

  it('reads the quarter turn a player has to apply, and the size the video is played at', () => {
    for (const rotation of [0, 90, 180, 270]) {
      const [video] = describeMp4(recording({ rotation, width: 1280, height: 720 })).video;
      assert.equal(video.rotation, rotation);
      const turned = rotation === 90 || rotation === 270;
      assert.deepEqual([video.displayWidth, video.displayHeight], turned ? [720, 1280] : [1280, 720], `rotation ${rotation}`);
    }
  });

  it('a matrix that is no quarter turn is not guessed at', () => {
    const [video] = describeMp4(recording({ matrix: [ONE, ONE, 0, ONE] })).video;
    assert.equal(video.rotation, null);
    assert.deepEqual([video.displayWidth, video.displayHeight], [720, 1280]);
  });

  it('a file that is cut off, empty or no MP4 gives no tracks and does not throw', () => {
    const whole = recording();
    assert.deepEqual(describeMp4(Buffer.alloc(0)), { isMp4: false, durationSeconds: null, mediaBytes: 0, video: [], audio: [], other: [] });
    assert.equal(describeMp4(Buffer.from('not a video at all, just text')).isMp4, false);
    // The moov box promises more bytes than the file has: nothing of it is read.
    const cut = describeMp4(whole.subarray(0, 120));
    assert.equal(cut.isMp4, true);
    assert.deepEqual(cut.video, []);
    assert.equal(cut.mediaBytes, 0);
    // An ftyp and an empty mdat: the file of a recording that never got a frame.
    const empty = describeMp4(Buffer.concat([box('ftyp', Buffer.from('mp42'), u32(0)), box('mdat')]));
    assert.deepEqual([empty.isMp4, empty.mediaBytes, empty.video.length], [true, 0, 0]);
  });
});

describe('frameContent: a decoded frame is a picture, or one colour', () => {
  const image = (at) => ({ width: 96, height: 160, at });

  it('a frame of one colour is no picture', () => {
    for (const colour of [[0, 0, 0], [0, 135, 0], [128, 128, 128]]) {
      const content = frameContent(image(() => colour));
      assert.equal(content.isPicture, false);
      assert.equal(content.distinct, 1);
      assert.deepEqual(content.mean, colour);
    }
  });

  it('a frame with a scene is a picture', () => {
    const content = frameContent(image((x, y) => [(x * 5) % 256, (y * 3) % 256, ((x + y) * 2) % 256]));
    assert.equal(content.isPicture, true);
    assert.ok(content.distinct >= 8);
  });
});

describe('the microphone permission of the app (lib/microphone.mjs)', () => {
  const dump = ({ declared = true, granted = false, flags = 'USER_SENSITIVE_WHEN_GRANTED|USER_SENSITIVE_WHEN_DENIED' } = {}) =>
    [
      'Packages:',
      '  Package [the.app] (1a2b3c):',
      '    requested permissions:',
      '      android.permission.CAMERA',
      ...(declared ? [`      ${RECORD_AUDIO}`] : []),
      '    install permissions:',
      '      android.permission.INTERNET: granted=true',
      '    User 0: ceDataInode=1 installed=true',
      '      runtime permissions:',
      '        android.permission.CAMERA: granted=true, flags=[ USER_SENSITIVE_WHEN_GRANTED|USER_SENSITIVE_WHEN_DENIED]',
      ...(declared ? [`        ${RECORD_AUDIO}: granted=${granted}, flags=[ ${flags}]`] : []),
    ].join('\n');

  it('reads declared, granted and the flags', () => {
    assert.deepEqual(parseMicrophone(dump()), { readable: true, declared: true, granted: false, flags: ['USER_SENSITIVE_WHEN_DENIED', 'USER_SENSITIVE_WHEN_GRANTED'] });
    assert.equal(parseMicrophone(dump({ granted: true })).granted, true);
    assert.deepEqual(parseMicrophone(dump({ declared: false })), { readable: true, declared: false, granted: null, flags: [] });
    assert.equal(describeMicrophone(parseMicrophone(dump({ granted: true, flags: 'USER_SET|USER_SENSITIVE_WHEN_GRANTED' }))), 'granted (USER_SET)');
  });

  it('an answer that is no package dump is unreadable, not "not declared"', () => {
    for (const text of ['', 'error: device offline', 'Unable to find package: the.app']) {
      assert.equal(parseMicrophone(text).readable, false, text);
    }
  });

  /** A device that keeps the permission as `pm` leaves it, and counts what it was told. */
  function simulated({ granted = false, userSet = false, userFixed = false, otherFlags = [], declared = true, emulator = true, deaf = false, clearsFlags = true, setsFlags = clearsFlags, helpExit = 0, helpText = null } = {}) {
    const state = { granted, userSet, userFixed, declared, commands: [] };
    // As the images print it: the newer ones list the two flag commands, the API 32 one lists neither.
    const help =
      helpText ??
      ['  grant [--user USER_ID] PACKAGE PERMISSION', '  revoke [--user USER_ID] PACKAGE PERMISSION', ...(setsFlags ? ['  set-permission-flags [--user USER_ID] PACKAGE PERMISSION [FLAGS..]'] : []), ...(clearsFlags ? ['  clear-permission-flags [--user USER_ID] PACKAGE PERMISSION [FLAGS..]'] : []), '  reset-permissions'].join('\n');
    const device = {
      tryShell(command) {
        state.commands.push(command);
        if (/^getprop ro\.kernel\.qemu$/.test(command)) return emulator ? '1' : '';
        if (/^getprop ro\.boot\.qemu$/.test(command)) return emulator ? '1' : '';
        if (/^getprop ro\.hardware$/.test(command)) return emulator ? 'ranchu' : 'qcom';
        if (/^getprop ro\.build\.characteristics$/.test(command)) return emulator ? 'emulator' : 'default';
        if (/^getprop /.test(command)) return emulator ? 'sdk_gphone64_arm64' : 'a phone';
        if (/^dumpsys package /.test(command)) {
          return deaf ? '' : dump({ declared: state.declared, granted: state.granted, flags: [...(state.userSet ? ['USER_SET'] : []), ...(state.userFixed ? ['USER_FIXED'] : []), ...otherFlags, 'USER_SENSITIVE_WHEN_GRANTED'].join('|') });
        }
        if (/^pm help\b/.test(command)) {
          // tryShell() gives nothing for a command that exits non-zero - and `pm help` does, on the
          // API 32 and 34 images, after it has printed its list - unless the command takes care of it.
          return helpExit === 0 || /\|\| true$/.test(command) ? help : '';
        }
        if (/^pm grant /.test(command)) state.granted = true;
        if (/^pm revoke /.test(command)) state.granted = false;
        const flags = /^pm (set|clear)-permission-flags the\.app android\.permission\.RECORD_AUDIO (.+)$/.exec(command);
        if (flags) {
          if (!(flags[1] === 'set' ? setsFlags : clearsFlags)) return `Unknown command: ${flags[1]}-permission-flags`;
          for (const flag of flags[2].split(' ')) {
            state[{ 'user-set': 'userSet', 'user-fixed': 'userFixed' }[flag]] = flags[1] === 'set';
          }
        }
        return '';
      },
    };
    return { device, state };
  }
  const quiet = () => createCleanup({ processLike: { on() {}, off() {}, exit() {} }, log() {} });
  const asked = (state) => state.commands.filter((command) => /^pm help\b/.test(command));
  const writes = (state) => state.commands.filter((command) => /^pm /.test(command) && !/^pm help\b/.test(command));

  it('grants, and puts back "not granted" at the end of the run', () => {
    const { device, state } = simulated({ granted: false });
    const cleanup = quiet();
    const microphone = manageMicrophone({ device, serial: 'emulator-5554', appId: 'the.app', cleanup });
    assert.equal(microphone.usable, true);
    assert.equal(microphone.grant().granted, true);
    assert.deepEqual(cleanup.pending(), ['microphone permission of the.app']);
    const [result] = cleanup.runAll();
    assert.equal(result.ok, true);
    assert.deepEqual([state.granted, state.userSet], [false, false]);
    assert.deepEqual(result.detail, { before: 'not granted', after: 'not granted' });
  });

  /** Granted or not, and what is remembered of a person's answers: all of it, as the device has it. */
  const held = (state) => ({ granted: state.granted, userSet: state.userSet, userFixed: state.userFixed });
  const manage = (device, cleanup) => manageMicrophone({ device, serial: 'emulator-5554', appId: 'the.app', cleanup });

  it('an ordinary withdrawal takes the grant and nothing else, and every state it can start from is put back exactly, on every image', () => {
    for (const clearsFlags of [true, false]) {
      for (const [granted, userSet, userFixed] of [
        [true, false, false],
        [true, true, false],
        [true, true, true],
        [true, false, true],
        [false, true, false],
        [false, true, true],
        [false, false, false],
      ]) {
        const { device, state } = simulated({ granted, userSet, userFixed, clearsFlags });
        const before = held(state);
        const cleanup = quiet();
        const microphone = manage(device, cleanup);
        assert.equal(microphone.revoke().granted, false);
        assert.deepEqual(held(state), { ...before, granted: false }, 'what is remembered stays');
        microphone.grant();
        assert.deepEqual(held(state), { ...before, granted: true });
        microphone.revoke();
        // The run is cut off here: nothing was answered.
        const [result] = cleanup.runAll('SIGINT');
        assert.equal(result.ok, true, `${JSON.stringify(before)}: ${result.error}`);
        assert.deepEqual(held(state), before);
        assert.equal(writes(state).some((command) => /permission-flags/.test(command)), false, 'no flag is touched for it');
      }
    }
  });

  it('withdrawn for the dialog, the remembered answers are cleared, and put back exactly: after an answer, a second denial, or a run cut off before either', () => {
    const answers = {
      'cut off before an answer': () => {},
      'denied once': (state) => Object.assign(state, { userSet: true }),
      'denied twice': (state) => Object.assign(state, { userSet: true, userFixed: true }),
      granted: (state) => Object.assign(state, { granted: true, userSet: true }),
    };
    for (const [granted, userSet, userFixed] of [
      [true, true, false],
      [true, true, true],
      [false, true, true],
      [false, true, false],
      [true, false, false],
      [false, false, false],
    ]) {
      for (const [answer, give] of Object.entries(answers)) {
        const { device, state } = simulated({ granted, userSet, userFixed });
        const before = held(state);
        const cleanup = quiet();
        const microphone = manage(device, cleanup);
        assert.equal(microphone.answerCanBeTakenBack, true);
        microphone.revokeForDialog();
        assert.deepEqual(held(state), { granted: false, userSet: false, userFixed: false }, 'the system shows its dialog');
        give(state);
        const [result] = cleanup.runAll('SIGTERM');
        assert.equal(result.ok, true, `${JSON.stringify(before)}, ${answer}: ${result.error}`);
        assert.deepEqual(held(state), before, answer);
      }
    }
  });

  it('is refused for the dialog, before anything is changed and with the reason, where the image cannot put back what it would lose', () => {
    for (const [options, reason] of [
      // An image that clears but does not set: an answer that is there already could not be brought back.
      [{ granted: true, userSet: true, setsFlags: false }, WHY_THE_FIRST_ANSWER_WOULD_BE_LOST],
      [{ granted: false, userSet: true, userFixed: true, setsFlags: false }, WHY_THE_FIRST_ANSWER_WOULD_BE_LOST],
      [{ granted: true, userSet: true, clearsFlags: false }, WHY_AN_ANSWER_STAYS],
      [{ granted: false, clearsFlags: false }, WHY_AN_ANSWER_STAYS],
      [{ granted: true, helpText: '' }, WHY_AN_ANSWER_MAY_STAY],
    ]) {
      const { device, state } = simulated(options);
      const before = held(state);
      const cleanup = quiet();
      const microphone = manage(device, cleanup);
      assert.equal(microphone.usable, true);
      assert.equal(microphone.answerCanBeTakenBack, false);
      assert.equal(microphone.whyAnAnswerStays, reason);
      assert.throws(() => microphone.revokeForDialog(), (error) => error.message.includes('is not changed') && error.message.includes(reason));
      assert.deepEqual(writes(state), []);
      assert.deepEqual(held(state), before);
      assert.deepEqual(cleanup.pending(), [], 'there is nothing to put back');
      // The ordinary withdrawal is no less possible for it.
      microphone.revoke();
      assert.equal(cleanup.runAll()[0].ok, true);
      assert.deepEqual(held(state), before);
    }
    // Without an answer to lose, an image that clears is enough.
    const { device } = simulated({ granted: true, setsFlags: false });
    assert.equal(manage(device, quiet()).answerCanBeTakenBack, true);
  });

  it('a permission that carries something else than an answer - a grant for one time, a policy - is not touched at all', () => {
    for (const flag of ['ONE_TIME', 'POLICY_FIXED', 'SYSTEM_FIXED', 'REVOKED_COMPAT', 'REVIEW_REQUIRED', 'AUTO_REVOKED']) {
      const { device, state } = simulated({ granted: true, userSet: true, otherFlags: [flag] });
      const cleanup = quiet();
      const microphone = manage(device, cleanup);
      assert.equal(microphone.usable, false);
      assert.match(microphone.reason, new RegExp(`carries ${flag}, which could not be put back`));
      microphone.grant();
      microphone.revoke();
      assert.throws(() => microphone.revokeForDialog(), /is not changed/);
      assert.deepEqual(writes(state), []);
      assert.deepEqual(cleanup.pending(), []);
    }
  });

  it('every command that changes something asks first whether this is still the device of the run, also when it is put back', () => {
    const { device, state } = simulated({ granted: true, userSet: true, userFixed: true });
    const cleanup = quiet();
    let asks = 0;
    let gone = false;
    device.assertStillTarget = () => {
      asks++;
      if (gone) {
        throw new Error('another instance answers as emulator-5554');
      }
    };
    const microphone = manage(device, cleanup);
    microphone.revokeForDialog();
    assert.equal(asks, writes(state).length);
    assert.equal(asks, 2);
    gone = true;
    const told = writes(state).length;
    const [result] = cleanup.runAll();
    assert.equal(result.ok, false);
    assert.match(result.error, /was not put back \(it was granted \(USER_FIXED\|USER_SET\) before the run changed it\): another instance answers/);
    assert.equal(writes(state).length, told, 'nothing is written to another instance');
  });

  it('withdraws for the dialog and clears what an earlier answer left; a permission granted before the run is granted again after it', () => {
    const { device, state } = simulated({ granted: true, userSet: true });
    const cleanup = quiet();
    const microphone = manageMicrophone({ device, serial: 'emulator-5554', appId: 'the.app', cleanup });
    const revoked = microphone.revokeForDialog();
    assert.deepEqual([revoked.granted, revoked.flags.includes('USER_SET')], [false, false]);
    // The dialog is answered "allow": the system grants and remembers that a person chose.
    state.granted = true;
    state.userSet = true;
    assert.equal(cleanup.runAll()[0].ok, true);
    assert.deepEqual([state.granted, state.userSet], [true, true]);
  });

  it('what a dialog left on a permission that had no answer before is cleared when it is put back', () => {
    const { device, state } = simulated({ granted: false, userSet: false });
    const cleanup = quiet();
    const microphone = manageMicrophone({ device, serial: 'emulator-5554', appId: 'the.app', cleanup });
    microphone.revokeForDialog();
    state.granted = true;
    state.userSet = true;
    const [result] = cleanup.runAll();
    assert.equal(result.ok, true);
    assert.deepEqual([state.granted, state.userSet], [false, false]);
  });

  it('says whether the image can take a dialog answer back, asking the image once and only when that matters', () => {
    for (const clearsFlags of [true, false]) {
      const { device, state } = simulated({ clearsFlags });
      const microphone = manageMicrophone({ device, serial: 'emulator-5554', appId: 'the.app', cleanup: quiet() });
      assert.deepEqual(asked(state), [], 'nothing is asked before it matters');
      assert.equal(microphone.answerCanBeTakenBack, clearsFlags);
      assert.equal(microphone.answerCanBeTakenBack, clearsFlags);
      assert.equal(microphone.whyAnAnswerStays, clearsFlags ? null : WHY_AN_ANSWER_STAYS);
      microphone.revoke();
      assert.equal(asked(state).length, 1, 'asked once');
    }
    assert.match(WHY_AN_ANSWER_STAYS, /no "pm clear-permission-flags"/);
  });

  it('reads what pm can do from the list it prints, also where pm help exits non-zero after printing it (the API 32 and 34 images)', () => {
    for (const clearsFlags of [true, false]) {
      const { device } = simulated({ clearsFlags, helpExit: 255 });
      const microphone = manageMicrophone({ device, serial: 'emulator-5554', appId: 'the.app', cleanup: quiet() });
      assert.equal(microphone.answerCanBeTakenBack, clearsFlags, `an image ${clearsFlags ? 'with' : 'without'} the command`);
    }
  });

  it('an image whose pm prints no command list is not taken to have the command, and the reason says that it is not known', () => {
    for (const helpText of ['', 'error: closed', '/system/bin/sh: pm: inaccessible or not found']) {
      const { device, state } = simulated({ helpText });
      const microphone = manageMicrophone({ device, serial: 'emulator-5554', appId: 'the.app', cleanup: quiet() });
      assert.equal(microphone.answerCanBeTakenBack, false, helpText);
      assert.equal(microphone.whyAnAnswerStays, WHY_AN_ANSWER_MAY_STAY);
      microphone.revoke();
      assert.equal(writes(state).some((command) => /clear-permission-flags/.test(command)), false);
    }
  });

  it('on an image without the flag command nothing is sent that it does not know, and pm grant and pm revoke are put back as everywhere', () => {
    const { device, state } = simulated({ granted: false, clearsFlags: false });
    const cleanup = quiet();
    const microphone = manageMicrophone({ device, serial: 'emulator-5554', appId: 'the.app', cleanup });
    assert.equal(microphone.revoke().granted, false);
    assert.equal(microphone.grant().granted, true);
    const [result] = cleanup.runAll();
    assert.equal(result.ok, true);
    assert.deepEqual(result.detail, { before: 'not granted', after: 'not granted' });
    assert.deepEqual(
      writes(state).map((command) => command.split(' ').slice(0, 2).join(' ')),
      ['pm revoke', 'pm grant', 'pm revoke'],
    );
  });

  it('on such an image an answered dialog cannot be put back: the clean-up fails and says what is left (why the dialog case is not run there)', () => {
    const { device, state } = simulated({ granted: false, clearsFlags: false });
    const cleanup = quiet();
    const microphone = manageMicrophone({ device, serial: 'emulator-5554', appId: 'the.app', cleanup });
    microphone.revoke();
    // What "While using the app" in the dialog does: granted, and marked as a person's choice.
    state.granted = true;
    state.userSet = true;
    const [result] = cleanup.runAll();
    assert.equal(result.ok, false);
    assert.match(result.error, /is not granted \(USER_SET\) after the run; it was not granted before the run changed it/);
    assert.deepEqual([state.granted, state.userSet], [false, true]);
    assert.equal(writes(state).some((command) => /clear-permission-flags/.test(command)), false);
  });

  it('a run that changed nothing registers nothing and writes nothing', () => {
    const { device, state } = simulated();
    const cleanup = quiet();
    const microphone = manageMicrophone({ device, serial: 'emulator-5554', appId: 'the.app', cleanup });
    assert.equal(microphone.state().granted, false);
    assert.deepEqual(cleanup.pending(), []);
    assert.equal(microphone.restore(), null);
    assert.deepEqual(writes(state), []);
  });

  it('nothing is written to a phone, to an app that does not declare the permission, or when the state cannot be read', () => {
    for (const [options, reason] of [
      [{ emulator: false }, /not a verified test emulator/],
      [{ declared: false }, /does not declare android\.permission\.RECORD_AUDIO/],
      [{ deaf: true }, /could not be read/],
    ]) {
      const { device, state } = simulated(options);
      const cleanup = quiet();
      const microphone = manageMicrophone({ device, serial: options.emulator === false ? 'R58M123ABC' : 'emulator-5554', appId: 'the.app', cleanup });
      assert.equal(microphone.usable, false);
      assert.match(microphone.reason, reason);
      microphone.grant();
      microphone.revoke();
      assert.throws(() => microphone.revokeForDialog(), reason);
      assert.equal(microphone.answerCanBeTakenBack, false);
      assert.deepEqual(writes(state), [], JSON.stringify(options));
      assert.deepEqual(asked(state), [], 'and it is not asked what its pm can do');
      assert.deepEqual(cleanup.pending(), []);
    }
  });

  it('a permission that cannot be put back fails the clean-up and says what it is and what it was', () => {
    const { device, state } = simulated({ granted: false });
    const cleanup = quiet();
    const microphone = manageMicrophone({ device, serial: 'emulator-5554', appId: 'the.app', cleanup });
    microphone.grant();
    // The device no longer takes the revoke.
    const tryShell = device.tryShell;
    device.tryShell = (command) => (/^pm revoke /.test(command) ? '' : tryShell(command));
    const [result] = cleanup.runAll();
    assert.equal(result.ok, false);
    assert.match(result.error, /is granted after the run; it was not granted before the run changed it/);
    assert.equal(state.granted, true);
    assert.equal(cleanup.failures().length, 1);
  });
});
