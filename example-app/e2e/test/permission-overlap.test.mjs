// Tests of the order the case recording-permission-overlap ran in (e2e/lib/permission-overlap.mjs). Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';

import { LATE_ADMISSION, judgeLateAdmission, overlapAdmission } from '../lib/permission-overlap.mjs';
import { createReport } from '../lib/report.mjs';

// Lines as the backend writes them, since the mark of a scenario.
const at = (time, text, pid = 8794) => `12-28 22:36:${time} I/CameraXPreviewSession( ${pid}): ${text}`;
const CANCELLED = 'video recording was stopped before it started';
const NOTHING = 'no video recording in progress';
const NOT_RUNNING = 'Camera is not running';
const MESSAGES = { cancelled: CANCELLED, nothing: NOTHING, notRunning: NOT_RUNNING, sampleRefused: 'captureSample is not available while recording' };

const REQUEST = [at('34.544', 'recording #1 accepted audio=true withFlash=false maxDurationMs=0'), at('34.545', 'recording #1 AWAITING_PERMISSION'), at('34.545', 'recording #1 asks for the microphone')];
const stop = (time) => [at(time, 'recording #1 ended in AWAITING_PERMISSION no outcome'), at(time, `recording: start #1 rejected: ${CANCELLED}`), at(time, `recording: stop rejected: ${NOTHING}`)];
const pause = (paused, retired) => [at(paused, 'host paused'), at(paused, 'slot g1.1 retired'), at(retired, 'retired g1')];
const accepted = (time) => [at(time, 'recording #2 accepted audio=true withFlash=false maxDurationMs=0'), at(time, 'recording #2 AWAITING_PERMISSION'), at(time, 'recording #2 waits for the answer to the microphone request of recording #1')];
const turnedAway = (time, message = NOT_RUNNING) => [at(time, `recording: start rejected: ${message}`)];

// All three before the pause: the order the case is written for.
const EARLY = [...REQUEST, ...stop('34.551'), ...accepted('34.551'), ...pause('34.570', '34.581')];
// The lines of the run that failed on 28 December 2026: the stop and the second start behind the retirement.
const LATE = [...REQUEST, ...pause('34.570', '34.581'), ...stop('34.595'), ...turnedAway('34.595')];

test('all three calls before the pause is the early order, also with everything the scenario logs afterwards', () => {
  const early = overlapAdmission(EARLY);
  assert.equal(early.order, 'early');
  assert.deepEqual(early.evidence, { process: '8794', firstRecording: 1, asked: '12-28 22:36:34.545', stopRun: '12-28 22:36:34.551', secondStartRun: '12-28 22:36:34.551', paused: '12-28 22:36:34.570', retired: '12-28 22:36:34.581', resumed: null });

  const denied = [...EARLY, at('35.100', 'recording #2 is not what the microphone was denied for (recording #1)'), at('35.100', 'recording #2 asks for the microphone'), at('35.110', 'host resumed'), at('35.140', 'host paused'), at('35.150', 'retired g3'), at('35.400', 'recording #2 PREPARING'), at('35.400', 'host resumed'), at('36.000', 'recording #2 start resolved')];
  assert.equal(overlapAdmission(denied).order, 'early');
  const granted = [...EARLY, at('35.100', 'recording #2 PREPARING'), at('35.100', 'host resumed'), at('36.000', 'recording #2 start resolved')];
  assert.equal(overlapAdmission(granted).order, 'early');
});

test('the stop and the second start behind the retirement of the camera is the late order', () => {
  const late = overlapAdmission(LATE);
  assert.equal(late.order, 'late');
  assert.match(late.reason, /after the camera was retired.*the stop was run after it too/);
  assert.deepEqual(late.evidence, { process: '8794', firstRecording: 1, asked: '12-28 22:36:34.545', stopRun: '12-28 22:36:34.595', secondStartRun: '12-28 22:36:34.595', paused: '12-28 22:36:34.570', retired: '12-28 22:36:34.581', resumed: null });

  // What follows the answer - the start that is made when the activity is back - is not part of it.
  const whole = [...LATE, at('35.000', 'recording: a microphone permission answer with no recording waiting for it; ignored'), at('35.000', 'host resumed'), at('35.600', 'recording #2 accepted audio=true withFlash=false maxDurationMs=0'), at('35.600', 'recording #2 PREPARING')];
  assert.equal(overlapAdmission(whole).order, 'late');
  assert.equal(overlapAdmission(whole).evidence.resumed, '12-28 22:36:35.000');
});

test('a stop before the pause and a second start behind the retirement is the late order too, and says so', () => {
  const mixed = overlapAdmission([...REQUEST, ...stop('34.551'), ...pause('34.570', '34.581'), ...turnedAway('34.595')]);
  assert.equal(mixed.order, 'late');
  assert.match(mixed.reason, /the stop was run before the pause/);
});

test('the order is where the decision stands, not what it was', () => {
  // Turned away before the pause, for whatever reason: the early order, whose check it then fails.
  assert.equal(overlapAdmission([...REQUEST, ...stop('34.551'), ...turnedAway('34.551'), ...pause('34.570', '34.581')]).order, 'early');
  assert.equal(overlapAdmission([...REQUEST, ...stop('34.551'), ...turnedAway('34.551', 'camera preview is not ready'), ...pause('34.570', '34.581')]).order, 'early');
  // Accepted behind the retirement: the late order, one of whose rules it then breaks.
  assert.equal(overlapAdmission([...REQUEST, ...pause('34.570', '34.581'), ...stop('34.595'), ...accepted('34.595')]).order, 'late');
});

test('an order that the lines do not prove is unknown, with the reason', () => {
  const unknown = (lines, reason) => {
    const result = overlapAdmission(lines);
    assert.equal(result.order, 'unknown', JSON.stringify(result));
    assert.match(result.reason, reason);
  };
  unknown([], /no recording asked for the microphone/);
  unknown([...stop('34.551'), ...pause('34.570', '34.581')], /no recording asked for the microphone/);
  unknown([...REQUEST, ...stop('34.551'), ...accepted('34.551')], /the pause of the dialog is not in the log/);
  unknown([...REQUEST, ...stop('34.551'), ...accepted('34.551'), at('34.570', 'host paused')], /its retirement is not in the log/);
  unknown([...REQUEST, ...accepted('34.551'), ...pause('34.570', '34.581')], /the stop that cancels the first start was not run/);
  unknown([...REQUEST, ...pause('34.570', '34.581'), ...stop('34.595')], /what the controller decided about it is not in the log/);
  // The second start was run when the dialog was gone: nothing says where it stood while it was up.
  unknown([...REQUEST, ...pause('34.570', '34.581'), ...stop('34.595'), at('35.000', 'host resumed'), ...turnedAway('35.100')], /what the controller decided about it is not in the log/);
  // Between the two lines of the pause.
  unknown([...REQUEST, ...stop('34.551'), at('34.570', 'host paused'), ...turnedAway('34.575'), at('34.581', 'retired g1')], /between the pause and the retirement/);
});

test('lines that contradict each other, or are of another process or session, are unknown', () => {
  // Accepted before the pause and turned away behind the retirement: the case makes one second start.
  const twice = overlapAdmission([...REQUEST, ...stop('34.551'), ...accepted('34.551'), ...pause('34.570', '34.581'), ...turnedAway('34.595')]);
  assert.equal(twice.order, 'unknown');
  assert.match(twice.reason, /more than one start was decided/);
  const twiceLate = overlapAdmission([...REQUEST, ...pause('34.570', '34.581'), ...stop('34.595'), ...turnedAway('34.595'), ...turnedAway('34.596')]);
  assert.equal(twiceLate.order, 'unknown');

  const otherProcess = overlapAdmission([...REQUEST, ...pause('34.570', '34.581'), ...stop('34.595'), at('34.595', `recording: start rejected: ${NOT_RUNNING}`, 9001)]);
  assert.equal(otherProcess.order, 'unknown');
  assert.match(otherProcess.reason, /2 processes/);
  const noProcess = overlapAdmission([...LATE.slice(0, -1), `recording: start rejected: ${NOT_RUNNING}`]);
  assert.equal(noProcess.order, 'unknown');
  assert.match(noProcess.reason, /no process that can be read/);
  // A mark of the runner is a line of the device's shell, not of the app.
  assert.equal(overlapAdmission([...LATE, at('34.700', 'runner-mark-4711-12', 9001)]).order, 'late');

  const otherSession = overlapAdmission([...REQUEST, at('34.560', 'session created backend=camerax stage=3c position=rear'), ...pause('34.570', '34.581'), ...stop('34.595'), ...turnedAway('34.595')]);
  assert.equal(otherSession.order, 'unknown');
  assert.match(otherSession.reason, /not of one session/);
});

const rejected = (error) => ({ outcome: 'rejected', error });
const lateScenario = (answer) => ({
  answer,
  first: rejected(CANCELLED),
  cancel: rejected(NOTHING),
  second: rejected(NOT_RUNNING),
  answerTapped: answer === 'denied' ? "Don't allow" : 'While using the app',
  readyAgainMs: 240,
  beforeFresh: { answersIgnored: 1, accepted: 1, requests: 1, dialogUp: false, microphoneGranted: answer === 'granted' },
  idleStop: rejected(NOTHING),
  idleSample: { outcome: 'resolved' },
  fresh: { outcome: 'resolved' },
  freshDialogUp: answer === 'denied',
  freshTapped: answer === 'denied' ? 'While using the app' : null,
  freshRecording: { audio: true, states: answer === 'denied' ? ['AWAITING_PERMISSION', 'PREPARING', 'STARTING', 'RECORDING'] : ['PREPARING', 'STARTING', 'RECORDING'] },
  afterFresh: { accepted: 2, requests: answer === 'denied' ? 2 : 1, answersIgnored: 1 },
  freshStop: { outcome: 'resolved' },
});

test('the late order holds when everything it requires does, after a denial and after a grant', () => {
  assert.deepEqual(judgeLateAdmission(lateScenario('denied'), MESSAGES), { held: true, violated: [] });
  assert.deepEqual(judgeLateAdmission(lateScenario('granted'), MESSAGES), { held: true, violated: [] });
});

test('every rule of the late order that is broken is named', () => {
  const broken = (answer, change, named) => {
    const seen = lateScenario(answer);
    change(seen);
    const verdict = judgeLateAdmission(seen, MESSAGES);
    assert.equal(verdict.held, false);
    assert.equal(verdict.violated.length, 1, JSON.stringify(verdict.violated));
    assert.match(verdict.violated[0], named);
  };
  for (const answer of ['denied', 'granted']) {
    broken(answer, (seen) => (seen.first = rejected(NOT_RUNNING)), /the first start rejects/);
    broken(answer, (seen) => (seen.cancel = rejected(NOT_RUNNING)), /the stop that cancels it rejects/);
    broken(answer, (seen) => (seen.second = { outcome: 'resolved' }), /the second start rejects "Camera is not running"/);
    broken(answer, (seen) => (seen.second = rejected('a video recording is already in progress')), /the second start rejects/);
    broken(answer, (seen) => (seen.second = { outcome: 'unsettled' }), /the second start rejects/);
    broken(answer, (seen) => (seen.answerTapped = null), /the dialog of the cancelled start was answered/);
    broken(answer, (seen) => (seen.readyAgainMs = null), /ready again/);
    broken(answer, (seen) => (seen.beforeFresh.answersIgnored = 0), /ignored once/);
    broken(answer, (seen) => (seen.beforeFresh.answersIgnored = 2), /ignored once/);
    broken(answer, (seen) => (seen.beforeFresh.accepted = 2), /no recording is accepted for that answer/);
    broken(answer, (seen) => (seen.beforeFresh.requests = 2), /nobody is asked again/);
    broken(answer, (seen) => (seen.beforeFresh.dialogUp = true), /no dialog is up/);
    broken(answer, (seen) => (seen.beforeFresh.microphoneGranted = answer === 'denied'), /the microphone is/);
    broken(answer, (seen) => (seen.beforeFresh.microphoneGranted = null), /the microphone is/);
    broken(answer, (seen) => (seen.idleStop = rejected('a video recording stop is already in progress')), /idle: stopRecordVideo\(\)/);
    broken(answer, (seen) => (seen.idleSample = rejected(MESSAGES.sampleRefused)), /idle: captureSample\(\)/);
    broken(answer, (seen) => (seen.fresh = rejected(NOT_RUNNING)), /the start made after the answer resolves/);
    broken(answer, (seen) => (seen.freshRecording.audio = false), /records with audio/);
    broken(answer, (seen) => (seen.freshRecording.states = ['PREPARING']), /records/);
    broken(answer, (seen) => (seen.afterFresh.accepted = 3), /the second recording that was accepted/);
    broken(answer, (seen) => (seen.afterFresh.requests = 3), /request/);
    broken(answer, (seen) => (seen.afterFresh.answersIgnored = 2), /not taken for nobody's/);
    broken(answer, (seen) => (seen.freshStop = rejected(NOTHING)), /its stopRecordVideo\(\) resolves/);
  }
  // The dialog of the start that follows: there after a denial, not there after the grant.
  broken('denied', (seen) => (seen.freshDialogUp = false), /asked about by the system/);
  broken('denied', (seen) => (seen.freshTapped = null), /asked about by the system/);
  broken('granted', (seen) => (seen.freshDialogUp = true), /is not asked about/);
  // Nothing that was read is not something that held.
  assert.equal(judgeLateAdmission({ answer: 'denied' }, MESSAGES).held, false);
  assert.equal(judgeLateAdmission({ answer: 'granted' }, MESSAGES).violated.length, 20);
});

test('a scenario in the late order is counted as that: not as passed, not as failed, and it stays in the report', () => {
  const dir = mkdtempSync(join(tmpdir(), 'cph-overlap-test-'));
  const log = console.log;
  const printed = [];
  console.log = (line) => printed.push(line);
  try {
    const report = createReport({ kind: 'test', title: 'a run' });
    report.check({ id: 'recording-permission-overlap/granted', title: 'early', pass: true });
    report.skip({ id: 'recording-permission-overlap/denied', title: 'late', status: LATE_ADMISSION, reason: 'the second start was run after the camera was retired', actual: { order: 'late' } });
    const result = report.write(dir);
    assert.deepEqual(result.counts, { passed: 1, [LATE_ADMISSION]: 1 });
    assert.deepEqual(report.failed(), []);
    assert.deepEqual(result.checks[1], { id: 'recording-permission-overlap/denied', title: 'late', type: 'baseline', status: LATE_ADMISSION, reason: 'the second start was run after the camera was retired', actual: { order: 'late' } });
    assert.match(printed[1], /^ {2}late recording-permission-overlap\/denied/);
    const summary = readFileSync(join(dir, 'summary.md'), 'utf8');
    assert.match(summary, /Result: 1 passed, 1 precondition not met — late admission/);
    assert.match(summary, /\| precondition not met — late admission \| baseline \| recording-permission-overlap\/denied \|/);
    // An entry without an observation is written as it always was.
    report.skip({ id: 'other', title: 'not run', reason: 'why' });
    assert.deepEqual(Object.keys(report.checks()[2]), ['id', 'title', 'type', 'status', 'reason']);
  } finally {
    console.log = log;
    rmSync(dir, { recursive: true, force: true });
  }
});
