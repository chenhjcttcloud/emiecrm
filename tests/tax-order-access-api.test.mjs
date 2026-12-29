import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createHash, randomUUID, scryptSync} from 'node:crypto';
import mysql from 'mysql2/promise';

const base=process.env.CRM_TEST_BASE_URL;
if(!base) throw Error('必须设置隔离测试API地址');

test('海外退税单按登录账号部门隔离，普通保存保留隐藏记录，同一登录会话调部门后立即生效',async()=>{
  const database=process.env.CRM_DB_NAME;
  assert.ok(database?.endsWith('_test'),'只允许_test隔离数据库');
  const status=await (await fetch(base+'/api/status')).json();
  assert.equal(status.backend,'java');
  assert.equal(status.testMode,true,'API必须启用独立数据库测试模式');
  assert.equal(status.loginRequired,true);

  const db=await mysql.createConnection({host:process.env.CRM_DB_HOST||'mysql',port:Number(process.env.CRM_DB_PORT||3306),
    user:process.env.CRM_DB_USER||'emiecrm',password:process.env.CRM_DB_PASSWORD||process.env.MYSQL_PASSWORD,database});
  const tag='tax-'+randomUUID(),memberName=tag+'-sales',adminName=tag+'-admin';
  const overseasId=tag+'-dept',otherId=tag+'-other',password=randomUUID();
  const ordinaryId=tag+'-local',draftId=tag+'-draft',approvedId=tag+'-approved';
  const image=Buffer.concat([Buffer.from('R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==','base64'),Buffer.from(tag)]);
  const imageId=createHash('sha256').update(image).digest('hex');
  const request=async(token,path,body,expected=200)=>{
    const response=await fetch(base+'/api/'+path,{
      method:body===undefined?'GET':'POST',
      headers:{'Content-Type':'application/json',...(token?{Authorization:'Bearer '+token}:{})},
      body:body===undefined?undefined:JSON.stringify(body)
    });
    assert.equal(response.status,expected,path+' HTTP '+response.status+
      (response.ok?'':' '+await response.clone().text()));
    if(response.ok&&path.includes('/export.xlsx')){
      assert.match(response.headers.get('content-type'),/spreadsheetml.sheet/);
      assert.match(response.headers.get('cache-control'),/no-store/);
      assert.match(response.headers.get('content-disposition'),/attachment;.*xlsx/);
      const file=Buffer.from(await response.arrayBuffer());
      assert.equal(file.subarray(0,2).toString(),'PK');
      return file;
    }
    if(response.ok&&path.startsWith('assets/')) return Buffer.from(await response.arrayBuffer());
    return path.startsWith('orders/export')?response.text():response.json();
  };
  const save=(token,data,expected)=>request(token,'state',{revision:data.revision,data},expected);
  const login=async name=>(await request(null,'login',{name,password})).token;
  const inScope=order=>order.id.startsWith(tag);
  const ids=orders=>orders.filter(inScope).map(row=>row.id).sort();
  let original,originalScope;
  const financeName=tag+'-finance';
  try{
    const [[actual]]=await db.query('SELECT DATABASE() AS name');
    assert.equal(actual.name,database);
    const [[saved]]=await db.query('SELECT payload FROM state WHERE id=1');
    [[originalScope]]=await db.query('SELECT revision,payload FROM order_shop_scope WHERE id=1');
    original=saved.payload;
    const fixture=JSON.parse(original)??{orders:[],customers:[],products:[]};
    fixture.revision=Date.now();
    fixture.customers.push({id:tag,name:tag,balance:0});
    fixture.products.push({id:tag,name:tag,source:'jushuitan',jstSku:tag,jstEnvironment:'sandbox',enabled:true});
    const ordinary={id:ordinaryId,type:'销售订单',status:'草稿',customerId:tag,customer:tag,owner:memberName,
      created:'2026-12-01',total:20,paid:0,items:[{product:tag,qty:1,price:20}]};
    const approved={...ordinary,id:approvedId,taxDeclaration:true,status:'已批准'};
    fixture.orders.unshift(ordinary,approved);
    // Only terminal approval/transfer records are seeded. No live approval or overseas delivery is started.
    await db.beginTransaction();
    await db.query('INSERT INTO departments(id,name) VALUES(?,?),(?,?)',[overseasId,'海外事业部',otherId,'海外事业部测试组']);
    const salt=randomUUID();
    await db.query('INSERT INTO users(name,salt,password,role) VALUES(?,?,?,?)',
      [adminName,salt,scryptSync(password,salt,64).toString('hex'),'管理员']);
    await db.query('INSERT INTO user_profiles(name,display_name,department_id) VALUES(?,?,?)',[adminName,adminName,otherId]);
    await db.query('UPDATE state SET payload=? WHERE id=1',[JSON.stringify(fixture)]);
    await db.query('INSERT INTO feishu_order_approvals(order_id,status,payload) VALUES(?,?,?)',
      [approvedId,'APPROVED',JSON.stringify({orderId:approvedId,status:'APPROVED',orderSnapshot:approved})]);
    await db.query('INSERT INTO overseas_tax_transfers(order_id,status,payload) VALUES(?,?,?)',
      [approvedId,'SYNCED',JSON.stringify({orderId:approvedId,status:'SYNCED',orderSnapshot:approved,nextAttemptAt:Date.now()+86400000})]);
    await db.commit();

    const admin=await login(adminName);
    const profile={name:memberName,displayName:memberName,role:'销售',status:'启用'};
    await request(admin,'system/users',{...profile,action:'create',departmentId:overseasId,password});
    const member=await login(memberName);
    assert.equal((await request(member,'me')).canDeclareOverseasTax,true);
    const full=await request(member,'state');
    full.orders.unshift({...ordinary,id:draftId,taxDeclaration:true,
      attachments:[{name:'专用附件.gif',url:'data:image/gif;base64,'+image.toString('base64')}]});
    const created=await save(member,full);
    const draft=created.orders.find(row=>row.id===draftId);
    assert.equal(draft.attachments[0].url,'/api/assets/'+imageId);
    assert.deepEqual(await request(member,'assets/'+imageId),image);
    assert.ok((await request(member,'orders/'+draftId+'/history')).entries.length);
    assert.equal((await request(member,'orders/list?q='+tag)).total,3);
    assert.ok((await request(member,'orders/export?q='+tag)).includes(approvedId));
    assert.equal((await request(member,'sales/items?q='+tag)).total,3);
    for(const path of ['feishu/approvals','tax-transfers'])
      assert.ok((await request(member,path)).some(record=>record.orderId===approvedId),path);

    const assertRestricted=async token=>{
      assert.equal((await request(token,'me')).canDeclareOverseasTax,false);
      const visible=await request(token,'state');
      assert.deepEqual(ids(visible.orders),[ordinaryId]);
      const page=await request(token,'orders/list?q='+tag);
      assert.equal(page.total,1);
      assert.deepEqual(ids(page.rows),[ordinaryId]);
      const csv=await request(token,'orders/export?q='+tag);
      assert.ok(csv.includes(ordinaryId)&&!csv.includes(approvedId)&&!csv.includes(draftId));
      assert.equal((await request(token,'sales/items?q='+tag)).total,1);
      for(const path of ['feishu/approvals','tax-transfers'])
        assert.ok(!(await request(token,path)).some(record=>record.orderId===approvedId),path);
      for(const path of ['assets/'+imageId,'orders/'+draftId+'/history','orders/'+draftId+'/revisions','jst/orders/'+approvedId+'/documents',
        'feishu/approvals/orders/'+approvedId+'/flow']) await request(token,path,undefined,404);
      for(const path of ['orders/'+draftId+'/delete','feishu/approvals/orders/'+approvedId+'/sync',
        'feishu/approvals/orders/'+draftId+'/submit','feishu/approvals/orders/'+draftId+'/cancel',
        'tax-transfers/orders/'+approvedId+'/retry']) await request(token,path,{},404);
      await request(token,'backup',undefined,403);
      const forged=structuredClone(visible);
      forged.orders.unshift({...ordinary,id:tag+'-forged',taxDeclaration:true});
      await save(token,forged,403);
      await request(token,'feishu/approvals/orders/'+tag+'-forged/create-and-submit',{data:forged,revision:forged.revision},403);
      forged.orders[0]={...draft,taxDeclaration:false,note:'绕过标记'};
      await save(token,forged,404);
      forged.orders.shift();
      forged.orders.find(row=>row.id===ordinaryId).attachments=draft.attachments;
      await save(token,forged,404);
      assert.deepEqual(await request(token,'state'),visible);
      return visible;
    };

    await assertRestricted(admin);
    for(const path of ['audit','system/audit'])
      assert.ok(!JSON.stringify(await request(admin,path)).includes(draftId),path);
    const move=departmentId=>request(admin,'system/users',{...profile,action:'update',departmentId});
    await move(otherId);
    const visible=await assertRestricted(member);
    visible.orders.find(row=>row.id===ordinaryId).note='非海外账号保存普通订单';
    const updated=await save(member,visible);
    assert.deepEqual(ids(updated.orders),[ordinaryId]);
    assert.equal(updated.revision,created.revision+1);
    await move(overseasId);
    assert.equal((await request(member,'me')).canDeclareOverseasTax,true);
    const restored=await request(member,'state');
    assert.deepEqual(restored.orders.find(row=>row.id===draftId),draft);
    assert.deepEqual(restored.orders.find(row=>row.id===approvedId),approved);
    assert.equal(restored.orders.find(row=>row.id===ordinaryId).note,'非海外账号保存普通订单');
    assert.deepEqual(await request(member,'assets/'+imageId),image);

    // A company finance grant adds inquiry only. Neither a disabled switch nor
    // admin/global access by itself authorizes tax declaration.
    await request(admin,'system/users',{action:'create',name:financeName,displayName:financeName,role:'财务',
      status:'启用',departmentId:otherId,password});
    const finance=await login(financeName);
    assert.equal((await request(finance,'me')).canViewOverseasTax,false);
    assert.deepEqual((await request(finance,'me')).permissions.sort(),['order.items.read','order.read','payment.read']);
    await request(finance,'state',undefined,403);
    assert.deepEqual(ids((await request(finance,'orders/list?q='+tag)).rows),[ordinaryId]);
    await request(finance,'orders/'+draftId+'/detail',undefined,404);
    await request(finance,'assets/'+imageId,undefined,404);
    const config=await request(admin,'system/order-scope');
    const active=await request(admin,'system/order-scope',{...config,enabled:true,departments:[],members:[
      {name:financeName,departmentId:otherId,mode:'company',shopIds:[]},
      {name:memberName,departmentId:overseasId,mode:'company',shopIds:[]}
    ]});
    const me=await request(finance,'me');
    assert.equal(me.canViewOverseasTax,true);
    assert.equal(me.canDeclareOverseasTax,false);
    assert.equal((await request(admin,'me')).canViewOverseasTax,false);
    const financeView=structuredClone(restored);
    for(const id of [ordinaryId,draftId,approvedId]){
      const detail=await request(finance,'orders/'+id+'/detail');
      assert.equal(detail.order.id,id);
      assert.equal(detail.displayOnly,true);
      assert.ok(!detail.customers&&!detail.orders&&!detail.state);
    }
    assert.deepEqual(ids((await request(finance,'orders/list?q='+tag)).rows),ids(restored.orders));
    const exported=await request(finance,'orders/export?q='+tag);
    assert.ok(exported.includes(draftId)&&exported.includes(approvedId));
    assert.deepEqual(await request(finance,'assets/'+imageId),image);
    for(const path of ['orders/editor-context?orderId='+draftId,'orders/'+draftId+'/history','receipts','jst/shipments','system/users'])
      await request(finance,path,undefined,403);
    for(const path of ['orders/'+draftId+'/delete','feishu/approvals/orders/'+draftId+'/submit','tax-transfers/orders/'+approvedId+'/retry',
        'orders/number-reservations','feishu/receipt-approvals','jst/products/sync'])
      await request(finance,path,{},403);
    financeView.orders.find(row=>row.id===draftId).note='财务不能修改';
    await save(finance,financeView,403);
    const changed=structuredClone(restored);
    changed.orders.find(row=>row.id===ordinaryId).note='财务不能修改普通订单';
    await save(finance,changed,403);
    assert.deepEqual((await request(member,'state')).orders,restored.orders);
    const receipt={id:tag,order:approvedId,customerId:tag,customer:tag,method:tag,amount:20,time:'2026-12-01'};
    await db.query('INSERT INTO receipts(id,payload) VALUES(?,?)',[tag,JSON.stringify(receipt)]);
    const lines=await request(finance,'sales/items?q='+tag);
    assert.deepEqual(lines.rows.map(row=>row.orderId).sort(),[ordinaryId,draftId,approvedId].sort());
    assert.ok(lines.rows.every(row=>!('unitCost' in row)&&!('profit' in row)));
    for(const report of ['sales/receipts','sales/receipts/export']){
      const ledger=await request(finance,report+'?q='+tag);
      assert.equal(ledger.rows[0].orderId,approvedId);
      assert.equal(ledger.rows[0].amount,'20.00');
    }
    const settleId=tag+'-settle';
    const [[current]]=await db.query('SELECT payload FROM state WHERE id=1');
    const settlement=JSON.parse(current.payload);
    settlement.orders.push({...ordinary,id:settleId,items:[],source:'jushuitan-settlement',
      settlement:{environment:'sandbox',cycle:'day',shopIds:['1']}});
    await db.query('UPDATE state SET payload=? WHERE id=1',[JSON.stringify(settlement)]);
    await db.query('INSERT INTO jst_document_sales(environment,order_id,shop_id,o_id,so_id,sale_metadata) VALUES(?,?,?,?,?,?)',
      ['sandbox',settleId,'1',tag.slice(-15),tag,JSON.stringify({items:[{sku:'SKU-'+tag,name:'补录商品',quantity:2}]})]);
    const projected=await request(finance,'orders/'+settleId+'/detail');
    assert.equal(projected.order.settlementItems[0].name,'补录商品');
    const linked=await request(finance,'sales/items?q=SKU-'+tag);
    assert.equal(linked.rows[0].qty,'2');
    assert.equal(linked.summary.amount,null);
    for(const url of ['orders/export.xlsx?details=false&type=all','orders/export.xlsx?details=true&type=all',
      'sales/items/export.xlsx?costs=true']){
      await request(null,url+'&q='+tag,undefined,401);
      await request(finance,url+'&q='+tag);
    }
    const revoked=await request(admin,'system/order-scope',{...active,members:active.members.filter(m=>m.name!==financeName)});
    assert.equal((await request(finance,'me')).canViewOverseasTax,false);
    assert.deepEqual(ids((await request(finance,'orders/list?q='+tag)).rows),[]);
    await request(finance,'orders/'+ordinaryId+'/detail',undefined,404);
    await request(finance,'orders/'+approvedId+'/detail',undefined,404);
    await request(finance,'assets/'+imageId,undefined,404);
    for(const report of ['sales/items','sales/receipts','sales/receipts/export'])
      assert.deepEqual((await request(finance,report+'?q='+tag)).rows,[]);
    await request(finance,'orders/'+settleId+'/detail',undefined,404);
    await request(admin,'system/order-scope',{...revoked,enabled:false,members:[]});

    // Even an old linked receipt must not reveal a hidden order, its amount or its payment method.
    for(const [token,allowed] of [[member,true],[admin,false]]){
      assert.equal((await request(token,'receipts')).some(row=>row.order===approvedId),allowed);
      const page=await request(token,'receipts?page=1&q='+tag);
      assert.equal(page.total,allowed?1:0);
      assert.equal(page.methods.includes(tag),allowed);
      assert.equal(page.amount,allowed?20:0);
    }
  }finally{
    try{
      await db.rollback();
      if(original!==undefined){
        await db.beginTransaction();
        await db.query('UPDATE state SET payload=? WHERE id=1',[original]);
        await db.query('UPDATE order_shop_scope SET revision=?,payload=? WHERE id=1',[originalScope.revision,
          typeof originalScope.payload==='string'?originalScope.payload:JSON.stringify(originalScope.payload)]);
        await db.query('DELETE FROM overseas_tax_transfers WHERE order_id=?',[approvedId]);
        await db.query('DELETE FROM feishu_order_approvals WHERE order_id=?',[approvedId]);
        await db.query('DELETE FROM jst_document_sales WHERE order_id=?',[tag+'-settle']);
        await db.query('DELETE FROM receipts WHERE id=?',[tag]);
        await db.query('DELETE FROM assets WHERE id=?',[imageId]);
        const users=[memberName,adminName,financeName];
        await db.query("DELETE FROM audit WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.user')) IN (?)",[users]);
        await db.query('DELETE FROM auth_sessions WHERE user_name IN (?)',[users]);
        await db.query('DELETE FROM user_profiles WHERE name IN (?)',[users]);
        await db.query('DELETE FROM users WHERE name IN (?)',[users]);
        await db.query('DELETE FROM departments WHERE id IN (?)',[[overseasId,otherId]]);
        await db.commit();
      }
    }finally{await db.end()}
  }
});
