// What the Android backend logged about video recordings, read into what was settled natively.
//
// A promise in the page says how a call ended for the page. It does not say how often the plugin
// settled it, or which recording answered it. The controller logs every settlement it makes, one
// line each, before it makes it; these functions count those lines and compare them with the calls
// the runner made in the same stretch of the log.

/** A path the plugin hands out: a file of its own in the app's cache directory. */
export const VIDEO_PATH = /^\/data\/(?:user\/\d+|data)\/[^/]+\/cache\/(videoTmp(?:_\d+)?\.mp4)$/;

export const fileNameOf = (path) => VIDEO_PATH.exec(String(path ?? ''))?.[1] ?? null;

const after = (line, marker) => line.slice(line.indexOf(marker) + marker.length).trim();

/**
 * @param {string[]} lines the backend's log lines of one stretch, oldest first
 * @returns {{
 *   recordings: Array<{ id: number, audio: boolean|null, withFlash: boolean|null, maxDurationMs: number|null, states: string[],
 *     set: Array<Record<string, string>>, recorderStarts: number, startEvents: number, startResolved: number, startRejected: string[],
 *     stopRequested: string[], finalize: Array<{ error: string, durationMs: number, bytes: number, audioState: number, file: string }>,
 *     ended: Array<{ in: string, file: string|null, error: string|null, retained: boolean }>, light: string[], replaced: string[] }>,
 *   starts: { resolved: number[], rejected: Array<{ id: number|null, error: string }> },
 *   stops: { resolved: string[], rejected: string[] },
 *   collected: string[], idleRestores: number, idleDeferred: number, late: string[] }}
 */
export function recordingStory(lines) {
  const byId = new Map();
  const of = (id) => {
    if (!byId.has(id)) {
      byId.set(id, { id, audio: null, withFlash: null, maxDurationMs: null, states: [], set: [], recorderStarts: 0, startEvents: 0, startResolved: 0, startRejected: [], stopRequested: [], finalize: [], ended: [], light: [], replaced: [] });
    }
    return byId.get(id);
  };
  const story = { recordings: [], starts: { resolved: [], rejected: [] }, stops: { resolved: [], rejected: [] }, collected: [], idleRestores: 0, idleDeferred: 0, late: [] };
  for (const line of lines) {
    let match;
    if ((match = /recording #(\d+) accepted audio=(true|false) withFlash=(true|false) maxDurationMs=(\d+)/.exec(line))) {
      Object.assign(of(Number(match[1])), { audio: match[2] === 'true', withFlash: match[3] === 'true', maxDurationMs: Number(match[4]) });
    } else if ((match = /recording #(\d+) (IDLE|AWAITING_PERMISSION|PREPARING|STARTING|RECORDING|FINALIZING)\s*$/.exec(line))) {
      of(Number(match[1])).states.push(match[2]);
    } else if ((match = /recording set g=(\d+) recording=(\d+) (.*)$/.exec(line))) {
      const set = { g: match[1] };
      for (const field of match[3].matchAll(/(\w+)=((?:\([^)]*\)-\([^)]*\))|\S+)/g)) {
        set[field[1]] = field[2];
      }
      of(Number(match[2])).set.push(set);
    } else if ((match = /recorder started for recording #(\d+) /.exec(line))) {
      of(Number(match[1])).recorderStarts++;
    } else if ((match = /recorder: Start of recording #(\d+)/.exec(line))) {
      of(Number(match[1])).startEvents++;
    } else if ((match = /recording #(\d+) start resolved/.exec(line))) {
      of(Number(match[1])).startResolved++;
      story.starts.resolved.push(Number(match[1]));
    } else if ((match = /recording: start #(\d+) rejected: (.*)$/.exec(line))) {
      of(Number(match[1])).startRejected.push(match[2].trim());
      story.starts.rejected.push({ id: Number(match[1]), error: match[2].trim() });
    } else if (line.includes('recording: start rejected: ')) {
      story.starts.rejected.push({ id: null, error: after(line, 'recording: start rejected: ') });
    } else if ((match = /recording #(\d+) stop requested \(([^)]*)\)/.exec(line))) {
      of(Number(match[1])).stopRequested.push(match[2]);
    } else if ((match = /recorder: Finalize of recording #(\d+) error=(\w+).* durationMs=(-?\d+) bytes=(-?\d+) audioState=(-?\d+) file=(\S+)/.exec(line))) {
      of(Number(match[1])).finalize.push({ error: match[2], durationMs: Number(match[3]), bytes: Number(match[4]), audioState: Number(match[5]), file: match[6] });
    } else if ((match = /recording #(\d+) finalised late/.exec(line))) {
      story.late.push(after(line, `recording #${match[1]} `));
    } else if ((match = /recording #(\d+) ended in (\w+) (.*)$/.exec(line))) {
      const rest = match[3].trim();
      const file = /^outcome=file (\S+)/.exec(rest)?.[1] ?? null;
      const error = /^outcome=error "(.*)"(?: \(retained\))?$/.exec(rest)?.[1] ?? null;
      of(Number(match[1])).ended.push({ in: match[2], file, error, retained: / \(retained\)$/.test(rest) });
    } else if ((match = /recording #(\d+) replaces an outcome that was not collected: (.*)$/.exec(line))) {
      of(Number(match[1])).replaced.push(match[2].trim());
    } else if ((match = /recording #(\d+): ((?:no light|light requested|light released|the torch is the flash mode already).*)$/.exec(line))) {
      of(Number(match[1])).light.push(match[2].trim());
    } else if (line.includes('recording: the retained outcome is collected: ')) {
      story.collected.push(after(line, 'recording: the retained outcome is collected: '));
    } else if (line.includes('recording: stop resolved ')) {
      story.stops.resolved.push(after(line, 'recording: stop resolved '));
    } else if (line.includes('recording: stop rejected: ')) {
      story.stops.rejected.push(after(line, 'recording: stop rejected: '));
    } else if (line.includes('recording ended: binding the idle use cases')) {
      story.idleRestores++;
    } else if (line.includes('idle use cases deferred: a capture is in flight')) {
      story.idleDeferred++;
    }
  }
  story.recordings = [...byId.values()].sort((a, b) => a.id - b.id);
  return story;
}

const sorted = (values) => [...values].sort();
const sameList = (a, b) => a.length === b.length && sorted(a).every((value, index) => value === sorted(b)[index]);

/**
 * Compares what the page saw with what the plugin settled, for the calls of one stretch of the log.
 *
 * @param {ReturnType<typeof recordingStory>} story
 * @param {{ starts: Array<{ outcome: string, error?: string|null }>, stops: Array<{ outcome: string, error?: string|null, path?: string|null }> }} calls
 *   every startRecordVideo() and stopRecordVideo() made in that stretch, as the page saw them end
 * @returns {{ pass: boolean, problems: string[], native: object, page: object }}
 */
export function judgeSettlements(story, calls) {
  const problems = [];
  const page = {
    startsResolved: calls.starts.filter((call) => call.outcome === 'resolved').length,
    startsRejected: calls.starts.filter((call) => call.outcome === 'rejected').map((call) => call.error ?? ''),
    startsUnsettled: calls.starts.filter((call) => call.outcome !== 'resolved' && call.outcome !== 'rejected').length,
    stopsResolved: calls.stops.filter((call) => call.outcome === 'resolved').map((call) => fileNameOf(call.path) ?? String(call.path)),
    stopsRejected: calls.stops.filter((call) => call.outcome === 'rejected').map((call) => call.error ?? ''),
    stopsUnsettled: calls.stops.filter((call) => call.outcome !== 'resolved' && call.outcome !== 'rejected').length,
  };
  const native = {
    startsResolved: story.starts.resolved.length,
    startsRejected: story.starts.rejected.map((entry) => entry.error),
    stopsResolved: story.stops.resolved,
    stopsRejected: story.stops.rejected,
  };
  if (page.startsUnsettled > 0 || page.stopsUnsettled > 0) {
    problems.push(`${page.startsUnsettled} start(s) and ${page.stopsUnsettled} stop(s) did not settle in the page`);
  }
  if (native.startsResolved !== page.startsResolved) {
    problems.push(`the plugin resolved ${native.startsResolved} start(s), the page saw ${page.startsResolved}`);
  }
  if (!sameList(native.startsRejected, page.startsRejected)) {
    problems.push(`the plugin rejected ${native.startsRejected.length} start(s), the page saw ${page.startsRejected.length}, or with other messages`);
  }
  if (!sameList(native.stopsResolved, page.stopsResolved)) {
    problems.push(`the plugin resolved ${native.stopsResolved.length} stop(s), the page saw ${page.stopsResolved.length}, or with other files`);
  }
  if (!sameList(native.stopsRejected, page.stopsRejected)) {
    problems.push(`the plugin rejected ${native.stopsRejected.length} stop(s), the page saw ${page.stopsRejected.length}, or with other messages`);
  }
  for (const recording of story.recordings) {
    const settled = recording.startResolved + recording.startRejected.length;
    if (recording.audio !== null && settled !== 1) {
      problems.push(`recording #${recording.id}: its start was settled ${settled} times`);
    }
    if (recording.ended.length > 1) {
      problems.push(`recording #${recording.id} ended ${recording.ended.length} times`);
    }
    if (recording.startResolved > 0 && recording.startEvents !== 1) {
      problems.push(`recording #${recording.id}: its start resolved with ${recording.startEvents} Start event(s) of the recorder`);
    }
    if (recording.finalize.length > 1) {
      problems.push(`recording #${recording.id}: the recorder finalised it ${recording.finalize.length} times`);
    }
  }
  const handedOut = [...native.stopsResolved];
  if (new Set(handedOut).size !== handedOut.length) {
    problems.push(`a file was handed out more than once: ${handedOut.join(', ')}`);
  }
  return { pass: problems.length === 0, problems, native, page };
}

/** What a recording that ended is expected to have left, from its Finalize line. */
export function describeEnd(recording) {
  const end = recording?.ended.at(-1) ?? null;
  const finalize = recording?.finalize.at(-1) ?? null;
  return { endedIn: end?.in ?? null, file: end?.file ?? null, error: end?.error ?? null, retained: end?.retained ?? null, finalize: finalize?.error ?? null, durationMs: finalize?.durationMs ?? null, bytes: finalize?.bytes ?? null, audioState: finalize?.audioState ?? null };
}

/** The thread a Codec2 encoder node runs on: "C2OMXNode" up to Android 14, "C2NodeImpl" after it. */
export const isEncoderThread = (name) => /^C2(OMXNode|NodeImpl)/.test(name);
/** A thread of the process's binder pool. The system starts them on demand, up to the pool's own limit; they never end. */
export const isBinderThread = (name) => /^binder:/i.test(name);

/**
 * What the app's process holds after a row of recordings, against what it held after the warm-up.
 *
 * Three things are told apart.
 *
 * The plugin's, CameraX's and the app's own threads and descriptors must not grow with the number
 * of recordings.
 *
 * The platform's encoder is counted on its own: on the Android images tried, a MediaCodec encoder
 * that was reset, configured again with its persistent input surface and released without another
 * start - which is what CameraX's recorder does with its encoder when a recording has ended -
 * stays in the process: the thread of its node (isEncoderThread), its fences (sync_file
 * descriptors), the shared memory of its buffer pool's message queues (ashmem descriptors, mapped
 * under the name "MessageQueue") and, on an emulator, the pipe to the host that such a thread
 * opened (/dev/goldfish_pipe). That is reproduced with a bare MediaCodec and no camera (the
 * CodecThreadProbe of the stage 3C evidence). It is reported as a known difference (P1) only when
 * it is that, and all of it: there is at least one such thread and at most one for each recording,
 * and whatever else grew is no more than those threads account for - two fences, two descriptors of
 * shared memory and two pipes each, and three mapped message queues for each descriptor of shared
 * memory, which is what was seen on every image. Growth of any of these without the thread that
 * would explain it, or beyond it, fails and is named. "Nothing" means nothing of any kind: a few
 * descriptors and mappings come and go with the camera's own streams, and no more is excused.
 *
 * The binder pool is the system's: it is reported, and is not counted as the plugin's as long as
 * it stays a pool (at most 32 threads).
 *
 * A descriptor of shared memory says only "/dev/ashmem"; whose it is, is read from the names of
 * the mappings. Shared memory under any other name than "MessageQueue" is the app's own: the
 * WebView takes and returns blocks of it while a recording runs. In every measured step the
 * descriptors grew by a third of the queues' mappings and by the other mappings, to within three:
 * a descriptor and its mapping are not always seen in the same moment. So the queues' own
 * descriptors are taken to lie between the count itself and the count without the app's blocks,
 * and a block the WebView returned neither hides one that the encoder kept nor stands for it.
 *
 * @param {{ threads: number, codecThreads: number, binderThreads: number, fileDescriptors: number, syncFiles: number,
 *   sharedMemoryDescriptors: number, hostPipes: number, messageQueueRegions: number, otherSharedMemoryRegions: number,
 *   cameraClients: number, pid: string|null }} warm
 * @param {typeof warm} end
 * @param {number} recordings how many recordings were made between the two
 * @returns {{ own: { pass: boolean, threads: number, binderThreads: number, fileDescriptors: number, sharedMemoryRegions: number, cameraClients: number, sameProcess: boolean },
 *   encoder: { kind: 'none'|'one-for-each-recording'|'more', threads: number, syncFiles: number, sharedMemoryDescriptors: number, messageQueueRegions: number, hostPipes: number, unexplained: string[] } }}
 *   `own.threads` leaves out the encoder's and the binder pool's; `own.fileDescriptors` leaves out the
 *   fences, the shared memory and the host pipes, which the encoder part counts;
 *   `own.sharedMemoryRegions` is the growth of the mappings that are not message queues;
 *   `encoder.unexplained` names what makes `kind` "more"
 */
export function judgeResourceGrowth(warm, end, recordings) {
  const fields = ['threads', 'codecThreads', 'binderThreads', 'fileDescriptors', 'syncFiles', 'sharedMemoryDescriptors', 'hostPipes', 'messageQueueRegions', 'otherSharedMemoryRegions', 'cameraClients'];
  const readable = [warm, end].every((state) => !!state && fields.every((field) => Number.isInteger(state[field])));
  if (!readable) {
    return {
      own: { pass: false, threads: NaN, binderThreads: NaN, fileDescriptors: NaN, sharedMemoryRegions: NaN, cameraClients: NaN, sameProcess: false },
      encoder: { kind: 'more', threads: NaN, syncFiles: NaN, sharedMemoryDescriptors: NaN, messageQueueRegions: NaN, hostPipes: NaN, unexplained: ['a snapshot that is missing or incomplete cannot be judged'] },
    };
  }
  const grown = (field) => end[field] - warm[field];
  const sameProcess = warm.pid !== null && warm.pid === end.pid;
  const codecThreads = grown('codecThreads');
  const binderThreads = grown('binderThreads');
  const syncFiles = grown('syncFiles');
  const sharedMemoryDescriptors = grown('sharedMemoryDescriptors');
  const hostPipes = grown('hostPipes');
  const messageQueueRegions = grown('messageQueueRegions');
  const threads = grown('threads') - codecThreads - binderThreads;
  const fileDescriptors = grown('fileDescriptors') - syncFiles - sharedMemoryDescriptors - hostPipes;
  const sharedMemoryRegions = grown('otherSharedMemoryRegions');
  const cameraClients = grown('cameraClients');
  // Descriptors come and go with the camera's own streams, and each one of shared memory brings
  // the mappings of its queues.
  const FEW = 4;
  const QUEUES_EACH = 3;
  const [atLeast, atMost] = [sharedMemoryDescriptors, sharedMemoryDescriptors - sharedMemoryRegions].sort((a, b) => a - b);
  const steady = syncFiles <= FEW && atMost <= FEW && hostPipes <= FEW && messageQueueRegions <= FEW * QUEUES_EACH;
  const allowed = 2 * Math.max(0, codecThreads) + FEW;
  const unexplained = [];
  if (codecThreads > recordings) {
    unexplained.push(`${codecThreads} encoder threads for ${recordings} recordings`);
  }
  if (!(codecThreads <= 0 && steady)) {
    const without = codecThreads <= 0 ? 'without an encoder thread' : `with ${codecThreads} encoder thread(s)`;
    for (const [count, what] of [
      [syncFiles, 'sync_file descriptors'],
      [atMost, 'descriptors of shared memory'],
      [hostPipes, 'pipes to the emulator\'s host'],
    ]) {
      if (count > allowed) {
        unexplained.push(`${count} ${what} ${without}`);
      }
    }
    // Both ways: mappings nobody's descriptors account for, and descriptors that are not mapped as queues.
    if (messageQueueRegions > QUEUES_EACH * Math.max(0, atMost) + FEW || messageQueueRegions < QUEUES_EACH * (atLeast - FEW)) {
      const others = sharedMemoryRegions === 0 ? '' : ` and ${sharedMemoryRegions} mappings under other names`;
      unexplained.push(`${messageQueueRegions} mappings of message queues with ${sharedMemoryDescriptors} descriptors of shared memory${others}`);
    }
    if (codecThreads <= 0 && unexplained.length === 0) {
      unexplained.push(`${messageQueueRegions} mappings of message queues ${without}`);
    }
  }
  const kind = codecThreads <= 0 && steady ? 'none' : codecThreads >= 1 && unexplained.length === 0 ? 'one-for-each-recording' : 'more';
  return {
    own: {
      // Descriptors: fewer than one for each recording, whatever the number of recordings - one each is a leak.
      pass: sameProcess && threads <= 4 && end.binderThreads <= 32 && fileDescriptors <= Math.min(8, recordings - 1) && sharedMemoryRegions <= 4 && cameraClients === 0,
      threads,
      binderThreads,
      fileDescriptors,
      sharedMemoryRegions,
      cameraClients,
      sameProcess,
    },
    encoder: { kind, threads: codecThreads, syncFiles, sharedMemoryDescriptors, messageQueueRegions, hostPipes, unexplained },
  };
}

const LOG_LINE = /^(\d\d-\d\d) (\d\d):(\d\d):(\d\d\.\d{3}) \w\/([^(]+?)\s*\(\s*(\d+)\): (.*)$/;

/**
 * What the device log says about the release of each recorder: CameraX's Recorder logs, for every
 * recording, the video encoder it created and, when it has let go of it, that the encoder "can be
 * released". A recording whose second line is missing is finding P4 of stage 3C: its encoder, audio
 * source, GL thread and buffers stayed in the process in the cases that were looked into.
 *
 * A line that is missing is an observation that is missing, and no more than that: `releases` says
 * what was seen, and `judgeReleases` holds it against what the process has.
 *
 * @param {string[]} lines lines of `logcat -v time` with the tags Recorder and CameraXPreviewSession, oldest first
 * @returns {Array<{ pid: string, encoder: string, recording: number|null, created: string, finalized: string|null, error: string|null,
 *   released: string|null, releasedAfterMs: number|null }>} one entry for each encoder, in the order they were created;
 *   `releasedAfterMs` counts from the Finalize event of the recording
 */
export function recorderReleases(lines) {
  const entries = [];
  const last = (pid, wanted) => entries.findLast((entry) => entry.pid === pid && wanted(entry)) ?? null;
  const at = new Map();
  // The encoder is created on another thread than the recorder is started on: either line may be first.
  const startedFirst = new Map();
  for (const line of lines) {
    const parts = LOG_LINE.exec(line);
    if (!parts) {
      continue;
    }
    const [, , hours, minutes, seconds, , pid, text] = parts;
    const time = `${hours}:${minutes}:${seconds}`;
    const ms = Math.round((Number(hours) * 3600 + Number(minutes) * 60 + Number(seconds)) * 1000);
    let match;
    if ((match = /VideoEncoder is created\. (\S+)/.exec(text))) {
      entries.push({ pid, encoder: match[1].split('.').at(-1), recording: startedFirst.get(pid) ?? null, created: time, finalized: null, error: null, released: null, releasedAfterMs: null });
      startedFirst.delete(pid);
    } else if ((match = /recorder started for recording #(\d+) /.exec(text))) {
      const entry = last(pid, () => true);
      if (entry && entry.recording === null) {
        entry.recording = Number(match[1]);
      } else {
        startedFirst.set(pid, Number(match[1]));
      }
    } else if ((match = /recorder: Finalize of recording #(\d+) error=(\w+)/.exec(text))) {
      const entry = last(pid, (each) => each.recording === Number(match[1]));
      if (entry && entry.finalized === null) {
        Object.assign(entry, { finalized: time, error: match[2] });
        at.set(entry, ms);
      }
    } else if ((match = /VideoEncoder can be released: (\S+)/.exec(text))) {
      const entry = last(pid, (each) => each.encoder === match[1].split('.').at(-1));
      if (entry && entry.released === null) {
        entry.released = time;
        const since = at.get(entry);
        // A day has passed since when the clock went back.
        entry.releasedAfterMs = since === undefined ? null : ms >= since ? ms - since : ms - since + 86_400_000;
      }
    }
  }
  return entries;
}

/** What the plugin, CameraX and the app hold of their own: without the encoder node, the binder pool and what belongs to them. */
const ownOf = (state) => ({
  threads: state.threads - state.codecThreads - state.binderThreads,
  fileDescriptors: state.fileDescriptors - state.syncFiles - state.sharedMemoryDescriptors - state.hostPipes,
});

/**
 * Tells a recorder that was not seen to be released from one that was kept. For each recording
 * without the release line, what the process held of its own right before the recording is compared
 * with what it holds at the end. A recording that was never finalised - its process ended first - says
 * nothing about a release either way.
 *
 * @param {ReturnType<typeof recorderReleases>} releases of the recordings that were made one after the other
 * @param {Array<object|null>} before the resources of the process before each of them, in the same order
 * @param {object|null} end the resources of the process after the last one
 * @returns {{ released: number, missing: Array<{ recording: number|null, encoder: string, finalized: string|null, state: 'kept'|'no release seen'|'never finalised',
 *   ownThreads: number|null, ownFileDescriptors: number|null }> }} `kept`: the process still has at least two threads
 *   and ten descriptors more than before that recording. A recorder set that stayed had more of both
 */
export function judgeReleases(releases, before, end) {
  const missing = [];
  releases.forEach((entry, index) => {
    if (entry.released !== null) {
      return;
    }
    const warm = before[index];
    const known = [warm, end].every((state) => !!state && ['threads', 'codecThreads', 'binderThreads', 'fileDescriptors', 'syncFiles', 'sharedMemoryDescriptors', 'hostPipes'].every((field) => Number.isInteger(state[field])));
    const ownThreads = known ? ownOf(end).threads - ownOf(warm).threads : null;
    const ownFileDescriptors = known ? ownOf(end).fileDescriptors - ownOf(warm).fileDescriptors : null;
    const kept = known && ownThreads >= 2 && ownFileDescriptors >= 10;
    missing.push({ recording: entry.recording, encoder: entry.encoder, finalized: entry.finalized, state: entry.finalized === null ? 'never finalised' : kept ? 'kept' : 'no release seen', ownThreads, ownFileDescriptors });
  });
  return { released: releases.length - missing.length, missing };
}
