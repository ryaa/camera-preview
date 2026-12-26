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

// The manifest that judges the CameraX backend at migration stage 3B, as it is checked in. A rule in
// it must accept a placeholder rejection only where a recording method was called and only with that
// method's own message - and nothing in it may accept a rejection of captureSample or of the flash
// and opacity methods, which this stage implements.
describe('the stage 3B manifest (e2e/expected-changes/android-camerax-stage3b.json)', () => {
  const STAGE3B = loadManifest(join(dirname(fileURLToPath(import.meta.url)), '..', 'expected-changes', 'android-camerax-stage3b.json'));
  const METHODS = ['startRecordVideo', 'stopRecordVideo'];
  const IMPLEMENTED = ['getSupportedFlashModes', 'setFlashMode', 'setOpacity'];
  const placeholder = (method) => `${method} is not available in this build (migration stage 3b)`;
  const earlier = (method) => `${method} is not available in this build (migration stage 3a)`;
  const NO_DEVICE = 'api00-1x1-1dpi';
  const sort = (differences) => classifyDifferences(differences, STAGE3B, NO_DEVICE);
  const failed = (id, actual) => classifyChecks([{ id, status: 'failed', actual }], STAGE3B).changed.length;

  it('names the backend build it judges and keeps only the recording methods as temporary', () => {
    assert.equal(STAGE3B.backendMarker, 'backend=camerax stage=3b');
    assert.deepEqual(STAGE3B.temporary, ['S3']);
    assert.match(STAGE3B.decisions.S3, /^Temporary: startRecordVideo and stopRecordVideo reject/);
    assert.ok(STAGE3B.decisions.D11b);
    assert.ok(STAGE3B.decisions.D1s);
    assert.ok(STAGE3B.decisions.D6);
    assert.ok(STAGE3B.decisions.C1);
    assert.doesNotMatch(JSON.stringify(STAGE3B), /migration stage (2|3a)/);
    // Nothing temporary is about flash or opacity any more.
    const temporary = [...STAGE3B.rules, ...STAGE3B.checks].filter((entry) => entry.decision === 'S3');
    assert.ok(temporary.length > 0);
    for (const entry of temporary) {
      assert.doesNotMatch(JSON.stringify(entry), /Flash|Opacity/, entry.id);
    }
  });

  it('accepts each recording method’s own message on that method’s own path', () => {
    const differences = METHODS.flatMap((method) => [
      { path: `R.${method}.error`, actual: placeholder(method) },
      { path: `H.${method}:some-variant.error`, expected: 'an old Camera1 message', actual: placeholder(method) },
    ]);

    const { matched, unmatched } = sort(differences);

    assert.deepEqual(unmatched, []);
    assert.equal(matched.length, 4);
    assert.deepEqual([...new Set(matched.map((entry) => entry.decision))], ['S3']);
    assert.deepEqual(
      [...new Set(matched.map((entry) => entry.by))].sort(),
      METHODS.map((method) => `rule placeholder-message-${method}`).sort(),
    );
  });

  it('does not accept the other recording method’s message on a placeholder path', () => {
    for (const called of METHODS) {
      for (const named of METHODS.filter((method) => method !== called)) {
        const { matched, unmatched } = sort([{ path: `R.${called}.error`, actual: placeholder(named) }]);
        assert.equal(matched.length, 0, `${called} rejecting with the message of ${named}`);
        assert.equal(unmatched.length, 1, `${called} rejecting with the message of ${named}`);
      }
    }
  });

  it('accepts no rejection of flash or opacity: this stage implements them', () => {
    for (const method of IMPLEMENTED) {
      const rejections = [
        { path: `A.${method}.error`, actual: placeholder(method) },
        { path: `A.${method}.error`, actual: earlier(method) },
        { path: `M.${method}:torch.error`, actual: placeholder(method) },
        { path: `M.${method}.outcome`, expected: 'resolved', actual: 'rejected' },
        { path: `L2.${method}.outcome`, expected: 'unsettled', actual: 'rejected' },
        { path: `A.${method}.result`, expected: { result: ['off', 'auto', 'on', 'torch'] } },
      ];
      for (const difference of rejections) {
        const { matched, unmatched } = sort([difference]);
        assert.equal(matched.length, 0, `${difference.path} ${JSON.stringify(difference.actual)}`);
        assert.equal(unmatched.length, 1, difference.path);
      }
    }
    // The flash modes Camera1 set are all still set: a mode that is missing from the run is a regression.
    for (const mode of ['off', 'auto', 'on', 'torch']) {
      assert.equal(sort([{ path: `M.setFlashMode:${mode}`, expected: { outcome: 'resolved' } }]).matched.length, 0, mode);
    }
    assert.equal(failed('A/flash-modes', undefined), 0);
    assert.equal(failed('M/reported-modes-accepted', []), 0);
    assert.equal(failed('M/unknown-mode-rejected', placeholder('setFlashMode')), 0);
    assert.equal(failed('M/unknown-mode-rejected', 'resolved'), 0);
  });

  it('accepts setOpacity() settling where Camera1 never did, and nothing else about it', () => {
    for (const lab of ['L1', 'L2']) {
      assert.equal(sort([{ path: `${lab}.setOpacity.outcome`, expected: 'unsettled', actual: 'resolved' }]).matched.length, 1, lab);
      assert.equal(sort([{ path: `${lab}.setOpacity.outcome`, expected: 'unsettled', actual: 'rejected' }]).matched.length, 0, lab);
      assert.equal(sort([{ path: `${lab}.setOpacity.error`, actual: 'Camera is not running' }]).matched.length, 0, lab);
      assert.equal(failed(`${lab}/set-opacity-never-settles`, { outcome: 'resolved' }), 1, lab);
      assert.equal(failed(`${lab}/set-opacity-never-settles`, { outcome: 'rejected', error: placeholder('setOpacity') }), 0, lab);
      assert.equal(failed(`${lab}/set-opacity-never-settles`, { outcome: 'rejected', error: 'Camera is not running' }), 0, lab);
      // The preview must stay usable afterwards: that check is not listed, so its failure is a regression.
      assert.equal(failed(`${lab}/usable-afterwards`, 'rejected'), 0, lab);
    }
    // Only in the two opacity cases: a setOpacity() that resolves elsewhere has no recorded "unsettled" to differ from.
    assert.equal(sort([{ path: 'N.setOpacity.outcome', expected: 'unsettled', actual: 'resolved' }]).matched.length, 0);
  });

  it('accepts the front lens no longer offering red-eye, and no other change of a flash list', () => {
    const redEye = { path: 'C.getSupportedFlashModes.result.result.4', expected: 'red-eye' };
    assert.equal(sort([redEye]).matched.length, 1);
    assert.equal(sort([redEye]).matched[0].decision, 'D6');
    for (const difference of [
      { path: 'C.getSupportedFlashModes.result.result.3', expected: 'torch' },
      { path: 'C.getSupportedFlashModes.result.result.4', expected: 'red-eye', actual: 'strobe' },
      { path: 'A.getSupportedFlashModes.result.result.3', expected: 'torch' },
      { path: 'A.getSupportedFlashModes.result.result.0', expected: 'off' },
      { path: 'M.getSupportedFlashModes.result.result.1', expected: 'auto', actual: 'on' },
    ]) {
      assert.equal(sort([difference]).matched.length, 0, difference.path);
    }
  });

  it('does not accept a placeholder message on the path of an implemented call (K.capture:resumed.error naming stopRecordVideo)', () => {
    const reviewed = sort([{ path: 'K.capture:resumed.error', actual: placeholder('stopRecordVideo') }]);
    assert.equal(reviewed.matched.length, 0);
    assert.equal(reviewed.unmatched.length, 1);

    const calls = ['start', 'stop', 'flip', 'capture', 'capture:resumed', 'captureSample', 'captureSample:again', 'isCameraStarted', 'start:second', 'setOpacity', 'setFlashMode:torch', 'getSupportedFlashModes'];
    for (const call of calls) {
      for (const method of METHODS) {
        const { matched, unmatched } = sort([{ path: `K.${call}.error`, actual: placeholder(method) }]);
        assert.equal(matched.length, 0, `${call} rejecting with the placeholder of ${method}`);
        assert.equal(unmatched.length, 1, `${call} rejecting with the placeholder of ${method}`);
      }
    }
  });

  it('accepts no rejection of captureSample: stage 3A implemented it', () => {
    const rejections = [
      { path: 'A.captureSample.error', actual: 'captureSample is not available in this build (migration stage 3b)' },
      { path: 'A.captureSample.error', actual: 'captureSample is not available in this build (migration stage 2)' },
      { path: 'A.captureSample.outcome', expected: 'resolved', actual: 'rejected' },
      { path: 'G.captureSample.image', expected: { kind: 'base64' } },
      { path: 'J.overlapping-sample.groups.0.calls.0.outcome', expected: 'resolved', actual: 'rejected' },
      { path: 'J.capture-with-sample.groups.0.calls.1.outcome', expected: 'resolved', actual: 'rejected' },
      { path: 'J.capture-with-sample.groups.0.calls.1.error', actual: 'captureSample is not available in this build (migration stage 3b)' },
      { path: 'F1.aspectDeltaPercent.sample', expected: 33.3, actual: null },
    ];
    for (const difference of rejections) {
      const { matched, unmatched } = sort([difference]);
      assert.equal(matched.length, 0, difference.path);
      assert.equal(unmatched.length, 1, difference.path);
    }
    assert.equal(failed('A/sample-jpeg', 'captureSample is not available in this build (migration stage 3b)'), 0);
    assert.equal(failed('G/sample-stays-base64', undefined), 0);
  });

  it('does not accept a message that only resembles the placeholder', () => {
    for (const actual of [
      'stopRecordVideo is not available in this build (migration stage 2)',
      'stopRecordVideo is not available in this build (migration stage 3)',
      'stopRecordVideo is not available in this build (migration stage 3a)',
      'stopRecordVideo is not available in this build (migration stage 3b) ',
      'failed: stopRecordVideo is not available in this build (migration stage 3b)',
      'stopRecordVideo is not available',
      null,
    ]) {
      const { matched } = sort([{ path: 'R.stopRecordVideo.error', actual }]);
      assert.equal(matched.length, 0, JSON.stringify(actual));
    }
  });

  it('accepts the named nested case only with the message of the method that was called there', () => {
    assert.equal(sort([{ path: 'R3.second-startRecordVideo.error', actual: placeholder('startRecordVideo') }]).matched.length, 1);
    assert.equal(sort([{ path: 'R3.second-startRecordVideo.error', actual: placeholder('stopRecordVideo') }]).matched.length, 0);
    // The calls of the concurrency lab are all implemented: an error there is never expected.
    for (const path of [
      'J.overlapping-sample.groups.0.calls.0.error',
      'J.overlapping-sample.groups.1.calls.0.error',
      'J.capture-with-sample.groups.0.calls.0.error',
      'J.capture-with-sample.groups.0.calls.1.error',
      'J.overlapping-capture.groups.0.calls.1.error',
    ]) {
      for (const method of [...METHODS, ...IMPLEMENTED]) {
        assert.equal(sort([{ path, actual: placeholder(method) }]).matched.length, 0, `${path} with the placeholder of ${method}`);
      }
    }
  });

  it('has no rule that accepts an error on a path it does not name', () => {
    for (const rule of STAGE3B.rules) {
      assert.doesNotMatch(rule.path, /^\^\(?\.[+*]/, rule.id);
      if (/error\$$/.test(rule.path)) {
        assert.ok(rule.actual && 'equals' in rule.actual, `${rule.id}: an error is accepted only with its exact text`);
      }
    }
  });

  it('accepts a listed check only with that check’s own observation', () => {
    assert.equal(failed('R/stop-returns-path', placeholder('stopRecordVideo')), 1);
    assert.equal(failed('R/stop-returns-path', placeholder('startRecordVideo')), 0);
    assert.equal(failed('R/stop-returns-path', earlier('stopRecordVideo')), 0);
    assert.equal(failed('R/start-resolves-immediately', { outcome: 'rejected', error: placeholder('startRecordVideo'), ms: 12 }), 1);
    assert.equal(failed('R/start-resolves-immediately', { outcome: 'rejected', error: placeholder('stopRecordVideo'), ms: 12 }), 0);
    assert.equal(failed('U/crashes-without-microphone', { startRecordVideo: 'rejected', appSurvived: true }), 1);
    assert.equal(failed('U/crashes-without-microphone', { startRecordVideo: 'rejected', appSurvived: false }), 0);
  });
});
