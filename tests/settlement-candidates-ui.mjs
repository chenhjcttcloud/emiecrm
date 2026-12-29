// PLAYWRIGHT_MODULE=/path/to/playwright/index.mjs UI_BROWSER_EXECUTABLE=/path/to/chrome node tests/settlement-candidates-ui.mjs
// Render only the settlement drawer with synthetic data, without a CRM session or remote API.
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {createServer} from 'vite';

const {chromium} = await import(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const server = await createServer({
  root: fileURLToPath(new URL('../', import.meta.url)), configFile: false, envFile: false,
  logLevel: 'error', server: {host: '127.0.0.1', port: 0, hmr: false},
});
let browser;
const pending = Promise.withResolvers();
const pendingShops = Promise.withResolvers();
const pendingCustomers = Promise.withResolvers();
try {
  await server.listen();
  const origin = new URL(server.resolvedUrls.local[0]).origin;
  const html = await server.transformIndexHtml('/settlement.html', `
    <div id="root"></div>
    <script type="module">
      import React from 'react';
      import {createRoot} from 'react-dom/client';
      import Settlement from '/src/JushuitanSettlement.jsx';
      const FixtureDialog = props => props.children;
      const Icon = () => null;
      function Fixture() {
        const [customersReady, setCustomersReady] = React.useState(false);
        React.useEffect(() => { window.fixtureCustomers().then(() => setCustomersReady(true)); }, []);
        return React.createElement(Settlement, {
        open: true, api: window.fixtureApi, Icon, DialogLayer: FixtureDialog,
        customers: customersReady ? [{id: 'a', name: '甲客户'}, {id: 'b', name: '乙客户'}] : [],
        customerNotice: customersReady ? null : React.createElement('p', {role: 'status'}, '正在加载客户资料…'),
        owners: ['建单员', '销售员甲', '销售员乙'], submitter: '建单员', onCreated: () => {},
        approvals: {config: {enabled: true, canSubmit: true}},
        });
      }
      createRoot(document.getElementById('root')).render(React.createElement(Fixture));
    </script>`);
  browser = await chromium.launch({headless: true, executablePath: process.env.UI_BROWSER_EXECUTABLE});
  const page = await browser.newPage({serviceWorkers: 'block'});
  page.setDefaultTimeout(6000);
  const queries = [], submissions = [], errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/*', route => {
    const url = new URL(route.request().url());
    if (url.origin !== origin) return route.abort();
    if (url.pathname === '/settlement.html') return route.fulfill({contentType: 'text/html', body: html});
    return route.continue();
  });
  await page.exposeFunction('fixtureCustomers', () => pendingCustomers.promise);
  await page.exposeFunction('fixtureApi', async (path, body) => {
    if (path === 'jst/settlements/shops') {
      await pendingShops.promise;
      return [{id: 123, name: '测试店铺'}, {id: 0, name: '线下'}];
    }
    if (path === 'jst/settlements') {
      submissions.push(body);
      return {state: {orders: []}};
    }
    assert.equal(path, 'jst/settlements/candidates');
    queries.push(body);
    if (queries.length === 1) await pending.promise;
    if (body.shopId === '0') return [];
    return [{id: body.customerId === 'a' ? '101' : '102', shopId: body.shopId,
      amount: 100, shippedOn: body.searchStart, status: 'Sent'}];
  });
  await page.goto(origin + '/settlement.html');
  const button = name => page.getByRole('button', {name, exact: true});
  const customer = button(/^付款客户：/), shop = button(/^聚水潭店铺：/);
  const search = button('查询可选销售单'), submit = button('提交飞书审批');
  const amount = page.getByLabel('确认结算金额'), note = page.getByLabel('备注');
  const confirm = page.getByLabel('确认所有选中的销售单均属于所选付款客户');
  const select = async (picker, name) => { await picker.click(); await button(name).click(); };

  await page.getByText('正在加载客户资料…').waitFor();
  await page.getByText('正在加载店铺…').waitFor();
  assert(await customer.isDisabled() && await shop.isDisabled());
  await button('签单人，必填，建单员').click();
  await page.getByRole('option', {name: '销售员甲'}).click();
  assert(await button('签单人，必填，销售员甲').isVisible());
  assert.equal(await page.locator('.read-field').first().innerText(), '提交人\n\n建单员');
  pendingCustomers.resolve();
  await select(customer, '甲客户');
  assert(await shop.isDisabled() && await search.isDisabled());
  pendingShops.resolve();
  await select(shop, '测试店铺');
  await page.getByLabel('发货开始日').fill('2025-12-14');
  await page.getByLabel('发货结束日').fill('2025-12-15');
  await search.click();
  await button('正在查询…').waitFor();
  assert(await customer.isDisabled() && await shop.isDisabled() && await page.getByLabel('发货开始日').isDisabled());
  await button('签单人，必填，销售员甲').click();
  await page.getByRole('option', {name: '销售员乙'}).click();
  const owner = button('签单人，必填，销售员乙');
  assert(await owner.isEnabled());
  pending.resolve();
  await page.getByLabel('选择销售单 101').check();
  const first = {cycle: 'day', customerId: 'a', shopId: '123', periodStart: '2025-12-14', periodEnd: '2025-12-15',
    searchStart: '2025-12-14', searchEnd: '2025-12-15'};
  assert.deepEqual(queries, [first]);
  await amount.fill('88');
  await page.getByLabel('差额说明').fill('甲客户折扣');
  await note.fill('甲客户备注');
  await confirm.check();
  assert(await submit.isEnabled());

  await select(customer, '乙客户');
  assert.equal(await page.locator('.settlement-sales').count(), 0);
  assert(await amount.isHidden() && await submit.isDisabled());
  await page.getByText('缩小查询日期范围').click();
  await page.getByLabel('查询开始日').fill('2025-12-15');
  await search.click();
  await page.getByLabel('选择销售单 102').check();
  const next = {...first, customerId: 'b', searchStart: '2025-12-15'};
  assert.deepEqual(queries[1], next);
  assert.equal(await amount.inputValue(), '100');
  assert.equal(await note.inputValue(), '');
  assert(!await confirm.isChecked());
  assert(await submit.isDisabled());
  assert(await owner.isVisible());
  await confirm.check();
  await submit.click();
  await submit.waitFor();
  assert.equal(submissions.length, 1);
  assert.equal(submissions[0].owner, '销售员乙');
  assert.equal(submissions[0].customerId, 'b');

  // A second shop or subrange may contribute to the same customer's settlement.
  await page.getByLabel('查询开始日').fill('2025-12-14');
  assert.equal(await page.getByLabel('选择销售单 102').count(), 0);
  await select(shop, '线下（编号 0）');
  await search.click();
  await page.getByText(/该付款客户.*没有可选销售单/).waitFor();
  assert.deepEqual(queries[2], {...first, customerId: 'b', shopId: '0'});
  assert.equal(await amount.inputValue(), '100');
  await page.getByLabel('发货开始日').fill('2025-12-15');
  assert(await amount.isHidden());
  assert.deepEqual(errors, []);
  console.log('Settlement candidate query and customer change checks passed');
} finally {
  pending.resolve();
  pendingShops.resolve();
  pendingCustomers.resolve();
  await browser?.close();
  await server.close();
}
