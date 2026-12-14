export const emptyBusinessData=()=>({customers:[],products:[],orders:[]});

// Keep background reads and writes in one place so a delayed read cannot undo a
// successful save. Requests from an older mounted/permission lifecycle are ignored.
export function createBusinessDataStore(api,onChange=()=>{},{now=()=>Date.now()}={}){
 let snapshot={data:emptyBusinessData(),loaded:false,loading:true,loadError:'',refreshing:false,refreshError:'',stale:false};
 let active=false,canWrite=false,loaded=false,generation=0,inflight=null,queuedRefresh=null;
 let confirmedAt=-Infinity,freshEpoch=0;
 const publish=patch=>{
  snapshot={...snapshot,...patch};
  if(active)onChange(snapshot);
 };
 const current=version=>active&&version===generation;
 const requireFullData=value=>{
  if(!value||Object.hasOwn(value,'displayOnly')||Object.hasOwn(value,'editorContext')||Object.hasOwn(value,'compact')||!['customers','products','orders'].every(key=>Array.isArray(value[key])))
   throw Error('请先读取完整业务数据；订单列表数据不能用于保存。');
 };
 const accept=(value,confirmed=false)=>{
  const next=value??emptyBusinessData();
  requireFullData(next);
  if(Number(next.revision??0)<Number(snapshot.data.revision??0))return snapshot.data;
  if(next===snapshot.data){if(confirmed){confirmedAt=now();publish({stale:false})}return next;}
  if(confirmed)confirmedAt=now();
  publish({data:next,...(confirmed?{stale:false}:{})});
  return next;
 };

 function refresh(options={}){
  if(!active)return Promise.resolve(null);
  if(inflight){
   if(!options?.afterInflight)return inflight;
   if(queuedRefresh)return queuedRefresh;
   const version=generation;
   // A completion notification can arrive after the current read began. Check
   // once more after that read, using its revision instead of downloading again.
   const queued=inflight.then(()=>{
    if(!current(version))return null;
    if(queuedRefresh===queued)queuedRefresh=null;
    return refresh();
   }).finally(()=>{if(queuedRefresh===queued)queuedRefresh=null});
   queuedRefresh=queued;
   return queued;
  }
  const maxAgeMs=options?.maxAgeMs,age=now()-confirmedAt;
  if(loaded&&!snapshot.stale&&!snapshot.refreshError&&Number.isFinite(maxAgeMs)&&maxAgeMs>0&&age>=0&&age<maxAgeMs)
   return Promise.resolve(snapshot.data);
  const version=generation,epoch=freshEpoch,initial=!loaded;
  const requestedRevision=loaded&&Number.isSafeInteger(snapshot.data.revision)&&snapshot.data.revision>=0?snapshot.data.revision:null;
  publish(initial?{loading:true,loadError:''}:{refreshing:true,refreshError:''});
  const request=Promise.resolve().then(async()=>{
   try{
    let stored=await api(requestedRevision===null?'state':'state?knownRevision='+requestedRevision);
    if(!current(version)||epoch!==freshEpoch)return null;
    if(stored?.unchanged===true){
     if(requestedRevision===null||stored.revision!==requestedRevision||
      ['customers','products','orders'].some(key=>Object.hasOwn(stored,key)))
      throw Error('服务器返回了无效的业务版本，请稍后重试。');
     const matching=snapshot.data.revision===requestedRevision;
     if(matching)confirmedAt=now();
     publish({loadError:'',refreshError:'',...(matching?{stale:false}:{})});
     return snapshot.stale?null:snapshot.data;
    }
    if(stored==null&&canWrite){
     try{stored=await api('state',{data:emptyBusinessData()})}
     catch(error){
      if(!current(version))return null;
      if(error.status!==409)throw error;
      stored=await api('state');
     }
    }
    if(!current(version)||epoch!==freshEpoch)return null;
    const accepted=accept(stored,true);
    loaded=true;
    publish({loaded:true,loadError:'',refreshError:''});
    return snapshot.stale?null:accepted;
   }catch(error){
    if(current(version)&&epoch===freshEpoch){
     confirmedAt=-Infinity;
     publish(initial?{loadError:error.message||'请稍后重试。'}:{refreshError:error.message||'刷新失败，请稍后重试。'});
    }
    return null;
   }finally{
    if(current(version)&&epoch===freshEpoch){
     if(inflight===request)inflight=null;
     publish({loading:false,refreshing:false});
    }
   }
  });
  inflight=request;
  return request;
 }

 return {
  getSnapshot:()=>snapshot,
  start(writePermission,{deferInitialRead=false}={}){
   if(active&&canWrite===writePermission&&!deferInitialRead)return refresh();
   active=true;
   canWrite=writePermission;
   generation++;
   inflight=null;
   queuedRefresh=null;
   confirmedAt=-Infinity;
   if(deferInitialRead){publish({loading:false,loadError:'',refreshError:''});return Promise.resolve(loaded?snapshot.data:null)}
   return refresh();
  },
  dispose(){active=false;generation++;inflight=null;queuedRefresh=null},
  refresh,
  retry:refresh,
  markStale(){freshEpoch++;confirmedAt=-Infinity;inflight=null;queuedRefresh=null;publish({stale:true,refreshing:false})},
  ensureFresh(){return snapshot.stale||!loaded?refresh({afterInflight:true}):Promise.resolve(snapshot.data)},
  setData(update){
   if(!active)return snapshot.data;
   const next=typeof update==='function'?update(snapshot.data):update;
   requireFullData(next);
   const accepted=accept(next,!snapshot.stale);
   loaded=true;
   if(!snapshot.loaded)publish({loaded:true});
   return accepted;
  },
  async save(next,receiptVerification){
   if(!active)return null;
   requireFullData(next);
   if(!loaded)throw Error('请先读取完整业务数据再保存。');
   const version=generation,epoch=freshEpoch;
   // The submitted snapshot owns its revision. A refresh must not make an old
   // form appear current and silently bypass the server's conflict protection.
   const stored=await api('state',{data:next,revision:next.revision??snapshot.data.revision,
    ...(receiptVerification?{receiptVerification}:{})});
   if(!current(version)||epoch!==freshEpoch)return null;
   return accept(stored,true);
  }
 };
}
