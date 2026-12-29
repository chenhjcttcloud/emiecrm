import {test} from 'node:test';
import assert from 'node:assert/strict';
import {canRetryExternalApproval,canSubmitExternalApproval,creditContentChange,executionCostBreakdown,
 executionRecipient,externalApprovalLabel,externalApprovalSubmission,shipmentPollingDelay} from '../src/externalApprovalModel.js';

const shipment=()=>({creditFulfillment:true,editVersion:'v1',externalDifference:{id:'change-1',fingerprint:'fp1',kind:'CONTENT',coreChanged:true,
 canSubmitForOrder:true,status:'BLOCKED',blockedReasons:['旧全款保护'],creditApprovalEligible:true}});
const approval=(status,extra={})=>({id:'approval-1',changeId:'change-1',fingerprint:'fp1',status,applicationStatus:'PENDING',...extra});

test('账期商品金额变更使用服务端审批资格，即使旧现金路径仍标记 BLOCKED',()=>{
 const record=shipment();assert.equal(creditContentChange(record),true);assert.equal(canSubmitExternalApproval(record),true);
 assert.deepEqual(externalApprovalSubmission(record,'  客户承担运费20元  ',{confirmed:true}),{confirmed:true,id:'change-1',fingerprint:'fp1',version:'v1',reason:'客户承担运费20元'});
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
  assert.equal(externalApprovalSubmission(record,'重新核对',{confirmed:true}).originalVersion,'approval-1');
 }
});

test('无签单人授权或未显式确认，不生成提交请求',()=>{
 const record=shipment();
 for(const confirmed of [false,undefined,1,'true'])assert.throws(()=>externalApprovalSubmission(record,'确认新内容',{confirmed}),/确认提交/);
 for(const canSubmitForOrder of [false,undefined,1,'true']){
  const denied={...record,externalDifference:{...record.externalDifference,canSubmitForOrder}};
  assert.equal(canSubmitExternalApproval(denied),false);
  assert.throws(()=>externalApprovalSubmission(denied,'变更申请',{confirmed:true}),/暂不能/);
  assert.equal(canRetryExternalApproval({...denied,externalApproval:approval('FAILED',{canRetryOriginal:true})}),false);
 }
});

test('结果未知只同步，失败后仅原签单人确认重发原内容，其他签单人按原版本新申请',()=>{
 const record={...shipment(),externalApproval:approval('UNKNOWN',{reason:'原原因',canRetryOriginal:true,originalVersion:'opaque-version'})};
 assert.equal(canRetryExternalApproval(record),false);
 assert.equal(canSubmitExternalApproval(record),false);
 record.externalApproval.status='FAILED';
 assert.equal(canRetryExternalApproval(record),true);
 assert.equal(canSubmitExternalApproval(record),false);
 assert.throws(()=>externalApprovalSubmission(record,'原原因',{retryOriginal:true}),/确认提交/);
 assert.throws(()=>externalApprovalSubmission(record,'新原因',{retryOriginal:true,confirmed:true}),/沿用原变更原因/);
 assert.deepEqual(externalApprovalSubmission(record,'原原因',{retryOriginal:true,confirmed:true}),
  {confirmed:true,id:'change-1',fingerprint:'fp1',version:'v1',reason:'原原因',retryOriginal:true,originalVersion:'opaque-version'});
 record.externalApproval.canRetryOriginal=false;
 assert.equal(canRetryExternalApproval(record),false);
 assert.equal(canSubmitExternalApproval(record),true);
 assert.deepEqual(externalApprovalSubmission(record,'新原因',{confirmed:true}),
  {confirmed:true,id:'change-1',fingerprint:'fp1',version:'v1',reason:'新原因',originalVersion:'approval-1'});
 record.externalApproval.canRetryOriginal=true;
 record.externalDifference={...record.externalDifference,fingerprint:'fp2'};
 assert.equal(canRetryExternalApproval(record),false);
 assert.throws(()=>externalApprovalSubmission(record,'原原因',{retryOriginal:true,confirmed:true}),/不可重试/);
});

test('先前变更审批已应用后，后续新的ERP变更可以独立提交',()=>{
 const record={...shipment(),externalApproval:approval('APPROVED',{applicationStatus:'APPLIED'})};
 assert.equal(canSubmitExternalApproval(record),false,'同一变更已经应用，不重复申请');
 record.externalDifference={...record.externalDifference,id:'change-2',fingerprint:'fp2'};
 assert.equal(canSubmitExternalApproval(record),true);
 assert.equal(externalApprovalSubmission(record,'第二次调整',{confirmed:true}).id,'change-2');
 record.externalApproval=approval('APPROVED',{applicationStatus:'STALE'});
 assert.equal(externalApprovalSubmission(record,'按最新内容申请',{confirmed:true}).originalVersion,'approval-1');
});

test('出库后按服务端指定模式申请，前端不能通过提交参数更改处理方式',()=>{
 for(const approvalMode of ['REMARK_ONLY','REVIEW_ONLY']){
  const record={...shipment(),status:'SHIPPED',externalDifference:{...shipment().externalDifference,coreChanged:false,approvalMode}};
  assert.equal(creditContentChange(record),true);
  assert.equal(canSubmitExternalApproval(record),true);
  assert.throws(()=>externalApprovalSubmission(record,'  '),/变更原因/);
  assert.deepEqual(externalApprovalSubmission(record,' 核实变更 ',{confirmed:true}),{confirmed:true,id:'change-1',fingerprint:'fp1',version:'v1',reason:'核实变更'});
  record.externalDifference.canSubmitForOrder=false;
  assert.equal(canSubmitExternalApproval(record),false);
  assert.throws(()=>externalApprovalSubmission(record,'核实变更'),/暂不能/);
  record.externalApproval=approval('FAILED',{canRetryOriginal:true});
  assert.equal(canRetryExternalApproval(record),false);
 }
});

test('核对通过后同一差异不得再送，后续新差异仍需填写原因独立审批',()=>{
 const record={...shipment(),status:'SHIPPED',externalApproval:approval('APPROVED',{approvalMode:'REVIEW_ONLY',applicationStatus:'REVIEWED'})};
 assert.equal(externalApprovalLabel(record.externalApproval),'已审批，待跟进');
 assert.equal(shipmentPollingDelay([record]),60000);
 assert.equal(canSubmitExternalApproval(record),false);
 assert.throws(()=>externalApprovalSubmission(record,'重复核对'),/暂不能/);
 assert.equal(canSubmitExternalApproval({...record,externalApproval:{status:'APPROVED',applicationStatus:'REVIEWED'}}),false);
 record.externalDifference={...record.externalDifference,id:'change-2',fingerprint:'fp2',approvalMode:'REMARK_ONLY'};
 assert.equal(canSubmitExternalApproval(record),true);
 assert.deepEqual(externalApprovalSubmission(record,'单独核对备注',{confirmed:true}),{confirmed:true,id:'change-2',fingerprint:'fp2',reason:'单独核对备注',version:'v1',originalVersion:'approval-1'});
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

test('聚水潭直接确认或待核对时不能通过旧入口申请或重发飞书',()=>{
 for(const mode of ['JST_CONFIRM','JST_REVIEW']){
  const record=shipment();
  record.externalDifference.approvalMode=mode;
  assert.equal(canSubmitExternalApproval(record),false);
  assert.throws(()=>externalApprovalSubmission(record,'核对换品',{confirmed:true}));
  record.externalApproval=approval('FAILED',{canRetryOriginal:true,reason:'核对换品'});
  assert.equal(canRetryExternalApproval(record),false);
  assert.throws(()=>externalApprovalSubmission(record,'核对换品',{confirmed:true,retryOriginal:true}));
 }
});
