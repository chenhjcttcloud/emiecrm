export const DASHBOARD_CACHE_TTL_MS=15000;
export const DASHBOARD_FILTER_DELAY_MS=180;

export function dashboardReportKey({month='',owner='',customerId='',excludeSam=false,excludeCustomerNames=[]}={}){
 const params=new URLSearchParams({month,owner,customerId});
 if(excludeSam)params.set('excludeSam','true');
 for(const keyword of excludeCustomerNames)params.append('excludeCustomerName',keyword);
 return params.toString();
}

const aborted=()=>new DOMException('看板请求已取消','AbortError');
const object=value=>value!==null&&typeof value==='object'&&!Array.isArray(value);
function validDivisions(rows){
 return Array.isArray(rows)&&rows.length===2&&rows.every(row=>object(row)&&typeof row.department==='string');
}
function validateReport(value){
 if(!object(value)||(value.divisions!=null&&!validDivisions(value.divisions))||!object(value.summary)||!object(value.target)||
    (value.departmentTarget!=null&&(!Array.isArray(value.departmentTarget.rows)||!value.departmentTarget.rows.every(object)))||
    !['daily','orders','advanceReceipts'].every(key=>Array.isArray(value[key]))||
    !object(value.options)||!['owners','customers'].every(key=>Array.isArray(value.options[key])))
  throw Error('看板数据格式无效，请重试');
 return value;
}

// Reports live only in memory. A login or data-version change drops the previous
// scope entirely, and the bounded cache never extends freshness on a cache hit.
export function createDashboardReportCache({now=()=>Date.now(),ttlMs=DASHBOARD_CACHE_TTL_MS,maxEntries=6,divisionsOnly=false}={}){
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
   const value=await api((divisionsOnly?'dashboard/divisions?':'dashboard/sales?')+key,undefined,{signal});
   if(signal?.aborted||getScope()!==scope||stores.get(api)!==store||store.pending.get(key)!==ticket)
    throw aborted();
   if(divisionsOnly&&!validDivisions(value?.divisions))throw Error('事业部业绩数据格式无效，请重试');
   const data=divisionsOnly?value:validateReport(value);
   const params=new URLSearchParams(key);
   if(!divisionsOnly&&(params.has('excludeSam')||params.has('excludeCustomerName'))&&data.target.performanceBasis!=='filtered-orders')
    throw Error('看板未应用排除条件，请刷新页面或清空排除条件后重试');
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
export const divisionReports=createDashboardReportCache({divisionsOnly:true});
