import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createDashboardReportCache,dashboardReportKey} from '../src/dashboardReportCache.js';
const report=id=>({summary:{id},target:{},daily:[],orders:[],advanceReceipts:[],options:{owners:[],customers:[]}});
const deferred=()=>{let resolve,reject;const promise=new Promise((yes,no)=>{resolve=yes;reject=no});return {promise,resolve,reject}};
const key=dashboardReportKey({month:'2026-12'});

test('report keys keep month, owner and customer filters separate and URL encoded',()=>{
 const params=new URLSearchParams(dashboardReportKey({month:'2026-11',owner:'甲 & 乙',customerId:'c/1'}));
 assert.deepEqual([...params],[['month','2026-11'],['owner','甲 & 乙'],['customerId','c/1']]);
 assert.notEqual(key,dashboardReportKey({month:'2026-11'}));
});

test('excluded customer names remain separate across requests, caches and old servers',async()=>{
 const filters={month:'2026-12',excludeSam:true,excludeCustomerNames:['华东,华南','甲 & 乙']};
 const filteredKey=dashboardReportKey(filters),params=new URLSearchParams(filteredKey);
 assert.equal(params.get('excludeSam'),'true');
 assert.deepEqual(params.getAll('excludeCustomerName'),filters.excludeCustomerNames);
 assert.notEqual(filteredKey,dashboardReportKey({...filters,excludeSam:false}));
 assert.notEqual(filteredKey,dashboardReportKey({...filters,excludeCustomerNames:['华东','华南','甲 & 乙']}));
 const cache=createDashboardReportCache(),api=async()=>report('unfiltered');
 await cache.read(api,key);
 assert.equal(cache.peek(api,filteredKey),null);
 await assert.rejects(cache.read(api,filteredKey),/未应用排除条件/);
 assert.equal(cache.peek(api,filteredKey),null);
 assert.equal(cache.peek(api,key).data.summary.id,'unfiltered');
});

test('fresh reports reuse only the same API and login/data scope',async()=>{
 const cache=createDashboardReportCache();let first=0,second=0;
 const a=async()=>report(++first),b=async()=>report(++second);
 const original=await cache.read(a,key,{scope:'login-a:1'});
 assert.strictEqual(await cache.read(a,key,{scope:'login-a:1'}),original);assert.equal(first,1);
 assert.equal(cache.peek(b,key,'login-a:1'),null);
 await cache.read(b,key,{scope:'login-a:1'});assert.equal(second,1);
 assert.equal(cache.peek(a,key,'login-b:1'),null);
 await cache.read(a,key,{scope:'login-b:1'});assert.equal(first,2);
 assert.equal(cache.peek(a,key,'login-b:2'),null,'business/permission version must invalidate login cache');
});

test('TTL expires without extending on hits, stale data remains during a new read, and force bypasses freshness',async()=>{
 let clock=0,calls=0;const cache=createDashboardReportCache({now:()=>clock,ttlMs:100});
 const api=async()=>report(++calls),initial=await cache.read(api,key);
 clock=99;assert.equal(cache.peek(api,key).fresh,true);assert.strictEqual(await cache.read(api,key),initial);
 clock=100;assert.equal(cache.peek(api,key).fresh,false);assert.strictEqual(cache.peek(api,key).data,initial);
 assert.equal((await cache.read(api,key)).summary.id,2);
 assert.equal((await cache.read(api,key,{force:true})).summary.id,3);assert.equal(calls,3);
 clock=50;assert.equal(cache.peek(api,key).fresh,false,'backwards clocks must not prolong a cache hit');
});

test('failed or malformed responses preserve the last valid report and its original expiry',async()=>{
 let clock=0,outcome=report(1);const cache=createDashboardReportCache({now:()=>clock,ttlMs:100});
 const api=async()=>{if(outcome instanceof Error)throw outcome;return outcome};
 const initial=await cache.read(api,key);clock=50;outcome=Error('offline');
 await assert.rejects(cache.read(api,key,{force:true}),/offline/);assert.strictEqual(cache.peek(api,key).data,initial);
 outcome={summary:{},target:{},orders:[]};await assert.rejects(cache.read(api,key,{force:true}),/看板数据格式无效/);
 for(const departmentTarget of [{},{rows:[null]}]){
  outcome={...report(2),departmentTarget};
  await assert.rejects(cache.read(api,key,{force:true}),/看板数据格式无效/);
  assert.strictEqual(cache.peek(api,key).data,initial);
 }
 clock=100;assert.equal(cache.peek(api,key).fresh,false);
 assert.equal(cache.peek(async()=>report(9),key),null);
});

test('aborted and superseded reads never populate the cache, including fetch implementations ignoring signal',async()=>{
 const cache=createDashboardReportCache(),old=deferred();let calls=0;
 const api=async(_path,_body,options)=>{assert(options.signal);return ++calls===1?old.promise:report(2)};
 const controller=new AbortController(),pending=cache.read(api,key,{signal:controller.signal});
 controller.abort();const current=await cache.read(api,key,{signal:new AbortController().signal});
 old.resolve(report(1));await assert.rejects(pending,error=>error.name==='AbortError');
 assert.strictEqual(cache.peek(api,key).data,current);
 const already=new AbortController();already.abort();
 await assert.rejects(cache.read(api,key,{signal:already.signal}),error=>error.name==='AbortError');assert.equal(calls,2);
});

test('scope changes during a request reject old data rather than cache it under a new identity',async()=>{
 const cache=createDashboardReportCache(),pending=deferred();let scope='account-a';
 const api=async()=>pending.promise;
 const old=cache.read(api,key,{scope,getScope:()=>scope});scope='account-b';
 assert.equal(cache.peek(api,key,scope),null);pending.resolve(report('private-a'));
 await assert.rejects(old,error=>error.name==='AbortError');assert.equal(cache.peek(api,key,scope),null);
});

test('older finally cannot delete the newer request ticket for the same filters',async()=>{
 const cache=createDashboardReportCache(),first=deferred(),second=deferred();let calls=0;
 const api=async()=>++calls===1?first.promise:second.promise;
 const old=cache.read(api,key),newer=cache.read(api,key,{force:true});
 first.reject(new DOMException('cancelled','AbortError'));await assert.rejects(old,error=>error.name==='AbortError');
 second.resolve(report(2));assert.equal((await newer).summary.id,2);assert.equal(cache.peek(api,key).data.summary.id,2);
});

test('a late old success cannot overwrite a newer forced result',async()=>{
 const cache=createDashboardReportCache(),first=deferred(),second=deferred();let calls=0;
 const api=async()=>++calls===1?first.promise:second.promise;
 const old=cache.read(api,key),newer=cache.read(api,key,{force:true});
 second.resolve(report(2));await newer;first.resolve(report(1));
 await assert.rejects(old,error=>error.name==='AbortError');assert.equal(cache.peek(api,key).data.summary.id,2);
});

test('cache retention is bounded and recent lookups survive eviction',async()=>{
 const cache=createDashboardReportCache({maxEntries:2}),api=async path=>report(path);
 await cache.read(api,'a');await cache.read(api,'b');assert(cache.peek(api,'a'));
 await cache.read(api,'c');assert.equal(cache.peek(api,'b'),null);assert(cache.peek(api,'a'));assert(cache.peek(api,'c'));
});
