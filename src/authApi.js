// A delayed response from an older request must not invalidate a newer login.
export async function authorizedFetch(url,options={},authOptions={}){
 // A failed logout can retry its original identity after local credentials were cleared.
 const token=url==='/api/logout'&&typeof authOptions.logoutToken==='string'&&authOptions.logoutToken
  ?authOptions.logoutToken:sessionStorage.getItem('crm-token');
 const response=await fetch(url,{...options,headers:{...options.headers,...(token?{Authorization:'Bearer '+token}:{})}});
 if(response.status===401&&token&&sessionStorage.getItem('crm-token')===token){
  sessionStorage.removeItem('crm-token');
  if(!authOptions.suppressAuthExpired)window.dispatchEvent(new Event('crm-auth-expired'));
 }
 return response;
}

async function jsonResponse(response){
 let result;
 try{result=await response.json()}catch{
  const error=Error(response.ok?'服务器返回了无效数据，请稍后重试':`请求失败（HTTP ${response.status}）`);error.status=response.status;throw error;
 }
 if(!response.ok){const error=Error(result?.error||'请求失败');error.status=response.status;throw error}
 return result;
}

export async function api(path,body,authOptions={}){
 const sessionIntent=path==='auth/session/restore'||path==='logout';
 return jsonResponse(await authorizedFetch('/api/'+path,{method:body?'POST':'GET',headers:{'Content-Type':'application/json',...(sessionIntent?{'X-CRM-Session':'1'}:{})},body:body?JSON.stringify(body):undefined},authOptions));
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
