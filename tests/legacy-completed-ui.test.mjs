import {after,before,test} from 'node:test';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import React from 'react';
import {renderToStaticMarkup} from 'react-dom/server';
import {createServer} from 'vite';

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
 assert.match(html,/历史已结清/);assert.match(html,/用户确认历史流程已完成/);
 assert.match(html,/未关联本系统飞书审批记录/);
 assert.doesNotMatch(html,/待核实\/补审|核对续办|尚未发起飞书审批|发起飞书审批|正式提交后推送|未提交|待发货|补齐资料并推送|飞书审批已通过|聚水潭已发货/);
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
