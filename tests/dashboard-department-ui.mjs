// Isolated Vite fixture. Only GET requests for the active user's dashboard and targets are permitted.
import assert from 'node:assert/strict';
import {createServer} from 'vite';

const {chromium}=await import(process.env.PLAYWRIGHT_MODULE||'playwright-core');
const subscriptions=new Set();
const server=await createServer({configFile:false,envFile:false,logLevel:'error',server:{host:'127.0.0.1',port:0,hmr:false},
  plugins:[{name:'targets-update-fixture',configureServer({middlewares}){
    middlewares.use('/api/sales/targets/updates',(_req,res)=>{
      subscriptions.add(res);
      res.on('close',()=>subscriptions.delete(res));
      res.writeHead(200,{'Content-Type':'text/event-stream','X-Content-Type-Options':'nosniff'});
      res.write('data:ready\n\n');
    });
  }}]});
const me={name:'fixture',displayName:'小王',role:'销售',permissions:['dashboard.read'],departmentId:'east',shopRestricted:true};
const east={id:'east',name:'华东销售部'},west={id:'west',name:'西部销售部'};
const people=[{owner:'小王',amount:'25000.01'},{owner:'小林',amount:'50000.00'},{owner:'小李',amount:'0.00'},{owner:'小韩',amount:null}];
const errors=[],reads=[];
let linActuals={orderAmount:'0.00',settledAmount:'0.00',remaining:'50000.00'};
let browser;
try{
  await server.listen();
  const origin=new URL(server.resolvedUrls.local[0]).origin;
  browser=await chromium.launch({headless:true,executablePath:process.env.UI_BROWSER_EXECUTABLE});
  const page=await browser.newPage({serviceWorkers:'block',viewport:{width:1440,height:990}});
  page.setDefaultTimeout(6000);
  await page.clock.install();
  page.on('pageerror',err=>errors.push(err.message));
  await page.addInitScript(()=>sessionStorage.setItem('crm-token','department-fixture'));
  await page.route('**/*',route=>{
    const request=route.request(),url=new URL(request.url());
    if(url.origin!==origin||request.method()!=='GET'){errors.push(request.url());return route.abort()}
    if(!url.pathname.startsWith('/api/')||url.pathname==='/api/sales/targets/updates')return route.continue();
    const key=url.pathname.slice(5),month=url.searchParams.get('month');
    const send=json=>route.fulfill({json});
    reads.push({key,month});
    if(key==='status')return send({setup:true,loginRequired:true,testMode:true});
    if(key==='auth/feishu/config')return send({enabled:false});
    if(key==='me')return send(me);
    const divisions=[{department:'国内事业部',amount:'100000.00',achievedAmount:'124560.00'},
      {department:'海外事业部',amount:'80000.00',achievedAmount:'45500.00'}];
    if(key==='dashboard/divisions'){
      assert.deepEqual([...url.searchParams.keys()],['month']);
      return send({month,divisions,generatedAt:new Date().toISOString()});
    }
    const department=me.departmentId==='east'?east:west;
    const members=department===east?people:[people[0],{owner:'小陈',amount:'100.00'}];
    if(key==='dashboard/sales')return send({
      month,divisions,shopRestricted:true,summary:{orderCount:0},target:{source:'restricted',amount:null},targetApplicable:false,
      departmentTarget:{departmentId:department.id,department:department.name,amount:department===east?'75000.01':'25100.01',
        personCount:department===east?3:2,rows:members},
      daily:[],orders:[],advanceReceipts:[],options:{owners:[],customers:[]},generatedAt:new Date().toISOString()
    });
    if(key==='sales/targets'){
      if(!me.permissions.includes('business.read'))return route.fulfill({status:403,json:{error:'无权查看人员目标'}});
      const rows=me.departmentId?members.map(person=>({...person,departmentId:department.id,department:department.name,
        departmentStatus:'assigned',orderAmount:'0.00',settledAmount:'0.00',remaining:person.amount,...(person.owner==='小林'?linActuals:{})})):[];
      return send({month,departmentOnly:true,shopRestricted:true,departmentStatus:me.departmentId?undefined:'unassigned',
        rows,options:{owners:rows.map(row=>row.owner),departments:me.departmentId?[department]:[]},scope:{mode:'department'}});
    }
    errors.push(key);return route.abort();
  });
  const refresh=async changes=>{
    Object.assign(me,changes);
    await page.evaluate(()=>window.dispatchEvent(new Event('focus')));
  };
  const goal=page.locator('.dashboard-department-target');
  await page.goto(origin+'/#dashboard-sales');
  await goal.waitFor();
  const cards=page.locator('.dashboard-divisions article');
  assert.equal(await cards.count(),2);
  assert.match(await cards.first().innerText(),/国内事业部[\s\S]*124.6%[\s\S]*124,560.00/);
  assert.match(await cards.last().innerText(),/海外事业部[\s\S]*56.9%[\s\S]*45,500.00/);
  assert.match(await goal.innerText(),/华东销售部[\s\S]*75,000\.01[\s\S]*25,000\.01/);
  await goal.locator('summary').click();
  assert.match(await goal.locator('dl').innerText(),/小林[\s\S]*50,000\.00[\s\S]*小李[\s\S]*0\.00[\s\S]*小韩[\s\S]*未设置/);
  assert.equal(await page.getByText('查看人员目标',{exact:true}).count(),0);
  assert.equal(reads.some(r=>r.key==='sales/targets'),false);
  const screenshot=async name=>{if(process.env.UI_GOALS_PREVIEWS)await page.screenshot({path:process.env.UI_GOALS_PREVIEWS+'/'+name+'.png'})};
  await screenshot('dashboard');
  await page.setViewportSize({width:390,height:844});
  assert.equal(await goal.evaluate(el=>el.scrollWidth<=el.clientWidth&&el.getBoundingClientRect().right<=innerWidth),true);
  await screenshot('mobile');
  await page.setViewportSize({width:1440,height:990});
  await refresh({departmentId:'west'});
  await goal.getByText('西部销售部').waitFor();
  assert.doesNotMatch(await goal.textContent(),/华东销售部|小林|75,000/);
  await refresh({departmentId:'east',permissions:['dashboard.read','business.read']});
  await goal.getByText('华东销售部').waitFor();
  await page.getByRole('button',{name:'上个月'}).click();
  await goal.waitFor();
  const month=await page.getByLabel('统计月份',{exact:true}).inputValue();
  let personnelReads=0;
  const caughtUp=page.waitForResponse(response=>response.url().includes('/api/sales/targets?')&&response.ok()&&++personnelReads===2);
  const connected=page.waitForResponse(response=>response.url().endsWith('/api/sales/targets/updates')&&response.ok());
  await page.getByRole('button',{name:'查看人员目标'}).click();
  await Promise.all([connected,caughtUp]);
  const rollup=page.locator('.sales-target-rollup');
  await rollup.waitFor();
  assert.equal(reads.filter(r=>r.key==='sales/targets').at(-1).month,month);
  assert.equal(await page.getByLabel('销售人员部门').count(),0);
  assert.equal(await page.getByRole('button',{name:/编辑|设置目标/}).count(),0);
  assert.equal(await page.locator('.sales-target-table tbody tr').count(),4);
  assert.match(await rollup.innerText(),/华东销售部[\s\S]*部门总目标[\s\S]*75,000\.01[\s\S]*我的目标[\s\S]*25,000\.01/);
  await screenshot('personnel');
  await page.getByLabel('搜索销售人员').fill('小林');
  assert.equal(await page.locator('.sales-target-table tbody tr').count(),1);
  assert.match(await rollup.innerText(),/75,000\.01[\s\S]*25,000\.01[\s\S]*50,000\.00/);
  linActuals={orderAmount:'1200.00',settledAmount:'600.00',remaining:'48800.00'};
  assert.equal(subscriptions.size,1);
  const reportReads=reads.filter(r=>r.key==='sales/targets').length;
  await page.clock.fastForward(60_000);
  assert.equal(reads.filter(r=>r.key==='sales/targets').length,reportReads);
  for(const connection of subscriptions)connection.write('data:changed\n\n');
  const refreshed=page.locator('.sales-target-table tbody tr');
  await refreshed.getByText('¥ 1,200.00',{exact:true}).waitFor();
  assert.match(await refreshed.innerText(),/小林[\s\S]*1,200\.00[\s\S]*600\.00[\s\S]*48,800\.00/);
  assert.equal(await refreshed.count(),1);
  assert.equal(await page.getByLabel('搜索销售人员').inputValue(),'小林');
  assert.equal(reads.filter(r=>r.key==='sales/targets').at(-1).month,month);
  await refresh({departmentId:'',permissions:['business.read']});
  await page.getByText(/尚未归属启用中的部门/).waitFor();
  assert.equal(await rollup.count(),0);
  assert.equal(await page.locator('.sales-target-table tbody tr').count(),0);
  const detailedReads=reads.filter(r=>r.key==='dashboard/sales').length;
  await refresh({permissions:[]});
  await cards.first().waitFor();
  assert.equal(await cards.count(),2);
  assert.equal(await page.locator('.dashboard-top-grid,.dashboard-chart,.dashboard-filter-control,.dashboard-department-target').count(),0);
  await screenshot('shared');
  await page.getByRole('button',{name:'上个月'}).click();
  await cards.first().waitFor();
  assert.equal(reads.filter(r=>r.key==='dashboard/divisions').at(-1).month,await page.getByLabel('统计月份',{exact:true}).inputValue());
  assert.equal(reads.filter(r=>r.key==='dashboard/sales').length,detailedReads);
  await page.setViewportSize({width:390,height:844});
  assert.ok(await cards.evaluateAll(list=>list.every(el=>el.scrollWidth<=el.clientWidth&&el.getBoundingClientRect().right<=innerWidth)));
  await screenshot('shared-mobile');
  assert.deepEqual(errors,[]);
  console.log('部门目标、业绩自动刷新、手机布局、调岗刷新、月份跳转、人员搜索和无部门空状态通过');
}finally{
  for(const connection of subscriptions)connection.end();
  await browser?.close();
  await server.close();
}
