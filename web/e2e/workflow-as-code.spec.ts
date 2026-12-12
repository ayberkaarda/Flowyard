import { readFileSync } from 'node:fs';
import { expect, test, type Page } from '@playwright/test';
import { API_TOKEN, signInAndOpen } from './signIn';

/** Workflow-as-code in the dashboard (ADR 0011, test 20): YAML compiled in the browser, Check, and YAML export. */

const examples = new URL('../../examples/', import.meta.url);

/** Above 2^53: a JavaScript number would round it to ...992. */
const EXACT = '9007199254740993';

/** The fanout-thumbnails example in both notations, under a name of its own so the first registration creates it. */
function thumbnails(name: string) {
  const yaml = readFileSync(new URL('yaml/fanout-thumbnails.flowyard.yaml', examples), 'utf8');
  const json = readFileSync(new URL('fanout-thumbnails.json', examples), 'utf8');
  // Both twins also carry a number beyond 2^53, so the round trip through the real API proves exactness.
  const twins = {
    yaml: yaml.replace(/^name: fanout-thumbnails$/m, `name: ${name}`).replace(/^ {4}input:\n {6}items:$/m, `    input:\n      batch: ${EXACT}\n      items:`),
    json: json.replace('"name": "fanout-thumbnails"', `"name": "${name}"`).replace('"input": { "items": [', `"input": { "batch": ${EXACT}, "items": [`),
  };
  if (!twins.yaml.includes(EXACT) || !twins.json.includes(EXACT)) throw new Error('the examples changed shape; update the spec');
  return twins;
}

async function chooseFormat(page: Page, group: string, format: 'JSON' | 'YAML') {
  await page.getByRole('group', { name: group }).getByRole('button', { name: format }).click();
  await expect(page.getByRole('group', { name: group }).getByRole('button', { name: format })).toHaveAttribute('aria-pressed', 'true');
}

test('a YAML definition registers, its JSON twin checks unchanged, and a YAML download registers unchanged', async ({ page }) => {
  const name = `wac-thumbs-${Date.now().toString(36)}`;
  const twins = thumbnails(name);

  await test.step('register the YAML through the Register page', async () => {
    await signInAndOpen(page, '/workflows/new');
    await chooseFormat(page, 'Format', 'YAML');
    await page.getByRole('textbox', { name: 'Definition YAML' }).fill(twins.yaml);
    await page.getByRole('button', { name: 'Check' }).click();
    await expect(page.getByRole('heading', { name: `Registering creates ${name}.` })).toBeVisible();
    // The stored form it would produce keeps the exact literal, and the dry run wrote nothing.
    await expect(page.getByRole('region', { name: `Stored form of ${name}` })).toContainText(`batch: ${EXACT}`);
    const before = await page.request.get(`/api/workflows/${name}`, { headers: { Authorization: `Bearer ${API_TOKEN}` } });
    expect(before.status()).toBe(404);
    await page.getByRole('button', { name: 'Register as v1' }).click();
    await expect(page).toHaveURL(new RegExp(`/workflows/${name}$`));
    await expect(page.getByRole('status').filter({ hasText: `Registered ${name}, version 1.` })).toBeVisible();
  });

  await test.step('Check the JSON twin: unchanged', async () => {
    await page.getByRole('link', { name: 'Register workflow' }).click();
    await chooseFormat(page, 'Format', 'JSON');
    await page.getByRole('textbox', { name: 'Definition JSON' }).fill(twins.json);
    await page.getByRole('button', { name: 'Check' }).click();
    await expect(page.getByRole('heading', { name: 'Nothing would change.' })).toBeVisible();
    await expect(page.getByText('v1 already has this stored form.', { exact: false })).toBeVisible();
  });

  let download = '';
  await test.step('download the stored version as YAML from the Workflows page', async () => {
    await page.goto(`/workflows/${name}`);
    const view = page.getByRole('region', { name: `Definition of ${name} version 1` });
    await chooseFormat(page, 'Definition format', 'JSON');
    await expect(view).toContainText(`"batch": ${EXACT}`);
    await chooseFormat(page, 'Definition format', 'YAML');
    await expect(view).toContainText(`name: ${name}`);
    await expect(view).toContainText(`batch: ${EXACT}`);
    const button = page.getByRole('button', { name: 'Download' });
    await expect(button).toHaveAttribute('title', `${name}-v1.flowyard.yaml`);
    const [file] = await Promise.all([page.waitForEvent('download'), button.click()]);
    expect(file.suggestedFilename()).toBe(`${name}-v1.flowyard.yaml`);
    download = readFileSync(await file.path(), 'utf8');
    expect(download.split('\n')[0]).toBe(`# ${name} version 1, stored form (defaults filled in)`);
    expect(download).toContain(`batch: ${EXACT}`);
  });

  await test.step('register the download: unchanged, same version', async () => {
    await page.getByRole('link', { name: 'Register workflow' }).click();
    // The format is remembered across the two pages.
    await expect(page.getByRole('textbox', { name: 'Definition YAML' })).toBeVisible();
    await page.getByRole('textbox', { name: 'Definition YAML' }).fill(download);
    await page.getByRole('button', { name: 'Check' }).click();
    await expect(page.getByRole('heading', { name: 'Nothing would change.' })).toBeVisible();
    await page.getByRole('button', { name: 'Register', exact: true }).click();
    await expect(page).toHaveURL(new RegExp(`/workflows/${name}$`));
    await expect(page.getByRole('status').filter({ hasText: `Registered ${name}, version 1.` })).toBeVisible();
  });
});

test('a YAML scalar that reads two ways is refused in the browser, on its line', async ({ page }) => {
  await signInAndOpen(page, '/workflows/new');
  await chooseFormat(page, 'Format', 'YAML');
  await page
    .getByRole('textbox', { name: 'Definition YAML' })
    .fill('name: wac-ambiguous\ntasks:\n  - key: notify\n    handler: echo\n    input:\n      on: yes\n');
  let posted = false;
  page.on('request', (request) => {
    if (request.method() === 'POST' && new URL(request.url()).pathname === '/api/workflows') posted = true;
  });
  await page.getByRole('button', { name: 'Check' }).click();
  const result = page.getByRole('alert', { name: 'Validation result' });
  await expect(result.getByTestId('violation')).toContainText('YAML_AMBIGUOUS_SCALAR');
  await expect(result.getByText('compiled in the browser · nothing sent')).toBeVisible();
  await expect(page.getByText('Line 6 needs a look')).toBeVisible();
  await result.getByRole('button', { name: /^Line 6, column \d+$/ }).click();
  await expect(page.getByRole('textbox', { name: 'Definition YAML' })).toBeFocused();
  await expect(page.getByRole('button', { name: 'Check' })).toBeDisabled();
  expect(posted).toBe(false);
});
