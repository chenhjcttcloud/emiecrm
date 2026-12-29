// Run serially with the other isolated Java/MySQL API tests.
import test from 'node:test';
import assert from 'node:assert/strict';
import {randomUUID,scryptSync} from 'node:crypto';
import mysql from 'mysql2/promise';

test('旧预收款只读展示、原单去重、按店铺共享及撤权均不改变业务账目',async()=>{
  const base=process.env.CRM_TEST_BASE_URL,database=process.env.CRM_DB_NAME;
  assert.ok(base&&database?.endsWith('_test'),'仅在独立测试服务和测试库中运行');
  const status=await (await fetch(base+'/api/status')).json();
  assert.equal(status.testMode,true);
  assert.equal(status.loginRequired,true);
  const db=await mysql.createConnection({host:process.env.CRM_DB_HOST||'mysql',user:process.env.CRM_DB_USER||'emiecrm',
    password:process.env.CRM_DB_PASSWORD||process.env.MYSQL_PASSWORD,database});
  const tag='lp-'+randomUUID().slice(0,12),password=randomUUID(),salt=randomUUID(),hash=scryptSync(password,salt,64).toString('hex');
  const names=['admin','owner','shared','other','company','denied'].map(s=>tag+'-'+s);
  const [admin,owner,shared,other,company,denied]=names;
  const shops=['94501','94502'].map(id=>({id,name:tag+id}));
  const path='legacy/history/prepayments',scope='system/order-scope',assignments=scope+'/orders';
  const tableId='legacy_advance_20261214',tableName='旧CRM预收款核对';
  const created='2026-04-20T14:30:00',customer=tag+'客户';
  const record=(suffix,amount,overrides={})=>({
    id:randomUUID(),number:tag+'-'+suffix,amount,tableId,tableName,...overrides
  });
  const main=record('first',120.5),missing=record('missing',null),alias=record('alias',33);
  const appIdMatch=record('already-linked-by-source-id',34);
  const records=[main,missing,alias,appIdMatch,record('unrelated',41,{tableName:'销售订单信息'}),
    record('other-table',42,{tableId:'other_table'}),record('not-archived',43,{flags:{archiveOnly:false}}),
    record('posted',44,{flags:{postingEffect:'POSTED'}}),record('linked',45,{flags:{targetId:tag+'-native'}}),
    record('pending',46,{status:'审批中'})];
  const projectedId=row=>'legacy-prepayment-'+row.id;
  const projectedIds=records.map(projectedId);
  const expected=row=>({id:projectedId(row),orderNumber:row.number,owner,customer,type:'预收款订单',
    status:'已批准',collectionStatus:'待回款',created,total:row.amount,archiveOnly:true,
    ...(row.shopName?{accessShopName:row.shopName}:{})});
  async function api(token,route,body,expectedStatus=200){
    const response=await fetch(base+'/api/'+route,{method:body?'POST':'GET',
      headers:{'Content-Type':'application/json',...(token?{Authorization:'Bearer '+token}:{})},
      body:body?JSON.stringify(body):undefined});
    assert.equal(response.status,expectedStatus,route+' '+(response.ok?'':await response.clone().text()));
    return response.json();
  }
  async function checkVisible(token,rows){
    const result=await api(token,path);
    assert.ok(Array.isArray(result));
    const byNumber=(a,b)=>a.orderNumber.localeCompare(b.orderNumber);
    const actual=result.filter(row=>projectedIds.includes(row.id)||row.orderNumber?.startsWith(tag));
    assert.deepEqual(actual.sort(byNumber),rows.map(expected).sort(byNumber));
  }
  const savedState=async()=> (await db.query('SELECT payload FROM state WHERE id=1'))[0][0].payload;
  const postingCounts=async()=> (await db.query('SELECT (SELECT COUNT(*) FROM receipts) AS receipts,'+
    '(SELECT COUNT(*) FROM legacy_history_receipts) AS historical'))[0][0];
  let original,settings,installed=false;
  try{
    await db.beginTransaction();
    original=await savedState();
    [[settings]]=await db.query('SELECT revision,payload FROM order_shop_scope WHERE id=1');
    const data=JSON.parse(original)??{customers:[],products:[],orders:[]};
    data.revision=Date.now();
    data.customers.push({id:tag,name:customer,balance:78.5});
    data.orders.push({id:tag+'-native',orderNumber:tag+'-new',previousOrderNumbers:[alias.number],
      type:'预收款订单',status:'已批准',customerId:tag,customer,owner,created,total:33,paid:0,items:[],
      accessShopId:shops[1].id,legacySource:{appRecordId:'rec-'+appIdMatch.number}});
    await db.query('UPDATE state SET payload=? WHERE id=1',[JSON.stringify(data)]);
    await db.query('INSERT INTO departments(id,name) VALUES(?,?)',[tag,tag]);
    await db.query("INSERT INTO roles(name,description,permissions) VALUES(?,'',JSON_ARRAY('dashboard.read'))",[tag]);
    for(const name of names){
      await db.query('INSERT INTO users(name,salt,password,role) VALUES(?,?,?,?)',
        [name,salt,hash,name===admin?'管理员':name===denied?tag:'销售']);
      await db.query('INSERT INTO user_profiles(name,display_name,department_id) VALUES(?,?,?)',[name,name,tag]);
    }
    for(const row of records){
      const payload={archiveOnly:true,postingEffect:'NONE',targetId:'',...row.flags,originalRecord:{private:tag},
        values:{订单编号:row.number,签单人:owner,客户名称:customer,预收款金额:row.amount,创建时间:created,
          审批状态:row.status??'已批准',回款状态:'待回款',备注:'不可返回的原始备注'}};
      await db.query('INSERT INTO legacy_history_records(id,base_token,table_id,record_id,table_name,payload) VALUES(?,?,?,?,?,?)',
        [row.id,tag,row.tableId,'rec-'+row.number,row.tableName,JSON.stringify(payload)]);
    }
    await db.query("UPDATE order_shop_scope SET payload=JSON_OBJECT('enabled',false,'departments',JSON_ARRAY(),'members',JSON_ARRAY()) WHERE id=1");
    await db.commit();
    installed=true;

    const [root,sales,helper,foreign,full,blocked]=await Promise.all(names.map(async name=>(await api(null,'login',{name,password})).token));
    const before=await api(root,'state'),counts=await postingCounts();
    assert.equal(before.customers.find(row=>row.id===tag).balance,78.5);
    assert.ok(!before.orders.some(row=>projectedIds.includes(row.id)));
    const grant=(name,mode,shopIds=[])=>({name,mode,shopIds,departmentId:tag});
    const config=await api(root,scope);
    await api(root,scope,{...config,enabled:true,departments:[{departmentId:tag,shops}],members:[
      grant(owner,'selected',[shops[0].id]),grant(shared,'department'),grant(other,'selected',[shops[1].id]),
      grant(company,'company'),grant(denied,'company')]});
    await api(null,path,undefined,401);
    await api(blocked,path,undefined,403);
    await checkVisible(root,[main,missing]);
    await checkVisible(full,[main,missing]);
    for(const token of [sales,helper,foreign])await checkVisible(token,[]);
    // A client must not be able to save display records, even after dropping the flag.
    for(const extra of [{archiveOnly:true},{id:projectedId(main)}]){
      const forged=structuredClone(before);
      forged.orders.push({...data.orders.at(-1),id:tag+'-copy',...extra});
      const rejected=await api(root,'state',{revision:before.revision,data:forged},400);
      assert.match(rejected.error,/历史预收款仅供查询/);
    }

    const preview=await api(root,assignments+'?q='+tag);
    assert.deepEqual(preview.rows.map(row=>row.id).sort(),[main,missing].map(projectedId).sort());
    assert.ok(preview.rows.every(row=>row.archiveOnly===true&&row.etag&&!row.shopId));
    const selected=preview.rows.find(row=>row.id===projectedId(main));
    const change={revision:preview.revision,shopId:shops[0].id,orders:[selected]};
    await api(sales,assignments,change,403);
    await api(root,assignments,{...change,orders:[{...selected,etag:'stale'}]},409);
    await api(root,assignments,change);
    main.shopName=shops[0].name;
    for(const token of [sales,helper])await checkVisible(token,[main]);
    await checkVisible(foreign,[]);
    await checkVisible(full,[main,missing]);
    await api(sales,'legacy/history/records?tableId='+tableId,undefined,403);
    assert.deepEqual(await api(root,'state'),before);
    assert.ok(!(await api(sales,'state')).orders.some(row=>projectedIds.includes(row.id)));

    const manual=await api(root,assignments+'?filter=manual&q='+tag);
    assert.deepEqual(manual.rows.map(row=>row.id),[projectedId(main)]);
    assert.equal(manual.rows[0].archiveOnly,true);
    assert.equal(manual.rows[0].shopId,shops[0].id);
    await api(root,assignments,{revision:manual.revision,shopId:'',orders:manual.rows});
    delete main.shopName;
    for(const token of [sales,helper])await checkVisible(token,[]);
    await checkVisible(full,[main,missing]);
    assert.deepEqual(await api(root,'state'),before);
    assert.deepEqual(JSON.parse(await savedState()),data);
    assert.deepEqual(await postingCounts(),counts);
  }finally{
    try{
      await db.rollback();
      if(installed){
        await db.beginTransaction();
        await db.query('UPDATE state SET payload=? WHERE id=1',[original]);
        await db.query('UPDATE order_shop_scope SET revision=?,payload=? WHERE id=1',[settings.revision,
          typeof settings.payload==='string'?settings.payload:JSON.stringify(settings.payload)]);
        await db.query('DELETE FROM order_shop_assignments WHERE order_id IN (?)',[projectedIds]);
        await db.query('DELETE FROM legacy_history_records WHERE base_token=? AND id IN (?)',[tag,records.map(row=>row.id)]);
        await db.query("DELETE FROM audit WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.user')) IN (?)",[names]);
        await db.query('DELETE FROM auth_sessions WHERE user_name IN (?)',[names]);
        await db.query('DELETE FROM user_profiles WHERE name IN (?)',[names]);
        await db.query('DELETE FROM users WHERE name IN (?)',[names]);
        await db.query('DELETE FROM roles WHERE name=?',[tag]);
        await db.query('DELETE FROM departments WHERE id=?',[tag]);
        await db.commit();
      }
    }finally{await db.end()}
  }
});
