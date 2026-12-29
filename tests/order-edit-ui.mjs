// Synthetic browser regression; never connects to a business database or ERP.
// PLAYWRIGHT_MODULE=/path/to/playwright/index.mjs UI_BROWSER_EXECUTABLE=/path/to/chrome node tests/order-edit-ui.mjs
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {createServer} from 'vite';
import {fixtureEditorContext,fixtureApplyEditorCommand} from './order-editor-fixture.mjs';

const {chromium} = await import(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const root = fileURLToPath(new URL('../', import.meta.url));
const taxAccounts = {
  'tax-overseas': {canDeclareOverseasTax: true},
  'tax-domestic': {canDeclareOverseasTax: false},
  'tax-unassigned': {},
};
const editableScenarios = ['draft', 'read-only'];
const approvedScenarios = ['approved','missing-customer','missing-product'];
const scenarios = [...editableScenarios, 'pending', 'approved', 'erp', 'credit-task', 'missing-customer', 'missing-product', ...Object.keys(taxAccounts)];
const warehouses = [
  {id: '101', name: '慢响应仓'}, {id: '102', name: '甲仓'},
  {id: '103', name: '乙仓'}, {id: '104', name: '重试仓'},
  {id: '105', name: '返回错误仓号'},
];
let scenario, stored;
let reassigned = false;
const requests = [], errors = [], unexpected = [];

function fixture() {
  return {revision: 1,
    customers: [{id: 'c1', name: '测试客户', owner: '测试员', balance: 0}],
    products: [
      {id: 'p1', name: '测试商品', model: '测试型号', source: 'jushuitan', enabled: true, jstSku: 'TEST', price: 100},
      {id: 'p2', name: '乙仓商品', source: 'jushuitan', enabled: true, jstSku: 'SKU-B', price: 19},
      {id: 'p3', name: '停用商品', source: 'jushuitan', enabled: false, jstSku: 'DISABLED', price: 10},
      {id: 'p4', name: '历史商品', source: 'jushuitan', enabled: true, historicalOnly: true, jstSku: 'OLD', price: 11},
    ],
    orders: [{id: 'fixture-order', type: '销售订单', status: approvedScenarios.includes(scenario) ? '已批准' : '草稿',
      ...(scenario==='missing-customer'?{}:{customerId:'c1'}), customer: '测试客户', owner: '测试员', total: 100, paid: 0,
      ...(scenario==='read-only'?{freight:15.6,total:115.6}:{}),
      items: [{product:scenario==='missing-product'?'missing-sku':'p1', qty: 1, price: 100}], note: '原备注', attachments: [],
      approvalDraft: {creditFulfillment: true,
        ...(editableScenarios.includes(scenario) ? {recipientName: '测试收件人', recipientPhone: '00000000000',
          recipientProvince: '广东省', recipientCity: '深圳市', recipientDistrict: '龙岗区', recipientAddress: '隔离测试路1号'} : {}),
        ...(['pending', 'approved', 'erp', 'credit-task'].includes(scenario) ? {warehouseId: '102', warehouseName: '甲仓'} : {})},
      created: '2026-12-11 15:00:00', updated: '2026-12-11 15:25:21'}]};
}
function approval() {
  if (scenario === 'credit-task') return {orderId: 'fixture-order', status: 'FAILED',
    creditPush: {status: 'FAILED', soId: 'fixture-original'}};
  return ['pending', ...approvedScenarios].includes(scenario) ? {orderId: 'fixture-order',
    status: scenario === 'pending' ? 'PENDING' : 'APPROVED', instanceCode: 'fixture-instance'} : null;
}
function shipment() {
  return scenario === 'erp' ? {orderId: 'fixture-order', status: 'ACCEPTED',
    soId: 'fixture-original', oId: 123, creditFulfillment: true} : null;
}
const server = await createServer({root, configFile: false, logLevel: 'error',
  server: {host: '127.0.0.1', port: 0, hmr: false},
  plugins: [{name:'order-edit-fixture',enforce:'pre',transform(code,id){if(process.env.UI_STRICT_MODE==='1'&&id.endsWith('/src/main.jsx'))return code.replace('render(<AuthBoundary>','render(<React.StrictMode><AuthBoundary>').replace('</AuthBoundary>);','</AuthBoundary></React.StrictMode>);')},configureServer(server) {
    server.middlewares.use(async (req, res, next) => {
      if (!req.url.startsWith('/api/')) return next();
      const url = new URL(req.url, 'http://127.0.0.1'), path = url.pathname.slice(5);
      requests.push({scenario, path, method: req.method});
      const respond = (status, data) => {
        res.writeHead(status, {'Content-Type': 'application/json'});
        res.end(JSON.stringify(data));
      };
      if (req.method !== 'GET') {
        if (req.method === 'POST' && path === 'orders/fixture-order/notes-approval' && approvedScenarios.includes(scenario)) {
          const chunks = [];
          for await (const chunk of req) chunks.push(chunk);
          const body = JSON.parse(Buffer.concat(chunks).toString());
          if (body.confirmed!==true || body.reason!=='核实补充信息' || body.note!=='输入验证' || !body.requestId || !body.baseOrderEtag)
            return respond(400,{error:'备注审批信息不完整'});
          return respond(200,{id:'synthetic-approval',status:'PENDING',canSubmit:false});
        }
        if (req.method === 'POST' && path === 'orders/fixture-order/editor-draft' && [...editableScenarios,'erp','credit-task'].includes(scenario)) {
          const chunks = [];
          for await (const chunk of req) chunks.push(chunk);
          const body = JSON.parse(Buffer.concat(chunks).toString());
          const applied=fixtureApplyEditorCommand(stored,body,'draft');stored=applied.state;
          return respond(200,applied.result);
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
      else if(path==='orders/editor-context')data={...fixtureEditorContext(stored,{orderId:url.searchParams.get('orderId')||undefined,approval:record,shipment:ship}),submitterName:'建单乙'};
      else if (path === 'state') data = stored;
      else if (path === 'orders/fixture-order/notes-approval' && approvedScenarios.includes(scenario))
        data = {status:'NONE',canSubmit:true,signerName:'测试员'};
      else if (path === 'orders/list') data = {displayOnly: true, rows: stored.orders.map(row=>({...row,submitterName:'建单乙'})),
        total: 1, page: 1, pageSize: 20, summary: {orderCount: 1, pendingCount: 0, total: '100.00'},
        options: {customers: ['测试客户'], owners: ['测试员'], statuses: ['草稿', '已批准']},
        shipments: ship ? {[ship.orderId]: ship} : {}};
      else if (path === 'feishu/approvals') data = record ? [record] : [];
      // Saving annotations must work even while approval submission is unavailable.
      else if (path === 'feishu/approvals/config') data = editableScenarios.includes(scenario)
        ? {enabled: true, canSubmit: true, salesEnabled: true} : {enabled: false, canSubmit: false, salesEnabled: false};
      else if (path === 'jst/shipments') data = ship ? [ship] : [];
      else if (path === 'jst/config') data = {configured: editableScenarios.includes(scenario),
        environment: 'sandbox', uploadsEnabled: scenario === 'draft'};
      else if (path === 'jst/credit-shipping-options') data = scenario === 'draft'
        ? {enabled: true, mode: 'CREDIT', accountingMode: 'ON_ACCOUNT_TENDER', shops: [{id: 1, name: '测试店铺'}], warehouses}
        : {enabled: false, mode: 'CREDIT', shops: [], warehouses: []};
      else if (path === 'jst/warehouse-products' && scenario === 'read-only' && url.searchParams.get('warehouseId') === '123')
        data = {warehouseId: '123', items: [{skuId: 'TEST', qty: 4}]};
      else if (path === 'jst/warehouse-products' && scenario === 'tax-overseas' && url.searchParams.get('warehouseId') === '16181624')
        data = {warehouseId: '16181624', warehouseName:'亿觅国际贸易有限公司', items: [{skuId:'TEST', qty:4}]};
      else if (path.endsWith('/revisions')) data = {canReopen: false, reason: '', activeRevision: null, rows: []};
      else if (path.endsWith('/history')) data = {entries: []};
      else if (path.endsWith('/flow')) data = {nodes: [], timeline: []};
      else if (['auth/feishu/config', 'feishu/receipt-approvals/config', 'tax-transfers/config'].includes(path)) data = {enabled: false};
      else if (path === 'system/member-names') data = ['海外签单人', '国内签单人'];
      else if (path === 'jst/warehouses') data = [{id: '123', name: '测试仓库'}];
      else if (['system/payment-methods', 'feishu/receipt-approvals', 'tax-transfers',
        'jst/logistics-companies'].includes(path)) data = [];
      else {unexpected.push({method: req.method, path}); return respond(404, {});}
      return respond(200, data);
    });
  }}]});

async function checkWarehouseProducts(page, dialog, quantity, price) {
  const add = dialog.getByRole('button', {name: '添加产品明细', exact: true});
  const submit = dialog.getByRole('button', {name: '提交订单', exact: true});
  const firstLine = dialog.getByRole('button', {name: '选择产品（第1行）', exact: true});
  const picker = page.getByRole('dialog', {name: '添加商品', exact: true});
  const reload = dialog.getByRole('button', {name: '重新加载商品', exact: true});
  const missing = dialog.getByText('当前仓库无库存记录').first();
  const lookups = [];
  let delayedRoute, fail = true;
  // Hold the first response until after the next selection, including on clients
  // that abort obsolete requests instead of waiting for their responses.
  await page.route('**/api/jst/warehouse-products?*', async route => {
    const request = route.request();
    const warehouseId = new URL(request.url()).searchParams.get('warehouseId');
    assert.equal(request.method(), 'GET');
    lookups.push(warehouseId);
    if (warehouseId === '101') {
      delayedRoute = route;
      return;
    }
    if (warehouseId === '104' && fail) {
      fail = false;
      return route.fulfill({status: 503, json: {error: '仓库商品读取测试失败'}});
    }
    const items = warehouseId === '102' ?
      [{skuId: 'TEST', qty: 0}, {skuId: 'DISABLED', qty: 9}, {skuId: 'OLD', qty: 3}] :
      [{skuId: 'SKU-B', qty: 7}];
    await route.fulfill({json: {warehouseId: warehouseId === '105' ? '102' : warehouseId, items}});
  });
  async function warehouse(name) {
    await dialog.getByRole('button', {name: /^发货仓库，/}).click();
    await page.getByRole('listbox', {name: '发货仓库'}).getByRole('option').filter({hasText: name}).click();
  }
  async function checkProducts(names) {
    await picker.waitFor();
    const rows = picker.getByRole('checkbox', {name: /^选择商品 /});
    assert.deepEqual(await rows.evaluateAll(nodes => nodes.map(node => node.getAttribute('aria-label'))),
      names.map(name => '选择商品 ' + name));
  }
  async function closePicker() {
    await picker.getByRole('button', {name: '关闭商品选择'}).click();
    await picker.waitFor({state: 'detached'});
  }
  await add.click();
  await checkProducts(['测试商品', '乙仓商品']);
  await closePicker();
  assert.deepEqual(lookups, [], 'An unselected warehouse should use the existing catalog');
  await dialog.getByRole('button', {name: /^聚水潭店铺，/}).click();
  await page.getByRole('listbox', {name: '聚水潭店铺'}).getByRole('option').filter({hasText: '测试店铺'}).click();

  const slowRequest = page.waitForRequest(request => request.url().endsWith('/jst/warehouse-products?warehouseId=101'));
  await warehouse('慢响应仓');
  await slowRequest;
  assert(await add.isDisabled() && await firstLine.isDisabled() && await submit.isDisabled());
  await warehouse('甲仓');
  await add.click();
  await delayedRoute.fulfill({json: {warehouseId: '101', items: [{skuId: 'SKU-B', qty: 7}]}});
  await checkProducts(['测试商品']);
  const zeroStock = picker.getByRole('row').filter({hasText: '测试商品'});
  await picker.getByRole('columnheader', {name: '实物库存'}).waitFor();
  await zeroStock.getByRole('cell', {name: '0', exact: true}).waitFor();
  assert(await zeroStock.getByRole('checkbox', {name: '选择商品 测试商品'}).isEnabled());
  await closePicker();
  assert.equal(await missing.count(), 0);
  assert(await submit.isEnabled(), 'A zero physical quantity is still a stock record');

  await warehouse('乙仓');
  await missing.waitFor();
  assert(await submit.isDisabled(), 'A mismatched line blocks formal submission');
  assert(await dialog.getByRole('button', {name: '移除产品明细（第1行）'}).isEnabled());
  assert.match(await firstLine.innerText(), /测试商品/);
  assert.equal(await quantity.inputValue(), '2');
  assert.equal(await price.inputValue(), '42.8333');
  await firstLine.click();
  await checkProducts(['乙仓商品']);
  await picker.getByRole('checkbox', {name: '选择商品 乙仓商品'}).check();
  await picker.getByRole('button', {name: '添加所选商品'}).click();
  await picker.waitFor({state: 'detached'});
  await dialog.getByRole('button', {name: '移除产品明细（第1行）'}).click();
  await missing.waitFor({state: 'hidden'});
  assert.match(await firstLine.innerText(), /乙仓商品/);
  await quantity.fill('3');
  await price.fill('18.75');
  assert(await submit.isEnabled(), 'Removing the mismatched product should unlock submission');

  await warehouse('重试仓');
  await reload.waitFor();
  assert(await add.isDisabled() && await firstLine.isDisabled() && await submit.isDisabled());
  await reload.click();
  await add.click();
  await checkProducts(['乙仓商品']);
  await closePicker();
  await warehouse('请选择发货仓库');
  await add.click();
  await checkProducts(['测试商品', '乙仓商品']);
  await closePicker();

  await warehouse('返回错误仓号');
  await reload.waitFor();
  assert(await add.isDisabled() && await firstLine.isDisabled() && await submit.isDisabled());
  const saved = page.waitForResponse(response => new URL(response.url()).pathname === '/api/orders/fixture-order/editor-draft' && response.request().method() === 'POST');
  await dialog.getByRole('button', {name: '保存草稿', exact: true}).click();
  assert.equal((await saved).status(), 200);
  await dialog.waitFor({state: 'detached'});
  assert.deepEqual(lookups, ['101', '102', '103', '104', '104', '105']);
  assert.equal(stored.orders[0].status, '草稿');
  assert.equal(stored.orders[0].approvalDraft.warehouseId, '105');
  assert.deepEqual(stored.orders[0].items, [{product: 'p2', qty: '3', price: '18.75'}]);
  assert.equal(stored.orders[0].freight, 12.35);
  assert.equal(stored.orders[0].total, 68.6);
}

async function checkReadOnlyWarehouse(page, dialog) {
  await dialog.getByRole('button', {name: /^发货仓库，/}).click();
  await page.getByRole('listbox', {name: '发货仓库'}).getByRole('option').filter({hasText: '测试仓库'}).click();
  await dialog.getByText('测试仓库 · 1 种商品有库存记录').waitFor();
  assert(await dialog.getByRole('button', {name: /^聚水潭店铺，/}).isDisabled());
  assert(await dialog.getByRole('button', {name: '添加产品明细'}).isEnabled());
  const submit = dialog.getByRole('button', {name: '提交订单', exact: true});
  if (await submit.isEnabled()) {
    await submit.click();
    await dialog.getByRole('alert').filter({hasText: '聚水潭账期推送设置暂不可用'}).waitFor();
  }
  await dialog.getByRole('button', {name: '保存草稿', exact: true}).click();
  await dialog.waitFor({state: 'detached'});
  assert.equal(stored.orders[0].status, '草稿');
  assert.equal(stored.orders[0].approvalDraft.warehouseId, '123');
  assert.equal(stored.orders[0].approvalDraft.warehouseName, '测试仓库');
  assert.equal(stored.orders[0].freight, 0);
  assert.equal(stored.orders[0].total, 100);
}

async function checkNewOrder(page, allowed) {
  await page.getByRole('button', {name: '新建销售订单', exact: true}).click();
  const dialog = page.getByRole('dialog', {name: '订单与收款表单', exact: true});
  const option = dialog.locator('.tax-declaration-option');
  const checkbox = dialog.getByRole('checkbox', {name: /海外退税订单/});
  const owner = dialog.getByRole('button', {name: /^签单人，/});
  await owner.waitFor();
  const submitter = dialog.locator('[data-order-submitter] p');
  assert.equal(await submitter.innerText(), '测试员');
  const freight = dialog.getByRole('spinbutton', {name: '运费', exact: true});
  assert.equal(await freight.inputValue(), '0');
  await freight.fill('20');
  assert.equal(await option.count(), allowed ? 1 : 0);
  const otherOwner = allowed ? '国内签单人' : '海外签单人';
  await owner.click();
  await page.getByRole('listbox', {name: '签单人'}).getByRole('option', {name: otherOwner, exact: true}).click();
  assert.equal(await submitter.innerText(), '测试员');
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
  assert.equal(await freight.count(), 0);
  await owner.click();
  await page.getByRole('listbox', {name: '签单人'}).getByRole('option', {name: '海外签单人', exact: true}).click();
  assert.equal(await checkbox.isChecked(), true);
  const warehouse = dialog.locator('.order-warehouse-picker');
  await warehouse.getByText('亿觅国际贸易有限公司（编号 16181624）').waitFor();
  await dialog.getByText('亿觅国际贸易有限公司 · 1 种商品有库存记录').waitFor();
  assert.equal(await warehouse.getByRole('button', {name: /^发货仓库，/}).count(), 0);
  await checkbox.uncheck();
  assert.equal(await freight.inputValue(), '0');
  await warehouse.getByRole('button', {name: /^发货仓库，/}).waitFor();
  assert.equal(await warehouse.locator('input[name="warehouseId"]').inputValue(), '');
  await page.route('**/api/jst/warehouse-products?warehouseId=16181624',route=>route.fulfill({status:503,json:{error:'未配置网关'}}),{times:1});
  await checkbox.check();
  await warehouse.getByText('亿觅国际贸易有限公司（编号 16181624）').waitFor();
  await dialog.getByText(/国内未接入聚水潭/).waitFor();
  assert(await dialog.getByRole('button', {name: '添加产品明细'}).isEnabled());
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
    page.on('pageerror',error=>{errors.push(error.message);console.error('Browser error:',error.message)});
    await page.goto(origin + '/#sales-orders');
    if (Object.hasOwn(taxAccounts, scenario)) {
      const allowed = taxAccounts[scenario].canDeclareOverseasTax === true;
      const ordinary = page.getByRole('button', {name:'查看订单 fixture-order', exact:true});
      const tax = page.getByRole('button', {name:'查看订单 fixture-tax', exact:true});
      await ordinary.waitFor();
      assert.equal(await page.locator('.sales-orders-table td.order-submitter').first().innerText(), '建单乙');
      assert.equal(await tax.count(), allowed ? 1 : 0);
      await checkNewOrder(page, allowed);
      if (allowed) {
        await page.getByRole('button', {name:'取消', exact:true}).click();
        await page.locator('.dialog-layer').waitFor({state:'detached'});
        await tax.click();
        const detail = page.getByRole('dialog', {name:'订单详情'});
        await detail.getByText('建单乙', {exact:true}).waitFor();
        await detail.getByText('海外退税订单', {exact:true}).waitFor();
        await detail.getByText('亿觅国际贸易有限公司（编号 16181624）').waitFor();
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
    const editable = editableScenarios.includes(scenario);
    const menuLabel = editable ? '编辑' : '修改备注和附件';
    await page.getByRole('group', {name: '订单操作', exact: true}).getByRole('button', {name: menuLabel, exact: true}).click();
    const dialog = page.getByRole('dialog', {name: '订单与收款表单', exact: true});
    await dialog.waitFor();
    assert.equal(await dialog.locator('[data-order-submitter] p').innerText(), '建单乙');
    assert.equal(await dialog.locator('h2').innerText(), editable ? '编辑订单' : '修改订单备注和附件');
    const quantity = dialog.getByRole('spinbutton', {name: '数量', exact: true});
    const price = dialog.getByRole('spinbutton', {name: '销售价', exact: true});
    const freight = dialog.getByRole('spinbutton', {name: '运费', exact: true});
    const freightMode = dialog.getByRole('combobox', {name: '聚水潭运费处理方式'});
    assert.equal(await freightMode.isDisabled(), !editable);
    assert.equal(await freightMode.inputValue(), 'SEPARATE');
    assert.equal(await freight.isDisabled(), !editable);
    assert.equal(await quantity.isDisabled(), !editable);
    assert.equal(await price.isDisabled(), !editable);
    const approved=approvedScenarios.includes(scenario);
    const note = dialog.getByLabel(approved?'修改后备注':'备注', {exact: true});
    await note.fill('输入验证');
    assert.equal(await note.inputValue(), '输入验证');
    if (scenario === 'draft') {
      await quantity.fill('2'); await price.fill('42.8333');
      assert.equal(await quantity.inputValue(), '2'); assert.equal(await price.inputValue(), '42.8333');
      for (const invalid of ['-1', '0.005']) {
        await freight.fill(invalid);
        await dialog.getByRole('button', {name: '保存草稿', exact: true}).click();
        await dialog.getByRole('alert').filter({hasText:'运费须为非负金额'}).waitFor();
      }
      await freight.fill('12.35');
      for (const mode of ['SEPARATE','PRODUCT','ALLOCATED']){
        await freightMode.selectOption(mode);
        assert.equal(await freightMode.inputValue(),mode);
        await dialog.getByText('¥ 98.02', {exact:true}).waitFor();
      }
      for(const width of [390,1440]){
        await page.setViewportSize({width,height:1100});
        assert(await dialog.locator('.order-editor-amounts').evaluate(node=>node.scrollWidth<=node.clientWidth));
      }
      await checkWarehouseProducts(page, dialog, quantity, price);
      assert.equal(stored.orders[0].freightMode,'ALLOCATED');
      assert.deepEqual(stored.products, before.products);
    } else if (scenario === 'read-only') {
      assert.equal(await freight.inputValue(),'15.6');
      await freight.clear();
      await checkReadOnlyWarehouse(page, dialog);
      assert.deepEqual(stored.orders[0].items, before.orders[0].items);
      assert.deepEqual(stored.products, before.products);
    } else {
      assert.equal(requests.some(request => request.scenario === scenario && request.path === 'jst/warehouse-products'), false,
        'A locked order with an existing warehouse must not request a new product catalog');
    }
    if (approved) {
      assert.equal(await dialog.getByRole('button',{name:'保存备注和附件',exact:true}).count(),0);
      await dialog.getByLabel(/变更原因/).fill('核实补充信息');
      await dialog.getByRole('button',{name:'预览变更审批',exact:true}).click();
      await page.getByRole('dialog',{name:'确认变更审批'}).getByRole('button',{name:'确认提交飞书审批'}).click();
      await dialog.waitFor({state:'detached'});
      assert.deepEqual(stored,before,'等待审批时保留原单、客户与商品');
    } else if (['erp','credit-task'].includes(scenario)) {
      if(['erp','credit-task'].includes(scenario)){assert.match(await dialog.locator('.approval-lock-note').innerText(),/聚水潭推送任务，核心信息暂时锁定/);assert(await dialog.getByRole('button',{name:'重新发起飞书审批',exact:true}).isDisabled())}
      const saved = page.waitForResponse(response => new URL(response.url()).pathname === '/api/orders/fixture-order/editor-draft' && response.request().method() === 'POST');
      await dialog.getByRole('button', {name: '保存备注和附件', exact: true}).click();
      assert.equal((await saved).status(), 200);
      await page.waitForFunction(() => !document.querySelector('.dialog-layer.is-open'));
      assert.equal(stored.orders[0].note, '输入验证');
      assert.deepEqual({...stored.orders[0], note: before.orders[0].note, updated: before.orders[0].updated}, before.orders[0]);
      assert.deepEqual(stored.customers, before.customers); assert.deepEqual(stored.products, before.products);
    }
    reports.push({scenario, coreEditable: editable, noteEditable: true});
    await context.close();
  }
  assert.deepEqual(errors, []); assert.deepEqual(unexpected, []);
  const writes = requests.filter(request => request.method !== 'GET');
  assert.deepEqual(writes.map(request => request.scenario), [...editableScenarios,'approved','erp','credit-task','missing-customer','missing-product']);
  assert(writes.every(request=>request.path==='orders/fixture-order/'+(approvedScenarios.includes(request.scenario)?'notes-approval':'editor-draft')));
  assert.equal(requests.some(request=>request.path==='state'&&request.method==='POST'),false);
  console.log(JSON.stringify({passed: true, reports, syntheticAnnotationSaves: 2, syntheticNotesRequests: 3, syntheticDraftSaves: 2, externalWrites: 0}, null, 2));
} finally {
  await browser?.close(); await server.close();
}
