import {test} from 'node:test';
import assert from 'node:assert/strict';
import {AUTH_LOGOUT_KEY,createAuthLifecycle,createLogoutNotifier} from '../src/authLifecycle.js';

function eventTarget(){
 const listeners=new Map();
 return {addEventListener(type,listener){listeners.set(type,listener)},removeEventListener(type,listener){if(listeners.get(type)===listener)listeners.delete(type)},send(event){listeners.get('storage')?.(event)},listeners};
}

test('每次真实会话失效撤销旧检查点，新检查点仍可使用',()=>{
 const lifecycle=createAuthLifecycle(),first=lifecycle.capture();
 assert.equal(first(),true);lifecycle.invalidate();assert.equal(first(),false);
 const next=lifecycle.capture();assert.equal(next(),true);lifecycle.invalidate();assert.equal(next(),false);
});

test('跨tab只发布非秘密退出nonce，不分享或删除Bearer',()=>{
 const target=eventTarget(),data=new Map([['crm-token','tab-secret']]);
 const storage={setItem:(key,value)=>data.set(key,value)};
 const notifier=createLogoutNotifier({target,storage,onLogout(){assert.fail('同tab publish不触发storage回调')},nonce:()=> 'logout-notification-1'});
 notifier.publish();assert.equal(data.get(AUTH_LOGOUT_KEY),'logout-notification-1');assert.equal(data.get('crm-token'),'tab-secret');notifier.close();
});

test('其它tab退出使正在恢复的检查点失效；无关storage事件不影响登录',()=>{
 const target=eventTarget(),lifecycle=createAuthLifecycle(),current=lifecycle.capture();let exits=0;
 const notifier=createLogoutNotifier({target,onLogout(){exits++;lifecycle.invalidate()}});
 for(const event of [{key:'crm-token',newValue:'other'},{key:AUTH_LOGOUT_KEY,newValue:null}])target.send(event);
 assert.equal(current(),true);assert.equal(exits,0);
 target.send({key:AUTH_LOGOUT_KEY,newValue:'nonsecret-nonce'});assert.equal(current(),false);assert.equal(exits,1);
 notifier.close();target.send({key:AUTH_LOGOUT_KEY,newValue:'later'});assert.equal(exits,1);
});

test('StrictMode监听器卸载再挂载不会撤销共享初始化，只有实际退出通知才撤销',()=>{
 const target=eventTarget(),lifecycle=createAuthLifecycle(),initial=lifecycle.capture();
 const first=createLogoutNotifier({target,onLogout:()=>lifecycle.invalidate()});first.close();
 assert.equal(initial(),true);
 const second=createLogoutNotifier({target,onLogout:()=>lifecycle.invalidate()});assert.equal(initial(),true);
 target.send({key:AUTH_LOGOUT_KEY,newValue:'logout'});assert.equal(initial(),false);second.close();
});

test('localStorage不可写时退出不抛异常，并仍能清理监听器',()=>{
 const target=eventTarget(),notifier=createLogoutNotifier({target,storage:{setItem(){throw Error('disabled')}},onLogout(){}});
 assert.doesNotThrow(()=>notifier.publish());notifier.close();assert.equal(target.listeners.size,0);
});
