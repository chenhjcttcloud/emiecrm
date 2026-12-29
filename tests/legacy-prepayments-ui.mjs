// Synthetic accounts and a local Vite server. All external traffic and writes are blocked.
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {createServer} from 'vite';

const {chromium} = await import(process.env.PLAYWRIGHT_MODULE || 'playwright-core');
const actor = {name:'测试账号', displayName:'销售甲', role:'销售', permissions:['business.read'],
  shopRestricted:true, orderScopeEnabled:true, orderScopeRevision:1, orderAssignmentKey:'initial',
  canSwitchView:true, viewingAs:true};
const live = {id:'live', orderNumber:'N2604010001', previousOrderNumbers:['OLD-01'], owner:'销售甲',
  created:'2026-04-01', type:'预收款订单', customer:'甲客户', status:'已批准', total:12.35, paid:3.4};
const imported = {...live, id:'native', orderNumber:'N2604200001', previousOrderNumbers:['ADV-1'],
  legacySource:{system:'legacy-feishu-crm',workflowCompleted:true}, method:'旧业务收款方式', total:0, paid:0, items:[]};
const note = '   原单附言\n\n第二行  保留结尾空格  ';
const fileUrl = '/api/legacy/history/prepayments/files/1234/1';
const archives = Array.from({length:22}, (_, i) => ({
  id:'legacy-prepayment-' + i, orderNumber:'OLD-' + String(i + 1).padStart(2,'0'), archiveOnly:true,
  type:'预收款订单', customer:'归档客户' + i, owner:i === 21 ? '销售丙' : '销售乙',
  accessShopName:'测试店铺', status:'已批准', collectionStatus:i === 21 ? '' : '已回款',
  total:i === 21 ? null : 888.16, created:'2026-10-' + String(i + 1).padStart(2,'0') + 'T16:05:00+08:00'
}));
Object.assign(archives[20],{items:[{name:null,model:null,qty:null,price:null,total:0}],paymentDetails:[],method:'支付宝'});
archives.push({id:'legacy-prepayment-native', nativeOrderId:imported.id, sourceNumber:'ADV-1',
  orderNumber:imported.orderNumber, archiveOnly:true, type:'预收款订单', owner:'销售甲', customer:'甲客户',
  status:'已批准', collectionStatus:'已回款', created:imported.created, updated:'2026-05-01T14:15:16+08:00',
  total:2200, orderTotal:0, collectedTotal:2200, method:'银行转账', note,
  items:[{name:'测试产品',code:'P-115',sku:'SKU-0002',model:'蓝色',qty:1,price:0,total:0}],
  paymentDetails:[{method:'网银',amount:2200,receiptDate:'2026-05-01',note:'  付款说明\n  末行'}],
  attachments:[{url:fileUrl,name:'现场附件.png',type:'image/png'}]});
const fixtures = {
  status:{setup:true,loginRequired:true,testMode:true}, 'auth/feishu/config':{enabled:false}, me:actor,
  state:{orders:[live,imported],customers:[],products:[],revision:1},
  'jst/config':{configured:false,environment:'sandbox'}, 'jst/credit-shipping-options':{enabled:false},
  'feishu/approvals/config':{enabled:false}, 'feishu/receipt-approvals/config':{enabled:false}
};
let browser, reads = 0, imageReads = 0, previewRevoked = false;
const errors = [];
const server = await createServer({configFile:false, envFile:false, logLevel:'error',
  server:{host:'127.0.0.1',port:0,hmr:false}});
try {
  await server.listen();
  const origin = new URL(server.resolvedUrls.local[0]).origin;
  browser = await chromium.launch({headless:true, executablePath:process.env.UI_BROWSER_EXECUTABLE});
  const page = await browser.newPage({serviceWorkers:'block', viewport:{width:1600,height:980}});
  const png = Buffer.from(await page.evaluate(() => {
    const canvas = document.createElement('canvas');
    canvas.width = 1200;
    canvas.height = 2400;
    const ctx = canvas.getContext('2d');
    ctx.fillStyle = '#fff';
    ctx.fillRect(0, 0, canvas.width, canvas.height);
    ctx.fillStyle = '#34466a';
    ctx.font = '58px sans-serif';
    ctx.fillText('附件预览测试', 60, 130);
    return canvas.toDataURL('image/png').split(',')[1];
  }), 'base64');
  archives.at(-1).attachments[0].size = png.length;
  page.setDefaultTimeout(8000);
  page.on('pageerror', error=>errors.push(error.message));
  page.on('popup', popup => {errors.push('图片预览打开了新窗口'); popup.close()});
  await page.addInitScript(name=>{
    sessionStorage.setItem('crm-token','synthetic-developer');
    sessionStorage.setItem('crm-view-as',name);
    Object.defineProperty(navigator,'clipboard',{value:{writeText:async text=>{window.copiedNote=text}}});
    window.revokedUrls = [];
    const revoke = URL.revokeObjectURL;
    URL.revokeObjectURL = url => {window.revokedUrls.push(url); revoke.call(URL,url)};
  },actor.name);
  await page.route('**/*', route=>{
    const req = route.request(), url = new URL(req.url());
    if (url.origin !== origin) return route.abort();
    if (req.method() !== 'GET') {
      errors.push(req.method() + ' ' + url.pathname);
      return route.abort();
    }
    if (!url.pathname.startsWith('/api/')) return route.continue();
    const path = url.pathname.slice(5);
    if (path === 'me' && previewRevoked) return route.fulfill({status:403,json:{error:'测试视角已撤销'}});
    if (url.pathname === fileUrl) {
      if (req.headers()['x-crm-view-as'] !== encodeURIComponent(actor.name) ||
          req.headers().authorization !== 'Bearer synthetic-developer') errors.push('原图未携带人员视角或登录身份');
      if (++imageReads === 1) return route.fulfill({status:403,json:{error:'模拟无法读取图片'}});
      return route.fulfill({body:png,contentType:'image/png'});
    }
    if (path === 'legacy/history/prepayments') {
      if (req.headers()['x-crm-view-as'] !== encodeURIComponent(actor.name)) errors.push('预览身份丢失');
      if (++reads === 1) return route.fulfill({status:503,json:{error:'模拟读取失败'}});
      return route.fulfill({json:actor.orderAssignmentKey === 'revoked' ? [] : archives});
    }
    if (path.includes('legacy-prepayment-')) errors.push('尝试把归档作为业务订单打开');
    return route.fulfill({json:fixtures[path] ?? []});
  });
  await page.goto(origin + '/#advance');
  const main = page.locator('.main'), download = main.getByTitle('导出CSV');
  const table = main.locator('.data-table tbody');
  await main.getByText(/历史预收款加载失败/).waitFor();
  assert(await download.isDisabled());
  await table.getByText(live.orderNumber).waitFor();
  const linked = table.locator('tr').filter({hasText:imported.orderNumber});
  assert.match(await linked.innerText(), /旧业务收款方式/);
  assert.doesNotMatch(await linked.innerText(), /1笔|0笔/);
  await main.getByRole('button',{name:'重试'}).click();
  await main.getByText('共 23 条',{exact:true}).waitFor();
  assert.match(await main.locator('.page-heading').innerText(), /22 笔只读历史归档/);
  assert.deepEqual(await main.locator('.summary-card strong').allTextContents(), ['23','¥ 12.35','¥ 3.40']);
  await main.getByRole('button',{name:'下一页'}).click();
  await table.getByText(live.orderNumber).waitFor();
  assert.equal(await table.locator('tr').count(),3);
  assert.match(await linked.innerText(), /2,200\.00/);
  assert.match(await linked.innerText(), /原单附言/);
  assert.match(await linked.innerText(), /银行转账/);
  await linked.getByRole('button',{name:'订单 '+imported.orderNumber+' 的操作'}).click();
  await page.getByRole('group',{name:'订单操作'}).getByRole('button',{name:'查看详情'}).click();
  const liveDialog = page.getByRole('dialog',{name:'订单详情',exact:true});
  assert.match(await liveDialog.innerText(),/N2604200001/);
  assert.match(await liveDialog.innerText(),/旧业务收款方式/);
  assert.doesNotMatch(await liveDialog.innerText(),/原单附言|2,200|银行转账|测试产品|预收款明细/);
  await page.keyboard.press('Escape');
  await liveDialog.waitFor({state:'detached'});
  assert.equal(imageReads,0);
  await linked.getByRole('button',{name:/原始图片附件/}).click();
  const dialog = page.getByRole('dialog',{name:'历史预收款详情'});
  await dialog.getByText('原图加载失败',{exact:false}).waitFor();
  assert.equal(await dialog.locator('a').count(),0);
  await dialog.getByRole('button',{name:'重试'}).click();
  const preview = dialog.getByRole('img',{name:'现场附件.png'});
  await preview.waitFor();
  await preview.evaluate(image=>image.decode());
  const blobUrl = await preview.getAttribute('src');
  assert.match(blobUrl,/^blob:/);
  const viewer = page.getByRole('dialog',{name:'原图预览'});
  const largeImage = viewer.getByRole('img',{name:'现场附件.png'});
  const viewOriginal = dialog.getByRole('button',{name:'查看原图'});
  await preview.click();
  await largeImage.waitFor();
  assert.equal(await largeImage.getAttribute('src'),blobUrl);
  const fit = await largeImage.boundingBox();
  assert(fit.height > 500 && fit.y >= 0 && fit.y + fit.height <= 980);
  assert(Math.abs(fit.width * 2 - fit.height) < 1);
  await largeImage.click();
  assert.equal((await largeImage.boundingBox()).height,2400);
  assert(await largeImage.evaluate(img=>img.parentElement.scrollTop > 0));
  await viewer.getByRole('button',{name:'适应窗口'}).click();
  assert.equal((await largeImage.boundingBox()).height,fit.height);
  await page.keyboard.press('Escape');
  await viewer.waitFor({state:'hidden'});
  assert(await dialog.isVisible());
  await page.setViewportSize({width:390,height:700});
  await viewOriginal.click();
  await largeImage.waitFor();
  assert.equal(await largeImage.getAttribute('src'),blobUrl);
  const narrow = await largeImage.boundingBox();
  assert(narrow.width > 200 && narrow.x >= 0 && narrow.x + narrow.width <= 390);
  assert(Math.abs(narrow.width * 2 - narrow.height) < 1);
  await viewer.getByRole('button',{name:'放大'}).click();
  assert.equal((await largeImage.boundingBox()).width,1200);
  await viewer.getByRole('button',{name:'关闭'}).click();
  await viewer.waitFor({state:'hidden'});
  await page.setViewportSize({width:1600,height:980});
  assert(await viewOriginal.evaluate(node=>node === document.activeElement));
  await page.keyboard.press('Enter');
  await largeImage.waitFor();
  await viewer.locator('.original-image-pane').click({position:{x:15,y:15}});
  await viewer.waitFor({state:'hidden'});
  assert.equal(imageReads,2);
  const [proof] = await Promise.all([page.waitForEvent('download'),dialog.getByText('下载原图').click()]);
  assert.equal(proof.suggestedFilename(),'现场附件.png');
  assert.deepEqual(await readFile(await proof.path()),png);
  assert.equal(await dialog.locator('p.legacy-prepayment-note').textContent(),note);
  await dialog.getByRole('button',{name:'复制原文'}).click();
  assert.equal(await page.evaluate(()=>window.copiedNote),note);
  assert.equal(await dialog.locator('td.legacy-prepayment-note').textContent(),'  付款说明\n  末行');
  assert.equal(await dialog.locator('p.legacy-prepayment-note').evaluate(node=>getComputedStyle(node).whiteSpace),'pre-wrap');
  const text = await dialog.innerText();
  for (const label of ['原预收款金额','2,200.00','原商品总额','关联业务订单原值','旧系统订单收款总额',
      '2026-05-01 14:15:16','ADV-1','P-115','SKU-0002','测试产品','蓝色','网银','银行转账']) assert.ok(text.includes(label),label);
  await page.keyboard.press('Escape');
  await dialog.waitFor({state:'detached'});
  assert(await page.evaluate(url=>window.revokedUrls.includes(url),blobUrl));
  await main.getByRole('button',{name:'筛选',exact:true}).click();
  const filter = main.getByLabel('筛选预收款');
  await filter.selectOption('销售乙');
  await main.getByText('共 20 条',{exact:true}).waitFor();
  assert.deepEqual(await main.locator('.summary-card strong').allTextContents(), ['20','—','—']);
  await table.getByText('OLD-21',{exact:true}).click();
  const detail = await dialog.innerText();
  assert.match(detail, /测试店铺/);
  assert.match(detail, /888\.16/);
  assert.match(detail, /已回款/);
  assert.match(detail, /支付宝/);
  assert.match(detail, /旧单商品栏未填写，产品信息以原始备注为准。/);
  assert.doesNotMatch(detail, /商品明细|分笔收款明细|1笔/);
  assert.deepEqual(await dialog.getByRole('table',{name:'原单商品栏'}).locator('td').allTextContents(),['—','—','—','—','0']);
  assert.deepEqual(await dialog.locator('button').allTextContents(), ['']);
  await page.keyboard.press('Escape');
  await dialog.waitFor({state:'detached'});
  const [file] = await Promise.all([page.waitForEvent('download'),download.click()]);
  const csv = await readFile(await file.path(),'utf8');
  assert.equal(csv.split('\r\n').length,21);
  assert.match(csv, /历史归档（只读）/);
  assert.doesNotMatch(csv, /OLD-01|销售甲|销售丙/);
  await filter.selectOption('');
  await main.getByLabel('搜索',{exact:true}).fill('销售丙');
  await main.getByText('共 1 条',{exact:true}).waitFor();
  assert.match(await table.innerText(), /金额待核/);
  assert.doesNotMatch(await table.innerText(), /¥ 0|1笔|NaN/);
  await table.getByRole('button',{name:'查看详情'}).click();
  assert.match(await dialog.innerText(), /旧系统未填写金额/);
  assert.doesNotMatch(await dialog.innerText(), /商品明细|分笔收款明细|原始图片附件|收款方式/);
  await page.keyboard.press('Escape');
  await dialog.waitFor({state:'detached'});
  await main.getByLabel('搜索',{exact:true}).fill('SKU-0002');
  await linked.getByRole('button',{name:'原单详情'}).click();
  await preview.waitFor();
  const secondBlob = await preview.getAttribute('src');
  assert.notEqual(secondBlob,blobUrl);
  await preview.click();
  await largeImage.waitFor();
  actor.orderScopeRevision++;
  actor.orderAssignmentKey = 'revoked';
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')));
  await dialog.waitFor({state:'detached'});
  assert.equal(await viewer.count(),0);
  await table.getByText(live.orderNumber).waitFor();
  await main.locator('.table-scroll[aria-busy="false"]').waitFor();
  assert.equal(reads,3);
  assert.equal(imageReads,3);
  assert(await page.evaluate(url=>window.revokedUrls.includes(url),secondBlob));
  assert.doesNotMatch(await main.innerText(), /原单附言|2,200|银行转账/);
  assert.doesNotMatch(await main.innerText(), /销售乙|销售丙|归档客户/);
  // Losing access to the preview account itself also closes the proof viewer.
  actor.orderScopeRevision++;
  actor.orderAssignmentKey = 'restored';
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')));
  await main.getByText('共 23 条',{exact:true}).waitFor();
  await main.getByLabel('搜索',{exact:true}).fill('原单附言');
  await linked.getByRole('button',{name:'原单详情'}).click();
  await preview.waitFor();
  const thirdBlob = await preview.getAttribute('src');
  await viewOriginal.click();
  await largeImage.waitFor();
  previewRevoked = true;
  await page.evaluate(()=>window.dispatchEvent(new Event('focus')));
  await page.getByText('人员视角不可用',{exact:true}).waitFor();
  assert.equal(await main.count(),0);
  assert.equal(await dialog.count(),0);
  assert.equal(await viewer.count(),0);
  assert(await page.evaluate(url=>window.revokedUrls.includes(url),thirdBlob));
  assert.deepEqual(errors,[]);
  console.log('历史预收款预览、筛选、分页、只读详情、导出、重试和撤权均通过');
} finally {
  await browser?.close();
  await server.close();
}
