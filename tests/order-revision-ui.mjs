// Synthetic browser regression: every API response is local fixture data.
// Never connects to a business database, production CRM, Feishu, or ERP.
// PLAYWRIGHT_MODULE=/path/to/playwright/index.mjs UI_BROWSER_EXECUTABLE=/path/to/chrome node tests/order-revision-ui.mjs
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {createServer} from 'vite';
import {fixtureEditorContext,fixtureApplyEditorCommand} from './order-editor-fixture.mjs';

const {chromium} = await import(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const root = fileURLToPath(new URL('../', import.meta.url));
const orderId = 'fixture-order';
const orderNumber = 'N2612110014';
const oldSoId = orderNumber;
const newSoId = orderNumber+'-R1';
const legacySoId = 'CRM-00112233445566778899aabbccddeeff';
const revisionPath = 'orders/' + orderId + '/revisions';
const syncPath='jst/orders/'+orderId+'/sync';
const syncCases=['not-cancelled','sync-cancelled','sync-error'];
const reopenLabel = '核对并开始修改';
const autoOpenCases = ['reopen', 'reopen-read-fails', 'paused', 'stale', 'auto-retry'];
const resubmitCases = ['reopen', 'sync-cancelled'];
const scenarios = ['cancel-approved',...autoOpenCases, 'direct', 'non-credit', 'direct-funded', 'unknown', ...syncCases, 'has-receipt', 'history'];
const blockedReasons = {
  'not-cancelled': '聚水潭原单尚未取消，不能修改订单核心资料',
  'has-receipt': '订单已有收款，不能开始修订',
  'direct-funded': '订单已有收款，不能开始修订',
  'unknown': '原聚水潭推单结果待核对，请先核对原任务',
};
let scenario, stored, reopened, synced, newApproval;
const awaitingSync=()=>syncCases.includes(scenario)&&!synced;
const canReopen=()=>autoOpenCases.includes(scenario)||synced;
const requests = [], errors = [], unexpected = [], externalRequests = [], reports = [];

function fixture() {
  return {revision: 17,
    customers: [
      {id: 'c1', name: '原客户', owner: '测试员', balance: 0},
      {id: 'c2', name: '新客户', owner: '测试员', balance: 0},
    ],
    products: [{id: 'p1', name: '测试商品', model: '测试型号', source: 'jushuitan',
      enabled: true, jstSku: 'TEST', price: 100}],
    orders: [{id: orderId, orderNumber, type: '销售订单', status: scenario==='cancel-approved'?'已批准':'草稿',
      customerId: 'c1', customer: '原客户', owner: '测试员', total: 100,
      paid: ['has-receipt','direct-funded'].includes(scenario) ? 5 : 0,
      items: [{product: 'p1', qty: 1, price: 100}], note: '原备注', attachments: [],
      approvalDraft: {creditFulfillment: scenario !== 'non-credit', shopId: '15', shopName: '测试员',
        warehouseId: '1', warehouseName: '测试仓库', logisticsMode: 'WAREHOUSE',
        recipientName: '原收件人', recipientPhone: '00000000000',
        recipientProvince: '广东省', recipientCity: '深圳市', recipientDistrict: '龙岗区',
        recipientAddress: '隔离测试路10号'},
      created: '2026-12-11 15:00:00', updated: '2026-12-11 15:25:21'}]};
}

function revision(status = 'DRAFT') {
  return {id: 'revision-1', orderId, revisionNo: 1, status, oldSoId, oldOId: 123,
    newSoId:scenario==='history'?legacySoId:newSoId, approvalStatus: 'REJECTED', operator: '测试员', createdAt: '2026-12-11T08:00:00Z'};
}

function approval() {
  if(newApproval)return newApproval;
  return {orderId, status: scenario==='cancel-approved'?'APPROVED':'REJECTED', instanceCode: 'fixture-instance', retryVersion: 'fixture-version',
    ...(reopened || ['direct','non-credit','direct-funded'].includes(scenario) ? {} : {creditPush: {status: scenario === 'paused' ? 'PAUSED' : scenario === 'unknown' ? 'UNKNOWN' : 'ACCEPTED', soId: oldSoId, ...(scenario === 'paused' || scenario === 'unknown' ? {} : {oId: 123})}})};
}

function shipment() {
  return reopened || ['direct','non-credit','direct-funded','paused','unknown'].includes(scenario) ? null : {orderId, status: awaitingSync() ? 'ACCEPTED' : 'CANCELLED',
    nativeStatus: awaitingSync() ? 'WaitPay' : 'Cancelled',
    soId: oldSoId, oId: 123, creditFulfillment: true, canSubmitForOrder:scenario==='cancel-approved', shipments: []};
}

function revisionResponse() {
  const historical = scenario === 'history';
  return {canReopen: !reopened && canReopen(),
    editMode: reopened ? 'ACTIVE_REVISION' : scenario === 'direct' ? 'DIRECT' : canReopen() ? 'REVISION' : 'BLOCKED',
    canEditCore: reopened || scenario === 'direct', nextStep: scenario === 'direct' ? '原订单未产生 ERP 执行任务，可直接修改后重新提交。' : scenario === 'paused' ? '原推送任务尚未发送，可以归档后开始修改。' : '',
    reason: awaitingSync()?blockedReasons['not-cancelled']:blockedReasons[scenario] || '', activeRevision: reopened ? revision() : null,
    rows: reopened ? [revision()] : historical ? [revision('SUBMITTED')] : []};
}

const server = await createServer({root, configFile: false, logLevel: 'error',
  server: {host: '127.0.0.1', port: 0, hmr: false},
  plugins: [{name:'order-revision-fixture',enforce:'pre',transform(code,id){if(process.env.UI_STRICT_MODE==='1'&&id.endsWith('/src/main.jsx'))return code.replace('render(<AuthBoundary>','render(<React.StrictMode><AuthBoundary>').replace('</AuthBoundary>);','</AuthBoundary></React.StrictMode>);')},configureServer(server) {
    server.middlewares.use(async (req, res, next) => {
      if (!req.url.startsWith('/api/')) return next();
      const url = new URL(req.url, 'http://127.0.0.1'), path = url.pathname.slice(5);
      const request = {scenario, path, method: req.method};
      requests.push(request);
      const respond = (status, data) => {
        res.writeHead(status, {'Content-Type': 'application/json'});
        res.end(JSON.stringify(data));
      };
      try {
        if (req.method !== 'GET') {
          const chunks = [];
          for await (const chunk of req) chunks.push(chunk);
          request.body = JSON.parse(Buffer.concat(chunks).toString() || '{}');
          if(scenario==='cancel-approved'&&req.method==='POST'&&path===revisionPath+'/cancel-approved'){
            assert.deepEqual(request.body,{revision:17,reason:'重复开单'});
            stored.orders[0].status='已取消';
            stored.revision++;
            return respond(200,{status:'已取消',orderId});
          }
          if(req.method==='POST'&&path===syncPath){
            assert(awaitingSync());
            assert.deepEqual(request.body,{});
            synced=scenario==='sync-cancelled';
            return respond(200,{...shipment(),...(scenario==='sync-error'?{syncError:'聚水潭连接超时'}:{})});
          }
          if (req.method === 'POST' && path === revisionPath) {
            assert(canReopen(), 'Blocked scenarios must not request a revision');
            assert.equal(request.body.revision,stored.revision);
            const opened=requests.filter(row=>row.scenario===scenario&&row.path==='orders/editor-context'&&row.contextRevision!==undefined).at(-1);
            assert(opened,'revision action requires an editor context');
            assert.equal(request.body.revision,opened.contextRevision,'revision POST must carry the version read by the opened editor');
            assert.deepEqual(Object.keys(request.body),['revision'],'specialized revision API keeps its original compact revision body');
            if (scenario === 'stale') return respond(409, {error: '数据已由其他操作更新，请刷新后重试'});
            if (scenario === 'auto-retry' && requests.filter(row=>row.scenario===scenario&&row.method==='POST'&&row.path===revisionPath).length===1){
              // Simulate an unrelated business revision advancing after the editor was opened.
              stored={...stored,revision:stored.revision+1};
              return respond(409, {error: '数据已由其他操作更新，请刷新后重试'});
            }
            assert.equal(reopened, false, 'One click must not create a second revision');
            reopened = true;
            stored = {...stored, revision: stored.revision + 1};
            return respond(200, {state: stored, revision: revision()});
          }
          if(req.method==='POST'&&path==='orders/'+orderId+'/editor-draft'&&['auto-retry','paused','direct','non-credit'].includes(scenario)){
            assert(reopened||['direct','non-credit'].includes(scenario),'Core changes require a confirmed revision or an order without any execution task');
            assert.equal(request.body.order.id,orderId);assert.equal(request.body.order.status,'草稿');
            assert.equal(Object.hasOwn(request.body,'data'),false,'ordinary draft save stays compact after the specialized revision action');
            const applied=fixtureApplyEditorCommand(stored,request.body,'draft');stored=applied.state;
            return respond(200,applied.result);
          }
          if(req.method==='POST'&&path==='orders/'+orderId+'/editor-submit'&&resubmitCases.includes(scenario)){
            assert(reopened,'New approval requires a verified and archived cancelled execution');
            if(scenario==='sync-cancelled')assert(synced);
            assert.equal(request.body.order.id,orderId);
            assert.equal(request.body.order.total,128.5);
            assert.equal(request.body.approval.retryVersion,'fixture-version');
            assert.equal(request.body.approval.recipientName,'新收件人');
            const applied=fixtureApplyEditorCommand(stored,request.body,'submit');
            stored=applied.state;newApproval=applied.result.approval;
            return respond(200,applied.result);
          }
          unexpected.push(request);
          return respond(405, {error: 'Synthetic fixture forbids this write'});
        }

        const record = approval(), ship = shipment();
        let data;
        if (path === 'status') data = {setup: true, loginRequired: true, testMode: true};
        else if (path === 'me') data = {name: 'fixture', displayName: '测试员', role: '销售',
          permissions: ['business.read', 'business.write', 'payment.write']};
        else if(path==='orders/editor-context'){
          request.contextRevision=stored.revision;
          data=fixtureEditorContext(stored,{orderId:url.searchParams.get('orderId')||undefined,approval:record,shipment:ship});
          data.referencesEtag='fixture-catalog';
          if(url.searchParams.get('knownReferences')===data.referencesEtag){
            request.reusedReferences=true;
            data.referencesUnchanged=true;
            for(const key of ['customers','products','referenceEtags'])delete data[key];
          }
        }
        else if (path === 'state') data = stored;
        else if (path === revisionPath) {
          if (scenario === 'reopen-read-fails' && reopened) return respond(503,{error:'读取修订条件失败，请重试'});
          data = revisionResponse();
        }
        else if (path === 'orders/list') data = {displayOnly: true, revision:stored.revision, rows: stored.orders,
          total: 1, page: 1, pageSize: 20, summary: {orderCount: 1, pendingCount: 0, total: '100.00'},
          options: {customers: ['原客户', '新客户'], owners: ['测试员'], statuses: ['草稿']},
          shipments: ship ? {[orderId]: ship} : {}};
        else if (path === 'feishu/approvals') data = [record];
        // Draft saves remain available when approval submission isn't configured.
        else if (path === 'feishu/approvals/config') data = {enabled: resubmitCases.includes(scenario), canSubmit: resubmitCases.includes(scenario), salesEnabled: resubmitCases.includes(scenario)};
        else if (path === 'jst/shipments') data = ship ? [ship] : [];
        else if (path === 'jst/config') data = {configured: true, environment: 'sandbox'};
        else if (path === 'jst/credit-shipping-options') data = {enabled: true, mode: 'CREDIT',
          accountingMode: 'ON_ACCOUNT_TENDER', creditTermDescription: '隔离测试账期设置',
          shops: [{id: 15, name: '测试员'}], warehouses: [{id: 1, name: '测试仓库'}]};
        else if (path === 'jst/warehouse-products') {
          assert(reopened || ['direct', 'non-credit'].includes(scenario), 'Never query a warehouse for a locked revision');
          assert.equal(url.searchParams.get('warehouseId'), '1');
          data = {warehouseId: '1', items: [{skuId: 'TEST', qty: 0}]};
        }
        else if (path.endsWith('/history')) data = {entries: []};
        else if (path.endsWith('/flow')) data = {nodes: [], timeline: []};
        else if (['auth/feishu/config', 'feishu/receipt-approvals/config', 'tax-transfers/config'].includes(path)) data = {enabled: false};
        else if (path === 'system/member-names') data = ['测试员'];
        else if (path === 'jst/warehouses') data = [{id: 1, name: '测试仓库'}];
        else if (['system/payment-methods', 'feishu/receipt-approvals', 'tax-transfers', 'jst/logistics-companies'].includes(path)) data = [];
        else {unexpected.push(request); return respond(404, {error: 'Unknown synthetic fixture API'});}
        return respond(200, data);
      } catch (error) {
        unexpected.push({...request, error: error.message});
        return respond(500, {error: 'Synthetic fixture assertion failed: ' + error.message});
      }
    });
  }}]});

let browser;
try {
  await server.listen();
  const origin = new URL(server.resolvedUrls.local[0]).origin;
  browser = await chromium.launch({headless: true, ...(process.env.UI_BROWSER_EXECUTABLE ?
    {executablePath: process.env.UI_BROWSER_EXECUTABLE} : {})});
  for (scenario of scenarios) {
    stored = fixture(); reopened = false; synced=false;newApproval=null;
    const before = structuredClone(stored), start = requests.length;
    const context = await browser.newContext({viewport: {width: 1440, height: 1200}, serviceWorkers: 'block'});
    await context.addInitScript(() => sessionStorage.setItem('crm-token', 'synthetic-order-revision-fixture'));
    await context.route('**/*', route => {
      if (new URL(route.request().url()).origin === origin) return route.continue();
      externalRequests.push(route.request().url());
      return route.abort();
    });
    const page = await context.newPage();
    page.setDefaultTimeout(10_000);
    page.on('pageerror',error=>{errors.push({scenario,error:error.message});console.error('Browser error:',error.message)});
    page.on('console', message => {
      if (/Encountered two children with the same key/.test(message.text())) errors.push({scenario, error: message.text()});
    });
    await page.goto(origin + '/#sales-orders');
    await page.locator('.order-menu-trigger').first().click();
    const menu=page.getByRole('group', {name: '订单操作', exact: true});
    if(scenario==='cancel-approved'){
      await page.getByText('待确认作废',{exact:true}).filter({visible:true}).first().waitFor();
      await menu.getByRole('button',{name:'取消已批准订单',exact:true}).click();
      const dialog=page.getByRole('dialog',{name:'取消已批准订单'});
      await dialog.getByText(orderNumber,{exact:true}).waitFor();
      assert.equal(requests.slice(start).filter(r=>r.method==='POST').length,0);
      await dialog.locator('textarea').fill('重复开单');
      await dialog.getByRole('button',{name:'确认取消订单'}).click();
      await page.getByText('已取消',{exact:true}).filter({visible:true}).first().waitFor();
      assert.equal(stored.orders[0].status,'已取消');
      assert.equal(requests.slice(start).filter(r=>r.method==='POST').length,1);
      reports.push({scenario,approvalRetained:approval().status==='APPROVED'});
      await context.close();
      continue;
    }
    const menuLabel=scenario==='non-credit'?'编辑':['direct-funded','has-receipt'].includes(scenario)?'查看修改限制':
      scenario==='unknown'?'核对聚水潭状态':'修改并重新提交';
    assert.equal(await menu.getByRole('button', {name:'重新发起飞书审批', exact:true}).count(),0);
    assert.equal(await menu.getByRole('button', {name:'修改备注和附件', exact:true}).count(),0);
    const automatic=autoOpenCases.includes(scenario)?page.waitForResponse(response=>new URL(response.url()).pathname==='/api/'+revisionPath&&response.request().method()==='POST'):null;
    await menu.getByRole('button', {name:menuLabel, exact:true}).click();
    const dialog = page.getByRole('dialog', {name: '订单与收款表单', exact: true});
    await dialog.waitFor();
    const panel = dialog.getByRole('region', {name: '订单修订与重审', exact: true});
    if (scenario !== 'non-credit') await panel.waitFor();
    const quantity = dialog.getByRole('spinbutton', {name: '数量', exact: true});
    const price = dialog.getByRole('spinbutton', {name: '销售价', exact: true});
    const customer = dialog.getByRole('button', {name: /^客户名称，/});
    const recipient = dialog.getByRole('textbox', {name: '收货人', exact: true});
    const phone = dialog.getByRole('textbox', {name: '收货电话', exact: true});
    const address = dialog.getByRole('textbox', {name: '详细地址', exact: true});
    const coreFields=scenario === 'non-credit' ? [quantity,price,customer] : [quantity,price,customer,recipient,phone,address];
    if (scenario === 'direct') await page.waitForFunction(() => !document.querySelector('input[aria-label="数量"]').disabled);
    if(!automatic)for (const field of coreFields) assert.equal(await field.isDisabled(), !['direct','non-credit'].includes(scenario));
    if (!automatic&&!['direct','non-credit'].includes(scenario)) {
      assert.equal(await dialog.getByRole('button',{name:'保存草稿',exact:true}).count(),0);
      assert.equal(await dialog.getByRole('button', {name: '保存备注和附件', exact:true}).isDisabled(), false);
    }

    const openedContext=requests.slice(start).find(request=>request.path==='orders/editor-context');
    assert.equal(openedContext.contextRevision,before.revision);
    if(automatic){
      const response=await automatic;
      assert.equal(response.request().postDataJSON().revision,openedContext.contextRevision);
      assert.equal(response.ok(),!['stale','auto-retry'].includes(scenario));
    }
    if(awaitingSync()){
      await panel.getByText(blockedReasons['not-cancelled'],{exact:true}).waitFor();
      const note=dialog.getByRole('textbox',{name:'备注',exact:true});
      await note.fill('核对时补充的备注');
      const sync=dialog.getByRole('button',{name:reopenLabel,exact:true});
      const after=page.waitForResponse(r=>new URL(r.url()).pathname==='/api/'+syncPath);
      await sync.click();
      await after;
      if(scenario==='sync-error')await panel.getByRole('alert').filter({hasText:'聚水潭连接超时'}).waitFor();
      if(synced)await page.waitForFunction(() => !document.querySelector('input[aria-label="数量"]').disabled);
      else {
        await sync.waitFor();
        for(const field of coreFields)assert(await field.isDisabled());
        assert.equal(reopened,false);
      }
      assert.equal(await note.inputValue(),'核对时补充的备注');
    }
    if (scenario === 'reopen-read-fails') {
      await panel.getByRole('alert').filter({hasText:'读取修订条件失败，请重试'}).waitFor();
      for (const field of coreFields) assert(await field.isDisabled());
      assert.equal(await dialog.getByRole('button',{name:reopenLabel}).count(),0);
      assert.equal(stored.orders[0].customerId,before.orders[0].customerId);
      assert.deepEqual(stored.orders[0].items,before.orders[0].items);
    } else if (['reopen','sync-cancelled','paused','direct','non-credit','auto-retry'].includes(scenario)) {
      if (scenario==='auto-retry') {
        await panel.getByRole('alert').filter({hasText:'数据已由其他操作更新，请刷新后重试'}).waitFor();
        for(const field of coreFields)assert(await field.isDisabled());
        const retried=page.waitForResponse(response=>new URL(response.url()).pathname==='/api/'+revisionPath&&response.request().method()==='POST');
        await dialog.getByRole('button',{name:reopenLabel,exact:true}).click();
        const response=await retried;assert.equal(response.status(),200);
        assert.equal(response.request().postDataJSON().revision,before.revision+1,'retry must use the latest editor context revision');
      }
      else if (scenario === 'direct') {
        await panel.getByText('原订单未产生 ERP 执行任务，可直接修改后重新提交。', {exact:true}).waitFor();
        assert.equal(await dialog.getByRole('button', {name: reopenLabel, exact:true}).count(), 0);
      }
      await page.waitForFunction(() => !document.querySelector('input[aria-label="数量"]').disabled);
      for (const field of coreFields) assert(!await field.isDisabled(), scenario+' '+await field.getAttribute('aria-label'));
      await dialog.getByText('测试仓库 · 1 种商品有库存记录').waitFor();
      if (!['direct','non-credit'].includes(scenario)) {
        assert.match(await panel.innerText(), /保留原\s*CRM\s*单号/);
        assert.equal(await panel.getByRole('status').locator('strong').innerText(),newSoId);
      }
      await quantity.fill('3'); await price.fill('42.8333');
      if(!resubmitCases.includes(scenario)){
        await customer.click();
        await page.getByRole('option', {name: '新客户', exact: true}).click();
      }
      if (scenario !== 'non-credit') {await recipient.fill('新收件人'); await phone.fill('11111111111'); await address.fill('隔离测试新路20号');}
      assert.equal(await quantity.inputValue(), '3'); assert.equal(await price.inputValue(), '42.8333');
      if (scenario !== 'non-credit') {assert.equal(await recipient.inputValue(), '新收件人'); assert.equal(await address.inputValue(), '隔离测试新路20号');}
      const resubmit=resubmitCases.includes(scenario);
      const saved = page.waitForResponse(response => new URL(response.url()).pathname==='/api/orders/'+orderId+(resubmit?'/editor-submit':'/editor-draft')&&response.request().method()==='POST');
      await dialog.getByRole('button', {name: resubmit?'修改后重新提交':'保存草稿', exact: true}).click();
      assert.equal((await saved).status(), 200);
      await page.waitForFunction(() => !document.querySelector('.dialog-layer.is-open'));
      const order = stored.orders[0];
      if(synced)assert.equal(order.note,'核对时补充的备注');
      assert.equal(order.id, before.orders[0].id); assert.equal(order.orderNumber, orderNumber);
      assert.equal(order.customerId, resubmit?'c1':'c2'); assert.equal(order.customer, resubmit?'原客户':'新客户');
      assert.equal(Number(order.items[0].qty), 3); assert.equal(Number(order.items[0].price), 42.8333);
      assert.equal(order.total, 128.5); assert.equal(order.paid, 0); assert.equal(order.status, resubmit?'审批中':'草稿');
      if(resubmit)assert.equal(newApproval.status,'QUEUED');
      if (scenario !== 'non-credit') {
        assert.equal(order.approvalDraft.recipientName, '新收件人');
        assert.equal(order.approvalDraft.recipientPhone, '11111111111');
        assert.equal(order.approvalDraft.recipientAddress, '隔离测试新路20号');
      }
      assert.deepEqual(stored.customers, before.customers); assert.deepEqual(stored.products, before.products);
    } else if (scenario === 'stale') {
      await panel.getByRole('alert').filter({hasText: '数据已由其他操作更新，请刷新后重试'}).waitFor();
      for (const field of coreFields) assert(await field.isDisabled());
      assert.deepEqual(stored, before);
    } else if (scenario === 'history') {
      await panel.getByText(legacySoId, {exact: true}).waitFor();
      assert((await panel.innerText()).includes(oldSoId));
      assert.equal(await dialog.getByRole('button', {name: reopenLabel, exact: true}).count(), 1);
      assert.deepEqual(stored, before);
    } else {
      await panel.getByText(blockedReasons[awaitingSync()?'not-cancelled':scenario], {exact: true}).waitFor();
      assert.equal(await dialog.getByRole('button', {name: reopenLabel, exact: true}).count(), awaitingSync()?1:0);
      for (const field of coreFields) assert(await field.isDisabled());
      assert.deepEqual(stored, before);
    }
    const writes = requests.slice(start).filter(request => request.method !== 'GET');
    if(reopened)assert(requests.slice(start).some(request=>request.path==='orders/editor-context'&&request.reusedReferences),'Reopened editor must reuse confirmed unchanged references');
    assert.deepEqual(writes.map(request => request.path), synced?[syncPath,revisionPath,'orders/'+orderId+'/editor-submit']:awaitingSync()?[syncPath]:scenario==='reopen'?[revisionPath,'orders/'+orderId+'/editor-submit']:scenario==='auto-retry'?[revisionPath,revisionPath,'orders/'+orderId+'/editor-draft']:scenario==='paused'?[revisionPath,'orders/'+orderId+'/editor-draft']:['direct','non-credit'].includes(scenario) ? ['orders/'+orderId+'/editor-draft'] : ['stale','reopen-read-fails'].includes(scenario) ? [revisionPath] : []);
    reports.push({scenario, automaticallyOpened: Boolean(automatic), coreEditable: ['reopen','sync-cancelled','paused','direct','non-credit','auto-retry'].includes(scenario), crmIdentityRetained: true,
      openedContextRevision:openedContext.contextRevision,revisionPosted:writes.find(request=>request.path===revisionPath)?.body?.revision,
      freshContextAfterReopen:!reopened||requests.slice(start).some(request=>request.path==='orders/editor-context'&&request.contextRevision===before.revision+(scenario==='auto-retry'?2:1)),
      writes: writes.map(request => ({method: request.method, path: request.path}))});
    await context.close();
  }
  assert.deepEqual(errors, []); assert.deepEqual(unexpected, []); assert.deepEqual(externalRequests, []);
  console.log(JSON.stringify({passed: true, reports, externalNetworkRequests: 0,
    approvalOrErpOrReceiptWrites: 0}, null, 2));
} finally {
  await browser?.close(); await server.close();
}
