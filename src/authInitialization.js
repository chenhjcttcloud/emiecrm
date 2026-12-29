import {appApiUrl,clearPersonView} from './authApi.js';

export function feishuLoginUrl(redirectUri, currentOrigin){
 const origin=new URL(redirectUri,currentOrigin).origin;
 return new URL(appApiUrl('/api/auth/feishu/start'),origin).href;
}

export async function loadAuthentication({api,storage,isCurrent=()=>true,skipUserLookup=false}){
 const status=api('status');
 const config=api('auth/feishu/config');
 const currentUser=async()=>{
  if(!isCurrent())return null;
  const token=storage.getItem('crm-token');
  try{const user=await api('me',undefined,{suppressAuthExpired:true});return isCurrent()?user:null}catch(error){
   if(error.status!==401)throw error;
   if(token&&storage.getItem('crm-token')===token)storage.removeItem('crm-token');
   return null;
  }
 };
 const userRequest=(async()=>{
  if(skipUserLookup||!isCurrent())return null;
  const originalToken=storage.getItem('crm-token'),hadToken=Boolean(originalToken);
  if(hadToken){
   const user=await currentUser();if(user||!isCurrent())return user;
   if(storage.getItem('crm-token')&&storage.getItem('crm-token')!==originalToken)return currentUser();
  }
  const info=await status;
  if(!isCurrent())return null;
  clearPersonView(storage);
  if(!info.loginRequired)return hadToken?null:currentUser();
  let restored;
  try{restored=await api('auth/session/restore',{}, {suppressAuthExpired:true})}
  catch(error){if(error.status!==401)throw error;return null}
  if(!isCurrent())return null;
  if(typeof restored?.token!=='string'||!restored.token.trim())throw Error('登录恢复响应无效，请重试');
  storage.setItem('crm-token',restored.token);
  return currentUser();
 })();
 const results=await Promise.allSettled([status,config,userRequest]);
 const failed=results.find(result=>result.status==='rejected');
 if(failed){
  if(failed.reason&&typeof failed.reason==='object'&&results[1].status==='fulfilled')failed.reason.authConfig=results[1].value;
  throw failed.reason;
 }
 const[,feishu,user]=results.map(result=>result.value);
 return {user:isCurrent()?user:null,feishu};
}

// The same mounted boundary can run its effect again; exchange a single-use ticket only once.
export function createAuthInitializer({api,storage,location,history,lifecycle}){
 let initialization;
 return ()=>initialization??= (async()=>{
  const isCurrent=lifecycle?.capture()??(()=>true);
  const url=new URL(location.href),ticket=url.searchParams.get('sso_ticket');
  const ssoError=url.searchParams.get('sso_error')||'';
  let error=ssoError;
  url.searchParams.delete('sso_ticket');url.searchParams.delete('sso_error');
  history.replaceState(null,'',url.pathname+url.search+url.hash);
  let exchangeFailed=Boolean(ssoError);
  if(ticket||ssoError)clearPersonView(storage);
  if(ssoError)storage.removeItem('crm-token');
  if(ticket){
   storage.removeItem('crm-token');
   try{
    const result=await api('auth/feishu/exchange',{ticket}, {suppressAuthExpired:true});
    if(isCurrent()){
     if(typeof result?.token!=='string'||!result.token.trim())throw Error('登录兑换响应无效，请重新登录');
     storage.setItem('crm-token',result.token);
    }
   }catch(e){error=e.message;exchangeFailed=true}
  }
  try{return {...await loadAuthentication({api,storage,isCurrent,skipUserLookup:exchangeFailed}),error}}
  catch(e){return {user:null,feishu:e.authConfig??null,error:error||e.message}}
 })();
}
