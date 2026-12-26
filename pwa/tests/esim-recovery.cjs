const assert = require('node:assert/strict');
const path = require('node:path');
const fs = require('node:fs');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const root = path.resolve(__dirname, '../../app/src/main/assets/iphone');
const origin = 'https://esim.test';

(async () => {
  const browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'msedge' });
  try {
    const page = await browser.newPage({ viewport: { width: 390, height: 844 }, serviceWorkers: 'block' });
    page.setDefaultTimeout(5000);
    let fresh = false, enabled = 'A', network = 'registered', review = false, receipts = 0;
    let disconnected = false;
    const api = [];
    await page.route('**/*', async route => {
      const request = route.request();
      const url = new URL(request.url());
      if (url.origin !== origin) return route.abort();
      if (!url.pathname.startsWith('/esim/api/')) {
        const file = path.join(root, url.pathname === '/esim/' ? 'esim/index.html' : url.pathname);
        return fs.existsSync(file) ? route.fulfill({ path: file }) : route.fulfill({ status: 404 });
      }
      const op = url.pathname.split('/').pop();
      const body = request.postDataJSON();
      const slot = Number(url.searchParams.get('slot') || body?.slot || 2);
      api.push(op + slot);
      if (op === 'read') fresh = true;
      if (op === 'switch') {
        assert.deepEqual(body, { slot: 2, card: 'card2', revision: 'revision', profile: 'A' });
        enabled = 'A';
        network = 'noService';
        if (disconnected) return route.abort();
      }
      if (op === 'receipt') {
        assert.equal(body.confirm, 'receipt');
        assert.equal(body.card, 'card2');
        receipts = 0;
      }
      if (op === 'review') {
        assert.equal(body.confirm, 'review');
        review = false;
      }
      return route.fulfill({ json: {
        slot, allowedSlots: [1, 2], state: review ? 'unknown' : 'ready', slots: { 1: 'present', 2: 'present' },
        network, fresh, receipts, review, provisioning: !review,
        card: { card: 'card' + slot, revision: 'revision', slot,
          profiles: ['A', 'B'].map(id => ({ id, name: id, enabled: id === enabled, switchable: true })) }
      } });
    });
    const ready = () => page.waitForFunction(() => paired && !checking && !loading);
    const active = () => page.locator('#activeProfiles .profile-name').textContent();
    async function resume() {
      const before = api.length;
      await page.evaluate(() => {
        document.dispatchEvent(new Event('visibilitychange'));
        window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true }));
      });
      await page.waitForFunction(n => performance.getEntriesByType('resource')
        .filter(item => item.name.includes('/esim/api/')).length > n, before);
      await ready();
    }
    await page.goto(origin + '/esim/');
    await ready();
    assert.equal(await active(), 'A');
    await resume();
    assert.deepEqual(api, ['status2', 'read2', 'status2']);
    enabled = 'B'; fresh = false; network = 'roaming';
    await resume();
    assert.equal(await active(), 'B');
    assert.deepEqual(api.slice(-2), ['status2', 'read2']);
    assert.match(await page.locator('#stateTitle').textContent(), /漫游/);
    for (const slot of [1, 2]) {
      await page.locator('[data-slot="' + slot + '"]').click();
      await ready();
      assert.equal(api.at(-1), 'read' + slot);
    }
    receipts = 1;
    await resume();
    await page.locator('#receipt').click();
    await ready();
    assert.equal(await page.locator('#receipt').isVisible(), false);
    review = true;
    await resume();
    assert.equal(await page.locator('.switch').isDisabled(), true);
    page.once('dialog', dialog => dialog.accept());
    await page.locator('#review').click();
    await ready();
    assert.equal(await page.locator('#review').isVisible(), false);
    disconnected = true;
    await page.locator('.switch').click();
    await page.locator('#apply').click();
    await page.locator('#stateTitle').getByText(/暂无服务/).waitFor();
    assert.equal(api.filter(v => v === 'switch2').length, 1);
    assert.equal(await active(), 'A');
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    console.log('PASS eSIM foreground recheck, slot selection, review, receipts, lost switch response and roaming');
  } finally { await browser.close(); }
})().catch(e => { console.error(e); process.exitCode = 1; });
