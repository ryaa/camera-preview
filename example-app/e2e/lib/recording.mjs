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

/** The name of the thread a Codec2 encoder node runs on: "C2OMXNode" up to Android 14, "C2NodeImpl" after it. */
export const isEncoderThread = (name) => /^C2(OMXNode|NodeImpl)/.test(name);
/** The name of a thread of the process's binder pool. The system starts them on demand, up to the pool's own limit; they never end. */
export const isBinderThread = (name) => /^binder:/i.test(name);

/** Written by the device's shell behind a list, so that a list that broke off is told from a short one. */
export const END_OF_LIST = 'cph-end-of-list';

/**
 * The lines after a mark, oldest first; null when the mark is not in the log. A mark is the last
 * thing on its line and is compared as a whole: `…-1` is not found in `…-12`, or a case that sets
 * more than a few marks would be judged by the log after a later one.
 *
 * @param {string[]} log the log, oldest first
 * @param {string} mark
 * @returns {string[]|null}
 */
export function linesAfterMark(log, mark) {
  const at = log.findLastIndex((line) => line.trimEnd().split(/\s/).at(-1) === mark);
  return at < 0 ? null : log.slice(at + 1);
}

/** Every number a snapshot of the process has to have; one that is missing makes the snapshot unusable, not zero. */
const COUNTS = ['threads', 'codecThreads', 'binderThreads', 'fileDescriptors', 'syncFiles', 'sharedMemoryDescriptors', 'hostPipes', 'messageQueueRegions', 'otherSharedMemoryRegions', 'cameraClients'];

/**
 * What the app's process holds, counted from what the device printed about it. A dump that is
 * missing, broken off or not what it should be leaves its counts null and is named in
 * `unreadable`: nothing is counted as "none" because nothing could be read.
 *
 * @param {object} read
 * @param {string|null} read.pid the process before anything was read
 * @param {string|null} read.pidAfter the process after everything was read
 * @param {string} read.threads the names of its threads, one a line, then END_OF_LIST
 * @param {string} read.descriptors `ls -l` of its descriptors, then END_OF_LIST
 * @param {string} read.maps its mappings, then END_OF_LIST
 * @param {string} read.camera `dumpsys media.camera`
 * @param {string} read.appId
 */
export function readProcess({ pid, pidAfter, threads, descriptors, maps, camera, appId }) {
  const unreadable = [];
  const linesOf = (text, what) => {
    const lines = String(text ?? '').split('\n').map((line) => line.trim()).filter(Boolean);
    if (lines.at(-1) !== END_OF_LIST) {
      unreadable.push(what);
      return null;
    }
    return lines.slice(0, -1);
  };
  const usable = (lines, what) => {
    if (lines !== null && lines.length === 0) {
      unreadable.push(what);
      return null;
    }
    return lines;
  };
  if (!pid) {
    unreadable.push('the process');
  } else if (pid !== pidAfter) {
    unreadable.push(`the process, which was ${pid} before and ${pidAfter ?? 'gone'} after it was read`);
  }
  const names = usable(linesOf(threads, 'its threads'), 'its threads');
  const links = usable(linesOf(descriptors, 'its descriptors')?.filter((line) => line.includes(' -> ')) ?? null, 'its descriptors');
  const mapped = usable(linesOf(maps, 'its mappings')?.filter((line) => /^[0-9a-f]+-[0-9a-f]+ /.test(line)) ?? null, 'its mappings');
  const dump = String(camera ?? '');
  const cameraRead = dump.includes('Service global info') && dump.includes('Active Camera Clients') && !/DUMP TIMEOUT/.test(dump);
  if (!cameraRead) {
    unreadable.push('the dump of the camera service');
  }
  // The mappings of shared memory by the name their owner gave them: a descriptor of one says only
  // "/dev/ashmem".
  const regions = mapped?.map((line) => /\/dev\/ashmem\/(\S+)/.exec(line)?.[1]).filter(Boolean) ?? null;
  const count = (values, wanted) => (values === null ? null : values.filter(wanted).length);
  // What each one is, with its numbers taken out, so that two snapshots can be compared kind by kind.
  const tally = (values) => (values ?? []).reduce((kinds, value) => ({ ...kinds, [value]: (kinds[value] ?? 0) + 1 }), {});
  return {
    pid: pid || null,
    unreadable,
    threadKinds: tally(names?.map((name) => name.replace(/(binder:)[0-9]+_[0-9A-F]+/i, '$1#_#').replace(/[0-9]+/g, '#'))),
    sharedMemoryRegions: tally(regions?.map((name) => name.replace(/[0-9]+/g, '#'))),
    descriptorKinds: tally(links?.map((line) => line.slice(line.indexOf(' -> ') + 4).trim().replace(/[0-9a-f]{8}-[0-9a-f-]{27}/g, '<uuid>').replace(/[0-9]+/g, '#'))),
    threads: count(names, () => true),
    codecThreads: count(names, isEncoderThread),
    binderThreads: count(names, isBinderThread),
    fileDescriptors: count(links, () => true),
    syncFiles: count(links, (line) => line.includes('sync_file')),
    sharedMemoryDescriptors: count(links, (line) => line.includes('/dev/ashmem')),
    hostPipes: count(links, (line) => line.includes('/dev/goldfish_pipe')),
    messageQueueRegions: count(regions, (name) => name === 'MessageQueue'),
    otherSharedMemoryRegions: count(regions, (name) => name !== 'MessageQueue'),
    cameraClients: cameraRead ? (dump.match(new RegExp(`Client Package Name: ${appId.replace(/\./g, '\\.')}(?![\\w.])`, 'g')) ?? []).length : null,
  };
}

/** @returns {string[]} what one snapshot lacks, each as the end of a sentence about it; nothing when it was read in full and says whose it is */
function lacking(state) {
  if (!state) {
    return ['is missing'];
  }
  const problems = [];
  const without = COUNTS.filter((field) => !Number.isInteger(state[field]));
  if (without.length > 0 || state.unreadable?.length > 0) {
    problems.push(`is incomplete: ${[...(state.unreadable ?? []), ...without.map((field) => `no ${field}`)].join(', ')}`);
  }
  if (!state.pid) {
    problems.push('does not say which process it is of');
  }
  return problems;
}

/** @returns {string[]} why two snapshots cannot be compared; nothing when they can */
function incomparable(first, second) {
  const problems = [];
  for (const [which, state] of [['the first', first], ['the second', second]]) {
    lacking(state).forEach((problem) => problems.push(`${which} snapshot ${problem}`));
  }
  if (first?.pid && second?.pid && first.pid !== second.pid) {
    problems.push(`the snapshots are of two processes, ${first.pid} and ${second.pid}`);
  }
  return problems;
}

/** The measured difference of two snapshots, count by count, as it is. A count that one of them does not have is null. */
export const rawGrowth = (first, second) =>
  Object.fromEntries(COUNTS.map((field) => [field, Number.isInteger(first?.[field]) && Number.isInteger(second?.[field]) ? second[field] - first[field] : null]));

/**
 * The same difference with some names taken out: the threads named like an encoder node or like
 * the binder pool, and the descriptors of fences, of shared memory and of the emulator's host
 * pipes, which are judged on their own. A name says what a thing is called and not whose it is.
 */
const adjustedGrowth = (raw) => ({
  threads: raw.threads - raw.codecThreads - raw.binderThreads,
  fileDescriptors: raw.fileDescriptors - raw.syncFiles - raw.sharedMemoryDescriptors - raw.hostPipes,
  sharedMemoryRegions: raw.otherSharedMemoryRegions,
});

/**
 * What the app's process holds after a row of recordings, against what it held before them.
 *
 * `raw` is what was measured. `rest` is the same with the names below taken out; it must not grow
 * with the number of recordings, whoever's the threads and descriptors are.
 *
 * `encoder` is what was taken out, judged on its own: on the Android images tried, a MediaCodec
 * encoder that was reset, configured again with its persistent input surface and released without
 * another start - which is what CameraX's recorder does with its encoder when a recording has
 * ended - leaves in the process a thread with the name of its node (isEncoderThread), fences
 * (sync_file descriptors), shared memory (ashmem descriptors, mapped under the name "MessageQueue")
 * and, on an emulator, a pipe to the host (/dev/goldfish_pipe). That is reproduced with a bare
 * MediaCodec and no camera (the CodecThreadProbe of the stage 3C evidence). Growth is reported as
 * that known difference (P1) only when it is that, and all of it: there is exactly one such thread
 * for each recording, and whatever else grew is no more than those threads account for - two
 * fences, two descriptors of shared memory and two pipes each, and three mapped message queues for
 * each descriptor of shared memory, which is what was seen on every image. Fewer threads than
 * recordings are not one for each and are named as what they are; more of them, or growth of any
 * of these without the thread that would explain it, or beyond it, fails and is named. "Nothing"
 * means nothing of any kind: a few descriptors and mappings come and go with the camera's own
 * streams, and no more is excused.
 *
 * The threads with the names of the binder pool are the system's to start: they are reported, and
 * do not count as growth as long as they stay a pool (at most 32).
 *
 * A descriptor of shared memory says only "/dev/ashmem"; what it is called is read from the names
 * of the mappings. In every measured step the descriptors grew by a third of the queues' mappings
 * and by the other mappings, to within three: a descriptor and its mapping are not always seen in
 * the same moment. So the queues' own descriptors are taken to lie between the count itself and
 * the count without the other blocks, and a block that was returned neither hides one that stayed
 * nor stands for it.
 *
 * Nothing is judged from snapshots that are missing, incomplete or of two processes, nor when
 * fewer recordings were made between them than the case intended, nor when the caller knows of
 * anything else that is missing (`also`): `evidence` is "incomplete" then, `incomplete` says why,
 * neither part passes and the encoder's part is of no kind. What was measured stays in `raw`.
 *
 * @param {ReturnType<typeof readProcess>|null} warm
 * @param {ReturnType<typeof readProcess>|null} end
 * @param {number} recordings how many recordings the case intended between the two
 * @param {number} [made] how many recordings are known to have been made and finalised between them
 * @param {string[]} [also] what else makes the evidence of the case incomplete, whatever the two snapshots say
 * @returns {{ evidence: 'complete'|'incomplete', incomplete: string[], raw: Record<string, number|null>,
 *   rest: { pass: boolean, threads: number|null, binderThreads: number|null, fileDescriptors: number|null, sharedMemoryRegions: number|null, cameraClients: number|null },
 *   encoder: { kind: 'none'|'one-for-each-recording'|'fewer-than-recordings'|'more'|'unknown', threads: number|null, syncFiles: number|null, sharedMemoryDescriptors: number|null, messageQueueRegions: number|null, hostPipes: number|null, unexplained: string[] } }}
 */
export function judgeResourceGrowth(warm, end, recordings, made = recordings, also = []) {
  const incomplete = incomparable(warm, end);
  if (made !== recordings) {
    incomplete.push(`${made} of the ${recordings} recordings between the snapshots are known to have been made and finalised`);
  }
  incomplete.push(...also);
  const raw = rawGrowth(warm, end);
  const { codecThreads, binderThreads, syncFiles, sharedMemoryDescriptors, hostPipes, messageQueueRegions, cameraClients } = raw;
  if (incomplete.length > 0) {
    return {
      evidence: 'incomplete',
      incomplete,
      raw,
      rest: { pass: false, threads: null, binderThreads: null, fileDescriptors: null, sharedMemoryRegions: null, cameraClients: null },
      encoder: { kind: 'unknown', threads: codecThreads, syncFiles, sharedMemoryDescriptors, messageQueueRegions, hostPipes, unexplained: ['the evidence is incomplete'] },
    };
  }
  const { threads, fileDescriptors, sharedMemoryRegions } = adjustedGrowth(raw);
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
  let kind = 'more';
  if (codecThreads <= 0 && steady) {
    kind = 'none';
  } else if (codecThreads >= 1 && unexplained.length === 0) {
    kind = codecThreads === recordings ? 'one-for-each-recording' : 'fewer-than-recordings';
    if (kind === 'fewer-than-recordings') {
      unexplained.push(`${codecThreads} encoder thread(s) for ${recordings} recordings are not one for each`);
    }
  }
  return {
    evidence: 'complete',
    incomplete,
    raw,
    rest: {
      // Descriptors: fewer than one for each recording, whatever the number of recordings - one each is a leak.
      pass: threads <= 4 && end.binderThreads <= 32 && fileDescriptors <= Math.min(8, recordings - 1) && sharedMemoryRegions <= 4 && cameraClients === 0,
      threads,
      binderThreads,
      fileDescriptors,
      sharedMemoryRegions,
      cameraClients,
    },
    encoder: { kind, threads: codecThreads, syncFiles, sharedMemoryDescriptors, messageQueueRegions, hostPipes, unexplained },
  };
}

const LOG_LINE = /^(\d\d-\d\d) (\d\d):(\d\d):(\d\d\.\d{3}) \w\/([^(]+?)\s*\(\s*(\d+)\): (.*)$/;

const RECORDER_EVENTS = [
  ['mark', /^(\S*runner-mark-\S+)\s*$/, (match) => ({ mark: match[1] })],
  ['accepted', /^recording #(\d+) accepted /, (match) => ({ recording: Number(match[1]) })],
  ['started', /^recorder started for recording #(\d+) /, (match) => ({ recording: Number(match[1]) })],
  ['confirmed', /^recorder: Start of recording #(\d+)/, (match) => ({ recording: Number(match[1]) })],
  ['finalized', /^recorder: Finalize of recording #(\d+) error=(\w+)/, (match) => ({ recording: Number(match[1]), error: match[2] })],
  ['created', /^VideoEncoder is created\. (\S+)/, (match) => ({ encoder: match[1].split('.').at(-1) })],
  ['releasable', /^VideoEncoder can be released: (\S+)/, (match) => ({ encoder: match[1].split('.').at(-1) })],
];

/**
 * The lines about recorders, as events in the order they were logged: the backend's own about each
 * recording, and CameraX's about the video encoder it created for one and, later, that this
 * encoder "can be released".
 *
 * @param {string[]} lines lines of `logcat -v time` with the tags Recorder and CameraXPreviewSession, oldest first
 */
export function recorderEvents(lines) {
  const events = [];
  for (const line of lines) {
    const parts = LOG_LINE.exec(line);
    if (!parts) {
      continue;
    }
    const [, , hours, minutes, seconds, , pid, text] = parts;
    for (const [kind, pattern, read] of RECORDER_EVENTS) {
      const match = pattern.exec(text);
      if (match) {
        events.push({
          kind,
          pid,
          time: `${hours}:${minutes}:${seconds}`,
          ms: Math.round((Number(hours) * 3600 + Number(minutes) * 60 + Number(seconds)) * 1000),
          ...read(match),
        });
        break;
      }
    }
  }
  return events;
}

const withoutMs = (event) => Object.fromEntries(Object.entries(event).filter(([name]) => name !== 'ms'));
/** From one event to a later one, in ms; negative when the log has them the other way round. A clock that passed midnight is seen by its size. */
const elapsed = (from, to) => {
  const difference = to.ms - from.ms;
  return difference < -43_200_000 ? difference + 86_400_000 : difference;
};

/**
 * One recording, from the events of its own stretch of the log. What belongs to it is taken by the
 * process and the number of the recording, or by the process and the identity of its encoder, and
 * only from where it can be; what is missing, or there twice, is named and nothing else is taken
 * in its place.
 *
 * @param {Array<object>} events every event
 * @param {{ pid: string|null, from: number, to: number, recording?: number|null }} stretch the process, and the events between
 *   which the recording was accepted, given an encoder and started
 * @param {Set<object>} used the events that some recording has been given
 */
function followRecording(events, { pid, from, to, recording = null }, used) {
  const problems = [];
  const row = { pid, recording: null, encoder: null, accepted: null, created: null, started: null, confirmed: null, finalized: null, error: null, releasable: null, releasableAfterMs: null, state: 'incomplete', problems };
  const within = events.slice(from, to).filter((event) => event.pid === pid);
  const one = (found, what) => {
    found.forEach((event) => used.add(event));
    if (found.length === 1) {
      return found[0];
    }
    problems.push(found.length === 0 ? `${what} is not in the log` : `${what} is in the log ${found.length} times`);
    return null;
  };
  const accepted = within.filter((event) => event.kind === 'accepted' && (recording === null || event.recording === recording));
  if (accepted.length !== 1) {
    accepted.forEach((event) => used.add(event));
    problems.push(accepted.length === 0 ? 'no recording was accepted' : `recordings ${accepted.map((event) => `#${event.recording}`).join(' and ')} were accepted`);
    return row;
  }
  used.add(accepted[0]);
  const id = accepted[0].recording;
  const at = events.indexOf(accepted[0]);
  Object.assign(row, { recording: id, accepted: accepted[0].time });
  // Numbers begin again with every start of the plugin, also in one process.
  const again = events.findIndex((event, index) => index > at && event.kind === 'accepted' && event.pid === pid && event.recording === id);
  const later = events.slice(at, again < 0 ? events.length : again).filter((event) => event.pid === pid);
  const own = (kind) => later.filter((event) => event.kind === kind && event.recording === id);

  row.started = one(own('started'), 'the start of the recorder')?.time ?? null;
  row.confirmed = one(own('confirmed'), 'the Start event')?.time ?? null;
  // Logged on another thread than the start of the recorder: either may be first.
  const created = one(within.slice(within.indexOf(accepted[0])).filter((event) => event.kind === 'created'), 'the creation of the video encoder');
  const finalized = own('finalized');
  if (finalized.length > 1) {
    one(finalized, 'the Finalize event');
  } else if (finalized.length === 1) {
    used.add(finalized[0]);
    Object.assign(row, { finalized: finalized[0].time, error: finalized[0].error });
  }
  let releasable = [];
  if (created) {
    Object.assign(row, { encoder: created.encoder, created: created.time });
    // The identity is a hash of the object: once the object is gone another may get the same one.
    const since = events.indexOf(created);
    const reused = events.findIndex((event, index) => index > since && event.kind === 'created' && event.pid === pid && event.encoder === created.encoder);
    releasable = events
      .slice(since, reused < 0 ? events.length : reused)
      .filter((event) => event.kind === 'releasable' && event.pid === pid && event.encoder === created.encoder);
    if (releasable.length > 1) {
      one(releasable, 'the line that the encoder can be released');
    } else if (releasable.length === 1) {
      used.add(releasable[0]);
      Object.assign(row, { releasable: releasable[0].time, releasableAfterMs: finalized.length === 1 ? elapsed(finalized[0], releasable[0]) : null });
    }
  }
  if (problems.length === 0) {
    row.state = finalized.length === 0 ? 'never finalised' : releasable.length === 0 ? 'no release seen' : 'release seen';
  }
  return row;
}

/**
 * Every recording of a log, whoever made it, each from where it was accepted to where the next one
 * of its process was. For a run as a whole and for logs of earlier runs; a case that knows what it
 * asked for uses caseRecorders().
 *
 * @returns {{ rows: Array<object>, unmatched: Array<object> }} `rows` as in caseRecorders(); `unmatched`
 *   holds every event that belongs to none of them
 */
export function recorderLedger(lines) {
  const events = recorderEvents(lines);
  const used = new Set();
  const accepted = events.map((event, index) => ({ event, index })).filter(({ event }) => event.kind === 'accepted');
  const rows = accepted.map(({ event, index }) => {
    const next = accepted.find((other) => other.index > index && other.event.pid === event.pid);
    return followRecording(events, { pid: event.pid, from: index, to: next ? next.index : events.length, recording: event.recording }, used);
  });
  // A recording that was turned down before a recorder existed has no recorder to follow.
  rows.forEach((row) => {
    if (row.started === null && row.created === null && row.confirmed === null && row.finalized === null) {
      Object.assign(row, { state: 'no recorder', problems: [] });
    }
  });
  return { rows, unmatched: events.filter((event) => event.kind !== 'mark' && !used.has(event)).map(withoutMs) };
}

/** Numbers as they are said: "1", "2 to 12", "1, 3, 5 to 7". */
const spans = (numbers) => {
  const parts = [];
  for (const number of numbers) {
    const last = parts.at(-1);
    if (last && last[1] === number - 1) {
      last[1] = number;
    } else {
      parts.push([number, number]);
    }
  }
  return parts.map(([from, to]) => (from === to ? `${from}` : to === from + 1 ? `${from}, ${to}` : `${from} to ${to}`)).join(', ');
};

/** A mark without its number: what all marks of one run begin with. */
const runOf = (mark) => String(mark).replace(/\d+$/, '');

/**
 * The recorders of one case, held against the recordings the case asked for. There is one row for
 * each attempt, in the order they were made, whatever the log says: an attempt the log knows
 * nothing about is a row with nothing in it, and is never filled with a recording of another case,
 * another process or another attempt.
 *
 * An attempt is known by the mark that was written to the log right before it. Each attempt has a
 * mark of its own and the log has it exactly once, in the order of the attempts. A mark that is
 * missing, there twice or shared by two attempts leaves every stretch of the log unknown: the last
 * of two is not taken for the right one. A mark of another run among the attempts is named as
 * well. All attempts are of one process, the one of the first: a case whose process was replaced is
 * not one series, however complete each recording is in the process it was made in.
 *
 * A row is "release seen" when the log has each of these once: that a recording was accepted in
 * the stretch of the attempt, the start of its recorder, the Start event, the encoder that was
 * created for it, its Finalize, and that this encoder "can be released". Without only the last it
 * is "no release seen" (finding P4 of stage 3C is about such recordings), without a Finalize
 * "never finalised", and with anything else missing, or with anything there twice, "incomplete".
 *
 * That an encoder can be released is what CameraX says when it is about to let go of it. It is not
 * said by the native encoder, and proves nothing about what stays in the process.
 *
 * @param {string[]} lines the log, oldest first; from before the case, if there is any
 * @param {Array<{ mark: string, pid: string|null }>} attempts for each attempt, in order, the mark that was written to
 *   the log right before it, and the process it was made in
 * @returns {{ complete: boolean, problems: string[], markProblems: string[], processProblems: string[], attemptProblems: string[],
 *   rows: Array<object>, unmatched: Array<object>, earlier: Array<object> }}
 *   `complete` when the marks and the process are as above, every row is "release seen" or "no release seen" and no event
 *   of the case is left over; `problems` is everything that is not so, and the three lists after it are the same by kind;
 *   `unmatched` the events since the first mark that belong to no attempt; `earlier` those since then that belong to a
 *   recorder from before it
 */
export function caseRecorders(lines, attempts) {
  const events = recorderEvents(lines);
  const used = new Set();
  // Where the log has the mark of each attempt: every place, not the last one.
  const found = attempts.map(({ mark }) => events.flatMap((event, index) => (event.kind === 'mark' && event.mark === mark ? [index] : [])));
  const markProblems = [];
  attempts.forEach(({ mark }, index) => {
    const first = attempts.findIndex((other) => other.mark === mark);
    if (first < index) {
      markProblems.push(`attempts ${first + 1} and ${index + 1} have the same mark`);
    } else if (found[index].length !== 1) {
      markProblems.push(found[index].length === 0 ? `the mark of attempt ${index + 1} is not in the log` : `the mark of attempt ${index + 1} is in the log ${found[index].length} times`);
    }
  });
  const marks = found.map((at) => at.at(-1) ?? -1);
  if (markProblems.length === 0 && !marks.every((at, index) => index === 0 || at > marks[index - 1])) {
    markProblems.push('the marks are not in the log in the order of the attempts');
  }
  const stretchesKnown = markProblems.length === 0;
  if (!stretchesKnown) {
    markProblems.unshift('the marks of the attempts are not all in the log once, in their order: what was logged between them cannot be told apart');
  } else if (marks.length > 0) {
    const own = new Set(attempts.map(({ mark }) => runOf(mark)));
    const foreign = events.slice(marks[0]).filter((event) => event.kind === 'mark' && !own.has(runOf(event.mark)));
    if (foreign.length > 0) {
      markProblems.push(`${foreign.length} mark(s) of another run are in the log among the attempts (${foreign[0].mark}${foreign.length > 1 ? ', …' : ''})`);
    }
  }
  // One process, from the first attempt on.
  const processProblems = [];
  const unknown = attempts.flatMap(({ pid }, index) => (pid ? [] : [index + 1]));
  if (unknown.length > 0) {
    processProblems.push(`the process of attempt ${spans(unknown)} is not known`);
  }
  const byProcess = new Map();
  attempts.forEach(({ pid }, index) => pid && byProcess.set(pid, [...(byProcess.get(pid) ?? []), index + 1]));
  if (byProcess.size > 1) {
    processProblems.push(`the attempts were made in ${byProcess.size} processes and are not one series: ${[...byProcess].map(([pid, numbers]) => `${pid} (attempt ${spans(numbers)})`).join(', ')}`);
  }
  const rows = attempts.map(({ pid }, index) => {
    const row = stretchesKnown
      ? followRecording(events, { pid, from: marks[index], to: index + 1 < marks.length ? marks[index + 1] : events.length }, used)
      : { pid, recording: null, encoder: null, accepted: null, created: null, started: null, confirmed: null, finalized: null, error: null, releasable: null, releasableAfterMs: null, state: 'incomplete', problems: ['its stretch of the log is not known'] };
    return { attempt: index + 1, ...row };
  });
  const from = stretchesKnown && marks.length > 0 ? marks[0] : 0;
  const before = events.slice(0, from);
  const left = events.slice(from).filter((event) => event.kind !== 'mark' && !used.has(event));
  // The end of something that began before the case is known by what began it.
  const isEarlier = (event) =>
    (event.kind === 'releasable' && before.some((other) => other.kind === 'created' && other.pid === event.pid && other.encoder === event.encoder)) ||
    (event.kind === 'finalized' &&
      before.some((other) => other.kind === 'accepted' && other.pid === event.pid && other.recording === event.recording) &&
      !rows.some((row) => row.pid === event.pid && row.recording === event.recording));
  const earlier = left.filter(isEarlier);
  const unmatched = left.filter((event) => !isEarlier(event));
  const attemptProblems = [];
  if (unmatched.length > 0) {
    attemptProblems.push(`${unmatched.length} event(s) since the first attempt belong to none of the attempts`);
  }
  for (const row of rows.filter((each) => each.problems.length > 0)) {
    attemptProblems.push(`attempt ${row.attempt}${row.recording === null ? '' : ` (recording #${row.recording})`}: ${row.problems.join('; ')}`);
  }
  for (const row of rows.filter((each) => each.state === 'never finalised')) {
    attemptProblems.push(`attempt ${row.attempt} (recording #${row.recording}): no Finalize`);
  }
  const problems = [...markProblems, ...processProblems, ...attemptProblems];
  return {
    complete: problems.length === 0,
    problems,
    markProblems,
    processProblems,
    attemptProblems,
    rows,
    unmatched: unmatched.map(withoutMs),
    earlier: earlier.map(withoutMs),
  };
}

/**
 * Tells a recorder that was not seen to be released from one that was kept. A missing line is a
 * missing observation and no more. For each attempt without the release line three differences are
 * measured, each between two snapshots of the series:
 *
 *  - `atThatRecording`: from the snapshot before the attempt to the next one of the series (the one
 *    before the following attempt; the end for the last attempt) - what came with this recording;
 *  - `raw`, `adjusted`: from the snapshot before the attempt to the end - what the process holds
 *    more at the end, which may have come with any recording since;
 *  - `lowestSince`: the least the process held above the level before the attempt in any later
 *    snapshot - whether what came stayed.
 *
 * That something was kept is said only when all of this holds: the evidence of the whole case is
 * complete; this recording has everything but its release line; every snapshot involved is
 * complete and of the process of the recording; at that recording the process gained at least two
 * threads and ten descriptors, without those rawGrowth() counts by name; and it held at least that
 * much above the level before the recording in every later snapshot. Growth that is first seen
 * later is not put down to this recording. "Kept" says that the growth came with the recording and
 * stayed for as long as was measured; it does not say whose the threads and descriptors are.
 *
 * @param {ReturnType<typeof caseRecorders>} recorders
 * @param {Array<object|null>} before the snapshots of the process taken before each attempt, in the same order
 * @param {object|null} end the snapshot after the last one
 * @param {{ complete?: boolean }} [whole] whether the rest of the case's evidence is complete (the series of snapshots, the
 *   process, the number of attempts); where it is not, nothing is called kept
 * @returns {{ pass: boolean, evidence: 'complete'|'incomplete', attempts: number, seen: number, missing: Array<object> }}
 *   `pass` when the evidence is complete and every attempt has its release. Each entry of `missing` has its `state` - "kept"
 *   as above, else the state of its row; `rowEvidence` - "complete" when only the release line is missing (a missing release
 *   in otherwise complete data), "incomplete" when the log knows too little about the recording itself (missing evidence);
 *   `retention` - "kept", "not measured" (judged, and the measurements do not show it) or "not judged", with `notJudged`
 *   saying why; and the three measured differences
 */
export function judgeReleases(recorders, before, end, { complete = true } = {}) {
  const whole = complete && recorders.complete;
  const enough = (growth) => growth !== null && growth.threads >= 2 && growth.fileDescriptors >= 10;
  const between = (first, second, pid) => {
    const notComparable = incomparable(first, second);
    if (first?.pid && first.pid !== pid) {
      notComparable.push(`the recording was made in process ${pid}`);
    }
    const raw = rawGrowth(first, second);
    return { raw, adjusted: notComparable.length === 0 ? adjustedGrowth(raw) : null, notComparable };
  };
  const missing = recorders.rows
    .filter((row) => row.state !== 'release seen')
    .map((row) => {
      const first = before[row.attempt - 1] ?? null;
      const toEnd = between(first, end, row.pid);
      const step = between(first, row.attempt < recorders.rows.length ? before[row.attempt] ?? null : end, row.pid);
      const later = [...before.slice(row.attempt, recorders.rows.length), end].map((state) => between(first, state, row.pid).adjusted);
      const lowestSince = later.some((each) => each === null)
        ? null
        : { threads: Math.min(...later.map((each) => each.threads)), fileDescriptors: Math.min(...later.map((each) => each.fileDescriptors)) };
      const rowEvidence = row.state === 'no release seen' ? 'complete' : 'incomplete';
      const notJudged = [];
      if (!whole) {
        notJudged.push('the evidence of the case is incomplete');
      }
      if (rowEvidence === 'incomplete') {
        notJudged.push('the log knows too little about this recording');
      }
      if (toEnd.adjusted === null || step.adjusted === null || lowestSince === null) {
        notJudged.push('the snapshots before and after it cannot all be compared');
      }
      // The least it held above the level before the recording in every later snapshot: the next one, which shows what
      // came with this recording, and the last one are among them.
      const kept = notJudged.length === 0 && enough(lowestSince);
      return {
        attempt: row.attempt,
        recording: row.recording,
        encoder: row.encoder,
        finalized: row.finalized,
        state: kept ? 'kept' : row.state,
        rowEvidence,
        retention: notJudged.length > 0 ? 'not judged' : kept ? 'kept' : 'not measured',
        notJudged,
        problems: row.problems,
        raw: toEnd.raw,
        adjusted: toEnd.adjusted,
        notComparable: toEnd.notComparable,
        atThatRecording: step,
        lowestSince,
      };
    });
  return {
    pass: whole && recorders.rows.length > 0 && missing.length === 0,
    evidence: whole ? 'complete' : 'incomplete',
    attempts: recorders.rows.length,
    seen: recorders.rows.length - missing.length,
    missing,
  };
}

/** REC-E09: how many recordings a cycle case makes in a row, and how many of them are its warm-up. */
export const CYCLES = Object.freeze({ attempts: 12, warmUp: 2 });

/** On which emulator images the platform's encoder was seen to leave what P1 describes; on any other it is a failure like any growth. */
export const P1_SEEN_ON_API = Object.freeze([32, 34, 36]);

/** A measured difference in words. A count that could not be read is said to be that, and is never a number. */
export function describeGrowth(raw) {
  const said = (value) => (Number.isInteger(value) ? String(value) : 'not read');
  return `threads ${said(raw.threads)} (named like encoder nodes ${said(raw.codecThreads)}), descriptors ${said(raw.fileDescriptors)}, mapped message queues ${said(raw.messageQueueRegions)}, camera clients ${said(raw.cameraClients)}`;
}

/**
 * The recordings of a cycle case, made and measured in the order the case is judged by: a snapshot
 * of the process before each attempt, a mark of its own in the device log right before it, the
 * recording, and a snapshot at the end. The snapshot after the warm-up is the one before the first
 * recording that counts. Nothing is judged here, and nothing is left out: a snapshot that could not
 * be read is in the series as it was read.
 *
 * @param {object} device
 * @param {() => object} device.snapshot what the process holds now (readProcess())
 * @param {() => string} device.mark writes a mark of its own to the device log and returns it
 * @param {(cycle: number, mark: string) => Promise<object>} device.record makes one recording; what it returns is the row of that cycle
 * @param {() => string[]} device.log the device log about recorders, oldest first
 * @param {(ms: number) => Promise<void>} device.sleep
 * @returns {Promise<{ rows: object[], attempts: Array<{ mark: string, pid: string|null }>, beforeEach: Array<object|null>, warm: object|null, end: object|null, lines: string[] }>}
 */
export async function collectRecordingCycles({ snapshot, mark, record, log, sleep }) {
  const rows = [];
  const attempts = [];
  // What the process holds before each recording: the first is the baseline of the case, the one
  // after the warm-up is where the counting begins, and what comes with a recording is seen in the next.
  const beforeEach = [];
  let warm = null;
  for (let cycle = 1; cycle <= CYCLES.attempts; cycle++) {
    const before = cycle === CYCLES.warmUp + 1 ? warm : await snapshot();
    beforeEach.push(before);
    const written = await mark();
    attempts.push({ mark: written, pid: before?.pid ?? null });
    rows.push({ cycle, ...(await record(cycle, written)) });
    if (cycle === CYCLES.warmUp) {
      await sleep(1500);
      warm = await snapshot();
    }
  }
  // The last recorder is given time to be released before anything is counted; it is not waited for without a bound.
  const unreleased = () => caseRecorders(log(), attempts).rows.some((row) => row.releasable === null);
  for (let waited = 0; waited < 6000 && unreleased(); waited += 500) {
    await sleep(500);
  }
  await sleep(1500);
  const end = await snapshot();
  return { rows, attempts, beforeEach, warm, end, lines: log() };
}

/**
 * REC-E09, the whole of its decision: whether there is enough to judge twelve recordings in a row
 * by, what they left in the process, and whether each recorder was seen to be released. The
 * runner reports exactly what this returns (reportRecordingCycles()), and the tests hold the same.
 *
 * The evidence is complete when all of this is so: the case made the twelve attempts it intends;
 * each has a mark of its own that the log holds exactly once, in their order, and no mark of
 * another run lies among them; all attempts and the snapshot at the end are of one process; each
 * recording is in the log once from the accepted call to its Finalize, with an encoder of its own,
 * and nothing else about a recorder was logged meanwhile; and every snapshot of the series - the
 * one before each attempt and the one at the end - was read in full. A release line that is
 * missing in otherwise complete data is not missing evidence: it fails `recorders-released`
 * (finding P4) and leaves the evidence complete.
 *
 * On incomplete evidence the check `evidence` fails and says what is missing, by kind; none of the
 * three checks that depend on it passes; growth is of no kind, so that no known difference (P1) is
 * named; and no recording is called kept. What was measured is reported all the same: the raw
 * differences, the rows, the events that belong to no attempt.
 *
 * @param {{ lines: string[], attempts: Array<{ mark: string, pid: string|null }>, beforeEach: Array<object|null>, end: object|null }} observed
 *   what collectRecordingCycles() returned
 * @param {{ caseId?: string, sdk?: number|null, verifiedEmulator?: boolean }} [where] the API level of the device, and whether the
 *   run verified it to be an emulator: P1 is named only on the images it was seen on
 * @returns {{ complete: boolean, missingEvidence: Record<string, string[]>, recorders: object, growth: object, release: object,
 *   early: Record<string, number|null>, p1: boolean, checks: Array<{ id: string, title: string, pass: boolean, actual: object }>,
 *   changed: Array<{ id: string, decision: string }>, notes: string[] }}
 */
export function judgeRecordingCycles({ lines, attempts, beforeEach, end }, { caseId = 'recording-cycles', sdk = null, verifiedEmulator = false } = {}) {
  const { attempts: intended, warmUp } = CYCLES;
  const counted = intended - warmUp;
  const warm = beforeEach[warmUp] ?? null;
  const recorders = caseRecorders(lines, attempts);
  const series = Array.from({ length: Math.max(intended, attempts.length, beforeEach.length) }, (_, index) => ({
    name: `the snapshot before attempt ${index + 1}${index === warmUp ? ' (after the warm-up)' : ''}`,
    state: beforeEach[index] ?? null,
    pid: attempts[index]?.pid ?? null,
  }));
  const snapshotProblems = [...series, { name: 'the snapshot at the end', state: end ?? null }].flatMap(({ name, state }) => lacking(state).map((problem) => `${name} ${problem}`));
  const first = attempts[0]?.pid ?? null;
  const processProblems = [
    ...recorders.processProblems,
    ...series.flatMap(({ name, state, pid }) => (state?.pid && pid && state.pid !== pid ? [`${name} is of process ${state.pid}, the attempt is said to be made in ${pid}`] : [])),
    ...(end?.pid && first && end.pid !== first ? [`the snapshot at the end is of process ${end.pid}, the first attempt was made in ${first}`] : []),
  ];
  const missingEvidence = {
    attempts: attempts.length === intended ? [] : [`${attempts.length} attempts were made, the case intends ${intended}`],
    marks: recorders.markProblems,
    process: processProblems,
    recorders: recorders.attemptProblems,
    snapshots: snapshotProblems,
  };
  const otherwise = Object.values(missingEvidence).flat();
  const made = recorders.rows.slice(warmUp).filter((row) => row.confirmed !== null && row.finalized !== null).length;
  const between = judgeResourceGrowth(warm, end, counted, made);
  const growth = otherwise.length === 0 ? between : judgeResourceGrowth(warm, end, counted, made, ['the rest of the evidence of the case is incomplete']);
  const complete = growth.evidence === 'complete';
  const release = judgeReleases(recorders, beforeEach, end, { complete });
  const p1 = complete && growth.encoder.kind === 'one-for-each-recording' && verifiedEmulator === true && P1_SEEN_ON_API.includes(sdk);
  const checks = [
    {
      id: 'evidence',
      title:
        'The evidence for the three checks below is complete: the twelve attempts the case intends were made, each behind a mark of its own that the device log holds exactly once; all of them, and the snapshot at the end, in one process; each recording is in the log once, from the accepted call to the Finalize event, with an encoder of its own; nothing else about a recorder was logged meanwhile; and every snapshot of the series - before each attempt and at the end - could be read in full. Where it is not, none of the three passes, no known difference (P1) is named and no recording is called kept',
      pass: complete,
      actual: {
        attempts: recorders.rows.length,
        intended,
        marks: missingEvidence.marks,
        process: missingEvidence.process,
        recorders: missingEvidence.recorders,
        snapshots: missingEvidence.snapshots,
        resources: between.incomplete,
        unmatched: recorders.unmatched,
        ofEarlierRecorders: recorders.earlier,
      },
    },
    {
      id: 'no-growth',
      title:
        "After the ten recordings the process holds no more threads than after the warm-up (4 allowed for pools that come and go), without those named like the platform's encoder nodes, which the next check counts, and like the system's binder pool, which is reported and stays a pool; fewer than one more file descriptor for each recording (at most 8), without the kinds the next check counts; no more shared memory under other names (4 mappings allowed); and as many camera clients as before. Not judged, and not passed, on incomplete evidence",
      pass: growth.rest.pass,
      actual: { evidence: growth.evidence, measured: growth.raw, withoutTheNamed: growth.rest, afterWarmUp: warm, afterTen: end },
    },
    {
      id: 'encoder-threads',
      title:
        "Nothing named like the platform's encoder stays in the process: no thread named like an encoder node (C2OMXNode, C2NodeImpl), no sync_file descriptor, no shared memory of a message queue and no pipe to the emulator's host for a recording that has ended (what comes and goes: 4 descriptors of a kind, 12 mappings). Not judged, and not passed, on incomplete evidence",
      pass: growth.encoder.kind === 'none',
      actual: { evidence: growth.evidence, ...growth.encoder },
    },
    {
      id: 'recorders-released',
      title:
        'CameraX logged for each of the twelve recordings that its video encoder can be released - which it says before it lets go of it, and which proves nothing about what the native encoder leaves. A recording without that line fails this check and is listed with what was measured: at that recording (from the snapshot before it to the next one) and from before it to the end. It is called "kept" only when the evidence of the whole case is complete, the process gained at least two threads and ten descriptors at that recording, and held that much above the level before it in every later snapshot; a recording the log knows too little about is listed as that, which is missing evidence and not a missing release',
      pass: release.pass,
      actual: {
        ...release,
        releaseNotSeen: release.missing.filter((entry) => entry.rowEvidence === 'complete').map((entry) => entry.attempt),
        evidenceMissing: release.missing.filter((entry) => entry.rowEvidence !== 'complete').map((entry) => entry.attempt),
        recorders: recorders.rows,
      },
    },
  ];
  const notes = [];
  if (!complete) {
    notes.push(
      `the evidence is INCOMPLETE and shows neither that recorders were released nor that they were kept; growth is not judged and no known difference is named: ${[...otherwise, ...between.incomplete].join('; ')}`,
    );
  }
  const unseen = release.missing.filter((entry) => entry.rowEvidence === 'complete');
  if (unseen.length > 0) {
    // Finding P4 of stage 3C, whose cause is open: a failure, and not a known difference.
    const number = (value) => (Number.isInteger(value) ? value : 'not read');
    const measured = ({ raw, adjusted, notComparable }) =>
      `${number(raw.threads)} threads and ${number(raw.fileDescriptors)} descriptors${adjusted ? `, without the named ones ${adjusted.threads} and ${adjusted.fileDescriptors}` : `, not comparable: ${notComparable.join(', ')}`}`;
    const retention = (entry) => (entry.retention === 'kept' ? 'kept' : entry.retention === 'not measured' ? 'not measured as kept' : `retention not judged: ${entry.notJudged.join(', ')}`);
    notes.push(
      `P4: no release was seen for ${unseen
        .map((entry) => `recording #${entry.recording} (finalised ${entry.finalized}; ${retention(entry)}; measured at that recording: ${measured(entry.atThatRecording)}; from before it to the end: ${measured(entry)})`)
        .join(', ')}`,
    );
  }
  if (p1) {
    // Known, and seen without the plugin: reported under its own name, never as passed.
    notes.push(
      `P1: ${growth.encoder.threads} thread(s) named like an encoder node, ${growth.encoder.syncFiles} sync_file descriptor(s), ${growth.encoder.sharedMemoryDescriptors} descriptor(s) of shared memory (${growth.encoder.messageQueueRegions} more mappings named MessageQueue) and ${growth.encoder.hostPipes} pipe(s) to the emulator's host stayed after ten recordings: one such thread for each recording, and no more of the rest than that accounts for. A bare MediaCodec encoder that is reset, configured again with its persistent input surface and released without another start leaves the same on this Android image, without a camera (CodecThreadProbe in the stage 3C evidence), and that is what CameraX's recorder does with its encoder when a recording has ended. The names say what the threads are called, not whose they are. What else grew is judged in ${caseId}/no-growth`,
    );
  }
  return {
    complete,
    missingEvidence: { ...missingEvidence, resources: between.incomplete },
    recorders,
    growth,
    release,
    early: rawGrowth(beforeEach[0] ?? null, warm),
    p1,
    checks,
    changed: p1 ? [{ id: 'encoder-threads', decision: 'P1' }] : [],
    notes,
  };
}

/**
 * Reports a cycle case's evidence checks, its known difference and its notes: what
 * judgeRecordingCycles() decided, and nothing of the caller's own.
 *
 * @param {{ id: string, check: (check: object) => void, note: (text: string) => void }} t the case
 * @param {object} observed what collectRecordingCycles() returned
 * @param {{ sdk: number|null, verifiedEmulator: boolean, markChanged: (id: string, decision: string) => void }} where
 * @returns {ReturnType<typeof judgeRecordingCycles>}
 */
export function reportRecordingCycles(t, observed, { markChanged, ...where }) {
  const verdict = judgeRecordingCycles(observed, { caseId: t.id, ...where });
  verdict.checks.forEach((check) => t.check(check));
  verdict.changed.forEach(({ id, decision }) => markChanged(`${t.id}/${id}`, decision));
  verdict.notes.forEach((note) => t.note(note));
  return verdict;
}
