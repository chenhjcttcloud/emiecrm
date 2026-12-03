// Run only against the disposable tax-transfer-e2e Compose fixture.
// UI_BASE_URL=http://127.0.0.1:<fixture-port> PLAYWRIGHT_MODULE=/tmp/<dedicated-package>/node_modules/playwright-core/index.mjs node tests/tax-transfer-e2e/ui-smoke.mjs
// Chrome uses a new temporary profile; this script never opens a user browser profile.
import assert from 'node:assert/strict';
import {mkdtemp, mkdir, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import path from 'node:path';

const base = new URL(process.env.UI_BASE_URL || '');
assert.equal(base.hostname, '127.0.0.1', 'Only the loopback disposable fixture may be tested');
assert(base.port && !['8088', '18088'].includes(base.port), 'Do not point this script at either local business service');
const {chromium} = await import(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const artifactDir = process.env.UI_ARTIFACT_DIR || await mkdtemp(path.join(tmpdir(), 'emie-tax-ui-artifacts-'));
await mkdir(artifactDir, {recursive: true});
const report = {scope: 'Disposable CRM fixture; external Feishu is a test substitute, not the real Feishu platform', cases: [], artifacts: artifactDir};
const endpoint = relative => new URL(relative, base).href;
async function api(relative, body, token) {
  const response = await fetch(endpoint(relative), {
    method: body ? 'POST' : 'GET',
    headers: {'Content-Type': 'application/json', ...(token ? {Authorization: `Bearer ${token}`} : {})},
    body: body ? JSON.stringify(body) : undefined,
    signal: AbortSignal.timeout(20_000),
  });
  const value = await response.json();
  assert(response.ok, `${relative}: HTTP ${response.status}: ${value.error || 'request failed'}`);
  return value;
}
const status = await api('/api/status');
assert.equal(status.testMode, true, 'The application must confirm isolated test mode');
const login = await api('/api/login', {name: 'e2e-admin', password: 'fixture-e2e-password'});
assert.equal(typeof login.token, 'string');
const initial = await api('/api/state', undefined, login.token);
const customer = initial.customers.find(row => row.name && row.id);
const product = initial.products.find(row => row.source === 'jushuitan' && row.enabled && !row.historicalOnly);
assert(customer && product, 'The disposable fixture must contain its synthetic customer and product');
const browser = await chromium.launch({
  executablePath: process.env.UI_BROWSER_EXECUTABLE || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  headless: true,
});
report.browser = browser.version();
const requests = [];
const escaped = value => value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

async function choose(page, dialog, label, name) {
  await dialog.getByRole('button', {name: new RegExp(`^${escaped(label)}，`)}).click();
  const options = page.getByRole('listbox', {name: label, exact: true});
  await options.getByRole('option').filter({hasText: name}).first().click();
}

async function animationsSettled(page) {
  await page.waitForFunction(() => document.querySelectorAll('.dialog-layer.is-closing').length === 0);
}

async function fillOrder(page, tax) {
  await page.goto(endpoint('/#sales-orders'));
  await page.getByRole('button', {name: '新建销售订单', exact: true}).click();
  const dialog = page.getByRole('dialog', {name: '订单与收款表单', exact: true});
  await dialog.getByRole('checkbox', {name: /海外退税订单/}).setChecked(tax);
  await choose(page, dialog, '客户名称', customer.name);
  await dialog.getByRole('button', {name: '添加产品明细', exact: true}).click();
  const picker = page.getByRole('dialog', {name: '添加商品', exact: true});
  const productRow = picker.getByRole('row').filter({hasText: product.code || product.jstSku}).first();
  await productRow.getByRole('checkbox', {name: `选择商品 ${product.name}`, exact: true}).check();
  await picker.getByRole('button', {name: '添加所选商品', exact: true}).click();
  await animationsSettled(page);
  await dialog.getByRole('spinbutton', {name: '数量', exact: true}).fill('1');
  await dialog.getByRole('spinbutton', {name: '销售价', exact: true}).fill('0');
  await dialog.getByRole('textbox', {name: '收货人', exact: true}).fill('E2E浏览器收件人');
  await dialog.getByRole('textbox', {name: '收货电话', exact: true}).fill('13800000000');
  if (tax) {
    await dialog.getByRole('textbox', {name: '收货地址', exact: true}).fill('上海市浦东新区E2E隔离测试地址');
  } else {
    await choose(page, dialog, '聚水潭店铺', 'UI只读测试店铺');
    await choose(page, dialog, '发货仓库', 'UI只读测试仓库');
    for (const [label, value] of [['省份', '上海市'], ['城市', '上海市'], ['区 / 县', '浦东新区']]) {
      await dialog.getByRole('button', {name: new RegExp(`^${escaped(label)}，`)}).click();
      const search = page.getByRole('combobox', {name: `搜索或填写${label}`, exact: true});
      await search.fill(value); await search.press('Enter');
    }
    await dialog.getByRole('textbox', {name: '详细地址', exact: true}).fill('E2E隔离测试地址1号');
  }
  await dialog.getByLabel('备注', {exact: true}).fill(`E2E浏览器${tax ? '已勾选' : '未勾选'}分流验证`);
  return dialog;
}

try {
  for (const tax of [true, false]) {
    const context = await browser.newContext({viewport: {width: 1440, height: 1100}});
    await context.addInitScript(token => sessionStorage.setItem('crm-token', token), login.token);
    const page = await context.newPage(); page.setDefaultTimeout(15_000);
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    const laneRequests = [];
    page.on('request', request => {
      const pathname = new URL(request.url()).pathname;
      if (request.method() !== 'POST' || !(/\/api\/tax-transfers\/orders\/[^/]+\/submit$/.test(pathname)
          || /\/api\/feishu\/approvals\/orders\/[^/]+\/create-and-submit$/.test(pathname))) return;
      const body = request.postDataJSON();
      const id = decodeURIComponent(pathname.split('/').at(-2));
      const order = body?.data?.orders?.find(row => row.id === id);
      const item = {route: pathname, orderId: id, taxDeclaration: order?.taxDeclaration === true};
      laneRequests.push(item); requests.push(item);
    });
    // The fixture deliberately has no ERP connection. Only these two read-only
    // catalog responses are supplied in the ordinary lane so its form can be
    // completed. Both business POST routes still reach the real CRM API.
    if (!tax) {
      await page.route('**/api/jst/credit-shipping-options', route => route.fulfill({json: {
        mode: 'CREDIT', enabled: true, accountingMode: 'ON_ACCOUNT_TENDER',
        shops: [{id: 901, name: 'UI只读测试店铺'}], warehouses: [{id: 902, name: 'UI只读测试仓库'}],
      }}));
      await page.route('**/api/jst/logistics-companies?*', route => route.fulfill({json: []}));
    }
    try {
      const dialog = await fillOrder(page, tax);
      assert.equal(await dialog.getByRole('checkbox', {name: /海外退税订单/}).isChecked(), tax);
      await dialog.getByRole('checkbox', {name: /海外退税订单/}).scrollIntoViewIfNeeded();
      const before = path.join(artifactDir, tax ? 'checked-before-submit.png' : 'unchecked-before-submit.png');
      await animationsSettled(page);
      await page.screenshot({path: before, fullPage: true, animations: 'disabled'});
      const match = tax ? /\/api\/tax-transfers\/orders\/[^/]+\/submit$/
        : /\/api\/feishu\/approvals\/orders\/[^/]+\/create-and-submit$/;
      const responsePromise = page.waitForResponse(response => response.request().method() === 'POST' && match.test(new URL(response.url()).pathname));
      await dialog.locator('.modal-footer button[type="submit"]').click();
      const response = await responsePromise;
      const result = await response.json();
      assert.equal(laneRequests.length, 1, 'A single click must use exactly one submission lane');
      assert.equal(laneRequests[0].taxDeclaration, tax);
      if (tax) {
        assert.equal(response.status(), 200, result.error);
        assert.equal(result.transfer?.orderId, laneRequests[0].orderId);
        assert(result.transfer?.status, 'The real CRM API must create the durable transfer');
        await dialog.waitFor({state: 'hidden'});
        await animationsSettled(page);
        assert.equal(await page.locator('.dialog-layer').count(), 0, 'The submitted order drawer must finish closing');
      } else {
        // No synthetic ERP write/warehouse validation is enabled by the browser
        // catalog fixture. A real backend rejection here is expected and is
        // explicitly distinguished from successful domestic/ERP acceptance.
        assert([400, 503].includes(response.status()), 'The isolated fixture must reject unavailable ERP validation');
        assert.match(result.error || '', /聚水潭|仓库/, 'The rejection must identify the deliberately unavailable ERP connection');
        assert(!result.transfer, 'An unchecked order must not create an overseas transfer');
        await page.waitForFunction(() => !document.querySelector('form[aria-busy="true"]'));
      }
      assert.deepEqual(errors, [], 'The browser must have no uncaught JavaScript errors');
      await page.screenshot({path: path.join(artifactDir, tax ? 'checked-after-submit.png' : 'unchecked-after-submit.png'), fullPage: true, animations: 'disabled'});
      report.cases.push({checked: tax, passed: true, request: laneRequests[0], httpStatus: response.status(),
        transferStatus: result.transfer?.status, readOnlyCatalogFixtures: !tax,
        scope: tax ? 'Real browser -> real domestic transfer API accepted; receiver/Feishu progression checked by separate API E2E'
          : 'Browser routes unchecked order to real domestic approval API; read-only UI catalogs supplied, backend ERP validation deliberately unavailable'});
    } catch (error) {
      await page.screenshot({path: path.join(artifactDir, tax ? 'checked-failure.png' : 'unchecked-failure.png'), fullPage: true}).catch(() => {});
      report.cases.push({checked: tax, passed: false, error: error.message, requests: laneRequests});
      throw error;
    } finally { await context.close(); }
  }
  report.passed = true;
} catch (error) {
  report.passed = false; report.error = error.message; process.exitCode = 1;
} finally {
  report.requests = requests;
  await writeFile(path.join(artifactDir, 'ui-report.json'), JSON.stringify(report, null, 2));
  console.log(JSON.stringify(report, null, 2));
  await browser.close();
}
