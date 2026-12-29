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
function assertTaxWarehouse(draft){
  assert.equal(draft.warehouseId,'16181624');
  assert.equal(draft.warehouseName,'亿觅国际贸易有限公司');
}
async function freshProposal({tax=true,product='domestic-product',discount='0',initialDiscount=true}={}){
  const state=await api('domestic','state');
  const reservation=await api('domestic','orders/number-reservations',{requestId:randomUUID()});
  const requestId=randomUUID(),now=timestamp();
  const order={id:reservation.orderNumber,type:'销售订单',status:'审批中',taxDeclaration:tax,approvalRequestId:requestId,
    customerId:'domestic-customer',customer:'E2E隔离测试客户（零金额）',owner:'E2E测试发起人',total:0,paid:0,
    note:'E2E隔离测试：0元，不发货，不触及真实平台',created:now,updated:now,attachments:[],
    items:[{product,qty:1,price:0,...(initialDiscount?{approvalDiscount:discount}:{})}],approvalDraft:{creditFulfillment:false,
      recipientName:'E2E测试收件人',recipientPhone:'13800000000',recipientAddress:'E2E隔离测试地址，不发货'}};
  state.orders.unshift(order);
  return {id:order.id,order,body:{data:state,revision:state.revision,requestId,approval:{recipientName:order.approvalDraft.recipientName,recipientPhone:order.approvalDraft.recipientPhone,recipientAddress:order.approvalDraft.recipientAddress,discounts:[discount]}}};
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
    if(kind==='domestic'){
      assert.equal((await api(kind,'me')).canDeclareOverseasTax,false);
      await pools[kind].query("INSERT INTO departments(id,name,status) VALUES('fixture-overseas','海外事业部','启用')");
      await pools[kind].query("UPDATE user_profiles SET department_id='fixture-overseas' WHERE name='e2e-admin'");
      assert.equal((await api(kind,'me')).canDeclareOverseasTax,true);
      await pools[kind].query('INSERT INTO feishu_identities(app_id,open_id,user_name,feishu_user_id) VALUES(?,?,?,?)',
        [`fixture-${kind}-app`,`ou_fixture_${kind}`,'e2e-admin','fixture-stable-user']);
    }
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
  async function submitDomestic(proposal){
    const result=await api('domestic',`feishu/approvals/orders/${proposal.id}/create-and-submit`,proposal.body);
    assert.ok(['QUEUED','SUBMITTING','PENDING'].includes(result.approval.status));
    const returned=result.state.orders.find(row=>row.id===proposal.id);
    if(proposal.order.taxDeclaration){
      assertTaxWarehouse(returned.approvalDraft);
      assert.equal(Number(returned.items[0].approvalDiscount),Number(proposal.body.approval.discounts[0]),'Native API response must contain the normalized approved discount');
      assert.equal(Number(returned.approvalDraft.discounts[0]),Number(proposal.body.approval.discounts[0]));
    }else{
      assert.equal(returned.approvalDraft.warehouseId,proposal.order.approvalDraft.warehouseId);
      assert.equal(returned.approvalDraft.warehouseName,proposal.order.approvalDraft.warehouseName);
    }
    const rows=await waitFor('domestic native approval reaches PENDING',()=>api('domestic','feishu/approvals'),list=>list.some(row=>row.orderId===proposal.id&&row.status==='PENDING'));
    return rows.find(row=>row.orderId===proposal.id);
  }
  async function decideDomestic(proposal,record,status){
    await json('http://feishu-fixture:3000/fixture/status',{method:'POST',body:{instanceCode:record.instanceCode,status}});
    const result=await api('domestic',`feishu/approvals/orders/${proposal.id}/sync`,{});
    assert.equal(result.status,status);return result;
  }
  const proposal=await freshProposal({discount:'2.5',initialDiscount:false});
  // An older client can still send the domestic warehouse in both copies of the plan.
  const oldWarehouse={warehouseId:'15136229',warehouseName:'亿觅科技'};
  Object.assign(proposal.order.approvalDraft,oldWarehouse);
  Object.assign(proposal.body.approval,oldWarehouse);
  Object.assign(proposal.body.approval,{recipientName:'E2E国内批准收件人',recipientPhone:'13900000000',recipientAddress:'E2E国内批准收货地址，仅隔离测试不发货'});
  function assertApprovedRecipient(order){
    for(const field of ['recipientName','recipientPhone','recipientAddress'])
      assert.equal(order.approvalDraft[field],proposal.body.approval[field],field+' must preserve the domestic approved input');
  }
  assert.equal(Object.hasOwn(proposal.order.items[0],'approvalDiscount'),false);
  const domesticApproval=await submitDomestic(proposal);
  assert.equal(await count('domestic','overseas_tax_transfers'),0);
  assert.equal(await count('overseas','domestic_tax_imports'),0);
  const pendingSource=(await api('domestic','state')).orders.find(row=>row.id===proposal.id);
  assert.equal(pendingSource.status,'审批中');
  assertTaxWarehouse(pendingSource.approvalDraft);
  assert.equal(Number(pendingSource.items[0].approvalDiscount),2.5);
  assert.equal(Number(pendingSource.approvalDraft.discounts[0]),2.5);
  assertApprovedRecipient(pendingSource);
  const [[domesticStored]]=await pools.domestic.query('SELECT payload FROM feishu_order_approvals WHERE order_id=?',[proposal.id]);
  const domesticSnapshot=JSON.parse(domesticStored.payload).orderSnapshot;
  assertTaxWarehouse(domesticSnapshot.approvalDraft);
  const sourceInstance=(await fixture()).instances.find(row=>row.instance_code===domesticApproval.instanceCode);
  const note=sourceInstance.form.find(row=>row.id==='note').value;
  assert.match(note,/亿觅国际贸易有限公司（16181624）/);
  assert.doesNotMatch(note,/亿觅科技|15136229/);
  assert.equal(Number(domesticSnapshot.items[0].approvalDiscount),2.5);
  assert.equal(Number(domesticSnapshot.approvalDraft.discounts[0]),2.5);
  assertApprovedRecipient(domesticSnapshot);
  const pendingEdit=await api('domestic','state');pendingEdit.orders.find(row=>row.id===proposal.id).note='must not alter a pending tax approval';
  await api('domestic','state',{data:pendingEdit,revision:pendingEdit.revision},400);
  await sleep(1500);
  assert.equal(await transfer(proposal.id),undefined);
  const duplicate=await api('domestic',`feishu/approvals/orders/${proposal.id}/create-and-submit`,proposal.body);
  assert.equal(duplicate.approval.orderId,proposal.id);
  assert.equal((await fixture()).calls.filter(row=>row.kind==='domestic'&&row.operation==='create').length,1);
  pass('Marked orders use domestic native approval; pending approval never transfers and duplicate submission stays idempotent');

  await decideDomestic(proposal,domesticApproval,'APPROVED');
  assert.equal((await api('domestic','state')).orders.find(row=>row.id===proposal.id).status,'已批准');
  let accepted=await waitFor('approved domestic order is delivered by real sender',()=>transfer(proposal.id),row=>row?.status==='SYNCED');
  assert.match(accepted.targetOrderId,/^DT-/);
  const targetId=accepted.targetOrderId;
  assert.equal(await count('domestic','overseas_tax_transfers'),1);
  assert.equal(await count('overseas','domestic_tax_imports'),1);assert.equal(await count('overseas','domestic_tax_customers'),1);
  assert.equal(await count('overseas','feishu_order_approvals'),0);
  assert.equal(await count('overseas','feishu_identities'),0);
  let target=(await api('overseas','state')).orders.find(row=>row.id===targetId);
  assert.equal(target.status,'已批准');assert.equal(target.domesticApprovalStatus,'APPROVED');assert.equal(target.taxDeclaration,true);assert.equal(target.taxSource,'domestic');assert.equal(target.sourceOrderNumber,proposal.id);
  assert.equal(Number(target.items[0].approvalDiscount),2.5);
  assertApprovedRecipient(target);
  assert.equal(target.items[0].product,'overseas-product');assert.notEqual(target.customerId,'domestic-customer');assert.equal(target.paid,0);
  assert.equal(accepted.approvalStatus||'','');assert.equal(accepted.domesticApprovalStatus,'APPROVED');
  assert.equal((await fixture()).calls.some(row=>row.kind==='overseas'),false);
  pass('Domestic APPROVED creates one durable transfer; receiver creates an approved domestic-origin order without bound identity, template lookup or overseas approval queue');

  const [[stored]]=await pools.domestic.query('SELECT payload FROM overseas_tax_transfers WHERE order_id=?',[proposal.id]);
  const storedTransfer=JSON.parse(stored.payload);
  const envelope=storedTransfer.envelope;
  assertTaxWarehouse(storedTransfer.orderSnapshot.approvalDraft);
  assertTaxWarehouse(envelope.order.approvalDraft);
  assertTaxWarehouse(target.approvalDraft);
  assert.deepEqual(target.rawApprovalDraft,domesticSnapshot.approvalDraft);
  pass('Domestic approval, transfer and original approval preserved overseas all carry the international warehouse despite stale domestic input');
  assert.equal(Number(storedTransfer.orderSnapshot.items[0].approvalDiscount),2.5);
  assert.equal(Number(envelope.order.items[0].approvalDiscount),2.5);
  assertApprovedRecipient(storedTransfer.orderSnapshot);assertApprovedRecipient(envelope.order);
  assert.equal(envelope.order.status,'已批准');
  const receipt=await json(urls.overseas+'/api/integrations/domestic-tax/orders',{method:'POST',body:envelope,headers:{'X-CRM-Sync-Key':syncKey}});assert.equal(receipt.orderId,targetId);
  const changed=structuredClone(envelope);changed.order.note+=' altered';
  await json(urls.overseas+'/api/integrations/domestic-tax/orders',{method:'POST',body:changed,headers:{'X-CRM-Sync-Key':syncKey},expected:409});
  const locked=await api('domestic','state');locked.orders.find(row=>row.id===proposal.id).note='cannot change approved tax source';
  await api('domestic','state',{data:locked,revision:locked.revision},400);
  await sleep(Math.max(1500,50000-(Date.now()-started)));
  assert.equal(await count('overseas','feishu_order_approvals'),0);
  assert.equal((await fixture()).calls.some(row=>row.kind==='overseas'),false);
  assert.equal((await api('overseas','state')).orders.find(row=>row.id===targetId).status,'已批准');
  pass('Receiver replay is idempotent, changed payload and source edits fail, and the original overseas scheduler never re-approves the imported order');

  await pools.overseas.query('INSERT INTO feishu_identities(app_id,open_id,user_name,feishu_user_id) VALUES(?,?,?,?)',
    ['fixture-overseas-app','ou_fixture_overseas','e2e-admin','fixture-stable-user']);
  await json('http://feishu-fixture:3000/fixture/definitions',{method:'POST',body:{kind:'overseas',enabled:true}});
  target=(await api('overseas','state')).orders.find(row=>row.id===targetId);
  const importedApprovalInput={orderUpdated:target.updated,recipientName:'不得再次送审的导入单',recipientPhone:'13800000000',recipientAddress:'隔离测试地址',discounts:target.items.map(item=>String(item.approvalDiscount??'0'))};
  assert.deepEqual(importedApprovalInput.discounts,['2.5']);
  const deniedSubmit=await api('overseas',`feishu/approvals/orders/${targetId}/submit`,importedApprovalInput,409);
  assert.match(deniedSubmit.error||'',/国内|同步|来源|导入/);
  for(const type of ['销售订单','预收款订单']){
    const forged=await api('overseas','state'),imported=forged.orders.find(row=>row.id===targetId);
    imported.status='审批中';imported.type=type;
    for(const field of ['taxSource','taxDeclaration','sourceOrderId','sourceOrderNumber','domesticApprovalStatus'])delete imported[field];
    await api('overseas',`feishu/approvals/orders/${targetId}/create-and-submit`,{data:forged,revision:forged.revision,approval:importedApprovalInput},409);
  }
  assert.equal(await count('overseas','feishu_order_approvals'),0);
  assert.equal((await fixture()).instances.filter(row=>row.kind==='overseas').length,0);
  target=(await api('overseas','state')).orders.find(row=>row.id===targetId);
  assert.equal(target.status,'已批准');assert.equal(target.domesticApprovalStatus,'APPROVED');assert.equal(Number(target.items[0].approvalDiscount),2.5);
  pass('Imported approved orders reject submit and forged create-and-submit even after removing origin fields or changing to prepayment; no overseas instance is created');

  async function createLocalOverseas(type){
    const current=await api('overseas','state'),customer=current.customers[0],now=timestamp(),deposit=type==='预收款订单';
    const id='E2E-LOCAL-'+(deposit?'DEPOSIT-':'SALE-')+randomUUID();
    const order={id,type,status:'审批中',customerId:customer.id,customer:customer.name,owner:'E2E测试发起人',total:0,paid:0,
      method:deposit?'银行转账':'',note:'海外人员手工新建E2E隔离零金额单，不收款不发货',created:now,updated:now,
      items:deposit?[]:[{product:'overseas-product',qty:1,price:0,approvalDiscount:'2.5'}],attachments:[]};
    current.orders.unshift(order);
    const approval={recipientName:'海外本地新建测试收件人',recipientPhone:'13800000000',recipientAddress:'海外本地新建测试地址',discounts:order.items.map(item=>item.approvalDiscount)};
    const result=await api('overseas',`feishu/approvals/orders/${id}/create-and-submit`,{data:current,revision:current.revision,approval});
    assert.ok(['QUEUED','SUBMITTING','PENDING'].includes(result.approval.status));
    const rows=await waitFor('locally-created overseas '+type+' reaches native PENDING',()=>api('overseas','feishu/approvals'),list=>list.some(row=>row.orderId===id&&row.status==='PENDING'));
    const record=rows.find(row=>row.orderId===id),upstream=await fixture(),instance=upstream.instances.find(row=>row.instance_code===record.instanceCode);
    assert.ok(instance);assert.equal(instance.open_id,'ou_fixture_overseas');assert.equal(instance.approval_code,'overseas-sales-e2e');
    const values=Object.fromEntries(instance.form.map(row=>[row.id,row.value]));
    assert.equal(values.type,deposit?'deposit':'sale');assert.equal(Number(values.total),0);
    if(!deposit)assert.deepEqual(discountValues(instance.form).map(Number),[2.5]);
    assert.equal((await api('overseas','state')).orders.find(row=>row.id===id).taxSource,undefined);
    return {id,instanceCode:record.instanceCode};
  }
  function discountValues(node){
    if(Array.isArray(node))return node.flatMap(discountValues);
    if(node&&typeof node==='object')return [...(node.id==='discount'?[node.value]:[]),...Object.values(node).flatMap(discountValues)];
    return [];
  }
  const localSale=await createLocalOverseas('销售订单'),localDeposit=await createLocalOverseas('预收款订单');
  assert.equal(await count('overseas','feishu_order_approvals'),2);
  assert.deepEqual(discountValues(sourceInstance.form).map(Number),[2.5]);
  assert.equal((await api('overseas','feishu/approvals')).some(row=>row.orderId===targetId),false);
  const firstSyncUpdatedAt=accepted.updatedAt;
  accepted=await waitFor('domestic sender polls approved imported status without inventing overseas order approval',()=>transfer(proposal.id),row=>row?.domesticApprovalStatus==='APPROVED'&&row.targetStatus==='已批准'&&!(row.approvalStatus||'')&&row.updatedAt!==firstSyncUpdatedAt);
  assert.equal((await api('domestic','state')).orders.find(row=>row.id===proposal.id).status,'已批准');
  pass('Overseas users can still create local sales and prepayment native approvals; imported order retains only its domestic approval provenance');

  const rejected=await freshProposal();const rejectedApproval=await submitDomestic(rejected);
  await decideDomestic(rejected,rejectedApproval,'REJECTED');await sleep(1500);
  assert.equal(await transfer(rejected.id),undefined);assert.equal(await count('overseas','domestic_tax_imports'),1);
  pass('Domestic rejection never creates a transfer or an overseas order');

  const cancelled=await freshProposal();await submitDomestic(cancelled);
  const cancelledResult=await api('domestic',`feishu/approvals/orders/${cancelled.id}/cancel`,{});
  assert.equal(cancelledResult.approval.status,'CANCELED');assert.equal(cancelledResult.state.orders.find(row=>row.id===cancelled.id).status,'已取消');
  await sleep(1500);assert.equal(await transfer(cancelled.id),undefined);assert.equal(await count('overseas','domestic_tax_imports'),1);
  pass('Original initiator withdrawal through the real domestic cancellation API never transfers the order');

  const retryProposal=await freshProposal({product:'domestic-missing-product'});
  assert.equal(retryProposal.order.approvalDraft.warehouseId,undefined);
  assert.equal(retryProposal.body.approval.warehouseId,undefined);
  const retryApproval=await submitDomestic(retryProposal);
  assert.equal(await transfer(retryProposal.id),undefined);
  await decideDomestic(retryProposal,retryApproval,'APPROVED');
  const failed=await waitFor('approved source with missing overseas SKU fails delivery',()=>transfer(retryProposal.id),row=>row?.status==='FAILED');
  assert.match(failed.message,/商品|SKU|匹配/);assert.equal(await count('overseas','domestic_tax_imports'),1);
  const foreign=await rawState('overseas');foreign.products.push(product('overseas-missing-product','E2E-MISSING-SKU'));foreign.revision++;await writeState('overseas',foreign);
  await api('domestic',`tax-transfers/orders/${retryProposal.id}/retry`,{});
  const retried=await waitFor('failed approved transfer is retried by sender',()=>transfer(retryProposal.id),row=>row?.status==='SYNCED');
  assert.match(retried.targetOrderId,/^DT-/);assert.notEqual(retried.targetOrderId,targetId);assert.equal(await count('overseas','domestic_tax_imports'),2);
  const retriedOrder=(await api('overseas','state')).orders.find(row=>row.id===retried.targetOrderId);
  assert.equal(retriedOrder.status,'已批准');
  assertTaxWarehouse(retriedOrder.rawApprovalDraft);
  assert.equal(retried.domesticApprovalStatus,'APPROVED');
  assert.equal(await count('overseas','feishu_order_approvals'),2);
  await api('domestic',`tax-transfers/orders/${retryProposal.id}/retry`,{});
  assert.equal((await transfer(retryProposal.id)).targetOrderId,retried.targetOrderId);
  pass('Only approved-source delivery failures are retried; retries keep the imported approved order unique and create no extra overseas approval');

  const ordinary=await freshProposal({tax:false});delete ordinary.body.data.orders.find(row=>row.id===ordinary.id).taxDeclaration;
  const ordinaryApproval=await submitDomestic(ordinary);await decideDomestic(ordinary,ordinaryApproval,'APPROVED');await sleep(1500);
  const finalFixture=await fixture();
  assert.equal((await api('domestic','tax-transfers')).some(row=>row.orderId===ordinary.id),false);
  assert.equal(await count('overseas','domestic_tax_imports'),2);
  for(const kind of ['domestic','overseas'])for(const table of ['receipts','jst_shipments'])assert.equal(await count(kind,table),0,kind+' '+table);
  assert.equal(await count('domestic','jst_credit_pushes'),0);
  assert.equal(finalFixture.instances.filter(row=>row.kind==='overseas').length,2);
  await api('overseas',`feishu/approvals/orders/${localSale.id}/sync`,{});
  const verifiedFixture=await fixture();
  for(const kind of ['domestic','overseas'])for(const operation of ['token','definition','create','instance'])
    assert.ok(verifiedFixture.calls.some(row=>row.kind===kind&&row.operation===operation),kind+' '+operation);
  assert.equal(verifiedFixture.calls.some(row=>row.operation==='unexpected'),false);
  pass('Unmarked orders retain domestic native approval without transferring, and no case creates ERP tasks, shipments or receipts');
  return {sourceOrderId:proposal.id,targetOrderId:targetId,retrySourceOrderId:retryProposal.id,retryTargetOrderId:retried.targetOrderId,ordinaryOrderId:ordinary.id,localOverseasSaleId:localSale.id,localOverseasDepositId:localDeposit.id,rejectedSourceOrderId:rejected.id,cancelledSourceOrderId:cancelled.id,
    approvedDiscount:2.5,discountOrigin:'approval.discounts only; initial source line omitted approvalDiscount',databaseNames:dbNames,externalPlatform:'Local Feishu HTTP fixture; no real Feishu platform or ERP calls',checks};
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
