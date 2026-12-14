import {test} from 'node:test';
import assert from 'node:assert/strict';
import {loginAuditAccount} from '../src/auditPasswordLogin.js';
import {createAuthLifecycle} from '../src/authLifecycle.js';

const storageWith=token=>{
 const data=new Map(token?[['crm-token',token]]:[]);
 return {getItem:key=>data.get(key)||null,setItem:(key,value)=>data.set(key,value),removeItem:key=>data.delete(key)};
};

test('审计账号登录先保存令牌，再读取完整当前身份',async()=>{
 const storage=storageWith(),calls=[];
 const api=async(path,body,options)=>{
  calls.push(path);assert.equal(options.suppressAuthExpired,true);
  if(path==='login'){assert.deepEqual(body,{name:'audit-admin',password:'pass word'});return {token:'audit-token',user:{name:'incomplete'}}}
  assert.equal(path,'me');assert.equal(storage.getItem('crm-token'),'audit-token');return {name:'audit-admin',permissions:['system.manage']};
 };
 const user=await loginAuditAccount({api,storage,name:' audit-admin ',password:'pass word'});
 assert.deepEqual(calls,['login','me']);assert.equal(user.name,'audit-admin');assert.deepEqual(user.permissions,['system.manage']);
});

test('账号密码错误保留服务端错误，不写入令牌或读取身份',async()=>{
 const storage=storageWith(),failure=Error('账户或密码不正确');failure.status=401;
 const api=async path=>{assert.equal(path,'login');throw failure};
 await assert.rejects(loginAuditAccount({api,storage,name:'audit',password:'wrong'}),error=>error===failure);
 assert.equal(storage.getItem('crm-token'),null);
});

test('无效登录响应不能保存空令牌',async()=>{
 for(const token of [undefined,null,'','   ',7]){
  const storage=storageWith();
  await assert.rejects(loginAuditAccount({api:async path=>{assert.equal(path,'login');return {token}},storage,name:'audit',password:'p'}),/登录响应无效/);
  assert.equal(storage.getItem('crm-token'),null);
 }
});

test('跨标签页退出后迟到的账号登录不写令牌、不读取身份',async()=>{
 const storage=storageWith(),lifecycle=createAuthLifecycle();let finish;
 const response=new Promise(resolve=>finish=resolve);
 const result=loginAuditAccount({api:async path=>{assert.equal(path,'login');return response},storage,name:'audit',password:'p',isCurrent:lifecycle.capture()});
 lifecycle.invalidate();finish({token:'too-late'});
 assert.equal(await result,null);assert.equal(storage.getItem('crm-token'),null);
});

test('身份读取期间退出时不返回旧身份，并清理本次令牌',async()=>{
 const storage=storageWith(),lifecycle=createAuthLifecycle();let finish,started;
 const called=new Promise(resolve=>started=resolve),response=new Promise(resolve=>finish=resolve);
 const api=async path=>{if(path==='login')return {token:'audit-token'};assert.equal(path,'me');started();return response};
 const result=loginAuditAccount({api,storage,name:'audit',password:'p',isCurrent:lifecycle.capture()});
 await called;lifecycle.invalidate();finish({name:'audit'});
 assert.equal(await result,null);assert.equal(storage.getItem('crm-token'),null);
});

test('身份读取失败只清理本次令牌，不覆盖另一轮登录的新令牌',async()=>{
 for(const newer of [false,true]){
  const storage=storageWith(),failure=Error('身份已失效');failure.status=401;
  const api=async path=>{if(path==='login')return {token:'audit-token'};assert.equal(path,'me');if(newer)storage.setItem('crm-token','new-token');throw failure};
  await assert.rejects(loginAuditAccount({api,storage,name:'audit',password:'p'}),error=>error===failure);
  assert.equal(storage.getItem('crm-token'),newer?'new-token':null);
 }
});
