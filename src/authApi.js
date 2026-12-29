// Report caches use only in-memory identity/version scopes; tokens never enter URLs.
let readVersion=0,lastMeIdentity=null,lastMeToken=null;
const viewKey='crm-view-as';
// Only queries with a body may use POST during a preview. The API enforces this independently.
const viewQueries=new Set(['/api/jst/inventory','/api/jst/settlements/candidates','/api/jst/settlements/preview',
 '/api/customers/import/parse','/api/customers/import/preview']);
// The current document keeps its own identity until navigation completes. A late
// request from a preview must never run as the developer while returning home.
let viewAs=typeof sessionStorage==='undefined'?'':sessionStorage.getItem(viewKey)||'';
export function clearPersonView(storage=sessionStorage){
 viewAs='';
 storage.removeItem(viewKey);
}
export function inPersonView(){return Boolean(viewAs)}
export function returnToSelf(){
 sessionStorage.removeItem(viewKey);
 window.location.reload();
}
export async function previewPerson(name,signal){
 const token=sessionStorage.getItem('crm-token');
 if(!token||!name)throw Error('请先登录并选择人员');
 const user=await api('me',undefined,{viewAs:name,signal});
 if(signal?.aborted||token!==sessionStorage.getItem('crm-token'))return;
 if(!user.viewingAs||!user.canSwitchView||user.name!==name)throw Error('未能确认人员视角，请刷新后重试');
 sessionStorage.setItem(viewKey,name);
 window.location.reload();
}
export function preferenceAccount(user){
 return user.viewingAs?'view:'+user.name:user.name;
}

export function apiCacheScope(){
 const token=typeof sessionStorage==='undefined'?'':sessionStorage.getItem('crm-token')||'';
 return JSON.stringify([token,viewAs,readVersion]);
}
export function apiIdentity(user){
 const shopIds=Array.isArray(user?.orderShops)?user.orderShops.map(shop=>String(shop.id)).sort():[];
 return JSON.stringify([user?.id??'',user?.name??'',user?.role??'',user?.pending===true,
  user?.departmentId??'',user?.canDeclareOverseasTax===true,user?.canViewOverseasTax===true,
  [...new Set(user?.permissions||[])].sort(),user?.orderScopeEnabled===true,user?.shopRestricted===true,
  user?.orderScopeRevision??0,user?.orderAssignmentKey??null,shopIds,user?.canSwitchView===true,user?.viewingAs===true]);
}
// Global revisions refresh cached reports and dropdowns. Only an effective access
// change should discard an open form. Older servers lack the assignment key, so
// keep their conservative revision check for restricted users.
export function workspaceIdentity(user){
 if(!user.shopRestricted)
  return apiIdentity({...user,orderScopeRevision:0,orderAssignmentKey:null,orderShops:[],orderScopeEnabled:false});
 return typeof user.orderAssignmentKey==='string'&&user.orderAssignmentKey
  ?apiIdentity({...user,orderScopeRevision:0})
  :apiIdentity(user);
}
function rememberIdentity(user,token){
 if((sessionStorage.getItem('crm-token')||'')!==token)return;
 const identity=apiIdentity(user);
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
 const target=url==='/api/me'&&authOptions.viewAs?authOptions.viewAs:viewAs;
 const preview=target&&token&&!url.startsWith('/api/auth/')&&!['/api/status','/api/logout','/api/login'].includes(url);
 if(preview&&options.method&&options.method!=='GET'&&options.method!=='HEAD'&&
   !(options.method==='POST'&&viewQueries.has(url.split('?')[0]))){
  const error=Error('人员视角为只读，请返回本人后操作');error.status=403;throw error;
 }
 const response=await fetch(appApiUrl(url),{...options,...(preview?{cache:'no-store'}:{}),headers:{...options.headers,
  ...(token?{Authorization:'Bearer '+token}:{}),...(preview?{'X-CRM-View-As':encodeURIComponent(target)}:{})}});
 if(response.status===401&&token&&sessionStorage.getItem('crm-token')===token){
  sessionStorage.removeItem('crm-token');
  clearPersonView();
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

// Only send an invalidation signal. Each tab must load its own authorized directory.
export function personDirectoryChannel(){
 try{return new window.BroadcastChannel('crm-person-directory')}
 catch{return null} // Restricted browsers still refresh on focus and on the timer.
}

export async function api(path,body,authOptions={}){
 const sessionIntent=path==='auth/session/restore'||path==='logout',writing=Boolean(body);
 const meToken=path==='me'?(sessionStorage.getItem('crm-token')||''):null;
 // Reads started before or during a write cannot become a post-write cache hit.
 if(writing)readVersion++;
 try{
  const result=await jsonResponse(await authorizedFetch('/api/'+path,{method:body?'POST':'GET',headers:{'Content-Type':'application/json',...(sessionIntent?{'X-CRM-Session':'1'}:{})},body:body?JSON.stringify(body):undefined,signal:authOptions.signal},authOptions));
  if(writing&&['system/users','system/roles','system/departments'].includes(path)){
   const channel=personDirectoryChannel();
   channel?.postMessage('changed');
   channel?.close();
  }
  if(path==='me'&&!authOptions.viewAs){
   if(viewAs&&(!result.viewingAs||!result.canSwitchView||result.name!==viewAs)){
    const error=Error('当前人员视角已失效，请返回本人');error.status=403;throw error;
   }
   rememberIdentity(result,meToken);
  }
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
