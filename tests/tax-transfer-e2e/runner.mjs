import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {mkdir,writeFile} from 'node:fs/promises';
import mysql from 'mysql2/promise';

const started=Date.now(),checks=[];
const dbNames={domestic:'emiecrm_domestic_tax_e2e_test',overseas:'emiecrm_overseas_tax_e2e_test'};
const urls={domestic:'http://domestic-crm:5174',overseas:'http://overseas-crm:5174'};
const syncKey='fixture-tax-sync-key-longer-than-32-characters';
const pools={},tokens={};
const timestamp=()=>new Date().toLocaleString('sv-SE',{timeZone:'Asia/Shanghai'});
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
function pass(name,details={}){checks.push({name,...details});console.log('PASS '+name);}
async function json(url,{method='GET',body,headers={},expected=200}={}){
  const response=await fetch(url,{method,headers:{'content-type':'application/json',...headers},body:body===undefined?undefined:JSON.stringify(body),signal:AbortSignal.timeout(15000)});
  const value=await response.json();assert.equal(response.status,expected,`${method} ${new URL(url).pathname}: ${JSON.stringify(value)}`);return value;
}
const api=(kind,path,body,expected=200)=>json(`${urls[kind]}/api/${path}`,{method:body===undefined?'GET':'POST',body,expected,headers:{Authorization:'Bearer '+tokens[kind]}});
const fixture=()=>json('http://feishu-fixture:3000/fixture/state');
async function waitFor(name,read,accept,timeout=160000){
  const until=Date.now()+timeout;let latest;
  while(Date.now()<until){latest=await read();if(accept(latest))return latest;await sleep(1000);}
  assert.fail(`Timed out waiting for ${name}: ${JSON.stringify(latest)}`);
}
async function count(kind,table){assert.match(table,/^[a-z_]+$/);const [[row]]=await pools[kind].query('SELECT COUNT(*) AS n FROM '+table);return Number(row.n);}
async function rawState(kind){const [[row]]=await pools[kind].query('SELECT payload FROM state WHERE id=1');return row?.payload?JSON.parse(row.payload):null;}
async function writeState(kind,state){await pools[kind].query('UPDATE state SET payload=? WHERE id=1',[JSON.stringify(state)]);}
async function transfer(id){return (await api('domestic','tax-transfers')).find(row=>row.orderId===id);}
async function freshProposal({tax=true,product='domestic-product'}={}){
  const state=await api('domestic','state');
  const reservation=await api('domestic','orders/number-reservations',{requestId:randomUUID()});
  const requestId=randomUUID(),now=timestamp();
  const order={id:reservation.orderNumber,type:'销售订单',status:'审批中',taxDeclaration:tax,approvalRequestId:requestId,
    customerId:'domestic-customer',customer:'E2E隔离测试客户（零金额）',owner:'E2E测试发起人',total:0,paid:0,
    note:'E2E隔离测试：0元，不发货，不触及真实平台',created:now,updated:now,attachments:[],
    items:[{product,qty:1,price:0,approvalDiscount:'0'}],approvalDraft:{creditFulfillment:false,
      recipientName:'E2E测试收件人',recipientPhone:'13800000000',recipientAddress:'E2E隔离测试地址，不发货'}};
  state.orders.unshift(order);
  return {id:order.id,order,body:{data:state,revision:state.revision,requestId}};
}
async function execute(){
  for(const kind of ['domestic','overseas']){
    const status=await json(urls[kind]+'/api/status');assert.equal(status.testMode,true);assert.equal(status.backend,'java');assert.equal(status.setup,false,'Fixture must start with an empty account database');
    pools[kind]=mysql.createPool({host:kind+'-mysql',user:'root',password:'fixture-tax-root-only',database:dbNames[kind],connectionLimit:3});
    const [[database]]=await pools[kind].query('SELECT DATABASE() AS name');assert.equal(database.name,dbNames[kind]);assert.ok(database.name.endsWith('_test'));
    assert.equal(await count(kind,'receipts'),0);assert.equal(await count(kind,'feishu_order_approvals'),0);
    const current=await rawState(kind);assert.ok(!current||!current.orders?.length,'Fixture must not contain orders');
    await api(kind,'setup',{name:'e2e-admin',password:'fixture-e2e-password'});
    tokens[kind]=(await api(kind,'login',{name:'e2e-admin',password:'fixture-e2e-password'})).token;
    assert.ok(tokens[kind]);
    await pools[kind].query("INSERT INTO user_profiles(name,display_name,status) VALUES('e2e-admin','E2E测试发起人','启用') ON DUPLICATE KEY UPDATE display_name=VALUES(display_name),status='启用'");
    await pools[kind].query('INSERT INTO feishu_identities(app_id,open_id,user_name,feishu_user_id) VALUES(?,?,?,?)',
      [`fixture-${kind}-app`,`ou_fixture_${kind}`,'e2e-admin','fixture-stable-user']);
  }
  pass('Both real applications and SQL connections are confined to independent disposable test databases');
  for(const kind of ['domestic','overseas']){
    const response=await fetch(urls[kind]+'/api/state');assert.equal(response.status,401);
  }
  await json(urls.overseas+'/api/integrations/domestic-tax/orders',{method:'POST',body:{},expected:401});
  await json(urls.overseas+'/api/integrations/domestic-tax/orders',{method:'POST',body:{},headers:{'X-CRM-Sync-Key':'wrong-fixture-key'},expected:401});
  pass('Real bearer authentication and machine sync-key authentication reject unauthenticated requests');
  const product=(id,sku)=>({id,name:'E2E聚水潭目录测试商品',model:'E2E-MODEL',code:sku,price:0,unit:'件',source:'jushuitan',enabled:true,jstSku:sku,jstEnvironment:'production'});
  await writeState('domestic',{revision:0,orders:[],customers:[{id:'domestic-customer',name:'E2E隔离测试客户（零金额）',entity:'E2E测试主体',owner:'E2E测试发起人',status:'潜在客户',channel:'其他',contact:'E2E收件人',phone:'13800000000',balance:0}],products:[product('domestic-product','E2E-TAX-SKU'),product('domestic-missing-product','E2E-MISSING-SKU')]});
  await writeState('overseas',{revision:0,orders:[],customers:[],products:[product('overseas-product','E2E-TAX-SKU')]});
  assert.equal((await api('domestic','tax-transfers/config')).enabled,true);
  const proposal=await freshProposal();
  const result=await api('domestic',`tax-transfers/orders/${proposal.id}/submit`,proposal.body);
  assert.equal(result.transfer.status,'QUEUED');assert.equal(result.state.orders[0].status,'审批中');
  let accepted=await waitFor('real sender reaches real overseas receiver',()=>transfer(proposal.id),row=>row?.status==='SYNCED');
  assert.match(accepted.targetOrderId,/^DT-/);
  const targetId=accepted.targetOrderId;
  assert.equal(await count('overseas','domestic_tax_imports'),1);assert.equal(await count('overseas','domestic_tax_customers'),1);
  assert.equal(await count('overseas','feishu_order_approvals'),1);
  assert.equal(await count('domestic','feishu_order_approvals'),0);assert.equal(await count('domestic','jst_credit_pushes'),0);
  let target=(await api('overseas','state')).orders.find(row=>row.id===targetId);
  assert.equal(target.taxDeclaration,true);assert.equal(target.taxSource,'domestic');assert.equal(target.sourceOrderNumber,proposal.id);
  assert.equal(target.items[0].product,'overseas-product');assert.notEqual(target.customerId,'domestic-customer');assert.equal(target.paid,0);
  pass('Real domestic submit and background sender create one foreign order, customer mapping, SKU mapping and overseas approval queue');

  const duplicate=await api('domestic',`tax-transfers/orders/${proposal.id}/submit`,proposal.body);assert.equal(duplicate.transfer.targetOrderId,targetId);
  const [[stored]]=await pools.domestic.query('SELECT payload FROM overseas_tax_transfers WHERE order_id=?',[proposal.id]);
  const envelope=JSON.parse(stored.payload).envelope;
  const receipt=await json(urls.overseas+'/api/integrations/domestic-tax/orders',{method:'POST',body:envelope,headers:{'X-CRM-Sync-Key':syncKey}});assert.equal(receipt.orderId,targetId);
  const changed=structuredClone(envelope);changed.order.note+=' altered';
  await json(urls.overseas+'/api/integrations/domestic-tax/orders',{method:'POST',body:changed,headers:{'X-CRM-Sync-Key':syncKey},expected:409});
  assert.equal(await count('overseas','domestic_tax_imports'),1);assert.equal(await count('overseas','feishu_order_approvals'),1);
  const locked=await api('domestic','state');locked.orders.find(row=>row.id===proposal.id).note='cannot change transferred source';
  await api('domestic','state',{data:locked,revision:locked.revision},400);
  pass('Duplicate source submission and receiver replay remain idempotent; changed replay and source edits are rejected');

  const pending=await waitFor('unmodified overseas scheduler dispatches to native HTTP client',()=>api('overseas','feishu/approvals'),rows=>rows.some(row=>row.orderId===targetId&&row.status==='PENDING'));
  const approval=pending.find(row=>row.orderId===targetId);
  const upstream=await fixture(),instance=upstream.instances.find(row=>row.instance_code===approval.instanceCode);
  assert.ok(instance);assert.equal(instance.approval_code,'overseas-sales-e2e');assert.equal(instance.open_id,'ou_fixture_overseas');
  assert.equal(upstream.calls.filter(row=>row.kind==='overseas'&&row.operation==='create').length,1);
  const inputs=Object.fromEntries(instance.form.map(row=>[row.id,row.value]));
  assert.equal(inputs.recipient,'E2E测试收件人');assert.equal(inputs.phone,'13800000000');assert.equal(inputs.address,'E2E隔离测试地址，不发货');
  assert.ok(JSON.stringify(inputs.items).includes('E2E-TAX-SKU'));assert.equal(Number(inputs.total),0);
  await json('http://feishu-fixture:3000/fixture/status',{method:'POST',body:{instanceCode:approval.instanceCode,status:'APPROVED'}});
  const approved=await api('overseas',`feishu/approvals/orders/${targetId}/sync`,{});assert.equal(approved.status,'APPROVED');
  target=(await api('overseas','state')).orders.find(row=>row.id===targetId);assert.equal(target.status,'已批准');
  accepted=await waitFor('domestic scheduler polls actual receiver approval status',()=>transfer(proposal.id),row=>row?.approvalStatus==='APPROVED');
  assert.equal(accepted.targetOrderId,targetId);assert.equal((await api('domestic','state')).orders.find(row=>row.id===proposal.id).status,'审批中');
  pass('Real native clients perform token, template, create and instance HTTP calls; overseas approval result reaches domestic summary through scheduler');

  const retryProposal=await freshProposal({product:'domestic-missing-product'});
  await api('domestic',`tax-transfers/orders/${retryProposal.id}/submit`,retryProposal.body);
  const failed=await waitFor('missing overseas catalog produces a real failed transfer',()=>transfer(retryProposal.id),row=>row?.status==='FAILED');
  assert.match(failed.message,/商品|SKU|匹配/);assert.equal(await count('overseas','domestic_tax_imports'),1);
  const foreign=await rawState('overseas');foreign.products.push(product('overseas-missing-product','E2E-MISSING-SKU'));foreign.revision++;await writeState('overseas',foreign);
  await api('domestic',`tax-transfers/orders/${retryProposal.id}/retry`,{});
  const retried=await waitFor('manual retry is delivered by real background sender',()=>transfer(retryProposal.id),row=>row?.status==='SYNCED');
  assert.match(retried.targetOrderId,/^DT-/);assert.notEqual(retried.targetOrderId,targetId);assert.equal(await count('overseas','domestic_tax_imports'),2);
  await api('domestic',`tax-transfers/orders/${retryProposal.id}/retry`,{});
  assert.equal((await transfer(retryProposal.id)).targetOrderId,retried.targetOrderId);
  pass('A real missing-SKU receiver failure rolls back cleanly and later retries safely through sender and receiver');

  const ordinary=await freshProposal({tax:false});
  const ordinaryBody={...ordinary.body,approval:{}};
  delete ordinaryBody.data.orders.find(row=>row.id===ordinary.id).taxDeclaration;
  const normal=await api('domestic',`feishu/approvals/orders/${ordinary.id}/create-and-submit`,ordinaryBody);
  assert.ok(['QUEUED','SUBMITTING','PENDING'].includes(normal.approval.status));
  await waitFor('ordinary domestic order uses its own native approval client',()=>api('domestic','feishu/approvals'),rows=>rows.some(row=>row.orderId===ordinary.id&&row.status==='PENDING'));
  const finalFixture=await fixture();assert.equal(finalFixture.instances.filter(row=>row.kind==='domestic').length,1);
  assert.equal((await api('domestic','tax-transfers')).some(row=>row.orderId===ordinary.id),false);
  assert.equal(await count('overseas','domestic_tax_imports'),2);
  for(const kind of ['domestic','overseas'])for(const table of ['receipts','jst_shipments'])assert.equal(await count(kind,table),0,kind+' '+table);
  assert.equal(await count('domestic','jst_credit_pushes'),0);
  for(const kind of ['domestic','overseas'])for(const operation of ['token','definition','create','instance']){
    if(kind==='domestic'&&operation==='instance')continue;
    assert.ok(finalFixture.calls.some(row=>row.kind===kind&&row.operation===operation),kind+' '+operation);
  }
  assert.equal(finalFixture.calls.some(row=>row.operation==='unexpected'),false);
  pass('Unmarked zero-value order still takes domestic approval and creates no cross-system transfer or ERP/receipt activity');
  return {sourceOrderId:proposal.id,targetOrderId:targetId,retrySourceOrderId:retryProposal.id,retryTargetOrderId:retried.targetOrderId,ordinaryOrderId:ordinary.id,
    databaseNames:dbNames,externalPlatform:'Local Feishu HTTP fixture; no real Feishu platform or ERP calls',checks};
}

let report;
try{report={success:true,...await execute()};}
catch(error){report={success:false,error:error.message,checks};console.error(error.stack);process.exitCode=1;}
finally{
  await Promise.all(Object.values(pools).map(pool=>pool.end()));
  await mkdir('/artifacts',{recursive:true});
  await writeFile('/artifacts/report.json',JSON.stringify({...report,elapsedSeconds:Math.round((Date.now()-started)/1000)},null,2)+'\n');
  console.log(JSON.stringify({success:report.success,checks:checks.length,elapsedSeconds:Math.round((Date.now()-started)/1000),realFeishuPlatform:false}));
}
