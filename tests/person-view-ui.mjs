// Use synthetic accounts with either Vite or a built frontend. Intercept all API calls.
import assert from 'node:assert/strict';
import {createServer} from 'vite';

const {chromium}=await import(process.env.PLAYWRIGHT_MODULE||'playwright-core');
const admin={name:'admin',displayName:'普通管理员',role:'管理员',permissions:['business.read','system.manage']};
const developer={...admin,name:'developer',displayName:'开发人员',canSwitchView:true};
const sales={name:'销售账号甲',displayName:'测试小林',role:'销售',department:'华南一部',
  permissions:['business.read'],shopRestricted:true,orderScopeEnabled:true};
const empty={name:'无模块账号',displayName:'测试小何',role:'访客',department:'办公室',permissions:[]};
const targets=[sales,empty];
const directory=targets.map(({name,displayName,role,department})=>({name,displayName,role,department}));
const mock={
  status:{setup:true,loginRequired:true,testMode:true},'auth/feishu/config':{enabled:false},
  'jst/config':{configured:false,environment:'sandbox'},'jst/credit-shipping-options':{enabled:false},
  'feishu/approvals/config':{enabled:false},'feishu/receipt-approvals/config':{enabled:false},
};
function orderPage(user){
  const order={id:user===sales?'N2612160002':'N2612160001',type:'销售订单',owner:user.displayName,
    customer:user===sales?'销售视角客户':'管理员视角客户',status:'草稿',total:10,paid:0,created:'2026-12-16'};
  return {displayOnly:true,revision:1,rows:[order],total:1,page:1,pageSize:15,shipments:{},
    summary:{orderCount:1,pendingCount:0,total:'10.00'},options:{customers:[],owners:[],statuses:[]}};
}

const server=process.env.PERSON_UI_ORIGIN?null:await createServer({configFile:false,envFile:false,logLevel:'error',
  server:{host:'127.0.0.1',port:0,hmr:false}});
const errors=[];
let revoked=false;
let directoryReads=0,directoryFailure=0;
let browser;
try{
  await server?.listen();
  const origin=process.env.PERSON_UI_ORIGIN||new URL(server.resolvedUrls.local[0]).origin;
  browser=await chromium.launch({headless:true,executablePath:process.env.UI_BROWSER_EXECUTABLE});
  async function signedIn(owner){
    const context=await browser.newContext({serviceWorkers:'block',viewport:{width:1440,height:900}});
    const page=await context.newPage();
    page.setDefaultTimeout(8000);
    page.on('pageerror',error=>errors.push(error.message));
    const token='fixture-'+owner.name;
    await page.route('**/*',route=>{
      const req=route.request(),url=new URL(req.url());
      function reject(message){errors.push(message);return route.fulfill({status:403,json:{error:message}})}
      if(url.origin!==origin)return route.abort();
      if(req.method()!=='GET')return reject(req.method()+' '+url.pathname);
      if(url.pathname==='/fixture')return route.fulfill({contentType:'text/html',body:'<!doctype html>'});
      if(!url.pathname.startsWith('/api/'))return route.continue();
      const path=url.pathname.slice(5),headers=req.headers(),view=headers['x-crm-view-as'];
      if(headers.authorization!=='Bearer '+token)return reject('登录令牌变化 '+path);
      if(owner!==developer&&(view||path==='auth/view-users'))return reject('普通管理员请求切换视角');
      const user=view?targets.find(item=>encodeURIComponent(item.name)===view):owner;
      if(!user)return reject('视角请求头无效 '+path);
      if(path==='auth/view-users'){
        directoryReads++;
        if(directoryFailure)return route.fulfill({status:directoryFailure,json:{error:'刷新失败'}});
        return route.fulfill({json:directory});
      }
      if(path==='me'&&view&&revoked)return route.fulfill({status:403,json:{error:'人员已停用'}});
      if(path==='me')return route.fulfill({json:{...user,canSwitchView:owner===developer,viewingAs:user!==owner}});
      if(path==='dashboard/divisions'&&user===empty)return route.fulfill({json:{generatedAt:new Date().toISOString(),
        divisions:['国内事业部','海外事业部'].map(department=>({department,amount:'200.00',achievedAmount:'100.00'}))}});
      if(path==='orders/list'){
        if(user===empty)return reject('无模块用户请求订单');
        return route.fulfill({json:orderPage(user)});
      }
      return route.fulfill({json:mock[path]??[]});
    });
    // Seed the actual login once so a reload must preserve it itself.
    await page.goto(origin+'/fixture');
    await page.evaluate(value=>sessionStorage.setItem('crm-token',value),token);
    await page.goto(origin+'/#sales-orders');
    await page.getByText('管理员视角客户',{exact:true}).waitFor();
    return page;
  }
  const switcher=page=>page.getByRole('button',{name:'切换人员视角',exact:true});
  const ordinary=await signedIn(admin);
  assert.equal(await switcher(ordinary).count(),0);
  await ordinary.close();

  const page=await signedIn(developer);
  const system=page.getByRole('navigation').getByRole('button',{name:'系统管理'});
  const back=page.getByRole('button',{name:'返回本人',exact:true});
  const search=page.getByPlaceholder('搜索姓名、部门或角色');
  const candidate=user=>page.getByRole('button',{name:new RegExp(user.displayName)});
  const ownRow=page.getByText('管理员视角客户',{exact:true});
  const salesRow=page.getByText('销售视角客户',{exact:true});
  async function assertSales(){
    await salesRow.waitFor();
    await back.waitFor();
    assert.match(await page.locator('.topbar').innerText(),/只读/);
    assert.equal(await system.count(),0);
    assert.equal(await ownRow.count(),0);
    assert.equal(await page.evaluate(()=>sessionStorage.getItem('crm-token')),'fixture-developer');
  }
  async function returnToOwner(){
    await back.click();
    await system.waitFor();
    if(new URL(page.url()).hash==='#dashboard-sales')await page.getByRole('button',{name:'订单管理',exact:true}).click();
    await ownRow.waitFor();
    assert.equal(await salesRow.count(),0);
    assert.equal(await back.count(),0);
  }
  await system.waitFor();
  assert.equal(directoryReads,0);
  await switcher(page).click();
  await candidate(empty).waitFor();
  const dialog=page.getByRole('dialog',{name:'切换人员视角'});
  const manual=dialog.getByRole('button',{name:'刷新人员名单'});
  await dialog.getByText('可切换 2 人',{exact:true}).waitFor();
  await page.setViewportSize({width:375,height:720});
  const added={name:'another',displayName:'新同事',department:'运营部',role:'销售'};
  await search.fill(added.displayName);
  directory.push(added);
  await candidate(added).waitFor({timeout:14000});
  assert.equal(await search.inputValue(),added.displayName);
  await dialog.getByText('可切换 3 人 · 匹配 1 人').waitFor();
  assert.ok(await dialog.evaluate(el=>el.scrollWidth<=el.clientWidth));
  added.role='财务';
  await manual.click();
  await candidate(added).getByText(/财务/).waitFor();
  directoryFailure=500;
  await manual.click();
  await dialog.getByRole('alert').waitFor();
  assert.ok(await candidate(added).isVisible());
  directoryFailure=0;
  const other=await page.context().newPage();
  await other.route('**/*',route=>route.fulfill({contentType:'text/html',body:'<!doctype html>'}));
  await other.goto(origin+'/fixture');
  await page.bringToFront();
  await manual.click();
  await dialog.getByRole('alert').waitFor({state:'hidden'});
  await dialog.getByText('可切换 3 人 · 匹配 1 人').waitFor();
  directory.pop();
  await other.evaluate(()=>{
    const channel=new BroadcastChannel('crm-person-directory');
    channel.postMessage('changed');
    channel.close();
  });
  await dialog.getByText('可切换 2 人 · 匹配 0 人').waitFor({timeout:3000});
  await other.close();
  assert.equal(await search.inputValue(),added.displayName);
  directoryFailure=403;
  await manual.click();
  await dialog.getByRole('alert').waitFor();
  assert.equal(await dialog.locator('.person-view-option').count(),0);
  directoryFailure=0;
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')));
  await dialog.getByText('可切换 2 人 · 匹配 0 人').waitFor();
  await dialog.getByRole('button',{name:'关闭'}).click();
  await dialog.waitFor({state:'hidden'});
  const closedReads=directoryReads;
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')));
  await page.setViewportSize({width:1440,height:900});
  await switcher(page).click();
  await candidate(empty).waitFor();
  assert.equal(directoryReads,closedReads+1);
  assert.equal(await search.inputValue(),'');
  await search.fill(sales.department);
  await candidate(empty).waitFor({state:'hidden'});
  await candidate(sales).click();
  await assertSales();
  await page.reload();
  await assertSales();
  revoked=true;
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')));
  await page.getByRole('heading',{name:'人员视角不可用'}).waitFor();
  assert.equal(await ownRow.count(),0);
  assert.equal(await salesRow.count(),0);
  await returnToOwner();
  revoked=false;

  await switcher(page).click();
  await search.fill(empty.displayName);
  await candidate(empty).click();
  await page.getByRole('heading',{name:'国内事业部'}).waitFor();
  await page.getByRole('heading',{name:'海外事业部'}).waitFor();
  assert.equal(await page.getByLabel('签单人',{exact:true}).count(),0);
  assert.equal(await ownRow.count(),0);
  await returnToOwner();
  assert.deepEqual(errors,[]);
  console.log('PASS: person directory polling, manual refresh, cross-tab changes, focus, search, mobile, revocation and read-only switching');
}finally{
  await browser?.close();
  await server?.close();
}
