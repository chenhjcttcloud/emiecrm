import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createBusinessStateSync} from '../src/businessStateSync.js';
import {createBusinessDataStore} from '../src/businessDataStore.js';

const state=revision=>({revision,customers:[],orders:[],products:[]});
const deferred=()=>{let resolve;const promise=new Promise(yes=>{resolve=yes});return{promise,resolve}};

test('审批完成与收款完成共享首屏后的版本确认，只读取一次全量数据',async()=>{
 const initial=deferred(),paths=[];
 const store=createBusinessDataStore(async path=>{
  paths.push(path);return paths.length===1?initial.promise:{unchanged:true,revision:9};
 });
 const first=store.start(false);await Promise.resolve();
 const sales=createBusinessStateSync(options=>store.refresh(options));
 const receipts=createBusinessStateSync(options=>store.refresh(options));
 const syncing=Promise.all([sales.refresh(),receipts.refresh()]);
 initial.resolve(state(9));await first;
 const results=await syncing;
 assert.strictEqual(results[0],results[1]);
 assert.deepEqual(paths,['state','state?knownRevision=9']);
});

test('刷新失败保留待同步标记，下次轮询重试成功后才清除',async()=>{
 let succeed=false;const options=[];
 const sync=createBusinessStateSync(async option=>{options.push(option);return succeed?state(3):null});
 sync.markChanged();assert.equal(sync.needsRefresh(),true);
 await assert.rejects(sync.refresh(),/业务数据刷新失败/);
 assert.equal(sync.needsRefresh(),true);
 succeed=true;assert.equal((await sync.refresh()).revision,3);
 assert.equal(sync.needsRefresh(),false);
 assert.deepEqual(options,[{afterInflight:true},{afterInflight:true}]);
});

test('旧确认不会清除读取期间收到的新变更，反序完成也不回退确认标记',async()=>{
 const first=deferred(),second=deferred();let calls=0;
 const sync=createBusinessStateSync(()=>++calls===1?first.promise:second.promise);
 sync.markChanged();const old=sync.refresh();
 sync.markChanged();first.resolve(state(1));await old;
 assert.equal(sync.needsRefresh(),true);
 const latest=sync.refresh();second.resolve(state(2));await latest;
 assert.equal(sync.needsRefresh(),false);

 const reads=[deferred(),deferred()];let index=0;
 const outOfOrder=createBusinessStateSync(()=>reads[index++].promise);
 outOfOrder.markChanged();const older=outOfOrder.refresh();
 outOfOrder.markChanged();const newer=outOfOrder.refresh();
 reads[1].resolve(state(4));await newer;
 reads[0].resolve(state(3));await older;
 assert.equal(outOfOrder.needsRefresh(),false);
});
