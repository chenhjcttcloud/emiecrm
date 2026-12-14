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
        if (path === 'logout') return respond(200, {ok: true});
        forbidden.push({path, method: req.method}); return respond(405, {error: 'Fixture forbids writes'});
      }
      await delay(path === 'state' ? 100 : 10);
      if (path === 'state') return respond(200, url.searchParams.get('knownRevision') === String(stored.revision) ? {unchanged: true, revision: stored.revision} : stored);
      if (path === 'orders/list') return respond(200, orderPage(url));
      if (path === 'sales/items') return respond(200, itemPage());
      if (path === 'dashboard/sales') return respond(200, dashboard);
      if (path === 'me') return respond(200, {name: 'fixture-' + account, displayName: '测试员', role: '管理员',
        permissions: ['business.read', 'business.write', 'payment.write', 'order.approve', 'dashboard.read', 'system.manage']});
      if (path === 'feishu/approvals') return respond(200, stored.orders.slice(1, 16).map((o, i) => ({orderId: o.id,
        status: 'APPROVED', instanceCode: 'fixture-' + approvalGeneration + '-' + i, canCancel: false, canDelete: false})));
      if (path === 'status') return respond(200, {setup: true, loginRequired: true, testMode: true});
      if (path === 'jst/config') return respond(200, {configured: false, environment: 'sandbox'});
      if (path === 'jst/credit-shipping-options') return respond(200, {enabled: false, mode: 'CREDIT', shops: [], warehouses: []});
      if (path === 'feishu/approvals/config') return respond(200, {enabled: false, required: true, canSubmit: false, salesEnabled: false});
      if (path === 'feishu/receipt-approvals/config') return respond(200, {enabled: false, required: false});
      if (['auth/feishu/config', 'tax-transfers/config'].includes(path)) return respond(200, {enabled: false});
      if (['system/users', 'system/payment-methods', 'feishu/receipt-approvals', 'tax-transfers', 'jst/shipments', 'jst/warehouses', 'jst/logistics-companies'].includes(path)) return respond(200, []);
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
    page.on('pageerror', error => browserErrors.push(error.message));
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
      await checkPage('default-20', () => p.goto(fixture.url), 20, 1, 20);
      assert.deepEqual(await pageSize().locator('option').evaluateAll(options => options.map(option => option.value)), ['20', '50', '100']);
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
      await switchAccount('b', 20);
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
    for (const invalid of ['5', '200', 'not-a-number', 'storage-unavailable']) {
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
        assert.equal(await invalidFixture.page.getByRole('combobox', {name: '分页每页条数', exact: true}).inputValue(), '20', invalid + ': default selection');
        assert.equal(await invalidFixture.page.locator('.sales-orders-table tbody tr').count(), 20, invalid + ': default rows');
        assert(requests.slice(first).filter(request => request.path === 'orders/list').every(request => request.pageSize === 20), invalid + ': default API page size');
        checks.push({name: 'invalid-stored-' + invalid, size: 20, page: 1, rows: 20});
      } finally {await invalidFixture.context.close();}
    }
    reports.push({step: 'order-page-size', checks, customerPaginationUnchanged: true, persistedAcrossModulesAndReload: true,
      accountIsolation: true, invalidStorageFallback: true, backendPageClamp: true});
  }
  if (!benchOnly || process.env.UI_PAGINATION_CHECK === '1') await checkOrderPagination();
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
    await checkListRequest(() => p.goto(edit.url), '', 'desc');
    await p.locator('.order-id-link').first().waitFor();
    const timestamps = await p.locator('.sales-orders-table tbody tr').evaluateAll(rows =>
      rows.slice(0, 5).map(row => row.cells[0].querySelector('time')?.textContent ?? null));
    assert.deepEqual(timestamps, ['2026-12-11 10:00', '2026-12-11 09:45', '2026-12-11 08:17', '2026-12-10', null]);
    if (process.env.UI_ORDER_PREVIEW) await p.screenshot({path: process.env.UI_ORDER_PREVIEW});
    await checkListRequest(() => search.fill('测试客户'), '测试客户', 'desc');
    await checkListRequest(() => toggleSort.click(), '测试客户', 'asc');
    await checkListRequest(() => toggleSort.click(), '测试客户', 'desc');
    await checkListRequest(() => search.fill(''), '', 'desc');
    reports.push({step: 'order-sort', directions});
    for (const width of [390, 1440]) await checkOrderRefresh(p, width);
    let first = requests.length;
    await p.getByRole('button', {name: '新建销售订单', exact: true}).click();
    let dialog = p.getByRole('dialog', {name: '订单与收款表单', exact: true}); await dialog.waitFor();
    assert(requests.slice(first).some(r => r.path === 'state' && r.method === 'GET'), 'opening a cold order form must first load full current data');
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
