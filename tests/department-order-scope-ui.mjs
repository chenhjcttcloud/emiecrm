// Browser regression with synthetic accounts, stores, and a versioned settings endpoint.
// PLAYWRIGHT_MODULE=/path/to/playwright/index.mjs UI_BROWSER_EXECUTABLE=/path/to/chrome node tests/department-order-scope-ui.mjs
import assert from 'node:assert/strict';
import {createServer} from 'vite';
const {chromium}=await import(process.env.PLAYWRIGHT_MODULE||'playwright-core');
const users=[
  ['u1','销售甲','销售','a'],['u2','销售乙','销售','a'],['u3','负责人','销售','a'],
  ['admin','系统管理员','管理员','a'],['finance','财务甲','财务',null],
].map(([name,displayName,role,departmentId])=>({name,displayName,role,departmentId,status:'启用'}));
const shops=[{id:'1',name:'一店'},{id:'2',name:'二店'},{id:'99',name:'其他店'}];
let scope={enabled:false,environment:'sandbox',revision:5,departments:[{departmentId:'b',shops:[shops[2]]}],members:[]};
let admin=true,unavailable=false,conflict=false,loads=0;
const orders=Array.from({length:31},(_,i)=>({id:'id'+i,orderNumber:'N'+(101+i),owner:'销售甲',
  customer:i<2?'同名客户':'合成客户',created:'2026-12-15',type:'销售订单',shopId:'',etag:'v'+i}));
const fixture={
  'status':{setup:true,loginRequired:true,testMode:true},'auth/feishu/config':{enabled:false},
  'me':{name:'admin',displayName:'系统管理员',role:'管理员',permissions:['system.manage']},
  'system/users':users,'system/roles':[],'system/departments':[
    {id:'a',name:'首个部门',members:4,status:'启用'},{id:'b',name:'其他部门',members:0,status:'启用'},
  ],
};
const server=await createServer({configFile:false,logLevel:'error',server:{host:'127.0.0.1',port:0}});
const errors=[];
let browser;
try {
  await server.listen();
  const origin=new URL(server.resolvedUrls.local[0]).origin;
  browser=await chromium.launch({headless:true,executablePath:process.env.UI_BROWSER_EXECUTABLE});
  const page=await browser.newPage({serviceWorkers:'block',viewport:{width:1320,height:930}});
  page.setDefaultTimeout(7000);
  page.on('pageerror',error=>errors.push(error.message));
  await page.addInitScript(()=>sessionStorage.setItem('crm-token','department-fixture'));
  await page.route('**/*',route=>{
    const req=route.request(),url=new URL(req.url());
    if(url.origin!==origin)return route.abort();
    if(!url.pathname.startsWith('/api/'))return route.continue();
    const key=url.pathname.slice(5);
    const reply=(json,status=200)=>route.fulfill({json,status});
    if(key==='system/order-scope'){
      if(req.method()==='GET'){loads++;return reply(scope)}
      const body=req.postDataJSON();
      if(conflict||body.revision!==scope.revision)return reply({error:'已变化'},409);
      scope={...body,revision:body.revision+1};return reply(scope);
    }
    if(key==='system/order-scope/orders'){
      if(req.method()==='GET'){
        const params=url.searchParams,pageSize=Number(params.get('pageSize')),page=Number(params.get('page'));
        const matching=orders.filter(row=>Boolean(row.shopId)===(params.get('filter')==='manual')
          &&(row.customer+row.orderNumber).includes(params.get('q')));
        return reply({revision:scope.revision,pageSize,page,total:matching.length,unassigned:orders.filter(r=>!r.shopId).length,
          rows:matching.slice((page-1)*pageSize,page*pageSize)});
      }
      const body=req.postDataJSON();
      const batch=body.orders.map(({id,etag})=>orders.find(row=>row.id===id&&row.etag===etag));
      if(conflict||body.revision!==scope.revision||batch.includes(undefined))return reply({error:'已变化'},409);
      for(const row of batch)row.shopId=body.shopId;
      return reply({revision:++scope.revision});
    }
    if(key==='system/meta')return reply({permissions:[],loginRequired:true,canManageOrderScope:admin});
    if(key==='system/order-scope/shops')return unavailable?reply({error:'店铺暂时离线'},503):reply(shops);
    if(Object.hasOwn(fixture,key)&&req.method()==='GET')return reply(fixture[key]);
    errors.push(req.method()+' '+key);return reply({},404);
  });
  const role=(type,name)=>page.getByRole(type,{name,exact:true});
  const click=name=>role('button',name).click();
  const entry=page.getByRole('row').filter({hasText:'首个部门'}).getByRole('button',{name:'权限设置'});
  await page.goto(origin+'/#sys-departments');
  await entry.click();
  assert(await role('button','添加店铺 其他店 99').isDisabled());
  assert(await role('combobox','系统管理员 的订单范围').isDisabled());
  await click('添加店铺 一店 1');await click('添加店铺 二店 2');
  await role('combobox','销售甲 的订单范围').selectOption('selected');
  await click('保存权限');
  await page.getByText(/请为 销售甲/).waitFor();
  await role('checkbox','销售甲 授权 一店 1').check();
  await role('combobox','销售乙 的订单范围').selectOption('selected');
  await role('checkbox','销售乙 授权 一店 1').check();
  await role('checkbox','销售乙 授权 二店 2').check();
  await role('combobox','负责人 的订单范围').selectOption('department');
  await click('保存权限');
  await page.getByRole('dialog').waitFor({state:'detached'});
  assert.equal(scope.enabled,false);
  assert.deepEqual(scope.members.map(m=>[m.name,m.mode,m.shopIds]),[['u1','selected',['1']],['u2','selected',['1','2']],['u3','department',[]]]);
  await click('未分配部门的成员（1）');
  assert.equal(await role('combobox','财务甲 的订单范围').locator('option').count(),2);
  await role('combobox','财务甲 的订单范围').selectOption('company');
  await click('保存权限');await page.getByRole('dialog').waitFor({state:'detached'});
  assert.equal(scope.members.at(-1).mode,'company');
  await click('核对订单归属');
  await click('下一页');
  await role('checkbox','选择订单 N131').check();
  await role('searchbox','搜索待核对订单').fill('同名客户');
  await click('搜索');
  await role('checkbox','选择订单 N101').waitFor();
  assert.equal(await page.getByRole('checkbox',{checked:true}).count(),0);
  await role('checkbox','选择本页全部订单').check();
  await role('combobox','指定归属店铺').selectOption('1');
  await click('保存订单归属');
  await page.getByText('已设置 2 笔订单的手动归属').waitFor();
  assert.deepEqual(orders.filter(o=>o.shopId).map(o=>o.orderNumber),['N101','N102']);
  await click('已手动分配');
  await role('checkbox','选择订单 N101').check();
  await role('combobox','指定归属店铺').selectOption('2');
  await click('保存订单归属');
  await page.getByText('已设置 1 笔订单的手动归属').waitFor();
  assert.equal(orders[0].shopId,'2');
  await role('checkbox','选择订单 N102').check();
  await role('combobox','指定归属店铺').selectOption('remove');
  await click('确认移除归属');
  await page.getByText('已移除 1 笔订单的手动归属').waitFor();
  assert.equal(orders[1].shopId,'');
  conflict=true;
  await role('checkbox','选择订单 N101').check();
  await role('combobox','指定归属店铺').selectOption('1');
  await click('保存订单归属');
  await role('button','刷新并重新核对').waitFor();
  assert(await role('button','保存订单归属').isDisabled());
  assert.equal(orders[0].shopId,'2');
  await click('关闭');conflict=false;
  await click('启用订单权限限制');await click('确认启用');await role('button','关闭订单权限限制').waitFor();
  assert.equal(scope.enabled,true);
  await click('关闭订单权限限制');await click('取消');
  assert.equal(scope.enabled,true);
  unavailable=true;conflict=true;
  await page.setViewportSize({width:390,height:800});
  await entry.click();
  await page.getByText(/店铺暂时离线/).waitFor();
  assert.equal(await page.locator('.order-scope-modal .modal-body').evaluate(el=>el.scrollWidth<=el.clientWidth),true);
  await click('手动添加店铺');await page.getByLabel('店铺编号',{exact:true}).fill('0');
  await page.getByLabel('店铺名称',{exact:true}).fill('线下');
  await click('添加到部门');await click('保存权限');
  await role('button','放弃草稿并重新加载').waitFor();
  assert(await role('button','保存权限').isDisabled());
  assert(await role('button','移除店铺 线下 0').isVisible());
  await click('放弃草稿并重新加载');await entry.waitFor();
  await entry.click();assert.equal(await role('button','移除店铺 线下 0').count(),0);
  await click('取消');await click('关闭订单权限限制');conflict=false;await click('确认关闭');
  await role('button','启用订单权限限制').waitFor();assert.equal(scope.enabled,false);
  const before=loads;admin=false;
  await page.reload();await page.getByText('首个部门',{exact:true}).waitFor();
  assert.equal(await entry.count(),0);assert.equal(loads,before);assert.deepEqual(errors,[]);
  console.log('部门订单权限前端验证通过');
} finally {
  await browser?.close();await server.close();
}
