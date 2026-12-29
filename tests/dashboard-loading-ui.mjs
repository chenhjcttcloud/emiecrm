// Local synthetic browser regression. No business database, production request, or message.
// PLAYWRIGHT_MODULE=/path/to/playwright/index.mjs UI_BROWSER_EXECUTABLE=/path/to/chrome node tests/dashboard-loading-ui.mjs
// UI_DASHBOARD_ROOT=/path/to/baseline UI_DASHBOARD_COMPARE=1 runs the same read-only timing fixture.
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {writeFile} from 'node:fs/promises';
import {performance} from 'node:perf_hooks';
import {createServer} from 'vite';
const {chromium}=await import(process.env.PLAYWRIGHT_MODULE||'playwright-core');
const root=process.env.UI_DASHBOARD_ROOT||fileURLToPath(new URL('../',import.meta.url));
const strict=process.env.UI_DASHBOARD_STRICT==='1',compare=process.env.UI_DASHBOARD_COMPARE==='1',latency=Number(process.env.UI_DASHBOARD_LATENCY||500);
const sleep=ms=>new Promise(done=>setTimeout(done,ms));
let nextDelay=null,failNext=false,permissionRevision=0,orderScopeRevision=0,targetAmount='10000.00',sequence=0,account='fixture-user';
const requests=[],pageErrors=[],unexpected=[],external=[],checks=[],timings=[];
let reminders=[];
const user=()=>({id:account,name:account,displayName:'合成测试员',role:'管理员',departmentId:'fixture-department',canDeclareOverseasTax:false,
 orderScopeRevision,orderScopeEnabled:orderScopeRevision>0,shopRestricted:orderScopeRevision>0,orderShops:orderScopeRevision?[{id:String(orderScopeRevision)}]:[],
 permissions:['dashboard.read','dashboard.targets.manage','business.read','business.write','system.manage',...(permissionRevision?['payment.write']:[])],generatedAt:sequence});
function report(url,number){
 const month=url.searchParams.get('month');
 const data={summary:{orderAmount:String(Number(month.slice(-2))*1000+number)+'.00',orderCount:1,settledCount:0,pendingCount:1,settledAmount:'0.00',advanceReceived:'0.00',outstandingAmount:'100.00',advanceBalance:'0.00'},
 target:{amount:targetAmount,source:'manual',personCount:0},targetApplicable:true,daily:[{date:month+'-01',amount:'100.00',count:1}],orders:[],advanceReceipts:[],options:{owners:[],customers:[]},generatedAt:new Date(1700000000000+number*1000).toISOString(),warnings:[]};
 if(orderScopeRevision){
  data.shopRestricted=true;data.targetApplicable=false;data.summary.advanceBalance=null;
  data.target={source:'restricted',amount:null,achievedAmount:data.summary.orderAmount,performanceBasis:'filtered-orders'};
  data.options.owners=['签单人'+orderScopeRevision];
 }
 if(url.searchParams.has('excludeSam')||url.searchParams.has('excludeCustomerName')){
  data.excludedOrders={count:2,amount:'500.01'};
  data.summary.orderAmount='100.00';
  Object.assign(data.target,{performanceBasis:'filtered-orders',achievedAmount:'100.00'});
 }
 data.fulfillmentExceptions={count:reminders.length,rows:reminders};
 return data;
}
const server=await createServer({root,configFile:false,logLevel:'error',server:{host:'127.0.0.1',port:0},plugins:[{name:'dashboard-strict-fixture',enforce:'pre',transform(code,id){
 if(!strict||!id.endsWith('/src/main.jsx'))return;
 assert(code.includes('.render(<AuthBoundary>'));
 return code.replace('.render(<AuthBoundary>','.render(<React.StrictMode><AuthBoundary>').replace('</AuthBoundary>);','</AuthBoundary></React.StrictMode>);');
}},{name:'dashboard-loading-fixture',configureServer(server){
 server.middlewares.use(async(req,res,next)=>{
  if(!req.url.startsWith('/api/'))return next();
  const url=new URL(req.url,'http://127.0.0.1'),path=url.pathname.slice(5);
  const item={path,method:req.method,number:++sequence,aborted:false,finished:false};requests.push(item);
  res.on('close',()=>{if(!res.writableEnded)item.aborted=true});
  const respond=(status,data)=>{if(res.destroyed)return;item.finished=true;res.writeHead(status,{'Content-Type':'application/json','Cache-Control':'no-store'});res.end(JSON.stringify(data))};
  if(path==='dashboard/sales'){
   item.params=url.searchParams;
   const wait=nextDelay??latency;nextDelay=null;const fail=failNext;failNext=false;
   await sleep(wait);return respond(fail?503:200,fail?{error:'合成暂时离线'}:report(url,item.number));
  }
  if(req.method!=='GET'){
   if(path==='dashboard/targets'&&req.method==='POST'){
    const chunks=[];for await(const chunk of req)chunks.push(chunk);const body=JSON.parse(Buffer.concat(chunks).toString());targetAmount=body.amount;
    return respond(200,{month:body.month,amount:body.amount,revision:2,source:'manual',updatedBy:'合成测试员'});
   }
   unexpected.push({path,method:req.method});return respond(405,{error:'Fixture forbids this write'});
  }
  if(path==='status')return respond(200,{setup:true,loginRequired:true,testMode:true});
  if(path==='auth/feishu/config')return respond(200,{enabled:false});
  if(path==='me')return respond(200,user());
  if(path==='dashboard/targets')return respond(200,{targets:Array.from({length:12},(_,i)=>({month:url.searchParams.get('year')+'-'+String(i+1).padStart(2,'0'),amount:targetAmount,revision:1,source:'manual',personCount:0}))});
  unexpected.push({path,method:req.method});return respond(404,{});
 });
}}]});
let browser;
try{
 await server.listen();const origin=new URL(server.resolvedUrls.local[0]).origin;
 browser=await chromium.launch({headless:true,...(process.env.UI_BROWSER_EXECUTABLE?{executablePath:process.env.UI_BROWSER_EXECUTABLE}:{})});
 const context=await browser.newContext({viewport:{width:1440,height:1000},serviceWorkers:'block'});
 await context.route('**/*',route=>{if(new URL(route.request().url()).origin===origin)return route.continue();external.push('blocked');return route.abort()});
 await context.addInitScript(()=>{
  sessionStorage.setItem('crm-token','local-dashboard-fixture');window.__clockOffset=0;
  const realNow=Date.now;Date.now=()=>realNow()+window.__clockOffset;
 });
 const page=await context.newPage();page.setDefaultTimeout(7000);page.on('pageerror',error=>pageErrors.push(error.message));
 const dashboardRequests=()=>requests.filter(r=>r.path==='dashboard/sales');
 async function ready(){await page.locator('.dashboard-canvas').waitFor();await page.waitForFunction(()=>document.querySelector('.sales-dashboard')?.getAttribute('aria-busy')!=='true')}
 async function targetPage(){await page.locator('.dashboard-heading-actions').getByRole('button',{name:'业绩目标',exact:true}).click();await page.locator('.dashboard-target-table tbody tr').first().waitFor()}
 async function back(){await page.getByRole('button',{name:'销售看板',exact:true}).click();await ready()}
 const start=performance.now();await page.goto(origin+'/#dashboard-sales');await ready();timings.push({case:'cold-dashboard',readyMs:Math.round(performance.now()-start),requests:dashboardRequests().length});
 const month=await page.getByRole('textbox',{name:'统计月份',exact:true}).count()?await page.getByRole('textbox',{name:'统计月份',exact:true}).inputValue():await page.locator('input[aria-label="统计月份"]').inputValue();
 await targetPage();let count=dashboardRequests().length,t=performance.now();await back();
 timings.push({case:'return-dashboard',readyMs:Math.round(performance.now()-t),newRequests:dashboardRequests().length-count});
 if(!compare){assert.equal(dashboardRequests().length,count,'short return must reuse the same identity/filter report');checks.push('return-cache')}
 count=dashboardRequests().length;
 for(let i=0;i<3;i++){await page.getByRole('button',{name:'上个月',exact:true}).click();await sleep(35)}
 if(!compare)assert.equal(await page.locator('.dashboard-canvas').count(),0,'old month must not appear under the new month input');
 await ready();await sleep(50);
 const rapid=dashboardRequests().slice(count);timings.push({case:'rapid-months',newRequests:rapid.length});
 if(!compare){assert.equal(rapid.filter(r=>!r.aborted).length,1,'rapid filter changes must coalesce before requesting');checks.push('debounced-filters-and-month-labels')}
 const expectedMonth=await page.locator('input[aria-label="统计月份"]').inputValue();
 assert(await page.locator('.dashboard-chart').getAttribute('aria-label').then(label=>label.startsWith(expectedMonth)));
 if(!compare&&!strict){
  // Cancel an already dispatched old read, rather than merely ignoring its result.
  nextDelay=800;count=dashboardRequests().length;
  await page.getByRole('button',{name:'上个月',exact:true}).click();
  while(dashboardRequests().length===count)await sleep(20);
  const superseded=dashboardRequests().at(-1);
  await page.getByRole('button',{name:'上个月',exact:true}).click();await ready();await sleep(40);
  assert.equal(superseded.aborted,true);checks.push('inflight-abort');
  // Force refresh keeps the same cohort visible while obtaining a new report.
  count=dashboardRequests().length;const prior=await page.locator('.dashboard-money-card').first().innerText();
  nextDelay=350;await page.getByRole('button',{name:'刷新数据',exact:true}).click();
  await page.waitForFunction(()=>document.querySelector('.sales-dashboard')?.getAttribute('aria-busy')==='true');
  assert.equal(await page.locator('.dashboard-canvas').count(),1);assert.equal(await page.locator('.dashboard-money-card').first().innerText(),prior);
  await ready();assert.equal(dashboardRequests().length,count+1);checks.push('force-refresh-preserves-cohort');
  failNext=true;await page.getByRole('button',{name:'刷新数据',exact:true}).click();
  await page.getByRole('alert').filter({hasText:'合成暂时离线'}).waitFor();assert.equal(await page.locator('.dashboard-canvas').count(),1);checks.push('failed-refresh-preserves-report');
  await page.getByRole('button',{name:'重新加载',exact:true}).click();await ready();
  // Expiry causes a new read, but immediately renders only the matching old cohort.
  await page.evaluate(()=>window.__clockOffset+=15001);await targetPage();count=dashboardRequests().length;nextDelay=350;
  await page.getByRole('button',{name:'销售看板',exact:true}).click();
  await page.locator('.dashboard-canvas').waitFor();assert.equal(await page.locator('.dashboard-loading-mark').count(),0);
  await ready();assert.equal(dashboardRequests().length,count+1);checks.push('ttl-revalidation');
  // Saving targets through the real API wrapper invalidates the report inside its TTL.
  await targetPage();await page.locator('.dashboard-target-manual-action').last().click();
  await page.getByRole('textbox',{name:'目标金额（元）',exact:true}).fill('20000.00');
  const saved=page.waitForResponse(r=>new URL(r.url()).pathname==='/api/dashboard/targets'&&r.request().method()==='POST');
  await page.getByRole('button',{name:'保存目标',exact:true}).click();assert.equal((await saved).status(),200);
  count=dashboardRequests().length;await back();assert.equal(dashboardRequests().length,count+1);checks.push('target-mutation-invalidates-cache');
  // A changed token cannot obtain a previous login's report from this module cache.
  await targetPage();await page.evaluate(()=>sessionStorage.setItem('crm-token','another-local-dashboard-identity'));
  count=dashboardRequests().length;await back();assert.equal(dashboardRequests().length,count+1);checks.push('login-identity-isolation');
  // A background /me changes permissions while a report is being read.
  // The old response must be discarded and the new scope read exactly once.
  nextDelay=500;count=dashboardRequests().length;
  await page.getByRole('button',{name:'刷新数据',exact:true}).click();
  while(dashboardRequests().length===count)await sleep(10);
  permissionRevision++;
  const me=page.waitForResponse(r=>new URL(r.url()).pathname==='/api/me');
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')));await me;
  await ready();assert.equal(dashboardRequests().length,count+2,'active stale-scope abort must retry once rather than leave loading stuck');
  assert.equal(await page.getByRole('button',{name:'刷新数据',exact:true}).isDisabled(),false);checks.push('scope-change-during-read-recovers');
  const button=name=>page.getByRole('button',{name,exact:true});
  const sam=page.getByRole('switch',{name:'排除山姆订单'});
  const dialog=page.getByRole('dialog',{name:'销售看板筛选设置'});
  count=dashboardRequests().length;
  await button('筛选设置').click();assert.equal(await sam.isChecked(),false);
  await sam.check();await button('取消').click();await dialog.waitFor({state:'hidden'});
  assert.equal(dashboardRequests().length,count);
  await button('筛选设置').click();assert.equal(await sam.isChecked(),false);
  await sam.check();await button('添加条件').click();
  assert.equal(await button('保存筛选').isDisabled(),true);
  await page.getByLabel('客户名称不包含 1').fill('华南,零售');
  await button('添加条件').click();await page.getByLabel('客户名称不包含 2').fill('渠道 & 销售');
  await button('保存筛选').click();await ready();
  const assertExclusions=async()=>{
   const params=dashboardRequests().at(-1).params;
   assert.equal(params.get('excludeSam'),'true');
   assert.deepEqual(params.getAll('excludeCustomerName'),['华南,零售','渠道 & 销售']);
   assert.match(await page.locator('.dashboard-exclusion-summary').innerText(),/已排除 2 笔销售订单，合计 ¥ 500.01/);
   assert.match(await page.locator('.dashboard-goal-card').innerText(),/按筛选后订单计算/);
   assert.match(await page.locator('.dashboard-goal-card').innerText(),/当前 ¥ 100.00/);
  };
  await assertExclusions();await button('上个月').click();await ready();await assertExclusions();
  await page.reload();await ready();await assertExclusions();
  account='another-reader';await page.reload();await ready();
  assert.equal(await page.locator('.dashboard-exclusion-summary').count(),0);
  assert.equal(dashboardRequests().at(-1).params.has('excludeSam'),false);
  account='fixture-user';await page.reload();await ready();await assertExclusions();
  await page.setViewportSize({width:390,height:844});await button('筛选设置').click();
  assert.equal(await sam.isChecked(),true);
  assert.equal(await dialog.locator('.modal-body').evaluate(el=>el.scrollWidth<=el.clientWidth),true);
  await button('删除条件 2').click();await button('保存筛选').click();await ready();
  assert.deepEqual(dashboardRequests().at(-1).params.getAll('excludeCustomerName'),['华南,零售']);
  await button('取消排除山姆').click();await ready();
  assert.equal(dashboardRequests().at(-1).params.has('excludeSam'),false);
  await button('清空排除').click();await ready();await page.reload();await ready();
  assert.equal(await page.locator('.dashboard-exclusion-summary').count(),0);
  assert.equal(dashboardRequests().at(-1).params.has('excludeCustomerName'),false);
  const changeShop=async revision=>{
   orderScopeRevision=revision;
   const next=page.waitForResponse(r=>new URL(r.url()).pathname==='/api/dashboard/sales');
   await page.evaluate(()=>window.dispatchEvent(new Event('focus')));await next;await ready();
  };
  await changeShop(1);
  assert.match(await page.locator('.dashboard-goal-card').innerText(),/已授权店铺/);
  const signer=page.getByRole('combobox',{name:'签单人',exact:true});
  await signer.selectOption('签单人1');await ready();
  assert.equal(dashboardRequests().at(-1).params.get('owner'),'签单人1');
  await changeShop(2);
  assert.equal(dashboardRequests().at(-1).params.get('owner'),'');
  assert.equal(await signer.inputValue(),'');
  assert.doesNotMatch(await signer.textContent(),/签单人1/);
  assert.match(await signer.textContent(),/签单人2/);
  checks.push('shop-reassignment-drops-cache-and-owner-filter');
  assert.equal(requests.filter(r=>r.method!=='GET'&&r.path!=='dashboard/targets').length,0);
  checks.push('local-exclusions-cancel-save-reload-account-scope-mobile-clear');
  const notice=page.locator('.dashboard-fulfillment-exceptions');
  assert.equal(await notice.count(),0);
  reminders=[{orderId:'N2612110016',customer:'测试家居商业管理有限公司',approvalStatus:'CANCELED',
   erpStatus:'PARTIAL',nativeStatus:'Sent',soId:'N2612110016',outstanding:'2180.00',fulfillmentWarning:'重复的长提示'}];
  await button('刷新数据').click();await ready();
  assert.match(await notice.innerText(),/已有出库，审批已撤回/);
  assert.doesNotMatch(await notice.innerText(),/待收|2,180|重复的长提示/);
  assert.equal((await notice.innerText()).match(/N2612110016/g).length,1);
  await page.setViewportSize({width:390,height:844});
  assert(await notice.evaluate(el=>el.scrollWidth<=el.clientWidth));
  reminders.push({orderId:'cancelled',customer:'客户乙',reviewReason:'已取消，收款需核对'});
  await button('刷新数据').click();await ready();
  assert.equal(await notice.locator('summary').innerText(),'2 笔订单待核对');
  assert.equal(await notice.locator('li').first().isVisible(),false);
  await notice.locator('summary').click();
  assert.equal(await notice.locator('li').count(),2);
  assert.match(await notice.innerText(),/已取消，收款需核对/);
  assert(await notice.evaluate(el=>el.scrollWidth<=el.clientWidth));
  checks.push('compact-order-reminders');
 }
 assert.deepEqual(pageErrors,[]);assert.deepEqual(unexpected,[]);assert.deepEqual(external,[]);
 if(strict)checks.push('real-strict-mode-mount-cleanup-recovers');
 const output={passed:true,strict,version:compare?'baseline':'optimized',scope:'Local synthetic GETs plus one local target save; no production business access',latency,checks,timings,
  requests:dashboardRequests().length,abortedReads:dashboardRequests().filter(r=>r.aborted).length,pageErrors:pageErrors.length,unexpected:unexpected.length,external:external.length};
 if(process.env.UI_DASHBOARD_REPORT)await writeFile(process.env.UI_DASHBOARD_REPORT,JSON.stringify(output,null,2));console.log(JSON.stringify(output,null,2));
}finally{await browser?.close();await server.close()}
