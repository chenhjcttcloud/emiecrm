import {orderTotal} from './orderMoney.js';

const activeStatuses=new Set(['QUEUED','SUBMITTING','UNKNOWN','PENDING']);
const retryStatuses=new Set(['REJECTED','CANCELED','DELETED']);
const completedApplications=new Set(['APPLIED','REVIEWED','AUTHORIZED']);
const labels={QUEUED:'待发起',SUBMITTING:'提交中',UNKNOWN:'结果待核对',PENDING:'审批中',APPROVED:'已通过',REJECTED:'已驳回',CANCELED:'已撤回',DELETED:'已删除',FAILED:'提交失败'};

// The server groups each side by SKU and price. Compare exact decimal strings,
// including quantities and line totals, without pairing unrelated products by index.
export function externalItemChanges(before=[],after=[]){
 const key=line=>JSON.stringify([line.sku_id,line.qty,line.price,line.amount].map(String));
 const left=new Set(before.map(key)),right=new Set(after.map(key));
 return {before:before.filter(line=>!right.has(key(line))),after:after.filter(line=>!left.has(key(line)))};
}

export function creditContentChange(record){
 const change=record?.externalDifference;
 return record?.creditFulfillment===true&&Boolean(change&&(change.coreChanged===true||change.kind==='CONTENT'||change.approvalMode||change.creditApprovalEligible===true));
}

// The last decision stays on the shipment until the next request is submitted.
// Only a confirmed difference can supersede it. List summaries may omit both keys.
export function externalApprovalContext(record){
 const change=record?.externalDifference,last=record?.externalApproval;
 const different=change&&last&&((change.id&&last.changeId&&change.id!==last.changeId)||
  (change.fingerprint&&last.fingerprint&&change.fingerprint!==last.fingerprint));
 const shipmentAction=last?.approvalMode==='SHIPMENT_ACTION';
 const previous=change&&(different||shipmentAction)&&
  (completedApplications.has(last?.applicationStatus)||last?.applicationStatus==='STALE')?last:null;
 const approval=previous?null:last;
 const reviewed=approval?.applicationStatus==='REVIEWED';
 const mode=change?.approvalMode||approval?.approvalMode;
 const fullPayment=mode==='FULL_PAYMENT';
 const paymentAuthorized=Boolean(fullPayment&&!record.creditFulfillment&&change?.approvalMode==='FULL_PAYMENT'&&
  approval?.approvalMode==='FULL_PAYMENT'&&approval.status==='APPROVED'&&approval.applicationStatus==='AUTHORIZED'&&
  change.id&&change.id===approval.changeId&&change.fingerprint&&change.fingerprint===approval.fingerprint&&
  change.creditApprovalEligible===true&&change.status!=='BLOCKED');
 return {approval,previous,reviewed,reviewOnly:reviewed||mode==='REVIEW_ONLY',remarkOnly:mode==='REMARK_ONLY',fullPayment,paymentAuthorized,
  shipmentAction:approval?.approvalMode==='SHIPMENT_ACTION'};
}

export function externalApprovalLabel(approval){
 if(approval?.approvalMode==='SHIPMENT_ACTION'){
  if(approval.applicationStatus==='AUTHORIZED')return '已审批，待执行';
  if(approval.applicationStatus==='APPLIED')return '已发出执行指令';
 }
 if(approval?.applicationStatus==='REVIEWED')return '已审批，待跟进';
 if(approval?.applicationStatus==='AUTHORIZED')return '已审批，待确认';
 if(approval?.applicationStatus==='APPLIED')return '已通过并同步到 CRM';
 if(approval?.applicationStatus==='APPLY_BLOCKED')return '已通过，应用待核对';
 if(approval?.applicationStatus==='STALE')return approval.approvalMode==='ORDER_EDIT'?'原修改未生效':'审批内容已被后续修改替代';
 return labels[approval?.status]||'待提交';
}

export function externalApprovalNeedsPolling(approval){
 return Boolean(approval&&approval.applicationStatus!=='STALE'&&(activeStatuses.has(approval.status)||
  (approval.status==='APPROVED'&&approval.applicationStatus==='PENDING')));
}

export function shipmentPollingDelay(records){
 const rows=Array.isArray(records)?records:Object.values(records||{});
 return rows.some(row=>externalApprovalNeedsPolling(row.externalApproval))?10000:60000;
}

export function canSubmitExternalApproval(record){
 const change=record?.externalDifference;
 if(['JST_CONFIRM','JST_REVIEW'].includes(change?.approvalMode))return false;
 if(change?.creditApprovalEligible!==true||change.canSubmitForOrder!==true)return false;
 if(!creditContentChange(record)&&!['FULL_PAYMENT','REVIEW_ONLY','REMARK_ONLY'].includes(change.approvalMode))return false;
 const {approval}=externalApprovalContext(record);
 if(!approval)return true;
 const sameChange=approval.changeId===change.id&&approval.fingerprint===change.fingerprint;
 if(activeStatuses.has(approval.status)||completedApplications.has(approval.applicationStatus))return false;
 if(approval.status==='FAILED'&&sameChange&&approval.canRetryOriginal!==false)return false;
 if(approval.status==='APPROVED'&&approval.applicationStatus!=='STALE')return false;
 return approval.canSubmit!==false;
}

export function canRetryExternalApproval(record){
 const approval=record?.externalApproval,change=record?.externalDifference;
 if(['JST_CONFIRM','JST_REVIEW'].includes(change?.approvalMode))return false;
 return Boolean(change?.canSubmitForOrder===true&&change.creditApprovalEligible===true&&
  approval&&approval.approvalMode!=='SHIPMENT_ACTION'&&approval.status==='FAILED'&&approval.canRetryOriginal===true&&
  (approval.originalVersion||approval.id)&&approval.changeId===change.id&&approval.fingerprint===change.fingerprint);
}

export function externalApprovalSubmission(record,reason,{retryOriginal=false,confirmed=false}={}){
 const change=record?.externalDifference,approval=record?.externalApproval;
 if(!change||!record.editVersion)throw Error('变更信息已更新，请同步后重试。');
 if(!String(reason||'').trim())throw Error('请填写变更原因。');
 const body={id:change.id,fingerprint:change.fingerprint,version:record.editVersion,reason:String(reason).trim()};
 if(retryOriginal){
  if(!canRetryExternalApproval(record))throw Error('原审批暂不可重试，请先同步审批状态。');
  if(body.reason!==approval.reason?.trim())throw Error('重试必须沿用原变更原因。');
  body.retryOriginal=true;body.originalVersion=approval.originalVersion||approval.id;
 }else{
  if(!canSubmitExternalApproval(record))throw Error('该变更暂不能发起审批，请先同步审批状态。');
  if(approval&&(retryStatuses.has(approval.status)||['FAILED','STALE'].includes(approval.status)||['STALE','REVIEWED','AUTHORIZED'].includes(approval.applicationStatus)))body.originalVersion=approval.id;
 }
 if(confirmed!==true)throw Error('请预览并确认提交变更审批。');
 return {...body,confirmed:true};
}

export function executionCostBreakdown(order,shipment){
 const effective=shipment?.effectiveOrder||order;
 if(!shipment?.effectiveOrder&&!(Number(order.freight)>0))return null;
 if(!Object.hasOwn(effective,'freight')&&!Object.hasOwn(effective,'freeAmount'))return null;
 return {goods:orderTotal(effective.items||order.items||[]),freight:effective.freight??0,freeAmount:effective.freeAmount??0,total:effective.total};
}

export function executionRecipient(order,shipment){
 const effective=shipment?.effectiveOrder?.approvalDraft;
 if(effective&&['recipientName','recipientPhone','recipientAddress','recipientProvince','recipientCity','recipientDistrict'].some(key=>effective[key]))return effective;
 const request=shipment?.request;
 return request?{recipientName:request.receiver_name,recipientPhone:request.receiver_mobile,
  recipientProvince:request.receiver_state,recipientCity:request.receiver_city,recipientDistrict:request.receiver_district,
  recipientAddress:request.receiver_address}:null;
}
