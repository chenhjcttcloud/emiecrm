import {test} from 'node:test';
import assert from 'node:assert/strict';
import {isTaxDeclarationOrder, taxApprovalConfig, taxApprovalDraft, taxSubmissionProblem, taxTransferLocked, taxTransferView} from '../src/taxTransferModel.js';
import {approvalDetails, canSubmitApproval, creditPushView, isApprovalOrder, isCreditSalesOrder, isSalesApprovalOrder, submissionProblem} from '../src/feishuApprovalModel.js';

const ordinary = {id:'N2612030001', type:'销售订单', status:'草稿', items:[{product:'p1', qty:1, price:10}]};
const tax = {...ordinary, taxDeclaration:true};

test('tax sales keep overseas form inputs but never use domestic approval or credit shipping', () => {
  assert.equal(isTaxDeclarationOrder(tax),true);
  assert.equal(isSalesApprovalOrder(tax),true);
  assert.equal(isApprovalOrder(tax),false);
  assert.equal(isCreditSalesOrder(tax),false);
  assert.equal(canSubmitApproval({...tax,status:'审批中'},null,{salesEnabled:true,salesCanSubmit:true}),false);
  assert.equal(submissionProblem(null,tax,'domestic configuration failed'),'');
  assert.equal(creditPushView({...tax,approvalDraft:{creditFulfillment:true}},null,null),null);
  assert.equal(isApprovalOrder(ordinary),true);
  assert.equal(isCreditSalesOrder(ordinary),true);
  assert.match(submissionProblem({salesEnabled:false},ordinary),/审批模板/);
  for(const other of [{...tax,type:'预收款订单'},{...tax,type:'海外提货单'},{...tax,source:'jushuitan-settlement'}])
    assert.equal(isTaxDeclarationOrder(other),false);
});

test('overseas approval inputs remain required while domestic template is unavailable', () => {
  const config=taxApprovalConfig(null);
  assert.equal(config.salesRecipientRequired,true);
  assert.equal(config.salesDiscountRequired,true);
  assert.throws(()=>approvalDetails(config,tax,new Map()),/收货人/);
  const fields=new Map([['recipientName','张三'],['recipientPhone','13800138000'],['recipientAddress','上海市测试路1号'],['approvalDiscount-0','0']]);
  assert.deepEqual(approvalDetails(config,tax,fields),{recipientName:'张三',recipientPhone:'13800138000',recipientAddress:'上海市测试路1号',discounts:['0']});
  assert.equal(taxSubmissionProblem({enabled:true}),'');
  assert.match(taxSubmissionProblem({enabled:false}),/保存草稿/);
});

test('switching an existing draft to tax clears domestic push fields and preserves full recipient address', () => {
  const result=taxApprovalDraft({creditFulfillment:true,shopId:'1',shopName:'国内店铺',warehouseId:'2',warehouseName:'测试仓',
    logisticsMode:'CARRIER',logisticsCode:'x',logisticsCompany:'快递',recipientProvince:'上海市',recipientCity:'市辖区',recipientDistrict:'浦东新区',recipientAddress:'测试路1号'});
  assert.deepEqual(result,{creditFulfillment:false,warehouseId:'2',warehouseName:'测试仓',recipientAddress:'上海市浦东新区测试路1号'});
  assert.deepEqual(taxApprovalDraft(result),result);
});

test('accepted tax submissions stay read only through retries and overseas rejection', () => {
  assert.equal(taxTransferLocked(tax),false);
  assert.equal(taxTransferLocked({...tax,status:'审批中'}),true);
  for(const status of ['QUEUED','SENDING','FAILED','SYNCED']) assert.equal(taxTransferLocked(tax,{status}),true);
  const rejected={status:'SYNCED',targetOrderId:'DT-test',approvalStatus:'REJECTED',targetStatus:'草稿'};
  assert.equal(taxTransferLocked(tax,rejected),true);
  assert.equal(taxTransferView(tax,rejected).approvalLabel,'海外审批已驳回');
  assert.equal(taxTransferView(tax,rejected).canRetry,false);
  assert.equal(taxTransferView(tax,{status:'FAILED',message:'SKU不匹配'}).canRetry,true);
});
