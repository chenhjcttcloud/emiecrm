// Local browser fixture. Never requests the live API.
import assert from 'node:assert/strict';
import {createServer} from 'vite';
const {chromium}=await import(process.env.PLAYWRIGHT_MODULE||'playwright-core');
const fixture=`
 import React from 'react';
 import {createRoot} from 'react-dom/client';
 import OrderChangeLog from '/src/OrderChangeLog.jsx';
 import SystemManagement from '/src/SystemManagement.jsx';
 import '/src/styles.css';
 const entries=[
  {id:'e1',user:'历史录入员',time:'2026-01-01T00:00:00Z',action:'修改订单',details:{orderId:'legacy',changes:[{field:'total',before:11,after:15}]}},
  {id:'e2',user:'飞书审批',time:'2026-01-02T00:00:00Z',action:'变更审批',details:{
    orderId:'o1',orderNumber:'N1234567',stage:'DECISION',status:'APPROVED',applicationStatus:'AUTHORIZED',
    requestedBy:'manager',requesterDisplayName:'管理甲',confirmedAs:'ADMIN',submitterName:'原销售乙',reason:'调整数量',
    changes:[{field:'items',before:[{product:'p',qty:1,price:25}],after:[{product:'p',qty:2,price:25}]},
     {field:'receiver_mobile',before:'***',after:'***'}],productNames:{p:{name:'测试商品',jstSku:'SKU-01'}}
  }}
 ];
 window.calls=[];
 async function api(path){
  window.calls.push(path);
  if(path==='orders/o1/history')return {orderId:'o1',entries};
  if(path==='system/audit')return entries;
  if(path==='system/meta')return {loginRequired:true,permissions:[]};
  if(['system/users','system/roles','system/departments'].includes(path))return [];
  throw Error(path);
 }
 const empty=()=>null;
 createRoot(document.getElementById('root')).render(React.createElement(React.Fragment,null,
   React.createElement(OrderChangeLog,{orderId:'o1',api}),
   React.createElement(SystemManagement,{page:'sys-audit',api,Icon:empty,DialogLayer:empty})));
`;
const server=await createServer({configFile:false,envFile:false,logLevel:'error',server:{host:'127.0.0.1',port:0,hmr:false,ws:false,watch:null},
 plugins:[{name:'order-audit-fixture',resolveId:id=>id==='/audit-test.js'?id:null,load:id=>id==='/audit-test.js'?fixture:null}]});
let browser;
try{
 await server.listen();
 const origin=new URL(server.resolvedUrls.local[0]).origin;
 browser=await chromium.launch({headless:true,executablePath:process.env.UI_BROWSER_EXECUTABLE});
 const page=await browser.newPage({serviceWorkers:'block'});
 const errors=[];
 page.on('pageerror',error=>errors.push(error.message));
 page.setDefaultTimeout(5000);
 await page.route('**/*',route=>{
  const url=new URL(route.request().url());
  if(url.origin!==origin||url.pathname.startsWith('/api/'))return route.abort();
  if(url.pathname==='/')return route.fulfill({contentType:'text/html',body:'<div id="root"></div><script type="module" src="/audit-test.js"></script>'});
  return route.continue();
 });
 await page.goto(origin);
 const log=page.locator('.order-change-log');
 await log.getByText('修改日志',{exact:true}).click();
 await log.getByText('审批通过 · 待执行').waitFor();
 const latest=log.locator('section').first();
 const text=await latest.innerText();
 for(const part of ['原销售乙','管理甲（manager）','管理员','调整数量','拟修改为','测试商品','2 × ¥25','拟变更（已脱敏）'])
  assert.ok(text.includes(part),part+' missing');
 assert.doesNotMatch(text,/已生效/);
 await latest.getByText('完整修改快照').click();
 await latest.getByText(/"applicationStatus": "AUTHORIZED"/).waitFor();
 const search=page.getByLabel('搜索系统记录');
 const rows=page.locator('.system-table tbody tr');
 for(const query of ['原销售乙','n1234567','管理员','调整数量','MANAGER']){
  await search.fill(query);
  assert.equal(await rows.count(),1);
  assert.match(await rows.innerText(),/调整数量/);
 }
 await rows.getByText('修改详情').click();
 await rows.getByText('拟修改为').waitFor();
 await search.fill('历史录入员');
 assert.equal(await rows.count(),1);
 assert.doesNotMatch(await rows.innerText(),/管理员|原提交人|待执行/);
 assert.deepEqual(errors,[]);
 console.log('修改日志对比、审批状态、历史快照和系统记录检索通过');
}finally{await browser?.close();await server.close()}
