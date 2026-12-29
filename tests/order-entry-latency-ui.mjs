// Local, synthetic browser regression. External requests and all writes are blocked.
// PLAYWRIGHT_MODULE=/path/to/playwright/index.mjs UI_BROWSER_EXECUTABLE=/path/to/chrome node tests/order-entry-latency-ui.mjs
import assert from 'node:assert/strict';
import {setTimeout as delay} from 'node:timers/promises';
import {fileURLToPath} from 'node:url';
import {createServer} from 'vite';
import {fixtureEditorContext} from './order-editor-fixture.mjs';

const {chromium} = await import(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const root = fileURLToPath(new URL('../', import.meta.url));
const state = {revision: 1, orders: [],
  customers: [{id: 'c1', name: '测试客户', owner: '测试员', balance: 0}],
  products: [{id: 'p1', name: '测试商品', source: 'jushuitan', enabled: true, jstSku: 'TEST', price: 100}]};
const api = {
  status: {setup: true, loginRequired: true, testMode: true},
  me: {name: 'fixture', displayName: '测试员', role: '销售',
    permissions: ['business.read', 'business.write', 'payment.write', 'order.approve']},
  state: {...state, customers: [{id: 'old', name: '旧客户'}]},
  'orders/list': {displayOnly: true, revision: 1, rows: [], total: 0, page: 1, pageSize: 20,
    summary: {orderCount: 0, pendingCount: 0, total: '0.00'},
    options: {customers: [], owners: [], statuses: []}, shipments: {}},
  'orders/editor-context': fixtureEditorContext(state),
  'legacy/history/prepayments': [],
  'auth/feishu/config': {enabled: false},
  'feishu/approvals': [], 'feishu/approvals/config': {enabled: true, canSubmit: true, salesEnabled: true},
  'feishu/receipt-approvals': [], 'feishu/receipt-approvals/config': {enabled: false},
  'tax-transfers': [], 'tax-transfers/config': {enabled: false},
  'system/payment-methods': [{id: 'bank', name: '银行转账', status: '启用'}], 'system/member-names': ['测试员', '其他签单人'],
  'jst/config': {configured: true, environment: 'sandbox', uploadsEnabled: false},
  'jst/shipments': [], 'jst/warehouses': [], 'jst/logistics-companies': [],
  'jst/credit-shipping-options': {enabled: false, mode: 'CREDIT', shops: [], warehouses: []},
  'jst/settlements/shops': [{id: 1, name: '测试店铺'}],
};

const server = await createServer({root, configFile: false, envFile: false, logLevel: 'error',
  server: {host: '127.0.0.1', port: 0, hmr: false}});
const sale = {page: 'sales-orders', button: '新建销售订单', title: '新建订单'};
const settlement = {page: 'sales-orders', button: '聚水潭结算补录', title: '聚水潭结算补录'};
const advance = {page: 'advance', button: '新建', title: '新建预收款'};
const editorPath = 'orders/editor-context';

async function checkForm(page, dialog, customer, scenario) {
  await customer.click();
  if (scenario === settlement) {
    await dialog.getByRole('button', {name: '测试客户', exact: true}).click();
    assert.equal(await customer.innerText(), '测试客户');
    await dialog.getByRole('button', {name: '聚水潭店铺：测试店铺'}).waitFor();
    return;
  }
  await page.getByRole('listbox', {name: '客户名称'}).getByRole('option', {name: '测试客户'}).click();
  assert.equal(await customer.innerText(), '测试客户');
  if (scenario === advance) {
    await dialog.getByRole('button', {name: /^第1行收款方式：/}).click();
    await dialog.getByRole('button', {name: '银行转账', exact: true}).click();
    const amount = dialog.getByRole('spinbutton', {name: '第1行预收款金额'});
    await amount.fill('88.35');
    assert.equal(await amount.inputValue(), '88.35');
    return;
  }
  await dialog.getByRole('button', {name: '添加产品明细'}).click();
  const picker = page.getByRole('dialog', {name: '添加商品'});
  await picker.getByRole('checkbox', {name: '选择商品 测试商品'}).check();
  await picker.getByRole('button', {name: '添加所选商品'}).click();
  await picker.waitFor({state: 'detached'});
  assert.equal(await dialog.getByRole('button', {name: '选择产品（第1行）'}).innerText(), '测试商品');
}

async function checkEntry(browser, origin, scenario, failFirst = false) {
  const context = await browser.newContext({viewport: {width: 1440, height: 1100}, serviceWorkers: 'block'});
  const formRequests = new Set(), errors = [];
  const gate = Promise.withResolvers();
  let editorReads = 0, opening = false;
  try {
    await context.addInitScript(() => sessionStorage.setItem('crm-token', 'synthetic-entry-fixture'));
    await context.route('**/*', async route => {
      const request = route.request(), url = new URL(request.url());
      if (url.origin !== origin) return route.abort();
      if (request.method() === 'GET' && !url.pathname.startsWith('/api/')) return route.continue();
      const path = url.pathname.slice(5);
      if (opening) formRequests.add(path);
      if (request.method() !== 'GET' || !Object.hasOwn(api, path)) {
        errors.push(request.method() + ' ' + path);
        return route.fulfill({status: 405, json: {}});
      }
      if (path === editorPath) {
        if (url.searchParams.has('orderId')) errors.push('Unexpected orderId for new form');
        if (++editorReads === 1) {
          // Even a slow browser must exercise the disabled state before receiving the fixture.
          await Promise.all([delay(1500), gate.promise]);
          if (failFirst) return route.fulfill({status: 503, json: {error: '测试读取失败'}});
        }
      }
      // The advance list already fetches the full data on navigation.
      if ((scenario !== advance || opening) && ['state', 'jst/shipments'].includes(path)) {
        errors.push('Unexpected full read: ' + path);
        await delay(3000);
      }
      return route.fulfill({json: api[path]});
    });
    const page = await context.newPage();
    page.setDefaultTimeout(8000);
    page.on('pageerror', error => errors.push(error.message));
    await Promise.all([
      page.waitForRequest(request => new URL(request.url()).pathname === '/api/' + editorPath),
      page.goto(origin + '/#' + scenario.page),
    ]);
    const button = page.getByRole('button', {name: scenario.button, exact: true});
    const dialog = page.getByRole('dialog').filter({has: page.getByRole('heading', {name: scenario.title, exact: true})});
    const customer = dialog.getByRole('button', {name: scenario === settlement ? /^付款客户：/ : /^客户名称，/});
    const submit = dialog.locator('button[type="submit"]');
    const save = dialog.getByRole('button', {name: '保存草稿', exact: true});
    const add = dialog.getByRole('button', {name: '添加产品明细', exact: true});
    const note = dialog.getByLabel('备注', {exact: true});
    async function open() {
      await button.evaluate(node => node.addEventListener('click', () => {window.clicked = performance.now()}, {once: true}));
      opening = true;
      await button.click();
      const shown = await page.waitForFunction(() => {
        const el = document.querySelector('[role="dialog"] h2');
        if (el?.getClientRects().length) return Math.round(performance.now() - window.clicked);
      });
      const ms = await shown.jsonValue();
      assert(ms < 1000, scenario.title + ' took ' + ms + 'ms to open');
      await dialog.waitFor();
      return ms;
    }
    async function close() {
      await dialog.getByRole('button', {name: '取消', exact: true}).click();
      await dialog.waitFor({state: 'detached'});
    }
    async function checkPending() {
      assert(await customer.isDisabled(), 'Must wait for current customers');
      assert(await submit.isDisabled(), 'Must not submit without current references');
      if (scenario !== settlement) {
        assert(await save.isDisabled(), 'Must not save without current references');
        assert(await add.isDisabled(), 'Must not pick stale products');
      }
    }

    const shownMs = await open();
    await dialog.getByRole('status').filter({hasText: '正在加载客户'}).waitFor();
    await checkPending();
    if (scenario === sale) {
      const signer = dialog.getByRole('button', {name: /^签单人，/});
      await signer.click();
      await page.getByRole('listbox', {name: '签单人'}).getByRole('option', {name: '其他签单人', exact: true}).click();
      assert.match(await signer.innerText(), /其他签单人/);
      assert(await customer.isDisabled(), '签单人名单不依赖客户或商品加载完成');
      await note.fill('已取消的输入');
      await close();
      await open();
      await checkPending();
      assert.equal(await note.inputValue(), '');
      await note.fill('加载期间保留');
    }
    if (scenario === settlement) {
      // Shops are independent of customer data, and the chosen shop must survive hydration.
      await dialog.getByRole('button', {name: /^聚水潭店铺：/}).click();
      await dialog.getByRole('button', {name: '测试店铺', exact: true}).click();
    }
    assert.equal(editorReads, 1, 'An open form must reuse the pending preload');
    gate.resolve();
    if (failFirst) {
      const retry = dialog.getByRole('button', {name: /重试|重新加载/});
      await dialog.getByRole('alert').filter({hasText: '测试读取失败'}).waitFor();
      await checkPending();
      await retry.click();
    }
    await checkForm(page, dialog, customer, scenario);
    if (scenario !== settlement) assert(await save.isEnabled());
    if (scenario === sale) assert.equal(await note.inputValue(), '加载期间保留');
    await close();
    const warmMs = await open();
    assert(await customer.isEnabled(), 'Reopening should use the loaded customers');
    await close();
    assert.equal(editorReads, failFirst ? 2 : 1);
    assert.deepEqual(errors, []);
    console.log({title: scenario.title, failFirst, shownMs, warmMs, editorReads, formRequests: [...formRequests]});
  } finally {
    gate.resolve();
    await context.close();
  }
}

let browser;
try {
  await server.listen();
  const origin = new URL(server.resolvedUrls.local[0]).origin;
  browser = await chromium.launch({headless: true, executablePath: process.env.UI_BROWSER_EXECUTABLE});
  for (const scenario of [sale, settlement, advance]) await checkEntry(browser, origin, scenario);
  await checkEntry(browser, origin, settlement, true);
} finally {
  await browser?.close();
  await server.close();
}
