// Run with PLAYWRIGHT_MODULE and UI_BROWSER_EXECUTABLE as in settlement-candidates-ui.mjs.
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {createServer} from 'vite';

const {chromium} = await import(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const server = await createServer({
  root: fileURLToPath(new URL('../', import.meta.url)), configFile: false, envFile: false,
  logLevel: 'error', server: {host: '127.0.0.1', port: 0, hmr: false},
});
let browser;
try {
  await server.listen();
  const origin = new URL(server.resolvedUrls.local[0]).origin;
  const html = await server.transformIndexHtml('/documents.html', `
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <div id="root"></div>
    <script type="module">
      import React from 'react';
      import {createRoot} from 'react-dom/client';
      import Documents from '/src/JushuitanDocuments.jsx';
      import '/src/orderWarehousePicker.css';
      import '/src/styles.css';
      import '/src/salesOrders.css';
      const items = [{name:'轻便随行杯', sku:'CUP-001', quantity:3},{name:'杯盖', sku:'LID-001', quantity:2}];
      const sale = {id:'573682',soId:'S261217140259436',shopId:'18831587',warehouseId:'15147466',
        status:'Sent',logisticsCompany:'菜鸟中通',trackingNumber:'79055924553566',amount:126,shippedOn:'2026-12-17',items};
      const order = {id:'test',orderNumber:'N2612170012',customer:'示例专卖店',source:'jushuitan-settlement',
        total:126,settlement:{erpAmount:126,periodStart:'2026-12-17',periodEnd:'2026-12-17'}};
      const docs = {salesOrders:[sale],outbound:{rows:[{saleId:sale.id,id:'178618',status:'Confirmed',
        warehouse:sale.warehouseId,date:'2026-12-17 15:36:20',company:sale.logisticsCompany,trackingNumber:sale.trackingNumber,items}]}};
      const root = createRoot(document.getElementById('root'));
      window.render = (mode) => root.render(React.createElement(Documents, {
        key:mode,order:mode==='empty'?{...order,source:'manual'}:order,canWrite:mode!=='readonly',
        Icon:()=> '×', DialogLayer:props=>React.createElement('div',{className:'overlay'},props.children),
        api:async()=>mode==='empty'?{}:mode==='readonly'?{...docs,salesOrders:[
          {...sale,soId:'S'.repeat(60),trackingNumber:'7'.repeat(48)}, {...sale,id:'573683'}
        ]}:docs,
      }));
      window.render('settlement');
    </script>`);
  browser = await chromium.launch({headless:true,executablePath:process.env.UI_BROWSER_EXECUTABLE});
  const page = await browser.newPage({serviceWorkers:'block'});
  page.setDefaultTimeout(6000);
  const errors = [];
  page.on('pageerror', error=>errors.push(error.message));
  await page.route('**/*', route=>{
    const url = new URL(route.request().url());
    if(url.origin!==origin) return route.abort();
    if(url.pathname==='/documents.html') return route.fulfill({contentType:'text/html',body:html});
    return route.continue();
  });
  await page.goto(origin+'/documents.html');
  const button = name => page.getByRole('button',{name,exact:true});
  const edit = button('调整销售单关联');
  const drawer = page.locator('.jst-document-drawer');
  const checkWidth = async () => {
    for (const elem of await page.locator('.jst-document-drawer,.jst-documents,.jst-document-section,.table-scroll').all()) {
      const overflow = await elem.evaluate(el=>el.scrollWidth-el.clientWidth);
      assert.ok(overflow<=1, (await elem.getAttribute('class'))+' overflow by '+overflow);
    }
  };
  for(const width of [1440,810,600,390,320]){
    await page.setViewportSize({width,height:960});
    await edit.waitFor();
    await page.locator('.jst-documents').evaluate(el=>el.scrollTop=0);
    const action = await edit.boundingBox();
    const table = await page.locator('.settlement-sales').boundingBox();
    assert.ok(table.y - (action.y + action.height) >= 12);
    if(process.env.DOCUMENT_PREVIEW) await drawer.screenshot({path:process.env.DOCUMENT_PREVIEW+'/'+width+'.png'});
    await checkWidth();
    for(const summary of await page.locator('summary').all()) await summary.click();
    await checkWidth();
    for(const summary of await page.locator('summary').all()) await summary.click();
    await edit.click();
    await button('放弃调整').waitFor();
    assert.ok(await button('保存关联').isDisabled());
    await checkWidth();
    await button('放弃调整').click();
  }
  await page.evaluate(()=>window.render('readonly'));
  await page.getByText('已关联 2 张销售单').waitFor();
  assert.equal(await edit.count(),0);
  await checkWidth();
  await page.setViewportSize({width:1440,height:960});
  await checkWidth();
  await page.setViewportSize({width:320,height:640});
  await page.evaluate(()=>window.render('empty'));
  await button('关联销售订单').waitFor();
  await checkWidth();
  assert.deepEqual(errors,[]);
  console.log('Linked document layout and actions passed');
} finally {
  await browser?.close();
  await server.close();
}
