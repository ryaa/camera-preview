import assert from 'node:assert/strict';
import { test } from 'node:test';

import { VIDEO_PATH, describeEnd, fileNameOf, isBinderThread, isEncoderThread, judgeReleases, judgeResourceGrowth, judgeSettlements, recorderReleases, recordingStory } from '../lib/recording.mjs';

// Lines as the backend writes them (an API 34 emulator, a recording with a limit and one without).
const at = (text) => `12-26 12:16:45.937 I/CameraXPreviewSession( 6737): ${text}`;
const LIMITED = [
  at('recording: stop rejected: no video recording in progress'),
  at('recording #2 accepted audio=true withFlash=false maxDurationMs=1500'),
  at('recording #2 PREPARING'),
  at('recording #2: binding the recording use cases'),
  at('recording set g=2 recording=2 configuration=R0 video=1280x720 videoCrop=(0, 72)-(1280, 648) videoRotationDegrees=90 quality=HD qualitiesOffered=HD:1280x720 still=1280x720 R=1080x2400 rotation=0'),
  at('recording #2 STARTING'),
  at('recorder started for recording #2 on g2 audio=true limitMs=1500 file=videoTmp_2.mp4'),
  at('recorder: Start of recording #2'),
  at('recording #2 RECORDING'),
  at('recording #2: no light, this lens has no flash unit'),
  at('recording #2 start resolved'),
  at('recording: start rejected: a video recording is already in progress'),
  at('recorder: Finalize of recording #2 error=ERROR_DURATION_LIMIT_REACHED durationMs=1437 bytes=220733 audioState=0 file=videoTmp_2.mp4'),
  at('recording #2 finalised ERROR_DURATION_LIMIT_REACHED in RECORDING'),
  at('recording #2 ended in RECORDING outcome=file videoTmp_2.mp4 (retained)'),
  at('recording ended: binding the idle use cases'),
  at('recording: the retained outcome is collected: file videoTmp_2.mp4'),
  at('recording: stop resolved videoTmp_2.mp4'),
  at('recording: stop rejected: no video recording in progress'),
];
const PAGE = {
  starts: [{ outcome: 'resolved' }, { outcome: 'rejected', error: 'a video recording is already in progress' }],
  stops: [
    { outcome: 'rejected', error: 'no video recording in progress' },
    { outcome: 'resolved', path: '/data/user/0/an.app/cache/videoTmp_2.mp4' },
    { outcome: 'rejected', error: 'no video recording in progress' },
  ],
};

test('the lines of a recording are read into what it was, what it bound and how it ended', () => {
  const story = recordingStory(LIMITED);
  assert.equal(story.recordings.length, 1);
  const [recording] = story.recordings;
  assert.deepEqual(
    { id: recording.id, audio: recording.audio, withFlash: recording.withFlash, maxDurationMs: recording.maxDurationMs },
    { id: 2, audio: true, withFlash: false, maxDurationMs: 1500 },
  );
  assert.deepEqual(recording.states, ['PREPARING', 'STARTING', 'RECORDING']);
  assert.deepEqual(recording.set, [{ g: '2', configuration: 'R0', video: '1280x720', videoCrop: '(0, 72)-(1280, 648)', videoRotationDegrees: '90', quality: 'HD', qualitiesOffered: 'HD:1280x720', still: '1280x720', R: '1080x2400', rotation: '0' }]);
  assert.equal(recording.recorderStarts, 1);
  assert.equal(recording.startEvents, 1);
  assert.equal(recording.startResolved, 1);
  assert.deepEqual(recording.light, ['no light, this lens has no flash unit']);
  assert.deepEqual(recording.finalize, [{ error: 'ERROR_DURATION_LIMIT_REACHED', durationMs: 1437, bytes: 220733, audioState: 0, file: 'videoTmp_2.mp4' }]);
  assert.deepEqual(recording.ended, [{ in: 'RECORDING', file: 'videoTmp_2.mp4', error: null, retained: true }]);
  assert.deepEqual(story.starts, { resolved: [2], rejected: [{ id: null, error: 'a video recording is already in progress' }] });
  assert.deepEqual(story.stops, { resolved: ['videoTmp_2.mp4'], rejected: ['no video recording in progress', 'no video recording in progress'] });
  assert.deepEqual(story.collected, ['file videoTmp_2.mp4']);
  assert.equal(story.idleRestores, 1);
  assert.deepEqual(describeEnd(recording), { endedIn: 'RECORDING', file: 'videoTmp_2.mp4', error: null, retained: true, finalize: 'ERROR_DURATION_LIMIT_REACHED', durationMs: 1437, bytes: 220733, audioState: 0 });
});

test('an error that a recording ended with, a start that was rejected by its number, a stop request and a late Finalize are read', () => {
  const story = recordingStory([
    at('recording #5 accepted audio=false withFlash=true maxDurationMs=0'),
    at('recording #5 AWAITING_PERMISSION'),
    at('recording: start #5 rejected: Permission failed: user denied access to microphone.'),
    at('recording #5 ended in AWAITING_PERMISSION no outcome'),
    at('recording #6 accepted audio=true withFlash=false maxDurationMs=0'),
    at('recording #6 replaces an outcome that was not collected: file videoTmp.mp4'),
    at('recording #6 FINALIZING'),
    at('recording #6 stop requested (pause)'),
    at('recorder: Finalize of recording #6 error=ERROR_NO_VALID_DATA cause=java.lang.RuntimeException: x durationMs=0 bytes=0 audioState=0 file=videoTmp_1.mp4'),
    at('recording #6 ended in FINALIZING outcome=error "video recording failed: ERROR_NO_VALID_DATA" (retained)'),
    at('recording #4 finalised late (ERROR_NONE); its file is deleted'),
    at('idle use cases deferred: a capture is in flight'),
    at('recording #6: light requested on g7'),
    at('recording #6: light released on g7'),
  ]);
  const [fifth, sixth] = story.recordings;
  assert.deepEqual(fifth.states, ['AWAITING_PERMISSION']);
  assert.deepEqual(fifth.startRejected, ['Permission failed: user denied access to microphone.']);
  assert.deepEqual(fifth.ended, [{ in: 'AWAITING_PERMISSION', file: null, error: null, retained: false }]);
  assert.deepEqual(sixth.stopRequested, ['pause']);
  assert.deepEqual(sixth.replaced, ['file videoTmp.mp4']);
  assert.deepEqual(sixth.ended, [{ in: 'FINALIZING', file: null, error: 'video recording failed: ERROR_NO_VALID_DATA', retained: true }]);
  assert.equal(sixth.finalize[0].error, 'ERROR_NO_VALID_DATA');
  assert.deepEqual(sixth.light, ['light requested on g7', 'light released on g7']);
  assert.deepEqual(story.starts.rejected, [{ id: 5, error: 'Permission failed: user denied access to microphone.' }]);
  assert.deepEqual(story.late, ['finalised late (ERROR_NONE); its file is deleted']);
  assert.equal(story.idleDeferred, 1);
});

test('the settlements of the plugin and of the page agree when each call was settled once', () => {
  const verdict = judgeSettlements(recordingStory(LIMITED), PAGE);
  assert.deepEqual(verdict.problems, []);
  assert.equal(verdict.pass, true);
});

test('a settlement the page could not see is found: a start resolved twice, a stop resolved twice, a file handed out twice', () => {
  const twiceStarted = judgeSettlements(recordingStory([...LIMITED, at('recording #2 start resolved')]), PAGE);
  assert.equal(twiceStarted.pass, false);
  assert.match(twiceStarted.problems.join('\n'), /resolved 2 start\(s\), the page saw 1/);
  assert.match(twiceStarted.problems.join('\n'), /recording #2: its start was settled 2 times/);

  const twiceStopped = judgeSettlements(recordingStory([...LIMITED, at('recording: stop resolved videoTmp_2.mp4')]), PAGE);
  assert.equal(twiceStopped.pass, false);
  assert.match(twiceStopped.problems.join('\n'), /resolved 2 stop\(s\), the page saw 1/);
  assert.match(twiceStopped.problems.join('\n'), /handed out more than once/);
});

test('a call the plugin never settled, another message, another file and a second end are found', () => {
  const story = recordingStory(LIMITED);
  const unsettled = judgeSettlements(story, { ...PAGE, stops: [...PAGE.stops, { outcome: 'unsettled' }] });
  assert.match(unsettled.problems.join('\n'), /0 start\(s\) and 1 stop\(s\) did not settle in the page/);

  const otherMessage = judgeSettlements(story, { ...PAGE, starts: [{ outcome: 'resolved' }, { outcome: 'rejected', error: 'something else' }] });
  assert.match(otherMessage.problems.join('\n'), /rejected 1 start\(s\), the page saw 1, or with other messages/);

  const otherFile = judgeSettlements(story, { ...PAGE, stops: PAGE.stops.map((call) => (call.path ? { ...call, path: '/data/user/0/an.app/cache/videoTmp.mp4' } : call)) });
  assert.match(otherFile.problems.join('\n'), /or with other files/);

  const missingStop = judgeSettlements(story, { ...PAGE, stops: PAGE.stops.slice(0, 2) });
  assert.match(missingStop.problems.join('\n'), /rejected 2 stop\(s\), the page saw 1/);

  const endedTwice = judgeSettlements(recordingStory([...LIMITED, at('recording #2 ended in RECORDING outcome=file videoTmp_2.mp4 (retained)')]), PAGE);
  assert.match(endedTwice.problems.join('\n'), /recording #2 ended 2 times/);

  const finalisedTwice = judgeSettlements(recordingStory([...LIMITED, LIMITED[12]]), PAGE);
  assert.match(finalisedTwice.problems.join('\n'), /finalised it 2 times/);
});

test('a path is the plugin\'s own only in the cache directory of an app, under the name it gives its files', () => {
  assert.equal(fileNameOf('/data/user/0/an.app/cache/videoTmp.mp4'), 'videoTmp.mp4');
  assert.equal(fileNameOf('/data/user/10/an.app/cache/videoTmp_12.mp4'), 'videoTmp_12.mp4');
  assert.equal(fileNameOf('/data/data/an.app/cache/videoTmp_1.mp4'), 'videoTmp_1.mp4');
  for (const other of ['/sdcard/Movies/videoTmp.mp4', '/data/user/0/an.app/files/videoTmp.mp4', '/data/user/0/an.app/cache/other.mp4', '/data/user/0/an.app/cache/videoTmp_.mp4', 'file:///data/user/0/an.app/cache/videoTmp.mp4', '', null, undefined]) {
    assert.equal(fileNameOf(other), null, String(other));
    assert.equal(VIDEO_PATH.test(String(other ?? '')), false);
  }
});

test('growth of the process: the plugin\'s own threads and descriptors are judged apart from what the platform\'s encoder leaves', () => {
  const warm = { pid: '100', threads: 94, codecThreads: 2, binderThreads: 9, fileDescriptors: 299, syncFiles: 20, sharedMemoryDescriptors: 43, hostPipes: 22, messageQueueRegions: 36, otherSharedMemoryRegions: 40, cameraClients: 1 };
  const steady = judgeResourceGrowth(warm, { ...warm, threads: 96, fileDescriptors: 305 }, 10);
  assert.deepEqual(steady, {
    own: { pass: true, threads: 2, binderThreads: 0, fileDescriptors: 6, sharedMemoryRegions: 0, cameraClients: 0, sameProcess: true },
    encoder: { kind: 'none', threads: 0, syncFiles: 0, sharedMemoryDescriptors: 0, messageQueueRegions: 0, hostPipes: 0, unexplained: [] },
  });

  // What an API 34 emulator showed: for each recording one encoder thread, about two fences and about
  // one descriptor of shared memory that is mapped as a message queue - and nothing else.
  const after = { ...warm, threads: 106, codecThreads: 12, fileDescriptors: 332, syncFiles: 39, sharedMemoryDescriptors: 57, messageQueueRegions: 72 };
  const platform = judgeResourceGrowth(warm, after, 10);
  assert.deepEqual(platform.own, { pass: true, threads: 2, binderThreads: 0, fileDescriptors: 0, sharedMemoryRegions: 0, cameraClients: 0, sameProcess: true });
  assert.deepEqual(platform.encoder, { kind: 'one-for-each-recording', threads: 10, syncFiles: 19, sharedMemoryDescriptors: 14, messageQueueRegions: 36, hostPipes: 0, unexplained: [] });

  // What an API 36 emulator showed: the encoder's thread under its newer name, a pipe to the host for
  // each of them, and a binder pool that grew by six.
  const api36 = judgeResourceGrowth(warm, { ...warm, threads: 107, codecThreads: 12, binderThreads: 15, fileDescriptors: 330, syncFiles: 30, sharedMemoryDescriptors: 53, hostPipes: 33, messageQueueRegions: 66 }, 10);
  assert.deepEqual(api36.own, { pass: true, threads: -3, binderThreads: 6, fileDescriptors: 0, sharedMemoryRegions: 0, cameraClients: 0, sameProcess: true });
  assert.deepEqual(api36.encoder, { kind: 'one-for-each-recording', threads: 10, syncFiles: 10, sharedMemoryDescriptors: 10, messageQueueRegions: 30, hostPipes: 11, unexplained: [] });

  // A thread or a descriptor of the plugin's own for each recording is not excused by it.
  const leak = judgeResourceGrowth(warm, { ...after, threads: 116 }, 10);
  assert.equal(leak.own.pass, false);
  assert.equal(leak.own.threads, 12);
  const oneDescriptorEach = judgeResourceGrowth(warm, { ...after, fileDescriptors: 342 }, 10);
  assert.equal(oneDescriptorEach.own.fileDescriptors, 10);
  assert.equal(oneDescriptorEach.own.pass, false, 'one descriptor for each recording is a leak');
  assert.equal(judgeResourceGrowth(warm, { ...after, fileDescriptors: 340 }, 10).own.pass, true, 'eight in ten recordings are pools that come and go');
  assert.equal(judgeResourceGrowth(warm, { ...warm, fileDescriptors: 302 }, 3).own.pass, false, 'and with three recordings three are one each');

  // Shared memory that grew without the encoder's message queues is nobody's known difference,
  // shared memory under another name is the app's own, and so is a host pipe without an encoder thread.
  assert.equal(judgeResourceGrowth(warm, { ...after, messageQueueRegions: 36 }, 10).encoder.kind, 'more');
  assert.equal(judgeResourceGrowth(warm, { ...warm, fileDescriptors: 311, sharedMemoryDescriptors: 55 }, 10).encoder.kind, 'more');
  assert.equal(judgeResourceGrowth(warm, { ...after, fileDescriptors: 362, sharedMemoryDescriptors: 87 }, 10).encoder.kind, 'more', 'more than two for each recording');
  const otherRegions = judgeResourceGrowth(warm, { ...after, otherSharedMemoryRegions: 52 }, 10);
  assert.equal(otherRegions.own.sharedMemoryRegions, 12);
  assert.equal(otherRegions.own.pass, false);
  assert.equal(judgeResourceGrowth(warm, { ...warm, fileDescriptors: 303, sharedMemoryDescriptors: 47 }, 10).encoder.kind, 'none', 'four descriptors of shared memory come and go');
  assert.equal(judgeResourceGrowth(warm, { ...warm, fileDescriptors: 309, hostPipes: 32 }, 10).encoder.kind, 'more', 'host pipes without an encoder thread');
  assert.equal(judgeResourceGrowth(warm, { ...after, fileDescriptors: 362, hostPipes: 52 }, 10).encoder.kind, 'more', 'more than two host pipes for each recording');

  // The binder pool is the system's while it is a pool.
  assert.equal(judgeResourceGrowth(warm, { ...warm, threads: 100, binderThreads: 15 }, 10).own.pass, true);
  assert.equal(judgeResourceGrowth(warm, { ...warm, threads: 118, binderThreads: 33 }, 10).own.pass, false);
  assert.equal(judgeResourceGrowth(warm, { ...warm, threads: 100, binderThreads: 10 }, 10).own.pass, false, 'five threads that are neither the pool\'s nor the encoder\'s');

  assert.equal(judgeResourceGrowth(warm, { ...warm, threads: 115, codecThreads: 23 }, 10).encoder.kind, 'more');
  assert.equal(judgeResourceGrowth(warm, { ...warm, fileDescriptors: 340, syncFiles: 61 }, 10).encoder.kind, 'more');
  assert.equal(judgeResourceGrowth(warm, { ...warm, fileDescriptors: 320 }, 10).own.pass, false);
  assert.equal(judgeResourceGrowth(warm, { ...warm, cameraClients: 2 }, 10).own.pass, false);
  assert.equal(judgeResourceGrowth(warm, { ...warm, pid: '200' }, 10).own.pass, false);
  assert.equal(judgeResourceGrowth(warm, { ...warm, threads: null }, 10).own.pass, false);
  assert.equal(judgeResourceGrowth(warm, { ...warm, sharedMemoryDescriptors: undefined }, 10).own.pass, false, 'a snapshot without the shared memory cannot be judged');
  assert.equal(judgeResourceGrowth(null, warm, 10).encoder.kind, 'more');
});

/**
 * What the process held after the warm-up and after ten more recordings, in every complete run of
 * stage 3C on the four emulator images (26 and 27 December 2026), as it was measured. In the order of FIELDS.
 */
const FIELDS = ['threads', 'codecThreads', 'binderThreads', 'fileDescriptors', 'syncFiles', 'sharedMemoryDescriptors', 'hostPipes', 'messageQueueRegions', 'otherSharedMemoryRegions', 'cameraClients'];
const MEASURED = [
  ['dev19-api32e-cycles', [80, 2, 8, 236, 14, 29, 21, 36, 19, 1], [96, 12, 15, 252, 16, 35, 29, 54, 19, 1], 'one-for-each-recording'],
  ['dev19-api34s-cycles', [89, 2, 7, 274, 27, 43, 15, 36, 34, 1], [101, 12, 12, 298, 39, 55, 15, 72, 34, 1], 'one-for-each-recording'],
  ['dev19-api36s-cycles', [91, 2, 10, 292, 27, 44, 22, 39, 34, 1], [100, 12, 12, 324, 38, 52, 35, 63, 34, 1], 'one-for-each-recording'],
  ['dev20-api34s-recording', [100, 11, 11, 300, 36, 57, 15, 42, 47, 1], [110, 21, 11, 324, 46, 69, 16, 78, 46, 1], 'one-for-each-recording'],
  ['f1-api34-scene', [98, 10, 10, 300, 35, 58, 15, 42, 48, 1], [108, 20, 10, 327, 48, 70, 16, 78, 48, 1], 'one-for-each-recording'],
  ['f1-api36-emulated', [103, 11, 13, 329, 36, 56, 36, 45, 45, 1], [113, 21, 13, 354, 47, 62, 45, 63, 44, 1], 'one-for-each-recording'],
  ['f1-api36-scene', [102, 11, 12, 331, 37, 59, 34, 45, 47, 1], [112, 21, 12, 360, 45, 69, 45, 75, 47, 1], 'one-for-each-recording'],
  ['f2-api32-emulated', [93, 11, 12, 253, 16, 38, 26, 42, 27, 1], [108, 21, 17, 264, 16, 44, 31, 60, 27, 1], 'one-for-each-recording'],
  ['f2-api34-scene', [98, 10, 10, 301, 36, 58, 15, 42, 48, 1], [109, 20, 11, 328, 49, 70, 16, 78, 48, 1], 'one-for-each-recording'],
  ['f2-api36-emulated', [103, 11, 13, 328, 36, 56, 35, 45, 45, 1], [113, 21, 13, 353, 44, 62, 46, 63, 44, 1], 'one-for-each-recording'],
  ['f2-api36-scene', [106, 11, 13, 417, 55, 59, 66, 45, 48, 1], [116, 21, 13, 441, 63, 65, 76, 63, 48, 1], 'one-for-each-recording'],
  ['f3-api32-emulated', [94, 11, 13, 255, 16, 39, 27, 42, 28, 1], [108, 21, 17, 271, 16, 51, 31, 78, 28, 1], 'one-for-each-recording'],
  ['f3-api34-scene', [101, 11, 12, 301, 37, 57, 15, 42, 47, 1], [111, 21, 12, 322, 46, 69, 15, 78, 46, 1], 'one-for-each-recording'],
  ['f4-api32-emulated', [94, 11, 13, 255, 16, 39, 27, 42, 28, 1], [108, 21, 17, 272, 16, 51, 32, 78, 28, 1], 'one-for-each-recording'],
  ['f4-api34-scene', [98, 10, 10, 304, 37, 58, 16, 42, 48, 1], [108, 20, 10, 323, 44, 70, 16, 78, 48, 1], 'one-for-each-recording'],
  ['f4-api36-emulated', [109, 11, 13, 416, 52, 57, 68, 45, 46, 1], [125, 21, 13, 539, 82, 62, 114, 57, 47, 1], 'more'],
  ['f4r-api36-emulated', [103, 11, 13, 327, 36, 56, 35, 45, 45, 1], [113, 21, 13, 356, 45, 62, 48, 63, 44, 1], 'one-for-each-recording'],
  ['f4r-api36-scene', [103, 11, 13, 328, 36, 58, 32, 45, 47, 1], [113, 21, 13, 357, 47, 64, 44, 63, 46, 1], 'one-for-each-recording'],
  ['f5-api36-emulated', [98, 6, 12, 323, 33, 57, 26, 45, 47, 1], [105, 12, 13, 336, 38, 53, 38, 33, 46, 1], 'one-for-each-recording'],
  ['f5-api36-scene', [103, 11, 13, 328, 36, 58, 35, 45, 47, 1], [114, 21, 14, 359, 47, 68, 45, 75, 46, 1], 'one-for-each-recording'],
  ['f5r-api36-emulated', [105, 11, 12, 410, 52, 56, 67, 45, 45, 1], [113, 18, 13, 436, 60, 62, 79, 63, 45, 1], 'one-for-each-recording'],
  // Runs of the corrected source. During the last one the WebView returned four blocks of shared memory of its own.
  ['corrections-dev2-34', [90, 2, 8, 278, 28, 43, 16, 36, 34, 1], [100, 12, 11, 287, 37, 43, 16, 36, 34, 1], 'one-for-each-recording'],
  ['corrections-r1-api36-scene', [103, 11, 13, 329, 37, 59, 32, 45, 48, 1], [114, 21, 14, 354, 48, 61, 44, 51, 47, 1], 'one-for-each-recording'],
  ['corrections-r1-api36-emulated', [107, 11, 11, 423, 56, 57, 70, 45, 46, 1], [119, 21, 13, 441, 64, 57, 80, 45, 45, 1], 'one-for-each-recording'],
  ['corrections-r1-api32-emulated', [93, 11, 12, 256, 16, 41, 26, 42, 30, 1], [108, 21, 17, 261, 14, 43, 31, 60, 26, 1], 'one-for-each-recording'],
];
const snapshot = (values) => ({ pid: '100', ...Object.fromEntries(FIELDS.map((field, index) => [field, values[index]])) });

test('what was measured on the emulators: every run but one is the known difference P1; the one that kept a recorder (P4) is not', () => {
  assert.equal(MEASURED.length, 25);
  for (const [run, warm, end, kind] of MEASURED) {
    const { own, encoder } = judgeResourceGrowth(snapshot(warm), snapshot(end), 10);
    assert.equal(encoder.kind, kind, `${run}: ${encoder.unexplained.join('; ')}`);
    assert.equal(encoder.unexplained.length > 0, kind === 'more', run);
    assert.equal(own.pass, kind !== 'more', `${run}: ${JSON.stringify(own)}`);
  }
});

test('P1 is one signature: growth without the encoder thread that explains it, or beyond it, is named and fails', () => {
  const warm = { pid: '100', threads: 94, codecThreads: 2, binderThreads: 9, fileDescriptors: 299, syncFiles: 20, sharedMemoryDescriptors: 43, hostPipes: 22, messageQueueRegions: 36, otherSharedMemoryRegions: 40, cameraClients: 1 };
  const grown = (more) => judgeResourceGrowth(warm, Object.fromEntries(Object.entries(warm).map(([field, value]) => [field, field in more ? value + more[field] : value])), 10).encoder;
  // The two of the independent review: each was let through before.
  assert.equal(grown({ messageQueueRegions: 400 }).kind, 'more');
  assert.deepEqual(grown({ messageQueueRegions: 400 }).unexplained, ['400 mappings of message queues with 0 descriptors of shared memory']);
  assert.equal(grown({ fileDescriptors: 20, syncFiles: 20 }).kind, 'more');
  assert.deepEqual(grown({ fileDescriptors: 20, syncFiles: 20 }).unexplained, ['20 sync_file descriptors without an encoder thread']);
  assert.deepEqual(grown({ fileDescriptors: 4, sharedMemoryDescriptors: 4, messageQueueRegions: 13 }).unexplained, ['13 mappings of message queues without an encoder thread'], 'never "more" without a reason');
  // Each kind on its own, without a thread.
  assert.equal(grown({ fileDescriptors: 5, syncFiles: 5 }).kind, 'more');
  assert.equal(grown({ fileDescriptors: 5, sharedMemoryDescriptors: 5, messageQueueRegions: 15 }).kind, 'more');
  assert.equal(grown({ fileDescriptors: 5, hostPipes: 5 }).kind, 'more');
  assert.equal(grown({ messageQueueRegions: 13 }).kind, 'more');
  assert.equal(grown({ fileDescriptors: 12, syncFiles: 4, sharedMemoryDescriptors: 4, hostPipes: 4, messageQueueRegions: 12 }).kind, 'none', 'what comes and goes');
  // With threads, no more than those threads account for: one thread does not excuse what ten would.
  assert.equal(grown({ threads: 1, codecThreads: 1, fileDescriptors: 6, syncFiles: 6 }).kind, 'one-for-each-recording');
  assert.equal(grown({ threads: 1, codecThreads: 1, fileDescriptors: 20, syncFiles: 20 }).kind, 'more');
  assert.deepEqual(grown({ threads: 1, codecThreads: 1, fileDescriptors: 20, syncFiles: 20 }).unexplained, ['20 sync_file descriptors with 1 encoder thread(s)']);
  assert.equal(grown({ threads: 10, codecThreads: 10, fileDescriptors: 12, sharedMemoryDescriptors: 12, messageQueueRegions: 400 }).kind, 'more');
  assert.deepEqual(grown({ threads: 10, codecThreads: 10, fileDescriptors: 12, sharedMemoryDescriptors: 12 }).unexplained, ['0 mappings of message queues with 12 descriptors of shared memory']);
  assert.equal(grown({ threads: 10, codecThreads: 10, fileDescriptors: 25, syncFiles: 25 }).kind, 'more');
  assert.equal(grown({ threads: 11, codecThreads: 11 }).kind, 'more', 'more threads than recordings');
  assert.deepEqual(grown({ threads: 11, codecThreads: 11 }).unexplained, ['11 encoder threads for 10 recordings']);
  assert.equal(grown({ threads: 10, codecThreads: 10 }).kind, 'one-for-each-recording', 'the thread alone is the signature, too');
  // Blocks of shared memory that the WebView took or returned meanwhile are told apart by the names of their mappings.
  const threads = { threads: 10, codecThreads: 10 };
  assert.equal(grown({ ...threads, fileDescriptors: 2, sharedMemoryDescriptors: 2, messageQueueRegions: 18, otherSharedMemoryRegions: -4 }).kind, 'one-for-each-recording', 'six for the queues, four returned');
  assert.deepEqual(grown({ ...threads, fileDescriptors: 2, sharedMemoryDescriptors: 2, messageQueueRegions: 18 }).unexplained, ['18 mappings of message queues with 2 descriptors of shared memory'], 'and without a return they stay unexplained');
  assert.deepEqual(grown({ ...threads, fileDescriptors: 2, sharedMemoryDescriptors: 2, messageQueueRegions: 40, otherSharedMemoryRegions: -4 }).unexplained, ['40 mappings of message queues with 2 descriptors of shared memory and -4 mappings under other names']);
  assert.deepEqual(grown({ ...threads, fileDescriptors: 2, sharedMemoryDescriptors: 2, messageQueueRegions: 96, otherSharedMemoryRegions: -30 }).unexplained, ['32 descriptors of shared memory with 10 encoder thread(s)'], 'a return does not hide growth');
  assert.equal(grown({ sharedMemoryDescriptors: 0, otherSharedMemoryRegions: -20 }).kind, 'more', 'nor without a thread');
  assert.equal(grown({ ...threads, fileDescriptors: 9, sharedMemoryDescriptors: 9, messageQueueRegions: 18, otherSharedMemoryRegions: 3 }).kind, 'one-for-each-recording', 'six for the queues, three taken');
});

/** The lines of one recorder's life, as an API 36 emulator logged them (`logcat -v time`). */
const life = (n, encoder, { from = 10, released = true, finalized = true, pid = 2852, startedFirst = false } = {}) => {
  const stamp = (seconds, ms) => `12-27 08:01:${String(from + seconds).padStart(2, '0')}.${String(ms).padStart(3, '0')}`;
  const created = `${stamp(0, 510)} D/Recorder( ${pid}): VideoEncoder is created. androidx.camera.video.internal.encoder.EncoderImpl@${encoder}`;
  const started = `${stamp(0, 616)} D/CameraXPreviewSession( ${pid}): recorder started for recording #${n} on g2 audio=true limitMs=0 file=videoTmp.mp4`;
  return [
    ...(startedFirst ? [started, created] : [created, started]),
    ...(finalized ? [`${stamp(3, 183)} I/CameraXPreviewSession( ${pid}): recorder: Finalize of recording #${n} error=ERROR_NONE durationMs=2951 bytes=101832 audioState=0 file=videoTmp.mp4`] : []),
    ...(released ? [`${stamp(3, 241)} D/Recorder( ${pid}): VideoEncoder can be released: androidx.camera.video.internal.encoder.EncoderImpl@${encoder}`] : []),
  ];
};

test('the release of each recorder is read from the log by its encoder, whichever line came first and whatever process it was in', () => {
  const lines = [...life(1, '63534e2'), ...life(2, 'd32810e', { from: 20, startedFirst: true }), ...life(1, '597f319', { from: 30, pid: 9001 }), 'not a log line', ''];
  assert.deepEqual(
    recorderReleases(lines).map(({ pid, encoder, recording, finalized, error, released, releasedAfterMs }) => ({ pid, encoder, recording, finalized, error, released, releasedAfterMs })),
    [
      { pid: '2852', encoder: 'EncoderImpl@63534e2', recording: 1, finalized: '08:01:13.183', error: 'ERROR_NONE', released: '08:01:13.241', releasedAfterMs: 58 },
      { pid: '2852', encoder: 'EncoderImpl@d32810e', recording: 2, finalized: '08:01:23.183', error: 'ERROR_NONE', released: '08:01:23.241', releasedAfterMs: 58 },
      { pid: '9001', encoder: 'EncoderImpl@597f319', recording: 1, finalized: '08:01:33.183', error: 'ERROR_NONE', released: '08:01:33.241', releasedAfterMs: 58 },
    ],
  );
  assert.deepEqual(recorderReleases([]), []);
});

test('a recorder that was kept, one whose release was not seen and one that never ended are three things', () => {
  const state = (threads, fileDescriptors) => ({ threads, codecThreads: 0, binderThreads: 0, fileDescriptors, syncFiles: 0, sharedMemoryDescriptors: 0, hostPipes: 0 });
  const releases = recorderReleases([...life(1, 'aaa'), ...life(2, 'bbb', { from: 20, released: false }), ...life(3, 'ccc', { from: 30, released: false }), ...life(4, 'ddd', { from: 40, released: false, finalized: false })]);
  const before = [state(50, 200), state(50, 200), state(56, 242), state(56, 242)];
  const verdict = judgeReleases(releases, before, state(56, 243));
  assert.equal(verdict.released, 1);
  assert.deepEqual(verdict.missing, [
    { recording: 2, encoder: 'EncoderImpl@bbb', finalized: '08:01:23.183', state: 'kept', ownThreads: 6, ownFileDescriptors: 43 },
    { recording: 3, encoder: 'EncoderImpl@ccc', finalized: '08:01:33.183', state: 'no release seen', ownThreads: 0, ownFileDescriptors: 1 },
    { recording: 4, encoder: 'EncoderImpl@ddd', finalized: null, state: 'never finalised', ownThreads: 0, ownFileDescriptors: 1 },
  ]);
  assert.deepEqual(judgeReleases(releases.slice(1, 2), [null], state(56, 243)).missing[0].state, 'no release seen', 'without a snapshot nothing is confirmed');
  assert.deepEqual(judgeReleases(releases.slice(0, 1), before, null), { released: 1, missing: [] });
});

test('the encoder\'s thread is known under both of its names, and a binder thread under both spellings', () => {
  for (const name of ['C2OMXNode', 'C2OMXNode 12', 'C2NodeImpl', 'C2NodeImpl::Tr']) {
    assert.equal(isEncoderThread(name), true, name);
  }
  for (const name of ['C2', 'CodecLooper', 'MediaCodec_loop', 'CameraX-core_camera_0', 'pool-3-thread-1', 'xC2OMXNode']) {
    assert.equal(isEncoderThread(name), false, name);
  }
  for (const name of ['binder:1234_1', 'Binder:1234_A', 'binder:9_1F']) {
    assert.equal(isBinderThread(name), true, name);
  }
  for (const name of ['HwBinder:1234_1', 'binder', 'my-binder:1']) {
    assert.equal(isBinderThread(name), false, name);
  }
});
