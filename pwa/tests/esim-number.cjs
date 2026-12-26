const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');

const assets = path.resolve(__dirname, '../../app/src/main/assets/iphone');
const origin = 'https://esim.test';
const systemNumber = '+1 202-555-0100';
const enteredNumber = '+1 202-555-0101';

(async () => {
  const browser = await chromium.launch({ channel: process.env.BROWSER_CHANNEL || 'msedge' });
  try {
    const page = await browser.newPage({ serviceWorkers: 'block' });
    let manualNumber;
    let writes = 0;
    await page.route(origin + '/**', async route => {
      const pathname = new URL(route.request().url()).pathname;
      if (pathname.startsWith('/esim/api/')) {
        if (pathname === '/esim/api/number') {
          const payload = route.request().postDataJSON();
          assert.equal(payload.profile, 'test-profile');
          manualNumber = payload.mode === 'system' ? undefined : payload.number;
          writes++;
        }
        return route.fulfill({ json: {
          state: 'ready', slot: 2, allowedSlots: [2], message: '已读取卡内配置',
          card: { card: 'test-card', slot: 2, revision: 'test-revision', profiles: [{
            id: 'test-profile', name: '测试卡', enabled: true, systemNumber, systemNumberCurrent: true, manualNumber,
          }] },
        } });
      }
      const file = pathname === '/esim/' ? 'esim/index.html' : pathname.slice(1);
      const asset = path.join(assets, file);
      return fs.existsSync(asset) ? route.fulfill({ path: asset }) : route.fulfill({ status: 404 });
    });
    const edit = page.getByRole('button', { name: '编辑号码' });
    const number = page.getByLabel('国际电话号码');
    const save = page.getByRole('button', { name: '保存号码' });
    const restore = page.getByRole('button', { name: '恢复显示系统号码' });
    await page.goto(origin + '/esim/');
    await edit.click();
    assert.equal(await number.inputValue(), systemNumber);
    await number.fill(enteredNumber);
    await save.click();
    await page.locator('.profile-number').getByText(enteredNumber).waitFor();
    await edit.click();
    await number.fill('');
    await save.click();
    await page.locator('.profile-number').getByText('号码已隐藏').waitFor();
    assert.equal(await page.getByRole('button', { name: '复制号码' }).count(), 0);
    await page.reload();
    await page.locator('.profile-number').getByText('号码已隐藏').waitFor();
    await edit.click();
    assert.equal(await number.inputValue(), '');
    await restore.click();
    await page.locator('.profile-number').getByText(systemNumber).waitFor();
    assert.equal(writes, 3);
    console.log('PASS eSIM number override, blank persistence, and system number restore');
  } finally {
    await browser.close();
  }
})().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
