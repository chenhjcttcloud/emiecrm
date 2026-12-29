import {test,afterEach} from 'node:test';
import assert from 'node:assert/strict';
import {api,apiCacheScope} from '../src/authApi.js';
const originals={fetch:globalThis.fetch,window:globalThis.window,sessionStorage:globalThis.sessionStorage};
afterEach(()=>{for(const [key,value] of Object.entries(originals)){if(value===undefined)delete globalThis[key];else globalThis[key]=value}});
function setup(token){const data=new Map([['crm-token',token]]),events=[];globalThis.sessionStorage={getItem:key=>data.get(key)||null,setItem:(key,value)=>data.set(key,value),removeItem:key=>data.delete(key)};globalThis.window={dispatchEvent:event=>events.push(event.type)};return {data,events}}
const deferred=()=>{let resolve;const promise=new Promise(yes=>resolve=yes);return {promise,resolve}};

test('ordinary reads do not invalidate reports and API signals reach fetch without changing auth headers',async()=>{
 setup('read-token');const before=apiCacheScope(),controller=new AbortController();let called;
 globalThis.fetch=async(url,options)=>{called={url,options};return new Response('{}')};
 await api('dashboard/sales?month=2026-12',undefined,{signal:controller.signal});
 assert.equal(apiCacheScope(),before);assert.strictEqual(called.options.signal,controller.signal);
 assert.equal(called.options.headers.Authorization,'Bearer read-token');assert.equal(called.options.method,'GET');
});

test('writes invalidate before dispatch and again after completion, including uncertain failures',async()=>{
 setup('write-token');const pending=deferred();globalThis.fetch=()=>pending.promise;
 const before=apiCacheScope(),writing=api('dashboard/targets',{month:'2026-12',amount:'1'}),during=apiCacheScope();
 assert.notEqual(during,before);pending.resolve(new Response('{"error":"uncertain"}',{status:503}));
 await assert.rejects(writing,error=>error.status===503);assert.notEqual(apiCacheScope(),during);
});

test('me identity changes invalidate reports while repeated metadata and permission order do not',async()=>{
 setup('identity-token');let user={id:'u',name:'reader',role:'销售',departmentId:'d1',permissions:['business.read','dashboard.read'],generatedAt:'first'};
 globalThis.fetch=async()=>new Response(JSON.stringify(user));
 const before=apiCacheScope();await api('me');const original=apiCacheScope();assert.notEqual(original,before);
 user={...user,permissions:[...user.permissions].reverse(),generatedAt:'second'};await api('me');assert.equal(apiCacheScope(),original);
 for(const patch of [{role:'管理员'},{permissions:['dashboard.read']},{departmentId:'d2'},{canDeclareOverseasTax:true},{pending:true}]){
  const previous=apiCacheScope();user={...user,...patch};await api('me');assert.notEqual(apiCacheScope(),previous);
 }
});

test('token changes, logout cleanup and current-token 401 isolate reports without resurrecting credentials',async()=>{
 const {data,events}=setup('session-a');const a=apiCacheScope();data.set('crm-token','session-b');assert.notEqual(apiCacheScope(),a);
 globalThis.fetch=async()=>new Response('{"error":"expired"}',{status:401});const current=apiCacheScope();
 await assert.rejects(api('state'),error=>error.status===401);assert.notEqual(apiCacheScope(),current);assert.equal(data.has('crm-token'),false);assert.deepEqual(events,['crm-auth-expired']);
 data.set('crm-token','logout-token');globalThis.fetch=async()=>new Response('{}');const before=apiCacheScope();
 const pending=api('logout',{});data.delete('crm-token');await pending;assert.notEqual(apiCacheScope(),before);assert.equal(data.has('crm-token'),false);
});

test('shop grants, revocations and scope revisions invalidate cached reports for an existing login',async()=>{
 setup('shop-reader');
 let user={name:'sale',permissions:['dashboard.read'],shopRestricted:false,orderScopeRevision:0,orderShops:[]};
 globalThis.fetch=async()=>new Response(JSON.stringify(user));
 await api('me');
 for(const change of [{shopRestricted:true},{orderScopeRevision:1},{orderShops:[{id:'2'},{id:'1'}]}]){
  const prior=apiCacheScope();user={...user,...change};await api('me');assert.notEqual(apiCacheScope(),prior);
 }
 const current=apiCacheScope();
 user.orderShops.reverse();await api('me');assert.equal(apiCacheScope(),current);
 user.orderShops=[];await api('me');assert.notEqual(apiCacheScope(),current);
});

test('late old me or old-token 401 cannot invalidate or log out a newer login',async()=>{
 const {data,events}=setup('prior-token'),pending=deferred();globalThis.fetch=()=>pending.promise;
 const old=api('me');data.set('crm-token','new-token');const current=apiCacheScope();
 pending.resolve(new Response(JSON.stringify({name:'prior-account',permissions:[]})));await old;assert.equal(apiCacheScope(),current);
 const unauthorized=deferred();globalThis.fetch=()=>unauthorized.promise;const expired=api('me');data.set('crm-token','newest-token');const newest=apiCacheScope();
 unauthorized.resolve(new Response('{}',{status:401}));await assert.rejects(expired,error=>error.status===401);
 assert.equal(apiCacheScope(),newest);assert.equal(data.get('crm-token'),'newest-token');assert.deepEqual(events,[]);
});

test('AbortError from fetch or response JSON stays an abort and never broadcasts auth expiry',async()=>{
 const {events}=setup('abort-token'),abort=new DOMException('cancelled','AbortError');
 globalThis.fetch=async()=>{throw abort};await assert.rejects(api('dashboard/sales'),error=>error===abort);
 globalThis.fetch=async()=>({ok:true,status:200,json:async()=>{throw abort}});
 await assert.rejects(api('dashboard/sales'),error=>error===abort);assert.deepEqual(events,[]);
});
