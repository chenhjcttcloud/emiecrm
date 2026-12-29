import {test} from 'node:test';
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import mysql from 'mysql2/promise';

const base=process.env.CRM_TEST_BASE_URL;
if(!base)throw Error('必须设置隔离测试API地址');

test('订单编辑HTTP合同：局部并发、幂等恢复及部分数据防误写',async t=>{
  assert.equal(process.env.CRM_DB_NAME,'emiecrm_order_editor_contract_test','仅允许专用可丢弃数据库');
  const status=await(await fetch(base+'/api/status')).json();
  assert.equal(status.testMode,true);
  const pool=mysql.createPool({host:process.env.CRM_DB_HOST,port:Number(process.env.CRM_DB_PORT||3306),
    user:process.env.CRM_DB_USER,password:process.env.CRM_DB_PASSWORD,database:process.env.CRM_DB_NAME,connectionLimit:4});
  let token='',original,originalReceipts;
  const reservationKeys=[],requestKeys=[];
  const request=async(path,body,expected=200,authenticated=true)=>{
    const response=await fetch(base+'/api/'+path,{method:body===undefined?'GET':'POST',
      headers:{'Content-Type':'application/json',...(authenticated&&token?{Authorization:'Bearer '+token}:{})},
      body:body===undefined?undefined:JSON.stringify(body)});
    const data=await response.json();
    assert.equal(response.status,expected,JSON.stringify(data));
    return {data,response};
  };
  const readState=async()=>JSON.parse((await pool.query('SELECT payload FROM state WHERE id=1'))[0][0].payload);
  const writeState=async state=>pool.query('UPDATE state SET payload=? WHERE id=1',[JSON.stringify(state)]);
  const reserve=async()=>{
    const requestId=randomUUID();reservationKeys.push(requestId);
    return (await request('orders/number-reservations',{requestId})).data.orderNumber;
  };
  const body=(context,order,requestId=randomUUID())=>{
    requestKeys.push(requestId);
    return {requestId,order,baseOrderEtag:context.orderEtag,
      references:{customer:{id:order.customerId,etag:context.referenceEtags.customers[order.customerId]},
        products:[...new Set(order.items.map(item=>item.product))].map(id=>({id,etag:context.referenceEtags.products[id]}))}};
  };
  const compact=result=>{
    assert.equal(result.compact,true);assert.ok(result.order?.id);assert.ok(result.orderEtag);
    for(const key of ['state','data','orders','customers','products'])assert.equal(Object.hasOwn(result,key),false,key);
    assert.ok(Buffer.byteLength(JSON.stringify(result))<16_384,'单订单结果不能携带历史业务文档');
  };
  const counts=async()=>{
    const tables=['order_editor_requests','audit','receipts','feishu_order_approvals','jst_credit_pushes'];
    return Object.fromEntries(await Promise.all(tables.map(async table=>[table,Number((await pool.query('SELECT COUNT(*) AS n FROM '+table))[0][0].n)])));
  };
  const zeroWrite=async action=>{
    const reservations=async()=>(await pool.query('SELECT order_number,consumed FROM order_number_reservations ORDER BY order_number'))[0];
    const before=await readState(),beforeCounts=await counts(),beforeReservations=await reservations();await action();
    assert.deepEqual(await readState(),before);assert.deepEqual(await counts(),beforeCounts);
    assert.deepEqual(await reservations(),beforeReservations,'拒绝请求不得消耗预留订单号');
  };
  try{
    assert.equal((await pool.query('SELECT DATABASE() AS n'))[0][0].n,process.env.CRM_DB_NAME);
    if(!status.setup)await request('setup',{name:'admin',password:'test-password'});
    token=(await request('login',{name:'admin',password:'test-password'})).data.token;
    original=(await pool.query('SELECT payload FROM state WHERE id=1'))[0][0].payload;
    originalReceipts=(await pool.query('SELECT seq,id,payload FROM receipts ORDER BY seq'))[0];
    await pool.query('DELETE FROM receipts');
    const source={system:'legacy-feishu-crm',id:'editor-http-source',sha256:'a'.repeat(64),fileName:'synthetic.xlsx',sheet:'Sheet1',rowNumber:2,importedAt:'2026-12-14T00:00:00Z',fields:{ID:'editor-http-source',客户名称:'HTTP合同测试客户',预收款金额:'0'}};
    const fixture={revision:9100,customers:[{id:'editor-http-customer',name:'HTTP合同测试客户',entity:'测试主体',owner:'admin',contact:'测试联系人',phone:'13800000000',balance:0,openingBalance:0,legacySource:source}],
      products:[{id:'editor-http-product',name:'HTTP测试商品',code:'001',jstSku:'001',source:'jushuitan',enabled:true,unit:'件',price:1,stock:10}],
      orders:[{id:'editor-http-unrelated',type:'预收款订单',status:'草稿',customerId:'editor-http-customer',customer:'HTTP合同测试客户',owner:'admin',total:0,paid:0,items:[],note:'原始备注'}]};
    await writeState(fixture);
    await t.test('context私有且不包含历史订单；未登录请求拒绝',async()=>{
      await request('orders/editor-context',undefined,401,false);
      const {data,response}=await request('orders/editor-context');
      assert.match(response.headers.get('cache-control'),/no-store/);
      assert.equal(data.editorContext,true);assert.equal(data.displayOnly,true);
      assert.equal(data.order,null);assert.equal(data.orderEtag,null);
      assert.equal(Object.hasOwn(data,'orders'),false);assert.equal(data.customers.length,1);assert.equal(data.products.length,1);
      assert.ok(data.referenceEtags.customers['editor-http-customer']);assert.ok(data.referenceEtags.products['editor-http-product']);
      assert.equal(Object.hasOwn(data.products[0],'stock'),false);
    });
    let orderId,first,firstBody;
    await t.test('其他订单和余额变化不阻塞新单，完整保留服务端最新数据',async()=>{
      const context=(await request('orders/editor-context')).data;orderId=await reserve();
      const changed=await readState();changed.revision++;changed.orders[0].note='其他操作已更新';
      changed.customers[0].openingBalance=10;changed.customers[0].balance=10;changed.customers[0].legacySource.fields.预收款金额='10';changed.products[0].stock=999;
      await writeState(changed);
      firstBody=body(context,{id:orderId,type:'预收款订单',status:'草稿',customerId:'editor-http-customer',owner:'admin',total:1,items:[],note:'我的订单'});
      const auditStart=Number((await pool.query('SELECT COALESCE(MAX(seq),0) AS n FROM audit'))[0][0].n);
      const beforeCounts=await counts();first=(await request('orders/'+orderId+'/editor-draft',firstBody)).data;compact(first);
      assert.equal(first.requestId,firstBody.requestId);assert.equal(first.order.id,orderId);
      const state=await readState();assert.equal(state.orders.find(o=>o.id==='editor-http-unrelated').note,'其他操作已更新');
      assert.equal(state.customers[0].balance,10);assert.equal(state.products[0].stock,999);assert.equal(state.revision,changed.revision+1);
      assert.equal((await counts()).order_editor_requests,beforeCounts.order_editor_requests+1);
      const [claim]=await pool.query('SELECT consumed FROM order_number_reservations WHERE order_number=?',[orderId]);assert.equal(Number(claim[0].consumed),1);
      const [noise]=await pool.query("SELECT COUNT(*) AS n FROM audit WHERE seq>? AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.details.type'))='CUSTOMER_CHANGE'",[auditStart]);assert.equal(Number(noise[0].n),0);
    });
    let latest;
    await t.test('当前订单冲突零写；成功编号重放返回当前视图且不会再次应用',async()=>{
      const context=(await request('orders/editor-context?orderId='+orderId)).data;
      assert.equal(context.order.id,orderId);assert.equal(context.orderEtag,first.orderEtag);
      const second=body(context,{...firstBody.order,note:'后续修改'});
      latest=(await request('orders/'+orderId+'/editor-draft',second)).data;compact(latest);
      const stale=body(context,{...firstBody.order,note:'过期的修改'});
      await zeroWrite(()=>request('orders/'+orderId+'/editor-draft',stale,409));
      const before=await readState(),beforeCounts=await counts();
      const replay=(await request('orders/'+orderId+'/editor-draft',firstBody)).data;compact(replay);
      assert.equal(replay.order.note,'后续修改');assert.equal(replay.orderEtag,latest.orderEtag);
      const lookup=(await request('orders/'+orderId+'/editor-requests/'+firstBody.requestId)).data;
      assert.equal(lookup.found,true);assert.equal(lookup.order.note,'后续修改');
      const missing=(await request('orders/'+orderId+'/editor-requests/'+randomUUID())).data;assert.equal(missing.found,false);
      await request('orders/'+orderId+'/editor-requests/'+firstBody.requestId,undefined,401,false);
      assert.deepEqual(await readState(),before);assert.deepEqual(await counts(),beforeCounts);
      await zeroWrite(()=>request('orders/'+orderId+'/editor-draft',{...firstBody,order:{...firstBody.order,note:'复用编号但改变内容'}},409));
      await zeroWrite(()=>request('orders/'+orderId+'/editor-submit',firstBody,409));
    });
    await t.test('所选客户已变需显式核对，不消耗订单号',async()=>{
      const context=(await request('orders/editor-context')).data;
      const id=await reserve();const command=body(context,{id,type:'预收款订单',status:'草稿',customerId:'editor-http-customer',owner:'admin',total:2,items:[],note:'保留的草稿'});
      const changed=await readState();changed.revision++;changed.customers[0].contact='另一操作修改联系人';await writeState(changed);
      await zeroWrite(()=>request('orders/'+id+'/editor-draft',command,409));
      const [claim]=await pool.query('SELECT consumed FROM order_number_reservations WHERE order_number=?',[id]);assert.equal(Number(claim[0].consumed),0);
    });
    await t.test('商品token不可省略；SKU或价格变化冲突，库存变化仍可保存',async()=>{
      const context=(await request('orders/editor-context')).data;
      const id=await reserve();
      const command=body(context,{id,type:'销售订单',status:'草稿',customerId:'editor-http-customer',owner:'admin',total:1,items:[{product:'editor-http-product',qty:1,price:1}],note:'商品token测试'});
      const missing=structuredClone(command);missing.references.products=[];
      await zeroWrite(()=>request('orders/'+id+'/editor-draft',missing,409));
      for(const [field,value] of [['jstSku','002'],['price',2]]){
        const changed=await readState(),before=structuredClone(changed.products[0]);changed.revision++;changed.products[0][field]=value;await writeState(changed);
        await zeroWrite(()=>request('orders/'+id+'/editor-draft',command,409));
        changed.revision++;changed.products[0]=before;await writeState(changed);
      }
      const changed=await readState();changed.revision++;changed.products[0].stock=1234;changed.products[0].syncedAt='2026-12-14T08:00:00Z';await writeState(changed);
      const saved=(await request('orders/'+id+'/editor-draft',command)).data;compact(saved);
      assert.equal(saved.order.items[0].product,'editor-http-product');assert.equal((await readState()).products[0].stock,1234);
    });
    await t.test('完整状态和精简视图不能互相误用，所有拒绝都零写',async()=>{
      const context=(await request('orders/editor-context?orderId='+orderId)).data;
      const command=body(context,{...firstBody.order,note:'合法内容'});
      for(const key of ['data','state','orders','customers','products'])
        await zeroWrite(()=>request('orders/'+orderId+'/editor-draft',{...command,[key]:key==='data'?fixture:[]},400));
      await zeroWrite(()=>request('orders/'+orderId+'/editor-draft',{...command,order:{...command.order,data:fixture}},400));
      await zeroWrite(()=>request('orders/'+orderId+'/editor-draft',{...command,order:{...command.order,approvalDraft:{data:fixture}}},400));
      await zeroWrite(()=>request('orders/'+orderId+'/editor-draft',{...command,order:{...command.order,items:[{product:'editor-http-product',qty:1,price:1,state:fixture}]}},400));
      for(const marker of ['editorContext','displayOnly'])for(const value of [false,true]){
        const state=await readState();await zeroWrite(()=>request('state',{revision:state.revision,data:{...state,[marker]:value}},400));
      }
      const state=await readState();await zeroWrite(()=>request('state',{revision:state.revision-1,data:state},409));
    });
    await t.test('已批准的历史单无法直接补备注，缺少原审批时保留全部核心及服务端扩展字段',async()=>{
      const id='editor-http-history';
      const state=await readState();state.revision++;
      const historical={id,type:'销售订单',status:'已批准',customer:'历史未关联客户',owner:'已离职签单人',total:9,paid:0,
        items:[{product:'editor-http-missing-product',qty:1,price:9,name:'原始商品快照',serverExtension:{sourceLine:'001'}}],
        note:'旧备注',attachments:[],approvalDraft:{serverExtension:'必须保留'}};
      state.orders.push(historical);await writeState(state);
      const context=(await request('orders/editor-context?orderId='+id)).data;
      const requestId=randomUUID();requestKeys.push(requestId);
      const command={requestId,order:{id,note:'补充的历史备注',attachments:[]},baseOrderEtag:context.orderEtag,references:{customer:null,products:[]}};
      await zeroWrite(()=>request('orders/'+id+'/editor-draft',command,400));
      const approval=(await request('orders/'+id+'/notes-approval')).data;
      assert.equal(approval.canSubmit,false);assert.equal(approval.status,'NONE');
      const actual=(await readState()).orders.find(order=>order.id===id);
      assert.equal(actual.note,'旧备注');assert.equal(actual.status,'已批准');assert.deepEqual(actual.items,historical.items);
      assert.deepEqual(actual.approvalDraft,historical.approvalDraft);assert.equal(actual.customer,historical.customer);assert.equal(actual.total,9);assert.equal(actual.paid,0);
      const invalid={...command,requestId:randomUUID(),baseOrderEtag:context.orderEtag,order:{...command.order,items:[]}};requestKeys.push(invalid.requestId);
      await zeroWrite(()=>request('orders/'+id+'/editor-draft',invalid,400));
    });
  }finally{
    if(original!==undefined)await pool.query('UPDATE state SET payload=? WHERE id=1',[original]);
    if(originalReceipts!==undefined){
      await pool.query('DELETE FROM receipts');
      if(originalReceipts.length)await pool.query('INSERT INTO receipts(seq,id,payload) VALUES ?',[originalReceipts.map(row=>[row.seq,row.id,row.payload])]);
    }
    if(requestKeys.length)await pool.query('DELETE FROM order_editor_requests WHERE request_id IN (?)',[requestKeys]);
    if(reservationKeys.length)await pool.query('DELETE FROM order_number_reservations WHERE request_id IN (?)',[reservationKeys]);
    await pool.end();
  }
});
