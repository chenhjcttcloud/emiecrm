import {test} from 'node:test';
import assert from 'node:assert/strict';
import {randomUUID,scryptSync,createHash} from 'node:crypto';
import mysql from 'mysql2/promise';

test('部门店铺独占、共享、动态授权、调岗撤权与跨店数据保护',async()=>{
  const base=process.env.CRM_TEST_BASE_URL,database=process.env.CRM_DB_NAME;
  assert.ok(base&&database?.endsWith('_test'),'仅在独立测试服务和测试库中运行');
  const status=await (await fetch(base+'/api/status')).json();
  assert.equal(status.testMode,true);
  assert.equal(status.loginRequired,true);
  const db=await mysql.createConnection({host:process.env.CRM_DB_HOST||'mysql',user:process.env.CRM_DB_USER||'emiecrm',
    password:process.env.CRM_DB_PASSWORD||process.env.MYSQL_PASSWORD,database});
  const tag='ds-'+randomUUID().slice(0,12),password=randomUUID(),salt=randomUUID(),hash=scryptSync(password,salt,64).toString('hex');
  const [admin,member,helper,manager,other,finance]=['admin','single','shared','manager','other','finance'].map(s=>tag+'-'+s);
  const names=[admin,member,helper,manager,other,finance],dep=tag+'-dom',abroad=tag+'-abroad';
  const [a,b,c,d,unknown,mixed]=['a','b','c','d','unknown','mixed'].map(s=>tag+'-'+s);
  const shops=['91111','92222','93333','94444'].map((id,i)=>({id,name:tag+'店铺'+i}));
  const image=Buffer.concat([Buffer.from('R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==','base64'),Buffer.from(tag)]);
  const asset=createHash('sha256').update(image).digest('hex');
  const request=async(token,path,body,expected=200)=>{
    const response=await fetch(base+'/api/'+path,{method:body?'POST':'GET',headers:{'Content-Type':'application/json',
      ...(token?{Authorization:'Bearer '+token}:{})},body:body?JSON.stringify(body):undefined});
    assert.equal(response.status,expected,path+' '+response.status+' '+(response.ok?'':await response.clone().text()));
    if(response.ok&&path.startsWith('assets/'))return response.arrayBuffer();
    return path.startsWith('orders/export')?response.text():response.json();
  };
  const login=async name=>(await request(null,'login',{name,password})).token;
  const ids=state=>state.orders.filter(o=>o.id.startsWith(tag)).map(o=>o.id).sort();
  const state=token=>request(token,'state');
  const save=(token,data,code)=>request(token,'state',{revision:data.revision,data},code);
  let original,settings;
  const retailEnv=process.env.CRM_JST_ENV||'sandbox',flagship='18797425',targetMonth='2031-05';
  const retailOrderDate=targetMonth+'-05',flagshipOwner='熊海霞';
  let flagshipFixtureCreated=false;
  try{
    [[{payload:original}]]=await db.query('SELECT payload FROM state WHERE id=1');
    [[settings]]=await db.query('SELECT revision,payload FROM order_shop_scope WHERE id=1');
    const fixture=JSON.parse(original)??{orders:[],customers:[],products:[]};
    fixture.revision=Date.now();
    fixture.customers.push({id:tag,name:tag,balance:0});
    fixture.products.push({id:tag,name:tag,source:'jushuitan',jstSku:tag,enabled:true});
    const order=(id,shop)=>({id,type:'销售订单',status:'草稿',customerId:tag,customer:tag,owner:member,
      created:'2026-12-01',total:20,paid:0,items:[{product:tag,qty:1,price:20}],
      ...(shop?{approvalDraft:{shopId:shop.id,shopName:shop.name}}:{})});
    const hidden={...order(d,shops[3]),attachments:[{url:'/api/assets/'+asset,name:'不可见.gif'}]};
    fixture.orders.unshift(order(a,shops[0]),order(b,shops[1]),order(c,shops[2]),hidden,order(unknown));
    await db.beginTransaction();
    await db.query('INSERT INTO departments(id,name) VALUES(?,?),(?,?)',[dep,dep,abroad,abroad]);
    for(const name of names){
      await db.query('INSERT INTO users(name,salt,password,role) VALUES(?,?,?,?)',[name,salt,hash,name===admin?'管理员':name===finance?'财务':'销售']);
      await db.query('INSERT INTO user_profiles(name,display_name,department_id) VALUES(?,?,?)',[name,name,name===other?abroad:name===finance?null:dep]);
    }
    await db.query('INSERT INTO assets(id,content_type,content) VALUES(?,?,?)',[asset,'image/gif',image]);
    await db.query('UPDATE state SET payload=? WHERE id=1',[JSON.stringify(fixture)]);
    await db.query("UPDATE order_shop_scope SET payload=JSON_OBJECT('enabled',false,'departments',JSON_ARRAY(),'members',JSON_ARRAY()) WHERE id=1");
    await db.commit();
    const [root,sales,shared,leader,foreign,cashier]=await Promise.all(names.map(login));
    assert.equal((await request(root,'system/meta')).canManageOrderScope,true);
    const config=await request(root,'system/order-scope');
    assert.equal(config.enabled,false);
    assert.equal(ids(await state(sales)).length,5);
    await request(sales,'system/order-scope',undefined,403);
    await request(sales,'system/order-scope',config,403);
    const grant=(name,mode,shopIds=[],departmentId=dep)=>({name,mode,shopIds,departmentId});
    config.departments=[{departmentId:dep,shops:shops.slice(0,2)},{departmentId:abroad,shops:[shops[3]]}];
    config.members=[grant(member,'selected',[shops[0].id]),grant(helper,'selected',shops.slice(0,2).map(s=>s.id)),
      grant(manager,'department'),grant(other,'department',[],abroad),grant(finance,'company',[],'')];
    const duplicate=structuredClone(config);
    duplicate.departments[1].shops.push(shops[0]);
    await request(root,'system/order-scope',duplicate,400);
    const invalid=structuredClone(config);
    invalid.members[0].shopIds.push(shops[3].id);
    await request(root,'system/order-scope',invalid,400);
    const staged=await request(root,'system/order-scope',config);
    assert.equal(ids(await state(sales)).length,5);
    const active=await request(root,'system/order-scope',{...staged,enabled:true});
    await request(root,'system/order-scope',staged,409);
    assert.deepEqual(ids(await state(sales)),[a]);
    assert.deepEqual(ids(await state(shared)),[a,b]);
    assert.deepEqual(ids(await state(leader)),[a,b]);
    assert.deepEqual(ids(await state(foreign)),[d]);
    await request(cashier,'state',undefined,403);
    assert.equal((await request(cashier,'orders/list?type=all&q='+tag)).total,5);
    assert.equal((await request(sales,'me')).shopRestricted,true);
    assert.deepEqual((await request(sales,'me')).orderShops,[shops[0]]);
    const [[{payload:scopedPayload}]]=await db.query('SELECT payload FROM state WHERE id=1');
    const approvedFixture=JSON.parse(scopedPayload);
    for(const order of approvedFixture.orders){
      if(order.id!==a&&order.id!==b)continue;
      order.status='已批准';
      order.paid=order.id===a?3:7;
    }
    await db.query('UPDATE state SET payload=? WHERE id=1',[JSON.stringify(approvedFixture)]);
    try{
      for(const token of [sales,shared,root]){
        const targets=await request(token,'sales/targets?month=2026-12');
        const person=targets.rows.find(row=>row.owner===member);
        assert.equal(person?.orderAmount,'40.00');
        assert.equal(person?.settledAmount,'10.00');
      }
      const targets=await request(foreign,'sales/targets?month=2026-12');
      assert.ok(!targets.rows.some(row=>row.owner===member));
      assert.deepEqual(ids(await state(sales)),[a]);
      const updates=base+'/api/sales/targets/updates';
      const accept={Accept:'text/event-stream, application/json'};
      assert.equal((await fetch(updates,{headers:accept})).status,401);
      const controller=new AbortController();
      const timeout=setTimeout(()=>controller.abort(),8000);
      try{
        const response=await fetch(updates,{headers:{...accept,Authorization:'Bearer '+sales},signal:controller.signal});
        assert.equal(response.status,200);
        assert.match(response.headers.get('content-type'),/^text\/event-stream/);
        const reader=response.body.pipeThrough(new TextDecoderStream()).getReader();
        let pending='';
        async function receive(message){
          while(!pending.includes('data:'+message+'\n')){
            const {value,done}=await reader.read();
            assert.equal(done,false);
            pending+=value;
          }
          pending=pending.slice(pending.indexOf('data:'+message+'\n')+message.length+6);
        }
        await receive('ready');
        const approved=await state(sales);
        Object.assign(approved.orders.find(order=>order.id===a),{paid:4,method:'银行转账'});
        await save(sales,approved);
        await receive('changed');
        const changed=await request(sales,'sales/targets?month=2026-12');
        assert.equal(changed.rows.find(row=>row.owner===member)?.settledAmount,'11.00');
      }finally{
        clearTimeout(timeout);
        controller.abort();
      }
    }finally{
      await db.query("DELETE FROM receipts WHERE payload->>'$.order'=?",[a]);
      await db.query('UPDATE state SET payload=? WHERE id=1',[scopedPayload]);
    }
    active.departments[0].shops.push(shops[2]);
    let expanded=await request(root,'system/order-scope',active);
    assert.deepEqual(ids(await state(leader)),[a,b,c]);
    assert.deepEqual(ids(await state(shared)),[a,b]);
    assert.equal((await request(sales,'orders/list?q='+tag)).total,1);
    assert.equal((await request(sales,'sales/items?q='+tag)).total,1);
    const csv=await request(sales,'orders/export?q='+tag);
    assert.ok(csv.includes(a)&&!csv.includes(d)&&!csv.includes(b));
    for(const path of ['orders/editor-context?orderId='+d,'orders/'+d+'/history','orders/'+d+'/revisions',
      'assets/'+asset,'jst/orders/'+d+'/documents','feishu/approvals/orders/'+d+'/flow'])
      await request(sales,path,undefined,404);
    await request(sales,'legacy/history/records?tableId=1',undefined,403);
    await request(sales,'orders/'+d+'/delete',{},404);
    await request(foreign,'assets/'+asset);
    const assignments='system/order-scope/orders';
    await request(sales,assignments,undefined,403);
    const preview=await request(root,assignments+'?q='+tag);
    assert.equal(preview.total,1);
    assert.equal(preview.rows[0].id,unknown);
    const dataBefore=await state(root);
    const beforeSales=await request(sales,'me'),beforeForeign=await request(foreign,'me');
    assert.match(beforeSales.orderAssignmentKey,/^[0-9a-f]{64}$/);
    const assign=(revision,shopId,orders,code)=>request(root,assignments,{revision,shopId,orders},code);
    await assign(preview.revision,shops[0].id,[{id:unknown,etag:'stale'}],409);
    await assign(preview.revision,shops[0].id,[...preview.rows,{id:b,etag:'linked'}],409);
    assert.deepEqual(ids(await state(sales)),[a]);
    const assigned=await assign(preview.revision,shops[0].id,preview.rows);
    assert.notEqual((await request(sales,'me')).orderAssignmentKey,beforeSales.orderAssignmentKey);
    assert.equal((await request(foreign,'me')).orderAssignmentKey,beforeForeign.orderAssignmentKey);
    assert.deepEqual(ids(await state(sales)),[a,unknown]);
    assert.deepEqual(ids(await state(foreign)),[d]);
    assert.deepEqual(await state(root),dataBefore);
    const manual=await request(root,assignments+'?filter=manual&q='+tag);
    assert.equal(manual.rows[0].shopId,shops[0].id);
    await assign(assigned.revision,'',manual.rows);
    assert.equal((await request(sales,'me')).orderAssignmentKey,beforeSales.orderAssignmentKey);
    assert.deepEqual(ids(await state(sales)),[a]);
    expanded=await request(root,'system/order-scope');
    const current=await state(sales);
    const forged=structuredClone(current);
    forged.orders.push({...hidden,approvalDraft:{shopId:shops[0].id}});
    await save(sales,forged,404);
    const changed=structuredClone(current);
    changed.orders.find(row=>row.id===a).approvalDraft.shopId=shops[3].id;
    await save(sales,changed,403);
    current.orders.find(row=>row.id===a).note='授权后修改';
    assert.deepEqual(ids(await save(sales,current)),[a]);
    const full=await state(root);
    assert.deepEqual(full.orders.find(row=>row.id===d),hidden);
    assert.equal(full.orders.find(row=>row.id===a).note,'授权后修改');
    const context=await request(sales,'orders/editor-context?orderId='+a);
    const body={requestId:randomUUID(),order:{id:a,note:'单订单保存',attachments:[]},baseOrderEtag:context.orderEtag,
      references:{customer:null,products:[]}};
    await request(sales,'orders/'+a+'/editor-draft',body);
    await request(sales,'orders/'+d+'/editor-draft',{...body,requestId:randomUUID(),order:{...body.order,id:d}},404);
    // Store scope also applies before a draft has any ERP document.
    const entry=await request(sales,'orders/editor-context');
    for(const type of ['销售订单','预收款订单']){
      const {orderNumber:id}=await request(sales,'orders/number-reservations',{requestId:randomUUID()});
      const ordinary=type==='销售订单';
      const draft=shopId=>({requestId:randomUUID(),baseOrderEtag:null,order:{id,type,customerId:tag,owner:member,status:'草稿',
        ...(ordinary?{total:20,items:[{product:tag,qty:1,price:20}],approvalDraft:{shopId}}:{total:20,items:[],accessShopId:shopId})},
        references:{customer:{id:tag,etag:entry.referenceEtags.customers[tag]},
          products:ordinary?[{id:tag,etag:entry.referenceEtags.products[tag]}]:[]}});
      const endpoint='orders/'+id+'/editor-draft';
      await request(sales,endpoint,draft(shops[3].id),ordinary?403:400);
      const planned=draft(shops[0].id);
      if(ordinary){
        // A platform-only shop can own a draft without claiming an ERP upload shop.
        const local=draft('');
        local.order.accessShopId=shops[3].id;
        await request(sales,endpoint,local,400);
        local.requestId=randomUUID();
        local.order.accessShopId=shops[0].id;
        const saved=await request(sales,endpoint,local);
        assert.equal(saved.order.accessShopId,shops[0].id);
        assert.ok(!saved.order.approvalDraft?.shopId);
        await request(foreign,'orders/editor-context?orderId='+id,undefined,404);
        planned.baseOrderEtag=saved.orderEtag;
        planned.order.accessShopId=null;
      }
      const submitted=await request(sales,endpoint,planned);
      assert.equal(submitted.order.id,id);
      if(ordinary){
        assert.equal(submitted.order.approvalDraft.shopId,shops[0].id);
        assert.equal(submitted.order.accessShopId,undefined);
      }
      await request(foreign,'orders/editor-context?orderId='+id,undefined,404);
      await request(shared,'orders/editor-context?orderId='+id);
    }
    const receipt={id:tag,order:d,customerId:tag,customer:tag,method:tag,amount:20,time:'2026-12-01'};
    await db.query('INSERT INTO receipts(id,payload) VALUES(?,?)',[tag,JSON.stringify(receipt)]);
    await db.query('INSERT INTO feishu_receipt_approvals(id,status,payload) VALUES(?,?,?)',
      [mixed,'CANCELED',JSON.stringify({id:mixed,status:'CANCELED',allocations:[{orderId:a},{orderId:d}]})]);
    assert.equal((await request(sales,'receipts?page=1&q='+tag)).total,0);
    assert.equal((await request(foreign,'receipts?page=1&q='+tag)).total,1);
    assert.ok(!(await request(sales,'feishu/receipt-approvals')).some(row=>row.id===mixed));
    await request(cashier,'feishu/receipt-approvals',undefined,403);
    assert.ok((await request(root,'feishu/receipt-approvals')).some(row=>row.id===mixed));
    for(const departmentId of [abroad,dep]){
      await request(root,'system/users',{action:'update',name:member,displayName:member,role:'销售',status:'启用',departmentId});
      assert.deepEqual(ids(await state(sales)),[]);
    }
    await request(sales,'orders/'+a+'/editor-requests/'+body.requestId,undefined,404);
    await db.query('UPDATE user_profiles SET display_name=? WHERE name=?',[flagshipOwner,helper]);
    await db.query('INSERT INTO retail_shops(environment,shop_id,name,site) VALUES(?,?,?,?)',
      [retailEnv,flagship,'旗舰店测试档案','头条放心购']);
    flagshipFixtureCreated=true;
    const retailOrders=[
      {status:'Sent',refund:'NONE',currency:'CNY',buyerPaid:125.40},
      {status:'Sent',refund:'SUCCESS',currency:'CNY',buyerPaid:900},
      {status:'Sent',refund:'NONE',currency:'CNY',buyerPaid:500},
      {status:'Sent',refund:'NONE',currency:'USD',buyerPaid:80},
    ];
    for(const [index,order] of retailOrders.entries()){
      await db.query(`INSERT INTO retail_orders(environment,shop_id,o_id,so_id,order_date,modified_at,modified_ts,payload)
        VALUES(?,?,?,?,?,?,1,?)`,
      [retailEnv,flagship,tag+'-'+index,tag+'-sale-'+index,retailOrderDate,retailOrderDate+' 09:00:00',
        JSON.stringify({classification:'RETAIL',orderDate:retailOrderDate,items:[],...order})]);
    }
    await db.query('INSERT INTO jst_document_sales(environment,order_id,shop_id,o_id,so_id) VALUES(?,?,?,?,?)',
      [retailEnv,tag+'-link',flagship,tag+'-2',tag+'-sale-2']);
    await request(root,'sales/targets',{month:targetMonth,owner:flagshipOwner,amount:'1000',revision:0});
    for(const token of [root,sales]){
      const targets=await request(token,'sales/targets?month='+targetMonth);
      const person=targets.rows.find(row=>row.owner===flagshipOwner);
      assert.equal(person?.flagshipSales,'125.40');
      assert.equal(person?.orderAmount,'125.40');
      assert.equal(person?.settledAmount,'0.00');
      assert.equal(person?.remaining,'874.60');
      assert.equal(Number(person?.progress),12.54);
      assert.equal(targets.rows.filter(row=>row.flagshipSales).length,1);
    }
    const international=await request(foreign,'sales/targets?month='+targetMonth);
    assert.ok(!international.rows.some(row=>row.owner===flagshipOwner));
    await request(root,'system/order-scope',expanded,409);
    const last=await request(root,'system/order-scope');
    assert.ok(!last.members.some(entry=>entry.name===member));
    await request(root,'system/order-scope',{...last,enabled:false});
    assert.equal(ids(await state(sales)).length,5);
  }finally{
    try{
      await db.rollback();
      if(settings&&original!==undefined){
        await db.beginTransaction();
        await db.query('UPDATE state SET payload=? WHERE id=1',[original]);
        await db.query('UPDATE order_shop_scope SET revision=?,payload=? WHERE id=1',[settings.revision,typeof settings.payload==='string'?settings.payload:JSON.stringify(settings.payload)]);
        await db.query('DELETE FROM order_shop_assignments WHERE order_id=?',[unknown]);
        if(flagshipFixtureCreated){
          await db.query('DELETE FROM jst_document_sales WHERE environment=? AND order_id=?',[retailEnv,tag+'-link']);
          await db.query('DELETE FROM retail_orders WHERE environment=? AND shop_id=? AND so_id LIKE ?', [retailEnv,flagship,tag+'-sale-%']);
          await db.query('DELETE FROM retail_shops WHERE environment=? AND shop_id=?',[retailEnv,flagship]);
          await db.query('DELETE FROM sales_targets WHERE month_key=? AND owner=? AND updated_by=?',[targetMonth,flagshipOwner,admin]);
        }
        await db.query('DELETE FROM order_number_reservations WHERE actor_name IN (?)',[names]);
        await db.query('DELETE FROM order_editor_requests WHERE actor_name IN (?)',[names]);
        await db.query("DELETE FROM receipts WHERE id=? OR payload->>'$.order'=?",[tag,a]);
        await db.query('DELETE FROM feishu_receipt_approvals WHERE id=?',[mixed]);
        await db.query('DELETE FROM assets WHERE id=?',[asset]);
        await db.query("DELETE FROM audit WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.user')) IN (?)",[names]);
        await db.query('DELETE FROM auth_sessions WHERE user_name IN (?)',[names]);
        await db.query('DELETE FROM user_profiles WHERE name IN (?)',[names]);
        await db.query('DELETE FROM users WHERE name IN (?)',[names]);
        await db.query('DELETE FROM departments WHERE id IN (?)',[[dep,abroad]]);
        await db.commit();
      }
    }finally{await db.end()}
  }
});
