const beijingClock = new Intl.DateTimeFormat('sv-SE', {
 timeZone:'Asia/Shanghai', year:'numeric', month:'2-digit', day:'2-digit',
 hour:'2-digit', minute:'2-digit', second:'2-digit'
});

// CRM timestamps without a zone already use Beijing time. Keep date-only imports at their original precision.
export function orderCreatedTime(value){
 if(typeof value!=='string')return '';
 const match=/^(\d{4}-\d{2}-\d{2})(?:[T ](\d{2}:\d{2}(?::\d{2}(?:\.\d{1,9})?)?)(Z|[+-]\d{2}:?\d{2})?)?$/i.exec(value.trim());
 if(!match)return '';
 const [,day,time,zone]=match;
 const local=day+'T'+(time||'00:00');
 const check=new Date(local+'Z');
 if(Number.isNaN(check.getTime())||check.toISOString().slice(0,10)!==day)return '';
 if(!time)return day;
 if(!zone)return day+' '+time;
 const instant=new Date(local+zone.replace(/^([+-]\d{2})(\d{2})$/,'$1:$2'));
 if(Number.isNaN(instant.getTime()))return '';
 return beijingClock.format(instant).slice(0,time.length===5?16:19);
}

export const defaultOrderPageSize=15;
export const orderPageSizes=[defaultOrderPageSize,20,50,100];

export function savedOrderPageSize(saved){
 // The old UI wrote 20 even without a selection. An explicit new 20 is stored as {pageSize:20}.
 if(saved===20)return defaultOrderPageSize;
 const size=saved?.pageSize??saved;
 return orderPageSizes.includes(size)?size:defaultOrderPageSize;
}

export function orderListQuery({page=1,pageSize=defaultOrderPageSize,query='',type='销售订单',filters={},sort=true}={},exportAll=false){
 const params=new URLSearchParams();
 if(!exportAll){params.set('page',String(page));params.set('pageSize',String(pageSize))}
 params.set('type',type);
 const q=query.trim();if(q)params.set('q',q);
 for(const key of ['customer','status','owner','updatedFrom','updatedTo'])if(filters[key])params.set(key,filters[key]);
 params.set('sort',sort?'desc':'asc');
 return params.toString();
}

// Page summaries keep ERP locks and execution amounts available while the
// detailed shipment request is still loading after a user opens an order.
export function mergeOrderListShipments(full={},page={}){
 const records={...full};
 for(const [id,summary] of Object.entries(page)){
  const detail=full[id];
  if(!detail){records[id]=summary;continue}
  const fullTime=Date.parse(detail.updatedAt),pageTime=Date.parse(summary.updatedAt);
  if(Number.isFinite(fullTime)&&Number.isFinite(pageTime)&&fullTime>pageTime)continue;
  records[id]={...detail,...summary};
  if(detail.effectiveOrder&&summary.effectiveOrder)records[id].effectiveOrder={...detail.effectiveOrder,...summary.effectiveOrder};
  const sameVersion=Number.isFinite(fullTime)&&fullTime===pageTime&&detail.editVersion===summary.editVersion;
  if(!Object.hasOwn(summary,'externalDifference'))delete records[id].externalDifference;
  if((summary.externalDifference===true||(sameVersion&&summary.externalDifference?.present))&&detail.externalDifference)records[id].externalDifference=detail.externalDifference;
  if(!summary.externalApproval)delete records[id].externalApproval;
  else if(sameVersion&&detail.externalApproval)records[id].externalApproval={...detail.externalApproval,...summary.externalApproval};
 }
 return records;
}

export function createOrderListStore(api,onChange=()=>{}){
 let snapshot={data:null,loading:true,refreshing:false,error:''};
 let active=false,generation=0,lifecycle=0,settledGeneration=-1,key='',inflight=null,queued=null;
 const publish=patch=>{snapshot={...snapshot,...patch};if(active)onChange(snapshot)};
 const current=version=>active&&version===generation;
 function configure(params){
  const next=orderListQuery(params);if(next===key)return;
  key=next;generation++;inflight=null;queued=null;
  if(active)publish({loading:!snapshot.data,refreshing:Boolean(snapshot.data),error:''});
 }
 // A query started after a page/filter change is also a fresh confirmation.
 // Follow that query instead of treating the obsolete response as an error.
 function confirmCurrent(data,version,session){
  if(!active||session!==lifecycle)return null;
  if(version===generation)return data;
  const latest=generation;
  if(inflight)return inflight.then(result=>confirmCurrent(result,latest,session));
  if(settledGeneration===latest)return snapshot.error?null:snapshot.data;
  return refresh().then(result=>confirmCurrent(result,latest,session));
 }
 function refresh(options={}){
  if(!active)return Promise.resolve(null);
  if(inflight){
   if(!options.afterInflight)return inflight;
   if(queued)return queued;
   const version=generation,session=lifecycle;
   const follow=inflight.then(()=>{
    if(!active||session!==lifecycle)return null;
    if(queued===follow)queued=null;
    if(version!==generation)return confirmCurrent(null,version,session);
    return refresh({afterInflight:true});
   }).finally(()=>{if(queued===follow)queued=null});
   queued=follow;return follow;
  }
  const version=generation,session=lifecycle,requestedKey=key;
  publish({loading:!snapshot.data,refreshing:Boolean(snapshot.data),error:''});
  const request=Promise.resolve().then(async()=>{
   try{
    const data=await api('orders/list?'+requestedKey);
    if(!current(version))return null;
    if(data?.displayOnly!==true||!Array.isArray(data.rows)||!Number.isSafeInteger(data.total)||!data.options||!data.summary)
     throw Error('订单列表返回无效，请重试。');
    publish({data,error:''});return data;
   }catch(error){if(current(version))publish({error:error.message||'订单列表加载失败'});return null}
   finally{if(current(version)){settledGeneration=version;if(inflight===request)inflight=null;publish({loading:false,refreshing:false})}}
  });
  inflight=request;
  return options.afterInflight?request.then(data=>confirmCurrent(data,version,session)):request;
 }
 return {
  getSnapshot:()=>snapshot,
  start(params){active=true;configure(params);return refresh()},
  configure,
  refresh,
  dispose(){active=false;generation++;lifecycle++;inflight=null;queued=null},
 };
}
