// Synthetic browser regression; never connects to a business database or ERP.
// PLAYWRIGHT_MODULE=/path/to/playwright/index.mjs UI_BROWSER_EXECUTABLE=/path/to/chrome node tests/order-edit-ui.mjs
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {createServer} from 'vite';

const {chromium} = await import(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const root = fileURLToPath(new URL('../', import.meta.url));
const taxAccounts = {
  'tax-overseas': {canDeclareOverseasTax: true},
  'tax-domestic': {canDeclareOverseasTax: false},
  'tax-unassigned': {},
};
const scenarios = ['draft', 'pending', 'approved', 'erp', 'credit-task', ...Object.keys(taxAccounts)];
let scenario, stored;
let reassigned = false;
const requests = [], errors = [], unexpected = [];

function fixture() {
  return {revision: 1,
    customers: [{id: 'c1', name: '测试客户', owner: '测试员', balance: 0}],
    products: [{id: 'p1', name: '测试商品', model: '测试型号', source: 'jushuitan', enabled: true, jstSku: 'TEST', price: 100}],
    orders: [{id: 'fixture-order', type: '销售订单', status: scenario === 'approved' ? '已批准' : '草稿',
      customerId: 'c1', customer: '测试客户', owner: '测试员', total: 100, paid: 0,
      items: [{product: 'p1', qty: 1, price: 100}], note: '原备注', attachments: [],
      approvalDraft: {creditFulfillment: true}, created: '2026-12-11 15:00:00', updated: '2026-12-11 15:25:21'}]};
}
function approval() {
  if (scenario === 'credit-task') return {orderId: 'fixture-order', status: 'FAILED',
    creditPush: {status: 'FAILED', soId: 'fixture-original'}};
  return ['pending', 'approved'].includes(scenario) ? {orderId: 'fixture-order',
    status: scenario === 'pending' ? 'PENDING' : 'APPROVED', instanceCode: 'fixture-instance'} : null;
}
function shipment() {
  return scenario === 'erp' ? {orderId: 'fixture-order', status: 'ACCEPTED',
    soId: 'fixture-original', oId: 123, creditFulfillment: true} : null;
}
const server = await createServer({root, configFile: false, logLevel: 'error',
  server: {host: '127.0.0.1', port: 0},
  plugins: [{name: 'order-edit-fixture', configureServer(server) {
    server.middlewares.use(async (req, res, next) => {
      if (!req.url.startsWith('/api/')) return next();
      const url = new URL(req.url, 'http://127.0.0.1'), path = url.pathname.slice(5);
      requests.push({scenario, path, method: req.method});
      const respond = (status, data) => {
        res.writeHead(status, {'Content-Type': 'application/json'});
        res.end(JSON.stringify(data));
      };
      if (req.method !== 'GET') {
        if (req.method === 'POST' && path === 'state' && ['erp', 'credit-task'].includes(scenario)) {
          const chunks = [];
          for await (const chunk of req) chunks.push(chunk);
          const body = JSON.parse(Buffer.concat(chunks).toString());
          assert.equal(body.revision, stored.revision);
          stored = {...body.data, revision: stored.revision + 1};
          return respond(200, stored);
        }
        unexpected.push({method: req.method, path});
        return respond(405, {error: 'Fixture forbids this write'});
      }
      const record = approval(), ship = shipment();
      let data;
      if (path === 'status') data = {setup: true, loginRequired: true, testMode: true};
      else if (path === 'me') data = {name: 'fixture', displayName: '测试员', role: '管理员', ...taxAccounts[scenario],
        ...(reassigned ? {canDeclareOverseasTax: false} : {}),
        permissions: ['business.read', 'business.write', 'payment.write', 'order.approve']};
      else if (path === 'state') data = stored;
      else if (path === 'orders/list') data = {displayOnly: true, rows: stored.orders,
        total: 1, page: 1, pageSize: 20, summary: {orderCount: 1, pendingCount: 0, total: '100.00'},
        options: {customers: ['测试客户'], owners: ['测试员'], statuses: ['草稿', '已批准']},
        shipments: ship ? {[ship.orderId]: ship} : {}};
      else if (path === 'feishu/approvals') data = record ? [record] : [];
      // Saving annotations must work even while approval submission is unavailable.
      else if (path === 'feishu/approvals/config') data = {enabled: false, canSubmit: false, salesEnabled: false};
      else if (path === 'jst/shipments') data = ship ? [ship] : [];
      else if (path === 'jst/config') data = {configured: false, environment: 'sandbox'};
      else if (path === 'jst/credit-shipping-options') data = {enabled: false, mode: 'CREDIT', shops: [], warehouses: []};
      else if (path.endsWith('/revisions')) data = {canReopen: false, reason: '', activeRevision: null, rows: []};
      else if (path.endsWith('/history')) data = {entries: []};
      else if (path.endsWith('/flow')) data = {nodes: [], timeline: []};
      else if (['auth/feishu/config', 'feishu/receipt-approvals/config', 'tax-transfers/config'].includes(path)) data = {enabled: false};
      else if (path === 'system/users') data = [
        {name: 'overseas', displayName: '海外签单人', department: '海外事业部', status: '启用'},
        {name: 'domestic', displayName: '国内签单人', department: '国内事业部', status: '启用'},
      ];
      else if (path === 'jst/warehouses') data = [{id: '123', name: '测试仓库'}];
      else if (['system/payment-methods', 'feishu/receipt-approvals', 'tax-transfers',
        'jst/logistics-companies'].includes(path)) data = [];
      else {unexpected.push({method: req.method, path}); return respond(404, {});}
      return respond(200, data);
    });
  }}]});

async function checkNewOrder(page, allowed) {
  await page.getByRole('button', {name: '新建销售订单', exact: true}).click();
  const dialog = page.getByRole('dialog', {name: '订单与收款表单', exact: true});
  const option = dialog.locator('.tax-declaration-option');
  const checkbox = dialog.getByRole('checkbox', {name: /海外退税订单/});
  const owner = dialog.getByRole('button', {name: /^签单人，/});
  await owner.waitFor();
  assert.equal(await option.count(), allowed ? 1 : 0);
  const otherOwner = allowed ? '国内签单人' : '海外签单人';
  await owner.click();
  await page.getByRole('listbox', {name: '签单人'}).getByRole('option', {name: otherOwner, exact: true}).click();
  assert.equal(await owner.innerText(), otherOwner);
  assert.equal(await option.count(), allowed ? 1 : 0, 'Changing the signer must not change account access');
  if (!allowed) {
    assert.equal(await checkbox.count(), 0);
    assert.doesNotMatch(await dialog.innerText(), /海外退税订单/);
    return;
  }
  assert.equal(await checkbox.isChecked(), false);
  await checkbox.check();
  assert.equal(await checkbox.isChecked(), true);
  await owner.click();
  await page.getByRole('listbox', {name: '签单人'}).getByRole('option', {name: '海外签单人', exact: true}).click();
  assert.equal(await checkbox.isChecked(), true);
  const warehouse = dialog.locator('.order-warehouse-picker');
  await warehouse.getByRole('button', {name: /^发货仓库，/}).waitFor();
  await warehouse.getByText('仓库选填，实际发货仓库由海外确认。').waitFor();
  for (const width of [1440, 390]) {
    await page.setViewportSize({width, height: 900});
    const card = await option.boundingBox(), picker = await warehouse.boundingBox();
    assert(picker.y - (card.y + card.height) >= 12, 'The warehouse field needs space below the tax option at ' + width + 'px');
    assert(await option.evaluate(node => node.scrollWidth <= node.clientWidth), 'Tax option overflows at ' + width + 'px');
    if (process.env.UI_ARTIFACT_DIR)
      await dialog.locator('.drawer').screenshot({path: process.env.UI_ARTIFACT_DIR + '/tax-' + width + '.png', animations: 'disabled'});
  }
}

let browser;
const reports = [];
try {
  await server.listen();
  const origin = new URL(server.resolvedUrls.local[0]).origin;
  browser = await chromium.launch({headless: true, ...(process.env.UI_BROWSER_EXECUTABLE ?
    {executablePath: process.env.UI_BROWSER_EXECUTABLE} : {})});
  for (scenario of scenarios) {
    stored = fixture();
    reassigned = false;
    if (Object.hasOwn(taxAccounts, scenario))
      stored.orders.push({...stored.orders[0], id: 'fixture-tax', taxDeclaration: true});
    const before = structuredClone(stored);
    const context = await browser.newContext({viewport: {width: 1440, height: 1100}, serviceWorkers: 'block'});
    await context.addInitScript(() => sessionStorage.setItem('crm-token', 'synthetic-edit-fixture'));
    await context.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort());
    const page = await context.newPage();
    page.setDefaultTimeout(10_000);
    page.on('pageerror', error => errors.push(error.message));
    await page.goto(origin + '/#sales-orders');
    if (Object.hasOwn(taxAccounts, scenario)) {
      const allowed = taxAccounts[scenario].canDeclareOverseasTax === true;
      const ordinary = page.getByRole('button', {name:'查看订单 fixture-order', exact:true});
      const tax = page.getByRole('button', {name:'查看订单 fixture-tax', exact:true});
      await ordinary.waitFor();
      assert.equal(await tax.count(), allowed ? 1 : 0);
      await checkNewOrder(page, allowed);
      if (allowed) {
        await page.getByRole('button', {name:'取消', exact:true}).click();
        await page.locator('.dialog-layer').waitFor({state:'detached'});
        await tax.click();
        const detail = page.getByRole('dialog', {name:'订单详情'});
        await detail.getByText('海外退税订单', {exact:true}).waitFor();
        reassigned = true;
        await page.evaluate(() => window.dispatchEvent(new Event('focus')));
        await detail.waitFor({state:'detached'});
        await ordinary.waitFor();
        assert.equal(await tax.count(), 0, 'Revoking department access clears the open detail and the stale row');
        await checkNewOrder(page, false);
      }
      reports.push({scenario, taxOptionVisible: allowed});
      await context.close();
      continue;
    }
    await page.locator('.order-menu-trigger').first().click();
    const menuLabel = scenario === 'draft' ? '编辑' : '修改备注和附件';
    await page.getByRole('group', {name: '订单操作', exact: true}).getByRole('button', {name: menuLabel, exact: true}).click();
    const dialog = page.getByRole('dialog', {name: '订单与收款表单', exact: true});
    await dialog.waitFor();
    assert.equal(await dialog.locator('h2').innerText(), scenario === 'draft' ? '编辑订单' : '修改订单备注和附件');
    const quantity = dialog.getByRole('spinbutton', {name: '数量', exact: true});
    const price = dialog.getByRole('spinbutton', {name: '销售价', exact: true});
    assert.equal(await quantity.isDisabled(), scenario !== 'draft');
    assert.equal(await price.isDisabled(), scenario !== 'draft');
    const note = dialog.getByLabel('备注', {exact: true});
    await note.fill('输入验证');
    assert.equal(await note.inputValue(), '输入验证');
    if (scenario === 'draft') {
      await quantity.fill('2'); await price.fill('42.8333');
      assert.equal(await quantity.inputValue(), '2'); assert.equal(await price.inputValue(), '42.8333');
    }
    if (['erp', 'credit-task'].includes(scenario)) {
      assert.match(await dialog.locator('.approval-lock-note').innerText(), /聚水潭推送任务，核心信息暂时锁定/);
      assert(await dialog.getByRole('button', {name: '重新发起飞书审批', exact: true}).isDisabled());
      const saved = page.waitForResponse(response => new URL(response.url()).pathname === '/api/state' && response.request().method() === 'POST');
      await dialog.getByRole('button', {name: '保存备注和附件', exact: true}).click();
      assert.equal((await saved).status(), 200);
      await page.waitForFunction(() => !document.querySelector('.dialog-layer.is-open'));
      assert.equal(stored.orders[0].note, '输入验证');
      assert.deepEqual({...stored.orders[0], note: before.orders[0].note, updated: before.orders[0].updated}, before.orders[0]);
      assert.deepEqual(stored.customers, before.customers); assert.deepEqual(stored.products, before.products);
    }
    reports.push({scenario, coreEditable: scenario === 'draft', noteEditable: true});
    await context.close();
  }
  assert.deepEqual(errors, []); assert.deepEqual(unexpected, []);
  const writes = requests.filter(request => request.method !== 'GET');
  assert.equal(writes.length, 2); assert(writes.every(request => request.path === 'state'));
  console.log(JSON.stringify({passed: true, reports, syntheticAnnotationSaves: writes.length, approvalOrErpWrites: 0}, null, 2));
} finally {
  await browser?.close(); await server.close();
}
