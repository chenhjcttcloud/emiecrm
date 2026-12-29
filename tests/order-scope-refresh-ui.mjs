// Isolated Vite + synthetic user. No writes or external connections.
import assert from 'node:assert/strict';
import {createServer} from 'vite';
import {fixtureEditorContext} from './order-editor-fixture.mjs';

const {chromium}=await import(process.env.PLAYWRIGHT_MODULE||'playwright-core');
const state={revision:1,orders:[],customers:[{id:'c1',name:'测试客户',owner:'销售甲'}],products:[]};
const me={name:'seller',role:'销售',displayName:'销售甲',permissions:['business.read','business.write'],
  orderScopeEnabled:true,shopRestricted:true,orderScopeRevision:18,orderAssignmentKey:'visible-A',
  orderShops:[{id:'11',name:'一店'},{id:'22',name:'二店'}]};
const mock={
  status:{setup:true,loginRequired:true,testMode:true},'auth/feishu/config':{enabled:false},me,state,
  'orders/list':{displayOnly:true,revision:1,rows:[],total:0,page:1,pageSize:20,shipments:{},
    summary:{orderCount:0,pendingCount:0,total:'0.00'},options:{customers:[],owners:[],statuses:[]}},
  'orders/editor-context':fixtureEditorContext(state),
  'jst/config':{configured:true,environment:'sandbox',uploadsEnabled:false},
  'jst/credit-shipping-options':{enabled:false,mode:'CREDIT',shops:[],warehouses:[]},
  'feishu/approvals/config':{enabled:false},'feishu/receipt-approvals/config':{enabled:false},
  'tax-transfers/config':{enabled:false},
};
const server=await createServer({configFile:false,envFile:false,logLevel:'error',
  server:{host:'127.0.0.1',port:0,hmr:false}});
let browser;
try{
  await server.listen();
  const origin=new URL(server.resolvedUrls.local[0]).origin;
  browser=await chromium.launch({headless:true,executablePath:process.env.UI_BROWSER_EXECUTABLE});
  const page=await browser.newPage({serviceWorkers:'block',viewport:{width:1440,height:1100}});
  page.setDefaultTimeout(7000);
  const errors=[];
  page.on('pageerror',error=>errors.push(error.message));
  await page.addInitScript(()=>sessionStorage.setItem('crm-token','fixture'));
  await page.route('**/*',route=>{
    const req=route.request(),url=new URL(req.url());
    if(url.origin!==origin)return route.abort();
    if(req.method()!=='GET'){errors.push(req.method()+' '+url.pathname);return route.abort()}
    if(!url.pathname.startsWith('/api/'))return route.continue();
    return route.fulfill({json:mock[url.pathname.slice(5)]??[]});
  });
  await page.goto(origin+'/#sales-orders');
  const open=page.getByRole('button',{name:'新建销售订单',exact:true});
  const form=page.getByRole('dialog').filter({has:page.getByRole('heading',{name:'新建订单',exact:true})});
  const note=form.getByLabel('备注',{exact:true});
  async function refresh(changes){
    me.orderScopeRevision++;
    me.displayName='用户'+me.orderScopeRevision;
    Object.assign(me,changes);
    await page.evaluate(()=>window.dispatchEvent(new Event('focus')));
    await page.locator('.current-user').getByText(me.displayName).waitFor();
  }
  await open.click();
  await note.fill('未保存的订单备注');
  await refresh({});
  assert.equal(await note.inputValue(),'未保存的订单备注');
  await refresh({orderAssignmentKey:'visible-B'});
  await form.waitFor({state:'detached'});
  await open.click();
  await note.fill('待撤权表单');
  await refresh({orderShops:[me.orderShops[0]]});
  await form.waitFor({state:'detached'});

  const tax={id:'N2612150001',type:'销售订单',taxDeclaration:true,owner:'销售甲',customerId:'c1',
    customer:'测试客户',status:'已批准',total:10,paid:0,items:[],note:'模拟退税订单',created:'2026-12-15'};
  state.orders=[tax];
  Object.assign(mock['orders/list'],{rows:[tax],total:1,summary:{orderCount:1,pendingCount:0,total:'10.00'}});
  await refresh({role:'财务',permissions:['business.read','business.write','payment.write'],
    shopRestricted:false,canDeclareOverseasTax:false,canViewOverseasTax:true});
  await page.getByRole('button',{name:'订单 '+tax.id+' 的操作'}).click();
  const menu=page.getByRole('group',{name:'订单操作',exact:true});
  await menu.waitFor();
  assert.deepEqual(await menu.getByRole('button').allTextContents(),['查看详情']);
  await menu.getByRole('button',{name:'查看详情'}).click();
  const details=page.getByRole('dialog',{name:'订单详情'});
  await details.getByText(/海外退税订单仅供财务查看/).waitFor();
  assert.equal(await details.getByRole('button',{name:/提交|审批|重试|转交|收款|修改/}).count(),0);
  state.orders=[];
  Object.assign(mock['orders/list'],{rows:[],total:0,summary:{orderCount:0,pendingCount:0,total:'0.00'}});
  await refresh({shopRestricted:true,canViewOverseasTax:false});
  await details.waitFor({state:'detached'});
  assert.equal(await page.getByText(tax.id,{exact:true}).count(),0);
  assert.deepEqual(errors,[]);
  console.log('无关权限变动保留录单表单，财务退税只读，手工归属及权限变更刷新工作区');
}finally{
  await browser?.close();
  await server.close();
}
