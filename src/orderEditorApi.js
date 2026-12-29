import {validateOrderEditorContext,validateEditorResult} from './orderEditorModel.js';
export const recipientFields=['recipientName','recipientPhone','recipientProvince','recipientCity','recipientDistrict','recipientAddress'];
export async function readEditorContext(api,orderId,options={}){
 const {referenceContext,...requestOptions}=options;
 const query=new URLSearchParams();
 if(orderId)query.set('orderId',orderId);
 if(referenceContext?.referencesEtag)query.set('knownReferences',referenceContext.referencesEtag);
 const encoded=query.toString();
 let result=await api('orders/editor-context'+(encoded?'?'+encoded:''),undefined,requestOptions);
 if(result?.referencesUnchanged===true){
  if(!referenceContext?.referencesEtag||result.referencesEtag!==referenceContext.referencesEtag)
   throw Error('编辑资料已变化，请重新打开订单');
  result={...result,customers:referenceContext.customers,products:referenceContext.products,referenceEtags:referenceContext.referenceEtags};
 }
 return validateOrderEditorContext(result,orderId);
}
export async function readEditorRequest(api,attempt){
 const result=await api('orders/'+encodeURIComponent(attempt.orderId)+'/editor-requests/'+encodeURIComponent(attempt.requestId));
 if(result?.found===false)return null;
 if(result?.found!==true)throw Error('暂未确认原申请结果，请稍后核对');
 return validateEditorResult(result,attempt);
}

// A page owns one read-only projection for new entries. Existing orders always
// load their own workflow, references and ETag directly from the server.
export function createEntryCache(api,getScope,now=Date.now){
 let entry=null,references=null;
 function cancelEntry(){
  entry?.controller.abort();
  entry=null;
 }
 function clear(){cancelEntry();references=null}
 function remember(context){
  if(context?.referencesEtag)references={scope:getScope(),context};
 }
 function peek(){return references?.scope===getScope()?references.context:null}
 function read(revision){
  const scope=getScope();
  if(entry&&entry.scope===scope&&
    (revision==null||entry.revision>=revision)&&
    (!entry.ready||now()-entry.started<60000))return entry.promise;
  const referenceContext=peek();
  cancelEntry();
  const controller=new AbortController();
  const next={controller,scope,revision,started:now(),ready:false};
  entry=next;
  next.promise=readEditorContext(api,null,{signal:controller.signal,referenceContext}).then(context=>{
   if(controller.signal.aborted||getScope()!==scope||context.revision<revision)
    throw Error('资料已变化，请重新加载');
   next.ready=true;
   next.revision=context.revision;
   remember(context);
   return context;
  }).catch(error=>{
   if(entry===next)entry=null;
   throw error;
  });
  return next.promise;
 }
 return {read,clear,peek,remember};
}
