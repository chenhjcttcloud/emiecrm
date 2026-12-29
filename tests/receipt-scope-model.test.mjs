import test from 'node:test';
import assert from 'node:assert/strict';
import {buildReceiptApprovalRequest,buildDirectReceiptChange,receiptApprovalList,reservedReceiptOrderIds}
  from '../src/receiptApprovalModel.js';

test('订单占用合并整批可见与仅订单可见两种情况，旧接口仍兼容',()=>{
  const rows=[{status:'PENDING',allocations:[{orderId:'a'}]},
    {status:'APPROVED',booked:false,allocations:[{orderId:'b'}]},
    {status:'CANCELED',allocations:[{orderId:'c'}]}];
  const list=receiptApprovalList({rows,blockedOrderIds:['d','d']});
  assert.deepEqual(list.blockedOrderIds,new Set(['d']));
  assert.deepEqual(reservedReceiptOrderIds(list.rows,list.blockedOrderIds),new Set(['a','b','d']));
  assert.deepEqual(receiptApprovalList(rows),{rows,blockedOrderIds:new Set()});
  assert.throws(()=>receiptApprovalList({rows,blockedOrderIds:[{}]}),/无效/);
});

test('选择订单后发生跨店收款占用，审批与直接收款提交都要重新核验',()=>{
  const order={id:'a',customerId:'c',type:'销售订单',status:'已批准',total:20,paid:0};
  const input={requestId:'test',db:{revision:1,customers:[{id:'c',balance:0}],orders:[order]},
    selected:[order],customerId:'c',payments:{a:'20'},amount:20,method:'银行转账',methods:['银行转账'],
    receiptDate:'2026-12-15',config:{enabled:true,canSubmit:true},records:[],blockedOrderIds:new Set(['a'])};
  assert.throws(()=>buildReceiptApprovalRequest(input),/未完成的收款审批/);
  assert.throws(()=>buildDirectReceiptChange({...input,config:{enabled:false,required:false}}),/未完成的收款审批/);
  const result=buildReceiptApprovalRequest({...input,blockedOrderIds:new Set()});
  assert.deepEqual(result.allocations,[{orderId:'a',amount:20}]);
  assert.ok(!Object.hasOwn(result,'blockedOrderIds'));
});
