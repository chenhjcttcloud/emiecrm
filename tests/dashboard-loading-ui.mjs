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
let nextDelay=null,failNext=false,permissionRevision=0,targetAmount='10000.00',sequence=0;
const requests=[],pageErrors=[],unexpected=[],external=[],checks=[],timings=[];
const user=()=>({id:'fixture-user',name:'fixture-user',displayName:'合成测试员',role:'管理员',departmentId:'fixture-department',canDeclareOverseasTax:false,
 permissions:['dashboard.read','dashboard.targets.manage','business.read','business.write','system.manage',...(permissionRevision?['payment.write']:[])],generatedAt:sequence});
function report(url,number){
 const month=url.searchParams.get('month');
 return {summary:{orderAmount:String(Number(month.slice(-2))*1000+number)+'.00',orderCount:1,settledCount:0,pendingCount:1,settledAmount:'0.00',advanceReceived:'0.00',outstandingAmount:'100.00',advanceBalance:'0.00'},
 target:{amount:targetAmount,source:'manual',personCount:0},targetApplicable:true,daily:[{date:month+'-01',amount:'100.00',count:1}],orders:[],advanceReceipts:[],options:{owners:[],customers:[]},generatedAt:new Date(1700000000000+number*1000).toISOString(),warnings:[]};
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
  // Reachable race: background /me changes permissions without a parent render.
  // The old dashboard response must trigger a bounded retry under the new scope.
  nextDelay=500;count=dashboardRequests().length;
  await page.getByRole('button',{name:'刷新数据',exact:true}).click();
  while(dashboardRequests().length===count)await sleep(10);
  permissionRevision++;
  const me=page.waitForResponse(r=>new URL(r.url()).pathname==='/api/me');
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')));await me;
  await ready();assert.equal(dashboardRequests().length,count+2,'active stale-scope abort must retry once rather than leave loading stuck');
  assert.equal(await page.getByRole('button',{name:'刷新数据',exact:true}).isDisabled(),false);checks.push('scope-change-during-read-recovers');
 }
 assert.deepEqual(pageErrors,[]);assert.deepEqual(unexpected,[]);assert.deepEqual(external,[]);
 if(strict)checks.push('real-strict-mode-mount-cleanup-recovers');
 const output={passed:true,strict,version:compare?'baseline':'optimized',scope:'Local synthetic GETs plus one local target save; no production business access',latency,checks,timings,
  requests:dashboardRequests().length,abortedReads:dashboardRequests().filter(r=>r.aborted).length,pageErrors:pageErrors.length,unexpected:unexpected.length,external:external.length};
 if(process.env.UI_DASHBOARD_REPORT)await writeFile(process.env.UI_DASHBOARD_REPORT,JSON.stringify(output,null,2));console.log(JSON.stringify(output,null,2));
}finally{await browser?.close();await server.close()}
