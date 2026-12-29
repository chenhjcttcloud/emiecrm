import {after,before,test} from 'node:test';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import React from 'react';
import {renderToStaticMarkup} from 'react-dom/server';
import {createServer} from 'vite';
import {approvalStatus,canSubmitApproval,orderExecutionView} from '../src/feishuApprovalModel.js';
import {salesOrderFinance} from '../src/salesModel.js';

let server,OrderDetails,CreditOrderPush,ReceiptDetailDrawer;
before(async()=>{
 server=await createServer({configFile:false,root:fileURLToPath(new URL('../',import.meta.url)),
  appType:'custom',server:{middlewareMode:true,watch:null},logLevel:'error'});
 OrderDetails=(await server.ssrLoadModule('/src/OrderDetails.jsx')).default;
 CreditOrderPush=(await server.ssrLoadModule('/src/CreditOrderPush.jsx')).default;
 ReceiptDetailDrawer=(await server.ssrLoadModule('/src/ReceiptProductDetails.jsx')).ReceiptDetailDrawer;
});
after(async()=>{await server?.close()});

const order={id:'history-completed',orderNumber:'OLD-001',type:'销售订单',status:'已批准',customerId:'c1',customer:'历史客户',
 owner:'原签单人',total:100,paid:100,items:[{product:'p1',qty:1,price:100}],approvalDraft:{creditFulfillment:true},
 legacySource:{system:'legacy-feishu-crm',workflowCompleted:true,paidBaseline:100,cutoffDate:'2026-12-09',issues:['productUnverified']}};
const config={salesEnabled:true,salesCanSubmit:true};
const Badge=({children})=>React.createElement('span',null,children);
const DialogLayer=({children})=>React.createElement('div',null,children);
function details(overrides={}){
 return renderToStaticMarkup(React.createElement(OrderDetails,{order,products:[{id:'p1',name:'历史商品'}],
  customers:[{id:'c1',name:'历史客户'}],customer:{id:'c1',name:'历史客户'},revision:1,approvals:{config,records:{},busy:{}},
  api:async()=>{throw Error('渲染不应请求API')},DialogLayer,Badge,Icon:()=>null,onClose:()=>{},
  onSubmitApproval:()=>{},canCreditPush:true,onCreditPush:()=>{},canReviewHistory:true,...overrides}));
}

test('已完成历史详情显示用户确认及结清，移除补审续办和虚构推送状态',()=>{
 const html=details();
 assert.equal(approvalStatus(order,null,config),'历史流程已完成（用户确认）');
 assert.match(html,/历史已结清/);assert.match(html,/用户确认历史流程已完成/);
 assert.match(html,/未关联本系统飞书审批记录/);
 assert.doesNotMatch(html,/待核实\/补审|核对续办|尚未发起飞书审批|发起飞书审批|正式提交后推送|未提交|待发货|补齐资料并推送|飞书审批已通过|聚水潭已发货/);
});

test('按旧系统恢复的已批准订单保留回款状态，列表与详情均不要求重复补审',()=>{
 for(const completed of [true,false]){
  const collection=completed?'已回款':'待回款';
  const restored={...order,approvalDraft:undefined,paid:completed?100:0,
   legacySource:{...order.legacySource,workflowCompleted:completed,paidBaseline:completed?100:0,
    originalAppApprovalStatus:'已批准',originalCollectionStatus:collection}};
  const projected={...restored,legacySource:{system:order.legacySource.system,workflowCompleted:completed,
   originalAppApprovalStatus:'已批准',originalCollectionStatus:collection,paidBaseline:restored.paid}};
  assert.equal(approvalStatus(projected,null,config),'已批准（历史）');
  assert.equal(approvalStatus(projected,{status:'PENDING'},config),'飞书审批中');
  assert.equal(salesOrderFinance(projected).status,collection);
  assert.equal(salesOrderFinance({...projected,paid:45}).status,'部分回款');
  assert.equal(canSubmitApproval(projected,null,config),false);
  const html=details({order:restored});
  assert.match(html,/旧 CRM 已批准/);
  assert.ok(html.includes(collection));
  assert.doesNotMatch(html,/待核实\/补审|尚未发起飞书审批|发起飞书审批|飞书审批已通过/);
  assert.equal(html.includes('核对续办'),!completed);
 }
});

test('旧系统驳回单保留原回款状态说明，不显示结清、应收或新流程入口',()=>{
 for(const originalCollectionStatus of ['已驳回','待回款']){
  const rejected={...order,status:'已驳回',paid:12,legacySource:{...order.legacySource,
   originalAppApprovalStatus:'已驳回',originalCollectionStatus,paidBaseline:12,reportingExcluded:true}};
  assert.equal(approvalStatus(rejected,null,config),'已驳回（历史）');
  assert.equal(approvalStatus(rejected,{status:'PENDING'},config),'飞书审批中');
  assert.equal(canSubmitApproval(rejected,null,config),false);
  assert.equal(orderExecutionView(rejected).unpaid,0);
  assert.deepEqual(salesOrderFinance(rejected),{status:'已驳回（历史）',tone:'warning',paid:12,outstanding:0});
  const html=details({order:rejected});
  assert.match(html,/旧 CRM 已驳回/);
  assert.ok(html.includes(originalCollectionStatus));
  assert.doesNotMatch(html,/已结清|待收款|用户确认|核对续办|尚未发起飞书审批|未提交|待发货/);
 }
});

test('旧回款状态与基线不符时，标注差额待核，不把差额显示成应收或伪造已收',()=>{
 for(const [status,paid] of [['已回款',37],['已回款',111],['待回款',100],['待批准',100]]){
  const restored={...order,approvalDraft:undefined,paid,legacySource:{...order.legacySource,paidBaseline:paid,
   workflowCompleted:status==='已回款',originalAppApprovalStatus:'已批准',originalCollectionStatus:status}};
  const before=structuredClone(restored);
  const finance=salesOrderFinance(restored);
  assert.equal(finance.status,status+'（历史待核）');
  assert.equal(finance.paid,paid);
  assert.equal(finance.difference,100-paid);
  assert.equal(finance.outstanding,Math.max(0,100-paid));
  const html=details({order:restored});
  assert.match(html,/历史回款状态与金额不一致/);
  assert.match(html,paid>100?/超收差额（待核）/:/回款差额（待核）/);
  assert.ok(html.includes(Math.abs(100-paid).toFixed(2)));
  assert.doesNotMatch(html,/已结清|待收款|用户确认|发起飞书审批/);
  assert.deepEqual(restored,before);
 }
});

test('旧系统状态仅描述原始基线，实际收款和ERP执行发生变化后使用当前金额',()=>{
 const pending={...order,paid:20,legacySource:{...order.legacySource,paidBaseline:20,
  workflowCompleted:false,originalAppApprovalStatus:'已批准',originalCollectionStatus:'待回款'}};
 assert.equal(salesOrderFinance(pending).status,'待回款');
 assert.equal(salesOrderFinance({...pending,paid:40}).status,'部分回款');
 assert.equal(salesOrderFinance({...pending,paid:100}).status,'已回款');
 assert.equal(salesOrderFinance(pending,{total:20,paid:20}).status,'已回款');
 assert.equal(salesOrderFinance(pending,{total:100,paid:100},true).status,'待回款');
 assert.match(details({order:{...pending,paid:100}}),/当前金额以新系统记录为准/);
});

test('已有真实审批和ERP记录保留状态及单号，不因历史完成标记被覆盖',()=>{
 const record={status:'APPROVED',instanceCode:'native-instance',creditPush:{status:'SHIPPED',soId:'CRM-native',oId:55}};
 const html=details({approvals:{config,records:{[order.id]:record},busy:{}},
  shipment:{creditFulfillment:true,status:'SHIPPED',nativeStatus:'Sent',soId:'CRM-native',oId:55,shipments:[]}});
 assert.match(html,/飞书审批已通过/);assert.match(html,/聚水潭已发货/);assert.match(html,/CRM-native/);
 assert.match(html,/native-instance/);assert.match(html,/在飞书中查看/);
 assert.doesNotMatch(html,/核对续办|补齐资料并推送|未关联本系统飞书审批记录/);
});

test('未完成历史单仍可核对续办，完成单即使拥有写权限也不呈现推单表单',()=>{
 const unfinished={...order,status:'草稿',paid:0,legacySource:{...order.legacySource,workflowCompleted:false}};
 const html=details({order:unfinished});
 assert.match(html,/核对续办/);assert.match(html,/发起飞书审批/);
 assert.equal(renderToStaticMarkup(React.createElement(CreditOrderPush,{order,canWrite:true,onPush:()=>{}})), '');
 const ordinary={...order,legacySource:undefined};
 assert.match(renderToStaticMarkup(React.createElement(CreditOrderPush,{order:ordinary,canWrite:true,onPush:()=>{}})),/补齐资料并推送聚水潭/);
});

test('统一编号后的订单详情使用新号并保留原编号供查询追溯',()=>{
 const renumbered={...order,orderNumber:'N2608120001',previousOrderNumbers:['2026-08-00014304']};
 const before=structuredClone(renumbered);
 const html=details({order:renumbered});
 assert.match(html,/<strong>N2608120001<\/strong>/);
 assert.match(html,/<dt>原订单编号<\/dt><dd>2026-08-00014304<\/dd>/);
 assert.match(html,/历史已结清/);
 assert.deepEqual(renumbered,before);
 assert.doesNotMatch(details(),/<dt>原订单编号<\/dt>/);
});

test('收款详情显示当前业务号和流水原始订单号且不改写流水',()=>{
 const receipt={id:'r1',order:'history-completed',orderNumber:'N2608120001',recordedOrderNumber:'2026-08-00014304',
  amount:100,items:[],itemsSource:'snapshot'};
 const before=structuredClone(receipt);
 const render=value=>renderToStaticMarkup(React.createElement(ReceiptDetailDrawer,{receipt:value,DialogLayer,Icon:()=>null,onClose:()=>{}}));
 const html=render(receipt);
 assert.match(html,/<dt>订单编号<\/dt><dd>N2608120001<\/dd>/);
 assert.match(html,/<dt>流水原订单编号<\/dt><dd>2026-08-00014304<\/dd>/);
 assert.deepEqual(receipt,before);
 assert.doesNotMatch(render({...receipt,recordedOrderNumber:'N2608120001'}),/流水原订单编号/);
});
