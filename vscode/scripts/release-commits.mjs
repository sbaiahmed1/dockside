// Before a release (release-it's before:init hook): fails when nothing the extension is built from changed since the
// last dockside-vscode tag, unless every package is released together. release-it's own check (git.commitsPath) takes one folder, and the extension is also its
// daemon (core, daemon), the script it injects (runtime-js) and the simulator helper (sim-helper): the same folders
// the changelog reads (.release-it.json).
import { execFileSync } from 'node:child_process';

// A release of every Dockside package at once (the release workflow, on a release/<version> branch) keeps the
// versions aligned, so it releases the extension even when nothing of it changed.
if (process.env.DOCKSIDE_RELEASE_ALL) {
  console.log('Released with the other Dockside packages: not checking for changes.');
  process.exit(0);
}

const PATHS = ['.', '../core', '../daemon', '../runtime-js', '../sim-helper'];

const git = (...args) => execFileSync('git', args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }).trim();
let last = '';
try {
  last = git('describe', '--tags', '--abbrev=0', '--match', 'dockside-vscode@*');
} catch {
  // No release yet: every commit counts.
}
const count = Number(git('rev-list', '--count', last ? `${last}..HEAD` : 'HEAD', '--', ...PATHS));
if (count === 0) {
  console.error(`Nothing to release: no commit in ${PATHS.join(', ')} since ${last}.`);
  process.exit(1);
}
console.log(`${count} commits to release since ${last || 'the start'}.`);
