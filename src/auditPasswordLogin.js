// The audit build uses the existing server-controlled password endpoint.
// Keep late responses from restoring credentials after a logout notification.
export async function loginAuditAccount({api,storage,name,password,isCurrent=()=>true}){
 const result=await api('login',{name:name.trim(),password},{suppressAuthExpired:true});
 if(!isCurrent())return null;
 if(typeof result?.token!=='string'||!result.token.trim())throw Error('登录响应无效，请重试');
 const token=result.token;
 storage.setItem('crm-token',token);
 try{
  const user=await api('me',undefined,{suppressAuthExpired:true});
  if(isCurrent())return user;
  if(storage.getItem('crm-token')===token)storage.removeItem('crm-token');
  return null;
 }catch(error){
  if(storage.getItem('crm-token')===token)storage.removeItem('crm-token');
  throw error;
 }
}
