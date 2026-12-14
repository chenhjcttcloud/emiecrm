import {validateOrderEditorContext,validateEditorResult} from './orderEditorModel.js';
export async function readEditorContext(api,orderId,options={}){
 const result=await api('orders/editor-context'+(orderId?'?orderId='+encodeURIComponent(orderId):''),undefined,options);
 return validateOrderEditorContext(result,orderId);
}
export async function readEditorRequest(api,attempt){
 const result=await api('orders/'+encodeURIComponent(attempt.orderId)+'/editor-requests/'+encodeURIComponent(attempt.requestId));
 if(result?.found===false)return null;
 if(result?.found!==true)throw Error('暂未确认原申请结果，请稍后核对');
 return validateEditorResult(result,attempt);
}
