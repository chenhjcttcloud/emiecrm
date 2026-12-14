import {orderTotal} from './orderMoney.js';

const activeStatuses=new Set(['QUEUED','SUBMITTING','UNKNOWN','PENDING']);
const retryStatuses=new Set(['REJECTED','CANCELED','DELETED']);
const labels={QUEUED:'待发起',SUBMITTING:'提交中',UNKNOWN:'结果待核对',PENDING:'审批中',APPROVED:'已通过',REJECTED:'已驳回',CANCELED:'已撤回',DELETED:'已删除',FAILED:'提交失败'};

export function creditContentChange(record){
 const change=record?.externalDifference;
 return record?.creditFulfillment===true&&Boolean(change&&(change.coreChanged===true||change.kind==='CONTENT'||change.creditApprovalEligible===true));
}

export function externalApprovalLabel(approval){
 if(approval?.applicationStatus==='APPLIED')return '已通过并同步到 CRM';
 if(approval?.applicationStatus==='APPLY_BLOCKED')return '已通过，应用待核对';
 if(approval?.applicationStatus==='STALE')return '审批内容已被后续修改替代';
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
 const change=record?.externalDifference,approval=record?.externalApproval;
 if(!creditContentChange(record)||change.creditApprovalEligible!==true)return false;
 if(!approval)return true;
 const sameChange=approval.changeId===change.id&&approval.fingerprint===change.fingerprint;
 if(activeStatuses.has(approval.status))return false;
 if(approval.status==='FAILED'&&sameChange)return false;
 if(approval.applicationStatus==='APPLIED'&&sameChange)return false;
 if(approval.status==='APPROVED'&&!['STALE','APPLIED'].includes(approval.applicationStatus))return false;
 return approval.canSubmit!==false;
}

export function canRetryExternalApproval(record){
 const approval=record?.externalApproval,change=record?.externalDifference;
 return Boolean(change&&approval&&['FAILED','UNKNOWN'].includes(approval.status)&&approval.canRetryOriginal&&
  (approval.originalVersion||approval.id)&&approval.changeId===change.id&&approval.fingerprint===change.fingerprint);
}

export function externalApprovalSubmission(record,reason,{retryOriginal=false}={}){
 const change=record?.externalDifference,approval=record?.externalApproval;
 if(!change||!record.editVersion)throw Error('变更信息已更新，请同步后重试。');
 if(!String(reason||'').trim())throw Error('请填写变更原因。');
 const body={id:change.id,fingerprint:change.fingerprint,version:record.editVersion,reason:String(reason).trim()};
 if(retryOriginal){
  if(!canRetryExternalApproval(record))throw Error('原审批暂不可重试，请先同步审批状态。');
  body.retryOriginal=true;body.originalVersion=approval.originalVersion||approval.id;
 }else{
  if(!canSubmitExternalApproval(record))throw Error('该变更暂不能发起审批，请先同步审批状态。');
  if(approval&&(retryStatuses.has(approval.status)||['FAILED','STALE'].includes(approval.status)||approval.applicationStatus==='STALE'))body.originalVersion=approval.id;
 }
 return body;
}

export function executionCostBreakdown(order,shipment){
 const effective=shipment?.effectiveOrder;
 if(!effective||(!Object.hasOwn(effective,'freight')&&!Object.hasOwn(effective,'freeAmount')))return null;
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
