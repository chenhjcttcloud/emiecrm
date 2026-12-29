// Run serially against the disposable Java/MySQL test service.
import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash,randomUUID,scryptSync} from 'node:crypto';
import mysql from 'mysql2/promise';

test('跨店收款只向单店账号展示本单占用及本单流水，跨店凭证按整批控制',async()=>{
  const base=process.env.CRM_TEST_BASE_URL,database=process.env.CRM_DB_NAME;
  assert.ok(base&&database?.endsWith('_test'),'仅在独立测试库运行');
  const status=await (await fetch(base+'/api/status')).json();
  assert.ok(status.testMode&&status.loginRequired);
  const db=await mysql.createConnection({host:process.env.CRM_DB_HOST||'mysql',user:process.env.CRM_DB_USER||'emiecrm',
    password:process.env.CRM_DB_PASSWORD||process.env.MYSQL_PASSWORD,database});
  const tag='rs-'+randomUUID().slice(0,10),password=randomUUID(),salt=randomUUID(),hash=scryptSync(password,salt,64).toString('hex');
  const names=['admin','single','both','finance'].map(s=>tag+'-'+s),[admin,single,both,finance]=names;
  const [a,b,tax,deleted,mixed,own,pending]=['a','b','tax','deleted','mixed','own','pending'].map(s=>tag+'-'+s);
  const shops=['90101','90202'].map(id=>({id,name:tag+id}));
  const images=['batch','single','direct','tax','deleted'].map(s=>{
    const bytes=Buffer.concat([Buffer.from('R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==','base64'),Buffer.from(tag+s)]);
    const id=createHash('sha256').update(bytes).digest('hex');
    return {id,bytes,attachments:[{name:tag+s+'.gif',url:'/api/assets/'+id}]};
  });
  async function api(token,path,body,expected=200){
    const res=await fetch(base+'/api/'+path,{method:body?'POST':'GET',headers:{'Content-Type':'application/json',
      ...(token?{Authorization:'Bearer '+token}:{})},body:body?JSON.stringify(body):undefined});
    assert.equal(res.status,expected,path+' '+(res.ok?'':await res.clone().text()));
    return path.startsWith('assets/')?res.arrayBuffer():res.json();
  }
  let original,settings;
  const rows=[a,b].map((order,i)=>({id:tag+'-r'+i,order,customer:tag,customerId:tag,method:'银行转账',
    amount:1,time:'2026-12-15',approvalId:mixed,instanceCode:tag+'-private',paymentLineNo:i+1,attachments:images[0].attachments}));
  rows.push({...rows[0],id:tag+'-r2',approvalId:own,instanceCode:tag+'-local',attachments:images[1].attachments});
  for(const order of [a,b])rows.push({id:tag+'-direct-'+order,order,customer:tag,customerId:tag,method:'银行转账',
    amount:1,time:'2026-12-15',attachments:images[2].attachments});
  const batch=(id,orders,image)=>({id,status:'APPROVED',booked:id!==pending,attachments:image?.attachments,
    customerId:tag,customer:tag,allocations:orders.map(orderId=>({orderId,amount:1,items:[]}))});
  const batches=[batch(mixed,[a,b],images[0]),batch(own,[a],images[1]),batch(pending,[a,b])];
  try{
    [[{payload:original}]]=await db.query('SELECT payload FROM state WHERE id=1');
    [[settings]]=await db.query('SELECT revision,payload FROM order_shop_scope WHERE id=1');
    const data=JSON.parse(original)??{orders:[],products:[],customers:[]};
    data.revision=Date.now();
    data.customers.push({id:tag,name:tag,balance:0});
    data.products.push({id:tag,name:tag,source:'jushuitan',jstSku:tag,enabled:true});
    const order=(id,shop)=>({id,type:'销售订单',customerId:tag,customer:tag,owner:single,status:'已批准',
      created:'2026-12-15',total:20,paid:0,items:[{product:tag,qty:1,price:20}],approvalDraft:{shopId:shop.id}});
    data.orders.push(order(a,shops[0]),order(b,shops[1]),
      {...order(tax,shops[0]),taxDeclaration:true,attachments:images[3].attachments},
      {...order(deleted,shops[0]),taxDeclaration:true,deletedAt:'2026-12-15',attachments:images[4].attachments});
    await db.beginTransaction();
    await db.query('INSERT INTO departments(id,name) VALUES(?,?)',[tag,tag]);
    for(const user of names){
      await db.query('INSERT INTO users(name,salt,password,role) VALUES(?,?,?,?)',
        [user,salt,hash,user===admin?'管理员':user===finance?'财务':'销售']);
      await db.query('INSERT INTO user_profiles(name,display_name,department_id) VALUES(?,?,?)',[user,user,tag]);
    }
    for(const {id,bytes} of images)await db.query('INSERT INTO assets(id,content_type,content) VALUES(?,?,?)',[id,'image/gif',bytes]);
    await db.query('UPDATE state SET payload=? WHERE id=1',[JSON.stringify(data)]);
    for(const row of rows)await db.query('INSERT INTO receipts(id,payload) VALUES(?,?)',[row.id,JSON.stringify(row)]);
    for(const item of batches)await db.query('INSERT INTO feishu_receipt_approvals(id,status,payload) VALUES(?,?,?)',
      [item.id,item.status,JSON.stringify(item)]);
    await db.query("UPDATE order_shop_scope SET payload=JSON_OBJECT('enabled',false,'departments',JSON_ARRAY(),'members',JSON_ARRAY()) WHERE id=1");
    await db.commit();
    const [root,sales,shared,cashier]=await Promise.all(names.map(async name=>(await api(null,'login',{name,password})).token));
    const config=await api(root,'system/order-scope');
    await api(root,'system/order-scope',{...config,enabled:true,departments:[{departmentId:tag,shops}],members:[
      {name:single,departmentId:tag,mode:'selected',shopIds:[shops[0].id]},
      {name:both,departmentId:tag,mode:'department',shopIds:[]},
      {name:finance,departmentId:tag,mode:'company',shopIds:[]}]});
    const approvals='feishu/receipt-approvals',view=approvals+'?includeReservations=true';
    const partial=await api(sales,view);
    assert.deepEqual(partial.blockedOrderIds,[a]);
    assert.deepEqual(partial.rows.map(row=>row.id),[own]);
    assert.deepEqual(await api(sales,approvals),partial.rows);
    for(const path of [view,'receipts'])await api(cashier,path,undefined,403);
    for(const path of ['sales/receipts','sales/receipts/export']){
      const ledger=await api(cashier,path+'?q='+tag);
      assert.deepEqual(ledger.rows.map(row=>row.id).sort(),rows.map(row=>row.id).sort());
      assert.ok(ledger.rows.every(row=>!Object.hasOwn(row,'attachments')&&!Object.hasOwn(row,'instanceCode')));
    }
    for(const image of images.slice(0,3))await api(cashier,'assets/'+image.id,undefined,404);
    for(const token of [shared,root]){
      const full=await api(token,view);
      assert.deepEqual(full.blockedOrderIds,[]);
      assert.ok(full.rows.some(row=>row.id===pending));
      const list=await api(token,'receipts?page=1&q='+tag);
      assert.equal(list.total,5);
      assert.deepEqual(list.rows.find(row=>row.id===rows[0].id).attachments,images[0].attachments);
      for(const image of images.slice(0,3))await api(token,'assets/'+image.id);
    }
    for(const path of ['receipts','receipts?page=1&q='+tag,'sales/receipts?q='+tag]){
      const result=await api(sales,path),list=(result.rows??result).filter(row=>row.id.startsWith(tag));
      assert.equal(list.length,3,path);
      const projected=list.find(row=>row.id===rows[0].id);
      assert.equal(Number(projected.amount),1);
      for(const key of ['approvalId','instanceCode','paymentLineNo','attachments'])assert.ok(!Object.hasOwn(projected,key),path+' '+key);
      if(!path.startsWith('sales/')){
        assert.equal(projected.voucherRestricted,true);
        assert.deepEqual(list.find(row=>row.id===rows[2].id).attachments,images[1].attachments);
        assert.equal(list.find(row=>row.id===rows[3].id).voucherRestricted,true);
      }
    }
    await api(sales,'assets/'+images[1].id);
    for(const i of [0,2,3,4])await api(sales,'assets/'+images[i].id,undefined,404);
    await api(cashier,'assets/'+images[3].id);
    await api(cashier,'assets/'+images[4].id,undefined,404);
    await api(root,'assets/'+images[3].id,undefined,404);
    const current=await api(root,'system/order-scope');
    await api(root,'system/order-scope',{...current,members:current.members.map(member=>
      member.name===finance?{...member,mode:'selected',shopIds:[shops[0].id]}:member)});
    for(const path of ['sales/receipts','sales/receipts/export']){
      const ledger=await api(cashier,path+'?q='+tag);
      assert.equal(ledger.rows.length,3);
      assert.ok(ledger.rows.every(row=>row.orderId===a));
      assert.ok(!JSON.stringify(ledger).includes(mixed));
    }
    const lines=await api(cashier,'sales/items?q='+tag);
    assert.deepEqual(lines.rows.map(row=>row.orderId),[a]);
    for(const phase of ['QUEUED','SUBMITTING','PENDING','UNKNOWN','CANCELED']){
      await db.query("UPDATE feishu_receipt_approvals SET status=?,payload=JSON_SET(payload,'$.status',?) WHERE id=?",
        [phase,phase,pending]);
      const result=await api(sales,view);
      assert.deepEqual(result.blockedOrderIds,phase==='CANCELED'?[]:[a],phase);
      assert.deepEqual(result.rows.map(row=>row.id),[own]);
    }
  }finally{
    try{
      await db.rollback();
      if(settings&&original!==undefined){
        await db.beginTransaction();
        await db.query('UPDATE state SET payload=? WHERE id=1',[original]);
        await db.query('UPDATE order_shop_scope SET revision=?,payload=? WHERE id=1',[settings.revision,
          typeof settings.payload==='string'?settings.payload:JSON.stringify(settings.payload)]);
        await db.query('DELETE FROM receipts WHERE id IN (?)',[rows.map(row=>row.id)]);
        await db.query('DELETE FROM feishu_receipt_approvals WHERE id IN (?)',[batches.map(row=>row.id)]);
        await db.query('DELETE FROM assets WHERE id IN (?)',[images.map(image=>image.id)]);
        await db.query("DELETE FROM audit WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.user')) IN (?)",[names]);
        await db.query('DELETE FROM auth_sessions WHERE user_name IN (?)',[names]);
        await db.query('DELETE FROM user_profiles WHERE name IN (?)',[names]);
        await db.query('DELETE FROM users WHERE name IN (?)',[names]);
        await db.query('DELETE FROM departments WHERE id=?',[tag]);
        await db.commit();
      }
    }finally{await db.end()}
  }
});
