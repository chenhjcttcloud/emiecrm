// PLAYWRIGHT_MODULE=/path/to/playwright-core/index.mjs UI_BROWSER_EXECUTABLE=/path/to/chrome node tests/logistics-refresh-ui.mjs
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {createServer} from 'vite';
import {logisticsDetails, logisticsDraftValues} from '../src/orderLogisticsModel.js';

const {chromium} = await import(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const fixture = `
  <div id="root"></div>
  <script type="module">
    import React, {act, useState} from 'react';
    import {createRoot} from 'react-dom/client';
    import Picker from '/src/OrderLogisticsPicker.jsx';
    // Ignore cancellation deliberately. Old responses must be harmless even if delivered.
    window.reads = [];
    const api = path => new Promise((resolve, reject) => {
      window.reads.push({path, async respond(rows) {
        window.IS_REACT_ACT_ENVIRONMENT = true;
        try {
          await act(async () => {
            if (rows === null) reject(Error('模拟目录读取失败'));
            else resolve(rows);
          });
        } finally {
          delete window.IS_REACT_ACT_ENVIRONMENT;
        }
      }});
    });
    function Fixture() {
      const [warehouseId, selectWarehouse] = useState('101');
      const [value, onChange] = useState({});
      window.draft = value;
      return React.createElement('form', null,
        React.createElement('button', {type:'button', onClick:()=>selectWarehouse('202')}, '切换仓库'),
        React.createElement(Picker, {api, value, onChange, warehouseId}));
    }
    createRoot(document.getElementById('root')).render(React.createElement(Fixture));
  </script>`;
const server = await createServer({
  root: fileURLToPath(new URL('../', import.meta.url)), configFile: false, envFile: false,
  logLevel: 'error', server: {host: '127.0.0.1', port: 0, hmr: false},
  plugins: [{name: 'logistics-fixture', transformIndexHtml: {order: 'pre', handler: () => fixture}}],
});
let browser;
try {
  await server.listen();
  const origin = new URL(server.resolvedUrls.local[0]).origin;
  browser = await chromium.launch({headless: true, executablePath: process.env.UI_BROWSER_EXECUTABLE});
  const page = await browser.newPage({serviceWorkers: 'block'});
  const errors = [];
  page.setDefaultTimeout(5000);
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/*', route => {
    const request = route.request(), url = new URL(request.url());
    if (url.origin !== origin || request.method() !== 'GET' || url.pathname.startsWith('/api/')) {
      errors.push(request.method() + ' ' + url.pathname);
      return route.abort();
    }
    return route.continue();
  });
  await page.goto(origin);
  const trigger = page.getByRole('button', {name: /^物流公司/});
  const menu = page.getByRole('listbox', {name: '物流公司'});
  const option = name => menu.getByRole('option', {name});
  async function openMenu() {
    if (await menu.isVisible()) await trigger.click();
    await trigger.click();
    await menu.waitFor();
  }
  let count = 0;
  async function nextRead(warehouseId) {
    const index = count++;
    await page.waitForFunction(i => window.reads?.length > i, index);
    assert.equal(await page.evaluate(i => window.reads[i].path, index),
      'jst/logistics-companies?warehouseId=' + warehouseId);
    return rows => page.evaluate(([i, data]) => window.reads[i].respond(data), [index, rows]);
  }
  async function reply(warehouseId, rows) {
    const respond = await nextRead(warehouseId);
    await respond(rows);
  }
  async function checkSelection(row, issue) {
    const selected = {logisticsMode: 'CARRIER', logisticsCode: row.code, logisticsCompany: row.name};
    const fields = new Map(await page.locator('form').evaluate(form => [...new FormData(form)]));
    assert.deepEqual(await page.evaluate(() => window.draft), selected);
    assert.deepEqual(logisticsDraftValues({}, fields), selected);
    if (issue) assert.throws(() => logisticsDetails({}, fields), issue);
    else assert.deepEqual(logisticsDetails({}, fields), selected);
  }

  const standard = {code: 'SF', name: '顺丰速运'};
  const collect = {code: 'SF.5', name: '顺丰到付'};
  const renamed = {...collect, name: '顺丰收方付'};
  await reply('101', [standard]);
  await openMenu();
  const search = page.getByRole('combobox', {name: '搜索物流公司或编码'});
  await search.fill('顺丰到付');
  assert.equal(await option(/顺丰到付/).count(), 0);
  await reply('101', [standard, collect]);
  assert.equal(await search.inputValue(), '顺丰到付');
  assert.equal(await option(/顺丰速运/).count(), 0);
  await option(/顺丰到付/).click();
  await checkSelection(collect);

  // A matching code alone must never silently change the submitted name.
  await trigger.press('ArrowDown');
  const refresh = await nextRead('101');
  await option(/顺丰速运/).waitFor();
  await checkSelection(collect, /目录暂不可用/);
  await refresh([standard, renamed]);
  await page.getByRole('status').filter({hasText: /重新选择|重新确认/}).waitFor();
  assert.match(await trigger.innerText(), /顺丰到付/);
  await checkSelection(collect, /重新选择|重新确认/);
  await option(/顺丰收方付/).click();
  await checkSelection(renamed);

  await openMenu();
  await reply('101', null);
  await page.getByRole('status').filter({hasText: /模拟目录读取失败/}).waitFor();
  await checkSelection(renamed, /目录暂不可用/);
  await openMenu();
  await reply('101', [standard, renamed]);
  await option(/顺丰速运/).waitFor();
  await checkSelection(renamed);

  // Close and reopen during one read, then change warehouses before it finishes.
  await openMenu();
  const oldRead = await nextRead('101');
  await openMenu();
  await page.getByRole('button', {name: '切换仓库'}).click();
  await reply('202', [renamed]);
  await checkSelection(renamed);
  await oldRead([standard]);
  await checkSelection(renamed);
  await openMenu();
  await reply('202', [renamed, {code: 'B', name: '乙仓专线'}]);
  await option(/乙仓专线/).waitFor();
  assert.equal(await option(/顺丰速运/).count(), 0);

  // Headless Chromium keeps pages visible, so simulate the two tab transitions.
  await page.evaluate(() => {
    Object.defineProperty(document, 'visibilityState', {configurable: true, value: 'hidden'});
    document.dispatchEvent(new Event('visibilitychange'));
  });
  assert.equal(await page.evaluate(() => window.reads.length), count);
  await page.evaluate(() => {
    delete document.visibilityState;
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await reply('202', [renamed, {code: 'C', name: '乙仓新线路'}]);
  await option(/乙仓新线路/).waitFor();
  assert.equal(await option(/乙仓专线/).count(), 0);
  await checkSelection(renamed);

  // Removal never defaults an explicit choice to warehouse-arranged shipping.
  await openMenu();
  await reply('202', []);
  await checkSelection(renamed, /重新选择/);
  await option(/由仓库安排/).click();
  const fields = new Map(await page.locator('form').evaluate(form => [...new FormData(form)]));
  assert.deepEqual(logisticsDetails({}, fields), {});
  assert.deepEqual(await page.evaluate(() => window.draft), {});
  assert.equal(await page.evaluate(() => window.reads.length), count);
  assert.deepEqual(errors, []);
  console.log('物流目录展开和切回刷新、改名确认、失败恢复及切仓并发验证通过');
} finally {
  await browser?.close();
  await server.close();
}
