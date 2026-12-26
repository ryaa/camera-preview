// What a run changes about a device - a system setting, an app-op - it has to put back, however it
// ends: normally, with an error, after a setup that failed half way, or because it was interrupted
// (SIGINT) or told to stop (SIGTERM). A `finally` is not enough for the last two: a signal handler
// that calls process.exit() leaves every `finally` behind it unexecuted. So everything that has to
// be undone is registered here BEFORE the change it undoes is made, and this registry is the one
// place that runs it - at the end of a step, at the end of the run and from the signal handlers.
//
// An entry runs at most once, entries run in the reverse order of their registration, and an entry
// that throws - the device refused the command, or what was read back afterwards is not what was
// there before - is recorded as a failure while the others still run. Nothing is swallowed, and
// nothing waits for an end that may not come: a failure is printed the moment it happens, whoever
// ran the entry - a check that undid its own change half an hour before the run's report is due as
// much as the end of the run. The caller reads failures() and has to report them. A signal that
// ends the run before its report prints every failure there has been so far once more, those of
// entries that ran long before the signal included: the device is still not as it was.

const SIGNALS = [
  ['SIGINT', 130],
  ['SIGTERM', 143],
];
const isSignal = (occasion) => SIGNALS.some(([signal]) => signal === occasion);

/**
 * @param {{ processLike?: { on: Function, off: Function, exit: Function }, log?: (line: string) => void }} [options]
 *   `processLike` is the process whose signals are handled; `log` receives one line for every
 *   entry that fails, when it fails, and one more for each earlier failure when a signal ends the run
 */
export function createCleanup({ processLike = process, log = (line) => console.error(line) } = {}) {
  const entries = [];
  const failures = [];
  const saidAtTheEnd = new Set();
  let handlers = null;

  const runEntry = (entry, occasion) => {
    if (entry.state !== 'pending') {
      return entry.result;
    }
    // Marked before it runs: an entry that throws is not tried a second time by whoever comes next.
    entry.state = 'done';
    try {
      const detail = entry.undo();
      entry.result = { name: entry.name, ok: true, occasion, detail: detail ?? null };
    } catch (error) {
      entry.result = { name: entry.name, ok: false, occasion, error: String(error?.message ?? error) };
      failures.push(entry.result);
      // Said now: the run may never get to the place where it would report it.
      log(`cleanup FAILED ${isSignal(occasion) ? `on ${occasion}` : `(${occasion})`}: ${entry.name}: ${entry.result.error}`);
    }
    return entry.result;
  };

  const runAll = (occasion = 'the end of the run') => {
    const results = [];
    for (const entry of [...entries].reverse()) {
      if (entry.state === 'pending') {
        results.push(runEntry(entry, occasion));
      }
    }
    return results;
  };

  return {
    /**
     * Registers what undoes a change that is ABOUT to be made. `undo` is synchronous; it returns
     * what it did (kept in the result) and throws when it could not do it or could not confirm it.
     *
     * @returns {{ name: string, run: (occasion?: string) => object, isDone: () => boolean }} `run`
     *   undoes now - once; later calls and runAll() return the first result and do nothing
     */
    register(name, undo) {
      const entry = { name, undo, state: 'pending', result: null };
      entries.push(entry);
      return { name, run: (occasion = 'its own step') => runEntry(entry, occasion), isDone: () => entry.state === 'done' };
    },
    /** Runs every entry that has not run yet, the last registered first. @returns the results of those it ran */
    runAll,
    /** The names of the entries that have not run. */
    pending: () => entries.filter((entry) => entry.state === 'pending').map((entry) => entry.name),
    /** Every result so far, in the order of registration. */
    results: () => entries.filter((entry) => entry.result).map((entry) => entry.result),
    /** The entries that threw. A caller that ends a run has to report these. */
    failures: () => failures.slice(),
    /**
     * From now on SIGINT and SIGTERM run every pending entry, print what could not be put back -
     * by these entries and by any that ran earlier - and then end the process with 130 or 143. A
     * second signal while the first is handled finds nothing left to run.
     *
     * @returns {() => void} takes the handlers off again
     */
    installSignalHandlers() {
      if (handlers) {
        return () => {};
      }
      handlers = {};
      for (const [signal, code] of SIGNALS) {
        handlers[signal] = () => {
          // What failed before the signal was printed when it failed, and would have been in the
          // report this run no longer writes. It is said again here, where the run ends.
          const earlier = failures.filter((failure) => !saidAtTheEnd.has(failure));
          runAll(signal);
          for (const failure of earlier) {
            log(`cleanup FAILED before ${signal} (${failure.occasion}) and is still not put back: ${failure.name}: ${failure.error}`);
          }
          // A second signal while this one is handled has nothing to say again.
          failures.forEach((failure) => saidAtTheEnd.add(failure));
          processLike.exit(code);
        };
        processLike.on(signal, handlers[signal]);
      }
      return () => {
        Object.entries(handlers ?? {}).forEach(([signal, handler]) => processLike.off(signal, handler));
        handlers = null;
      };
    },
  };
}
