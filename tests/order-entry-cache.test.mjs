import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createEntryCache,readEditorContext} from '../src/orderEditorApi.js';

function context(revision){
 return {editorContext:true,displayOnly:true,revision,order:null,customers:[],products:[],referenceEtags:{customers:{},products:{}}};
}

test('cached references are reused only when the server confirms their exact version',async()=>{
 const previous={...context(5),referencesEtag:'refs-a',customers:[{id:'c',name:'客户'}],products:[{id:'p'}],
  referenceEtags:{customers:{c:'customer-token'},products:{p:'product-token'}}};
 const api=async(path,body,options)=>{
  assert.equal(path,'orders/editor-context?orderId=order&knownReferences=refs-a');
  assert.equal(Object.hasOwn(options,'referenceContext'),false);
  return {editorContext:true,displayOnly:true,revision:6,order:{id:'order',note:'new note'},orderEtag:'order-new',
   referencesEtag:'refs-a',referencesUnchanged:true};
 };
 const current=await readEditorContext(api,'order',{referenceContext:previous});
 assert.equal(current.order.note,'new note');
 assert.deepEqual(current.customers,previous.customers);
 assert.deepEqual(current.referenceEtags,previous.referenceEtags);
 assert.notEqual(current.customers,previous.customers);
 await assert.rejects(()=>readEditorContext(async()=>({...(await api('orders/editor-context?orderId=order&knownReferences=refs-a',undefined,{})),referencesEtag:'refs-b'}),'order',{referenceContext:previous}),/编辑资料已变化/);
});

test('entry refresh saves bandwidth across unrelated revisions and clears references on scope change',async()=>{
 let scope='one';
 const paths=[];
 const cache=createEntryCache(async path=>{
  paths.push(path);
  if(path.includes('knownReferences'))return {editorContext:true,displayOnly:true,revision:6,order:null,referencesEtag:'refs-a',referencesUnchanged:true};
  return {...context(paths.length===1?5:7),referencesEtag:'refs-a'};
 },()=>scope);
 await cache.read(5);
 assert.equal(cache.peek().referencesEtag,'refs-a');
 await cache.read(6);
 assert.equal(paths[1],'orders/editor-context?knownReferences=refs-a');
 scope='two';
 assert.equal(cache.peek(),null);
 await cache.read(7);
 assert.equal(paths[2],'orders/editor-context');
 cache.clear();
 assert.equal(cache.peek(),null);
});

test('new forms share one pending read and only reuse recent, current projections',async()=>{
 let clock=0,scope='a',reads=0,revision=5;
 const cache=createEntryCache(async path=>{
  assert.equal(path,'orders/editor-context');
  reads++;
  return context(revision);
 },()=>scope,()=>clock);
 const pending=cache.read(5);
 assert.equal(cache.read(5),pending);
 await pending;
 clock+=59999;
 assert.equal(cache.read(5),pending);
 clock++;
 await cache.read(5);
 assert.equal(reads,2);
 revision++;
 assert.equal((await cache.read(6)).revision,6);
 scope='b';
 await cache.read(6);
 assert.equal(reads,4);
 cache.clear();
 await cache.read(6);
 assert.equal(reads,5);
});

test('a failed or outdated read is discarded and retry starts a fresh request',async()=>{
 let attempt=0;
 const cache=createEntryCache(async()=>{
  if(++attempt===1)throw new Error('网络错误');
  return context(attempt);
 },()=>1);
 await assert.rejects(cache.read(3),/网络错误/);
 await assert.rejects(cache.read(3),/资料已变化/);
 assert.equal((await cache.read(3)).revision,3);
});

test('late arrivals after navigation, writes or identity changes cannot replace a newer read',async()=>{
 let scope='a';
 const requests=[];
 const cache=createEntryCache((path,body,{signal})=>new Promise(resolve=>requests.push({resolve,signal})),()=>scope);
 const first=cache.read(1);
 scope='b';
 const second=cache.read(1);
 assert(requests[0].signal.aborted);
 requests[0].resolve(context(1));
 await assert.rejects(first,/资料已变化/);
 assert.equal(cache.read(1),second);
 scope='after-write';
 requests[1].resolve(context(1));
 await assert.rejects(second,/资料已变化/);
 const third=cache.read(1);
 cache.clear();
 requests[2].resolve(context(1));
 await assert.rejects(third,/资料已变化/);
});
