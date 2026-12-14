export const DASHBOARD_CACHE_TTL_MS=15000;
export const DASHBOARD_FILTER_DELAY_MS=180;

export function dashboardReportKey({month='',owner='',customerId=''}={}){
 return new URLSearchParams({month,owner,customerId}).toString();
}

const aborted=()=>new DOMException('看板请求已取消','AbortError');
const object=value=>value!==null&&typeof value==='object'&&!Array.isArray(value);
function validateReport(value){
 if(!object(value)||!object(value.summary)||!object(value.target)||
    !['daily','orders','advanceReceipts'].every(key=>Array.isArray(value[key]))||
    !object(value.options)||!['owners','customers'].every(key=>Array.isArray(value.options[key])))
  throw Error('看板数据格式无效，请重试');
 return value;
}

// Reports live only in memory. A login or data-version change drops the previous
// scope entirely, and the bounded cache never extends freshness on a cache hit.
export function createDashboardReportCache({now=()=>Date.now(),ttlMs=DASHBOARD_CACHE_TTL_MS,maxEntries=6}={}){
 const stores=new WeakMap();
 function storeFor(api,scope){
  let store=stores.get(api);
  if(!store||store.scope!==scope){store={scope,entries:new Map(),pending:new Map()};stores.set(api,store)}
  return store;
 }
 function peek(api,key,scope=''){
  const store=storeFor(api,scope),entry=store.entries.get(key);
  if(!entry)return null;
  store.entries.delete(key);store.entries.set(key,entry);
  const age=now()-entry.confirmedAt;
  return {data:entry.data,fresh:age>=0&&age<ttlMs};
 }
 async function read(api,key,{scope='',getScope=()=>scope,signal,force=false}={}){
  if(signal?.aborted||getScope()!==scope)throw aborted();
  const cached=peek(api,key,scope);
  if(!force&&cached?.fresh)return cached.data;
  const store=storeFor(api,scope),ticket={};
  store.pending.set(key,ticket);
  try{
   const value=await api('dashboard/sales?'+key,undefined,{signal});
   if(signal?.aborted||getScope()!==scope||stores.get(api)!==store||store.pending.get(key)!==ticket)
    throw aborted();
   const data=validateReport(value);
   store.entries.delete(key);store.entries.set(key,{data,confirmedAt:now()});
   while(store.entries.size>maxEntries)store.entries.delete(store.entries.keys().next().value);
   return data;
  }finally{
   // An older aborted read must not remove a newer read for the same filters.
   if(store.pending.get(key)===ticket)store.pending.delete(key);
  }
 }
 return {peek,read};
}

export const dashboardReports=createDashboardReportCache();
