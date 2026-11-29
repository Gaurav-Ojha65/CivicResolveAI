import assert from 'node:assert/strict';
import { mkdir, writeFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { chromium } from 'playwright-core';
import AxeBuilder from '@axe-core/playwright';

const base = process.env.E2E_BASE_URL ?? 'http://127.0.0.1:3000';
const chrome = process.env.CHROME_PATH ?? 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe';
const reviewerPassword = process.env.E2E_REVIEWER_PASSWORD;
assert.ok(reviewerPassword, 'Set E2E_REVIEWER_PASSWORD to the disposable reviewer password');
const root = resolve('..');
const privateDir = resolve(root, 'backend/target');
const screenshots = resolve(root, 'docs/assets/civicassist');
await mkdir(privateDir, { recursive: true });
await mkdir(screenshots, { recursive: true });

const browser = await chromium.launch({ executablePath: chrome, headless: true });
const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, deviceScaleFactor: 1, acceptDownloads: false });
const page = await context.newPage();
const report = { passed: [], failed: [], browserConsoleErrors: [], httpErrors: [], accessibility: {}, overflow: {}, timingsMs: {} };
const sanitize = value => String(value).replaceAll(reviewerPassword, '[REDACTED]').replace(/trk_[A-Za-z0-9_-]+/g, '[REDACTED]');
page.on('console', message => { if (message.type() === 'error') report.browserConsoleErrors.push(sanitize(message.text()).slice(0, 300)); });
page.on('pageerror', error => report.browserConsoleErrors.push(sanitize(error.message).slice(0, 300)));
page.on('response', response => {
  if (response.status() >= 400) report.httpErrors.push({ status: response.status(), path: new URL(response.url()).pathname });
});
async function step(name, action) { await action(); report.passed.push(name); }
async function ask(question) {
  const dialog = page.getByRole('dialog', { name: 'CivicAssist AI' });
  if (!(await dialog.isVisible().catch(() => false))) await page.getByRole('button', { name: 'Open CivicAssist AI' }).click();
  const count = await dialog.locator('article').count();
  await dialog.getByRole('textbox', { name: 'Ask CivicAssist' }).fill(question);
  const started = Date.now();
  await dialog.getByRole('button', { name: 'Send question' }).click();
  await page.waitForFunction(previous => document.querySelectorAll('[role="dialog"][aria-label="CivicAssist AI"] article').length > previous, count);
  return { answer: await dialog.locator('article').last().innerText(), latency: Date.now() - started };
}
async function inspect(width, label) {
  await page.setViewportSize({ width, height: 900 });
  await page.goto(base);
  await page.getByRole('button', { name: 'Open CivicAssist AI' }).click();
  const answer = await ask('How do I track a complaint?');
  assert.match(answer.answer, /reference|secret/i);
  await page.screenshot({ path: resolve(screenshots, `civicassist-success-${label}.png`), fullPage: true });
  const overflow = await page.evaluate(() => ({ scrollWidth: document.documentElement.scrollWidth, innerWidth: window.innerWidth }));
  report.overflow[label] = overflow;
  assert.ok(overflow.scrollWidth <= overflow.innerWidth + 1, `${label} has horizontal overflow`);
  const axe = await new AxeBuilder({ page }).analyze();
  report.accessibility[label] = axe.violations.map(v => ({ id: v.id, impact: v.impact, count: v.nodes.length }));
  assert.equal(axe.violations.filter(v => v.impact === 'critical' || v.impact === 'serious').length, 0,
    `${label} has serious or critical accessibility findings`);
  return answer.latency;
}

try {
  await step('desktop successful assistant answer, accessibility, overflow and screenshot', async () => {
    report.timingsMs.assistantDesktop = await inspect(1440, 'desktop-1440');
  });
  await step('tablet successful assistant answer, accessibility, overflow and screenshot', async () => {
    report.timingsMs.assistantTablet = await inspect(768, 'tablet-768');
  });
  await step('mobile successful assistant answer, accessibility, overflow and screenshot', async () => {
    report.timingsMs.assistantMobile = await inspect(375, 'mobile-375');
  });
  await page.setViewportSize({ width: 1440, height: 900 });
  await step('citizen assistant question and conversation persistence across navigation', async () => {
    await page.goto(base);
    const result = await ask('How do I submit a complaint?');
    assert.match(result.answer, /submit|complaint/i);
    const dialog = page.getByRole('dialog', { name: 'CivicAssist AI' });
    await dialog.getByRole('link', { name: 'Go to complaint form' }).click();
    await page.getByRole('heading', { name: 'Submit a complaint' }).waitFor();
    assert.ok(await dialog.locator('article').count() > 0);
    await dialog.getByRole('button', { name: 'Close assistant' }).click();
  });
  let receipt;
  await step('fictional complaint submission, NLP classification and one-time receipt', async () => {
    await page.getByRole('textbox', { name: 'Complaint description' }).fill(
      'This fictional credit card statement shows the same grocery purchase twice. The fictional card issuer was contacted but the duplicate charge remains. Please correct the duplicate billing.');
    const responsePromise = page.waitForResponse(r => r.url().endsWith('/api/grievances') && r.request().method() === 'POST');
    const started = Date.now();
    await page.getByRole('button', { name: 'Submit complaint' }).click();
    const response = await responsePromise;
    report.timingsMs.submission = Date.now() - started;
    assert.equal(response.status(), 201);
    receipt = await response.json();
    assert.match(receipt.id, /^[0-9a-f-]{36}$/i);
    assert.ok(receipt.trackingSecret?.startsWith('trk_'));
    assert.ok(receipt.category);
    await writeFile(resolve(privateDir, 'civicassist_e2e_receipt.json'), JSON.stringify(receipt), { encoding: 'utf8', mode: 0o600 });
    await page.getByRole('heading', { name: 'Submission receipt' }).waitFor();
  });
  async function track(expectedStatus) {
    await page.goto(`${base}/track`);
    await page.getByRole('textbox', { name: 'Reference ID' }).fill(receipt.id);
    await page.getByLabel('One-time tracking secret').fill(receipt.trackingSecret);
    const responsePromise = page.waitForResponse(r => r.url().endsWith('/api/grievances/track') && r.request().method() === 'POST');
    await page.getByRole('button', { name: 'Track complaint' }).click();
    const response = await responsePromise;
    assert.equal(response.status(), 200);
    const data = await response.json();
    if (expectedStatus) assert.equal(data.status, expectedStatus);
    await page.getByRole('heading', { name: 'Case summary' }).waitFor();
    return data;
  }
  await step('complaint tracking with private reference and secret', async () => {
    const data = await track();
    assert.equal(data.referenceId, receipt.id);
    assert.ok(Array.isArray(data.timeline));
  });
  await step('reviewer authentication and queue search', async () => {
    await page.goto(`${base}/reviewer/login`);
    await page.getByRole('textbox', { name: 'Username' }).fill('reviewer');
    await page.getByLabel('Password').fill(reviewerPassword);
    await page.getByRole('button', { name: 'Sign in to workspace' }).click();
    await page.getByRole('searchbox', { name: 'Search complaints by category or reference' }).waitFor();
    await page.getByRole('searchbox', { name: 'Search complaints by category or reference' }).fill(receipt.id.slice(0, 8));
    await page.locator(`[data-testid="queue-row-${receipt.id}"]`).waitFor({ timeout: 15000 });
  });
  await step('reviewer model explanation, confidence and contextual assistant', async () => {
    await page.locator(`[data-testid="queue-row-${receipt.id}"]`).getByRole('link').last().click();
    await page.getByRole('heading', { name: 'Original complaint' }).waitFor();
    assert.match(await page.locator('main').innerText(), /confidence/i);
    const result = await ask('What does classification confidence mean?');
    assert.match(result.answer, /not an|rather than/i);
    await page.getByRole('dialog', { name: 'CivicAssist AI' }).getByRole('button', { name: 'Close assistant' }).click();
  });
  await step('authorized reviewer decision and audit history', async () => {
    await page.getByRole('button', { name: 'Approve', exact: true }).first().click();
    await page.locator('#review-note').fill('Fictional demonstration: routing recommendation reviewed.');
    const responsePromise = page.waitForResponse(r => r.url().includes(`/api/grievances/${receipt.id}/review`) && r.request().method() === 'PATCH');
    await page.getByRole('button', { name: 'Approve Grievance' }).click();
    const response = await responsePromise;
    assert.equal(response.status(), 200);
    await page.getByRole('heading', { name: 'Case audit history' }).waitFor();
    await page.getByText('APPROVE', { exact: true }).first().waitFor({ timeout: 10000 });
  });
  await step('analytics and model audit screens', async () => {
    const navigation = page.getByRole('navigation', { name: 'Reviewer navigation' });
    await navigation.getByRole('link', { name: 'Executive analytics' }).click();
    await page.getByRole('heading', { name: 'Complaint analytics' }).waitFor();
    await navigation.getByRole('link', { name: 'Model audit' }).click();
    await page.getByRole('heading', { name: 'Model audit' }).waitFor();
  });
  await step('reviewer logout clears private conversation and credentials', async () => {
    await ask('Where is review audit history?');
    await page.getByRole('button', { name: 'Sign out' }).click();
    await page.getByRole('heading', { name: 'Reviewer sign in' }).waitFor();
    await page.getByRole('button', { name: 'Open CivicAssist AI' }).click();
    assert.equal(await page.getByRole('dialog', { name: 'CivicAssist AI' }).locator('article').count(), 0);
    assert.equal(await page.evaluate(() => Object.keys(localStorage).filter(k => /reviewer|password|token|secret/i.test(k)).length), 0);
  });
  await step('tracking status reflects reviewer decision', async () => {
    const data = await track('APPROVED');
    assert.ok(data.timeline.length >= 2);
  });
  await step('Hindi assistance and local fallback while provider disabled', async () => {
    await page.goto(base);
    await page.getByRole('button', { name: 'Open CivicAssist AI' }).click();
    await page.getByRole('combobox', { name: 'Assistant language' }).selectOption('hi');
    const result = await ask('शिकायत कैसे दर्ज करें?');
    assert.match(result.answer, /शिकायत|पेज/);
    assert.match(result.answer, /Verified local knowledge/);
  });
  assert.deepEqual(report.httpErrors, []);
  assert.deepEqual(report.browserConsoleErrors, []);
} catch (error) {
  report.failed.push({ step: report.passed.length + 1, message: sanitize(error.message) });
} finally {
  await writeFile(resolve(privateDir, 'civicassist_playwright_report.json'), JSON.stringify(report, null, 2));
  await browser.close();
}
console.log(JSON.stringify(report));
if (report.failed.length) process.exitCode = 1;
