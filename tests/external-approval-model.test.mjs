import {test} from 'node:test';
import assert from 'node:assert/strict';
import {canRetryExternalApproval,canSubmitExternalApproval,creditContentChange,executionCostBreakdown,
 executionRecipient,externalApprovalLabel,externalApprovalSubmission,shipmentPollingDelay} from '../src/externalApprovalModel.js';

const shipment=()=>({creditFulfillment:true,editVersion:'v1',externalDifference:{id:'change-1',fingerprint:'fp1',kind:'CONTENT',coreChanged:true,
 status:'BLOCKED',blockedReasons:['旧全款保护'],creditApprovalEligible:true}});
const approval=(status,extra={})=>({id:'approval-1',changeId:'change-1',fingerprint:'fp1',status,applicationStatus:'PENDING',...extra});

test('账期商品金额变更使用服务端审批资格，即使旧现金路径仍标记 BLOCKED',()=>{
 const record=shipment();assert.equal(creditContentChange(record),true);assert.equal(canSubmitExternalApproval(record),true);
 assert.deepEqual(externalApprovalSubmission(record,'  客户承担运费20元  '),{id:'change-1',fingerprint:'fp1',version:'v1',reason:'客户承担运费20元'});
 assert.equal(canSubmitExternalApproval({...record,externalDifference:{...record.externalDifference,creditApprovalEligible:false}}),false);
 assert.equal(creditContentChange({...record,creditFulfillment:false}),false);
 assert.throws(()=>externalApprovalSubmission(record,' '),/变更原因/);
});

test('进行中审批不能重复发起，驳回后重新申请携带原审批版本',()=>{
 for(const status of ['QUEUED','SUBMITTING','UNKNOWN','PENDING','APPROVED','FAILED']){
  const record={...shipment(),externalApproval:approval(status)};
  assert.equal(canSubmitExternalApproval(record),false,status);
  assert.throws(()=>externalApprovalSubmission(record,'原因'),/暂不能/);
 }
 for(const status of ['REJECTED','CANCELED','DELETED']){
  const record={...shipment(),externalApproval:approval(status)};
  assert.equal(canSubmitExternalApproval(record),true);
  assert.equal(externalApprovalSubmission(record,'重新核对').originalVersion,'approval-1');
 }
});

test('未知结果和失败重试沿用原审批版本，后续差异不能复用原审批',()=>{
 for(const status of ['UNKNOWN','FAILED']){
  const record={...shipment(),externalApproval:approval(status,{canRetryOriginal:true,originalVersion:'opaque-version'})};
  assert.equal(canRetryExternalApproval(record),true);
  assert.deepEqual(externalApprovalSubmission(record,'原因',{retryOriginal:true}),{id:'change-1',fingerprint:'fp1',version:'v1',reason:'原因',retryOriginal:true,originalVersion:'opaque-version'});
  record.externalDifference={...record.externalDifference,fingerprint:'fp2'};
  assert.equal(canRetryExternalApproval(record),false);
  assert.throws(()=>externalApprovalSubmission(record,'原因',{retryOriginal:true}),/不可重试/);
 }
});

test('先前变更审批已应用后，后续新的ERP变更可以独立提交',()=>{
 const record={...shipment(),externalApproval:approval('APPROVED',{applicationStatus:'APPLIED'})};
 assert.equal(canSubmitExternalApproval(record),false,'同一变更已经应用，不重复申请');
 record.externalDifference={...record.externalDifference,id:'change-2',fingerprint:'fp2'};
 assert.equal(canSubmitExternalApproval(record),true);
 assert.equal(externalApprovalSubmission(record,'第二次调整').id,'change-2');
 record.externalApproval=approval('APPROVED',{applicationStatus:'STALE'});
 assert.equal(externalApprovalSubmission(record,'按最新内容申请').originalVersion,'approval-1');
});

test('审批通过后待应用继续快速轮询，已应用和失效审批恢复常规轮询',()=>{
 for(const status of ['QUEUED','SUBMITTING','UNKNOWN','PENDING','APPROVED'])assert.equal(shipmentPollingDelay([{externalApproval:approval(status)}]),10000);
 assert.equal(shipmentPollingDelay({o1:{externalApproval:approval('APPROVED',{applicationStatus:'APPLIED'})}}),60000);
 assert.equal(shipmentPollingDelay([{externalApproval:approval('PENDING',{applicationStatus:'STALE'})}]),60000);
 assert.equal(externalApprovalLabel(approval('APPROVED',{applicationStatus:'APPLIED'})),'已通过并同步到 CRM');
 assert.equal(externalApprovalLabel(approval('APPROVED',{applicationStatus:'APPLY_BLOCKED'})),'已通过，应用待核对');
});

test('执行金额分解保留商品1000、客户运费20和最新收货信息，不改原订单',()=>{
 const order={total:1000,paid:0,items:[{product:'p1',qty:10,price:100}],approvalDraft:{recipientName:'原收货人'}};
 const before=structuredClone(order),effective={total:1020,freight:20,freeAmount:0,items:order.items,approvalDraft:{recipientName:'新收货人',recipientPhone:'13800000000',recipientAddress:'新地址'}};
 const record={effectiveOrder:effective,request:{receiver_name:'接口旧值'}};
 assert.deepEqual(executionCostBreakdown(order,record),{goods:1000,freight:20,freeAmount:0,total:1020});
 assert.equal(executionRecipient(order,record).recipientName,'新收货人');
 assert.deepEqual(order,before);assert.equal(executionCostBreakdown(order,{}),null);
 assert.equal(executionRecipient(order,{request:{receiver_name:'接口收货人'}}).recipientName,'接口收货人');
});
