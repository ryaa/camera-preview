// Judges a run against a recorded snapshot of ANOTHER backend, with the intended differences written
// down beforehand.
//
// The recorded snapshots under e2e/baseline/ describe the Camera1 backend and are never rewritten to
// make a replacement backend pass. Instead, an expected-change manifest lists every difference the
// replacement is meant to show, and each entry names the decision or correction it implements.
// A run is then sorted into three piles:
//
//   matched    a difference (or a failed check) the manifest names           -> "changed", by decision
//   unmatched  a difference (or a failed check) the manifest does not name   -> a regression
//   missing    a change the manifest names that the run did not show         -> the change did not happen
//
// Only the first pile is acceptable. Nothing here reads or writes a snapshot file.
//
// Manifest (JSON):
//   {
//     "decisions": { "<id>": "<what was decided>" },
//     "temporary": ["<decision id>", …],             // entries that a later stage must remove
//     "rules":   [ { "id", "decision", "path": "<regex>", "expected"?: matcher, "actual"?: matcher } ],
//     "devices": { "<device key>": { "values": [ { "decision", "path", "expected"?, "actual"? } ] } },
//     "checks":  [ { "id", "decision", "actual"?: matcher } ]
//   }
//
// A rule is a pattern over difference paths and may match any number of differences. A device value
// names one path with its exact old and new value; a value that is left out means "not present".
// A matcher is one of { "equals": value } · { "matches": "<regex on the JSON text>" } ·
// { "absent": true } · { "present": true }.
import { readFileSync } from 'node:fs';

const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);

function matcherAccepts(matcher, value) {
  if (matcher === undefined) {
    return true;
  }
  if ('equals' in matcher) {
    return same(matcher.equals, value);
  }
  if ('matches' in matcher) {
    return value !== undefined && new RegExp(matcher.matches).test(typeof value === 'string' ? value : JSON.stringify(value));
  }
  if (matcher.absent === true) {
    return value === undefined;
  }
  if (matcher.present === true) {
    return value !== undefined;
  }
  return false;
}

const MATCHER_KEYS = ['equals', 'matches', 'absent', 'present'];

/** @returns {string[]} what is wrong with the manifest; empty when it is usable */
export function validateManifest(manifest) {
  const problems = [];
  const decisions = manifest?.decisions;
  if (typeof decisions !== 'object' || decisions === null || Object.keys(decisions).length === 0) {
    return ['the manifest has no "decisions"'];
  }
  const known = (entry, where) => {
    if (!entry.decision || !(entry.decision in decisions)) {
      problems.push(`${where}: decision ${JSON.stringify(entry.decision)} is not listed under "decisions"`);
    }
  };
  const matcher = (value, where) => {
    if (value !== undefined && (typeof value !== 'object' || value === null || !MATCHER_KEYS.some((key) => key in value))) {
      problems.push(`${where}: a matcher needs one of ${MATCHER_KEYS.join(', ')}`);
    }
  };
  for (const id of manifest.temporary ?? []) {
    if (!(id in decisions)) {
      problems.push(`temporary: ${id} is not listed under "decisions"`);
    }
  }
  const ruleIds = new Set();
  for (const [index, rule] of (manifest.rules ?? []).entries()) {
    const where = `rules[${index}]${rule.id ? ` (${rule.id})` : ''}`;
    if (!rule.id || ruleIds.has(rule.id)) {
      problems.push(`${where}: every rule needs its own id`);
    }
    ruleIds.add(rule.id);
    known(rule, where);
    try {
      new RegExp(rule.path);
    } catch {
      problems.push(`${where}: "path" is not a regular expression`);
    }
    if (typeof rule.path !== 'string' || !rule.path.startsWith('^') || !rule.path.endsWith('$')) {
      problems.push(`${where}: "path" must be anchored with ^ and $ so that it cannot match more than it says`);
    }
    if (typeof rule.path === 'string' && /^\^\(?\.[+*]/.test(rule.path)) {
      // "^.+\.error$" reads "any error anywhere": such a rule turns a failure of an implemented
      // call into an expected change as long as its text looks right.
      problems.push(`${where}: "path" must begin with the case or the call it is about, not with a wildcard`);
    }
    matcher(rule.expected, `${where}.expected`);
    matcher(rule.actual, `${where}.actual`);
    if (rule.expected === undefined && rule.actual === undefined) {
      problems.push(`${where}: a rule must constrain the old or the new value`);
    }
  }
  for (const [key, device] of Object.entries(manifest.devices ?? {})) {
    const paths = new Set();
    for (const [index, value] of (device.values ?? []).entries()) {
      const where = `devices.${key}.values[${index}]`;
      known(value, where);
      if (typeof value.path !== 'string' || paths.has(value.path)) {
        problems.push(`${where}: every value needs its own path`);
      }
      paths.add(value.path);
      if (same(value.expected, value.actual)) {
        problems.push(`${where}: the old and the new value are the same`);
      }
    }
  }
  const checkIds = new Set();
  for (const [index, check] of (manifest.checks ?? []).entries()) {
    const where = `checks[${index}]${check.id ? ` (${check.id})` : ''}`;
    if (!check.id || checkIds.has(check.id)) {
      problems.push(`${where}: every check needs its own id`);
    }
    checkIds.add(check.id);
    known(check, where);
    matcher(check.actual, `${where}.actual`);
  }
  return problems;
}

export function loadManifest(path) {
  const manifest = JSON.parse(readFileSync(path, 'utf8'));
  const problems = validateManifest(manifest);
  if (problems.length > 0) {
    throw new Error(`expected-change manifest ${path} is not usable:\n  ${problems.join('\n  ')}`);
  }
  return manifest;
}

/**
 * Sorts the differences between the recorded snapshot and this run.
 *
 * @param {Array<{ path: string, expected?: unknown, actual?: unknown }>} differences from diffJson()
 * @returns {{ matched: object[], unmatched: object[], missing: object[] }}
 */
export function classifyDifferences(differences, manifest, deviceKey) {
  const values = manifest.devices?.[deviceKey]?.values ?? [];
  const valueByPath = new Map(values.map((value) => [value.path, value]));
  const rules = (manifest.rules ?? []).map((rule) => ({ ...rule, pattern: new RegExp(rule.path) }));
  const seen = new Set();
  const matched = [];
  const unmatched = [];

  for (const difference of differences) {
    const value = valueByPath.get(difference.path);
    if (value) {
      seen.add(value.path);
      if (same(value.expected, difference.expected) && same(value.actual, difference.actual)) {
        matched.push({ ...difference, decision: value.decision, by: 'value' });
      } else {
        // The path is expected to change, but not from or to these values.
        unmatched.push({ ...difference, manifest: { expected: value.expected, actual: value.actual, decision: value.decision } });
      }
      continue;
    }
    const rule = rules.find(
      (candidate) =>
        candidate.pattern.test(difference.path) &&
        matcherAccepts(candidate.expected, difference.expected) &&
        matcherAccepts(candidate.actual, difference.actual),
    );
    if (rule) {
      matched.push({ ...difference, decision: rule.decision, by: `rule ${rule.id}` });
    } else {
      unmatched.push(difference);
    }
  }

  const missing = values.filter((value) => !seen.has(value.path)).map((value) => ({ ...value, reason: 'the run shows no difference at this path' }));
  return { matched, unmatched, missing };
}

/**
 * Sorts the checks of a run that did not pass.
 *
 * @param {Array<{ id: string, status: string, actual?: unknown }>} checks all checks of the run
 * @param {string[]} [ignore] ids that are judged elsewhere (the snapshot comparison itself)
 * @returns {{ changed: object[], unexpected: object[], missing: object[] }}
 */
export function classifyChecks(checks, manifest, ignore = []) {
  const listed = new Map((manifest.checks ?? []).map((check) => [check.id, check]));
  const changed = [];
  const unexpected = [];
  const missing = [];
  const seen = new Set();

  for (const check of checks) {
    if (ignore.includes(check.id)) {
      continue;
    }
    const entry = listed.get(check.id);
    if (entry) {
      seen.add(check.id);
    }
    if (check.status === 'passed') {
      if (entry) {
        missing.push({ id: check.id, decision: entry.decision, reason: 'the check passed, so the listed change did not happen' });
      }
      continue;
    }
    if (check.status === 'failed' && entry && matcherAccepts(entry.actual, check.actual)) {
      changed.push({ id: check.id, decision: entry.decision, actual: check.actual });
    } else {
      // A failure nobody listed, a listed failure with another observation, or a check that was
      // blocked or not run: none of these is an expected change, and none counts as passed.
      unexpected.push({ id: check.id, status: check.status, actual: check.actual, manifest: entry ? { decision: entry.decision, actual: entry.actual } : undefined });
    }
  }
  for (const [id, entry] of listed) {
    if (!seen.has(id)) {
      missing.push({ id, decision: entry.decision, reason: 'the run has no check with this id' });
    }
  }
  return { changed, unexpected, missing };
}

/** Counts per decision, for the totals a reader sees first. */
export function totalsByDecision(manifest, matchedDifferences, changedChecks) {
  const totals = {};
  const bump = (decision, key) => {
    totals[decision] ??= { differences: 0, checks: 0, temporary: (manifest.temporary ?? []).includes(decision), what: manifest.decisions[decision] };
    totals[decision][key] += 1;
  };
  matchedDifferences.forEach((entry) => bump(entry.decision, 'differences'));
  changedChecks.forEach((entry) => bump(entry.decision, 'checks'));
  return totals;
}

const cell = (value) => (value === undefined ? '—' : String(typeof value === 'string' ? value : JSON.stringify(value)).replace(/\|/g, '\\|').slice(0, 160));

/** The whole classification as Markdown: totals first, then every single item. */
export function renderMarkdown({ title, snapshotName, deviceKey, manifestName, manifest, differences, checks }) {
  const totals = totalsByDecision(manifest, differences.matched, checks.changed);
  const lines = [
    `# ${title}`,
    '',
    `Recorded snapshot: \`${snapshotName}\` (not modified). Manifest: \`${manifestName}\`. Device key: \`${deviceKey}\`.`,
    '',
    `Differences from the snapshot: ${differences.matched.length + differences.unmatched.length} — ` +
      `${differences.matched.length} named by the manifest, **${differences.unmatched.length} not named (regressions)**, ` +
      `**${differences.missing.length} named but not observed**.`,
    `Checks that did not pass: ${checks.changed.length + checks.unexpected.length} — ` +
      `${checks.changed.length} named by the manifest, **${checks.unexpected.length} not named**, ` +
      `**${checks.missing.length} named but not observed**.`,
    '',
    '## Totals by decision',
    '',
    '| Decision | Kind | Differences | Checks | What was decided |',
    '|---|---|---|---|---|',
  ];
  for (const [decision, total] of Object.entries(totals).sort(([a], [b]) => a.localeCompare(b))) {
    lines.push(`| ${decision} | ${total.temporary ? 'temporary (next stage removes it)' : 'intended'} | ${total.differences} | ${total.checks} | ${cell(total.what)} |`);
  }
  const table = (heading, rows, columns, render) => {
    lines.push('', `## ${heading} (${rows.length})`, '');
    if (rows.length === 0) {
      lines.push('None.');
      return;
    }
    lines.push(`| ${columns.join(' | ')} |`, `|${columns.map(() => '---').join('|')}|`, ...rows.map((row) => `| ${render(row).map(cell).join(' | ')} |`));
  };
  table('Differences not named by the manifest', differences.unmatched, ['Path', 'Recorded', 'This run', 'Manifest says'], (row) => [row.path, row.expected, row.actual, row.manifest]);
  table('Named changes the run did not show', differences.missing, ['Path', 'Decision', 'Recorded', 'Expected now', 'Why'], (row) => [row.path, row.decision, row.expected, row.actual, row.reason]);
  table('Checks that did not pass and are not named', checks.unexpected, ['Check', 'Status', 'Observed', 'Manifest says'], (row) => [row.id, row.status, row.actual, row.manifest]);
  table('Named check changes the run did not show', checks.missing, ['Check', 'Decision', 'Why'], (row) => [row.id, row.decision, row.reason]);
  table('Checks changed as named', checks.changed, ['Check', 'Decision', 'Observed'], (row) => [row.id, row.decision, row.actual]);
  table('Differences named by the manifest', differences.matched, ['Path', 'Decision', 'Recorded', 'This run', 'Matched by'], (row) => [row.path, row.decision, row.expected, row.actual, row.by]);
  return `${lines.join('\n')}\n`;
}
