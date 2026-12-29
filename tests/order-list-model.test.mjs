import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createOrderListStore,orderCreatedTime,orderListQuery,mergeOrderListShipments,orderPageSizes,savedOrderPageSize} from '../src/orderListModel.js';

test('订单创建时间按北京时间显示并保留纯日期和分钟精度',()=>{
 for(const [raw,expected] of [
  ['2026-12-11 09:04:08','2026-12-11 09:04:08'],
  ['2026-12-11T09:04','2026-12-11 09:04'],
  ['2026-12-10T16:00:00Z','2026-12-11 00:00:00'],
  ['2026-12-11 00:08:59.018+0900','2026-12-10 23:08:59'],
  ['2026-12-11T20:12-04:00','2026-12-12 08:12'],
  ['2024-02-29','2024-02-29']
 ])assert.equal(orderCreatedTime(raw),expected,raw);
 for(const invalid of [undefined,null,'',' ','--','2026-02-30','2026-02-30T10:00:00Z','2026-12-11 25:10:00','2026-12-11 01:08+24:00'])
  assert.equal(orderCreatedTime(invalid),'',String(invalid));
});

test('订单默认每页 15 条，旧版自动保存的 20 改用新默认值，保留其他偏好和新选择',()=>{
 assert.equal(new URLSearchParams(orderListQuery()).get('pageSize'),'15');
 assert.deepEqual(orderPageSizes,[15,20,50,100]);
 for(const saved of [null,20,5,{pageSize:200}])assert.equal(savedOrderPageSize(saved),15);
 for(const value of [50,100])assert.equal(savedOrderPageSize(value),value);
 for(const pageSize of orderPageSizes)assert.equal(savedOrderPageSize({pageSize}),pageSize);
});

const page=(revision,id='row',number=1)=>({displayOnly:true,revision,rows:[{id}],total:42,page:number,pageSize:15,options:{customers:[],owners:[],statuses:[]},summary:{orderCount:42,pendingCount:0,total:'100.00'},shipments:{}});
const deferred=()=>{let resolve,reject;const promise=new Promise((yes,no)=>{resolve=yes;reject=no});return{promise,resolve,reject}};

test('分页与全量CSV使用相同关键字、字段、类型和排序，仅CSV去除分页',()=>{
 const params={page:3,pageSize:50,query:'  ABC 品牌 ',type:'all',sort:true,filters:{customer:'甲',owner:'张三',status:'草稿',updatedFrom:'2026-12-01',updatedTo:'2026-12-11'}};
 const list=new URLSearchParams(orderListQuery(params)),csv=new URLSearchParams(orderListQuery(params,true));
 assert.equal(list.get('page'),'3');assert.equal(list.get('pageSize'),'50');
 assert.equal(csv.has('page'),false);assert.equal(csv.has('pageSize'),false);
 list.delete('page');list.delete('pageSize');assert.deepEqual([...list],[...csv]);
 assert.equal(csv.get('q'),'ABC 品牌');assert.equal(csv.get('sort'),'desc');assert.equal(csv.get('type'),'all');
 for(const exportAll of [false,true]){
  assert.equal(new URLSearchParams(orderListQuery({},exportAll)).get('sort'),'desc');
  assert.equal(new URLSearchParams(orderListQuery({filters:{owner:'张三'},query:'客户'},exportAll)).get('sort'),'desc');
  assert.equal(new URLSearchParams(orderListQuery({sort:false},exportAll)).get('sort'),'asc');
 }
});

test('列表store只请求分页接口，较早查询的迟到结果不能覆盖最新分页',async()=>{
 const older=deferred(),paths=[];
 const store=createOrderListStore(async path=>{paths.push(path);return paths.length===1?older.promise:page(2,'newest',2)});
 const first=store.start({query:'旧'});await Promise.resolve();
 store.configure({query:'最新',page:2});const latest=store.refresh();
 assert.equal((await latest).rows[0].id,'newest');
 older.resolve(page(1,'old'));assert.equal(await first,null);
 assert.equal(store.getSnapshot().data.rows[0].id,'newest');
 assert.equal(paths.length,2);assert.ok(paths.every(path=>path.startsWith('orders/list?')));
 assert.equal(new URL('http://local/'+paths[1]).searchParams.get('page'),'2');
});

test('多个变更通知合并尾随分页读取，提交前已开始的读取不算提交后确认',async()=>{
 const old=deferred(),tail=deferred(),paths=[];
 const store=createOrderListStore(async path=>{paths.push(path);return paths.length===1?old.promise:paths.length===2?tail.promise:page(3,'final')});
 const first=store.start({});await Promise.resolve();
 const mutation=store.refresh({afterInflight:true});
 assert.strictEqual(mutation,store.refresh({afterInflight:true}));
 old.resolve(page(1,'before-write'));await first;await Promise.resolve();
 assert.equal(paths.length,2);
 const later=store.refresh({afterInflight:true});assert.notStrictEqual(later,mutation);
 tail.resolve(page(2,'first-write'));
 assert.equal((await mutation).revision,2);assert.equal((await later).revision,3);
 assert.equal(paths.length,3);
});

test('审批确认刷新期间翻页，等待当前页而不是将被替代的查询当作刷新失败',async()=>{
 const old=deferred(),current=deferred(),paths=[];
 const store=createOrderListStore(async path=>{
  paths.push(path);
  return paths.length===1?old.promise:paths.length===2?current.promise:page(3,'current',2);
 });
 const first=store.start({page:1});await Promise.resolve();
 const confirmation=store.refresh({afterInflight:true});
 store.configure({page:2});const next=store.refresh();await Promise.resolve();
 old.resolve(page(1,'old',1));await first;
 current.resolve(page(2,'page-two',2));await next;
 const confirmed=await confirmation;
 assert.equal(confirmed.page,2);
 assert.equal(store.getSnapshot().data.page,2);
 assert.equal(store.getSnapshot().error,'');
 assert.equal(paths.length,2,'最新分页已有读取，无需重复请求');
});

test('直接确认刷新被新查询替代时，采用当前页已完成的读取',async()=>{
 const old=deferred();let calls=0;
 const store=createOrderListStore(async()=>{
  if(++calls===1)return page(1);
  if(calls===2)return old.promise;
  return page(3,'latest',3);
 });
 await store.start({page:1});
 const confirmation=store.refresh({afterInflight:true});await Promise.resolve();
 store.configure({page:3});const latest=await store.refresh();old.resolve(page(2,'old',1));
 assert.strictEqual(await confirmation,latest);
 assert.equal(calls,3);
});

test('被替代的确认刷新不会掩盖当前分页的真实读取错误',async()=>{
 const old=deferred();let calls=0;
 const store=createOrderListStore(async()=>{
  if(++calls===1)return page(1);
  if(calls===2)return old.promise;
  throw Error('最新分页读取失败');
 });
 await store.start({page:1});
 const confirmation=store.refresh({afterInflight:true});await Promise.resolve();
 store.configure({page:2});await store.refresh();old.resolve(page(2,'old',1));
 assert.equal(await confirmation,null);
 assert.equal(store.getSnapshot().error,'最新分页读取失败');
 assert.equal(calls,3);
});

test('卸载之前的确认刷新不会继续读取重新挂载的订单列表',async()=>{
 const old=deferred();let calls=0;
 const store=createOrderListStore(async()=>++calls===1?old.promise:page(2,'new-session'));
 const first=store.start({});await Promise.resolve();
 const confirmation=store.refresh({afterInflight:true});
 store.dispose();await store.start({});old.resolve(page(1));await first;
 assert.equal(await confirmation,null);
 assert.equal(calls,2);
});

test('失败保留当前页且能重试；卸载后旧请求不能覆盖重新挂载的结果',async()=>{
 let fail=false;const store=createOrderListStore(async()=>{if(fail)throw Error('网络断开');return page(1)});
 const loaded=await store.start({});fail=true;assert.equal(await store.refresh(),null);
 assert.strictEqual(store.getSnapshot().data,loaded);assert.equal(store.getSnapshot().error,'网络断开');
 fail=false;await store.refresh();assert.equal(store.getSnapshot().error,'');
 const old=deferred();let calls=0;
 const lifecycle=createOrderListStore(async()=>++calls===1?old.promise:page(2,'current'));
 const stale=lifecycle.start({});await Promise.resolve();lifecycle.dispose();await lifecycle.start({});
 old.resolve(page(1,'stale'));assert.equal(await stale,null);assert.equal(lifecycle.getSnapshot().data.rows[0].id,'current');
});

test('完整state或畸形响应不能被当作列表显示',async()=>{
 const store=createOrderListStore(async()=>({revision:1,customers:[],products:[],orders:[]}));
 assert.equal(await store.start({}),null);assert.match(store.getSnapshot().error,/订单列表返回无效/);
 assert.equal(store.getSnapshot().data,null);assert.equal(store.getSnapshot().loading,false);
});

test('打开完整操作期间保留列表ERP绑定并合并详细快照，较新详细记录优先',()=>{
 const summary={orderId:'o1',soId:'so',oId:99,status:'ACCEPTED',effectiveOrder:{total:200,paid:30},updatedAt:'2026-12-11T08:00:00Z'};
 assert.strictEqual(mergeOrderListShipments({}, {o1:summary}).o1,summary);
 const detail={orderId:'o1',status:'FAILED',request:{shop_id:1},effectiveOrder:{total:100,items:[{product:'p1'}]},updatedAt:'2026-12-10T08:00:00Z'};
 const merged=mergeOrderListShipments({o1:detail},{o1:summary}).o1;
 assert.equal(merged.soId,'so');assert.equal(merged.status,'ACCEPTED');assert.equal(merged.request.shop_id,1);
 assert.equal(merged.effectiveOrder.total,200);assert.deepEqual(merged.effectiveOrder.items,[{product:'p1'}]);
 const newest={...detail,updatedAt:'2026-12-12T08:00:00Z',status:'SHIPPED'};
 assert.strictEqual(mergeOrderListShipments({o1:newest},{o1:summary}).o1,newest);
});

test('较新的分页摘要已清除外部差异时，不保留旧详细记录的差异标记',()=>{
 const detail={orderId:'o1',externalDifference:{id:'resolved'},updatedAt:'2026-12-10T08:00:00Z'};
 const summary={orderId:'o1',status:'ACCEPTED',updatedAt:'2026-12-11T08:00:00Z'};
 const cleared=mergeOrderListShipments({o1:detail},{o1:summary}).o1;
 assert.equal(Object.hasOwn(cleared,'externalDifference'),false);
 const stillOpen=mergeOrderListShipments({o1:detail},{o1:{...summary,externalDifference:true}}).o1;
 assert.deepEqual(stillOpen.externalDifference,{id:'resolved'});
 assert.deepEqual(detail.externalDifference,{id:'resolved'},'合并不修改详细缓存');
});

test('变更审批摘要清理旧状态，仅同一版本保留原审批详情',()=>{
 const detail={orderId:'o1',updatedAt:'2026-12-10T08:00:00Z',editVersion:'a',externalDifference:{id:'old'},
  externalApproval:{instanceCode:'first',changeId:'old',status:'PENDING',applicationStatus:'PENDING'}};
 const page={orderId:'o1',updatedAt:detail.updatedAt,editVersion:'a',externalDifference:{present:true},
  externalApproval:{status:'PENDING',applicationStatus:'PENDING'}};
 const merge=value=>mergeOrderListShipments({o1:detail},{o1:value}).o1;
 assert.deepEqual(merge(page).externalApproval,detail.externalApproval);
 assert.deepEqual(merge(page).externalDifference,detail.externalDifference);
 const newer={...page,editVersion:'b',externalApproval:{status:'APPROVED',applicationStatus:'APPLY_BLOCKED'}};
 assert.deepEqual(merge(newer).externalApproval,newer.externalApproval);
 assert.deepEqual(merge(newer).externalDifference,newer.externalDifference);
 const latest={orderId:'o1',updatedAt:'2026-12-11T08:00:00Z'};
 assert.equal(merge(latest).externalApproval,undefined);
 assert.equal(merge({...latest,externalDifference:{present:true}}).externalApproval,undefined);
 assert.equal(detail.externalApproval.instanceCode,'first');
});
