import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createAuthInitializer,feishuLoginUrl,loadAuthentication} from '../src/authInitialization.js';
import {createAuthLifecycle} from '../src/authLifecycle.js';
const storageWith=token=>{const data=new Map(token?[['crm-token',token]]:[]);return {getItem:key=>data.get(key)||null,setItem:(key,value)=>data.set(key,value),removeItem:key=>data.delete(key)}};
const config={enabled:true,redirectUri:'http://127.0.0.1:8088/api/auth/feishu/callback'};

test('首次回调仅兑换一次票据，取得新令牌后才读取当前用户',async()=>{
 const storage=storageWith('expired-token'),calls=[],replaced=[];
 let finishExchange;const exchanged=new Promise(resolve=>finishExchange=resolve);
 const api=async(path,body)=>{
  calls.push(path);
  if(path==='auth/feishu/exchange'){assert.equal(storage.getItem('crm-token'),null);assert.deepEqual(body,{ticket:'one-use'});await exchanged;return {token:'fresh-token'}}
  if(path==='status')return {loginRequired:true};
  if(path==='auth/feishu/config')return config;
  if(path==='me'){assert.equal(storage.getItem('crm-token'),'fresh-token');return {name:'member'}}
  assert.fail(path);
 };
 const initialize=createAuthInitializer({api,storage,location:{href:'http://127.0.0.1:8088/?sso_ticket=one-use&keep=1#orders'},history:{replaceState:(_state,_title,url)=>replaced.push(url)}});
 const first=initialize(),second=initialize();assert.strictEqual(first,second);assert.deepEqual(calls,['auth/feishu/exchange']);
 finishExchange();const result=await first;assert.equal(result.user.name,'member');assert.equal(result.error,'');assert.equal(calls.filter(path=>path==='auth/feishu/exchange').length,1);assert.deepEqual(replaced,['/?keep=1#orders']);
});
test('旧令牌过期时正常展示登录入口，不把首次打开当作登录失败',async()=>{
 const storage=storageWith('expired');
 const api=async path=>{if(path==='status')return {loginRequired:true};if(path==='auth/feishu/config')return config;const error=Error('请先登录');error.status=401;throw error};
 const result=await loadAuthentication({api,storage});assert.equal(result.user,null);assert.equal(result.feishu.enabled,true);
});
test('无效SSO票据不能回退到上一个账号的令牌',async()=>{
 const storage=storageWith('old-account-token');let meCalls=0;
 const api=async path=>{if(path==='auth/feishu/exchange')throw Error('登录票据已失效');if(path==='status')return {loginRequired:true};if(path==='auth/feishu/config')return config;if(path==='me'){meCalls++;return {name:'old-account'}}};
 const result=await createAuthInitializer({api,storage,location:{href:'http://127.0.0.1:8088/?sso_ticket=bad'},history:{replaceState(){}}})();
 assert.equal(result.user,null);assert.equal(result.error,'登录票据已失效');assert.equal(storage.getItem('crm-token'),null);assert.equal(meCalls,0);
});
test('非认证错误不会被当成正常退出登录吞掉',async()=>{
 const api=async path=>{if(path==='status')return {loginRequired:true};if(path==='auth/feishu/config')return config;const error=Error('数据库操作失败');error.status=500;throw error};
 await assert.rejects(loadAuthentication({api,storage:storageWith('token')}),/数据库操作失败/);
});
test('从localhost或内网地址发起登录时先到回调域名建立会话Cookie',()=>{
 assert.equal(feishuLoginUrl(config.redirectUri,'http://localhost:8088'),'http://127.0.0.1:8088/api/auth/feishu/start');
 assert.equal(feishuLoginUrl('https://crm.example:9002/api/auth/feishu/callback','http://192.168.1.2:8088'),'https://crm.example:9002/api/auth/feishu/start');
});

test('关闭后重开无tab令牌时只恢复一次，先保存新令牌再读取当前用户',async()=>{
 const storage=storageWith(),calls=[];
 const api=async(path,body,options)=>{
  calls.push(path);
  if(path==='status')return {loginRequired:true};if(path==='auth/feishu/config')return config;
  if(path==='auth/session/restore'){
   assert.deepEqual(body,{});assert.equal(options.suppressAuthExpired,true);
   return {token:'restored',user:{name:'unused-response-user'},expiresAt:'2026-12-31T00:00:00Z'};
  }
  if(path==='me'){assert.equal(storage.getItem('crm-token'),'restored');assert.equal(options.suppressAuthExpired,true);return {name:'verified-user'}}
  assert.fail(path);
 };
 const result=await loadAuthentication({api,storage});
 assert.equal(result.user.name,'verified-user');assert.deepEqual(calls,['status','auth/feishu/config','auth/session/restore','me']);
});

test('仍有效的tab令牌不调用恢复接口，匿名测试模式也不尝试恢复',async()=>{
 for(const [token,loginRequired] of [['valid',true],[null,false]]){
  const storage=storageWith(token),calls=[];
  const api=async path=>{calls.push(path);if(path==='status')return {loginRequired};if(path==='auth/feishu/config')return config;if(path==='me')return {name:'member'};assert.fail(path)};
  assert.equal((await loadAuthentication({api,storage})).user.name,'member');
  assert.equal(calls.includes('auth/session/restore'),false);
 }
});

test('过期tab令牌只在明确401后恢复，不把恢复流程自己的401广播为退出',async()=>{
 const storage=storageWith('expired');let me=0,restores=0;
 const api=async(path,_body,options)=>{
  if(path==='status')return {loginRequired:true};if(path==='auth/feishu/config')return config;
  if(path==='me'){
   me++;assert.equal(options.suppressAuthExpired,true);
   if(me===1){const error=Error('过期');error.status=401;throw error}
   assert.equal(storage.getItem('crm-token'),'restored');return {name:'member'};
  }
  if(path==='auth/session/restore'){restores++;assert.equal(storage.getItem('crm-token'),null);return {token:'restored'}}
  assert.fail(path);
 };
 assert.equal((await loadAuthentication({api,storage})).user.name,'member');assert.equal(me,2);assert.equal(restores,1);
});

test('缺失或失效的记住登录cookie返回401时正常展示登录入口',async()=>{
 const storage=storageWith();let restores=0,me=0;
 const api=async path=>{if(path==='status')return {loginRequired:true};if(path==='auth/feishu/config')return config;if(path==='me')me++;if(path==='auth/session/restore')restores++;const error=Error('请先登录');error.status=401;throw error};
 const result=await loadAuthentication({api,storage});assert.equal(result.user,null);assert.equal(result.feishu.enabled,true);assert.equal(restores,1);assert.equal(me,0);assert.equal(storage.getItem('crm-token'),null);
});

test('恢复接口403、5xx和网络异常都保留错误而非当成无cookie',async()=>{
 for(const status of [403,500,502,undefined]){
  const storage=storageWith();const failure=Error('恢复失败 '+status);if(status)failure.status=status;
  const api=async path=>{if(path==='status')return {loginRequired:true};if(path==='auth/feishu/config')return config;if(path==='auth/session/restore')throw failure;assert.fail(path)};
  await assert.rejects(loadAuthentication({api,storage}),error=>error===failure);
  const result=await createAuthInitializer({api,storage,location:{href:'http://127.0.0.1:8088/'},history:{replaceState(){}}})();
  assert.equal(result.user,null);assert.equal(result.error,'恢复失败 '+status);assert.equal(result.feishu.enabled,true);assert.equal(storage.getItem('crm-token'),null);
 }
});

test('无效票据和SSO错误禁止恢复旧cookie账号，包括无需登录的测试模式',async()=>{
 for(const loginRequired of [true,false])for(const query of ['sso_ticket=expired','sso_error=SSO%E5%A4%B1%E8%B4%A5']){
  const storage=storageWith('old-account'),calls=[];
  const api=async path=>{calls.push(path);if(path==='status')return {loginRequired};if(path==='auth/feishu/config')return config;if(path==='auth/feishu/exchange'){const error=Error('票据失效');error.status=401;throw error}assert.fail(path)};
  const result=await createAuthInitializer({api,storage,location:{href:'http://127.0.0.1:8088/?'+query},history:{replaceState(){}}})();
  assert.equal(result.user,null);assert.ok(result.error);assert.equal(storage.getItem('crm-token'),null);assert.equal(calls.includes('auth/session/restore'),false);assert.equal(calls.includes('me'),false);
 }
});

test('同一初始化Promise只发送一次恢复请求并保留待授权身份',async()=>{
 const storage=storageWith();let finish,restores=0;
 const response=new Promise(resolve=>finish=resolve);
 const api=async path=>{if(path==='status')return {loginRequired:true};if(path==='auth/feishu/config')return config;if(path==='auth/session/restore'){restores++;return response}if(path==='me')return {name:'new-member',pending:true};assert.fail(path)};
 const initialize=createAuthInitializer({api,storage,location:{href:'http://127.0.0.1:8088/#orders'},history:{replaceState(){}}});
 const first=initialize(),second=initialize();assert.strictEqual(first,second);
 finish({token:'pending-token'});const result=await first;assert.equal(restores,1);assert.equal(result.user.pending,true);assert.equal(storage.getItem('crm-token'),'pending-token');
});

test('退出或跨tab注销使迟到恢复结果失效，令牌与me请求均不得写回',async()=>{
 const storage=storageWith(),lifecycle=createAuthLifecycle();let finish,restoring,me=0;
 const started=new Promise(resolve=>restoring=resolve),response=new Promise(resolve=>finish=resolve);
 const api=async path=>{if(path==='status')return {loginRequired:true};if(path==='auth/feishu/config')return config;if(path==='auth/session/restore'){restoring();return response}if(path==='me')me++;assert.fail(path)};
 const result=loadAuthentication({api,storage,isCurrent:lifecycle.capture()});await started;lifecycle.invalidate();
 finish({token:'too-late'});assert.equal((await result).user,null);assert.equal(storage.getItem('crm-token'),null);assert.equal(me,0);
});

test('退出或401失效后迟到的单次票据兑换不能重新写入令牌',async()=>{
 const storage=storageWith('old'),lifecycle=createAuthLifecycle();let finish,me=0;
 const response=new Promise(resolve=>finish=resolve);
 const api=async path=>{if(path==='auth/feishu/exchange')return response;if(path==='status')return {loginRequired:true};if(path==='auth/feishu/config')return config;if(path==='me')me++;assert.fail(path)};
 const initialize=createAuthInitializer({api,storage,lifecycle,location:{href:'http://127.0.0.1:8088/?sso_ticket=one-use'},history:{replaceState(){}}});
 const result=initialize();lifecycle.invalidate();finish({token:'too-late'});
 assert.equal((await result).user,null);assert.equal(storage.getItem('crm-token'),null);assert.equal(me,0);assert.strictEqual(initialize(),result);
});

test('迟到的旧me 401不会覆盖已存在的新令牌或触发另一轮cookie恢复',async()=>{
 const storage=storageWith('old');let finish,me=0;
 const response=new Promise((_resolve,reject)=>finish=reject);
 const api=async path=>{if(path==='status')return {loginRequired:true};if(path==='auth/feishu/config')return config;if(path==='me'){me++;if(me===1)return response;assert.equal(storage.getItem('crm-token'),'new');return {name:'new-account'}}assert.fail(path)};
 const result=loadAuthentication({api,storage});storage.setItem('crm-token','new');const error=Error('old session expired');error.status=401;finish(error);
 assert.equal((await result).user.name,'new-account');assert.equal(storage.getItem('crm-token'),'new');assert.equal(me,2);
});

test('恢复只尝试一次，恢复后的me仍401时不循环、不保留无效令牌',async()=>{
 const storage=storageWith();let restores=0;
 const api=async path=>{if(path==='status')return {loginRequired:true};if(path==='auth/feishu/config')return config;if(path==='auth/session/restore'){restores++;return {token:'unusable'}}if(path==='me'){const error=Error('disabled');error.status=401;throw error}assert.fail(path)};
 assert.equal((await loadAuthentication({api,storage})).user,null);assert.equal(restores,1);assert.equal(storage.getItem('crm-token'),null);
});

test('退出发生在me或公开配置返回前时，初始化不返回旧身份',async()=>{
 for(const deferred of ['me','auth/feishu/config']){
  const storage=storageWith('old'),lifecycle=createAuthLifecycle();let finish,started;
  const called=new Promise(resolve=>started=resolve),response=new Promise(resolve=>finish=resolve);
  const api=async path=>{if(path===deferred){started();return response}if(path==='status')return {loginRequired:true};if(path==='auth/feishu/config')return config;if(path==='me')return {name:'old-user'};assert.fail(path)};
  const result=loadAuthentication({api,storage,isCurrent:lifecycle.capture()});await called;lifecycle.invalidate();storage.removeItem('crm-token');
  finish(deferred==='me'?{name:'old-user'}:config);
  assert.equal((await result).user,null);assert.equal(storage.getItem('crm-token'),null);
 }
});

test('无令牌的无效恢复响应不能写入undefined或空凭据',async()=>{
 for(const token of [undefined,null,'', '   ',10]){
  const storage=storageWith();
  const api=async path=>{if(path==='status')return {loginRequired:true};if(path==='auth/feishu/config')return config;if(path==='auth/session/restore')return {token};assert.fail(path)};
  await assert.rejects(loadAuthentication({api,storage}),/登录恢复响应无效/);assert.equal(storage.getItem('crm-token'),null);
 }
});
