// Tests of the wait for the measuring backdrop (e2e/lib/backdrop.mjs). Run with: npm run test:e2e
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { backdropProbe, waitForBackdrop } from '../lib/backdrop.mjs';

/** A page that answers the probe with a fixed value and records what it was asked. */
function fakePage(answer) {
  const asked = [];
  return {
    asked,
    evaluate: async (expression, options) => {
      asked.push({ expression, options });
      return answer;
    },
  };
}

describe('waiting for the backdrop a preview is measured against', () => {
  it('goes on when the page reports the backdrop as shown', async () => {
    const page = fakePage(true);
    await waitForBackdrop(page, true);
    assert.equal(page.asked.length, 1);
    assert.match(page.asked[0].expression, /data-testid="backdrop"/);
    assert.match(page.asked[0].expression, /requestAnimationFrame/);
  });

  it('refuses to go on when the page never showed it: the screenshot would measure the whole window', async () => {
    await assert.rejects(waitForBackdrop(fakePage(false), true, { timeoutMs: 10 }), /did not show the one-colour backdrop within 10 ms/);
  });

  it('goes on when the backdrop is gone again, and refuses when it stays', async () => {
    await waitForBackdrop(fakePage(false), false);
    await assert.rejects(waitForBackdrop(fakePage(true), false, { timeoutMs: 10 }), /did not remove the one-colour backdrop/);
  });

  it('gives the page a little longer than its own deadline before the call itself is given up', async () => {
    const page = fakePage(true);
    await waitForBackdrop(page, true, { timeoutMs: 1_000 });
    assert.equal(page.asked[0].options.timeoutMs, 6_000);
  });

  it('asks for the state it was told to wait for', () => {
    assert.match(backdropProbe(true, 200), /present\(\) !== true/);
    assert.match(backdropProbe(false, 200), /present\(\) !== false/);
    assert.match(backdropProbe(true, 200), /Date\.now\(\) \+ 200/);
  });
});
