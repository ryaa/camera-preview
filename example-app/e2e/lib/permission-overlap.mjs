// In which order the plugin ran the three calls of the case recording-permission-overlap, read from
// its own log, and what has to hold in the order the case was not written for.
//
// The page makes startRecordVideo, stopRecordVideo, startRecordVideo in one turn. Capacitor passes
// them on one behind the other, and the main thread runs them in that order. The first asks for the
// microphone; the system's dialog pauses the activity, and the camera is retired for the pause.
// Whether the main thread gets to the second start before that pause or after the camera is gone is
// not the page's to decide - a call that Capacitor received before the pause can still be run after
// it - and it changes what the plugin has to answer:
//
//   early   the second start is run before the pause: it is accepted and waits for the answer to
//           the request that is open. This is the order the case is written for.
//   late    it is run after the camera was retired: "Camera is not running", as any start then.
//
// The order is told from where the controller's line about the second start stands among the
// session's lines about the pause, in the log of that scenario, process and session. What the line
// says - and how the promise of that start ended in the page - is not asked: a start that is
// answered wrongly cannot choose the order it is judged by.

/** The status of a scenario that ran in the late order with everything that order requires: not a pass of the case, not a failure. */
export const LATE_ADMISSION = 'precondition not met — late admission';

const timeOf = (line) => /^\d\d-\d\d \d\d:\d\d:\d\d\.\d+/.exec(line)?.[0] ?? null;
const pidOf = (line) => /\(\s*(\d+)\):/.exec(line)?.[1] ?? null;

/**
 * @param {string[]} lines the backend's lines since the mark of the scenario, oldest first, as
 *   `logcat -v time` prints them. The mark is set when the preview is ready and before the three
 *   calls are made
 * @returns {{ order: 'early'|'late'|'unknown', reason: string, evidence: object }} `unknown` when
 *   the lines do not prove one of the two orders: something is missing, the lines are of more than
 *   one process or session, or they contradict each other. `unknown` is never a pass
 */
export function overlapAdmission(lines) {
  const find = (pattern, from, to = lines.length) => {
    for (let index = Math.max(0, from); index < to; index++) {
      if (pattern.test(lines[index])) {
        return index;
      }
    }
    return -1;
  };
  const evidence = { process: null, firstRecording: null, asked: null, stopRun: null, secondStartRun: null, paused: null, retired: null, resumed: null };
  const unknown = (reason) => ({ order: 'unknown', reason, evidence });

  const asked = find(/recording #\d+ asks for the microphone/, 0);
  if (asked < 0) {
    return unknown('no recording asked for the microphone in this stretch of the log');
  }
  const first = Number(/recording #(\d+) asks for the microphone/.exec(lines[asked])[1]);
  evidence.firstRecording = first;
  evidence.asked = timeOf(lines[asked]);

  const paused = find(/host paused/, asked + 1);
  if (paused < 0) {
    return unknown('the activity was not paused after the request: the pause of the dialog is not in the log');
  }
  evidence.paused = timeOf(lines[paused]);
  // What counts is what was run while that dialog was up: the stretch ends when the activity is back.
  const resumed = find(/host resumed/, paused + 1);
  const end = resumed < 0 ? lines.length : resumed;
  evidence.resumed = resumed < 0 ? null : timeOf(lines[resumed]);
  const retired = find(/retired g\d+/, paused + 1, end);
  if (retired < 0) {
    return unknown('the camera was not retired for the pause while the dialog was up: its retirement is not in the log');
  }
  evidence.retired = timeOf(lines[retired]);

  if (find(/session created /, 0, end) >= 0) {
    return unknown('a preview session was created in this stretch: the lines are not of one session');
  }
  // A mark of the runner is a line of the device's shell, not of the app.
  const processes = new Set(
    lines
      .slice(0, end)
      .filter((line) => !/: runner-mark-\d+-\d+\s*$/.test(line))
      .map(pidOf),
  );
  if (processes.size !== 1 || processes.has(null)) {
    return unknown(`the lines are of ${processes.has(null) ? 'no process that can be read' : `${processes.size} processes`}: one is expected`);
  }
  evidence.process = [...processes][0];

  // The stop is run before the second start: its step cancels the first recording and answers the stop.
  const cancelled = find(new RegExp(`recording #${first} ended in AWAITING_PERMISSION\\b`), asked + 1, end);
  const stopRun = cancelled < 0 ? -1 : find(/recording: stop (?:rejected: |resolved )/, cancelled + 1, end);
  if (stopRun < 0) {
    return unknown('the stop that cancels the first start was not run while the dialog was up: its step is not in the log');
  }
  evidence.stopRun = timeOf(lines[stopRun]);

  // What the controller decided about the next start, whatever it decided: it logs one line for a
  // start it accepts and one for a start it turns away.
  const decision = /recording #\d+ accepted |recording: start rejected: /;
  const secondStart = find(decision, stopRun + 1, end);
  if (secondStart < 0) {
    return unknown('the second start was not run while the dialog was up: what the controller decided about it is not in the log');
  }
  evidence.secondStartRun = timeOf(lines[secondStart]);
  const another = find(decision, secondStart + 1, end);
  if (another >= 0) {
    return unknown(`more than one start was decided behind the stop while the dialog was up (${timeOf(lines[secondStart])} and ${timeOf(lines[another])}): the case makes one`);
  }

  if (secondStart < paused) {
    return { order: 'early', reason: 'the second start was run before the activity was paused', evidence };
  }
  if (secondStart > retired) {
    const stop = stopRun < paused ? 'before the pause' : stopRun > retired ? 'after it too' : 'during the pause, before the camera was retired';
    return { order: 'late', reason: `the second start was run after the camera was retired for the pause; the stop was run ${stop}`, evidence };
  }
  return unknown('the second start was run between the pause and the retirement of the camera');
}

const rejectedWith = (record, message) => record?.outcome === 'rejected' && record.error === message;
const sameList = (a, b) => Array.isArray(a) && a.length === b.length && a.every((value, index) => value === b[index]);

/**
 * What has to hold when the second start was run after the camera was retired. One that does not
 * is a failure of the scenario, whatever the order.
 *
 * @param {object} seen
 * @param {'denied'|'granted'} seen.answer how the dialog of the cancelled start was answered
 * @param {object} seen.first the first start, the stop and the second start, as the page saw them end
 * @param {object} seen.cancel
 * @param {object} seen.second
 * @param {string|null} seen.answerTapped the button that was pressed; null when none was
 * @param {number|null} seen.readyAgainMs after how long the preview was ready again without a start(); null when it was not
 * @param {object} seen.beforeFresh read when the activity was back and before anything else was asked of the plugin
 * @param {number} seen.beforeFresh.answersIgnored how often the controller logged an answer that was nobody's
 * @param {number} seen.beforeFresh.accepted how many recordings it had accepted
 * @param {number} seen.beforeFresh.requests how often it had asked for the microphone
 * @param {boolean} seen.beforeFresh.dialogUp whether a permission dialog had the focus
 * @param {boolean|null} seen.beforeFresh.microphoneGranted
 * @param {object} seen.idleStop a stopRecordVideo() then: an idle controller with a camera has nothing to stop
 * @param {object} seen.idleSample a captureSample() then: a controller that is not idle refuses it
 * @param {object} seen.fresh a startRecordVideo() made after that
 * @param {boolean} seen.freshDialogUp whether the system asked about it
 * @param {string|null} seen.freshTapped "While using the app" on that dialog; null when it was not pressed
 * @param {{ audio: boolean|null, states: string[] }|null} seen.freshRecording what the log says of the recording it started
 * @param {{ accepted: number, requests: number, answersIgnored: number }} seen.afterFresh
 * @param {object} seen.freshStop the stopRecordVideo() of that recording
 * @param {{ cancelled: string, nothing: string, notRunning: string, sampleRefused: string }} messages
 * @returns {{ held: boolean, violated: string[] }}
 */
export function judgeLateAdmission(seen, messages) {
  const denied = seen.answer === 'denied';
  const violated = [];
  const must = (holds, what) => {
    if (!holds) {
      violated.push(what);
    }
  };
  must(rejectedWith(seen.first, messages.cancelled), `the first start rejects "${messages.cancelled}"`);
  must(rejectedWith(seen.cancel, messages.nothing), `the stop that cancels it rejects "${messages.nothing}"`);
  must(rejectedWith(seen.second, messages.notRunning), `the second start rejects "${messages.notRunning}"`);
  must(seen.answerTapped != null, 'the dialog of the cancelled start was answered');
  must(seen.readyAgainMs != null, 'the preview is ready again after the answer, without a start()');
  must(seen.beforeFresh?.answersIgnored === 1, 'the answer, which is nobody\'s, is ignored once');
  must(seen.beforeFresh?.accepted === 1, 'no recording is accepted for that answer');
  must(seen.beforeFresh?.requests === 1, 'nobody is asked again for that answer');
  must(seen.beforeFresh?.dialogUp === false, 'no dialog is up after the answer');
  must(seen.beforeFresh?.microphoneGranted === !denied, `the microphone is ${denied ? 'not granted' : 'granted'} after the answer`);
  must(rejectedWith(seen.idleStop, messages.nothing), `the controller is idle: stopRecordVideo() rejects "${messages.nothing}"`);
  must(seen.idleSample?.outcome === 'resolved', 'the controller is idle: captureSample() is served');
  must(denied ? seen.freshDialogUp === true && seen.freshTapped != null : seen.freshDialogUp === false, denied ? 'a start made after a denial is asked about by the system, and answered' : 'a start made after the grant is not asked about');
  must(seen.fresh?.outcome === 'resolved', 'the start made after the answer resolves');
  must(seen.freshRecording?.audio === true, 'it records with audio');
  must(
    sameList(seen.freshRecording?.states, denied ? ['AWAITING_PERMISSION', 'PREPARING', 'STARTING', 'RECORDING'] : ['PREPARING', 'STARTING', 'RECORDING']),
    denied ? 'it waits for its own answer and then records' : 'it records without waiting for an answer',
  );
  must(seen.afterFresh?.accepted === 2, 'it is the second recording that was accepted');
  must(seen.afterFresh?.requests === (denied ? 2 : 1), denied ? 'it is the second request for the microphone' : 'there was one request for the microphone');
  must(seen.afterFresh?.answersIgnored === 1, 'its answer is not taken for nobody\'s');
  must(seen.freshStop?.outcome === 'resolved', 'its stopRecordVideo() resolves');
  return { held: violated.length === 0, violated };
}
