// Tests of the expected-change classification (e2e/lib/expected-changes.mjs). Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { classifyChecks, classifyDifferences, loadManifest, renderMarkdown, totalsByDecision, validateManifest } from '../lib/expected-changes.mjs';
import { diffJson } from '../lib/report.mjs';

const DEVICE = 'api00-1x1-1dpi';

const manifest = () => ({
  decisions: { D1: 'a capture shows the preview rectangle', D17: 'quality outside 0–100 rejects', S3: 'added by the next stage' },
  temporary: ['S3'],
  rules: [
    {
      id: 'placeholder-error',
      decision: 'S3',
      path: '^[^.]+\\.captureSample\\.error$',
      expected: { absent: true },
      actual: { equals: 'captureSample is not available in this build (migration stage 2)' },
    },
    { id: 'placeholder-outcome', decision: 'S3', path: '^[^.]+\\.captureSample\\.outcome$', expected: { equals: 'resolved' }, actual: { equals: 'rejected' } },
    { id: 'quality-message', decision: 'D17', path: '^H\\.capture:quality-(101|-1)\\.error$', actual: { equals: 'quality must be between 0 and 100' } },
  ],
  devices: {
    [DEVICE]: { values: [{ decision: 'D1', path: 'A.capture.image.encoded', expected: '1024x768', actual: '1280x574' }] },
  },
  checks: [{ id: 'A/sample-jpeg', decision: 'S3', actual: { matches: 'migration stage 2' } }],
});

const RECORDED = {
  A: { capture: { outcome: 'resolved', image: { encoded: '1024x768' } }, captureSample: { outcome: 'resolved' } },
  H: { 'capture:quality-101': { outcome: 'rejected', error: 'failed to take picture: RuntimeException: setParameters failed' } },
};
const EXPECTED_RUN = {
  A: {
    capture: { outcome: 'resolved', image: { encoded: '1280x574' } },
    captureSample: { outcome: 'rejected', error: 'captureSample is not available in this build (migration stage 2)' },
  },
  H: { 'capture:quality-101': { outcome: 'rejected', error: 'quality must be between 0 and 100' } },
};
const clone = (value) => JSON.parse(JSON.stringify(value));

describe('validateManifest', () => {
  it('accepts a complete manifest', () => {
    assert.deepEqual(validateManifest(manifest()), []);
  });

  it('refuses an entry whose decision is not listed', () => {
    const broken = manifest();
    broken.rules[0].decision = 'D99';
    broken.checks[0].decision = undefined;

    const problems = validateManifest(broken);

    assert.equal(problems.length, 2);
    assert.match(problems[0], /rules\[0\].*D99/);
    assert.match(problems[1], /checks\[0\]/);
  });

  it('refuses a rule that is not anchored, or that constrains no value', () => {
    const broken = manifest();
    broken.rules[0].path = 'captureSample';
    delete broken.rules[2].actual;

    const problems = validateManifest(broken);

    assert.ok(problems.some((problem) => /rules\[0\].*anchored/.test(problem)));
    assert.ok(problems.some((problem) => /rules\[2\].*constrain/.test(problem)));
  });

  it('refuses duplicate paths, duplicate ids and a value that does not change', () => {
    const broken = manifest();
    broken.devices[DEVICE].values.push({ decision: 'D1', path: 'A.capture.image.encoded', expected: 'x', actual: 'x' });
    broken.checks.push({ id: 'A/sample-jpeg', decision: 'S3' });
    broken.rules.push({ ...broken.rules[0] });

    const problems = validateManifest(broken).join('\n');

    assert.match(problems, /values\[1\]: every value needs its own path/);
    assert.match(problems, /values\[1\]: the old and the new value are the same/);
    assert.match(problems, /checks\[1\].*own id/);
    assert.match(problems, /rules\[3\].*own id/);
  });

  it('refuses a rule whose path begins with a wildcard: "any error anywhere" names nothing', () => {
    for (const path of ['^.+\\.error$', '^.*\\.error$', '^(.+)\\.error$']) {
      const broken = manifest();
      broken.rules[0].path = path;

      const problems = validateManifest(broken);

      assert.equal(problems.length, 1, path);
      assert.match(problems[0], /rules\[0\].*must begin with the case or the call/);
    }
  });

  it('refuses a manifest without decisions', () => {
    assert.deepEqual(validateManifest({ rules: [] }), ['the manifest has no "decisions"']);
  });
});

describe('classifyDifferences', () => {
  it('names every intended difference by its decision', () => {
    const result = classifyDifferences(diffJson(RECORDED, EXPECTED_RUN), manifest(), DEVICE);

    assert.deepEqual(result.unmatched, []);
    assert.deepEqual(result.missing, []);
    assert.deepEqual(
      result.matched.map((entry) => `${entry.path} -> ${entry.decision}`).sort(),
      [
        'A.capture.image.encoded -> D1',
        'A.captureSample.error -> S3',
        'A.captureSample.outcome -> S3',
        'H.capture:quality-101.error -> D17',
      ],
    );
  });

  it('reports a difference nobody named as unmatched', () => {
    const run = clone(EXPECTED_RUN);
    run.A.capture.outcome = 'rejected';

    const result = classifyDifferences(diffJson(RECORDED, run), manifest(), DEVICE);

    assert.deepEqual(result.unmatched.map((entry) => entry.path), ['A.capture.outcome']);
  });

  it('does not accept a named path that changed to another value', () => {
    const run = clone(EXPECTED_RUN);
    run.A.capture.image.encoded = '1280x720';

    const result = classifyDifferences(diffJson(RECORDED, run), manifest(), DEVICE);

    assert.equal(result.unmatched.length, 1);
    assert.equal(result.unmatched[0].path, 'A.capture.image.encoded');
    assert.deepEqual(result.unmatched[0].manifest, { expected: '1024x768', actual: '1280x574', decision: 'D1' });
    assert.deepEqual(result.missing, []);
  });

  it('does not accept a placeholder path that rejects with another message', () => {
    const run = clone(EXPECTED_RUN);
    run.A.captureSample.error = 'NullPointerException';

    const result = classifyDifferences(diffJson(RECORDED, run), manifest(), DEVICE);

    assert.deepEqual(result.unmatched.map((entry) => entry.path), ['A.captureSample.error']);
  });

  it('reports a named change that did not happen as missing', () => {
    const run = clone(EXPECTED_RUN);
    run.A.capture.image.encoded = '1024x768';

    const result = classifyDifferences(diffJson(RECORDED, run), manifest(), DEVICE);

    assert.deepEqual(result.missing.map((entry) => entry.path), ['A.capture.image.encoded']);
    assert.deepEqual(result.unmatched, []);
  });

  it('uses only the values of the device it is asked about', () => {
    const result = classifyDifferences(diffJson(RECORDED, EXPECTED_RUN), manifest(), 'api99-other');

    assert.deepEqual(result.unmatched.map((entry) => entry.path), ['A.capture.image.encoded']);
    assert.deepEqual(result.missing, []);
  });

  it('treats a value that is left out as "not present"', () => {
    const withRemoval = manifest();
    withRemoval.devices[DEVICE].values.push({ decision: 'S3', path: 'A.captureSample.image', expected: { kind: 'base64' } });
    const recorded = clone(RECORDED);
    recorded.A.captureSample.image = { kind: 'base64' };

    const result = classifyDifferences(diffJson(recorded, EXPECTED_RUN), withRemoval, DEVICE);

    assert.deepEqual(result.unmatched, []);
    assert.ok(result.matched.some((entry) => entry.path === 'A.captureSample.image' && entry.by === 'value'));
  });
});

describe('classifyChecks', () => {
  const checks = (overrides = {}) => [
    { id: 'A/ready-after-start', status: 'passed' },
    { id: 'A/sample-jpeg', status: 'failed', actual: 'captureSample is not available in this build (migration stage 2)', ...overrides },
    { id: 'snapshot', status: 'failed' },
  ];

  it('names a listed failure as changed and ignores the ids judged elsewhere', () => {
    const result = classifyChecks(checks(), manifest(), ['snapshot']);

    assert.deepEqual(result.changed.map((entry) => `${entry.id} -> ${entry.decision}`), ['A/sample-jpeg -> S3']);
    assert.deepEqual(result.unexpected, []);
    assert.deepEqual(result.missing, []);
  });

  it('reports a failure nobody listed', () => {
    const result = classifyChecks([...checks(), { id: 'K/ready-again-after-resume', status: 'failed', actual: false }], manifest(), ['snapshot']);

    assert.deepEqual(result.unexpected.map((entry) => entry.id), ['K/ready-again-after-resume']);
  });

  it('does not accept a listed failure with another observation', () => {
    const result = classifyChecks(checks({ actual: 'the app process ended' }), manifest(), ['snapshot']);

    assert.deepEqual(result.changed, []);
    assert.deepEqual(result.unexpected.map((entry) => entry.id), ['A/sample-jpeg']);
  });

  it('never counts a blocked or skipped check as changed or passed', () => {
    const result = classifyChecks(
      [
        { id: 'A/sample-jpeg', status: 'blocked' },
        { id: 'I/default-is-rear', status: 'not run' },
      ],
      manifest(),
    );

    assert.deepEqual(result.changed, []);
    assert.deepEqual(result.unexpected.map((entry) => `${entry.id}: ${entry.status}`), ['A/sample-jpeg: blocked', 'I/default-is-rear: not run']);
  });

  it('reports a listed check that passed, or that the run does not have, as missing', () => {
    const passed = classifyChecks(checks({ status: 'passed' }), manifest(), ['snapshot']);
    assert.deepEqual(passed.missing.map((entry) => entry.id), ['A/sample-jpeg']);

    const absent = classifyChecks([{ id: 'A/ready-after-start', status: 'passed' }], manifest());
    assert.deepEqual(absent.missing.map((entry) => entry.reason), ['the run has no check with this id']);
  });
});

describe('totals and report', () => {
  it('counts differences and checks per decision and marks the temporary ones', () => {
    const differences = classifyDifferences(diffJson(RECORDED, EXPECTED_RUN), manifest(), DEVICE);
    const checks = classifyChecks([{ id: 'A/sample-jpeg', status: 'failed', actual: 'migration stage 2' }], manifest());

    const totals = totalsByDecision(manifest(), differences.matched, checks.changed);

    assert.deepEqual(
      Object.fromEntries(Object.entries(totals).map(([id, total]) => [id, [total.differences, total.checks, total.temporary]])),
      { D1: [1, 0, false], S3: [2, 1, true], D17: [1, 0, false] },
    );
  });

  it('renders the totals first and lists every item, including the unmatched ones', () => {
    const run = clone(EXPECTED_RUN);
    run.A.capture.outcome = 'rejected';
    const differences = classifyDifferences(diffJson(RECORDED, run), manifest(), DEVICE);
    const checks = classifyChecks([{ id: 'A/sample-jpeg', status: 'failed', actual: 'migration stage 2' }], manifest());

    const text = renderMarkdown({
      title: 'Example',
      snapshotName: 'e2e/baseline/x.json',
      deviceKey: DEVICE,
      manifestName: 'm.json',
      manifest: manifest(),
      differences,
      checks,
    });

    assert.match(text, /Differences from the snapshot: 5 — 4 named by the manifest, \*\*1 not named \(regressions\)\*\*/);
    assert.match(text, /\| S3 \| temporary \(next stage removes it\) \| 2 \| 1 \|/);
    assert.match(text, /## Differences not named by the manifest \(1\)\n\n\| Path/);
    assert.match(text, /\| A\.capture\.outcome \| resolved \| rejected \|/);
    assert.ok(text.indexOf('## Totals by decision') < text.indexOf('## Differences not named'));
  });
});

// The manifest that judges the CameraX backend at migration stage 3C, as it is checked in. Every
// method is implemented at this stage: nothing in it may accept a method that is turned away as
// unavailable, a recording without its file or a call that does not settle. What it accepts about
// recording is each deliberate correction, on the path of the call it is about and with its exact
// message.
describe('the stage 3C manifest (e2e/expected-changes/android-camerax-stage3c.json)', () => {
  const STAGE3C = loadManifest(join(dirname(fileURLToPath(import.meta.url)), '..', 'expected-changes', 'android-camerax-stage3c.json'));
  const RECORDING = ['startRecordVideo', 'stopRecordVideo'];
  const EARLIER = ['getSupportedFlashModes', 'setFlashMode', 'setOpacity', 'captureSample'];
  const placeholder = (method, stage = '3b') => `${method} is not available in this build (migration stage ${stage})`;
  const NPE = "Attempt to invoke virtual method 'void android.media.MediaRecorder.stop()' on a null object reference";
  const NO_DEVICE = 'api00-1x1-1dpi';
  const sort = (differences) => classifyDifferences(differences, STAGE3C, NO_DEVICE);
  const accepted = (difference) => sort([difference]).matched.map((entry) => entry.decision);
  const failed = (id, actual) => classifyChecks([{ id, status: 'failed', actual }], STAGE3C).changed.length;

  it('names the backend build it judges and has nothing temporary left', () => {
    assert.equal(STAGE3C.backendMarker, 'backend=camerax stage=3c');
    assert.deepEqual(STAGE3C.temporary, []);
    assert.equal(STAGE3C.decisions.S3, undefined);
    for (const decision of ['D1', 'D1s', 'D11b', 'D6', 'C1', 'C9', 'C10', 'C11', 'C12', 'F2', 'D5']) {
      assert.ok(STAGE3C.decisions[decision], decision);
    }
    // No stage's placeholder is named anywhere in it.
    assert.doesNotMatch(JSON.stringify(STAGE3C), /not available in this build|migration stage (2|3a|3b)\)/);
    assert.doesNotMatch(JSON.stringify(STAGE3C.rules.map((rule) => rule.id)), /placeholder/);
  });

  it('accepts no placeholder rejection of the recording methods: this stage implements them', () => {
    for (const method of RECORDING) {
      for (const difference of [
        { path: `R.${method}.error`, actual: placeholder(method) },
        { path: `R.${method}.error`, actual: placeholder(method, '3c') },
        { path: `R2.${method}.error`, actual: placeholder(method) },
        { path: `H.${method}:some-variant.error`, expected: 'an old Camera1 message', actual: placeholder(method) },
        { path: `R.${method}.outcome`, expected: 'resolved', actual: 'rejected' },
        { path: `R2.${method}.outcome`, expected: 'resolved', actual: 'rejected' },
        { path: `R.${method}.outcome`, expected: 'resolved', actual: 'unsettled' },
        { path: `R.${method}.result`, expected: { videoFilePath: '/data/user/0/app/cache/videoTmp<_n>.mp4' } },
      ]) {
        assert.deepEqual(accepted(difference), [], `${difference.path} ${JSON.stringify(difference.actual)}`);
      }
    }
    // A recording without a file, without one of its tracks, or with another result shape is a regression.
    for (const difference of [
      { path: 'R.recording:container', expected: { isMp4: true, tracks: ['soun', 'vide'] } },
      { path: 'R2.recording:container', expected: { isMp4: true, tracks: ['soun', 'vide'] } },
      { path: 'R.recording:container.isMp4', expected: true, actual: false },
      { path: 'R.recording:container.tracks.0', expected: 'soun', actual: 'vide' },
      { path: 'R.recording:container.tracks.1', expected: 'vide' },
      { path: 'R.stopRecordVideo.result.videoFilePath', expected: '/data/user/0/app/cache/videoTmp<_n>.mp4', actual: '/sdcard/Movies/video.mp4' },
      { path: 'R4.capture.stopRecordVideoAfterwards', expected: 'resolved', actual: 'rejected: no video recording in progress' },
      { path: 'R4.captureSample.outcome', expected: 'resolved', actual: 'rejected' },
      { path: 'R3.capture.outcome', expected: 'resolved', actual: 'rejected' },
      { path: 'R3.capture.stopRecordVideoAfterwards', expected: 'resolved', actual: 'rejected: no video recording in progress' },
    ]) {
      assert.deepEqual(accepted(difference), [], difference.path);
    }
    for (const [id, actual] of [
      ['R/start-resolves-immediately', { outcome: 'rejected', error: placeholder('startRecordVideo'), ms: 12 }],
      ['R/stop-returns-path', placeholder('stopRecordVideo')],
      ['R/stop-returns-path', 'no video recording in progress'],
      ['R/file-is-playable-container', null],
      ['R2/start-resolves', { outcome: 'rejected', error: 'camera preview is not ready' }],
      ['R2/file-is-readable', 'no file path in the result'],
      ['R2/max-duration-honoured', { durationSeconds: 4.1, acceptedSeconds: [1, 2.5] }],
      ['R3/observed', undefined],
      ['R4/observed', undefined],
    ]) {
      assert.equal(failed(id, actual), 0, id);
    }
  });

  it('accepts stopRecordVideo() with nothing recorded saying so, in place of the internal exception, and only there', () => {
    const path = 'R.stopRecordVideo:nothing-recording.error';
    assert.deepEqual(accepted({ path, expected: NPE, actual: 'no video recording in progress' }), ['C12']);
    assert.deepEqual(accepted({ path, expected: NPE, actual: 'Camera is not running' }), []);
    assert.deepEqual(accepted({ path, expected: NPE, actual: placeholder('stopRecordVideo') }), []);
    assert.deepEqual(accepted({ path, expected: NPE }), []);
    assert.deepEqual(accepted({ path: 'R.stopRecordVideo.error', actual: 'no video recording in progress' }), []);
    assert.deepEqual(accepted({ path: 'R2.stopRecordVideo.error', actual: 'no video recording in progress' }), []);
    assert.deepEqual(accepted({ path: 'R.stopRecordVideo:nothing-recording.outcome', expected: 'rejected', actual: 'resolved' }), []);
  });

  it('accepts each call that is turned away during a recording on its own path, with its own message', () => {
    const cases = {
      'second-startRecordVideo': ['C9', 'app-terminated', 'a video recording is already in progress'],
      captureSample: ['C10', 'unsettled', 'captureSample is not available while recording'],
      flip: ['C11', 'resolved', 'a video recording is in progress'],
    };
    for (const [call, [decision, before, message]] of Object.entries(cases)) {
      assert.deepEqual(accepted({ path: `R3.${call}.outcome`, expected: before, actual: 'rejected' }), [decision], call);
      assert.deepEqual(accepted({ path: `R3.${call}.error`, actual: message }), [decision], call);
      // Not with another call's message, not resolved, not unsettled, and not in another case.
      for (const [other, [, , otherMessage]] of Object.entries(cases)) {
        if (other !== call) {
          assert.deepEqual(accepted({ path: `R3.${call}.error`, actual: otherMessage }), [], `${call} with the message of ${other}`);
        }
      }
      assert.deepEqual(accepted({ path: `R3.${call}.error`, actual: 'Camera is not running' }), [], call);
      assert.deepEqual(accepted({ path: `R3.${call}.error`, actual: placeholder('startRecordVideo') }), [], call);
      assert.deepEqual(accepted({ path: `R3.${call}.outcome`, expected: before, actual: 'app-terminated' }), [], call);
      assert.deepEqual(accepted({ path: `R4.${call}.outcome`, expected: 'resolved', actual: 'rejected' }), [], call);
      assert.deepEqual(accepted({ path: `R4.${call}.error`, actual: message }), [], call);
    }
    assert.deepEqual(accepted({ path: 'R3.captureSample.outcome', expected: 'unsettled', actual: 'resolved' }), []);
    assert.deepEqual(accepted({ path: 'R3.flip.outcome', expected: 'resolved', actual: 'unsettled' }), []);
    // The app survives the second start, and the recording it did not disturb is stopped afterwards.
    assert.deepEqual(accepted({ path: 'R3.second-startRecordVideo.appSurvived', expected: false, actual: true }), ['C9']);
    assert.deepEqual(accepted({ path: 'R3.second-startRecordVideo.appSurvivedStopRecordVideo', actual: true }), ['C9']);
    assert.deepEqual(accepted({ path: 'R3.second-startRecordVideo.stopRecordVideoAfterwards', actual: 'resolved' }), ['C9']);
    assert.deepEqual(accepted({ path: 'R3.second-startRecordVideo.stopRecordVideoAfterwards', actual: 'rejected: no video recording in progress' }), []);
    assert.deepEqual(accepted({ path: 'R3.second-startRecordVideo.appSurvivedStopRecordVideo', actual: false }), []);
    // No other call of the case may stop surviving, or stop giving its recording afterwards.
    for (const call of ['capture', 'captureSample', 'flip', 'stop']) {
      assert.deepEqual(accepted({ path: `R3.${call}.appSurvived`, expected: true, actual: false }), [], call);
      assert.deepEqual(accepted({ path: `R3.${call}.appSurvivedStopRecordVideo`, expected: true, actual: false }), [], call);
    }
    for (const call of ['capture', 'captureSample', 'flip']) {
      assert.deepEqual(accepted({ path: `R3.${call}.stopRecordVideoAfterwards`, expected: 'resolved', actual: 'rejected: no video recording in progress' }), [], call);
    }
  });

  it('accepts the recording that is kept when the preview is stopped, and only as a file', () => {
    const path = 'R3.stop.stopRecordVideoAfterwards';
    assert.deepEqual(accepted({ path, expected: 'rejected: Camera is not running', actual: 'resolved' }), ['F2']);
    assert.deepEqual(accepted({ path, expected: 'rejected: Camera is not running', actual: 'rejected: no video recording in progress' }), []);
    assert.deepEqual(accepted({ path, expected: 'rejected: Camera is not running', actual: 'unsettled' }), []);
    assert.deepEqual(accepted({ path: 'R3.stop.outcome', expected: 'resolved', actual: 'rejected' }), []);
    assert.deepEqual(accepted({ path: 'R4.capture.stopRecordVideoAfterwards', expected: 'resolved', actual: 'rejected: Camera is not running' }), []);
  });

  it('accepts the app surviving a recording without the microphone permission, with the dialog up and no answer yet', () => {
    assert.deepEqual(accepted({ path: 'U.startRecordVideo.appSurvived', expected: false, actual: true }), ['D5']);
    assert.deepEqual(accepted({ path: 'U.start.outcome', expected: 'resolved', actual: 'rejected' }), []);
    assert.deepEqual(accepted({ path: 'R.startRecordVideo.appSurvived', expected: false, actual: true }), []);
    assert.equal(failed('U/crashes-without-microphone', { startRecordVideo: 'no-result', appSurvived: true }), 1);
    // Not when the app ended after all, and not when the call was answered without the permission.
    assert.equal(failed('U/crashes-without-microphone', { startRecordVideo: 'no-result', appSurvived: false }), 0);
    assert.equal(failed('U/crashes-without-microphone', { startRecordVideo: 'resolved', appSurvived: true }), 0);
    assert.equal(failed('U/crashes-without-microphone', { startRecordVideo: 'rejected', appSurvived: true }), 0);
  });

  it('accepts no rejection of flash, opacity or captureSample: earlier stages implemented them', () => {
    for (const method of EARLIER) {
      for (const difference of [
        { path: `A.${method}.error`, actual: placeholder(method) },
        { path: `A.${method}.error`, actual: placeholder(method, '3a') },
        { path: `M.${method}:torch.error`, actual: placeholder(method) },
        { path: `M.${method}.outcome`, expected: 'resolved', actual: 'rejected' },
      ]) {
        assert.deepEqual(accepted(difference), [], `${difference.path} ${JSON.stringify(difference.actual)}`);
      }
    }
    assert.deepEqual(accepted({ path: 'L2.setOpacity.outcome', expected: 'unsettled', actual: 'rejected' }), []);
    assert.deepEqual(accepted({ path: 'A.getSupportedFlashModes.result', expected: { result: ['off', 'auto', 'on', 'torch'] } }), []);
    assert.deepEqual(accepted({ path: 'A.captureSample.outcome', expected: 'resolved', actual: 'rejected' }), []);
    assert.deepEqual(accepted({ path: 'G.captureSample.image', expected: { kind: 'base64' } }), []);
    assert.deepEqual(accepted({ path: 'J.capture-with-sample.groups.0.calls.1.outcome', expected: 'resolved', actual: 'rejected' }), []);
    assert.deepEqual(accepted({ path: 'F1.aspectDeltaPercent.sample', expected: 33.3, actual: null }), []);
    // A sample is turned away only next to a recording: its message is no expected change anywhere else.
    for (const path of ['A.captureSample.error', 'H.captureSample:again.error', 'J.overlapping-sample.groups.0.calls.0.error', 'K.captureSample.error']) {
      assert.deepEqual(accepted({ path, actual: 'captureSample is not available while recording' }), [], path);
    }
    // The flash modes Camera1 set are all still set: a mode that is missing from the run is a regression.
    for (const mode of ['off', 'auto', 'on', 'torch']) {
      assert.deepEqual(accepted({ path: `M.setFlashMode:${mode}`, expected: { outcome: 'resolved' } }), [], mode);
    }
    assert.equal(failed('A/flash-modes', undefined), 0);
    assert.equal(failed('M/reported-modes-accepted', []), 0);
    assert.equal(failed('M/unknown-mode-rejected', 'resolved'), 0);
    assert.equal(failed('A/sample-jpeg', 'captureSample is not available while recording'), 0);
    assert.equal(failed('G/sample-stays-base64', undefined), 0);
  });

  it('accepts setOpacity() settling where Camera1 never did, and nothing else about it', () => {
    for (const lab of ['L1', 'L2']) {
      assert.deepEqual(accepted({ path: `${lab}.setOpacity.outcome`, expected: 'unsettled', actual: 'resolved' }).length, 1, lab);
      assert.deepEqual(accepted({ path: `${lab}.setOpacity.outcome`, expected: 'unsettled', actual: 'rejected' }), [], lab);
      assert.deepEqual(accepted({ path: `${lab}.setOpacity.error`, actual: 'Camera is not running' }), [], lab);
      assert.equal(failed(`${lab}/set-opacity-never-settles`, { outcome: 'resolved' }), 1, lab);
      assert.equal(failed(`${lab}/set-opacity-never-settles`, { outcome: 'rejected', error: 'Camera is not running' }), 0, lab);
      // The preview must stay usable afterwards: that check is not listed, so its failure is a regression.
      assert.equal(failed(`${lab}/usable-afterwards`, 'rejected'), 0, lab);
    }
    // Only in the two opacity cases: a setOpacity() that resolves elsewhere has no recorded "unsettled" to differ from.
    assert.deepEqual(accepted({ path: 'N.setOpacity.outcome', expected: 'unsettled', actual: 'resolved' }), []);
  });

  it('accepts the front lens no longer offering red-eye, and no other change of a flash list', () => {
    assert.deepEqual(accepted({ path: 'C.getSupportedFlashModes.result.result.4', expected: 'red-eye' }), ['D6']);
    for (const difference of [
      { path: 'C.getSupportedFlashModes.result.result.3', expected: 'torch' },
      { path: 'C.getSupportedFlashModes.result.result.4', expected: 'red-eye', actual: 'strobe' },
      { path: 'A.getSupportedFlashModes.result.result.3', expected: 'torch' },
      { path: 'A.getSupportedFlashModes.result.result.0', expected: 'off' },
      { path: 'M.getSupportedFlashModes.result.result.1', expected: 'auto', actual: 'on' },
    ]) {
      assert.deepEqual(accepted(difference), [], difference.path);
    }
  });

  it('accepts a recording message on no path of a call that is not made during a recording', () => {
    const messages = ['a video recording is already in progress', 'a video recording is in progress', 'captureSample is not available while recording', 'no video recording in progress', 'video recording cannot start while a capture is in progress'];
    const calls = ['start', 'stop', 'flip', 'capture', 'capture:resumed', 'captureSample', 'captureSample:again', 'isCameraStarted', 'start:second', 'setOpacity', 'setFlashMode:torch', 'getSupportedFlashModes'];
    for (const call of calls) {
      for (const actual of messages) {
        const { matched, unmatched } = sort([{ path: `K.${call}.error`, actual }]);
        assert.equal(matched.length, 0, `${call} rejecting with "${actual}"`);
        assert.equal(unmatched.length, 1, `${call} rejecting with "${actual}"`);
      }
    }
  });

  it('does not accept a message that only resembles one it names', () => {
    for (const actual of ['no video recording in progress ', 'No video recording in progress', 'failed: no video recording in progress', 'no video recording', null]) {
      assert.deepEqual(accepted({ path: 'R.stopRecordVideo:nothing-recording.error', expected: NPE, actual }), [], JSON.stringify(actual));
    }
    for (const actual of ['a video recording is in progress', 'a video recording is already in progress.', 'video recording is already in progress']) {
      assert.deepEqual(accepted({ path: 'R3.second-startRecordVideo.error', actual }), [], JSON.stringify(actual));
    }
  });

  it('has no rule that accepts an error on a path it does not name', () => {
    for (const rule of STAGE3C.rules) {
      assert.doesNotMatch(rule.path, /^\^\(?\.[+*]/, rule.id);
      if (/error\$$/.test(rule.path)) {
        assert.ok(rule.actual && 'equals' in rule.actual, `${rule.id}: an error is accepted only with its exact text`);
      }
    }
  });
});
