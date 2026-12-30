import test from 'node:test';
import assert from 'node:assert/strict';
import {filterReceiptApprovals,buildDirectReceiptChange,buildReceiptApprovalRequest,receiptApprovalActive,receiptApprovalCompletionKey,receiptApprovalProblem,
  reservedReceiptOrderIds,receiptPaymentMethods,validReceiptDate} from '../src/receiptApprovalModel.js';
import {orderExecutionView} from '../src/feishuApprovalModel.js';

const orders=[{id:'o1',customerId:'c1',type:'销售订单',status:'已批准',total:100,paid:10},
  {id:'o2',customerId:'c1',type:'海外提货单',status:'已批准',total:50,paid:0}];
const config={enabled:true,canSubmit:true,receiptCategories:['销售收入','服务收入']};
const input=()=>({requestId:'stable-request',db:{revision:5,customers:[{id:'c1',balance:100}]},customerId:'c1',
  selected:structuredClone(orders),payments:{o1:'20.01',o2:'9.99'},amount:'30.00',method:'银行转账',receiptDate:'2026-11-23',
  receiptCategory:'销售收入',methods:['银行转账','微信'],config});
test('receipt allocations conserve cents and never mutate orders before approval',()=>{
  const data=input(),before=structuredClone(data);const request=buildReceiptApprovalRequest(data);
  assert.deepEqual(data,before);assert.deepEqual(request.allocations,[{orderId:'o1',amount:20.01},{orderId:'o2',amount:9.99}]);
  assert.equal(request.amount,30);assert.equal(request.revision,5);assert.equal(request.requestId,'stable-request');
});

test('approved credit freight uses the execution receivable while retaining original cash and contract',()=>{
 const original={id:'o1',customerId:'c1',type:'销售订单',status:'已批准',total:1000,paid:0,items:[{product:'p1',qty:10,price:100}]};
 const shipment={creditFulfillment:true,status:'ACCEPTED',effectiveOrder:{...original,total:1020,freight:20,paid:1020}};
 const selected={...original,...orderExecutionView(original,shipment)};
 const data={...input(),db:{revision:5,orders:[original],customers:[{id:'c1',balance:0}]},selected:[selected],payments:{o1:'1020.00'},amount:'1020.00'};
 const before=structuredClone(data);
 assert.equal(selected.total,1020);assert.equal(selected.paid,0);
 assert.deepEqual(buildReceiptApprovalRequest(data).allocations,[{orderId:'o1',amount:1020}]);
 const direct=buildDirectReceiptChange({...data,config:{enabled:false,required:false}});
 assert.equal(direct.data.orders[0].total,1000);assert.equal(direct.data.orders[0].paid,1020);
 assert.deepEqual(data,before);
});

test('tax orders cannot be allocated domestic cash or credit even through stale or direct-booking form data',()=>{
 const source=input();source.db.orders=structuredClone(orders);source.selected[0].taxDeclaration=true;
 const before=structuredClone(source);
 assert.ok(!receiptPaymentMethods(['银行转账'],source.selected).includes('预收款核销'));
 assert.throws(()=>buildReceiptApprovalRequest(source),/海外 CRM/);
 assert.throws(()=>buildReceiptApprovalRequest({...source,method:'预收款核销'}),/海外 CRM/);
 assert.throws(()=>buildDirectReceiptChange({...source,config:{enabled:false,required:false}}),/海外 CRM/);
 assert.deepEqual(source,before,'Rejected proposals never mutate ordinary orders or allocations');
});
test('receipt allocations always submit internal IDs when settlement orders have business numbers',()=>{
  const data=input();
  data.selected[0]={...data.selected[0],source:'jushuitan-settlement',orderNumber:'2026-11-00000001'};
  const request=buildReceiptApprovalRequest(data);
  assert.deepEqual(request.allocations,[{orderId:'o1',amount:20.01},{orderId:'o2',amount:9.99}]);
  assert.equal(reservedReceiptOrderIds([{status:'PENDING',allocations:request.allocations}]).has('o1'),true);
  assert.equal(reservedReceiptOrderIds([{status:'PENDING',allocations:request.allocations}]).has('2026-11-00000001'),false);
});
test('receipt approval prevents incomplete and inconsistent financial input',()=>{
  for(const change of [{amount:'30.001'},{amount:'29.99'},{payments:{o1:'100',o2:'1'}},{receiptDate:'2026-02-30'},
    {customerId:'other'},{selected:[{...orders[0],status:'审批中'}]},
    {selected:[{...orders[0],deletedAt:'now'}]},{method:'已停用'}])assert.throws(()=>buildReceiptApprovalRequest({...input(),...change}));
});

test('new receipt requests never require or transmit a category while preserving caller history',()=>{
 const data=input();data.config={enabled:true,canSubmit:true};
 const request=buildReceiptApprovalRequest(data);
 assert.equal(Object.hasOwn(request,'receiptCategory'),false);
 assert.equal(data.receiptCategory,'销售收入');
 const direct=buildDirectReceiptChange({...data,db:{...data.db,orders:structuredClone(orders)},config:{enabled:false,required:false}});
 assert.equal(Object.hasOwn(direct.verification,'receiptCategory'),false);
});
test('pending and unbooked approved receipts reserve their orders',()=>{
  const rows=[{id:'a',status:'PENDING',allocations:[{orderId:'o1'}]},{id:'b',status:'APPROVED',booked:false,allocations:[{orderId:'o2'}]},
    {id:'c',status:'APPROVED',booked:true,allocations:[{orderId:'done'}]},{id:'d',status:'REJECTED',allocations:[{orderId:'rejected'}]}];
  assert.deepEqual([...reservedReceiptOrderIds(rows)],['o1','o2']);assert.equal(receiptApprovalActive(rows[1]),true);
  assert.throws(()=>buildReceiptApprovalRequest({...input(),records:rows}),/未完成/);
  assert.notEqual(receiptApprovalCompletionKey(rows[1]),receiptApprovalCompletionKey({...rows[1],booked:true}));
});
test('prepayment write-off remains available only for eligible sales and sufficient balance',()=>{
  assert.ok(receiptPaymentMethods(['银行转账'],orders).includes('预收款核销'));
  assert.equal(buildReceiptApprovalRequest({...input(),method:'预收款核销'}).method,'预收款核销');
  assert.throws(()=>buildReceiptApprovalRequest({...input(),method:'预收款核销',db:{revision:5,customers:[{id:'c1',balance:20}]}}),/余额不足/);
  for(const order of [{...orders[0],type:'预收款订单'},{...orders[0],source:'jushuitan-settlement'}]){
    assert.ok(!receiptPaymentMethods(['银行转账'],[order]).includes('预收款核销'));
    assert.throws(()=>buildReceiptApprovalRequest({...input(),selected:[order],method:'预收款核销'}),/不能使用/);
  }
});
test('receipt submission never falls back to direct booking when configuration is unavailable',()=>{
  assert.match(receiptApprovalProblem(null),/正在读取/);assert.match(receiptApprovalProblem(config,'network'),/无法读取/);
  assert.match(receiptApprovalProblem({...config,enabled:false}),/尚未配置/);
  assert.match(receiptApprovalProblem({...config,canSubmit:false}),/飞书账号/);
  assert.match(receiptApprovalProblem(config,'',false),/权限/);assert.equal(receiptApprovalProblem(config),'');
  assert.equal(validReceiptDate('2024-02-29'),true);assert.equal(validReceiptDate('2026-02-29'),false);
});

test('explicit unconfigured mode retains verified direct booking and settlement dates',()=>{
 const data={...input(),db:{...input().db,orders:structuredClone(orders)},config:{enabled:false,required:false}};
 assert.equal(receiptApprovalProblem(data.config),'');
 const changed=buildDirectReceiptChange(data);
 assert.equal(changed.data.orders[0].paid,30.01);assert.equal(changed.data.orders[1].paid,9.99);
 assert.equal(data.db.orders[0].paid,10);assert.equal(changed.verification.amount,30);
 assert.throws(()=>buildDirectReceiptChange({...data,config:{enabled:true,required:true}}),/必须先通过/);
 assert.throws(()=>buildDirectReceiptChange({...data,selected:[{...orders[0],source:'jushuitan-settlement'}],receiptDate:''}),/实际到账日期/);
});

test('this receipt snapshots only its own uploaded vouchers and direct booking retains them in verification',()=>{
 const source=input();source.db.orders=structuredClone(orders);source.selected[0].attachments=[{name:'原销售单图片.png',url:'/api/assets/order-only.png'}];
 assert.equal(Object.hasOwn(buildReceiptApprovalRequest(source),'attachments'),false);
 const images=[{name:'本笔收款.png',url:'/api/assets/receipt-only.png'}];
 const request=buildReceiptApprovalRequest({...source,attachments:images});
 assert.deepEqual(request.attachments,images);assert.notEqual(request.attachments[0],images[0]);
 images[0].name='编辑界面后来改变.png';images.push({name:'第二次.png',url:'/api/assets/second.png'});
 assert.deepEqual(request.attachments,[{name:'本笔收款.png',url:'/api/assets/receipt-only.png'}]);
 const direct=buildDirectReceiptChange({...source,attachments:request.attachments,config:{enabled:false,required:false}});
 assert.deepEqual(direct.verification.attachments,request.attachments);assert.notEqual(direct.verification.attachments,request.attachments);
 assert.equal(Object.hasOwn(direct.data.orders[0],'attachments'),false);
 assert.equal(source.db.orders[0].paid,10);
});

test('收款审批按客户和本次合计金额组合筛选，保留原始审批列表',()=>{
  const rows=[{customer:'夜轩',amount:'1021.00',paymentDetails:[{amount:21},{amount:1000}]},
    {customer:'HelloKitty专卖店',amount:1021},{customer:'夜轩',amount:1021.01}];
  assert.deepEqual(filterReceiptApprovals(rows,' 夜 ','￥1,021.00'),[rows[0]]);
  assert.deepEqual(filterReceiptApprovals(rows,'hello',''),[rows[1]]);
  assert.deepEqual(filterReceiptApprovals(rows,'','1021'),rows.slice(0,2));
  assert.deepEqual(filterReceiptApprovals(rows,'','21'),[]);
  assert.deepEqual(filterReceiptApprovals(rows,'',''),rows);
});

test('收款审批按任一关联单号、登记人、日期区间和实际展示状态组合筛选',()=>{
  const base={customer:'夜轩',amount:126,operator:'孙瑞婷',receiptDate:'2026-12-28',
    allocations:[{orderNumber:'A123'},{orderId:'old'}],status:'APPROVED'};
  const rows=[base,{...base,booked:true},{...base,cancelPending:true},{...base,receiptDate:null}];
  const numbers=new Map([['old','N2612280006']]);
  const search=filters=>filterReceiptApprovals(rows,'夜','126',filters,numbers);
  assert.deepEqual(search({number:'n2612',operator:'瑞',from:'2026-12-28',to:'2026-12-28',status:'审批通过，入账待处理'}),[base]);
  assert.deepEqual(search({number:'123',status:'已通过并入账'}),[rows[1]]);
  assert.deepEqual(search({status:'撤回待确认'}),[rows[2]]);
  assert.deepEqual(search({to:'2026-12-27'}),[]);
  assert.deepEqual(search({from:'2026-12-29'}),[]);
  assert.deepEqual(search({operator:'其他'}),[]);
});
