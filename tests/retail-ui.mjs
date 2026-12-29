// Synthetic browser checks only. No external requests or business database.
// PLAYWRIGHT_MODULE=/path/to/playwright-core/index.mjs UI_BROWSER_EXECUTABLE=/path/to/chrome node tests/retail-ui.mjs
import assert from 'node:assert/strict';
import {createServer} from 'vite';
import {retailPeriod,RETAIL_CUSTOMER_NAME} from '../src/retailModel.js';
const {chromium}=await import(process.env.PLAYWRIGHT_MODULE||'playwright-core');
const server=await createServer({configFile:false,logLevel:'error',server:{host:'127.0.0.1',port:0}});
let browser;
try {
  await server.listen();
  const origin=new URL(server.resolvedUrls.local[0]).origin;
  browser=await chromium.launch({headless:true,executablePath:process.env.UI_BROWSER_EXECUTABLE});
  const page=await browser.newPage({serviceWorkers:'block',viewport:{width:1380,height:970}});
  page.setDefaultTimeout(5000);
  await page.clock.setFixedTime(new Date('2026-12-25T02:00:00Z'));
  const problems=[],writes=[],reports=[];
  page.on('pageerror',error=>problems.push(error.message));
  await page.addInitScript(()=>sessionStorage.setItem('crm-token','retail-fixture'));
  const catalog=[
    {id:'987654321234567891',name:'合成旗舰店',site:'小红书',acceptedSource:'XIAOHS',defaultMarket:'DOMESTIC'},
    {id:'20',name:'合成测试店',site:'其他平台',acceptedSource:'',defaultMarket:'UNKNOWN'},
  ];
  const shops=[];
  let manager=true,unavailable=false,failCatalog=true,catalogCalls=0,stale=false;
  const now='2026-12-15 12:01:08';
  const amounts=[{currency:'CNY',buyerPaid:1260,payAmount:1450},{currency:'USD',buyerPaid:200,payAmount:205}];
  const summary={total:67,sales:43,cancelled:13,refunds:5,pendingRefunds:2,review:2,afterSales:1,other:3,buyers:39,
    repeatBuyers:3,anonymous:1,missingPaid:1,unmatchedSkus:4,amounts,buyersByMarket:{DOMESTIC:39}};
  const shop={shopId:catalog[0].id,shopName:catalog[0].name,market:'DOMESTIC'};
  const buyerCode='C-AB12CDEF23145555';
  const buyerAccount='sample-account***123';
  const order={...shop,oId:'987654321234567893',soId:'TEST-01',orderDate:now,modified:now,shipDate:now,status:'Sent',
    type:'普通订单',source:'XIAOHS',buyerCode,buyerAccount,...amounts[0],category:'SALE',reason:'',refund:'NONE',
    items:[{sku:'A+1',name:'合成商品',qty:2,status:'Sent',refund:'NONE',matched:true}]};
  const trend=Array.from({length:30},(_,index)=>({date:retailPeriod(30-index).start,sales:index%7}));
  const noSales={...summary,total:0,sales:0,cancelled:0,refunds:0,pendingRefunds:0,review:0,
    afterSales:0,other:0,buyers:0,repeatBuyers:0,anonymous:0,missingPaid:0,unmatchedSkus:0,amounts:[]};
  const otherShops=[
    {...noSales,shopId:'20',shopName:'合成海外店',market:'UNKNOWN',total:3,review:3,missingPaid:2},
    {...noSales,shopId:'21',shopName:'合成直营店',market:'OVERSEAS'},
  ];
  await page.route('**/*',async route=>{
    const req=route.request(),url=new URL(req.url());
    if(url.origin!==origin) return route.abort();
    if(!url.pathname.startsWith('/api/')) return route.continue();
    const key=url.pathname.slice(5);
    const reply=(json,status=200)=>route.fulfill({json,status}).catch(()=>{});
    const meta={canManage:manager,environment:'sandbox',shops};
    if(key==='status')return reply({setup:true,loginRequired:true,testMode:true});
    if(key==='me')return reply({name:'tester',role:'测试员',permissions:['retail.read',...(manager?['retail.manage']:[])]});
    if(key==='auth/feishu/config')return reply({enabled:false});
    if(req.method()==='POST'){
      if(!manager)problems.push('只读用户发生写入');
      const body=req.postDataJSON();writes.push({key,body});
      if(key==='retail/shops'){
        const current=shops.find(s=>s.id===body.id);
        if(stale||body.revision!==(current?.revision||0))return reply({error:'店铺配置已更新'},409);
        const market=body.marketMode==='AUTO'?catalog[0].defaultMarket:body.marketMode;
        const next={...catalog[0],...body,market,revision:body.revision+1,sync:{status:'COMPLETE',lastSuccessAt:'2026-12-15T02:00:00Z'}};
        if(current)Object.assign(current,next);else shops.push(next);
        return reply(meta);
      }
      if(key==='retail/sync'){
        shops[0].sync={status:'RUNNING',processed:275};
        return reply(meta);
      }
    }
    if(key==='retail/shops')return reply(meta);
    if(key==='retail/catalog'){
      catalogCalls++;
      return failCatalog?reply({error:'目录查询失败'},502):reply({shops:catalog});
    }
    if(key==='retail/report'){
      const params=Object.fromEntries(url.searchParams);reports.push(params);
      if(unavailable)return reply({error:'暂时无法统计'},503);
      const rows={
        overview:[],
        orders:[order],
        products:[{sku:'A+1',name:'合成商品',qty:15,orders:8,matched:false}],
        buyers:[{...shop,buyerCode,buyerAccount,orders:3,amounts,lastOrderDate:now}],
        customers:[{...shop,buyerCode,buyerAccount,orders:3,amounts,firstOrderDate:'2026-08-01 12:01:08',lastOrderDate:now}],
      }[params.view];
      const next={summary,trend,byShop:[{...shop,...summary,owner:'运营甲'}],rows,total:rows.length,page:Number(params.page),pageSize:20};
      if(shops.length>1){
        const selected=otherShops.find(s=>params.shopId?s.shopId===params.shopId:s.market===params.market);
        if(!selected&&!params.shopId&&!params.market) next.byShop.push(...otherShops);
        else if(selected) {
          next.summary=selected;
          next.byShop=[selected];
          next.trend=[];
          next.rows=params.view==='orders'&&selected.total?[{...order,market:selected.market,shopName:selected.shopName,shopId:selected.shopId,category:'REVIEW',
            soId:'OVERSEAS-01',buyerPaid:null,currency:'USD',reason:'未确认的店铺或订单来源'}]:[];
          next.total=next.rows.length;
        }
      }
      if(params.q==='slow'){
        await new Promise(resolve=>setTimeout(resolve,420));
        next.rows=[{...order,soId:'过期订单'}];
      }
      return reply(next);
    }
    problems.push(req.method()+' '+key);
    return reply({},404);
  });
  const role=(type,name)=>page.getByRole(type,{name,exact:true});
  const click=name=>role('button',name).click();
  const tab=name=>role('tab',name).click();
  const text=label=>page.getByText(label,{exact:true}).first().waitFor();
  const noOverflow=async()=>{
    const overflow=await page.locator('.main').evaluate(el=>el.scrollWidth-el.clientWidth);
    assert(overflow<=1,'Unexpected workspace scroll width '+overflow);
  };
  await page.goto(origin+'/#retail');
  await text('尚无可查看的零售店铺');
  assert.equal(reports.length,0);
  assert.equal(catalogCalls,0);
  await click('配置店铺');
  await click('添加店铺');
  await text('目录查询失败');
  failCatalog=false;
  await click('重试');
  const choose=role('combobox','聚水潭店铺');
  await choose.selectOption('20');
  await page.getByText(/平台的订单来源尚未验证/).waitFor();
  await role('combobox','客户市场').selectOption('OVERSEAS');
  await choose.selectOption(catalog[0].id);
  assert.equal(await role('combobox','客户市场').inputValue(),'AUTO');
  await page.getByLabel('运营负责人（选填）').fill(' 运营甲 ');
  assert(await page.getByLabel('已发货',{exact:true}).isChecked());
  await page.getByLabel('发货中',{exact:true}).check();
  await click('保存并启用');
  await text('已同步');
  await page.getByRole('dialog').waitFor({state:'detached'});
  assert.deepEqual(writes[0].body,{id:catalog[0].id,owner:'运营甲',enabled:true,revision:0,saleStatuses:['Sent','Delivering'],marketMode:'AUTO'});
  await tab('零售看板');
  await text('每日销售单量');
  assert.equal(reports.at(-1).start,'2026-12-01');
  assert.equal(reports.at(-1).end,'2026-12-25');
  assert.equal(await role('button','本月').getAttribute('aria-pressed'),'true');
  await text('1,260.00 CNY');
  await text('200.00 USD');
  await text('各店铺销售额');
  await text('国内 39 · 海外 0');
  assert.equal(await role('button','未分类').count(),0);
  await click('海外');
  await text('暂无可查看的海外店铺');
  assert.equal(await page.locator('.rt-metrics').count(),0);
  await click('查看全部市场');
  await text('每日销售单量');
  await noOverflow();
  if(process.env.RETAIL_PREVIEW_DIR)await page.screenshot({path:process.env.RETAIL_PREVIEW_DIR+'/retail.png'});
  for(const width of [1024,768,425,320,390]){
    await page.setViewportSize({width,height:844});
    await noOverflow();
  }
  await noOverflow();
  if(process.env.RETAIL_PREVIEW_DIR)await page.screenshot({path:process.env.RETAIL_PREVIEW_DIR+'/retail-mobile.png'});
  await click('国内');
  await click('合成旗舰店销售额明细');
  await text('TEST-01');
  assert.equal(reports.at(-1).market,'DOMESTIC');
  assert.equal(reports.at(-1).filter,'SALE');
  assert.equal(reports.at(-1).shopId,shop.shopId);
  await tab('零售看板');
  await page.getByRole('button',{name:/全部记录未匹配 SKU/}).click();
  await text('TEST-01');
  assert.equal(reports.at(-1).filter,'UNMATCHED');
  await noOverflow();
  await click('TEST-01');
  await text('合成商品');
  await text(order.oId);
  await page.getByRole('dialog').getByText(RETAIL_CUSTOMER_NAME,{exact:true}).waitFor();
  assert.equal(await page.getByRole('dialog').getByText(buyerAccount,{exact:true}).count(),0);
  assert.equal(await page.getByRole('dialog').getByText(buyerCode,{exact:true}).count(),0);
  await page.keyboard.press('Escape');
  await page.getByRole('dialog').waitFor({state:'detached'});
  await page.setViewportSize({width:1360,height:930});
  await tab('客户档案');
  await text('2026-08-01 12:01:08');
  assert.equal(reports.at(-1).market,'DOMESTIC');
  assert.equal(await page.locator('.rt-market-tag').innerText(),'国内');
  await role('button',RETAIL_CUSTOMER_NAME).waitFor();
  assert.equal(await page.getByText(buyerAccount,{exact:true}).count(),0);
  assert.equal(await page.getByText(buyerCode,{exact:true}).count(),0);
  assert(!reports.at(-1).start);
  await role('searchbox','搜索客户档案').fill(buyerAccount);
  const customerSearch=page.waitForRequest(req=>new URL(req.url()).searchParams.get('q')===buyerAccount);
  await click('查询');
  await customerSearch;
  await click(RETAIL_CUSTOMER_NAME);
  await text('TEST-01');
  assert.equal(reports.at(-1).customer,buyerCode);
  assert.equal(reports.at(-1).market,'DOMESTIC');
  assert(await role('button','海外').isDisabled());
  assert(!reports.at(-1).start);
  await click('返回客户档案');
  await text('2026-08-01 12:01:08');
  assert.equal(await role('searchbox','搜索客户档案').inputValue(),buyerAccount);
  await tab('消费者分析');
  await click(RETAIL_CUSTOMER_NAME);
  await text('TEST-01');
  assert.equal(reports.at(-1).shopId,shop.shopId);
  assert.equal(reports.at(-1).q,buyerCode);
  assert.equal(reports.at(-1).market,'DOMESTIC');
  assert.equal(reports.at(-1).filter,'SALE');
  assert.equal(await role('searchbox','搜索零售订单').count(),0);
  await click('返回消费者分析');
  await tab('零售订单');
  const search=role('searchbox','搜索零售订单');
  const running=page.waitForRequest(req=>req.url().includes('q=slow'));
  await search.fill('slow');
  await click('查询');
  await running;
  await search.fill('fast');
  await click('查询');
  await text('TEST-01');
  await page.waitForTimeout(500);
  assert.equal(await page.getByText('过期订单').count(),0);
  await tab('商品销量');
  await text('合成商品');
  assert(!reports.at(-1).q);
  await click('查看 8 单');
  await text('TEST-01');
  assert.equal(reports.at(-1).sku,'A+1');
  assert.equal(reports.at(-1).market,'DOMESTIC');
  assert(!reports.at(-1).q);
  await click('清除 SKU 筛选');
  await text('TEST-01');
  assert(!reports.at(-1).sku);
  await tab('商品销量');
  await text('合成商品');
  await page.getByLabel('开始日期').fill('2025-03-08');
  await page.getByText(/每次最多查询/).waitFor();
  await click('近 7 天');
  await text('合成商品');
  unavailable=true;
  await click('刷新');
  await text('暂时无法统计');
  unavailable=false;
  await click('重试');
  await text('合成商品');
  await tab('店铺管理');
  await click('立即同步');
  await text('已读取 275 条');
  assert.deepEqual(writes.at(-1),{key:'retail/sync',body:{id:shop.shopId}});
  assert(await role('button','立即同步').isDisabled());
  await click('设置');
  await role('combobox','客户市场').selectOption('OVERSEAS');
  await page.getByLabel('启用自动同步').uncheck();
  stale=true;
  await click('保存');
  await text('店铺配置已更新');
  stale=false;
  await page.getByRole('dialog').waitFor({state:'detached'});
  await click('设置');
  assert.equal(await role('combobox','客户市场').inputValue(),'AUTO');
  await role('combobox','客户市场').selectOption('OVERSEAS');
  await page.getByLabel('启用自动同步').uncheck();
  await click('保存');
  await text('已停用');
  assert.equal(writes.at(-1).body.enabled,false);
  assert.equal(writes.at(-1).body.revision,1);
  assert.equal(writes.at(-1).body.marketMode,'OVERSEAS');
  assert.equal(await page.locator('.rt-market-tag').innerText(),'海外');
  await click('设置');
  assert.equal(await role('combobox','客户市场').inputValue(),'OVERSEAS');
  await role('combobox','客户市场').selectOption('AUTO');
  await click('保存');
  await page.locator('.rt-market-tag').filter({hasText:'国内'}).waitFor();
  assert.equal(writes.at(-1).body.marketMode,'AUTO');
  manager=false;
  await page.reload();
  await text('每日销售单量');
  await tab('店铺管理');
  await text('已停用');
  assert.equal(await role('button','添加店铺').count(),0);
  assert.equal(await role('button','设置').count(),0);
  assert.equal(catalogCalls,2);
  for(const {shopId,shopName,market} of otherShops)shops.push({id:shopId,name:shopName,market,enabled:true,revision:1,
    site:shopId==='20'?'其他平台':'TikTok',acceptedSource:shopId==='20'?'':'TIKTOK',sync:{status:'COMPLETE'}});
  await page.reload();
  await text('来源未核验');
  await text('有记录，未计入销售');
  await text('2 单实付缺失');
  await text('本期无记录');
  if(process.env.RETAIL_PREVIEW_DIR)await page.screenshot({path:process.env.RETAIL_PREVIEW_DIR+'/retail-markets.png'});
  await click('未分类');
  await text('来源未核验');
  assert.equal(reports.at(-1).market,'UNKNOWN');
  assert.equal(await role('combobox','店铺').locator('option').count(),2);
  await click('合成海外店待核对 3 单');
  await text('USD · 实付缺失');
  assert.equal(reports.at(-1).filter,'REVIEW');
  assert.equal(reports.at(-1).shopId,'20');
  await click('OVERSEAS-01');
  await page.getByRole('dialog').getByText('USD · 实付缺失').waitFor();
  await page.keyboard.press('Escape');
  await page.getByRole('dialog').waitFor({state:'detached'});
  await tab('商品销量');
  await text('本期有订单，暂无计入销售的记录');
  await tab('零售看板');
  await text('该时段没有计入销售的订单。');
  await click('海外');
  await text('本期无记录');
  assert.equal(reports.at(-1).market,'OVERSEAS');
  assert.equal(reports.at(-1).shopId,'');
  assert.equal(await role('button','合成旗舰店').count(),0);
  assert.equal(await role('button','合成海外店').count(),0);
  await click('全部');
  await text('来源未核验');
  await role('combobox','店铺').selectOption('21');
  await text('本期无记录');
  await page.setViewportSize({width:390,height:844});
  await noOverflow();
  await click('本月');
  await text('本期无记录');
  await page.clock.setFixedTime(new Date('2026-12-31T16:00:00Z'));
  const january=page.waitForResponse(response=>response.url().includes('/api/retail/report?')
    &&new URL(response.url()).searchParams.get('start')==='2027-01-01');
  await click('刷新');
  await january;
  assert.equal(await page.getByLabel('开始日期').inputValue(),'2027-01-01');
  assert.equal(await page.getByLabel('结束日期').inputValue(),'2027-01-01');
  assert.deepEqual(problems,[]);
  console.log('零售模拟浏览器回归通过');
} finally {
  await browser?.close();
  await server.close();
}
