// Local, synthetic browser regression for workspace data loading.
// Build first: npm run build
// PLAYWRIGHT_MODULE=/path/to/playwright/index.mjs UI_BROWSER_EXECUTABLE=/path/to/chrome node tests/workspace-data-ui.mjs
// Optional: UI_OLD_BUNDLE=/path/to/production.js UI_OLD_CSS=/path/to/production.css (baseline only),
// UI_FIXTURE_STATE=/private/path/state.json UI_BENCH_ONLY=1 UI_NETWORK_PROFILE=4Mbps-80ms-CPU2
// UI_METRICS_OUTPUT=/private/path/report.json. Reports never include business record fields.
// UI_PAGINATION_CHECK=1 also runs pagination assertions against UI_OLD_BUNDLE to prove the regression fails.
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {readFile, writeFile} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';
import {resolve, extname} from 'node:path';
import {gzipSync} from 'node:zlib';
import {performance} from 'node:perf_hooks';
import {fixtureEditorContext,fixtureApplyEditorCommand} from './order-editor-fixture.mjs';

const {chromium} = await import(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const root = fileURLToPath(new URL('../', import.meta.url));
const old = Boolean(process.env.UI_OLD_BUNDLE);
const benchOnly = old || process.env.UI_BENCH_ONLY === '1';
const profile = process.env.UI_NETWORK_PROFILE || 'fast';
const delay = ms => new Promise(done => setTimeout(done, ms));
function syntheticState() {
  const customers = Array.from({length: 80}, (_, i) => ({id: 'c' + i,
    name: '测试客户' + i, entity: '测试公司', owner: '测试员', balance: 0,
    status: '达成合作', channel: '其他', contact: '测试联系人', phone: '13800000000'}));
  const products = Array.from({length: 40}, (_, i) => ({id: 'p' + i, name: '测试商品' + i,
    code: 'TEST-' + i, model: '测试型号', source: 'jushuitan', enabled: true, jstSku: 'TEST-' + i, price: '100.00'}));
  return {revision: 1, customers, products,
    orders: Array.from({length: 120}, (_, i) => ({id: 'o' + i, orderNumber: 'EM20261211' + String(i).padStart(5, '0'),
      type: '销售订单', status: '草稿', customerId: customers[i % customers.length].id,
      customer: customers[i % customers.length].name, owner: '测试员', total: '100.00', paid: '0.00',
      items: [{product: products[i % products.length].id, qty: 1, price: '100.00'}],
      note: '原备注', attachments: [], approvalDraft: {creditFulfillment: true},
      created: '2026-12-11 10:00:00', updated: '2026-12-11 10:00:00'}))};
}
const initial = process.env.UI_FIXTURE_STATE ? JSON.parse(await readFile(process.env.UI_FIXTURE_STATE, 'utf8')) : syntheticState();
let stored = structuredClone(initial), approvalGeneration = 0, account = 'a';
let editorBehavior='success',editorFormal=false,reservations=0,editorLookupFailure=0;const editorLedger=new Map();
const requests = [], unexpected = [], forbidden = [], browserErrors = [], reports = [];
let inFlight = 0, lastRequestAt = 0;
const html = old ? '<!doctype html><html><head><meta charset="utf-8"><script type="module" src="/fixture.js"></script><link rel="stylesheet" href="/fixture.css"></head><body><div id="root"></div></body></html>' : await readFile(resolve(root, 'dist/index.html'), 'utf8');
const oldJs = old ? await readFile(process.env.UI_OLD_BUNDLE) : null;
const oldCss = old && process.env.UI_OLD_CSS ? await readFile(process.env.UI_OLD_CSS) : Buffer.alloc(0);
const jsonZip = data => gzipSync(Buffer.from(JSON.stringify(data)));
const initialZip = jsonZip(initial);
const options = {owners: [], customers: []};
const dashboard = {summary: {orderAmount: '0', orderCount: 0, settledCount: 0, pendingCount: 0,
  settledAmount: '0', advanceReceived: '0', outstandingAmount: '0', advanceBalance: '0'},
  target: {amount: null, personCount: 0, scope: {mode: 'all'}, source: 'personnel'}, targetApplicable: true,
  daily: [], orders: [], advanceReceipts: [], options, generatedAt: '2026-12-11T07:00:00Z', warnings: []};
function orderPage(url) {
  const all = stored.orders.filter(o => !o.deletedAt && (url.searchParams.get('type') === 'all' || o.type === (url.searchParams.get('type') || '销售订单')));
  const size = Number(url.searchParams.get('pageSize') || 20);
  const page = Math.min(Number(url.searchParams.get('page') || 1), Math.max(1, Math.ceil(all.length / size)));
  const fields = ['id', 'orderNumber', 'type', 'source', 'status', 'customer', 'customerId', 'owner', 'total', 'paid', 'method', 'created', 'updated', 'note', 'attachments', 'taxDeclaration', 'legacySource', 'settlement'];
  return {displayOnly: true, revision: stored.revision, rows: all.slice((page - 1) * size, page * size).map(o => Object.fromEntries(fields.filter(f => Object.hasOwn(o, f)).map(f => [f, o[f]]))),
    total: all.length, page, pageSize: size, summary: {orderCount: all.length, pendingCount: 0, total: '100.00'},
    options: {customers: [], owners: [], statuses: ['草稿', '已批准']}, shipments: {}};
}
function itemPage() {
  return {rows: stored.orders.slice(0, 20).map((o, i) => ({id: 'item-' + i, orderId: o.id, orderNumber: o.orderNumber,
    customer: o.customer, owner: o.owner, status: o.status, product: '测试商品', qty: 1, price: '100.00', amount: '100.00'})),
    total: 20, page: 1, pageSize: 20, summary: {quantity: 20, amount: '2000.00', cost: null, profit: null}, options, warnings: []};
}
const server = createServer(async (req, res) => {
  try {
    const url = new URL(req.url, 'http://127.0.0.1');
    const respond = (status, data, type = 'application/json') => {
      const bytes = Buffer.isBuffer(data) ? gzipSync(data) : jsonZip(data);
      res.writeHead(status, {'Content-Type': type, 'Content-Encoding': 'gzip', 'Cache-Control': 'no-store', 'Content-Length': bytes.length});
      res.end(bytes);
    };
    if (url.pathname.startsWith('/api/')) {
      const path = url.pathname.slice(5);
      const record = {path, method: req.method, conditional: url.searchParams.has('knownRevision'), revision: url.searchParams.get('knownRevision'),
        ...(path === 'orders/list' ? {page: Number(url.searchParams.get('page') || 1), pageSize: Number(url.searchParams.get('pageSize') || 20)} : {})};
      requests.push(record); inFlight++; lastRequestAt = performance.now();
      res.on('close', () => {inFlight--; lastRequestAt = performance.now();});
      // Every route is served locally. Even the conflict POST never changes stored data.
      if (req.method !== 'GET') {
        if (path === 'state' && req.method === 'POST' && !benchOnly) {
          const chunks = []; for await (const chunk of req) chunks.push(chunk);
          record.submittedRevision = JSON.parse(Buffer.concat(chunks).toString()).revision;
          return respond(409, {error: '数据已更新，请重新打开表单'});
        }
        if (path === 'orders/number-reservations') {
          const chunks=[];for await(const chunk of req)chunks.push(chunk);reservations++;
          return respond(200,{orderNumber:'N261214'+String(9000+reservations)});
        }
        const editor=/^orders\/([^/]+)\/editor-(draft|submit)$/.exec(path);
        if(editor){
          const chunks=[];for await(const chunk of req)chunks.push(chunk);const bytes=Buffer.concat(chunks);record.bodyBytes=bytes.length;record.body=JSON.parse(bytes.toString());
          const body=record.body;assert.equal(body.order.id,decodeURIComponent(editor[1]));
          assert.deepEqual(Object.keys(body).filter(key=>['data','state','orders','customers','products'].includes(key)),[]);
          const ledgerKey=account+':'+body.requestId;
          if(editorLedger.has(ledgerKey))return respond(200,editorLedger.get(ledgerKey));
          if(editorBehavior==='unknown-missing')return respond(503,{error:'合成请求结果暂未确认'});
          if(body.baseOrderEtag!==null&&!stored.orders.some(order=>order.id===body.order.id))return respond(404,{error:'订单不存在'});
          try{const applied=fixtureApplyEditorCommand(stored,body,editor[2]);stored=applied.state;editorLedger.set(ledgerKey,applied.result);
            if(editorBehavior==='unknown-committed')return respond(503,{error:'合成响应丢失'});
            return respond(200,applied.result);
          }catch(error){return respond(error.status||500,{error:error.message})}
        }
        if (path === 'logout') return respond(200, {ok: true});
        forbidden.push({path, method: req.method}); return respond(405, {error: 'Fixture forbids writes'});
      }
      await delay(path === 'state' ? 100 : 10);
      if (path === 'state') return respond(200, url.searchParams.get('knownRevision') === String(stored.revision) ? {unchanged: true, revision: stored.revision} : stored);
      if(path==='orders/recent-recipient' && req.method==='GET') return respond(200, {recipient:null});
      if(path==='orders/editor-context'){
        try{return respond(200,fixtureEditorContext(stored,{orderId:url.searchParams.get('orderId')||undefined}))}
        catch(error){return respond(error.status||500,{error:error.message})}
      }
      if(/^orders\/[^/]+\/editor-requests\//.test(path)){if(editorLookupFailure)return respond(editorLookupFailure,{error:'合成恢复查询暂时失败'});const id=decodeURIComponent(path.split('/').at(-1));const result=editorLedger.get(account+':'+id);return respond(200,result?{found:true,...result}:{found:false})}
      if (path === 'orders/list') return respond(200, orderPage(url));
      if (path === 'legacy/history/prepayments') return respond(200, []);
      if (path === 'sales/items') return respond(200, itemPage());
      if (path === 'dashboard/sales') return respond(200, dashboard);
      if (path === 'me') return respond(200, {name: 'fixture-' + account, displayName: '测试员', role: '管理员',
        permissions: ['business.read', 'business.write', 'payment.write', 'order.approve', 'dashboard.read', 'system.manage']});
      if (path === 'feishu/approvals') return respond(200, stored.orders.slice(1, 16).map((o, i) => ({orderId: o.id,
        status: 'APPROVED', instanceCode: 'fixture-' + approvalGeneration + '-' + i, canCancel: false, canDelete: false})));
      if (path === 'status') return respond(200, {setup: true, loginRequired: true, testMode: true});
      if(path==='system/payment-methods')return respond(200,editorFormal?[{id:'bank',name:'银行转账',status:'启用'}]:[]);
      if (path === 'jst/config') return respond(200, {configured: false, environment: 'sandbox'});
      if(path==='jst/warehouse-products')return respond(200,{warehouseId:url.searchParams.get('warehouseId'),items:stored.products.map(product=>({skuId:product.jstSku,qty:10}))});
      if (path === 'jst/credit-shipping-options') return respond(200, {enabled: editorFormal, mode: 'CREDIT',accountingMode:'ON_ACCOUNT_TENDER', shops: [{id:1,name:'测试店铺'}], warehouses: [{id:123,name:'测试仓库'}]});
      if (path === 'feishu/approvals/config') return respond(200, {enabled: editorFormal, required: true, canSubmit: editorFormal, salesEnabled: editorFormal,salesRecipientRequired:true,salesDiscountRequired:false});
      if (path === 'feishu/receipt-approvals/config') return respond(200, {enabled: false, required: false});
      if (['auth/feishu/config', 'tax-transfers/config'].includes(path)) return respond(200, {enabled: false});
      if (['system/member-names', 'system/payment-methods', 'feishu/receipt-approvals', 'tax-transfers', 'jst/shipments', 'jst/warehouses', 'jst/logistics-companies'].includes(path)) return respond(200, []);
      if (path.endsWith('/revisions')) return respond(200, {canReopen: false, reason: '', activeRevision: null, rows: []});
      if (path.endsWith('/history')) return respond(200, {entries: []});
      if (path.endsWith('/flow')) return respond(200, {nodes: [], timeline: []});
      if (path.startsWith('assets/')) {res.writeHead(204); return res.end();}
      unexpected.push({path, method: req.method}); return respond(404, {});
    }
    if (url.pathname === '/') return respond(200, Buffer.from(html), 'text/html');
    if (url.pathname === '/fixture.js') return respond(200, oldJs, 'text/javascript');
    if (url.pathname === '/fixture.css') return respond(200, oldCss, 'text/css');
    const file = resolve(root, 'dist', '.' + url.pathname);
    if (!file.startsWith(resolve(root, 'dist') + '/')) {res.writeHead(403); return res.end();}
    return respond(200, await readFile(file), extname(file) === '.css' ? 'text/css' : 'text/javascript');
  } catch {res.writeHead(500); res.end('{}');}
});
await new Promise(done => server.listen(0, '127.0.0.1', done));
const origin = 'http://127.0.0.1:' + server.address().port;
let browser;
try {
  browser = await chromium.launch({headless: true, ...(process.env.UI_BROWSER_EXECUTABLE ? {executablePath: process.env.UI_BROWSER_EXECUTABLE} : {})});
  async function newPage(hash = 'sales-orders') {
    const context = await browser.newContext({viewport: {width: 1440, height: 1100}, serviceWorkers: 'block'});
    await context.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort());
    await context.addInitScript(() => {
      sessionStorage.setItem('crm-token', 'synthetic-workspace-fixture'); window.__longTasks = []; window.__blockedSeen = false;
      new PerformanceObserver(list => window.__longTasks.push(...list.getEntries().map(e => e.duration))).observe({type: 'longtask', buffered: true});
      new MutationObserver(() => {if ([...document.querySelectorAll('.empty[role="status"]')].some(e => e.textContent.includes('正在加载数据'))) window.__blockedSeen = true;}).observe(document, {childList: true, subtree: true});
    });
    const page = await context.newPage(); page.setDefaultTimeout(30_000);
    page.on('pageerror',error=>{browserErrors.push(error.message);console.error('Browser error:',error.message)});
    if (profile !== 'fast') {
      const cdp = await context.newCDPSession(page); await cdp.send('Network.enable');
      await cdp.send('Network.emulateNetworkConditions', {offline: false, latency: 80, downloadThroughput: 500000, uploadThroughput: 1000000});
      await cdp.send('Emulation.setCPUThrottlingRate', {rate: 2});
    }
    return {page, context, url: origin + '/#' + hash};
  }
  async function settled(page) {
    const deadline = performance.now() + 30_000;
    while (inFlight || performance.now() - lastRequestAt < 160) {
      assert(performance.now() < deadline, 'fixture requests failed to settle'); await delay(30);
    }
    await page.evaluate(() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done))));
  }
  async function checkPaymentVisibility(page) {
    const widths = [320, 390, 768, 1024, 1100, 1200, 1280, 1366, 1440, 1600];
    for (const width of widths) {
      await page.setViewportSize({width, height: 800});
      await settled(page);
      const layout = await page.locator('.sales-orders-table').evaluate(table => {
        const header = table.tHead.rows[0], row = table.tBodies[0].rows[0];
        const visible = el => el.getClientRects().length > 0;
        const labels = [...header.cells].filter(visible).map(cell => cell.innerText);
        const badges = [...table.tBodies[0].rows].slice(0, 3).flatMap(r =>
          [...r.querySelectorAll('td:first-child .badge, td:nth-child(7) .badge')].filter(visible));
        const clear = el => {
          const rect = el.getBoundingClientRect();
          return rect.left >= table.parentElement.getBoundingClientRect().left &&
            rect.right <= row.lastElementChild.getBoundingClientRect().left &&
            el.scrollWidth <= el.clientWidth + 1;
        };
        return {labels, badges: badges.map(b => b.innerText), clear: badges.every(clear),
          namesVisible: header.cells[2].getBoundingClientRect().right <= Math.min(
            table.parentElement.getBoundingClientRect().right, row.lastElementChild.getBoundingClientRect().left) + 1,
          totalClear: clear(row.cells[7]), scroll: table.parentElement.scrollLeft};
      });
      const message = JSON.stringify({width, layout});
      assert.equal(layout.scroll, 0, message);
      assert.deepEqual(layout.badges, ['未回款', '部分回款', '已回款'], message);
      assert(layout.clear && layout.labels.some(label => label.includes('回款状态')), message);
      assert.deepEqual(layout.labels.slice(1, 3), ['签单人', '提交人'], message);
      assert(layout.namesVisible, message);
      if (width >= 1024) assert.deepEqual(layout.labels.slice(6, 8), ['回款状态', '订单总额'], message);
      if (width >= 1024) assert(layout.totalClear, message);
    }
    reports.push({step: 'payment-visibility', widths});
  }
  async function checkOrderRefresh(page, width) {
    await page.setViewportSize({width, height: 1100});
    await settled(page);
    const table = page.locator('.sales-orders-table');
    const positions = () => table.evaluate(node => [node.tHead.rows[0], node.tBodies[0].rows[0]].map(row => {
      const {x, y} = row.getBoundingClientRect();
      return {x, y};
    }));
    const before = await positions();
    const numbers = table.locator('tbody .order-id-link');
    const layout = await table.locator('tbody tr').first().evaluate(row => {
      const number = row.querySelector('.order-id-link').getBoundingClientRect();
      const text = document.createRange();
      text.selectNodeContents(row.querySelector('.order-created-at'));
      const time = text.getBoundingClientRect();
      return {below: time.top >= number.bottom, aligned: time.left === number.left,
        clear: time.right < row.lastElementChild.getBoundingClientRect().left, height: row.getBoundingClientRect().height};
    });
    assert(layout.below && layout.aligned && layout.clear && layout.height <= 62, JSON.stringify({width, layout}));
    const previous = await numbers.allTextContents();
    assert(previous.length > 0);
    const updated = 'EM20261211' + String(width).padStart(5, '0');
    stored.orders[0].orderNumber = updated;
    const status = page.getByRole('status').filter({hasText: '正在更新订单…'});
    const progress = page.locator('.order-list-progress');
    const scroll = page.locator('.table-scroll').filter({has: table});
    // Keep the request in flight past the indicator delay without relying on network timing.
    let release;
    const gate = new Promise(done => {release = done;});
    await page.route(origin + '/api/orders/list*', async route => {await gate; await route.continue();}, {times: 1});
    try {
      await page.evaluate(() => window.dispatchEvent(new Event('focus')));
      await scroll.and(page.locator('[aria-busy="true"]')).waitFor();
      await status.waitFor({state: 'attached'});
      await progress.waitFor();
      await page.waitForFunction(() => {
        const bar = document.querySelector('.order-list-progress');
        return bar && Number(getComputedStyle(bar).opacity) > 0;
      });
      assert.deepEqual(await numbers.allTextContents(), previous, 'refresh must retain previous order rows');
      assert.deepEqual(await positions(), before, 'refresh must not move the table header or first row');
    } finally {release();}
    await table.getByRole('button', {name: '查看订单 ' + updated, exact: true}).waitFor();
    await settled(page);
    assert.equal(await scroll.getAttribute('aria-busy'), 'false');
    assert.equal(await status.count(), 0);
    assert.equal(await progress.isVisible(), false);
    assert.deepEqual(await positions(), before, 'completion must not move the table header or first row');
    reports.push({step: 'order-refresh', width, retainedRows: true, stablePositions: true, clearedStatus: true});
  }
  async function step(page, name, action, ready) {
    if (page.url() !== 'about:blank') await page.evaluate(() => {performance.clearResourceTimings(); window.__longTasks = []; window.__blockedSeen = false;});
    const first = requests.length, start = performance.now();
    await action(); await ready(); const readyMs = Math.round(performance.now() - start);
    await settled(page);
    const calls = requests.slice(first), states = calls.filter(x => x.path === 'state' && x.method === 'GET');
    const metrics = await page.evaluate(() => {const resources = performance.getEntriesByType('resource'); return {
      stateEncodedBytes: resources.filter(e => e.name.includes('/api/state')).reduce((s, e) => s + e.encodedBodySize, 0),
      apiEncodedBytes: resources.filter(e => e.name.includes('/api/')).reduce((s, e) => s + e.encodedBodySize, 0),
      longTaskCount: window.__longTasks.length, longTaskMs: Math.round(window.__longTasks.reduce((a, b) => a + b, 0)),
      blockedSeen: window.__blockedSeen};});
    const report = {step: name, readyMs, settledMs: Math.round(performance.now() - start),
      fullStateRequests: states.filter(x => !x.conditional).length, conditionalStateRequests: states.filter(x => x.conditional).length,
      listRequests: calls.filter(x => x.path === 'orders/list').length, itemRequests: calls.filter(x => x.path === 'sales/items').length, ...metrics};
    reports.push(report); return report;
  }
  async function checkOrderPagination() {
    stored = syntheticState(); account = 'a'; approvalGeneration = 0;
    const fixture = await newPage(), p = fixture.page;
    const pageSize = () => p.getByRole('combobox', {name: '分页每页条数', exact: true});
    const pagination = () => p.getByRole('group', {name: '分页', exact: true});
    const tableRows = () => p.locator('.sales-orders-table tbody tr');
    const checks = [];
    async function checkPage(name, action, size, page, count, {requestPage = page, reset = false} = {}) {
      const first = requests.length;
      const [response] = await Promise.all([
        p.waitForResponse(response => {
          const url = new URL(response.url());
          return url.pathname === '/api/orders/list' && url.searchParams.get('pageSize') === String(size)
            && url.searchParams.get('page') === String(requestPage);
        }), action()
      ]);
      const result = await response.json();
      await settled(p);
      assert.equal(result.pageSize, size, name + ': API must honor the requested page size');
      assert.equal(result.page, page, name + ': API must clamp the requested page');
      assert.equal(result.rows.length, count, name + ': response row count');
      assert.equal(await pageSize().inputValue(), String(size), name + ': selected page size');
      assert.equal(await tableRows().count(), count, name + ': rendered row count');
      const calls = requests.slice(first).filter(request => request.path === 'orders/list');
      assert(calls.length > 0, name + ': order list request required');
      assert(calls.every(request => request.pageSize === size), name + ': no transient default page size request');
      if (reset) assert(calls.every(request => request.page === 1), name + ': page size change must reset the page synchronously');
      if (count) assert.equal((await p.locator('.sales-orders-table .order-id-link').first().innerText()).trim(),
        stored.orders[(page - 1) * size].orderNumber, name + ': correct page offset');
      const pages = Math.max(1, Math.ceil(result.total / size));
      assert((await pagination().innerText()).includes('第 ' + page + ' / ' + pages + ' 页'), name + ': displayed page bounds');
      assert.equal(await pagination().getByRole('button', {name: '上一页', exact: true}).isDisabled(), page === 1);
      assert.equal(await pagination().getByRole('button', {name: '下一页', exact: true}).isDisabled(), page === pages);
      checks.push({name, size, page, requestedPage: requestPage, rows: count});
    }
    try {
      await checkPage('default-15', () => p.goto(fixture.url), 15, 1, 15);
      assert.deepEqual(await pageSize().locator('option').evaluateAll(options => options.map(option => option.value)), ['15', '20', '50', '100']);
      await checkPage('next-15', () => pagination().getByRole('button', {name: '下一页', exact: true}).click(), 15, 2, 15);
      await checkPage('select-20', () => pageSize().selectOption('20'), 20, 1, 20, {reset: true});
      await checkPage('reload-explicit-20', () => p.reload(), 20, 1, 20);
      await checkPage('select-50', () => pageSize().selectOption('50'), 50, 1, 50, {reset: true});
      await checkPage('next-50', () => pagination().getByRole('button', {name: '下一页', exact: true}).click(), 50, 2, 50);
      await checkPage('select-100-from-page-2', () => pageSize().selectOption('100'), 100, 1, 100, {reset: true});
      await checkPage('next-100', () => pagination().getByRole('button', {name: '下一页', exact: true}).click(), 100, 2, 20);
      await checkPage('previous-100', () => pagination().getByRole('button', {name: '上一页', exact: true}).click(), 100, 1, 100);
      await p.getByRole('button', {name: '客户管理', exact: true}).click();
      await p.locator('.customer-table tbody tr').first().waitFor(); await settled(p);
      assert.deepEqual(await pageSize().locator('option').evaluateAll(options => options.map(option => option.value)), ['5', '10', '20', '50']);
      assert.equal(await pageSize().inputValue(), '50'); assert.equal(await p.locator('.customer-table tbody tr').count(), 50);
      await pageSize().selectOption('10'); await settled(p);
      await pagination().getByRole('button', {name: '下一页', exact: true}).click(); await settled(p);
      assert.equal(await pageSize().inputValue(), '10'); assert.equal(await p.locator('.customer-table tbody tr').count(), 10);
      await checkPage('return-from-customers', () => p.getByRole('button', {name: '订单管理', exact: true}).click(), 100, 1, 100);
      await p.getByRole('button', {name: '经营看板', exact: true}).click(); await p.locator('.dashboard-canvas').waitFor(); await settled(p);
      await checkPage('return-from-dashboard', () => p.getByRole('button', {name: '订单管理', exact: true}).click(), 100, 1, 100);
      await p.getByRole('tab', {name: '产品明细', exact: true}).click(); await p.locator('.sales-items-table tbody tr').first().waitFor(); await settled(p);
      await checkPage('return-from-items', () => p.getByRole('tab', {name: '订单列表', exact: true}).click(), 100, 1, 100);
      await checkPage('reload-same-account', () => p.reload(), 100, 1, 100);
      await checkPage('refresh-same-account', () => p.evaluate(() => window.dispatchEvent(new Event('focus'))), 100, 1, 100);
      async function switchAccount(next, size) {
        await p.getByRole('button', {name: '退出登录', exact: true}).click();
        await p.getByRole('heading', {name: '登录工作台', exact: true}).waitFor();
        account = next;
        await checkPage('account-' + next + '-restore-' + size, () => p.reload(), size, 1, size);
      }
      await switchAccount('b', 15);
      await checkPage('account-b-select-50', () => pageSize().selectOption('50'), 50, 1, 50, {reset: true});
      await switchAccount('a', 100);
      await switchAccount('b', 50);
      await checkPage('clamp-select-50', () => pagination().getByRole('button', {name: '下一页', exact: true}).click(), 50, 2, 50);
      await checkPage('clamp-page-3', () => pagination().getByRole('button', {name: '下一页', exact: true}).click(), 50, 3, 20);
      stored = {...stored, revision: stored.revision + 1, orders: stored.orders.slice(0, 31)};
      await checkPage('clamp-after-total-shrinks', () => p.evaluate(() => window.dispatchEvent(new Event('focus'))), 50, 1, 31, {requestPage: 3});
      stored = {...stored, revision: stored.revision + 1, orders: []};
      await checkPage('clamp-empty', () => p.evaluate(() => window.dispatchEvent(new Event('focus'))), 50, 1, 0, {requestPage: 3});
    } finally {await fixture.context.close(); stored = syntheticState(); account = 'a'; approvalGeneration = 0;}
    for (const invalid of ['20', '5', '200', 'not-a-number', 'storage-unavailable']) {
      const invalidFixture = await newPage();
      await invalidFixture.context.addInitScript(value => {
        const key = 'crm-order-page-size:fixture-a';
        if (value !== 'storage-unavailable') {localStorage.setItem(key, value); return;}
        const get = Storage.prototype.getItem, set = Storage.prototype.setItem;
        Storage.prototype.getItem = function(name) {if (name === key) throw Error('Synthetic storage unavailable'); return get.call(this, name);};
        Storage.prototype.setItem = function(name, next) {if (name === key) throw Error('Synthetic storage unavailable'); return set.call(this, name, next);};
      }, invalid);
      try {
        const first = requests.length;
        await invalidFixture.page.goto(invalidFixture.url); await invalidFixture.page.locator('.sales-orders-table tbody tr').first().waitFor();
        await settled(invalidFixture.page);
        assert.equal(await invalidFixture.page.getByRole('combobox', {name: '分页每页条数', exact: true}).inputValue(), '15', invalid + ': default selection');
        assert.equal(await invalidFixture.page.locator('.sales-orders-table tbody tr').count(), 15, invalid + ': default rows');
        assert(requests.slice(first).filter(request => request.path === 'orders/list').every(request => request.pageSize === 15), invalid + ': default API page size');
        checks.push({name: invalid === '20' ? 'legacy-default-20' : 'invalid-stored-' + invalid, size: 15, page: 1, rows: 15});
      } finally {await invalidFixture.context.close();}
    }
    reports.push({step: 'order-page-size', checks, customerPaginationUnchanged: true, persistedAcrossModulesAndReload: true,
      accountIsolation: true, invalidStorageFallback: true, backendPageClamp: true});
  }
  async function checkListLayout() {
    const {page, context, url} = await newPage();
    const main = page.locator('.main');
    const next = main.getByRole('button', {name: '下一页', exact: true});
    const firstNumber = main.locator('.order-id-link').first();
    // Test hit targets before clicking. Playwright would otherwise scroll to offscreen controls.
    async function checkVisible() {
      const result = await main.evaluate(area => {
        const pager = area.querySelector('.panel > .pagination');
        const bounds = pager.getBoundingClientRect();
        const top = area.getBoundingClientRect().top;
        const reachable = [...pager.querySelectorAll('select, button')].every(el => {
          const rect = el.getBoundingClientRect();
          return el.contains(document.elementFromPoint(rect.x + rect.width / 2, rect.y + rect.height / 2));
        });
        const visibleRows = [...area.querySelectorAll('tbody tr')].filter(row => {
          const rect = row.getBoundingClientRect();
          return rect.top >= top && rect.bottom <= bounds.top;
        }).length;
        return {reachable, visibleRows, inside: bounds.top >= top && bounds.bottom <= innerHeight,
          overflow: area.scrollWidth - area.clientWidth};
      });
      assert(result.reachable && result.inside && result.overflow <= 1, JSON.stringify(result));
      return result.visibleRows;
    }
    try {
      for (const [width, height] of [[1366, 768], [390, 844]]) {
        await page.setViewportSize({width, height});
        await page.goto(url); await firstNumber.waitFor(); await settled(page);
        const initialRows = await checkVisible();
        assert(initialRows >= 6, 'leave room for order rows above the pager');
        await next.click();
        await page.getByRole('button', {name: '查看订单 ' + stored.orders[15].orderNumber, exact: true}).waitFor();
        assert.equal(await main.evaluate(area => area.scrollTop), 0);
        const scroll = main.locator('.table-scroll');
        await scroll.evaluate(el => {el.scrollLeft = 120;});
        await main.evaluate(el => {el.scrollTop = el.scrollHeight;});
        await checkVisible();
        await next.click();
        await page.getByRole('button', {name: '查看订单 ' + stored.orders[30].orderNumber, exact: true}).waitFor();
        // Scrolling rounds to physical pixels, whereas the header position can be fractional.
        assert(await scroll.evaluate(el => Math.abs(el.getBoundingClientRect().top - el.closest('.main').getBoundingClientRect().top) <= 1));
        assert.equal(await scroll.evaluate(el => el.scrollLeft), 120, 'paging preserves the visible columns');
        await checkVisible();
        const toggle = main.getByRole('button', {name: '筛选', exact: true});
        await toggle.click();
        await main.locator('.order-filter-panel select').selectOption('草稿');
        await toggle.click();
        const clear = main.getByRole('button', {name: '清除审批状态筛选', exact: true});
        await clear.click();
        assert.equal(await clear.count(), 0);
        await checkVisible();
        reports.push({step: 'list-layout', width, height, initialRows});
        await page.goto(origin + '/#customers');
        await main.locator('.customer-table tbody tr').first().waitFor(); await settled(page);
        await checkVisible();
        await next.click();
        assert.equal(await main.locator('.customer-table tbody tr').count(), 30);
        await checkVisible();
      }
    } finally {await context.close();}
  }
  async function checkApprovalPagination() {
    stored = syntheticState(); approvalGeneration = 0;
    const fixture = await newPage(), p = fixture.page;
    const gate = Promise.withResolvers(), started = Promise.withResolvers();
    try {
      await p.goto(fixture.url);
      await p.locator('.sales-orders-table tbody tr').first().waitFor();
      await settled(p);
      await p.route(origin + '/api/orders/list*', async route => {
        started.resolve(); await gate.promise; await route.continue();
      }, {times: 1});
      approvalGeneration++;
      const approvals = p.waitForResponse(r => new URL(r.url()).pathname === '/api/feishu/approvals');
      const original = p.waitForResponse(r => {
        const url = new URL(r.url());
        return url.pathname === '/api/orders/list' && url.searchParams.get('page') === '1';
      });
      await p.evaluate(() => window.dispatchEvent(new Event('focus')));
      await Promise.all([started.promise, approvals]);
      // The approval response has completed, but its page-one confirmation is still pending.
      await p.evaluate(() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done))));
      const nextPage = p.waitForResponse(r => {
        const url = new URL(r.url());
        return url.pathname === '/api/orders/list' && url.searchParams.get('page') === '2';
      });
      await p.getByRole('button', {name: '下一页', exact: true}).click();
      assert.equal((await nextPage).status(), 200);
      await p.getByRole('button', {name: '查看订单 ' + stored.orders[15].orderNumber, exact: true}).waitFor();
      gate.resolve(); await original; await settled(p);
      assert.equal(await p.getByText(/飞书审批状态读取失败/).count(), 0);
      assert.equal(await p.getByRole('button', {name: '查看订单 ' + stored.orders[15].orderNumber, exact: true}).count(), 1);
      reports.push({step: 'approval-pagination-race', latestPageVisible: true, falseApprovalErrorAbsent: true});
    } finally {
      gate.resolve(); await fixture.context.close(); stored = syntheticState(); approvalGeneration = 0;
    }
  }
  async function checkCompactEditor() {
    stored=syntheticState(); account='a'; editorFormal=true; editorBehavior='success'; editorLedger.clear();
    const fixture=await newPage(),p=fixture.page;
    const dialog=p.getByRole('dialog',{name:'订单与收款表单',exact:true});
    const results=[];
    async function restart(){stored=syntheticState();editorLedger.clear();editorBehavior='success';await p.goto(fixture.url);await p.reload();await p.locator('.order-id-link').first().waitFor();await settled(p)}
    async function select(label,text){await dialog.getByRole('button',{name:new RegExp('^'+label+'，')}).click();await p.getByRole('listbox',{name:label,exact:true}).getByRole('option').filter({hasText:text}).first().click()}
    async function newForm(formal=false){
      await p.getByRole('button',{name:'新建销售订单',exact:true}).click();await dialog.waitFor();
      await select('客户名称','测试客户0');
      if(formal){await select('聚水潭店铺','测试店铺');await select('发货仓库','测试仓库')}
      await dialog.getByRole('button',{name:'添加产品明细',exact:true}).click();
      const picker=p.getByRole('dialog',{name:'添加商品',exact:true});
      await picker.getByRole('checkbox',{name:'选择商品 测试商品0',exact:true}).check();await picker.getByRole('button',{name:'添加所选商品',exact:true}).click();
      await dialog.getByRole('spinbutton',{name:'数量',exact:true}).fill('2.333333');await dialog.getByRole('spinbutton',{name:'销售价',exact:true}).fill('0.002612');
      await dialog.getByLabel('备注',{exact:true}).fill('compact mine');
      if(formal){
        await dialog.getByRole('spinbutton',{name:'运费',exact:true}).fill('15.28');
        for(const [label,value]of [['省份','广东省'],['城市','深圳市'],['区 / 县','南山区']]){
          const trigger=dialog.getByRole('button',{name:new RegExp('^'+label+'，')});
          await trigger.evaluate(el=>el.scrollIntoView({behavior:'instant',block:'center'}));
          await settled(p);
          await trigger.click();
          const search=p.getByRole('combobox',{name:'搜索或填写'+label,exact:true});
          await search.fill(value);
          await search.press('Enter');
          await search.waitFor({state:'hidden'});
          await trigger.filter({hasText:value}).waitFor();
          await settled(p);
        }
        await dialog.getByRole('textbox',{name:'详细地址',exact:true}).fill('合成地址1号');
      }
      await settled(p);
    }
    async function editFirst(){
      await p.locator('.order-menu-trigger').first().click();await p.getByRole('group',{name:'订单操作',exact:true}).getByRole('button',{name:'编辑',exact:true}).click();await dialog.waitFor();await settled(p);
    }
    async function clickSave(status=200,label='保存草稿'){
      const [response]=await Promise.all([p.waitForResponse(r=>/\/editor-(draft|submit)$/.test(new URL(r.url()).pathname)&&r.request().method()==='POST'),dialog.getByRole('button',{name:label,exact:true}).click()]);
      assert.equal(response.status(),status);await settled(p);return response;
    }
    function noFullSince(first,name){const calls=requests.slice(first);assert.equal(calls.some(r=>r.path==='state'||r.path==='jst/shipments'),false,name+': compact must never fetch/save complete state or all shipments');const writes=calls.filter(r=>/^orders\/.*\/editor-(draft|submit)$/.test(r.path));assert(writes.every(r=>r.bodyBytes<10_000),name+': one-order byte budget');results.push({name,stateRequests:0,orderWrites:writes.length,maxBodyBytes:Math.max(0,...writes.map(r=>r.bodyBytes))})}
    try{
      await restart();let first=requests.length;
      await newForm(true);stored={...stored,revision:stored.revision+1,orders:stored.orders.map((row,i)=>i===1?{...row,note:'unrelated remote'}:row)};
      await clickSave(200,'提交订单');await dialog.waitFor({state:'hidden'});
      const formal=requests.slice(first).find(r=>r.path.endsWith('/editor-submit'));assert(formal.body.approval);assert.equal(formal.body.order.items[0].price,'0.002612');assert.equal(formal.body.order.items[0].qty,'2.333333');
      assert.equal(formal.body.order.freight,15.28);assert.equal(formal.body.order.total,15.29);
      noFullSince(first,'formal-unrelated-update');
      await restart();first=requests.length;await newForm();
      const freight=dialog.getByRole('spinbutton',{name:'运费',exact:true});
      await freight.fill('12.35');
      await dialog.getByText('¥ 12.36',{exact:true}).waitFor();
      await clickSave();await dialog.waitFor({state:'hidden'});
      assert.equal(stored.orders[0].freight,12.35);
      assert.equal(stored.orders[0].total,12.36);
      await editFirst();
      assert.equal(await freight.inputValue(),'12.35');
      await freight.clear();
      await clickSave();await dialog.waitFor({state:'hidden'});
      assert.equal(stored.orders[0].freight,0);
      assert.equal(stored.orders[0].total,0.01);
      noFullSince(first,'new-draft-freight-reopen-clear');

      await restart();first=requests.length;await newForm();
      await dialog.getByRole('button',{name:'添加产品明细',exact:true}).click();
      const picker=p.getByRole('dialog',{name:'添加商品',exact:true});
      const product=i=>picker.getByRole('checkbox',{name:'选择商品 测试商品'+i,exact:true});
      await product(4).check();
      await product(2).check();
      await product(0).check(); // Already in the order with a custom quantity and price.
      await picker.getByRole('button',{name:'下一页'}).click();
      await product(8).check();
      await picker.getByRole('textbox',{name:'搜索商品'}).fill('测试商品2');
      await product(2).uncheck();
      await product(2).check();
      await picker.getByRole('button',{name:'添加所选商品'}).click();
      await picker.waitFor({state:'detached'});
      const order=[0,4,8,2];
      const names=()=>dialog.getByRole('button',{name:/^选择产品（第/}).allInnerTexts();
      assert.deepEqual(await names(),order.map(i=>'测试商品'+i));
      const quantities=dialog.getByRole('spinbutton',{name:'数量',exact:true});
      for(let i=1;i<order.length;i++)await quantities.nth(i).fill(String(i));
      await clickSave();await dialog.waitFor({state:'hidden'});
      assert.deepEqual(stored.orders[0].items.map(item=>item.product),order.map(i=>'p'+i));
      assert.equal(stored.orders[0].items[0].qty,'2.333333');
      assert.equal(stored.orders[0].items[0].price,'0.002612');
      await editFirst();
      assert.deepEqual(await names(),order.map(i=>'测试商品'+i));
      noFullSince(first,'product-selection-order');

      await restart();first=requests.length;await editFirst();await dialog.getByLabel('备注',{exact:true}).fill('local kept');await dialog.getByRole('spinbutton',{name:'数量',exact:true}).fill('2');
      stored={...stored,revision:stored.revision+1,orders:stored.orders.map((row,i)=>i?row:{...row,owner:'远端签单人',paid:5})};
      await clickSave(409);assert.equal(await dialog.getByLabel('备注',{exact:true}).inputValue(),'local kept');assert(await dialog.getByRole('button',{name:'提交订单',exact:true}).isDisabled());
      const review=dialog.getByRole('region',{name:'订单更新核对'});
      await review.getByRole('button',{name:'刷新并核对',exact:true}).click();await review.getByRole('button',{name:'应用核对结果',exact:true}).click();
      assert.equal(await dialog.getByLabel('备注',{exact:true}).inputValue(),'local kept');assert.equal(await dialog.getByRole('spinbutton',{name:'数量',exact:true}).inputValue(),'2');
      assert((await dialog.getByRole('button',{name:/^签单人，/}).innerText()).includes('远端签单人'));
      await clickSave();await dialog.waitFor({state:'hidden'});assert.equal(stored.orders[0].paid,5);assert.equal(stored.orders[0].note,'local kept');noFullSince(first,'nonoverlap-review');
      await restart();first=requests.length;await editFirst();await dialog.getByLabel('备注',{exact:true}).fill('mine note');await dialog.getByRole('spinbutton',{name:'数量',exact:true}).fill('2');
      stored={...stored,revision:stored.revision+1,orders:stored.orders.map((row,i)=>i?row:{...row,note:'latest note',items:[{...row.items[0],qty:3}]})};
      await clickSave(409);await review.getByRole('button',{name:'刷新并核对',exact:true}).click();
      const apply=review.getByRole('button',{name:'应用核对结果',exact:true});assert(await apply.isDisabled());
      await review.getByRole('group',{name:'备注被双方修改，请选择',exact:true}).getByRole('radio',{name:/^保留我填写/}).check();
      await review.getByRole('group',{name:'产品明细被双方修改，请选择',exact:true}).getByRole('radio',{name:/^采用最新/}).check();await apply.click();
      assert.equal(await dialog.getByLabel('备注',{exact:true}).inputValue(),'mine note');assert.equal(await dialog.getByRole('spinbutton',{name:'数量',exact:true}).inputValue(),'3');
      await clickSave();await dialog.waitFor({state:'hidden'});noFullSince(first,'overlap-user-choices');
      await restart();first=requests.length;await editFirst();await dialog.getByRole('spinbutton',{name:'销售价',exact:true}).fill('0.002612');
      stored={...stored,revision:stored.revision+1,products:stored.products.map((row,i)=>i?row:{...row,price:'999'})};
      await clickSave(409);await review.getByRole('button',{name:'刷新并核对',exact:true}).click();assert(await apply.isDisabled());
      assert.match(await review.innerText(),/999/,'reference review must show the new product price before acknowledgement');
      await review.getByRole('checkbox',{name:/已核对更新后的客户和商品资料/}).check();await apply.click();
      assert.equal(await dialog.getByRole('spinbutton',{name:'销售价',exact:true}).inputValue(),'0.002612');await clickSave();await dialog.waitFor({state:'hidden'});noFullSince(first,'reference-review-keeps-price');
      await restart();first=requests.length;await newForm();editorBehavior='unknown-committed';await clickSave(503);await dialog.waitFor({state:'hidden'});noFullSince(first,'lost-response-ledger-confirmed');
      await restart();first=requests.length;await newForm();editorBehavior='unknown-missing';editorLookupFailure=503;const reservationBefore=reservations;
      await clickSave(503);await dialog.getByRole('button',{name:'重试本次提交',exact:true}).waitFor();
      const attempted=requests.slice(first).filter(r=>/\/editor-draft$/.test(r.path));assert.equal(attempted.length,1);const frozen=structuredClone(attempted[0].body);
      assert(await dialog.getByRole('button',{name:'取消',exact:true}).isDisabled());assert(await dialog.getByRole('spinbutton',{name:'数量',exact:true}).isDisabled());
      for(const code of [403,404]){
        editorLookupFailure=code;
        await Promise.all([p.waitForResponse(r=>r.url().includes('/editor-requests/')&&r.status()===code),dialog.getByRole('button',{name:'重试本次提交',exact:true}).click()]);await settled(p);
        assert(await dialog.getByRole('button',{name:'取消',exact:true}).isDisabled());assert(await dialog.getByRole('spinbutton',{name:'数量',exact:true}).isDisabled());
        assert.equal(requests.slice(first).filter(r=>/\/editor-draft$/.test(r.path)).length,1,'lookup4xx cannot create another attempt');
      }
      editorLookupFailure=0;editorBehavior='success';await clickSave(200,'重试本次提交');await dialog.waitFor({state:'hidden'});
      const retried=requests.slice(first).filter(r=>/\/editor-draft$/.test(r.path));assert.equal(retried.length,2);assert.deepEqual(retried[1].body,frozen);assert.equal(reservations,reservationBefore+1);noFullSince(first,'unknown-original-id-body-retry');
      await restart();first=requests.length;await editFirst();await dialog.getByLabel('备注',{exact:true}).fill('deleted draft retained');stored={...stored,orders:stored.orders.slice(1),revision:stored.revision+1};
      await clickSave(404);assert.equal(await dialog.getByLabel('备注',{exact:true}).inputValue(),'deleted draft retained');await dialog.getByRole('button',{name:'取消',exact:true}).click();noFullSince(first,'deleted-target-no-create');
      await restart();await p.getByRole('button',{name:'收款管理',exact:true}).click();await p.getByRole('button',{name:'预收款',exact:true}).click();await p.getByRole('heading',{name:'预收款',exact:true}).waitFor();await settled(p);
      first=requests.length;await p.getByRole('button',{name:'新建',exact:true}).click();await dialog.waitFor();await select('客户名称','测试客户0');
      await dialog.getByRole('button',{name:/^第1行收款方式：/}).click();await p.locator('.payment-picker-options').getByRole('button',{name:'银行转账',exact:true}).click();
      await dialog.getByRole('spinbutton',{name:'第1行预收款金额',exact:true}).fill('88.35');await dialog.getByLabel('第1行收款发生日期',{exact:true}).fill('2026-12-14');
      await settled(p);let releaseFull;const fullGate=new Promise(done=>{releaseFull=done});let fullHeld=false;
      await p.route(origin+'/api/state*',async route=>{fullHeld=true;await fullGate;await route.continue()},{times:1});
      try{
        const requested=p.waitForRequest(request=>new URL(request.url()).pathname==='/api/state');
        await clickSave();await requested;await p.waitForFunction(()=>!document.querySelector('.dialog-layer.is-open'));
        assert(fullHeld,'advance full refresh may start only as background work');
        const fullResponse=p.waitForResponse(response=>new URL(response.url()).pathname==='/api/state');releaseFull();await fullResponse;await settled(p);
      }finally{releaseFull();await p.unroute(origin+'/api/state*')}
      assert.equal(stored.orders[0].type,'预收款订单');assert.equal(stored.orders[0].total,88.35);results.push({name:'advance-closes-before-full-refresh',fullRefreshAfterClose:true});
      let releaseContext;const contextGate=new Promise(done=>{releaseContext=done});
      await p.route(origin+'/api/orders/editor-context*',async route=>{await contextGate;try{await route.continue()}catch{}},{times:1});
      try{
        const request=p.waitForRequest(request=>new URL(request.url()).pathname==='/api/orders/editor-context');
        await p.getByRole('button',{name:'订单管理',exact:true}).click();await request;
        await p.getByRole('button',{name:'新建销售订单',exact:true}).click();await dialog.waitFor();
        assert(await dialog.getByRole('button',{name:/^客户名称，/}).isDisabled());
        await dialog.getByRole('button',{name:'取消',exact:true}).click();await dialog.waitFor({state:'hidden'});
        await p.getByRole('button',{name:'客户管理',exact:true}).click();await p.locator('.customer-table tbody tr').first().waitFor();releaseContext();await settled(p);
        assert.equal(await dialog.count(),0,'late editor context cannot open a modal on another module');
        await p.getByRole('button',{name:'订单管理',exact:true}).click();await p.locator('.order-id-link').first().waitFor();await settled(p);
        await p.getByRole('button',{name:'新建销售订单',exact:true}).click();await dialog.waitFor();await dialog.getByRole('button',{name:'取消',exact:true}).click();
      }finally{releaseContext();await p.unroute(origin+'/api/orders/editor-context*')}
      results.push({name:'late-context-navigation',noStaleModal:true,nextOpenUsable:true});
    }finally{await fixture.context.close();stored=syntheticState();account='a';editorFormal=false;editorBehavior='success';editorLookupFailure=0;editorLedger.clear()}
    reports.push({step:'compact-order-editor',checks:results,smallSingleOrderBody:true,draftAndPricePreserved:true,unknownOriginalIdentity:true});
  }
  async function checkApprovedEdits(){
    const original=stored;
    stored=syntheticState();
    stored.products.forEach(p=>p.jstEnvironment='sandbox');
    const row=stored.orders[0];
    row.status='已批准';
    const before=structuredClone(row);
    const {page:p,context,url}=await newPage();
    let record={status:'NONE',canSubmit:true,environment:'sandbox'}, submissions=0;
    p.setDefaultTimeout(6500);
    const api=origin+'/api/orders/o0/';
    await p.route(api+'notes-approval',route=>route.fulfill({json:{status:'NONE',canSubmit:true,hasOrderEdits:true}}));
    await p.route(api+'edit-confirmation',async route=>{
      if(route.request().method()==='POST'){
        submissions++;
        const body=route.request().postDataJSON();
        assert.equal(body.confirmed,true);assert(body.baseOrderEtag);assert(body.requestId);
        assert.deepEqual(Object.keys(body).sort(),['baseOrderEtag','confirmed','freight','intent','items','reason','requestId','version']);
        assert.equal(body.intent,'CONFIRM');assert.equal(body.version,'edit-version');
        assert.equal(body.reason,'合成订单追加商品');assert.equal(Number(body.items[0].price),60);
        assert.equal(body.items[0].qty,2);assert.equal(body.freight,5);
        record={id:'edit-test',orderId:row.id,status:'CONFIRMED',source:'SUBMITTER_CONFIRMATION',applicationStatus:'APPLIED',canSubmit:true,reason:body.reason,
          beforeOrder:before,proposedOrder:{items:body.items,total:125,freight:5}};
        Object.assign(row,record.proposedOrder);stored.revision++;
        return route.fulfill({json:{status:record.status,message:'订单修改已生效，已加入聚水潭推送队列'}});
      }
      return route.fulfill({json:{canSubmit:true,canConfirm:true,submitterName:'测试员',version:'edit-version',baseOrderEtag:fixtureEditorContext(stored,{orderId:row.id}).orderEtag,
        currentOrder:row,mode:'UNSENT',willPush:true,environment:'sandbox'}});
    });
    await p.route(api+'edit-approval',route=>{
      assert.equal(route.request().method(),'GET');
      return route.fulfill({json:record});
    });
    try{
      await p.goto(url);
      await p.locator('.order-menu-trigger').first().click();
      const menu=p.getByRole('group',{name:'订单操作',exact:true});
      await menu.getByRole('button',{name:'修改订单',exact:true}).click();
      const dialog=p.getByRole('dialog',{name:'修改订单',exact:true});
      await dialog.getByLabel('数量',{exact:true}).fill('2');
      await dialog.getByLabel('单价',{exact:true}).fill('60');
      await dialog.getByLabel('运费',{exact:true}).fill('5');
      await dialog.getByLabel('变更原因',{exact:true}).fill('合成订单追加商品');
      const preview=dialog.getByRole('button',{name:'核对修改内容',exact:true});
      await preview.click();
      await p.getByRole('button',{name:'返回修改',exact:true}).click();
      assert.equal(submissions,0);
      await preview.click();
      await p.getByRole('button',{name:'确认修改并推送',exact:true}).click();
      await dialog.waitFor({state:'hidden'});
      assert.equal(submissions,1);assert.equal(row.total,125);assert.deepEqual(record.beforeOrder,before);
      await p.getByRole('button',{name:'查看订单 '+row.orderNumber,exact:true}).click();
      const status=p.locator('[data-edit-approval]');
      await status.getByText('提交人已确认并生效',{exact:true}).waitFor();
      assert.equal(await status.getByRole('button',{name:'同步修改审批'}).count(),0);
      assert.equal(row.total,125);assert.equal(row.paid,before.paid);
      reports.push({step:'approved-order-edit',submissions,originalPreserved:true});
    }finally{await context.close();stored=original}
  }
  if (!benchOnly) await checkApprovalPagination();
  if (!benchOnly) await checkApprovedEdits();
  if (!benchOnly) await checkCompactEditor();
  if (!benchOnly || process.env.UI_PAGINATION_CHECK === '1') {
    await checkOrderPagination();
    await checkListLayout();
  }
  const {page, context, url} = await newPage();
  const orderReady = () => page.locator('.data-table tbody .order-id-link').first().waitFor();
  const cold = await step(page, 'cold-orders', () => page.goto(url), orderReady);
  if (!old) {assert.equal(cold.fullStateRequests, 0, 'cold order list must not download full business state'); assert(cold.listRequests > 0);}
  const customer = await step(page, 'first-customers', () => page.getByRole('button', {name: '客户管理', exact: true}).click(), () => page.locator('.customer-table tbody tr').first().waitFor());
  if (!old) assert.equal(customer.fullStateRequests, 1, 'first customer visit must merge initial state reads');
  await step(page, 'customers-to-dashboard', () => page.getByRole('button', {name: '经营看板', exact: true}).click(), () => page.locator('.dashboard-canvas').waitFor());
  if (!benchOnly) await delay(3100); // Expire the short freshness window before re-entry.
  const back = await step(page, 'dashboard-to-customers', () => page.getByRole('button', {name: '客户管理', exact: true}).click(), () => page.locator('.customer-table tbody tr').first().waitFor());
  if (!old) {assert.equal(back.fullStateRequests, 0, 'returning to customers must retain confirmed state'); assert.equal(back.blockedSeen, false, 'cached customers must not show whole-page loading');}
  await step(page, 'customers-to-orders', () => page.getByRole('button', {name: '订单管理', exact: true}).click(), orderReady);
  async function checkTabPanels() {
    const panels = await page.getByRole('tablist', {name: '订单管理视图', exact: true}).getByRole('tab').evaluateAll(tabs => tabs.map(tab => {
      const panel = document.getElementById(tab.getAttribute('aria-controls'));
      return {exists: Boolean(panel), role: panel?.getAttribute('role'), labelledBy: panel?.getAttribute('aria-labelledby'), tabId: tab.id};
    }));
    assert.equal(panels.length, 2);
    for (const panel of panels) {assert(panel.exists, 'each tab must control a mounted panel'); assert.equal(panel.role, 'tabpanel'); assert.equal(panel.labelledBy, panel.tabId);}
  }
  if (!old) await checkTabPanels();
  const items = await step(page, 'orders-to-items', async () => {
    if (old) return page.getByRole('tab', {name: '产品明细', exact: true}).click();
    await page.getByRole('tab', {name: '订单列表', exact: true}).focus();
    await page.keyboard.press('ArrowRight');
  }, () => page.locator('.sales-items-table tbody tr').first().waitFor());
  if (!old) {
    assert.equal(items.fullStateRequests, 0); assert(items.itemRequests > 0);
    assert.equal(await page.evaluate(() => document.activeElement.id), 'order-view-items', 'ArrowRight must retain focus on the newly mounted selected tab');
    assert.equal(await page.getByRole('tab', {name: '产品明细', exact: true}).getAttribute('aria-selected'), 'true');
    await checkTabPanels();
    await page.keyboard.press('ArrowLeft'); await orderReady(); await settled(page);
    assert.equal(await page.evaluate(() => document.activeElement.id), 'order-view-list', 'ArrowLeft must retain focus after returning to the order list');
    assert.equal(await page.getByRole('tab', {name: '订单列表', exact: true}).getAttribute('aria-selected'), 'true');
    await checkTabPanels();
    reports.push({step: 'order-tab-keyboard', arrowRightFocus: true, arrowLeftFocus: true, tabPanelsMounted: true});
  }
  await context.close();
  if (!old) {
    const coldItems = await newPage('order-items');
    const result = await step(coldItems.page, 'cold-items', () => coldItems.page.goto(coldItems.url), () => coldItems.page.locator('.sales-items-table tbody tr').first().waitFor());
    assert.equal(result.fullStateRequests, 0, 'cold products detail must use its own API'); assert(result.itemRequests > 0);
    await coldItems.context.close();
  }
  if (!benchOnly) {
    stored = syntheticState(); approvalGeneration = 0;
    Object.assign(stored.orders[1], {status: '已批准', paid: '45.00'});
    Object.assign(stored.orders[2], {status: '已批准', paid: '100.00'});
    stored.orders[1].created = '2026-12-11T01:45:09Z';
    stored.orders[2].created = '2026-12-11 08:17:26';
    stored.orders[3].created = '2026-12-10';
    delete stored.orders[4].created;
    const edit = await newPage(); const p = edit.page;
    const search = p.getByRole('textbox', {name: '搜索', exact: true});
    const toggleSort = p.getByRole('button', {name: /^切换排序/});
    const directions = [];
    async function checkListRequest(action, query, direction) {
      const [response] = await Promise.all([
        p.waitForResponse(r => new URL(r.url()).pathname === '/api/orders/list'), action()
      ]);
      const params = new URL(response.url()).searchParams;
      assert.equal(params.get('q') || '', query);
      assert.equal(params.get('sort'), direction);
      directions.push(params.get('sort'));
      await settled(p);
    }
    const pageStart=requests.length;
    await checkListRequest(() => p.goto(edit.url), '', 'desc');
    await p.locator('.order-id-link').first().waitFor();
    const timestamps = await p.locator('.sales-orders-table tbody tr').evaluateAll(rows =>
      rows.slice(0, 5).map(row => row.cells[0].querySelector('time')?.textContent ?? null));
    assert.deepEqual(timestamps, ['2026-12-11 10:00', '2026-12-11 09:45', '2026-12-11 08:17', '2026-12-10', null]);
    if (process.env.UI_ORDER_PREVIEW) await p.screenshot({path: process.env.UI_ORDER_PREVIEW});
    await checkPaymentVisibility(p);
    await checkListRequest(() => search.fill('测试客户'), '测试客户', 'desc');
    await checkListRequest(() => toggleSort.click(), '测试客户', 'asc');
    await checkListRequest(() => toggleSort.click(), '测试客户', 'desc');
    await checkListRequest(() => search.fill(''), '', 'desc');
    reports.push({step: 'order-sort', directions});
    for (const width of [390, 1440]) await checkOrderRefresh(p, width);
    let first = requests.length;
    await p.getByRole('button', {name: '新建销售订单', exact: true}).click();
    let dialog = p.getByRole('dialog', {name: '订单与收款表单', exact: true}); await dialog.waitFor();
    assert.equal(requests.slice(pageStart).filter(r=>r.path==='orders/editor-context').length,1,'list and new order share one read at the same revision');
    assert(await dialog.getByRole('button',{name:/^客户名称，/}).isEnabled());
    assert.equal(requests.slice(first).some(r=>r.path==='state'||r.path==='jst/shipments'),false,'new order must not read complete state or all shipments');
    await dialog.getByRole('button', {name: '取消', exact: true}).click(); await dialog.waitFor({state: 'hidden'});
    await p.getByRole('button', {name: '客户管理', exact: true}).click(); await p.locator('.customer-table tbody tr').first().waitFor(); await settled(p);
    stored = {...stored, revision: 2, customers: stored.customers.map((c, i) => i ? c : {...c, contact: '最新联系人'})};
    first = requests.length;
    dialog = p.getByRole('dialog', {name: '记录表单', exact: true});
    await p.getByRole('button', {name: '新建', exact: true}).click(); await dialog.waitFor();
    // Empty customer forms can use the confirmed cache; edits below must revalidate.
    await dialog.getByRole('button', {name: '取消', exact: true}).click(); await dialog.waitFor({state: 'hidden'});
    first = requests.length;
    await p.locator('.customer-table tbody tr').first().getByRole('button', {name: '编辑', exact: true}).click(); await dialog.waitFor();
    assert(requests.slice(first).some(r => r.path === 'state' && r.method === 'GET'), 'edit must confirm current state');
    assert.equal(await dialog.getByLabel(/^联系人名称/).inputValue(), '最新联系人');
    stored = {...stored, revision: 3}; approvalGeneration++;
    const background = p.waitForResponse(r => new URL(r.url()).pathname === '/api/state' && r.request().method() === 'GET');
    await p.evaluate(() => window.dispatchEvent(new Event('focus'))); await background; await settled(p);
    await dialog.getByLabel(/^客户名称/).fill('保留原表单');
    const saved = p.waitForResponse(r => new URL(r.url()).pathname === '/api/state' && r.request().method() === 'POST');
    await dialog.getByRole('button', {name: '提交', exact: true}).click(); assert.equal((await saved).status(), 409);
    assert.equal(requests.filter(r => r.submittedRevision !== undefined).at(-1).submittedRevision, 2, 'background refresh must not promote the open form revision');
    assert.equal(await dialog.getByLabel(/^客户名称/).inputValue(), '保留原表单');
    await dialog.getByRole('button', {name: '取消', exact: true}).click(); await dialog.waitFor({state: 'hidden'});
    await p.getByRole('button', {name: '退出登录', exact: true}).click(); await p.getByRole('heading', {name: '登录工作台', exact: true}).waitFor();
    account = 'b'; stored = {...syntheticState(), revision: 1, customers: [{...syntheticState().customers[0], name: '第二账号客户'}]};
    await p.reload();
    // Simulated new login occurs only on this local fixture origin.
    await p.locator('.customer-table tbody tr').first().waitFor(); await settled(p);
    assert.equal(await p.locator('.customer-table tbody tr').count(), 1);
    assert.equal(await p.locator('.customer-table tbody tr td').first().innerText(), '第二账号客户');
    reports.push({step: 'form-and-session-guards', currentDataBeforeCreate: true, currentDataBeforeEdit: true,
      oldFormRevisionPreserved: true, conflictDraftPreserved: true, logoutAccountIsolation: true});
    await edit.context.close();
  }
  assert.deepEqual(browserErrors, []); assert.deepEqual(unexpected, []); assert.deepEqual(forbidden, []);
  const output = {passed: true, version: old ? 'production-baseline' : 'workspace', profile,
    fixture: process.env.UI_FIXTURE_STATE ? 'private state fixture' : 'synthetic',
    stateBytes: Buffer.byteLength(JSON.stringify(initial)), stateGzipBytes: initialZip.length,
    reports, browserErrors: browserErrors.length, unexpectedRequests: unexpected.length,
    forbiddenWrites: forbidden.length, conflictSubmissions: requests.filter(r => r.submittedRevision !== undefined).length};
  if (process.env.UI_METRICS_OUTPUT) await writeFile(process.env.UI_METRICS_OUTPUT, JSON.stringify(output, null, 2));
  console.log(JSON.stringify(output, null, 2));
} finally {await browser?.close(); await new Promise(done => server.close(done));}
