import assert from 'node:assert/strict';
import {readFile, writeFile, mkdir} from 'node:fs/promises';
import mysql from 'mysql2/promise';

assert.equal(process.env.TAX_LIVE_TEST_ACK, 'one-zero-amount-approval', 'Explicit bounded live-test acknowledgement required');
const input = JSON.parse(await readFile('/live/fixture-input.json', 'utf8'));
assert.ok(input.runId && input.actor?.openId && input.actor?.feishuUserId && input.product?.jstSku);
const databases = {domestic: 'emiecrm_domestic_tax_live_test', overseas: 'emiecrm_overseas_tax_live_test'};
const urls = {domestic: 'http://domestic-crm:5174', overseas: 'http://overseas-crm:5174'};
const pools = {}, tokens = {}, checks = [];
const report = {realFeishuPlatform: true, runId: input.runId, success: false, checks};
const user = 'tax-live-verifier', password = 'fixture-live-only-password';
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const stamp = () => new Date().toLocaleString('sv-SE', {timeZone: 'Asia/Shanghai'});
async function api(kind, path, body) {
  const response = await fetch(`${urls[kind]}/api/${path}`, {method: body === undefined ? 'GET' : 'POST',
    headers: {'Content-Type': 'application/json', ...(tokens[kind] ? {Authorization: 'Bearer ' + tokens[kind]} : {})},
    body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(25000)});
  const value = await response.json();
  assert.equal(response.status, 200, `${kind} ${path}: ${value.error || value.message || response.status}`);
  return value;
}
async function waitFor(name, read, accept, timeout = 180000) {
  const end = Date.now() + timeout; let last;
  while (Date.now() < end) { last = await read(); if (accept(last)) return last; await sleep(1500); }
  throw Error(`Timed out: ${name}; ${JSON.stringify(last)}`);
}
function pass(name) { checks.push(name); console.log('PASS ' + name); }
async function state(kind) {
  const [[row]] = await pools[kind].query('SELECT payload FROM state WHERE id=1');
  return row?.payload ? JSON.parse(row.payload) : null;
}
async function count(kind, table) {
  assert.match(table, /^[a-z_]+$/); const [[row]] = await pools[kind].query('SELECT COUNT(*) AS n FROM ' + table); return Number(row.n);
}
async function approval() {
  const rows = await api('overseas', 'feishu/approvals');
  return rows.find(row => row.orderId === report.targetOrderId);
}
async function persist() { await mkdir('/artifacts', {recursive: true}); await writeFile('/artifacts/live-report.json', JSON.stringify(report, null, 2) + '\n'); }

try {
  for (const kind of ['domestic', 'overseas']) {
    const status = await api(kind, 'status'); assert.equal(status.testMode, true);
    pools[kind] = mysql.createPool({host: kind + '-mysql', user: 'root', password: 'fixture-tax-root-only', database: databases[kind], connectionLimit: 2});
    const [[database]] = await pools[kind].query('SELECT DATABASE() AS name'); assert.equal(database.name, databases[kind]);
    if (!status.setup) await api(kind, 'setup', {name: user, password});
    tokens[kind] = (await api(kind, 'login', {name: user, password})).token;
    await pools[kind].query('UPDATE user_profiles SET display_name=?,status=\'启用\' WHERE name=?', [input.actor.displayName, user]);
    await pools[kind].query('INSERT INTO feishu_identities(app_id,open_id,user_name,feishu_user_id) VALUES(?,?,?,?) ON DUPLICATE KEY UPDATE feishu_user_id=VALUES(feishu_user_id)',
      [kind === 'overseas' ? input.appId : 'fixture-domestic-live-app', kind === 'overseas' ? input.actor.openId : 'ou_fixture_live_source', user, input.actor.feishuUserId]);
    const current = await state(kind);
    if (!current || !current.products?.length) {
      assert.ok(!current?.orders?.length);
      const original = input.product;
      const product = {id: kind + '-live-product', name: original.name, model: original.model || '', code: original.code || original.jstSku,
        unit: original.unit || '件', source: 'jushuitan', enabled: true, price: 0, jstSku: original.jstSku, jstEnvironment: 'production'};
      const initial = {revision: 0, orders: [], products: [product], customers: kind === 'overseas' ? [] : [{id: 'live-customer',
        name: '【测试勿审批】海外退税链路验证（零金额）', entity: '隔离测试，无真实交易', owner: input.actor.displayName,
        status: '潜在客户', channel: '其他', contact: '测试收件人', phone: '13800000000', balance: 0}]};
      await pools[kind].query('UPDATE state SET payload=? WHERE id=1', [JSON.stringify(initial)]);
    }
  }
  pass('Both actual applications use separate live_test databases and a single bound overseas initiator');
  const sourceConfig = await api('domestic', 'feishu/approvals/config'); assert.equal(sourceConfig.salesEnabled, false);
  const targetConfig = await api('overseas', 'feishu/approvals/config'); assert.equal(targetConfig.salesCanSubmit, true);
  const reservation = await api('domestic', 'orders/number-reservations', {requestId: input.runId});
  report.sourceOrderId = reservation.orderNumber;
  const [[existing]] = await pools.domestic.query('SELECT payload FROM overseas_tax_transfers WHERE order_id=?', [report.sourceOrderId]);
  if (!existing) {
    const source = await api('domestic', 'state');
    assert.equal(source.orders.length, 0, 'A bounded live test can create only one source order');
    const order = {id: report.sourceOrderId, type: '销售订单', status: '审批中', taxDeclaration: true, approvalRequestId: input.runId,
      customerId: 'live-customer', customer: source.customers[0].name, owner: input.actor.displayName, total: 0, paid: 0,
      note: `【系统联调测试，请勿审批】${input.runId}；零金额，无收款，无发货，验证发起后撤回。`,
      created: stamp(), updated: stamp(), attachments: [], items: [{product: 'domestic-live-product', qty: 1, price: 0, approvalDiscount: '0'}],
      approvalDraft: {creditFulfillment: false, recipientName: '系统测试，不发货', recipientPhone: '13800000000', recipientAddress: '隔离系统联调测试，无真实交易，不发货'}};
    source.orders.unshift(order);
    await api('domestic', `tax-transfers/orders/${report.sourceOrderId}/submit`, {data: source, revision: source.revision, requestId: input.runId});
  }
  const transfer = await waitFor('real overseas receiver accepts the only source order', async () => {
    const row = (await api('domestic', 'tax-transfers')).find(item => item.orderId === report.sourceOrderId);
    if (row?.status === 'FAILED') throw Error('Overseas transfer failed: ' + row.message);
    return row;
  }, row => row?.status === 'SYNCED');
  report.targetOrderId = transfer.targetOrderId; await persist();
  assert.equal(await count('overseas', 'domestic_tax_imports'), 1);
  const queued = await approval(); assert.ok(queued);
  const [[stored]] = await pools.overseas.query('SELECT payload FROM feishu_order_approvals WHERE order_id=?', [report.targetOrderId]);
  const record = JSON.parse(stored.payload); assert.equal(record.openId, input.actor.openId); assert.equal(record.approvalCode, input.approvalCode);
  assert.notEqual(record.autoShipment, true); assert.equal(record.shipment, undefined);
  report.approvalUuid = record.uuid;
  pass('Domestic submit and real background transfer atomically create exactly one overseas order and approval queue');
  const pending = await waitFor('the original scheduler creates a real Feishu instance', approval,
    row => row && ['PENDING', 'APPROVED', 'REJECTED', 'CANCELED', 'DELETED'].includes(row.status));
  assert.ok(pending.instanceCode); report.instanceCode = pending.instanceCode; await persist();
  const synced = await api('overseas', `feishu/approvals/orders/${report.targetOrderId}/sync`, {});
  assert.ok(['PENDING', 'APPROVED', 'REJECTED', 'CANCELED', 'DELETED'].includes(synced.status));
  report.verifiedRealStatus = synced.status;
  pass('Official Feishu create and instance queries succeed with the real overseas application, template and bound initiator');
  for (const kind of ['domestic', 'overseas']) {
    for (const table of ['receipts', 'jst_shipments']) assert.equal(await count(kind, table), 0);
  }
  assert.equal(await count('domestic', 'feishu_order_approvals'), 0); assert.equal(await count('domestic', 'jst_credit_pushes'), 0);
  assert.equal((await api('domestic', 'state')).orders[0].status, '审批中');
  pass('Domestic approval, ERP tasks, shipment records and receipts remain empty');
  report.success = true;
} catch (error) {
  report.error = error.message; process.exitCode = 1; console.error(error.message);
} finally {
  if (report.targetOrderId && tokens.overseas) {
    try {
      let current = await approval();
      if (!current?.instanceCode && ['QUEUED', 'FAILED'].includes(current?.status)) {
        const cancelled = await api('overseas', `feishu/approvals/orders/${report.targetOrderId}/cancel`, {});
        report.cleanupStatus = cancelled.approval?.status || cancelled.state?.orders?.find(row => row.id === report.targetOrderId)?.status;
      } else {
        current = await api('overseas', `feishu/approvals/orders/${report.targetOrderId}/sync`, {});
        if (current.status === 'PENDING') {
          const cancelled = await api('overseas', `feishu/approvals/orders/${report.targetOrderId}/cancel`, {});
          assert.equal(cancelled.approval.status, 'CANCELED'); report.cleanupStatus = 'CANCELED';
          pass('The same original overseas initiator withdraws the real test approval and confirms CANCELED');
        } else if (['APPROVED', 'REJECTED', 'CANCELED', 'DELETED'].includes(current.status)) report.cleanupStatus = current.status;
        else throw Error('Approval result remains uncertain; preserve the original instance for reconciliation');
      }
    } catch (error) { report.cleanupError = error.message; report.success = false; process.exitCode = 1; }
  }
  await persist();
  await Promise.all(Object.values(pools).map(pool => pool.end()));
  console.log(JSON.stringify({success: report.success, sourceOrderId: report.sourceOrderId, targetOrderId: report.targetOrderId,
    instanceCode: report.instanceCode, verifiedRealStatus: report.verifiedRealStatus, cleanupStatus: report.cleanupStatus,
    error: report.error, cleanupError: report.cleanupError, realFeishuPlatform: true}));
}
