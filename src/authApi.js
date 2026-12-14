// Report caches use only in-memory identity/version scopes; tokens never enter URLs.
let readVersion=0,lastMeIdentity=null,lastMeToken=null;
export function apiCacheScope(){
 const token=typeof sessionStorage==='undefined'?'':sessionStorage.getItem('crm-token')||'';
 return JSON.stringify([token,readVersion]);
}
function rememberIdentity(user,token){
 if((sessionStorage.getItem('crm-token')||'')!==token)return;
 const identity=JSON.stringify([user?.id??'',user?.name??'',user?.role??'',user?.pending===true,
  user?.departmentId??'',user?.canDeclareOverseasTax===true,[...new Set(user?.permissions||[])].sort()]);
 if(token!==lastMeToken||identity!==lastMeIdentity){readVersion++;lastMeToken=token;lastMeIdentity=identity}
}

// Prefix only this application's root-relative API paths for subpath hosting.
export function appApiUrl(url,baseUrl=import.meta.env?.BASE_URL??'/'){
 if(typeof url!=='string'||!/^\/api(?:[/?#]|$)/.test(url))return url;
 if(typeof baseUrl!=='string'||!baseUrl.startsWith('/')||baseUrl.startsWith('//'))return url;
 return baseUrl.replace(/\/+$/,'')+url;
}

// A delayed response from an older request must not invalidate a newer login.
export async function authorizedFetch(url,options={},authOptions={}){
 // A failed logout can retry its original identity after local credentials were cleared.
 const token=url==='/api/logout'&&typeof authOptions.logoutToken==='string'&&authOptions.logoutToken
  ?authOptions.logoutToken:sessionStorage.getItem('crm-token');
 const response=await fetch(appApiUrl(url),{...options,headers:{...options.headers,...(token?{Authorization:'Bearer '+token}:{})}});
 if(response.status===401&&token&&sessionStorage.getItem('crm-token')===token){
  sessionStorage.removeItem('crm-token');
  if(!authOptions.suppressAuthExpired)window.dispatchEvent(new Event('crm-auth-expired'));
 }
 return response;
}

async function jsonResponse(response){
 let result;
 try{result=await response.json()}catch(problem){
  if(problem?.name==='AbortError')throw problem;
  const error=Error(response.ok?'服务器返回了无效数据，请稍后重试':`请求失败（HTTP ${response.status}）`);error.status=response.status;throw error;
 }
 if(!response.ok){const error=Error(result?.error||'请求失败');error.status=response.status;throw error}
 return result;
}

export async function api(path,body,authOptions={}){
 const sessionIntent=path==='auth/session/restore'||path==='logout',writing=Boolean(body);
 const meToken=path==='me'?(sessionStorage.getItem('crm-token')||''):null;
 // Reads started before or during a write cannot become a post-write cache hit.
 if(writing)readVersion++;
 try{
  const result=await jsonResponse(await authorizedFetch('/api/'+path,{method:body?'POST':'GET',headers:{'Content-Type':'application/json',...(sessionIntent?{'X-CRM-Session':'1'}:{})},body:body?JSON.stringify(body):undefined,signal:authOptions.signal},authOptions));
  if(path==='me')rememberIdentity(result,meToken);
  return result;
 }finally{if(writing)readVersion++}
}

export async function uploadImage(file){
 const result=await jsonResponse(await authorizedFetch('/api/assets',{method:'POST',headers:{'Content-Type':'application/octet-stream'},body:file}));
 return {name:file.name,url:result.url};
}

export async function uploadCustomerFile(file){
 return jsonResponse(await authorizedFetch('/api/customers/import/parse?filename='+encodeURIComponent(file.name),{
  method:'POST',headers:{'Content-Type':'application/octet-stream'},body:file
 }));
}
