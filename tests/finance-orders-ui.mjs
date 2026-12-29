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
const server=process.env.FINANCE_UI_ORIGIN?null:await createServer({configFile:false,envFile:false,logLevel:'error',
  server:{host:'127.0.0.1',port:0,hmr:false}});
let browser;
try{
  await server?.listen();
  const origin=process.env.FINANCE_UI_ORIGIN||new URL(server.resolvedUrls.local[0]).origin;
  browser=await chromium.launch({headless:true,executablePath:process.env.UI_BROWSER_EXECUTABLE});
  const page=await browser.newPage({serviceWorkers:'block',viewport:{width:1440,height:1100}});
  page.setDefaultTimeout(7000);
  const errors=[],types=[],exports=[];
  let orderOnlyMounted=false;
  page.on('pageerror',error=>errors.push(error.message));
  await page.addInitScript(()=>sessionStorage.setItem('crm-token','fixture'));
  await page.route('**/*',route=>{
    const req=route.request(),url=new URL(req.url());
    if(url.origin!==origin)return route.abort();
    if(req.method()!=='GET'){errors.push(req.method()+' '+url.pathname);return route.abort()}
    if(!url.pathname.startsWith('/api/'))return route.continue();
    if(['/api/orders/export.xlsx','/api/sales/items/export.xlsx'].includes(url.pathname)){
      exports.push(url);
      return route.fulfill({contentType:'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',body:'synthetic spreadsheet'});
    }
    if(orderOnlyMounted&&!/^\/api\/(status|auth\/feishu\/config|me|sales\/(items|receipts)|orders\/list|orders\/[^/]+\/detail)$/.test(url.pathname))
      errors.push('Unexpected order-only request '+url.pathname);
    if(url.pathname==='/api/orders/list')types.push(url.searchParams.get('type'));
    return route.fulfill({json:mock[url.pathname.slice(5)]??[]});
  });
  await page.goto(origin+'/#sales-orders');

  const type=page.getByLabel('销售订单类型',{exact:true});
  assert.equal(await type.inputValue(),'销售订单');
  await page.getByRole('button',{name:'新建销售订单',exact:true}).waitFor();
  assert.equal(types[0],'销售订单');
  async function refresh(changes){
    me.orderScopeRevision++;
    me.displayName='用户'+me.orderScopeRevision;
    Object.assign(me,changes);
    await page.evaluate(()=>window.dispatchEvent(new Event('focus')));
    await page.locator('.current-user').getByText(me.displayName).waitFor();
  }
  const tax={id:'N2612150001',type:'销售订单',taxDeclaration:true,owner:'销售甲',customerId:'c1',
    customer:'测试客户',status:'已批准',total:10,paid:0,items:[],note:'模拟退税订单',created:'2026-12-15'};
  const ordinary={...tax,id:'N2612150002',taxDeclaration:false,submitterName:'建单乙',note:'普通订单',items:[{product:'p',qty:1,price:10}]};
  const products=[{id:'p',name:'明细商品'}];
  for(const order of [tax,ordinary])mock['orders/'+order.id+'/detail']={displayOnly:true,order,products};
  Object.assign(mock['orders/list'],{rows:[tax,ordinary],total:2,summary:{orderCount:2,pendingCount:0,total:'20.00'}});
  await refresh({role:'财务',permissions:['order.read'],
    shopRestricted:false,canDeclareOverseasTax:false,canViewOverseasTax:true});
  assert.equal(await type.inputValue(),'all');
  assert.equal(await page.getByRole('button',{name:'新建销售订单'}).count(),0);
  // Focus also wakes the previous sales workspace before /me returns. Check the new workspace in isolation.
  orderOnlyMounted=true;
  await page.goto(origin+'/?finance#customers');
  await page.waitForURL(url=>url.hash==='#sales-orders');
  await page.getByRole('button',{name:'订单 '+tax.id+' 的操作'}).click();
  assert.equal(await type.inputValue(),'all');
  assert.equal(types.at(-1),'all');
  const table=page.locator('.sales-orders-table');
  assert.deepEqual((await table.locator('thead th').allTextContents()).slice(1,4),['签单人','提交人','订单类型']);
  assert.deepEqual(await table.locator('tbody td.order-submitter').allTextContents(),['—','建单乙']);
  const signer=table.locator('tbody tr').nth(1).locator('td').nth(1);
  assert.equal(await signer.innerText(),'销售甲');
  assert.equal(await table.locator('tbody td.order-signer .avatar').count(),0);
  const menu=page.getByRole('group',{name:'订单操作',exact:true});
  await menu.waitFor();
  assert.deepEqual(await menu.getByRole('button').allTextContents(),['查看详情']);
  await menu.getByRole('button',{name:'查看详情'}).click();
  const details=page.getByRole('dialog',{name:'订单详情'});
  await details.getByText(/海外退税订单仅供财务查看/).waitFor();
  assert.equal(await details.getByRole('button',{name:/提交|审批|重试|转交|收款|修改/}).count(),0);
  await details.getByRole('button',{name:'关闭订单详情'}).click();
  await details.waitFor({state:'detached'});
  assert.deepEqual(await page.getByRole('navigation').getByRole('button').allTextContents(),['经营看板','订单管理']);
  assert.equal(await page.getByRole('button',{name:/新建|结算补录|收款管理/}).count(),0);
  assert.equal(await page.getByRole('tab',{name:'产品明细'}).count(),0);
  await page.getByRole('button',{name:'订单 '+ordinary.id+' 的操作'}).click();
  assert.deepEqual(await menu.getByRole('button').allTextContents(),['查看详情']);
  await menu.getByRole('button',{name:'查看详情'}).click();
  await details.getByText('明细商品').waitFor();
  assert.equal(await details.getByRole('button',{name:/发起|同步|重试|审批|修改|收款/}).count(),0);
  await details.getByRole('button',{name:'关闭订单详情'}).click();
  await details.waitFor({state:'detached'});
  async function download(label,path){
    const [file]=await Promise.all([page.waitForEvent('download'),page.getByRole('button',{name:label,exact:true}).click()]);
    assert.ok(file.suggestedFilename().endsWith('.xlsx'));
    const url=exports.at(-1);
    assert.equal(url.pathname,path);
    assert.ok(!url.searchParams.has('page')&&!url.searchParams.has('pageSize'));
    return url.searchParams;
  }
  assert.equal(await page.getByRole('button',{name:'导出订单明细'}).count(),0);
  assert.equal((await download('导出订单汇总','/api/orders/export.xlsx')).get('details'),'false');
  const item={name:'补录商品',sku:'SET-001',qty:'3',soId:'SO-555',shippedOn:'2026-12-15'};
  const settlement={...ordinary,id:'N2612150003',source:'jushuitan-settlement',items:[],settlement:{cycle:'day',erpAmount:10}};
  mock['orders/'+settlement.id+'/detail']={displayOnly:true,order:{...settlement,settlementItems:[item]},products:[]};
  const report={page:1,total:1,options:{owners:[],customers:[],methods:[]}};
  mock['sales/items']={...report,summary:{quantity:'3',amount:null,unpricedCount:1},rows:[{id:'i',orderId:settlement.id,
    product:item.name,code:item.sku,qty:item.qty,source:settlement.source,soId:item.soId,price:null,amount:null}]};
  mock['sales/receipts']={...report,summary:{amount:'10.00',customers:1},rows:[{id:'r',amount:'10.00',
    orderId:settlement.id,orderNumber:settlement.id,itemsSource:'settlement',items:[item],method:'转账'}]};
  await refresh({permissions:['order.read','payment.read','order.items.read']});
  const search=page.getByLabel('搜索',{exact:true});
  await search.fill('测试客户');
  const filters=await download('导出订单明细','/api/orders/export.xlsx');
  assert.equal(filters.get('q'),'测试客户');
  assert.equal(filters.get('type'),'all');
  assert.equal(filters.get('details'),'true');
  await page.getByRole('tab',{name:'产品明细'}).click();
  await page.getByLabel('搜索产品明细').fill('SET-001');
  const items=await download('导出订单明细','/api/sales/items/export.xlsx');
  assert.equal(items.get('q'),'SET-001');
  assert.equal(items.get('costs'),'false');
  await page.getByRole('button',{name:item.name}).click();
  await page.getByText(item.soId,{exact:true}).waitFor();
  assert.equal(await page.getByText(/成本|毛利/).count(),0);
  await page.getByRole('button',{name:'查看所属订单'}).click();
  await details.getByRole('table',{name:'结算补录商品明细'}).getByText(item.sku).waitFor();
  await details.getByRole('button',{name:'关闭订单详情'}).click();
  await details.waitFor({state:'detached'});
  await page.getByRole('button',{name:'收款管理'}).click();
  await page.getByRole('button',{name:'查看收款详情 r'}).click();
  const drawer=page.getByRole('dialog',{name:'收款流水详情'});
  await drawer.getByText(item.soId,{exact:true}).waitFor();
  assert.equal(await page.getByRole('button',{name:/登记收款|核销|提交审批|新建/}).count(),0);
  await drawer.getByRole('button',{name:'关闭收款详情'}).click();
  await drawer.waitFor({state:'detached'});
  await page.getByRole('button',{name:settlement.id}).click();
  await details.getByText(item.soId,{exact:true}).waitFor();
  state.orders=[];
  Object.assign(mock['orders/list'],{rows:[],total:0,summary:{orderCount:0,pendingCount:0,total:'0.00'}});
  await refresh({permissions:['order.read'],shopRestricted:true,canViewOverseasTax:false});
  await details.waitFor({state:'detached'});
  assert.equal(await page.getByText(tax.id,{exact:true}).count(),0);
  assert.equal(await page.getByRole('button',{name:'收款管理'}).count(),0);
  assert.equal(await page.getByRole('tab',{name:'产品明细'}).count(),0);
  assert.deepEqual(errors,[]);
  assert.equal(await type.inputValue(),'all');
  const next=page.waitForRequest(r=>new URL(r.url()).searchParams.get('type')==='海外提货单');
  await type.selectOption('海外提货单');
  await next;
  await page.waitForFunction(()=>document.querySelector('.sales-order-type-select').value==='海外提货单');
  assert.equal(new URL((await next).url()).searchParams.get('type'),'海外提货单');
  console.log('PASS: finance default, sales default, read-only tax details, revocation and filter change');
}finally{
  await browser?.close();
  await server?.close();
}
