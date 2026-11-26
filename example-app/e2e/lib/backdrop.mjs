// Waits for the page to have drawn what a measurement is taken against.
//
// The preview's rectangle is measured in a screenshot of a one-colour page: the harness hides its
// controls and puts a backdrop over everything, and whatever is not that colour is the preview. The
// page applies both when it next renders. A fixed pause is enough on an idle device and not on a
// busy one - a screenshot taken before the page has rendered shows its ordinary controls, and the
// "rectangle" measured in it is the whole window. So the page is asked: the backdrop element must
// be there (or gone again), and two frames must have been produced since.

/** How long the page is given to render the change. */
export const BACKDROP_TIMEOUT_MS = 8_000;

/** The expression evaluated in the page; it resolves to whether the backdrop is there at the end. */
export function backdropProbe(expected, timeoutMs = BACKDROP_TIMEOUT_MS) {
  return `(async () => {
    const present = () => Boolean(document.querySelector('[data-testid="backdrop"]'));
    const deadline = Date.now() + ${Number(timeoutMs)};
    while (present() !== ${Boolean(expected)} && Date.now() < deadline) {
      await new Promise((resolve) => setTimeout(resolve, 50));
    }
    await new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(() => resolve())));
    return present();
  })()`;
}

/**
 * Resolves when the page has rendered the backdrop (`expected` true) or has removed it (false).
 *
 * @param {{ evaluate: (expression: string, options?: object) => Promise<unknown> }} page
 * @throws when the page has not done so within the time allowed: a measurement must not go on then
 */
export async function waitForBackdrop(page, expected, { timeoutMs = BACKDROP_TIMEOUT_MS } = {}) {
  const present = await page.evaluate(backdropProbe(expected, timeoutMs), { timeoutMs: timeoutMs + 5_000 });
  if (present !== Boolean(expected)) {
    throw new Error(
      expected
        ? `the page did not show the one-colour backdrop within ${timeoutMs} ms; a screenshot taken now would not measure the preview`
        : `the page did not remove the one-colour backdrop within ${timeoutMs} ms`,
    );
  }
}
