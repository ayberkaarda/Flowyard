import { expect, type Page } from '@playwright/test';

/** The operator token the stack runs with; compose falls back to the same default. */
export const API_TOKEN = process.env.FLOWYARD_API_TOKEN ?? 'flowyard-local-dev-token-change-me';

/**
 * Opens `path` the way an operator would: the app sends them to sign-in, they paste the token,
 * and they land on the page they asked for. The token lives in sessionStorage, so every new page
 * signs in again.
 */
export async function signInAndOpen(page: Page, path: string) {
  await page.goto(path);
  await expect(page).toHaveURL(/\/sign-in\?next=/);
  await expect(page.getByRole('heading', { level: 1, name: 'Sign in' })).toBeVisible();
  await page.getByLabel('Operator token').fill(API_TOKEN);
  await page.getByRole('button', { name: 'Sign in' }).click();
  await expect(page).toHaveURL((url) => `${url.pathname}${url.search}` === path);
}
