import assert from 'node:assert/strict';
import { test } from 'node:test';

import { CYCLES, END_OF_LIST, P1_SEEN_ON_API, VIDEO_PATH, caseRecorders, collectRecordingCycles, describeEnd, describeGrowth, fileNameOf, isBinderThread, isEncoderThread, judgeRecordingCycles, judgeReleases, judgeResourceGrowth, judgeSettlements, linesAfterMark, rawGrowth, readProcess, recorderLedger, recordingStory, reportRecordingCycles } from '../lib/recording.mjs';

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

test('growth of the process: what is named like the platform\'s encoder is judged apart from the rest', () => {
  const warm = { pid: '100', threads: 94, codecThreads: 2, binderThreads: 9, fileDescriptors: 299, syncFiles: 20, sharedMemoryDescriptors: 43, hostPipes: 22, messageQueueRegions: 36, otherSharedMemoryRegions: 40, cameraClients: 1 };
  const steady = judgeResourceGrowth(warm, { ...warm, threads: 96, fileDescriptors: 305 }, 10);
  assert.deepEqual(steady, {
    evidence: 'complete',
    incomplete: [],
    raw: { threads: 2, codecThreads: 0, binderThreads: 0, fileDescriptors: 6, syncFiles: 0, sharedMemoryDescriptors: 0, hostPipes: 0, messageQueueRegions: 0, otherSharedMemoryRegions: 0, cameraClients: 0 },
    rest: { pass: true, threads: 2, binderThreads: 0, fileDescriptors: 6, sharedMemoryRegions: 0, cameraClients: 0 },
    encoder: { kind: 'none', threads: 0, syncFiles: 0, sharedMemoryDescriptors: 0, messageQueueRegions: 0, hostPipes: 0, unexplained: [] },
  });

  // What an API 34 emulator showed: for each recording one encoder thread, about two fences and about
  // one descriptor of shared memory that is mapped as a message queue - and nothing else.
  const after = { ...warm, threads: 106, codecThreads: 12, fileDescriptors: 332, syncFiles: 39, sharedMemoryDescriptors: 57, messageQueueRegions: 72 };
  const platform = judgeResourceGrowth(warm, after, 10);
  assert.deepEqual(platform.rest, { pass: true, threads: 2, binderThreads: 0, fileDescriptors: 0, sharedMemoryRegions: 0, cameraClients: 0 });
  assert.deepEqual(platform.encoder, { kind: 'one-for-each-recording', threads: 10, syncFiles: 19, sharedMemoryDescriptors: 14, messageQueueRegions: 36, hostPipes: 0, unexplained: [] });

  // What an API 36 emulator showed: the encoder's thread under its newer name, a pipe to the host for
  // each of them, and a binder pool that grew by six.
  const api36 = judgeResourceGrowth(warm, { ...warm, threads: 107, codecThreads: 12, binderThreads: 15, fileDescriptors: 330, syncFiles: 30, sharedMemoryDescriptors: 53, hostPipes: 33, messageQueueRegions: 66 }, 10);
  assert.deepEqual(api36.rest, { pass: true, threads: -3, binderThreads: 6, fileDescriptors: 0, sharedMemoryRegions: 0, cameraClients: 0 });
  assert.deepEqual(api36.encoder, { kind: 'one-for-each-recording', threads: 10, syncFiles: 10, sharedMemoryDescriptors: 10, messageQueueRegions: 30, hostPipes: 11, unexplained: [] });

  // What was measured is kept as it is, next to what is left of it without the named ones.
  assert.deepEqual(api36.raw, { threads: 13, codecThreads: 10, binderThreads: 6, fileDescriptors: 31, syncFiles: 10, sharedMemoryDescriptors: 10, hostPipes: 11, messageQueueRegions: 30, otherSharedMemoryRegions: 0, cameraClients: 0 });

  // Any other thread or descriptor for each recording is not excused by it.
  const leak = judgeResourceGrowth(warm, { ...after, threads: 116 }, 10);
  assert.equal(leak.rest.pass, false);
  assert.equal(leak.rest.threads, 12);
  const oneDescriptorEach = judgeResourceGrowth(warm, { ...after, fileDescriptors: 342 }, 10);
  assert.equal(oneDescriptorEach.rest.fileDescriptors, 10);
  assert.equal(oneDescriptorEach.rest.pass, false, 'one descriptor for each recording is a leak');
  assert.equal(judgeResourceGrowth(warm, { ...after, fileDescriptors: 340 }, 10).rest.pass, true, 'eight in ten recordings are pools that come and go');
  assert.equal(judgeResourceGrowth(warm, { ...warm, fileDescriptors: 302 }, 3).rest.pass, false, 'and with three recordings three are one each');

  // Shared memory that grew without the encoder's message queues is nobody's known difference,
  // shared memory under another name is judged with the rest, and so is a host pipe without an encoder thread.
  assert.equal(judgeResourceGrowth(warm, { ...after, messageQueueRegions: 36 }, 10).encoder.kind, 'more');
  assert.equal(judgeResourceGrowth(warm, { ...warm, fileDescriptors: 311, sharedMemoryDescriptors: 55 }, 10).encoder.kind, 'more');
  assert.equal(judgeResourceGrowth(warm, { ...after, fileDescriptors: 362, sharedMemoryDescriptors: 87 }, 10).encoder.kind, 'more', 'more than two for each recording');
  const otherRegions = judgeResourceGrowth(warm, { ...after, otherSharedMemoryRegions: 52 }, 10);
  assert.equal(otherRegions.rest.sharedMemoryRegions, 12);
  assert.equal(otherRegions.rest.pass, false);
  assert.equal(judgeResourceGrowth(warm, { ...warm, fileDescriptors: 303, sharedMemoryDescriptors: 47 }, 10).encoder.kind, 'none', 'four descriptors of shared memory come and go');
  assert.equal(judgeResourceGrowth(warm, { ...warm, fileDescriptors: 309, hostPipes: 32 }, 10).encoder.kind, 'more', 'host pipes without an encoder thread');
  assert.equal(judgeResourceGrowth(warm, { ...after, fileDescriptors: 362, hostPipes: 52 }, 10).encoder.kind, 'more', 'more than two host pipes for each recording');

  // The binder pool is the system's while it is a pool.
  assert.equal(judgeResourceGrowth(warm, { ...warm, threads: 100, binderThreads: 15 }, 10).rest.pass, true);
  assert.equal(judgeResourceGrowth(warm, { ...warm, threads: 118, binderThreads: 33 }, 10).rest.pass, false);
  assert.equal(judgeResourceGrowth(warm, { ...warm, threads: 100, binderThreads: 10 }, 10).rest.pass, false, 'five threads that are neither the pool\'s nor the encoder\'s');

  assert.equal(judgeResourceGrowth(warm, { ...warm, threads: 115, codecThreads: 23 }, 10).encoder.kind, 'more');
  assert.equal(judgeResourceGrowth(warm, { ...warm, fileDescriptors: 340, syncFiles: 61 }, 10).encoder.kind, 'more');
  assert.equal(judgeResourceGrowth(warm, { ...warm, fileDescriptors: 320 }, 10).rest.pass, false);
  assert.equal(judgeResourceGrowth(warm, { ...warm, cameraClients: 2 }, 10).rest.pass, false);
  assert.equal(judgeResourceGrowth(warm, { ...warm, pid: '200' }, 10).rest.pass, false);
  assert.equal(judgeResourceGrowth(warm, { ...warm, threads: null }, 10).rest.pass, false);
  assert.equal(judgeResourceGrowth(warm, { ...warm, sharedMemoryDescriptors: undefined }, 10).rest.pass, false, 'a snapshot without the shared memory cannot be judged');
  assert.equal(judgeResourceGrowth(null, warm, 10).encoder.kind, 'unknown');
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
  // Six and seven more threads for ten recordings: growth, but not one for each of them.
  ['f5-api36-emulated', [98, 6, 12, 323, 33, 57, 26, 45, 47, 1], [105, 12, 13, 336, 38, 53, 38, 33, 46, 1], 'fewer-than-recordings'],
  ['f5-api36-scene', [103, 11, 13, 328, 36, 58, 35, 45, 47, 1], [114, 21, 14, 359, 47, 68, 45, 75, 46, 1], 'one-for-each-recording'],
  ['f5r-api36-emulated', [105, 11, 12, 410, 52, 56, 67, 45, 45, 1], [113, 18, 13, 436, 60, 62, 79, 63, 45, 1], 'fewer-than-recordings'],
  // Runs of the corrected source. During the last one the WebView returned four blocks of shared memory of its own.
  ['corrections-dev2-34', [90, 2, 8, 278, 28, 43, 16, 36, 34, 1], [100, 12, 11, 287, 37, 43, 16, 36, 34, 1], 'one-for-each-recording'],
  ['corrections-r1-api36-scene', [103, 11, 13, 329, 37, 59, 32, 45, 48, 1], [114, 21, 14, 354, 48, 61, 44, 51, 47, 1], 'one-for-each-recording'],
  ['corrections-r1-api36-emulated', [107, 11, 11, 423, 56, 57, 70, 45, 46, 1], [119, 21, 13, 441, 64, 57, 80, 45, 45, 1], 'one-for-each-recording'],
  ['corrections-r1-api32-emulated', [93, 11, 12, 256, 16, 41, 26, 42, 30, 1], [108, 21, 17, 261, 14, 43, 31, 60, 26, 1], 'one-for-each-recording'],
];
const snapshot = (values) => ({ pid: '100', ...Object.fromEntries(FIELDS.map((field, index) => [field, values[index]])) });

test('what was measured on the emulators: 22 of 25 runs are the known difference P1; the one that kept a recorder (P4) and two with fewer threads than recordings are not', () => {
  assert.equal(MEASURED.length, 25);
  assert.equal(MEASURED.filter(([, , , kind]) => kind === 'one-for-each-recording').length, 22);
  for (const [run, warm, end, kind] of MEASURED) {
    const { evidence, rest, encoder } = judgeResourceGrowth(snapshot(warm), snapshot(end), 10);
    assert.equal(evidence, 'complete', run);
    assert.equal(encoder.kind, kind, `${run}: ${encoder.unexplained.join('; ')}`);
    assert.equal(encoder.unexplained.length > 0, kind !== 'one-for-each-recording', run);
    assert.equal(rest.pass, kind !== 'more', `${run}: ${JSON.stringify(rest)}`);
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
  assert.equal(grown({ threads: 1, codecThreads: 1, fileDescriptors: 6, syncFiles: 6 }).kind, 'fewer-than-recordings', 'and is not one for each recording either');
  assert.deepEqual(grown({ threads: 1, codecThreads: 1 }).unexplained, ['1 encoder thread(s) for 10 recordings are not one for each']);
  assert.equal(grown({ threads: 9, codecThreads: 9 }).kind, 'fewer-than-recordings');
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

/** The lines of one recording's life, as an API 36 emulator logged them (`logcat -v time`). `without` names the lines that are not there. */
const life = (n, { encoder = `e${n}`, minute = n, without = [], pid = 2852, createdFirst = false, mark = null } = {}) => {
  const line = (seconds, ms, tag, process, text) => `12-27 08:${String(minute).padStart(2, '0')}:${String(seconds).padStart(2, '0')}.${ms} ${tag}( ${process}): ${text}`;
  const session = 'D/CameraXPreviewSession';
  const pair = [
    ['started', line(0, 616, session, pid, `recorder started for recording #${n} on g2 audio=true limitMs=0 file=videoTmp.mp4`)],
    ['created', line(0, 617, 'D/Recorder', pid, `VideoEncoder is created. androidx.camera.video.internal.encoder.EncoderImpl@${encoder}`)],
  ];
  return [
    ...(mark ? [['mark', line(0, 100, session, 9999, mark)]] : []),
    ['accepted', line(0, 200, 'I/CameraXPreviewSession', pid, `recording #${n} accepted audio=true withFlash=false maxDurationMs=0`)],
    ...(createdFirst ? pair.reverse() : pair),
    ['confirmed', line(0, 700, 'I/CameraXPreviewSession', pid, `recorder: Start of recording #${n}`)],
    ['finalized', line(3, 183, 'I/CameraXPreviewSession', pid, `recorder: Finalize of recording #${n} error=ERROR_NONE durationMs=2951 bytes=101832 audioState=0 file=videoTmp.mp4`)],
    ['releasable', line(3, 241, 'D/Recorder', pid, `VideoEncoder can be released: androidx.camera.video.internal.encoder.EncoderImpl@${encoder}`)],
  ]
    .filter(([kind]) => !without.includes(kind))
    .map(([, text]) => text);
};
const markOf = (n) => `runner-mark-77-${n}`;
const attempt = (n, pid = '2852') => ({ mark: markOf(n), pid });
/** A case of `count` attempts whose recordings are numbered from `first`; `odd` changes single ones. */
const caseOf = (first, count, odd = {}) => ({
  lines: Array.from({ length: count }, (_, index) => life(first + index, { mark: markOf(first + index), ...(odd[first + index] ?? {}) })).flat(),
  attempts: Array.from({ length: count }, (_, index) => attempt(first + index, String(odd[first + index]?.pid ?? 2852))),
});
const steadyState = { pid: '2852', threads: 94, codecThreads: 2, binderThreads: 9, fileDescriptors: 299, syncFiles: 20, sharedMemoryDescriptors: 43, hostPipes: 22, messageQueueRegions: 36, otherSharedMemoryRegions: 40, cameraClients: 1 };
const steadyFor = (count) => Array.from({ length: count }, () => steadyState);

test('a mark is found by its whole text: the log after mark 1 does not begin at mark 12', () => {
  const log = Array.from({ length: 12 }, (_, index) => [at(markOf(index + 1)), at(`recording #${index + 1} start resolved`)]).flat();
  assert.equal(linesAfterMark(log, markOf(1)).filter((line) => line.includes('start resolved')).length, 12);
  assert.equal(linesAfterMark(log, markOf(12)).length, 1);
  assert.deepEqual(linesAfterMark([...log, `${at(markOf(13))}\r`], markOf(13)), []);
  assert.equal(linesAfterMark(log, markOf(14)), null);
  assert.equal(linesAfterMark(log.slice(2), markOf(1)), null, 'a mark the log has lost is not found in another one');
});

test('each recording of a case is followed by its process, its number and its encoder, whichever line came first', () => {
  const { lines, attempts } = caseOf(5, 3, { 6: { createdFirst: true } });
  const recorders = caseRecorders([...lines, 'not a log line', ''], attempts);
  assert.equal(recorders.complete, true, recorders.problems.join('; '));
  assert.deepEqual(recorders.unmatched, []);
  assert.deepEqual(
    recorders.rows.map(({ attempt: number, pid, recording, encoder, finalized, error, releasable, releasableAfterMs, state }) => [number, pid, recording, encoder, finalized, error, releasable, releasableAfterMs, state]),
    [
      [1, '2852', 5, 'EncoderImpl@e5', '08:05:03.183', 'ERROR_NONE', '08:05:03.241', 58, 'release seen'],
      [2, '2852', 6, 'EncoderImpl@e6', '08:06:03.183', 'ERROR_NONE', '08:06:03.241', 58, 'release seen'],
      [3, '2852', 7, 'EncoderImpl@e7', '08:07:03.183', 'ERROR_NONE', '08:07:03.241', 58, 'release seen'],
    ],
  );
  assert.deepEqual(judgeReleases(recorders, steadyFor(3), steadyState), { pass: true, evidence: 'complete', attempts: 3, seen: 3, missing: [] });
  assert.equal(judgeReleases(caseRecorders([], []), [], steadyState).pass, false, 'no attempt at all is no evidence');
});

test('an earlier recording does not fill the place of one the log knows too little about (recordings 2 to 13 after 1; 13 without its encoder)', () => {
  const { lines, attempts } = caseOf(2, 12, { 13: { without: ['created', 'releasable'] } });
  const recorders = caseRecorders([...life(1), ...lines], attempts);
  assert.equal(recorders.rows.length, 12);
  assert.deepEqual(recorders.rows.map((row) => row.recording), [2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13]);
  const last = recorders.rows.at(-1);
  assert.deepEqual([last.started, last.confirmed, last.finalized, last.encoder, last.state], ['08:13:00.616', '08:13:00.700', '08:13:03.183', null, 'incomplete'], 'what is known of it is kept');
  assert.equal(recorders.complete, false);
  assert.deepEqual(recorders.problems, ['attempt 12 (recording #13): the creation of the video encoder is not in the log']);
  const verdict = judgeReleases(recorders, steadyFor(12), steadyState);
  assert.equal(verdict.pass, false);
  assert.equal(verdict.evidence, 'incomplete');
  assert.deepEqual([verdict.attempts, verdict.seen, verdict.missing.length, verdict.missing[0].state], [12, 11, 1, 'incomplete']);
});

test('a line that is missing is missed for its own recording, whichever it is', () => {
  for (const [without, problem, state] of [
    ['accepted', 'no recording was accepted', 'incomplete'],
    ['started', 'the start of the recorder is not in the log', 'incomplete'],
    ['confirmed', 'the Start event is not in the log', 'incomplete'],
    ['created', 'the creation of the video encoder is not in the log', 'incomplete'],
    ['finalized', 'no Finalize', 'never finalised'],
  ]) {
    const { lines, attempts } = caseOf(1, 3, { 2: { without: [without] } });
    const recorders = caseRecorders(lines, attempts);
    assert.deepEqual(recorders.rows.map((row) => row.state), ['release seen', state, 'release seen'], without);
    assert.equal(recorders.complete, false, without);
    assert.ok(recorders.problems.some((each) => each.startsWith('attempt 2') && each.includes(problem)), `${without}: ${recorders.problems}`);
    assert.equal(judgeReleases(recorders, steadyFor(3), steadyState).pass, false, without);
  }
  // What was logged for it is not lost: it is listed as belonging to no attempt.
  const { lines, attempts } = caseOf(1, 3, { 2: { without: ['accepted'] } });
  assert.deepEqual(caseRecorders(lines, attempts).unmatched.map((event) => event.kind), ['started', 'created', 'confirmed', 'finalized', 'releasable']);
  // The release line alone: the evidence is complete, and says that it was not seen.
  const unseen = caseOf(1, 3, { 2: { without: ['releasable'] } });
  const recorders = caseRecorders(unseen.lines, unseen.attempts);
  assert.equal(recorders.complete, true);
  assert.equal(recorders.rows[1].state, 'no release seen');
  assert.equal(judgeReleases(recorders, steadyFor(3), steadyState).pass, false);
});

test('an encoder too many, a line twice and two recordings in one attempt are ambiguous, and are not sorted out by guessing', () => {
  const { lines, attempts } = caseOf(1, 2);
  const at = lines.findIndex((line) => line.includes('EncoderImpl@e1'));
  const spare = lines[at].replace('@e1', '@spare');
  const extra = caseRecorders([...lines.slice(0, at), spare, ...lines.slice(at)], attempts);
  assert.equal(extra.rows[0].state, 'incomplete');
  assert.equal(extra.rows[0].encoder, null, 'neither of the two is taken');
  assert.match(extra.problems.join('\n'), /the creation of the video encoder is in the log 2 times/);
  assert.deepEqual(extra.unmatched.map((event) => [event.kind, event.encoder]), [['releasable', 'EncoderImpl@e1']]);

  const between = [...lines.slice(0, lines.length / 2), spare, ...lines.slice(lines.length / 2)];
  assert.equal(caseRecorders(between, attempts).complete, false, 'also one that nobody recorded with, after the end of the first recording');

  for (const kind of ['started for recording #1', 'Start of recording #1', 'Finalize of recording #1', 'can be released']) {
    const line = lines.findIndex((each) => each.includes(kind));
    const twice = caseRecorders([...lines.slice(0, line), lines[line], ...lines.slice(line)], attempts);
    assert.equal(twice.rows[0].state, 'incomplete', kind);
    assert.equal(twice.rows[1].state, 'release seen', kind);
    assert.match(twice.problems.join('\n'), /in the log 2 times/, kind);
  }

  const both = caseRecorders([...life(1, { mark: markOf(1) }), ...life(2)], [attempt(1)]);
  assert.equal(both.complete, false);
  assert.match(both.problems.join('\n'), /recordings #1 and #2 were accepted/);
});

test('an attempt that failed early, and a process that was started again, are attempts like any other', () => {
  // The second start was turned away: nothing was accepted, and the third is not moved up.
  const { lines, attempts } = caseOf(1, 3);
  const refused = lines.filter((line) => !line.includes('08:02:') || line.includes(markOf(2)));
  const early = caseRecorders(refused, attempts);
  assert.deepEqual(early.rows.map((row) => [row.attempt, row.recording, row.state]), [[1, 1, 'release seen'], [2, null, 'incomplete'], [3, 3, 'release seen']]);
  assert.equal(early.complete, false);

  // The app died in the second recording. In its new process recordings are counted from one again.
  const died = [
    ...life(1, { mark: markOf(1) }),
    ...life(2, { mark: markOf(2), without: ['finalized', 'releasable'] }),
    ...life(1, { mark: markOf(3), minute: 3, pid: 3111, encoder: 'e1' }),
  ];
  const restarted = caseRecorders(died, [attempt(1), attempt(2), attempt(3, '3111')]);
  assert.deepEqual(restarted.rows.map((row) => [row.pid, row.recording, row.state]), [['2852', 1, 'release seen'], ['2852', 2, 'never finalised'], ['3111', 1, 'release seen']]);
  assert.equal(restarted.complete, false);
  // The runner did not notice, and says the third was made in the old process: that process has no such recording.
  const unnoticed = caseRecorders(died, [attempt(1), attempt(2), attempt(3)]);
  assert.deepEqual([unnoticed.rows[2].recording, unnoticed.rows[2].state], [null, 'incomplete']);
  assert.equal(unnoticed.unmatched.every((event) => event.pid === '3111'), true);
  assert.equal(unnoticed.unmatched.length, 6);
  // A new activity counts from one again in the same process, and an encoder can get the identity of one that is gone.
  const again = [...life(1, { mark: markOf(1), encoder: 'same' }), ...life(1, { mark: markOf(2), minute: 2, encoder: 'same', without: ['releasable'] })];
  assert.deepEqual(caseRecorders(again, [attempt(1), attempt(2)]).rows.map((row) => row.state), ['release seen', 'no release seen']);
});

test('what a recorder from before the case still logs is told apart, and a log that lost its marks shows nothing', () => {
  const { lines, attempts } = caseOf(2, 2);
  const before = life(1);
  const late = [...before.slice(0, -2), lines[0], ...before.slice(-2), ...lines.slice(1)];
  const recorders = caseRecorders(late, attempts);
  assert.equal(recorders.complete, true, recorders.problems.join('; '));
  assert.deepEqual(recorders.earlier.map((event) => event.kind), ['finalized', 'releasable']);

  for (const lost of [lines.slice(1), lines.filter((line) => !line.includes(markOf(3))), []]) {
    const unknown = caseRecorders(lost, attempts);
    assert.equal(unknown.complete, false);
    assert.equal(unknown.rows.length, 2, 'the attempts stay two');
    assert.ok(unknown.rows.every((row) => row.state === 'incomplete'));
    assert.match(unknown.problems[0], /the marks of the attempts are not all in the log/);
  }
});

test('that a recorder was kept is said only of one process, from two complete snapshots', () => {
  const { lines, attempts } = caseOf(1, 2, { 2: { without: ['releasable'] } });
  const recorders = caseRecorders(lines, attempts);
  const grown = { ...steadyState, threads: 96, fileDescriptors: 309 };
  const judged = (before, end) => judgeReleases(recorders, [steadyState, before], end).missing[0];

  assert.deepEqual([judged(steadyState, grown).state, judged(steadyState, grown).raw.threads, judged(steadyState, grown).raw.fileDescriptors], ['kept', 2, 10]);
  assert.deepEqual(judged(steadyState, grown).adjusted, { threads: 2, fileDescriptors: 10, sharedMemoryRegions: 0 });
  assert.equal(judged(steadyState, { ...steadyState, threads: 95, fileDescriptors: 309 }).state, 'no release seen');
  assert.equal(judged(steadyState, { ...steadyState, threads: 96, fileDescriptors: 308 }).state, 'no release seen');
  // The ten descriptors are fences: they are measured, and are not what this goes by.
  assert.deepEqual([judged(steadyState, { ...grown, syncFiles: 30 }).state, judged(steadyState, { ...grown, syncFiles: 30 }).raw.fileDescriptors, judged(steadyState, { ...grown, syncFiles: 30 }).adjusted.fileDescriptors], ['no release seen', 10, 0]);

  // Another process, whatever it holds.
  const other = judged(steadyState, { ...grown, pid: '3111' });
  assert.equal(other.state, 'no release seen');
  assert.equal(other.adjusted, null);
  assert.deepEqual(other.notComparable, ['the snapshots are of two processes, 2852 and 3111']);
  assert.deepEqual(judged({ ...steadyState, pid: '3111' }, { ...grown, pid: '3111' }).notComparable, ['the recording was made in process 2852']);
  // Snapshots that are missing or incomplete.
  assert.equal(judged(null, grown).state, 'no release seen');
  assert.equal(judged(steadyState, null).state, 'no release seen');
  assert.equal(judged(steadyState, { ...grown, cameraClients: null }).state, 'no release seen');
  assert.deepEqual(judged(steadyState, { ...grown, unreadable: ['its mappings'], messageQueueRegions: null }).notComparable, ['the second snapshot is incomplete: its mappings, no messageQueueRegions']);
  // Nor is it said of a recording the log knows too little about.
  const half = caseOf(1, 2, { 2: { without: ['created', 'releasable'] } });
  assert.equal(judgeReleases(caseRecorders(half.lines, half.attempts), [steadyState, steadyState], grown).missing[0].state, 'incomplete');
});

test('growth is not judged from incomplete evidence, and nothing passes on it', () => {
  const incomplete = (first, second, made) => judgeResourceGrowth(first, second, 10, made);
  for (const [name, verdict, reason] of [
    ['no snapshot', incomplete(null, steadyState), /the first snapshot is missing/],
    ['no camera dump', incomplete(steadyState, { ...steadyState, cameraClients: null, unreadable: ['the dump of the camera service'] }), /the second snapshot is incomplete: the dump of the camera service, no cameraClients/],
    ['no maps', incomplete({ ...steadyState, messageQueueRegions: null, otherSharedMemoryRegions: null }, steadyState), /the first snapshot is incomplete: no messageQueueRegions, no otherSharedMemoryRegions/],
    ['another process', incomplete(steadyState, { ...steadyState, pid: '3111' }), /two processes, 2852 and 3111/],
    ['no process', incomplete({ ...steadyState, pid: null }, { ...steadyState, pid: null }), /does not say which process/],
    ['nine recordings', incomplete(steadyState, steadyState, 9), /9 of the 10 recordings/],
  ]) {
    assert.equal(verdict.evidence, 'incomplete', name);
    assert.match(verdict.incomplete.join('; '), reason, name);
    assert.equal(verdict.rest.pass, false, name);
    assert.equal(verdict.encoder.kind, 'unknown', name);
  }
  // What could be measured is still there.
  assert.equal(incomplete(steadyState, { ...steadyState, pid: '3111', threads: 99 }).raw.threads, 5);
  assert.equal(incomplete(steadyState, { ...steadyState, cameraClients: null }).raw.cameraClients, null);
  assert.deepEqual(Object.values(rawGrowth(null, steadyState)).filter((value) => value !== null), []);
});

test('a dump that cannot be read is named and counts nothing; it does not count as none', () => {
  const end = END_OF_LIST;
  const read = {
    pid: '100',
    pidAfter: '100',
    appId: 'an.app',
    threads: `main\nC2NodeImpl\nbinder:100_1\nCameraX-core_cam\n${end}`,
    descriptors: `total 0\nlrwx------ 1 u0 u0 64 now 1 -> /dev/null\nlrwx------ 1 u0 u0 64 now 2 -> anon_inode:sync_file\nlrwx------ 1 u0 u0 64 now 3 -> /dev/ashmem0b1c2d3e-0000-1111-2222-333344445555 (deleted)\nlrwx------ 1 u0 u0 64 now 4 -> /dev/goldfish_pipe\n${end}`,
    maps: `7a00-7b00 rw-s 00000000 00:01 77 /dev/ashmem/MessageQueue (deleted)\n7c00-7d00 rw-s 00000000 00:01 78 /dev/ashmem/gralloc-1 (deleted)\n7e00-7f00 r-xp 00000000 00:01 79 /system/lib64/libc.so\n${end}`,
    camera: '== Service global info: ==\nActive Camera Clients:\n[(Camera ID: 10, Client Package Name: an.app, x)\n(Camera ID: 11, Client Package Name: an.app.test, x)]\n',
  };
  const { unreadable, threadKinds, sharedMemoryRegions, descriptorKinds, ...counts } = readProcess(read);
  assert.deepEqual(counts, { pid: '100', threads: 4, codecThreads: 1, binderThreads: 1, fileDescriptors: 4, syncFiles: 1, sharedMemoryDescriptors: 1, hostPipes: 1, messageQueueRegions: 1, otherSharedMemoryRegions: 1, cameraClients: 1 });
  assert.deepEqual(unreadable, []);
  assert.deepEqual(threadKinds, { main: 1, 'C#NodeImpl': 1, 'binder:#_#': 1, 'CameraX-core_cam': 1 });
  assert.deepEqual(sharedMemoryRegions, { MessageQueue: 1, 'gralloc-#': 1 });
  assert.equal(Object.values(descriptorKinds).reduce((sum, value) => sum + value, 0), 4);

  for (const [what, change, missing] of [
    ['the camera dump is empty', { camera: '' }, ['cameraClients']],
    ['the camera dump is an error', { camera: "Can't find service: media.camera" }, ['cameraClients']],
    ['the camera dump timed out', { camera: `${read.camera}*** SERVICE 'media.camera' DUMP TIMEOUT (10000ms) EXPIRED ***` }, ['cameraClients']],
    ['no maps', { maps: '' }, ['messageQueueRegions', 'otherSharedMemoryRegions']],
    ['maps that say no', { maps: `cat: /proc/100/maps: Permission denied\n${end}` }, ['messageQueueRegions', 'otherSharedMemoryRegions']],
    ['maps that broke off', { maps: read.maps.replace(end, '') }, ['messageQueueRegions', 'otherSharedMemoryRegions']],
    ['descriptors that broke off', { descriptors: read.descriptors.replace(end, '') }, ['fileDescriptors', 'syncFiles', 'sharedMemoryDescriptors', 'hostPipes']],
    ['no threads', { threads: end }, ['threads', 'codecThreads', 'binderThreads']],
  ]) {
    const state = readProcess({ ...read, ...change });
    assert.deepEqual(Object.keys(counts).filter((field) => state[field] === null), missing, what);
    assert.equal(state.unreadable.length, 1, what);
    assert.equal(judgeResourceGrowth(readProcess(read), state, 10).evidence, 'incomplete', what);
  }
  assert.equal(readProcess({ ...read, camera: '== Service global info: ==\nActive Camera Clients:\n[]\n' }).cameraClients, 0, 'a dump that was read and has no client says none');
  assert.match(readProcess({ ...read, pidAfter: '101' }).unreadable[0], /which was 100 before and 101 after/);
  assert.match(readProcess({ ...read, pid: null, pidAfter: null, threads: '', descriptors: '', maps: '' }).unreadable[0], /the process/);
});

test('the ledger of a whole log has every recording of every process, and every event that belongs to none', () => {
  const log = [
    `12-27 08:00:59.000 D/Recorder( 2852): VideoEncoder can be released: a.b.EncoderImpl@before`,
    ...life(1),
    ...life(2, { without: ['releasable'] }),
    ...life(3, { without: ['started', 'created', 'confirmed', 'finalized', 'releasable'] }),
    ...life(1, { pid: 9001, minute: 4 }),
    ...life(4, { minute: 5, without: ['finalized', 'releasable'] }),
    ...life(5, { minute: 6, without: ['created'] }),
  ];
  const { rows, unmatched } = recorderLedger(log);
  assert.deepEqual(rows.map((row) => [row.pid, row.recording, row.state]), [
    ['2852', 1, 'release seen'],
    ['2852', 2, 'no release seen'],
    ['2852', 3, 'no recorder'],
    ['9001', 1, 'release seen'],
    ['2852', 4, 'never finalised'],
    ['2852', 5, 'incomplete'],
  ]);
  assert.deepEqual(unmatched.map((event) => event.encoder), ['EncoderImpl@before', 'EncoderImpl@e5']);
  assert.deepEqual(recorderLedger([]), { rows: [], unmatched: [] });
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

// ---------------------------------------------------------------- REC-E09 as the runner reports it
//
// The cases below go through the two functions the runner's recordingCycles() is made of: the series
// is collected with simulated device calls (collectRecordingCycles) and reported to a case that
// keeps what it is told (reportRecordingCycles). What they hold is what a run writes into its
// results: the four checks, the known difference P1 and the notes.

const SERIES = ['before-1', 'before-2', 'before-3', ...Array.from({ length: 9 }, (_, index) => `before-${index + 4}`), 'end'];

/**
 * @param {object} how
 * @param {string[]} how.log the device log
 * @param {(which: string) => object|null} [how.holds] what the process holds at "before-1" … "before-12" (before-3 is the
 *   snapshot after the warm-up) and at "end"
 * @param {(n: number) => string} [how.marks] the mark the device writes before attempt n
 */
async function cycleCase({ log, holds = () => steadyState, marks = markOf, sdk = 36, verifiedEmulator = true }) {
  const taken = [];
  let marked = 0;
  let slept = 0;
  const observed = await collectRecordingCycles({
    snapshot: () => {
      taken.push(SERIES[taken.length] ?? 'one too many');
      return holds(taken.at(-1));
    },
    mark: () => marks(++marked),
    record: async (cycle) => ({ stop: `videoTmp_${cycle}.mp4`, good: true }),
    log: () => log,
    sleep: async (ms) => void (slept += ms),
  });
  const checks = [];
  const notes = [];
  const changed = [];
  const verdict = reportRecordingCycles({ id: 'recording-cycles', check: (check) => checks.push(check), note: (text) => notes.push(text) }, observed, { sdk, verifiedEmulator, markChanged: (id, decision) => changed.push(`${id} as ${decision}`) });
  return {
    observed,
    verdict,
    checks,
    notes,
    changed,
    taken,
    slept,
    passed: Object.fromEntries(checks.map((check) => [check.id, check.pass])),
    actual: Object.fromEntries(checks.map((check) => [check.id, check.actual])),
    labels: (checks.find((check) => check.id === 'recorders-released')?.actual.missing ?? []).map((entry) => [entry.attempt, entry.state, entry.rowEvidence, entry.retention]),
  };
}
const NOTHING_PASSES = { evidence: false, 'no-growth': false, 'encoder-threads': false, 'recorders-released': false };
const ALL_PASS = { evidence: true, 'no-growth': true, 'encoder-threads': true, 'recorders-released': true };
const twelve = (odd = {}) => caseOf(1, CYCLES.attempts, odd).lines;
const more = (growth) => Object.fromEntries(Object.entries(steadyState).map(([field, value]) => [field, field in growth ? value + growth[field] : value]));
/** The process holds `growth` more from the named snapshots on. */
const from = (first, growth) => (which) => (SERIES.indexOf(which) >= SERIES.indexOf(first) ? more(growth) : steadyState);
const unreadableMaps = { ...steadyState, unreadable: ['its mappings'], messageQueueRegions: null, otherSharedMemoryRegions: null };
/** No dependent check passed, nothing was named a known difference, and nothing was called kept. */
const assertNothingFromIt = (run, name) => {
  assert.deepEqual(run.passed, NOTHING_PASSES, name);
  assert.deepEqual(run.changed, [], `${name}: no known difference is named`);
  assert.equal(run.labels.some(([, state, , retention]) => state === 'kept' || retention === 'kept'), false, `${name}: nothing is called kept`);
  assert.equal(run.actual['no-growth'].evidence, 'incomplete', name);
  assert.equal(run.actual['encoder-threads'].kind, 'unknown', name);
  assert.equal(run.actual['recorders-released'].evidence, 'incomplete', name);
  assert.match(run.notes[0], /^the evidence is INCOMPLETE/, name);
};

test('REC-E09 control: twelve complete recordings in a steady process pass the four checks, from a snapshot before each attempt and one at the end', async () => {
  const run = await cycleCase({ log: twelve() });
  assert.deepEqual(run.checks.map((check) => check.id), ['evidence', 'no-growth', 'encoder-threads', 'recorders-released']);
  assert.deepEqual(run.passed, ALL_PASS);
  assert.deepEqual([run.changed, run.notes, run.labels], [[], [], []]);
  assert.deepEqual(run.taken, SERIES, 'thirteen snapshots, in this order');
  assert.equal(run.observed.beforeEach.length, 12);
  assert.equal(run.observed.beforeEach[CYCLES.warmUp], run.observed.warm, 'the snapshot after the warm-up is the one before the third attempt');
  assert.deepEqual(run.observed.attempts, Array.from({ length: 12 }, (_, index) => ({ mark: markOf(index + 1), pid: '2852' })));
  assert.deepEqual(run.observed.rows.map((row) => row.cycle), [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12]);
  assert.deepEqual(run.actual.evidence, { attempts: 12, intended: 12, marks: [], process: [], recorders: [], snapshots: [], resources: [], unmatched: [], ofEarlierRecorders: [] });
  assert.equal(run.slept, 3000, 'the pause after the warm-up and the one before the end; nothing to wait for');
  // The last release is waited for, and not without a bound.
  const unreleased = await cycleCase({ log: twelve({ 12: { without: ['releasable'] } }) });
  assert.equal(unreleased.slept, 9000);
  assert.deepEqual([CYCLES, P1_SEEN_ON_API], [{ attempts: 12, warmUp: 2 }, [32, 34, 36]]);
});

test('REC-E09 counterexample 1: a dump that could not be read anywhere in the series is missing evidence, and is never a count of zero', async () => {
  for (const which of SERIES) {
    const run = await cycleCase({ log: twelve(), holds: (at) => (at === which ? unreadableMaps : steadyState) });
    assertNothingFromIt(run, which);
    const name = which === 'end' ? 'the snapshot at the end' : `the snapshot before attempt ${which.split('-')[1]}${which === 'before-3' ? ' (after the warm-up)' : ''}`;
    assert.deepEqual(run.actual.evidence.snapshots, [`${name} is incomplete: its mappings, no messageQueueRegions, no otherSharedMemoryRegions`], which);
    assert.deepEqual([run.actual.evidence.marks, run.actual.evidence.process, run.actual.evidence.recorders], [[], [], []], `${which}: nothing else is missing`);
    // What was measured is still there, and what was not read is not a number.
    const measured = run.actual['no-growth'].measured;
    assert.equal(measured.threads, 0, which);
    assert.equal(measured.messageQueueRegions, which === 'before-3' || which === 'end' ? null : 0, which);
    assert.equal(run.verdict.recorders.rows.every((row) => row.state === 'release seen'), true, `${which}: the recorders themselves are all followed`);
  }
  // The one of the review: only the dump before attempt 5, with the snapshots after the warm-up and at the end read in full.
  const five = await cycleCase({ log: twelve(), holds: (at) => (at === 'before-5' ? unreadableMaps : steadyState) });
  assert.deepEqual(five.actual.evidence.resources, [], 'the two snapshots growth is measured between are complete');
  assert.deepEqual(five.passed, NOTHING_PASSES);
  // A snapshot that is not there at all.
  const none = await cycleCase({ log: twelve(), holds: (at) => (at === 'before-7' ? null : steadyState) });
  assertNothingFromIt(none, 'no snapshot');
  assert.deepEqual(none.actual.evidence.snapshots, ['the snapshot before attempt 7 is missing']);
  assert.deepEqual(none.actual.evidence.process, ['the process of attempt 7 is not known']);
  assert.match(describeGrowth(rawGrowth(steadyState, unreadableMaps)), /threads 0 .* mapped message queues not read, camera clients 0$/);
});

test('REC-E09 counterexample 2: a process that is not the same from the first attempt is not one series, however complete each recording is', async () => {
  // The one of the review: the first attempt, its events and its snapshot in 2121, everything after it in 2852.
  const run = await cycleCase({ log: twelve({ 1: { pid: 2121 } }), holds: (at) => (at === 'before-1' ? { ...steadyState, pid: '2121' } : steadyState) });
  assertNothingFromIt(run, 'first attempt');
  assert.deepEqual(run.actual.evidence.process, [
    'the attempts were made in 2 processes and are not one series: 2121 (attempt 1), 2852 (attempt 2 to 12)',
    'the snapshot at the end is of process 2852, the first attempt was made in 2121',
  ]);
  assert.equal(run.verdict.recorders.rows.every((row) => row.state === 'release seen'), true, 'each recording is complete in its own process');
  assert.deepEqual([run.actual.evidence.marks, run.actual.evidence.recorders, run.actual.evidence.snapshots, run.actual.evidence.resources], [[], [], [], []]);

  // Replaced before the last attempt, with every recording complete.
  const late = await cycleCase({ log: twelve({ 12: { pid: 3111 } }), holds: (at) => (at === 'before-12' || at === 'end' ? { ...steadyState, pid: '3111' } : steadyState) });
  assertNothingFromIt(late, 'last attempt');
  assert.match(late.actual.evidence.process[0], /2852 \(attempt 1 to 11\), 3111 \(attempt 12\)/);
  // Replaced after the last recording: only the snapshot at the end is of another process.
  const after = await cycleCase({ log: twelve(), holds: (at) => (at === 'end' ? { ...steadyState, pid: '3111' } : steadyState) });
  assertNothingFromIt(after, 'the end');
  assert.deepEqual(after.actual.evidence.process, ['the snapshot at the end is of process 3111, the first attempt was made in 2852']);
  assert.deepEqual(after.actual.evidence.resources, ['the snapshots are of two processes, 2852 and 3111']);

  // A series that was put together elsewhere, a saved one for instance: a snapshot of another process than its attempt.
  const { observed } = await cycleCase({ log: twelve() });
  const mixed = judgeRecordingCycles({ ...observed, beforeEach: observed.beforeEach.map((state, index) => (index === 6 ? { ...state, pid: '3111' } : state)) }, { sdk: 36, verifiedEmulator: true });
  assert.deepEqual(mixed.missingEvidence.process, ['the snapshot before attempt 7 is of process 3111, the attempt is said to be made in 2852']);
  assert.deepEqual([mixed.complete, mixed.checks.map((check) => check.pass), mixed.changed], [false, [false, false, false, false], []]);
});

test('REC-E09 counterexample 3: a mark that is in the log twice, shared, missing or of another run leaves the attempts ambiguous', async () => {
  const lines = twelve();
  const sentence = 'the marks of the attempts are not all in the log once, in their order: what was logged between them cannot be told apart';
  const markLine = (n) => lines.find((line) => line.endsWith(markOf(n)));
  // The one of the review: the mark of the first attempt immediately before itself. The last of the two is not taken.
  const twice = await cycleCase({ log: [markLine(1), ...lines] });
  assertNothingFromIt(twice, 'twice');
  assert.deepEqual(twice.actual.evidence.marks, [sentence, 'the mark of attempt 1 is in the log 2 times']);
  assert.equal(twice.verdict.recorders.rows.every((row) => row.state === 'incomplete' && row.recording === null), true, 'no recording is given to an attempt');
  assert.equal(twice.actual.evidence.unmatched.length, 72, 'and every event is kept, as belonging to none');
  assert.deepEqual(twice.labels.map(([, state, rowEvidence, retention]) => [state, rowEvidence, retention]), Array.from({ length: 12 }, () => ['incomplete', 'incomplete', 'not judged']));

  for (const [name, log, problem] of [
    ['a later mark again, behind two more recordings', [...lines.slice(0, 49), markLine(5), ...lines.slice(49)], 'the mark of attempt 5 is in the log 2 times'],
    ['a mark of this number from long before the case', [markLine(9), ...life(40, { minute: 0 }), ...lines], 'the mark of attempt 9 is in the log 2 times'],
    ['a mark the log has lost', lines.filter((line) => line !== markLine(7)), 'the mark of attempt 7 is not in the log'],
  ]) {
    const run = await cycleCase({ log });
    assertNothingFromIt(run, name);
    assert.deepEqual(run.actual.evidence.marks, [sentence, problem], name);
  }
  // The device gave two attempts the same mark.
  const shared = await cycleCase({ log: lines, marks: (n) => markOf(n === 4 ? 3 : n) });
  assertNothingFromIt(shared, 'shared');
  assert.deepEqual(shared.actual.evidence.marks, [sentence, 'attempts 3 and 4 have the same mark']);
  // Marks in the wrong order.
  const swapped = await cycleCase({ log: lines, marks: (n) => markOf(n === 4 ? 5 : n === 5 ? 4 : n) });
  assert.deepEqual(swapped.actual.evidence.marks, [sentence, 'the marks are not in the log in the order of the attempts']);
  assertNothingFromIt(swapped, 'swapped');

  // A mark of another run among the attempts: the recordings are followed, and the case is not judged by them.
  const foreign = markLine(6).replace(markOf(6), 'runner-mark-99-1');
  const among = await cycleCase({ log: [...lines.slice(0, 30), foreign, ...lines.slice(30)] });
  assertNothingFromIt(among, 'among');
  assert.deepEqual(among.actual.evidence.marks, ['1 mark(s) of another run are in the log among the attempts (runner-mark-99-1)']);
  assert.equal(among.verdict.recorders.rows.every((row) => row.state === 'release seen'), true);
  // Before the first attempt it is an earlier run's, and nothing of this case.
  assert.deepEqual((await cycleCase({ log: [foreign, ...lines] })).passed, ALL_PASS);
});

test('REC-E09 counterexample 4: a recording the log knows too little about lets nothing pass, names no P1 and calls nothing kept', async () => {
  const half = { 5: { without: ['created', 'releasable'] } };
  // 4a: recording 5 without the creation of its encoder and without its release; Start and Finalize are there.
  const steady = await cycleCase({ log: twelve(half) });
  assertNothingFromIt(steady, '4a');
  assert.deepEqual(steady.actual.evidence.recorders, ['attempt 5 (recording #5): the creation of the video encoder is not in the log']);
  assert.deepEqual(steady.actual.evidence.resources, [], 'ten recordings were made and finalised between two complete snapshots: growth alone would have been judged');
  assert.deepEqual(steady.labels, [[5, 'incomplete', 'incomplete', 'not judged']]);
  assert.deepEqual([steady.actual['recorders-released'].releaseNotSeen, steady.actual['recorders-released'].evidenceMissing], [[], [5]]);
  assert.equal(steady.actual['no-growth'].measured.threads, 0, 'what was measured is reported');
  assert.equal(steady.actual['no-growth'].withoutTheNamed.pass, false);

  // 4b: the same with ten more threads named like an encoder node at the end. With all twelve recordings followed that is P1.
  const tenThreads = from('end', { threads: 10, codecThreads: 10 });
  const named = await cycleCase({ log: twelve(), holds: tenThreads });
  assert.deepEqual(named.changed, ['recording-cycles/encoder-threads as P1']);
  assert.equal(named.actual['encoder-threads'].kind, 'one-for-each-recording');
  const unnamed = await cycleCase({ log: twelve(half), holds: tenThreads });
  assertNothingFromIt(unnamed, '4b');
  assert.equal(unnamed.actual['encoder-threads'].threads, 10, 'the count is reported, and is of no kind');
  assert.equal(unnamed.notes.some((note) => note.startsWith('P1')), false);

  // 4c: recording 6 without its release as well, and +6 threads and +100 descriptors at the end.
  const two = await cycleCase({ log: twelve({ ...half, 6: { without: ['releasable'] } }), holds: from('end', { threads: 6, fileDescriptors: 100 }) });
  assertNothingFromIt(two, '4c');
  assert.deepEqual(two.labels, [
    [5, 'incomplete', 'incomplete', 'not judged'],
    [6, 'no release seen', 'complete', 'not judged'],
  ]);
  assert.deepEqual([two.actual['recorders-released'].releaseNotSeen, two.actual['recorders-released'].evidenceMissing], [[6], [5]], 'a missing release and missing evidence are told apart');
  const six = two.actual['recorders-released'].missing[1];
  assert.deepEqual(six.notJudged, ['the evidence of the case is incomplete']);
  assert.deepEqual([six.raw.threads, six.raw.fileDescriptors, six.atThatRecording.raw.threads, six.atThatRecording.raw.fileDescriptors], [6, 100, 0, 0], 'measured, and not put down to it');
  const p4 = two.notes.find((note) => note.startsWith('P4'));
  assert.match(p4, /recording #6 \(finalised 08:06:03\.183; retention not judged: the evidence of the case is incomplete; measured at that recording: 0 threads and 0 descriptors, without the named ones 0 and 0; from before it to the end: 6 threads and 100 descriptors, without the named ones 6 and 100\)/);
  assert.doesNotMatch(p4, /#5|; kept;/);
});

test('REC-E09: a release that is not seen in complete data fails strictly (P4); "kept" needs the growth at that recording and in every later snapshot', async () => {
  const unseen = twelve({ 6: { without: ['releasable'] } });
  const growth = { threads: 6, fileDescriptors: 100 };
  // It came with recording 6 and stayed.
  const kept = await cycleCase({ log: unseen, holds: from('before-7', growth) });
  assert.deepEqual(kept.passed, { evidence: true, 'no-growth': false, 'encoder-threads': true, 'recorders-released': false }, 'complete evidence of a failure');
  assert.deepEqual(kept.labels, [[6, 'kept', 'complete', 'kept']]);
  const entry = kept.actual['recorders-released'].missing[0];
  assert.deepEqual([entry.atThatRecording.adjusted, entry.lowestSince, entry.adjusted], [{ threads: 6, fileDescriptors: 100, sharedMemoryRegions: 0 }, { threads: 6, fileDescriptors: 100 }, { threads: 6, fileDescriptors: 100, sharedMemoryRegions: 0 }]);
  assert.deepEqual([kept.actual['recorders-released'].releaseNotSeen, kept.actual['recorders-released'].evidenceMissing, kept.actual['recorders-released'].seen], [[6], [], 11]);
  assert.match(kept.notes[0], /^P4: no release was seen for recording #6 \(finalised 08:06:03\.183; kept; measured at that recording: 6 threads and 100 descriptors/);
  assert.deepEqual(kept.changed, []);

  // First seen at the end: it is measured, and is not put down to recording 6.
  const later = await cycleCase({ log: unseen, holds: from('end', growth) });
  assert.deepEqual(later.labels, [[6, 'no release seen', 'complete', 'not measured']]);
  assert.deepEqual(later.passed, { evidence: true, 'no-growth': false, 'encoder-threads': true, 'recorders-released': false });
  assert.match(later.notes[0], /not measured as kept; measured at that recording: 0 threads and 0 descriptors.*from before it to the end: 6 threads and 100 descriptors/);
  // First seen two recordings later.
  assert.deepEqual((await cycleCase({ log: unseen, holds: from('before-9', growth) })).labels, [[6, 'no release seen', 'complete', 'not measured']]);
  // It came with the recording and was gone three recordings later.
  const gone = await cycleCase({ log: unseen, holds: (at) => (['before-7', 'before-8', 'before-9'].includes(at) ? more(growth) : steadyState) });
  assert.deepEqual(gone.labels, [[6, 'no release seen', 'complete', 'not measured']]);
  assert.deepEqual(gone.actual['recorders-released'].missing[0].lowestSince, { threads: 0, fileDescriptors: 0 });
  assert.deepEqual(gone.passed, { evidence: true, 'no-growth': true, 'encoder-threads': true, 'recorders-released': false }, 'the missing release fails on its own');
  // It came with the recording, was gone in between and is there again at the end: what the end holds is not shown to be what came.
  const dipped = await cycleCase({ log: unseen, holds: (at) => (at === 'before-9' ? steadyState : from('before-7', growth)(at)) });
  assert.deepEqual(dipped.labels, [[6, 'no release seen', 'complete', 'not measured']]);
  const dip = dipped.actual['recorders-released'].missing[0];
  assert.deepEqual([dip.atThatRecording.adjusted.threads, dip.adjusted.threads, dip.lowestSince], [6, 6, { threads: 0, fileDescriptors: 0 }]);
  // The limits are the ones of before: two threads and ten descriptors, without those counted by name.
  assert.deepEqual((await cycleCase({ log: unseen, holds: from('before-7', { threads: 2, fileDescriptors: 10 }) })).labels, [[6, 'kept', 'complete', 'kept']]);
  assert.deepEqual((await cycleCase({ log: unseen, holds: from('before-7', { threads: 1, fileDescriptors: 10 }) })).labels, [[6, 'no release seen', 'complete', 'not measured']]);
  assert.deepEqual((await cycleCase({ log: unseen, holds: from('before-7', { threads: 6, fileDescriptors: 100, syncFiles: 100 }) })).labels, [[6, 'no release seen', 'complete', 'not measured']]);
  // The last attempt has the end as its next snapshot.
  assert.deepEqual((await cycleCase({ log: twelve({ 12: { without: ['releasable'] } }), holds: from('end', growth) })).labels, [[12, 'kept', 'complete', 'kept']]);
  // Two of them, each with its own step.
  const both = await cycleCase({ log: twelve({ 6: { without: ['releasable'] }, 9: { without: ['releasable'] } }), holds: (at) => (SERIES.indexOf(at) >= SERIES.indexOf('before-10') ? more({ threads: 12, fileDescriptors: 200 }) : SERIES.indexOf(at) >= SERIES.indexOf('before-7') ? more(growth) : steadyState) });
  assert.deepEqual(both.labels, [[6, 'kept', 'complete', 'kept'], [9, 'kept', 'complete', 'kept']]);
  // A snapshot of the series that could not be read: the release is still missing, and nothing is called kept.
  const blind = await cycleCase({ log: unseen, holds: (at) => (at === 'before-9' ? unreadableMaps : from('before-7', growth)(at)) });
  assertNothingFromIt(blind, 'blind');
  assert.deepEqual(blind.labels, [[6, 'no release seen', 'complete', 'not judged']]);
  assert.deepEqual(blind.actual['recorders-released'].missing[0].notJudged, ['the evidence of the case is incomplete', 'the snapshots before and after it cannot all be compared']);

  // The release line alone proves nothing about what stays: with every line there, the same growth still fails.
  const released = await cycleCase({ log: twelve(), holds: from('before-7', growth) });
  assert.deepEqual(released.passed, { evidence: true, 'no-growth': false, 'encoder-threads': true, 'recorders-released': true });
});

test('REC-E09: P1 is named only on complete evidence, for exactly one thread a recording, on a verified emulator of an image it was seen on', async () => {
  const tenThreads = from('end', { threads: 10, codecThreads: 10 });
  const p1 = await cycleCase({ log: twelve(), holds: tenThreads, sdk: 34 });
  assert.deepEqual(p1.changed, ['recording-cycles/encoder-threads as P1']);
  assert.deepEqual(p1.passed, { evidence: true, 'no-growth': true, 'encoder-threads': false, 'recorders-released': true }, 'named, and never passed');
  assert.match(p1.notes[0], /^P1: 10 thread\(s\) named like an encoder node, .* The names say what the threads are called, not whose they are\. What else grew is judged in recording-cycles\/no-growth$/);
  assert.equal(p1.verdict.p1, true);
  for (const [name, how] of [
    ['an image it was not seen on', { holds: tenThreads, sdk: 35 }],
    ['an API level that is not known', { holds: tenThreads, sdk: null }],
    ['a device that was not verified to be an emulator', { holds: tenThreads, verifiedEmulator: false }],
    ['nine threads', { holds: from('end', { threads: 9, codecThreads: 9 }) }],
    ['eleven threads', { holds: from('end', { threads: 11, codecThreads: 11 }) }],
    ['ten threads and fences beyond them', { holds: from('end', { threads: 10, codecThreads: 10, fileDescriptors: 25, syncFiles: 25 }) }],
  ]) {
    const run = await cycleCase({ log: twelve(), ...how });
    assert.deepEqual(run.changed, [], name);
    assert.equal(run.passed['encoder-threads'], false, name);
    assert.equal(run.passed.evidence, true, name);
  }
  // Every kind of missing evidence, with the signature of P1 in the counts.
  for (const [name, how] of [
    ['an unreadable dump', { log: twelve(), holds: (at) => (at === 'before-5' ? unreadableMaps : tenThreads(at)) }],
    ['two processes', { log: twelve({ 1: { pid: 2121 } }), holds: (at) => (at === 'before-1' ? { ...steadyState, pid: '2121' } : tenThreads(at)) }],
    ['a mark twice', { log: [twelve()[0], ...twelve()], holds: tenThreads }],
    ['a recording without its Finalize', { log: twelve({ 8: { without: ['finalized', 'releasable'] } }), holds: tenThreads }],
    ['a second encoder', { log: [...twelve(), life(13, { minute: 12 })[2]], holds: tenThreads }],
  ]) {
    const run = await cycleCase(how);
    assertNothingFromIt(run, name);
    assert.equal(run.actual['encoder-threads'].threads, 10, name);
  }
  // A missing release is not missing evidence: P1 is about the counts, and the release fails beside it.
  const beside = await cycleCase({ log: twelve({ 6: { without: ['releasable'] } }), holds: tenThreads });
  assert.deepEqual([beside.changed, beside.passed['recorders-released'], beside.passed.evidence], [['recording-cycles/encoder-threads as P1'], false, true]);
});

test('REC-E09: the case intends twelve attempts, and the first two recordings are reported apart from the ten that are judged', async () => {
  const { lines, attempts } = caseOf(1, 12);
  const eleven = judgeRecordingCycles({ lines: lines.slice(0, lines.indexOf(lines.find((line) => line.endsWith(markOf(12))))), attempts: attempts.slice(0, 11), beforeEach: steadyFor(11), end: steadyState }, { sdk: 36, verifiedEmulator: true });
  assert.equal(eleven.complete, false);
  assert.deepEqual(eleven.missingEvidence.attempts, ['11 attempts were made, the case intends 12']);
  assert.deepEqual(eleven.missingEvidence.snapshots, ['the snapshot before attempt 12 is missing']);
  assert.deepEqual(eleven.missingEvidence.resources, ['9 of the 10 recordings between the snapshots are known to have been made and finalised']);
  assert.deepEqual(eleven.checks.map((check) => check.pass), [false, false, false, false]);
  assert.deepEqual(judgeRecordingCycles({ lines: [], attempts: [], beforeEach: [], end: null }).checks.map((check) => check.pass), [false, false, false, false], 'nothing at all is no evidence');

  // What the first recording of a process brings is measured, and is not what is judged.
  const cold = { ...steadyState, threads: 71, codecThreads: 0, fileDescriptors: 275 };
  const run = await cycleCase({ log: twelve(), holds: (at) => (at === 'before-1' ? cold : steadyState) });
  assert.deepEqual(run.passed, ALL_PASS);
  assert.deepEqual([run.verdict.early.threads, run.verdict.early.codecThreads, run.verdict.early.fileDescriptors], [23, 2, 24]);
  assert.deepEqual([run.verdict.growth.raw.threads, run.verdict.growth.raw.fileDescriptors], [0, 0]);
});
