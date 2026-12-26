// The simulated devices' own reading of the check a pinned run puts in front of every command it
// sends to a device (lib/adb.mjs, guardedCommand): one shell line that compares the device's boot
// id with the one the run was pinned to and runs the command only when they are the same.
//
// Written out here, not imported from the code under test: a simulated device has to do with that
// line what a real shell does with it. That the line means this to a real shell is shown in
// test/target.test.mjs, where it is run by /bin/sh.
const GUARD = /^\[ "\$\(cat \/proc\/sys\/kernel\/random\/boot_id 2>\/dev\/null\)" = "([^"]*)" \] && echo (\S+) \|\| \{ echo "(\S+) \$\(cat \/proc\/sys\/kernel\/random\/boot_id 2>\/dev\/null\)"; exit 97; \}; ([\s\S]*)$/;

/**
 * @param {string} command what the device's shell was given
 * @returns {null | { pinned: string, ok: string, refusal: string, command: string }} null when the
 *   command carries no check; else the boot id it asks for, the two marks, and the command behind it
 */
export function splitGuard(command) {
  const match = GUARD.exec(String(command ?? ''));
  return match ? { pinned: match[1], ok: match[2], refusal: match[3], command: match[4] } : null;
}

/**
 * What a device with the boot id `bootId` does with a command: runs it, or - when the command
 * carries the check and asks for another boot id - refuses it.
 *
 * @param {string} command
 * @param {string|null} bootId the device's own; null when it cannot read it
 * @returns {{ run: true, command: string, prefix: string } | { run: false, command: string, out: string, code: 97 }}
 */
export function admit(command, bootId) {
  const guard = splitGuard(command);
  if (!guard) {
    return { run: true, command, prefix: '' };
  }
  const now = bootId ?? '';
  if (now === guard.pinned) {
    return { run: true, command: guard.command, prefix: `${guard.ok}\n` };
  }
  return { run: false, command: guard.command, out: `${guard.refusal} ${now}\n`, code: 97 };
}
