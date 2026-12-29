import {authorizedFetch} from './authApi';

// Only the notification travels on this connection. The report API remains the
// source of amounts, department visibility and target revisions.
export function subscribeToSalesTargetUpdates(refresh) {
 const controller=new AbortController();
 let retry;
 async function connect(){
  try{
   const response=await authorizedFetch('/api/sales/targets/updates',{
    headers:{Accept:'text/event-stream, application/json'},signal:controller.signal
   });
   if(response.status===401||response.status===403)return;
   if(!response.ok||!response.headers.get('Content-Type')?.startsWith('text/event-stream'))throw Error('业绩更新连接不可用');
   const reader=response.body.pipeThrough(new TextDecoderStream()).getReader();
   try{
    let buffer='';
    for(;;){
     const {value,done}=await reader.read();
     if(done)break;
     buffer+=value;
     const lines=buffer.split('\n');
     buffer=lines.pop();
     for(const line of lines){
      const message=line.trimEnd();
      if(message==='data:ready'||message==='data:changed')refresh();
     }
    }
   }finally{reader.releaseLock()}
  }catch{
   // Recover a disconnected stream without periodically querying the report.
  }
  if(!controller.signal.aborted)retry=setTimeout(connect,5000);
 }
 void connect();
 return ()=>{
  controller.abort();
  clearTimeout(retry);
 };
}
