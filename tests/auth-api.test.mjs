import {test,afterEach} from 'node:test';
import assert from 'node:assert/strict';
import {api,authorizedFetch} from '../src/authApi.js';
const original={fetch:globalThis.fetch,window:globalThis.window,sessionStorage:globalThis.sessionStorage};
afterEach(()=>{for(const [key,value] of Object.entries(original)){if(value===undefined)delete globalThis[key];else globalThis[key]=value}});
function setup(token){const storage=new Map(token?[['crm-token',token]]:[]),events=[];globalThis.sessionStorage={getItem:key=>storage.get(key)||null,setItem:(key,value)=>storage.set(key,value),removeItem:key=>storage.delete(key)};globalThis.window={dispatchEvent:event=>events.push(event.type)};return {storage,events}}
test('迟到的旧请求401不会清除新登录令牌',async()=>{
 const{storage,events}=setup('old-token');let respond;
 globalThis.fetch=async(_url,options)=>{assert.equal(options.headers.Authorization,'Bearer old-token');return new Promise(resolve=>respond=resolve)};
 const request=api('state');storage.set('crm-token','fresh-token');respond(new Response(JSON.stringify({error:'请先登录'}),{status:401}));
 await assert.rejects(request,error=>error.status===401);assert.equal(storage.get('crm-token'),'fresh-token');assert.deepEqual(events,[]);
});
test('当前令牌的401只触发一次失效通知，即使多个请求并行失败',async()=>{
 const{storage,events}=setup('expired');const responses=[];
 globalThis.fetch=()=>new Promise(resolve=>responses.push(resolve));
 const pending=[api('me'),api('state')];for(const resolve of responses)resolve(new Response(JSON.stringify({error:'请先登录'}),{status:401}));
 await Promise.allSettled(pending);assert.equal(storage.has('crm-token'),false);assert.deepEqual(events,['crm-auth-expired']);
});
test('非JSON错误响应也按HTTP状态处理认证失败',async()=>{
 const{events}=setup('expired');globalThis.fetch=async()=>new Response('<html>Unauthorized</html>',{status:401});
 await assert.rejects(api('me'),error=>error.status===401&&error.message.includes('HTTP 401'));assert.deepEqual(events,['crm-auth-expired']);
});
test('图片等非JSON请求也不会被旧401注销新会话',async()=>{
 const{storage,events}=setup('old');let respond;globalThis.fetch=()=>new Promise(resolve=>respond=resolve);
 const request=authorizedFetch('/api/assets/image');storage.set('crm-token','new');respond(new Response('',{status:401}));await request;
 assert.equal(storage.get('crm-token'),'new');assert.deepEqual(events,[]);
});

test('恢复和退出使用显式会话意图请求头且普通业务请求不携带',async()=>{
 setup('current');const calls=[];
 globalThis.fetch=async(url,options)=>{calls.push({url,options});return new Response('{}',{status:200})};
 await api('auth/session/restore',{});
 await api('logout',{});
 await api('state',{data:{}});
 for(const call of calls.slice(0,2)){
  assert.equal(call.options.method,'POST');
  assert.equal(call.options.headers['X-CRM-Session'],'1');
  assert.equal(call.options.headers['Content-Type'],'application/json');
  assert.equal(call.options.body,'{}');
 }
 assert.equal(calls[2].options.headers['X-CRM-Session'],undefined);
});

test('初始化可抑制当前401的退出广播，仍清除失效令牌且绝不自动重放',async()=>{
 const{storage,events}=setup('expired');let calls=0;
 globalThis.fetch=async()=>{calls++;return new Response('{"error":"请先登录"}',{status:401})};
 await assert.rejects(api('me',undefined,{suppressAuthExpired:true}),error=>error.status===401);
 assert.equal(storage.has('crm-token'),false);assert.deepEqual(events,[]);assert.equal(calls,1);
 storage.set('crm-token','business-expired');
 await assert.rejects(api('state',{data:{}}),error=>error.status===401);
 assert.deepEqual(events,['crm-auth-expired']);assert.equal(calls,2);
});

test('初始化抑制广播也不会清除迟到401之后的新令牌',async()=>{
 const{storage,events}=setup('old');let respond;
 globalThis.fetch=()=>new Promise(resolve=>respond=resolve);
 const request=api('me',undefined,{suppressAuthExpired:true});
 storage.set('crm-token','fresh');respond(new Response('{}',{status:401}));
 await assert.rejects(request,error=>error.status===401);
 assert.equal(storage.get('crm-token'),'fresh');assert.deepEqual(events,[]);
});

test('退出失败后可用内存保留的原Bearer重试而不恢复tab存储',async()=>{
 const{storage,events}=setup('original-logout-token'),calls=[];
 const originalToken=storage.get('crm-token');
 globalThis.fetch=async(url,options)=>{calls.push({url,options});return new Response(calls.length===1?'{"error":"数据库暂不可用"}':'{}',{status:calls.length===1?503:200})};
 const first=api('logout',{}, {suppressAuthExpired:true,logoutToken:originalToken});
 storage.delete('crm-token');
 await assert.rejects(first,error=>error.status===503);
 await api('logout',{}, {suppressAuthExpired:true,logoutToken:originalToken});
 assert.equal(calls.length,2);
 for(const call of calls){assert.equal(call.url,'/api/logout');assert.equal(call.options.headers.Authorization,'Bearer original-logout-token');assert.equal(call.options.headers['X-CRM-Session'],'1')}
 assert.equal(storage.has('crm-token'),false);assert.deepEqual(events,[]);
});

test('退出专用Bearer覆盖不会作用于恢复或业务路径',async()=>{
 setup('current-business-token');const headers=[];
 globalThis.fetch=async(_url,options)=>{headers.push(options.headers);return new Response('{}',{status:200})};
 for(const path of ['auth/session/restore','state'])await api(path,{}, {logoutToken:'old-logout-token'});
 assert.deepEqual(headers.map(row=>row.Authorization),['Bearer current-business-token','Bearer current-business-token']);
});

test('退出重试的迟到401不清除另一个新登录令牌',async()=>{
 const{storage,events}=setup('new-login-token');
 globalThis.fetch=async(_url,options)=>{assert.equal(options.headers.Authorization,'Bearer old-logout-token');return new Response('{}',{status:401})};
 await assert.rejects(api('logout',{}, {logoutToken:'old-logout-token'}),error=>error.status===401);
 assert.equal(storage.get('crm-token'),'new-login-token');assert.deepEqual(events,[]);
});

test('预览先校验人员，成功才重载，晚到的响应不能恢复旧视角',async()=>{
 const {storage}=setup('developer');
 let reloads=0,finish;
 window.location={reload:()=>reloads++};
 const {previewPerson}=await import('../src/authApi.js');
 const user={name:'海外销售',canSwitchView:true,viewingAs:true};
 globalThis.fetch=async()=>Response.json({...user,name:'another'});
 await assert.rejects(previewPerson(user.name),/未能确认/);
 assert.equal(storage.has('crm-view-as'),false);
 globalThis.fetch=async(url,options)=>{
  assert.equal(url,'/api/me');assert.equal(options.headers.Authorization,'Bearer developer');
  assert.equal(options.headers['X-CRM-View-As'],encodeURIComponent(user.name));
  return new Promise(resolve=>finish=()=>resolve(Response.json(user)));
 };
 const canceled=new AbortController(),first=previewPerson(user.name,canceled.signal);
 canceled.abort();finish();await first;
 assert.equal(reloads,0);
 const second=previewPerson(user.name);
 storage.delete('crm-token');finish();await second;
 assert.equal(storage.has('crm-view-as'),false);assert.equal(reloads,0);
 storage.set('crm-token','developer');
 const third=previewPerson(user.name);finish();await third;
 assert.equal(storage.get('crm-view-as'),user.name);assert.equal(reloads,1);
 assert.equal(storage.get('crm-token'),'developer');
});

test('人员视角限制写入，隔离图片、导出和读取缓存，返回时仍保护旧页面的延迟请求',async()=>{
 const {storage}=setup('developer'),target='中文账号';
 storage.set('crm-view-as',target);
 const view=await import('../src/authApi.js?preview');
 assert.notEqual(view.preferenceAccount({name:target,viewingAs:true}),view.preferenceAccount({name:target}));
 const {apiCacheScope}=await import('../src/authApi.js');
 assert.notEqual(apiCacheScope(),view.apiCacheScope());
 const calls=[];
 globalThis.fetch=async(url,options)=>{calls.push({url,options});return Response.json({})};
 await view.authorizedFetch('/api/assets/image');
 await view.authorizedFetch('/api/orders/export?page=1');
 await view.api('jst/inventory',{warehouseId:1});
 for(const {options} of calls){
  assert.equal(options.headers.Authorization,'Bearer developer');
  assert.equal(options.headers['X-CRM-View-As'],encodeURIComponent(target));
  assert.equal(options.cache,'no-store');
 }
 for(const path of ['state','orders/number-reservations','system/users','jst/settlements','customers/import']){
  await assert.rejects(view.api(path,{}),error=>error.status===403&&/只读/.test(error.message));
 }
 await assert.rejects(view.uploadImage(new Blob()),/只读/);
 assert.equal(calls.length,3);
 await view.api('logout',{});
 assert.equal(calls.at(-1).options.headers['X-CRM-View-As'],undefined);
 window.location={reload(){}};
 view.returnToSelf();
 assert.equal(storage.has('crm-view-as'),false);
 await assert.rejects(view.api('state',{}),/只读/);
 await assert.rejects(view.api('me'),error=>error.status===403);
 assert.equal(storage.get('crm-token'),'developer');
});

test('401清除当前视角，重新登录不能沿用旧视角',async()=>{
 const {storage}=setup('expired');
 storage.set('crm-view-as','someone');
 const view=await import('../src/authApi.js?expired');
 globalThis.fetch=async()=>Response.json({error:'请先登录'},{status:401});
 await assert.rejects(view.api('me'),error=>error.status===401);
 assert.equal(storage.has('crm-view-as'),false);assert.equal(view.inPersonView(),false);
 storage.set('crm-token','new');
 globalThis.fetch=async(_url,options)=>{
  assert.equal(options.headers['X-CRM-View-As'],undefined);
  return Response.json({name:'new-user'});
 };
 await view.api('me');
});

test('仅在人员、角色或部门保存成功后发送无个人信息的名单更新通知',async()=>{
 setup('session');
 const messages=[];
 window.BroadcastChannel=class{
  constructor(name){assert.equal(name,'crm-person-directory')}
  postMessage(value){messages.push(value)}
  close(){}
 };
 globalThis.fetch=async()=>new Response('{}');
 await api('system/users');
 await api('system/other',{name:'普通配置'});
 for(const path of ['system/users','system/roles','system/departments'])await api(path,{name:'模拟人员'});
 globalThis.fetch=async()=>new Response('{"error":"未保存"}',{status:403});
 await assert.rejects(api('system/users',{name:'未保存'}),/未保存/);
 assert.deepEqual(messages,['changed','changed','changed']);
});
