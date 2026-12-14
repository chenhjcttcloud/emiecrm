import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createBusinessDataStore} from '../src/businessDataStore.js';

const state=(revision,ids=[])=>({revision,customers:ids.map(id=>({id,name:id})),products:[],orders:[]});
const deferred=()=>{let resolve,reject;const promise=new Promise((yes,no)=>{resolve=yes;reject=no});return{promise,resolve,reject}};

test('刷新取得其他会话新增客户，并合并重复刷新请求',async()=>{
 const next=deferred();let calls=0;
 const store=createBusinessDataStore(async()=>++calls===1?state(1,['c1']):next.promise);
 await store.start(false);
 const first=store.refresh(),second=store.refresh();
 assert.strictEqual(first,second);
 await Promise.resolve();
 assert.equal(calls,2);
 assert.equal(store.getSnapshot().refreshing,true);
 next.resolve(state(2,['c1','c2']));
 assert.deepEqual((await first).customers.map(c=>c.id),['c1','c2']);
 assert.equal(store.getSnapshot().refreshing,false);
});

test('首次加载失败可重试，后台刷新失败保留客户并单独显示错误',async()=>{
 let outcome=Error('暂时离线');
 const store=createBusinessDataStore(async()=>{if(outcome instanceof Error)throw outcome;return outcome});
 assert.equal(await store.start(false),null);
 assert.equal(store.getSnapshot().loading,false);
 assert.equal(store.getSnapshot().loadError,'暂时离线');
 outcome=state(1,['c1']);
 assert.equal((await store.retry()).revision,1);
 assert.equal(store.getSnapshot().loadError,'');
 outcome=Error('刷新离线');
 assert.equal(await store.refresh(),null);
 assert.equal(store.getSnapshot().loadError,'');
 assert.equal(store.getSnapshot().refreshError,'刷新离线');
 assert.deepEqual(store.getSnapshot().data.customers.map(c=>c.id),['c1']);
 outcome=state(2,['c1','c2']);await store.refresh();
 assert.equal(store.getSnapshot().refreshError,'');
});

test('迟到的读取不会覆盖已保存的新版本，函数式更新同样遵守版本顺序',async()=>{
 const oldRead=deferred();let reads=0;
 const store=createBusinessDataStore(async(_path,body)=>body?state(3,['saved']):++reads===1?state(1):oldRead.promise);
 await store.start(true);
 const pending=store.refresh();await Promise.resolve();
 await store.save(state(1,['draft']));
 oldRead.resolve(state(2,['stale']));
 assert.equal((await pending).revision,3);
 assert.deepEqual(store.getSnapshot().data.customers.map(c=>c.id),['saved']);
 store.setData(previous=>({...previous,revision:4,customers:[{id:'updated'}]}));
 store.setData(state(2,['old']));
 assert.equal(store.getSnapshot().data.revision,4);
 assert.deepEqual(store.getSnapshot().data.customers.map(c=>c.id),['updated']);
});

test('后台刷新不会替旧表单提升提交版本，服务器仍能拒绝冲突',async()=>{
 let received;let reads=0;
 const store=createBusinessDataStore(async(_path,body)=>{
  if(body){received=body;const error=Error('数据已更新');error.status=409;throw error}
  return state(++reads);
 });
 const old=await store.start(true);await store.refresh();
 await assert.rejects(store.save({...old,customers:[{id:'draft'}]}),error=>error.status===409);
 assert.equal(received.revision,1);
 assert.equal(store.getSnapshot().data.revision,2);
});

test('卸载或权限变化后忽略过时读取，且不会执行旧权限下的初始化写入',async()=>{
 const old=deferred();let reads=0,posts=0;const notifications=[];
 const store=createBusinessDataStore(async(_path,body)=>{
  if(body){posts++;return state(1)}
  return ++reads===1?old.promise:state(2,['current']);
 },snapshot=>notifications.push(snapshot));
 const stale=store.start(true);await Promise.resolve();
 store.dispose();
 await store.start(false);
 old.resolve(null);
 assert.equal(await stale,null);
 assert.equal(posts,0);
 assert.equal(store.getSnapshot().data.revision,2);
 const count=notifications.length;
 store.dispose();
 assert.equal(await store.refresh(),null);
 store.setData(state(3));
 assert.equal(notifications.length,count);
});

test('仅写权限账号初始化空库，初始化竞争409后重新读取',async()=>{
 let reads=0,posts=0;
 const store=createBusinessDataStore(async(_path,body)=>{
  if(body){posts++;const error=Error('已由其他会话初始化');error.status=409;throw error}
  return ++reads===1?null:state(1,['existing']);
 });
 assert.equal((await store.start(true)).customers[0].id,'existing');
 assert.equal(posts,1);
 const viewer=createBusinessDataStore(async(_path,body)=>{assert.equal(body,undefined);return null});
 assert.deepEqual((await viewer.start(false)).customers,[]);
});

test('同版刷新只请求版本确认，保留数据对象及迁移原始资料',async()=>{
 const loaded=state(2710,['旧客户']);
 loaded.customers[0].openingBalance=86.5;
 loaded.customers[0].legacySource={id:'0000000000000001',fields:{预收款金额:'86.50',负责人:null}};
 const paths=[];
 const store=createBusinessDataStore(async path=>{
  paths.push(path);return paths.length===1?loaded:{unchanged:true,revision:2710};
 });
 await store.start(false);
 assert.strictEqual(await store.refresh(),loaded);
 assert.strictEqual(store.getSnapshot().data,loaded);
 assert.deepEqual(paths,['state','state?knownRevision=2710']);
 assert.deepEqual(loaded.customers[0].legacySource.fields,{预收款金额:'86.50',负责人:null});
 assert.equal(store.getSnapshot().refreshing,false);
});

test('后台短时刷新复用最近确认，手动刷新始终向服务器核对版本',async()=>{
 let clock=1000,calls=0;
 const store=createBusinessDataStore(async()=>++calls===1?state(1,['c1']):{unchanged:true,revision:1},()=>{},{now:()=>clock});
 const original=await store.start(false);
 clock=3999;
 assert.strictEqual(await store.refresh({maxAgeMs:3000}),original);
 assert.equal(calls,1);
 clock=4000;
 assert.strictEqual(await store.refresh({maxAgeMs:3000}),original);
 assert.equal(calls,2,'有效期结束须重新确认版本');
 clock=4001;
 await store.refresh();
 assert.equal(calls,3,'显式刷新不受后台有效期影响');
});

test('已有强制刷新在途时，后台刷新复用同一请求而非返回旧缓存',async()=>{
 const pending=deferred();let calls=0;
 const store=createBusinessDataStore(async()=>++calls===1?state(1):pending.promise,()=>{},{now:()=>1000});
 await store.start(false);
 const strong=store.refresh();
 assert.strictEqual(store.refresh({maxAgeMs:3000}),strong);
 await Promise.resolve();assert.equal(calls,2);
 pending.resolve(state(2,['latest']));
 assert.equal((await strong).revision,2);
});

test('失败的版本确认不会伪装成近期成功，后台请求能立即重试',async()=>{
 let clock=1000,calls=0;
 const store=createBusinessDataStore(async()=>{
  calls++;if(calls===1)return state(1,['c1']);
  if(calls===2)throw Error('网络断开');
  return state(2,['c1','c2']);
 },()=>{},{now:()=>clock});
 await store.start(false);clock=1100;
 assert.equal(await store.refresh(),null);
 assert.equal(store.getSnapshot().refreshError,'网络断开');
 assert.equal((await store.refresh({maxAgeMs:3000})).revision,2);
 assert.equal(calls,3);
 assert.equal(store.getSnapshot().refreshError,'');
});

test('保存和服务端推送确认新版本，忽略旧推送不延长有效期',async()=>{
 let clock=1000,reads=0;
 const store=createBusinessDataStore(async(_path,body)=>body?state(2,['saved']):state(++reads),()=>{},{now:()=>clock});
 await store.start(true);clock=5000;
 await store.save(state(1,['draft']));
 clock=7999;await store.refresh({maxAgeMs:3000});assert.equal(reads,1);
 store.setData(previous=>({...previous,revision:3,customers:[{id:'server-push'}]}));
 clock=10000;store.setData(state(2,['old-push']));
 clock=10998;await store.refresh({maxAgeMs:3000});assert.equal(reads,1);
 clock=10999;await store.refresh({maxAgeMs:3000});assert.equal(reads,2,'旧推送不能为当前缓存延期');
 assert.equal(store.getSnapshot().data.revision,3);
});

test('迟到的旧版本确认不会回滚已保存数据或延长新版本确认时间',async()=>{
 let clock=1000,reads=0;const old=deferred(),paths=[];
 const store=createBusinessDataStore(async(path,body)=>{
  if(body)return state(3,['saved']);
  paths.push(path);reads++;return reads===1?state(1):reads===2?old.promise:{unchanged:true,revision:3};
 },()=>{},{now:()=>clock});
 await store.start(true);clock=5000;
 const pending=store.refresh();await Promise.resolve();clock=5100;
 const saved=await store.save(state(1,['draft']));
 clock=10000;old.resolve({unchanged:true,revision:1});
 assert.strictEqual(await pending,saved);
 assert.strictEqual(store.getSnapshot().data,saved);
 await store.refresh({maxAgeMs:3000});
 assert.equal(reads,3);
 assert.equal(paths[2],'state?knownRevision=3');
});

test('异常版本确认不能清空客户或变成可复用缓存',async()=>{
 let reads=0;
 const original=state(1,['kept']);
 const store=createBusinessDataStore(async()=>++reads===1?original:reads===2?{unchanged:true,revision:2}:{unchanged:true,revision:1});
 await store.start(false);
 assert.equal(await store.refresh(),null);
 assert.strictEqual(store.getSnapshot().data,original);
 assert.match(store.getSnapshot().refreshError,/业务版本/);
 assert.strictEqual(await store.refresh({maxAgeMs:3000}),original);
 assert.equal(reads,3);
 const initial=createBusinessDataStore(async()=>({unchanged:true,revision:1}));
 assert.equal(await initial.start(false),null);
 assert.match(initial.getSnapshot().loadError,/业务版本/);
});

test('旧权限生命周期的版本确认不能改变新生命周期数据',async()=>{
 const pending=deferred();let reads=0;
 const store=createBusinessDataStore(async()=>++reads===1?state(1):reads===2?pending.promise:state(2,['current']));
 await store.start(true);const old=store.refresh();await Promise.resolve();
 store.dispose();await store.start(false);
 pending.resolve({unchanged:true,revision:1});
 assert.equal(await old,null);
 assert.equal(store.getSnapshot().data.revision,2);
 assert.equal(store.getSnapshot().refreshing,false);
});

test('首屏读取在途时多个完成通知共用尾随版本确认，不重复下载全量数据',async()=>{
 const initial=deferred(),paths=[],loaded=state(7,['customer']);
 const store=createBusinessDataStore(async path=>{
  paths.push(path);return paths.length===1?initial.promise:{unchanged:true,revision:7};
 });
 const started=store.start(false);await Promise.resolve();
 const sales=store.refresh({afterInflight:true}),receipts=store.refresh({afterInflight:true});
 assert.strictEqual(sales,receipts);
 assert.strictEqual(store.refresh(),started,'普通读取仍复用当前请求');
 assert.deepEqual(paths,['state']);
 initial.resolve(loaded);
 assert.strictEqual(await sales,loaded);
 assert.deepEqual(paths,['state','state?knownRevision=7']);
 assert.strictEqual(store.getSnapshot().data,loaded);
});

test('完成事件晚于首屏读取开始时，尾随确认取得提交后的新版本',async()=>{
 const initial=deferred(),paths=[];
 const store=createBusinessDataStore(async path=>{
  paths.push(path);return paths.length===1?initial.promise:state(2,['booked']);
 });
 const started=store.start(false);await Promise.resolve();
 const completed=store.refresh({afterInflight:true});
 initial.resolve(state(1,['before-booking']));
 assert.equal((await started).revision,1);
 assert.equal((await completed).revision,2);
 assert.deepEqual(paths,['state','state?knownRevision=1']);
 assert.equal(store.getSnapshot().data.customers[0].id,'booked');
});

test('首屏读取后收到完成通知直接确认版本，确认期间的新通知另排一次',async()=>{
 const confirming=deferred(),paths=[];
 const store=createBusinessDataStore(async path=>{
  paths.push(path);
  return paths.length===1?state(1):paths.length===2?confirming.promise:state(3,['latest']);
 });
 await store.start(false);
 const firstNotice=store.refresh({afterInflight:true});await Promise.resolve();
 const secondNotice=store.refresh({afterInflight:true}),thirdNotice=store.refresh({afterInflight:true});
 assert.notStrictEqual(firstNotice,secondNotice);
 assert.strictEqual(secondNotice,thirdNotice);
 confirming.resolve(state(2,['first-notice']));
 assert.equal((await firstNotice).revision,2);
 assert.equal((await secondNotice).revision,3);
 assert.deepEqual(paths,['state','state?knownRevision=1','state?knownRevision=2']);
});

test('首屏尾随请求已经开始后再收到完成通知，不能复用过早的尾随结果',async()=>{
 const initial=deferred(),trailing=deferred(),paths=[];
 const store=createBusinessDataStore(async path=>{
  paths.push(path);
  return paths.length===1?initial.promise:paths.length===2?trailing.promise:state(3,['last-completion']);
 });
 const first=store.start(false);await Promise.resolve();
 const firstCompletion=store.refresh({afterInflight:true});
 initial.resolve(state(1));await first;await Promise.resolve();
 assert.equal(paths.length,2);
 const laterCompletion=store.refresh({afterInflight:true});
 assert.notStrictEqual(firstCompletion,laterCompletion);
 trailing.resolve(state(2));
 assert.equal((await firstCompletion).revision,2);
 assert.equal((await laterCompletion).revision,3);
 assert.deepEqual(paths,['state','state?knownRevision=1','state?knownRevision=2']);
});

test('尾随确认失败后清空队列并可重试，首次失败也能由尾随读取恢复',async()=>{
 const initial=deferred();let calls=0;
 const store=createBusinessDataStore(async()=>{
  calls++;if(calls===1)return initial.promise;
  if(calls===2)throw Error('确认离线');
  return state(2,['recovered']);
 });
 store.start(false);await Promise.resolve();
 const failed=store.refresh({afterInflight:true});initial.resolve(state(1));
 assert.equal(await failed,null);
 assert.equal(store.getSnapshot().refreshError,'确认离线');
 assert.equal((await store.refresh({afterInflight:true})).revision,2);
 assert.equal(calls,3);
 const read=deferred();let initialCalls=0;
 const recovering=createBusinessDataStore(async()=>++initialCalls===1?read.promise:state(1));
 const first=recovering.start(false);await Promise.resolve();
 const trailing=recovering.refresh({afterInflight:true});read.reject(Error('首屏断线'));
 assert.equal(await first,null);
 assert.equal((await trailing).revision,1);
 assert.equal(recovering.getSnapshot().loadError,'');
});

test('卸载或权限生命周期切换取消旧尾随确认，不影响新队列',async()=>{
 for(const restart of [false,true]){
  const old=deferred(),paths=[];
  const store=createBusinessDataStore(async path=>{
   paths.push(path);return paths.length===1?old.promise:state(2,['new-permission']);
  });
  const initial=store.start(true);await Promise.resolve();
  const queued=store.refresh({afterInflight:true});store.dispose();
  if(restart)await store.start(false);
  old.resolve(state(1,['old-permission']));
  assert.equal(await initial,null);assert.equal(await queued,null);
  assert.equal(paths.length,restart?2:1,'旧队列不能发出跨生命周期的请求');
  if(restart)assert.equal(store.getSnapshot().data.revision,2);
 }
});

test('分页首屏延迟完整读取，不请求或初始化state，显式操作才读取完整快照',async()=>{
 const paths=[],full=state(12,['legacy-customer']);
 full.customers[0].legacySource={fields:{历史编号:'保留'}};
 const store=createBusinessDataStore(async(path,body)=>{paths.push({path,body});return full});
 assert.equal(await store.start(true,{deferInitialRead:true}),null);
 assert.deepEqual(paths,[]);assert.equal(store.getSnapshot().loaded,false);
 assert.equal(store.getSnapshot().loading,false);
 await assert.rejects(store.save(state(0)),/先读取完整/);
 assert.deepEqual(paths,[]);
 assert.strictEqual(await store.refresh({afterInflight:true}),full);
 assert.equal(store.getSnapshot().loaded,true);
 assert.equal(paths.length,1);assert.equal(paths[0].path,'state');assert.equal(paths[0].body,undefined);
 assert.equal(store.getSnapshot().data.customers[0].legacySource.fields.历史编号,'保留');
});

test('分页DTO不能进入setData/save，也不能把未加载的完整库标记为已加载',async()=>{
 const dto={displayOnly:true,rows:[],total:0,customers:[],products:[],orders:[]};
 let calls=0;
 const store=createBusinessDataStore(async()=>{calls++;return dto});
 await store.start(true,{deferInitialRead:true});
 assert.throws(()=>store.setData(dto),/订单列表数据不能用于保存/);
 await assert.rejects(store.save(dto),/订单列表数据不能用于保存/);
 assert.equal(calls,0);assert.equal(store.getSnapshot().loaded,false);
 assert.equal(await store.refresh(),null);
 assert.equal(store.getSnapshot().loaded,false);
 assert.match(store.getSnapshot().loadError,/订单列表数据不能用于保存/);
 assert.deepEqual(store.getSnapshot().data.customers,[]);
});

test('分页路由切到普通页才启动完整读取，返回分页时不重读完整库',async()=>{
 let calls=0;const full=state(3,['full']);
 const store=createBusinessDataStore(async()=>{calls++;return full});
 await store.start(false,{deferInitialRead:true});assert.equal(calls,0);
 store.dispose();await store.start(false);
 assert.equal(calls,1);assert.equal(store.getSnapshot().loaded,true);
 store.dispose();await store.start(false,{deferInitialRead:true});
 assert.equal(calls,1);assert.strictEqual(store.getSnapshot().data,full);
});

test('compact/context标记只要出现就拒绝，false不能绕过完整数据guard',async()=>{
 const store=createBusinessDataStore(async()=>state(1));await store.start(true);
 for(const marker of ['displayOnly','editorContext','compact'])for(const value of [true,false]){
  const input={...state(2),[marker]:value};assert.throws(()=>store.setData(input),/完整业务数据/);await assert.rejects(store.save(input),/完整业务数据/);
 }
});
test('compact失效保留完整数据显示，旧full读取及unchanged不能恢复fresh',async()=>{
 for(const unchanged of [false,true]){
  const pending=deferred();let calls=0;
  const store=createBusinessDataStore(async()=>++calls===1?state(1,['old']):calls===2?pending.promise:state(3,['current']));
  await store.start(true);const oldRead=store.refresh();await Promise.resolve();store.markStale();
  pending.resolve(unchanged?{unchanged:true,revision:1}:state(2,['late']));assert.equal(await oldRead,null);
  assert.equal(store.getSnapshot().stale,true);assert.equal(store.getSnapshot().data.revision,1);
  assert.equal((await store.ensureFresh()).revision,3);assert.equal(calls,3);assert.equal(store.getSnapshot().stale,false);
 }
});
test('失效前已提交的legacy save ack不能洗白缓存，next legacy仍真读',async()=>{
 const oldSave=deferred();let reads=0;
 const store=createBusinessDataStore(async(_path,body)=>body?oldSave.promise:state(++reads===1?1:3));
 await store.start(true);const saving=store.save(state(1));await Promise.resolve();store.markStale();oldSave.resolve(state(2,['late-ack']));
 assert.equal(await saving,null);assert.equal(store.getSnapshot().stale,true);assert.equal(store.getSnapshot().data.revision,1);
 assert.equal((await store.ensureFresh()).revision,3);assert.equal(reads,2);
});
test('失效后的ensureFresh读取失败不返回旧数据，后续能重试',async()=>{
 let reads=0;const store=createBusinessDataStore(async()=>{if(++reads===2)throw Error('离线');return state(reads)});
 await store.start(true);store.markStale();assert.equal(await store.ensureFresh(),null);assert.equal(store.getSnapshot().stale,true);
 assert.equal((await store.ensureFresh()).revision,3);assert.equal(store.getSnapshot().stale,false);
});
test('外部旧full ack在compact失效后只能更新展示，不能恢复fresh',async()=>{
 let reads=0;const store=createBusinessDataStore(async()=>state(++reads===1?1:3));await store.start(true);store.markStale();store.setData(state(2,['old-external-ack']));
 assert.equal(store.getSnapshot().data.revision,2);assert.equal(store.getSnapshot().stale,true);assert.equal((await store.ensureFresh()).revision,3);assert.equal(reads,2);
});
test('失效后条件读取期间更高版本外部ack，unchanged或低版本full不得洗白',async()=>{
 for(const result of [{unchanged:true,revision:1},state(1)]){
  let reads=0;const pending=deferred(),store=createBusinessDataStore(async()=>++reads===1?state(1):reads===2?pending.promise:state(3));
  await store.start(true);store.markStale();const refreshing=store.ensureFresh();await Promise.resolve();store.setData(state(2));pending.resolve(result);
  assert.equal(await refreshing,null);assert.equal(store.getSnapshot().stale,true);assert.equal(store.getSnapshot().data.revision,2);
  assert.equal((await store.ensureFresh()).revision,3);assert.equal(store.getSnapshot().stale,false);
 }
});
