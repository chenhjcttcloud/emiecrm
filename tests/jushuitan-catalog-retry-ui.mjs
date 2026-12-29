// Synthetic product page only. PLAYWRIGHT_MODULE=/path/to/playwright-core/index.mjs node tests/jushuitan-catalog-retry-ui.mjs
import assert from 'node:assert/strict';
import {createServer} from 'vite';

const {chromium}=await import(process.env.PLAYWRIGHT_MODULE||'playwright-core');
const fixture=`<!doctype html><div id="root"></div><script type="module">
 import React from 'react';
 import {createRoot} from 'react-dom/client';
 import Products from '/src/JushuitanProducts.jsx';
 const api=async(path,body)=>{
   const response=await fetch('/api/'+path,body?{method:'POST',body:JSON.stringify(body)}:{});
   return response.json();
 };
 createRoot(document.getElementById('root')).render(React.createElement(Products,{
   api,db:{revision:1,products:[]},canWrite:!location.search,Icon:()=>null,DialogLayer:()=>null,
 }));
</script>`;
const server=await createServer({configFile:false,logLevel:'error',server:{host:'127.0.0.1',port:0},
  plugins:[{name:'catalog-fixture',transformIndexHtml:{order:'pre',handler:()=>fixture}}]});
let browser;
try {
  await server.listen();
  const origin=new URL(server.resolvedUrls.local[0]).origin;
  browser=await chromium.launch({executablePath:process.env.UI_BROWSER_EXECUTABLE});
  const page=await browser.newPage({timezoneId:'Asia/Shanghai'});
  page.setDefaultTimeout(5000);
  const delayed={status:'FAILED',mode:'INCREMENTAL',progress:41,error:'查询服务暂不可用',
    nextRetryAt:Date.parse('2030-12-15T23:08:09Z'),retryCount:3};
  let job=delayed;
  const actions=[],errors=[];
  page.on('pageerror',error=>errors.push(error.message));
  await page.route('**/*',route=>{
    const request=route.request(),url=new URL(request.url());
    if(url.origin!==origin)return route.abort();
    if(!url.pathname.startsWith('/api/'))return route.continue();
    if(url.pathname==='/api/jst/warehouses')return route.fulfill({json:[]});
    if(url.pathname==='/api/jst/config')return route.fulfill({json:{}});
    if(url.pathname==='/api/jst/products/catalog')return route.fulfill({json:job});
    if(url.pathname==='/api/jst/products/catalog/control'&&request.method()==='POST'){
      const body=request.postDataJSON();
      actions.push(body);
      job={...job,status:body.action==='pause'?'PAUSED':'RUNNING'};
      return route.fulfill({json:job});
    }
    errors.push(url.pathname);
    return route.abort();
  });
  const button=name=>page.getByRole('button',{name,exact:true});
  const status=page.locator('.catalog-job-status');
  await page.goto(origin);
  await status.getByText(/等待自动重试/).waitFor();
  assert.match(await status.innerText(),/第 3 次/);
  assert.match(await status.locator('time').innerText(),/2030\/12\/16 0?7:08:09/);
  await button('暂停同步').click();
  await status.getByText(/已暂停/).waitFor();
  assert.equal(await status.locator('time').count(),0);
  await button('继续同步').click();
  await status.getByText(/同步中 · 增量/).waitFor();
  job=delayed;
  await page.reload();
  await button('立即重试').click();
  await status.getByText(/同步中 · 增量/).waitFor();
  job=delayed;
  await page.goto(origin+'/?readonly');
  assert(await button('立即重试').isDisabled());
  assert(await button('暂停同步').isDisabled());
  job={status:'FAILED',mode:'FULL',error:'商品分页结果格式异常'};
  await page.goto(origin);
  await button('继续同步').waitFor();
  assert.match(await status.innerText(),/商品分页结果格式异常/);
  assert.doesNotMatch(await status.innerText(),/自动重试/);
  assert.equal(await button('暂停同步').count(),0);
  assert.deepEqual(actions,[{action:'pause'},{action:'resume'},{action:'resume'}]);
  assert.deepEqual(errors,[]);
  console.log('商品同步重试状态、操作和权限验证通过');
} finally {
  await browser?.close();
  await server.close();
}
