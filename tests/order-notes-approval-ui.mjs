// Synthetic, local-only hook test. Set PLAYWRIGHT_MODULE to a playwright-core module path.
import assert from 'node:assert/strict';
import {createServer} from 'vite';
const {chromium}=await import(process.env.PLAYWRIGHT_MODULE||'playwright-core');
const fixture=`
 import React from 'react';
 import {createRoot} from 'react-dom/client';
 import OrderNotesApproval,{useNotesApproval} from '/src/OrderNotesApproval.jsx';
 window.calls=[];window.updates=[];
 const pending={id:'request-1',instanceCode:'test-instance',status:'PENDING',canSubmit:false,proposedNote:'测试备注'};
 const applied={...pending,status:'APPROVED',applicationStatus:'APPLIED',canSubmit:true};
 async function api(path,body,options){
  window.calls.push({path,body});
  if(path.endsWith('/flow'))return new Promise(resolve=>{
   window.signal=options.signal;
   window.releaseFlow=()=>resolve({nodes:[{id:'prior',name:'旧审批人',status:'APPROVED'}]});
  });
  if(path.startsWith('orders/slow/'))return new Promise(resolve=>{window.release=()=>resolve({...pending,proposedNote:'旧订单'})});
  if(path.startsWith('orders/error/')&&window.fail)throw Error('临时失败');
  if(path.endsWith('/sync')||window.finished)return applied;
  return pending;
 }
 function Fixture(){
  const [order,setOrder]=React.useState('');
  window.selectOrder=setOrder;
  const approval=useNotesApproval(api,order);
  window.reload=approval.reload;
  return React.createElement(OrderNotesApproval,{approval,onSynced:value=>window.updates.push(value.status)});
 }
 createRoot(document.getElementById('root')).render(React.createElement(Fixture));
`;
const server=await createServer({configFile:false,envFile:false,logLevel:'error',
 server:{host:'127.0.0.1',port:0,hmr:false,ws:false,watch:null},
 plugins:[{name:'notes-fixture',resolveId:id=>id==='/notes-test.js'?id:null,load:id=>id==='/notes-test.js'?fixture:null}]});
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
  if(url.pathname==='/')return route.fulfill({contentType:'text/html',body:'<div id="root"></div><script type="module" src="/notes-test.js"></script>'});
  return route.continue();
 });
 await page.clock.install();
 await page.goto(origin);
 await page.waitForFunction(()=>typeof window.selectOrder==='function');
 assert.equal(await page.evaluate(()=>calls.length),0);
 await page.evaluate(()=>selectOrder('slow'));
 await page.waitForFunction(()=>typeof window.release==='function');
 await page.evaluate(()=>selectOrder('test/1'));
 await page.getByText(/测试备注/).waitFor();
 await page.evaluate(()=>release());
 await page.clock.fastForward(16000);
 assert.equal(await page.getByText(/旧订单/).count(),0);
 assert.deepEqual(await page.evaluate(()=>calls.map(c=>c.path)),[
  'orders/slow/notes-approval','orders/test%2F1/notes-approval','orders/test%2F1/notes-approval']);
 await page.evaluate(()=>{window.finished=true});
 await page.clock.fastForward(16000);
 await page.getByText('已通过并生效').waitFor();
 await page.waitForFunction(()=>updates.length===1);
 await page.clock.fastForward(45000);
 assert.equal(await page.evaluate(()=>calls.length),4);
 await page.evaluate(()=>reload());
 await page.evaluate(()=>{window.finished=false;window.fail=true;selectOrder('error')});
 await page.getByRole('alert').waitFor();
 await page.evaluate(()=>{window.fail=false});
 await page.getByRole('button',{name:'重新读取备注审批'}).click();
 await page.getByRole('button',{name:'同步备注审批'}).click();
 await page.waitForFunction(()=>updates.length===2);
 assert.deepEqual(await page.evaluate(()=>calls.at(-1)),{path:'orders/error/notes-approval/sync',body:{}});
 assert.deepEqual(await page.evaluate(()=>updates),['APPROVED','APPROVED']);
 await page.getByRole('button',{name:'查看审批人'}).click();
 await page.waitForFunction(()=>typeof window.releaseFlow==='function');
 await page.evaluate(()=>selectOrder('another'));
 await page.waitForFunction(()=>signal.aborted);
 await page.evaluate(()=>releaseFlow());
 await page.getByRole('button',{name:'查看审批人'}).waitFor();
 assert.equal(await page.getByText('旧审批人').count(),0);
 assert.equal(await page.evaluate(()=>calls.filter(call=>call.path.endsWith('/flow')).length),1);
 assert.deepEqual(errors,[]);
 console.log('备注审批切单隔离、自动轮询、终态回调、失败重读与手动同步通过');
}finally{
 await browser?.close();
 await server.close();
}
