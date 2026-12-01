import React,{useEffect,useRef,useState} from 'react';
import {api} from './authApi';
import {createAuthInitializer,feishuLoginUrl,loadAuthentication} from './authInitialization';
import {createAuthLifecycle,createLogoutNotifier} from './authLifecycle';
export default function AuthBoundary({children}){
 const[user,setUser]=useState(null),[feishu,setFeishu]=useState(null),[error,setError]=useState(''),[checking,setChecking]=useState(true),[starting,setStarting]=useState(false);
 const[loggingOut,setLoggingOut]=useState(false),[logoutFailed,setLogoutFailed]=useState(false);
 const initializer=useRef(null),lifecycle=useRef(null),logoutNotifier=useRef(null),logoutToken=useRef(null);
 if(!lifecycle.current)lifecycle.current=createAuthLifecycle();
 if(!initializer.current)initializer.current=createAuthInitializer({api,storage:sessionStorage,location:window.location,history:window.history,lifecycle:lifecycle.current});
 async function load(){
  lifecycle.current.invalidate();const isCurrent=lifecycle.current.capture();setChecking(true);setError('');
  try{const result=await loadAuthentication({api,storage:sessionStorage,isCurrent});if(isCurrent()){setFeishu(result.feishu);setUser(result.user)}}
  catch(e){if(isCurrent())setError(e.message)}finally{if(isCurrent())setChecking(false)}
 }
 useEffect(()=>{
  let active=true;
  const isCurrent=lifecycle.current.capture();
  const signedOut=message=>{lifecycle.current.invalidate();sessionStorage.removeItem('crm-token');setUser(null);setChecking(false);setStarting(false);setLoggingOut(false);setLogoutFailed(false);setError(message)};
  const expired=()=>signedOut('登录已过期，请重新使用飞书登录');
  const notifier=createLogoutNotifier({target:window,onLogout:()=>signedOut('已在其他标签页退出登录')});
  logoutNotifier.current=notifier;
  const restored=()=>setStarting(false);
  window.addEventListener('crm-auth-expired',expired);window.addEventListener('pageshow',restored);
  initializer.current().then(result=>{if(active){setFeishu(result.feishu);if(isCurrent()){setUser(result.user);setError(result.error);setChecking(false)}}});
  return()=>{active=false;notifier.close();if(logoutNotifier.current===notifier)logoutNotifier.current=null;window.removeEventListener('crm-auth-expired',expired);window.removeEventListener('pageshow',restored)};
 },[]);
 function startLogin(){
  if(starting||loggingOut||!feishu?.enabled)return;
  setStarting(true);setError('');
  location.href=feishuLoginUrl(feishu.redirectUri,location.origin);
 }
 async function logout(){
  if(loggingOut)return;
  lifecycle.current.invalidate();const isCurrent=lifecycle.current.capture();
  logoutToken.current??=sessionStorage.getItem('crm-token');
  const originalToken=logoutToken.current;
  const request=api('logout',{}, {suppressAuthExpired:true,logoutToken:originalToken});
  sessionStorage.removeItem('crm-token');setUser(null);setChecking(false);setError('');setLoggingOut(true);setLogoutFailed(false);
  logoutNotifier.current?.publish();
  try{await request;if(logoutToken.current===originalToken)logoutToken.current=null}
  catch(e){if(isCurrent()){setError('服务器尚未确认退出，请重试：'+e.message);setLogoutFailed(true)}}
  finally{if(isCurrent())setLoggingOut(false)}
 }
 if(checking)return <div className="login-screen">正在检查登录状态…</div>;
 if(user&&!user.pending)return children(user,logout);
 if(user?.pending)return <main className="login-screen"><section className="auth-card"><div className="auth-brand">亿觅 CRM</div><h1>等待管理员授权</h1><p>{user.displayName}，你已通过飞书验证。请联系管理员在用户管理中为你分配角色。</p>{error&&<p role="alert" className="auth-error">{error}</p>}<button className="primary" onClick={load}>刷新授权状态</button><button className="secondary" onClick={logout}>退出登录</button></section></main>;
 return <main className="login-screen"><section className="auth-card"><div className="auth-brand">亿觅 CRM</div><h1>登录工作台</h1><p>使用企业飞书账号登录。</p>{error&&<p className="auth-error" role="alert">{error}</p>}{logoutFailed&&<button type="button" className="secondary" disabled={loggingOut} onClick={logout}>重试退出登录</button>}<button type="button" className="primary feishu-login" disabled={!feishu?.enabled||starting||loggingOut} onClick={startLogin}>{loggingOut?'正在退出登录…':starting?'正在前往飞书…':'飞书登录'}</button>{!feishu?.enabled&&<p className="form-hint">飞书登录尚未配置，请联系管理员。</p>}</section></main>;
}
