import {test} from 'node:test';
import assert from 'node:assert/strict';
import {isTaxDeclarationOrder, taxApprovalDraft, taxTransferLocked, taxTransferView} from '../src/taxTransferModel.js';
import {approvalDetails, approvalLocksOrder, approvalSettings, canSubmitApproval, creditPushView, isApprovalOrder, isCreditSalesOrder, isSalesApprovalOrder, submissionProblem} from '../src/feishuApprovalModel.js';

const ordinary = {id:'N2612030001', type:'销售订单', status:'草稿', items:[{product:'p1', qty:1, price:10}]};
const tax = {...ordinary, taxDeclaration:true};
const international = {warehouseId:'16181624',warehouseName:'亿觅国际贸易有限公司'};
const configured={salesEnabled:true,salesCanSubmit:true};

test('tax sales use domestic native approval while remaining excluded from domestic credit fulfillment', () => {
  assert.equal(isTaxDeclarationOrder(tax),true);
  assert.equal(isSalesApprovalOrder(tax),true);
  assert.equal(isApprovalOrder(tax),true);
  assert.equal(isCreditSalesOrder(tax),false);
  assert.equal(canSubmitApproval({...tax,status:'审批中'},null,configured),true);
  assert.deepEqual(approvalSettings(configured,tax),approvalSettings(configured,ordinary));
  assert.match(submissionProblem(null,tax,'domestic configuration failed'),/飞书审批设置/);
  assert.match(submissionProblem({salesEnabled:false},tax),/审批模板/);
  assert.equal(creditPushView({...tax,approvalDraft:{creditFulfillment:true}},null,null),null);
  assert.equal(isApprovalOrder(ordinary),true);
  assert.equal(isCreditSalesOrder(ordinary),true);
  for(const other of [{...tax,type:'预收款订单'},{...tax,type:'海外提货单'},{...tax,source:'jushuitan-settlement'}])
    assert.equal(isTaxDeclarationOrder(other),false);
});

test('tax submission follows domestic template requirements instead of forcing the overseas form', () => {
  assert.deepEqual(approvalDetails({salesRecipientRequired:false,salesDiscountRequired:false},tax,new Map()),international);
  const config={salesRecipientRequired:true,salesDiscountRequired:true};
  assert.throws(()=>approvalDetails(config,tax,new Map()),/收货人/);
  const fields=new Map([['recipientName','张三'],['recipientPhone','13800138000'],['recipientAddress','上海市测试路1号'],['approvalDiscount-0','0']]);
  assert.deepEqual(approvalDetails(config,tax,fields),{...international,recipientName:'张三',recipientPhone:'13800138000',recipientAddress:'上海市测试路1号',discounts:['0']});
});

test('tax approval always uses the international warehouse, even with stale form fields', () => {
  const old = {warehouseId:'15136229',warehouseName:'亿觅科技'};
  const fields = new Map(Object.entries(old));
  assert.deepEqual(approvalDetails({}, {...tax,approvalDraft:old}, fields), international);
  assert.deepEqual(approvalDetails({}, ordinary, fields), old);
  assert.deepEqual(taxApprovalDraft(), {...international,creditFulfillment:false});
});

test('tax drafts clear domestic automatic shipping intent without losing the recipient address', () => {
  const result=taxApprovalDraft({creditFulfillment:true,shopId:'1',shopName:'国内店铺',warehouseId:'2',warehouseName:'测试仓',
    logisticsMode:'CARRIER',logisticsCode:'x',logisticsCompany:'快递',recipientProvince:'上海市',recipientCity:'市辖区',recipientDistrict:'浦东新区',recipientAddress:'测试路1号'});
  assert.deepEqual(result,{creditFulfillment:false,...international,recipientAddress:'上海市浦东新区测试路1号'});
  assert.deepEqual(taxApprovalDraft(result),result);
});

test('domestic pending approval stays a domestic stage; approved and legacy transferred sources remain frozen', () => {
  assert.equal(taxTransferLocked(tax),false);
  assert.equal(taxTransferLocked({...tax,status:'审批中'}),false);
  assert.equal(approvalLocksOrder({status:'PENDING'}),true);
  assert.equal(taxTransferView({...tax,status:'审批中'}).label,'国内审批通过后同步');
  assert.equal(taxTransferLocked({...tax,status:'已批准'}),true);
  assert.equal(taxTransferView({...tax,status:'已批准'}).label,'待同步海外');
  for(const status of ['QUEUED','SENDING','FAILED','SYNCED']) assert.equal(taxTransferLocked(tax,{status}),true);
  const importedApproved={status:'SYNCED',targetOrderId:'DT-test',approvalStatus:'',targetStatus:'已批准',domesticApprovalStatus:'APPROVED'};
  assert.equal(taxTransferView(tax,importedApproved).approvalLabel,'国内已批准同步，无需海外再次订单审批');
  assert.equal(taxTransferView(tax,importedApproved).canRetry,false);
  assert.equal(taxTransferView(tax,{...importedApproved,approvalStatus:'PENDING'}).approvalLabel,'国内已批准同步，无需海外再次订单审批');
  assert.equal(taxTransferView(tax,{status:'SYNCED',targetOrderId:'old-draft',targetStatus:'草稿'}).approvalLabel,'历史海外草稿待核对');
  assert.equal(taxTransferView(tax,{status:'SYNCED',targetOrderId:'old-approved',targetStatus:'已批准'}).approvalLabel,'海外状态：已批准');
  const legacy={...tax,status:'审批中'};
  assert.equal(taxTransferLocked(legacy,{status:'SYNCED',targetOrderId:'legacy-order',approvalStatus:'PENDING'}),true);
  assert.equal(taxTransferView(legacy,{status:'SYNCED',targetOrderId:'legacy-order',approvalStatus:'PENDING'}).approvalLabel,'海外审批中');
});

test('only delivery failures are retryable; paused or historical transfers require review', () => {
  for(const status of ['FAILED','UNKNOWN'])assert.equal(taxTransferView({...tax,status:'已批准'},{status}).canRetry,true);
  for(const status of ['BLOCKED','REVIEW_REQUIRED','SYNCED'])assert.equal(taxTransferView({...tax,status:'已批准'},{status}).canRetry,false);
});

test('legacy overseas approval queues explicitly show that sending was stopped', () => {
  const legacyTransfer={status:'SYNCED',targetOrderId:'legacy-order',targetStatus:'审批中',approvalStatus:'BLOCKED'};
  const view=taxTransferView({...tax,status:'审批中'},legacyTransfer);
  assert.equal(view.approvalLabel,'历史海外审批已停发/待核对');
  assert.equal(view.canRetry,false);
  assert.equal(taxTransferLocked({...tax,status:'审批中'},legacyTransfer),true);
});

test('legacy pending or unconfirmed transfers never offer another overseas submission', () => {
  const legacy={...tax,status:'审批中'};
  for(const status of ['FAILED','UNKNOWN','REVIEW_REQUIRED','BLOCKED']){
    const view=taxTransferView(legacy,{status});
    assert.equal(view.canRetry,false);
    assert.equal(view.targetOrderId,'');
    assert.equal(view.approvalLabel,'');
  }
  assert.equal(taxTransferView(legacy,{status:'SYNCED',targetOrderId:'DT-original'}).targetOrderId,'DT-original');
});
