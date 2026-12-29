// Browser regression with synthetic data. No external reads or real writes.
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {createServer} from 'vite';
import {fixtureEditorContext, fixtureApplyEditorCommand} from './order-editor-fixture.mjs';

const {chromium} = await import(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const server = await createServer({root:fileURLToPath(new URL('../',import.meta.url)),configFile:false,
  envFile:false,logLevel:'error',server:{host:'127.0.0.1',port:0,hmr:false}});
let browser;
try {
  await server.listen();
  const origin = new URL(server.resolvedUrls.local[0]).origin;
  browser = await chromium.launch({headless:true,executablePath:process.env.UI_BROWSER_EXECUTABLE});
  for (const id of ['17','0','22','31']) {
    const platform = {id,name:'测试平台店'};
    const live = {id:'99',name:'测试线下店'};
    const mixed = id==='22',returned=id==='31';
    const state = {revision:1,orders:[],customers:[{id:'c',name:'测试客户',owner:'测试员',balance:0}],
      products:[{id:'p',name:'测试产品',source:'jushuitan',enabled:true,jstSku:'TEST',price:100}]};
    const api = {
      status:{setup:true,loginRequired:true,testMode:true},'auth/feishu/config':{enabled:false},
      me:{name:'fixture',displayName:'测试员',role:'销售',permissions:['business.read','business.write','payment.write'],
        shopRestricted:true,orderScopeEnabled:true,orderScopeRevision:1,orderShops:mixed?[platform,live]:[platform]},
      state,'orders/editor-context':fixtureEditorContext(state),
      'orders/list':{displayOnly:true,revision:1,rows:[],total:0,page:1,pageSize:20,
        summary:{orderCount:0,pendingCount:0,total:'0.00'},options:{customers:[],owners:[],statuses:[]},shipments:{}},
      'feishu/approvals/config':{enabled:true,canSubmit:true,salesEnabled:true},
      'feishu/receipt-approvals/config':{enabled:false},'tax-transfers/config':{enabled:false},
      'jst/config':{configured:true,environment:'sandbox',uploadsEnabled:true},
      'jst/credit-shipping-options':{enabled:true,mode:'CREDIT',accountingMode:'ON_ACCOUNT_TENDER',
        shops:mixed?[live]:[],warehouses:[{id:'1',name:'测试仓库'}]},
    };
    const writes=[],errors=[];
    if(returned){
      const original={id:'N2612150001',type:'销售订单',customerId:'c',customer:'测试客户',owner:'测试员',
        taxDeclaration:true,accessShopId:live.id,approvalRequestId:'previous',status:'草稿',total:100,paid:0,
        created:'2026-12-15',items:[{product:'p',qty:1,price:100}],approvalDraft:{creditFulfillment:false}};
      const approval={orderId:original.id,status:'REJECTED',instanceCode:'test-instance'};
      state.orders.push(original);
      Object.assign(api.me,{canDeclareOverseasTax:true,orderShops:[platform,live]});
      api['feishu/approvals']=[approval];
      Object.assign(api['orders/list'],{rows:[original],total:1});
      api['jst/credit-shipping-options'].shops=[live,{id,name:'本人的另一可推送店铺'}];
      api['orders/N2612150001/revisions']={canReopen:false,activeRevision:null,rows:[]};
      api['feishu/approvals/orders/N2612150001/flow']={nodes:[],timeline:[]};
    }
    const page=await browser.newPage({serviceWorkers:'block',viewport:{width:1440,height:1100}});
    page.setDefaultTimeout(5500);
    page.on('pageerror',e=>errors.push(e.message));
    await page.addInitScript(()=>sessionStorage.setItem('crm-token','synthetic'));
    await page.route('**/*',route=>{
      const req=route.request(),url=new URL(req.url());
      if(url.origin!==origin)return route.abort();
      if(!url.pathname.startsWith('/api/'))return route.continue();
      const path=url.pathname.slice(5);
      if(path==='orders/editor-context'&&url.searchParams.has('orderId'))
        return route.fulfill({json:fixtureEditorContext(state,{orderId:url.searchParams.get('orderId'),approval:api['feishu/approvals'][0]})});
      if(req.method()==='GET')return route.fulfill({json:api[path]??[]});
      writes.push(path);
      if(path==='orders/number-reservations')return route.fulfill({json:{orderNumber:'N2612150001'}});
      if(path==='orders/N2612150001/editor-draft'){
        const {result}=fixtureApplyEditorCommand(state,req.postDataJSON(),'draft');
        return route.fulfill({json:result});
      }
      return route.fulfill({status:405,json:{error:'不允许真实提交'}});
    });
    await page.goto(origin+'/#sales-orders');
    if(returned){
      await page.locator('.order-menu-trigger').first().click();
      await page.getByRole('group',{name:'订单操作'}).getByRole('button',{name:'编辑',exact:true}).click();
      const dialog=page.getByRole('dialog').filter({has:page.getByRole('checkbox',{name:'海外退税订单'})});
      await dialog.getByRole('checkbox',{name:'海外退税订单'}).uncheck();
      const fixed=dialog.getByRole('button',{name:/^聚水潭店铺，.*测试线下店/});
      await fixed.waitFor();
      assert(await fixed.isDisabled());
      const saved=page.waitForRequest(req=>req.url().endsWith('/editor-draft'));
      await dialog.getByRole('button',{name:'保存草稿',exact:true}).click();
      const {order}=(await saved).postDataJSON();
      assert.equal(order.taxDeclaration,false);
      assert.equal(order.approvalDraft.shopId,live.id);
      assert.equal(order.accessShopId,live.id);
      await dialog.waitFor({state:'detached'});
      assert.deepEqual(writes,['orders/N2612150001/editor-draft']);
      assert.deepEqual(errors,[]);
      await page.close();
      continue;
    }
    await page.getByRole('button',{name:'新建销售订单',exact:true}).click();
    const dialog=page.getByRole('dialog').filter({has:page.getByRole('heading',{name:'新建订单',exact:true})});
    const select=async(label,name)=>{
      await dialog.getByRole('button',{name:new RegExp('^'+label+'，')}).click();
      await page.getByRole('listbox',{name:label}).getByRole('option').filter({hasText:name}).click();
    };
    await select('客户名称','测试客户');
    await select('聚水潭店铺',platform.name);
    await dialog.getByText(/标有“仅存草稿”/).waitFor();
    await dialog.getByRole('button',{name:'添加产品明细'}).click();
    const picker=page.getByRole('dialog',{name:'添加商品'});
    await picker.getByRole('checkbox',{name:'选择商品 测试产品'}).check();
    await picker.getByRole('button',{name:'添加所选商品'}).click();
    await picker.waitFor({state:'detached'});
    await dialog.getByRole('spinbutton',{name:'数量',exact:true}).fill('2');
    await dialog.getByRole('spinbutton',{name:'销售价',exact:true}).fill('20');
    // Isolate the shop check from native HTML required-field checks on the address.
    await dialog.locator('button[type="submit"]').evaluate(button=>{button.formNoValidate=true});
    await dialog.locator('button[type="submit"]').click();
    await dialog.getByText('该店铺仅可保存草稿，正式提交前请核对聚水潭推送资格',{exact:true}).waitFor();
    assert.deepEqual(writes,[]);
    if(mixed)await select('聚水潭店铺',live.name);
    const saved=page.waitForRequest(req=>req.url().endsWith('/editor-draft'));
    await dialog.getByRole('button',{name:'保存草稿',exact:true}).click();
    const {order}=(await saved).postDataJSON();
    assert.equal(order.status,'草稿');
    assert.equal(order.accessShopId??null,mixed?null:id);
    assert.equal(order.approvalDraft.shopId,mixed?live.id:'');
    assert.equal(order.approvalDraft.shopName,mixed?live.name:'');
    await dialog.waitFor({state:'detached'});
    assert.deepEqual(writes,['orders/number-reservations','orders/N2612150001/editor-draft']);
    assert.deepEqual(errors,[]);
    await page.close();
  }
  console.log('平台店、0 号店、可推送店铺与退税单驳回后的草稿验证通过');
} finally {
  await browser?.close();
  await server.close();
}
