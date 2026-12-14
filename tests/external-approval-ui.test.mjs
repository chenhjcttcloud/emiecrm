import {after,before,test} from 'node:test';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import React from 'react';
import {renderToStaticMarkup} from 'react-dom/server';
import {createServer} from 'vite';

let server,Difference,OrderDetails;
before(async()=>{
 server=await createServer({configFile:false,root:fileURLToPath(new URL('../',import.meta.url)),appType:'custom',server:{middlewareMode:true,watch:null,hmr:false},logLevel:'error'});
 Difference=(await server.ssrLoadModule('/src/JushuitanExternalDifference.jsx')).default;
 OrderDetails=(await server.ssrLoadModule('/src/OrderDetails.jsx')).default;
});
after(async()=>{await server?.close()});

const order={id:'N2612110001',type:'销售订单',status:'已批准',total:1000,paid:0,customer:'客户',note:'原业务备注',items:[{product:'p1',qty:10,price:100}],
 approvalDraft:{creditFulfillment:true,recipientName:'原收货人',recipientPhone:'13800000000',recipientAddress:'原地址'}};
const change={id:'difference-1',fingerprint:'fp',kind:'CONTENT',coreChanged:true,status:'BLOCKED',creditApprovalEligible:true,
 detectedAt:'2026-12-11T00:00:00Z',difference:20,blockedReasons:['旧现金保护提示'],before:{pay_amount:1000,freight:0},after:{pay_amount:1020,freight:20}};
const shipment={orderId:order.id,status:'ACCEPTED',creditFulfillment:true,editVersion:'edit-v1',externalDifference:change};
const api=async()=>{throw Error('静态渲染不应发起API')};
const renderDifference=record=>renderToStaticMarkup(React.createElement(Difference,{order,record,canWrite:true,canSettle:true,canRequestExternalApproval:true,paymentMethods:['银行转账'],api,onUpdate:()=>{}}));

test('账期销售可以单独提交变更审批，旧现金确认与补收退款入口隐藏',()=>{
 const html=renderDifference(shipment);
 assert.match(html,/提交飞书变更审批/);assert.match(html,/审批通过后调整应收，实收保持不变/);
 assert.doesNotMatch(html,/旧现金保护提示|核准变更，进入差额处理|实际补收\/退款金额|确认变更并同步到CRM/);
 const readonly=renderToStaticMarkup(React.createElement(Difference,{order,record:shipment,api,canRequestExternalApproval:false}));
 assert.doesNotMatch(readonly,/>提交飞书变更审批<|>重新提交飞书变更审批</);
});

test('待审批显示独立实例和同步入口，不呈现重复提交按钮',()=>{
 const html=renderDifference({...shipment,externalApproval:{id:'approval-1',status:'PENDING',applicationStatus:'PENDING',instanceCode:'change-native-instance'}});
 assert.match(html,/聚水潭变更飞书审批/);assert.match(html,/同步变更审批/);assert.match(html,/change-native-instance/);
 assert.doesNotMatch(html,/>提交飞书变更审批<|>重新提交飞书变更审批</);
});

test('原全款外部变更继续显示现金差额处理',()=>{
 const html=renderDifference({...shipment,creditFulfillment:false,externalDifference:{...change,status:'AWAITING_FUNDS',creditApprovalEligible:false,blockedReasons:[]}});
 assert.match(html,/实际补收\/退款金额/);assert.match(html,/确认差额已处理并同步到CRM/);
 assert.doesNotMatch(html,/聚水潭变更飞书审批|提交飞书变更审批/);
});

test('审批应用后的详情同时显示1020应收、0实收、20运费和新旧收货人',()=>{
 const original=structuredClone(order);
 const applied={...shipment,externalDifference:undefined,externalApproval:{id:'approval-1',status:'APPROVED',applicationStatus:'APPLIED',instanceCode:'change-native-instance'},
  effectiveOrder:{total:1020,paid:1020,freight:20,freeAmount:0,note:'变更后业务备注',items:[{product:'p1',qty:5,price:200}],
   approvalDraft:{recipientName:'新收货人',recipientPhone:'13900000000',recipientAddress:'新地址'}}};
 const html=renderToStaticMarkup(React.createElement(OrderDetails,{order,products:[{id:'p1',name:'商品'}],shipment:applied,
  approvals:{records:{[order.id]:{status:'APPROVED',instanceCode:'original-native-instance'}},busy:{},config:{}},api,
  DialogLayer:({children})=>React.createElement('div',null,children),Badge:({children})=>React.createElement('span',null,children),Icon:()=>null,onClose:()=>{}}));
 assert.match(html,/<dt>订单总额<\/dt><dd>¥1,020\.00<\/dd>/);
 assert.match(html,/<dt>已收款<\/dt><dd>¥0\.00<\/dd>/);
 assert.match(html,/<dt>待收款<\/dt><dd>¥1,020\.00<\/dd>/);
 assert.match(html,/商品金额 ¥1,000\.00/);assert.match(html,/运费 ¥20\.00/);
 assert.match(html,/当前执行明细/);assert.match(html,/<td>5<\/td>/);
 assert.match(html,/原审批收货信息/);assert.match(html,/原收货人/);assert.match(html,/实际发货收货信息/);assert.match(html,/新收货人/);
 assert.match(html,/original-native-instance/);assert.match(html,/change-native-instance/);assert.match(html,/已通过并同步到 CRM/);
 assert.match(html,/原订单备注/);assert.match(html,/原业务备注/);assert.match(html,/当前执行备注/);assert.match(html,/变更后业务备注/);
 assert.deepEqual(order,original);
});
