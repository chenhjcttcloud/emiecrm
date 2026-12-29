// Synthetic single-shop session. All writes and external requests are blocked.
import assert from 'node:assert/strict';
import {createServer} from 'vite';
const {chromium}=await import(process.env.PLAYWRIGHT_MODULE||'playwright-core');
const orders=['N2612150001','N2612150002'].map(id=>({id,type:'销售订单',customerId:'c',customer:'测试客户',owner:'销售甲',
  created:'2026-12-15',status:'已批准',total:20,paid:0,items:[{product:'p',qty:1,price:20}],approvalDraft:{shopId:'11'}}));
const state={revision:1,orders,customers:[{id:'c',name:'测试客户',owner:'销售甲',balance:0}],products:[{id:'p',name:'商品',price:20}]};
const me={name:'seller',role:'销售',displayName:'销售甲',permissions:['business.read','business.write','payment.write'],
  orderScopeEnabled:true,shopRestricted:true,orderScopeRevision:1,orderShops:[{id:'11',name:'一店'}]};
const path='feishu/receipt-approvals';
const mock={
  status:{setup:true,loginRequired:true,testMode:true},'auth/feishu/config':{enabled:false},me,state,
  'orders/list':{displayOnly:true,revision:1,rows:orders,total:2,page:1,pageSize:20,shipments:{},
    summary:{orderCount:2,pendingCount:0,total:'40.00'},options:{customers:['测试客户'],owners:['销售甲'],statuses:['已批准']}},
  'jst/config':{configured:true,environment:'sandbox',uploadsEnabled:false},'system/payment-methods':[{name:'银行转账',status:'启用'}],
  'feishu/approvals/config':{enabled:false},'tax-transfers/config':{enabled:false},
  [path+'/config']:{enabled:true,canSubmit:true},[path]:{rows:[],blockedOrderIds:[orders[0].id]},
};
const server=await createServer({configFile:false,envFile:false,logLevel:'error',server:{host:'127.0.0.1',port:0,hmr:false}});
let browser;
try{
  await server.listen();
  const origin=new URL(server.resolvedUrls.local[0]).origin;
  browser=await chromium.launch({headless:true,executablePath:process.env.UI_BROWSER_EXECUTABLE});
  const page=await browser.newPage({serviceWorkers:'block',viewport:{width:1440,height:1100}});
  page.setDefaultTimeout(5000);
  const errors=[];
  page.on('pageerror',error=>errors.push(error.message));
  await page.addInitScript(()=>sessionStorage.setItem('crm-token','fixture'));
  await page.route('**/*',route=>{
    const req=route.request(),url=new URL(req.url());
    if(url.origin!==origin)return route.abort();
    if(req.method()!=='GET'){errors.push(req.method()+' '+url.pathname);return route.abort()}
    if(!url.pathname.startsWith('/api/'))return route.continue();
    const key=url.pathname.slice(5);
    if(key===path&&url.searchParams.get('includeReservations')!=='true')errors.push('missing includeReservations');
    return route.fulfill({json:mock[key]??[]});
  });
  await page.goto(origin+'/#sales-orders');
  const actions=i=>page.getByRole('button',{name:new RegExp('订单 '+orders[i].id+' 的操作')});
  await actions(0).click();
  const menu=page.getByRole('group',{name:'订单操作',exact:true});
  assert.equal(await menu.getByRole('button',{name:'收款审批中'}).isDisabled(),true);
  assert.equal(await menu.getByRole('button',{name:'查看收款审批'}).count(),0);
  await page.keyboard.press('Escape');
  await actions(1).click();
  await menu.getByRole('button',{name:'登记收款'}).click();
  const choice=i=>page.getByRole('checkbox',{name:'选择订单 '+orders[i].id});
  assert.equal(await choice(0).isDisabled(),true);
  assert.equal(await choice(1).isChecked(),true);
  assert.equal(await choice(1).isEnabled(),true);
  // A concurrent reservation must block submission without trapping the current selection.
  mock[path]={rows:[],blockedOrderIds:orders.map(order=>order.id)};
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')));
  const alert=page.getByText(/所选订单已有收款审批在处理/);
  await alert.waitFor();
  await choice(1).uncheck();
  assert.equal(await choice(1).isDisabled(),true);
  mock[path]=[]; // Older servers return a plain array. Release after the balance refresh.
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')));
  await page.waitForFunction(()=>[...document.querySelectorAll('.receipt-order-choice input')].filter(el=>!el.disabled).length===2);
  assert.deepEqual(errors,[]);
  console.log('跨店收款占用、正常收款入口、表单内并发占用、旧格式与解锁刷新验证通过');
}finally{
  await browser?.close();
  await server.close();
}
