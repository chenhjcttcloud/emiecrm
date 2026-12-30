import {after,before,test} from 'node:test';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import React from 'react';
import {renderToStaticMarkup} from 'react-dom/server';
import {createServer} from 'vite';
import {approvalResultMessage} from '../src/feishuApprovalModel.js';

let server,Difference,OrderDetails,OrderListAmount,OrderListApprovalStatus;
before(async()=>{
 server=await createServer({configFile:false,root:fileURLToPath(new URL('../',import.meta.url)),appType:'custom',server:{middlewareMode:true,watch:null,hmr:false,ws:false},logLevel:'error'});
 ({OrderListApprovalStatus}=await server.ssrLoadModule('/src/FeishuOrderApproval.jsx'));
 Difference=(await server.ssrLoadModule('/src/JushuitanExternalDifference.jsx')).default;
 ({default:OrderDetails,OrderListAmount}=await server.ssrLoadModule('/src/OrderDetails.jsx'));
});
after(async()=>{await server?.close()});

const order={id:'N2612110001',type:'销售订单',status:'已批准',total:1000,paid:0,customer:'客户',note:'原业务备注',items:[{product:'p1',qty:10,price:100}],
 approvalDraft:{creditFulfillment:true,recipientName:'原收货人',recipientPhone:'13800000000',recipientAddress:'原地址'}};
const change={id:'difference-1',fingerprint:'fp',kind:'CONTENT',coreChanged:true,canSubmitForOrder:true,status:'BLOCKED',creditApprovalEligible:true,
 detectedAt:'2026-12-11T00:00:00Z',difference:20,blockedReasons:['旧现金保护提示'],before:{pay_amount:1000,freight:0},after:{pay_amount:1020,freight:20}};
const shipment={orderId:order.id,status:'ACCEPTED',creditFulfillment:true,editVersion:'edit-v1',externalDifference:change};
const api=async()=>{throw Error('静态渲染不应发起API')};
const renderDifference=record=>renderToStaticMarkup(React.createElement(Difference,{order,record,canWrite:true,canSettle:true,canRequestExternalApproval:true,paymentMethods:['银行转账'],api,onUpdate:()=>{}}));
const originalApproval={status:'APPROVED',instanceCode:'original-native-instance'};
const modification={status:'APPROVED',applicationStatus:'REVIEW',instanceCode:'modified-native-instance',serialNumber:'202612110009',
 approvedAt:'2026-12-11T06:10:00Z',total:1020,message:'聚水潭原单已取消。应收暂未变更，请核对。'};
const listAmount=shipment=>renderToStaticMarkup(React.createElement(OrderListAmount,{order,shipment}));
const listStatus=(record,shipment,source=order)=>renderToStaticMarkup(React.createElement(OrderListApprovalStatus,{
 order:source,record,shipment,Badge:({children,tone})=>React.createElement('span',{className:tone},children)}));
const approved='<span class="order-approved">已批准</span>';
const changing='<span class="order-changing">变更审批中</span>';
const review='<span class="order-review">变更待核对</span>';
const renderDetails=(record,shipment,source=order)=>renderToStaticMarkup(React.createElement(OrderDetails,{order:source,products:[{id:'p1',name:'商品'}],shipment,
 approvals:{records:{[order.id]:record},busy:{},config:{}},api,
 DialogLayer:({children})=>React.createElement('div',null,children),Badge:({children})=>React.createElement('span',null,children),Icon:()=>null,onClose:()=>{}}));

test('原订单的客户运费和商品金额分别展示，变更后仅用执行金额计算待收',()=>{
 const source={...order,freight:12.35,total:1012.35,paid:100};
 const initial=renderDetails(originalApproval,undefined,source);
 assert.match(initial,/商品金额 ¥1,000\.00/);
 assert.match(initial,/运费 ¥12\.35/);
 assert.match(initial,/<dt>订单总额<\/dt><dd>¥1,012\.35<\/dd>/);
 assert.match(initial,/<dt>待收款<\/dt><dd>¥912\.35<\/dd>/);
 const changed=renderDetails(originalApproval,{creditFulfillment:true,effectiveOrder:{total:1020,freight:20}},source);
 assert.match(changed,/运费 ¥20\.00/);
 assert.match(changed,/<dt>待收款<\/dt><dd>¥920\.00<\/dd>/);
});

test('飞书修改已批待核对时列表只显示生效金额，详情保留修改金额和核对原因',()=>{
 const record={...originalApproval,nativeModification:modification};
 const cancelled={...shipment,status:'CANCELLED',externalDifference:{...change,creditApprovalEligible:false,
   creditApprovalMessage:'订单已有出库或取消记录',blockedReasons:['聚水潭订单已取消']}};
 const amount=listAmount(cancelled),html=renderDetails(record,cancelled);
 assert.match(html,/聚水潭订单已修改 · 需人工核对/);
 assert.doesNotMatch(html,/待飞书变更审批|审批通过后调整应收|预览变更审批/);
 assert.equal(amount,'¥ 1000');assert.equal(listStatus(record,cancelled),review);
 assert.match(html,/<dt>订单总额<\/dt><dd>¥1,000\.00<\/dd>/);
 assert.match(html,/<dt>待收款<\/dt><dd>¥1,000\.00<\/dd>/);
 assert.match(html,/<dt>修改后金额<\/dt><dd>¥1,020\.00<\/dd>/);
 assert.match(html,/已通过 · 待核对/);assert.match(html,/202612110009/);assert.match(html,/2026-12-11 14:10:00/);
 assert.match(html,/original-native-instance/);assert.match(html,/modified-native-instance[^>]*>查看修改审批/);
 assert.equal(html.split('应收暂未变更').length,2);
 assert.equal(approvalResultMessage(record),modification.message);
});

test('未核实的飞书修改金额和链接不显示为零或误导用户',()=>{
 const record={...originalApproval,nativeModification:{...modification,total:null,instanceCode:'invalid/code',message:''}};
 const amount=listAmount(),html=renderDetails(record);
 assert.equal(amount,'¥ 1000');assert.equal(listStatus(record),review);
 assert.match(html,/<dt>修改后金额<\/dt><dd>—<\/dd>/);assert.match(html,/应收暂未变更/);
 assert.doesNotMatch(html,/查看修改审批/);
 assert.equal(listAmount(),'¥ 1000');
 assert.equal(approvalResultMessage(originalApproval),'飞书审批已通过');
 assert.doesNotMatch(renderDetails(originalApproval),/飞书修改审批|修改后金额/);
});

test('已采纳的修改以执行金额为主，待核对的新修改不覆盖已生效金额',()=>{
 const applied={...shipment,externalDifference:undefined,effectiveOrder:{total:1020,freight:20}};
 const record={...originalApproval,nativeModification:{...modification,applicationStatus:'MATCHED',message:'已核对并同步。'}};
 const amount=listAmount(applied),html=renderDetails(record,applied);
 assert.equal(amount,'¥1,020.00');assert.equal(listStatus(record,applied),approved);
 assert.match(html,/已通过 · 执行金额一致/);assert.doesNotMatch(html,/应收暂未变更|已自动同步/);
 assert.equal(approvalResultMessage(record),'已核对并同步。');
 assert.equal(listStatus({...record,nativeModification:{...modification,total:1040}},applied),review);
});

test('飞书修改自动同步后显示原审批和当前执行金额，实收仍取实际入账',()=>{
 const record={...originalApproval,nativeModification:{...modification,applicationStatus:'APPLIED',message:''}};
 const applied={...shipment,externalDifference:undefined,effectiveOrder:{total:1020,paid:1020,freight:20}};
 const amount=listAmount(applied),html=renderDetails(record,applied,{...order,paid:300});
 assert.equal(amount,'¥1,020.00');assert.equal(listStatus(record,applied),approved);
 assert.match(html,/<dt>订单总额<\/dt><dd>¥1,020\.00<\/dd>/);
 assert.match(html,/<dt>已收款<\/dt><dd>¥300\.00<\/dd>/);
 assert.match(html,/<dt>待收款<\/dt><dd>¥720\.00<\/dd>/);
 assert.match(html,/当前执行金额.*原审批金额为 ¥1,000\.00/);
 assert.match(html,/已通过 · 已自动同步/);assert.match(html,/实收不变/);
 assert.match(html,/original-native-instance/);assert.match(html,/modified-native-instance[^>]*>查看修改审批/);
 assert.doesNotMatch(html,/待核对|预览变更审批|执行金额一致/);
 assert.match(approvalResultMessage(record),/已自动同步/);
});

test('飞书修改已获批且正在核对聚水潭时，列表保留上一笔执行金额和已批准状态',()=>{
 const record={...originalApproval,nativeModification:{...modification,applicationStatus:'SYNCING',message:''}};
 const prior={...shipment,externalDifference:undefined,effectiveOrder:{total:1010,paid:1010,freight:10}};
 const amount=listAmount(prior),html=renderDetails(record,prior);
 assert.equal(amount,'¥1,010.00');assert.equal(listStatus(record,prior),approved);
 assert.match(html,/已通过 · 正在核对聚水潭/);
 assert.match(html,/<dt>待收款<\/dt><dd>¥1,010\.00<\/dd>/);
 assert.doesNotMatch(html,/已自动同步|执行金额一致/);
 assert.match(approvalResultMessage(record),/正在核对聚水潭订单，应收暂未变更/);
});

test('需退款时展示后台核对原因，未通过或未知状态不显示自动同步',()=>{
 const reason='变更后金额小于已收款，请先核对退款。';
 const record={...originalApproval,nativeModification:{...modification,total:250,message:reason}};
 const html=renderDetails(record,undefined,{...order,paid:300});
 assert.ok(html.includes(reason));assert.equal(approvalResultMessage(record),reason);
 assert.match(html,/<dt>待收款<\/dt><dd>¥700\.00<\/dd>/);
 for(const change of [{status:'PENDING',applicationStatus:'APPLIED'},{status:'APPROVED',applicationStatus:'UNKNOWN'}]){
  const pending={...originalApproval,nativeModification:{...modification,...change}};
  assert.equal(listAmount(),'¥ 1000');
  assert.doesNotMatch(renderDetails(pending),/飞书修改审批|已自动同步/);
 }
});

test('账期销售可以单独提交变更审批，旧现金确认与补收退款入口隐藏',()=>{
 const html=renderDifference(shipment);
 assert.match(html,/预览变更审批/);assert.match(html,/审批通过后调整应收，实收保持不变/);
 assert.doesNotMatch(html,/旧现金保护提示|核准变更，进入差额处理|实际补收\/退款金额|确认变更并同步到CRM/);
 const readonly=renderToStaticMarkup(React.createElement(Difference,{order,record:shipment,api,canRequestExternalApproval:false}));
 assert.doesNotMatch(readonly,/>预览变更审批<|>重新预览变更审批</);
});

test('出库后仅变更发货备注也要求独立审批，未授权人员能看到建单人',()=>{
 const remark={...change,approvalMode:'REMARK_ONLY',coreChanged:false,difference:0,signerName:'销售甲',submitterName:'建单乙',
   before:{remark:'原备注'},after:{remark:'更新备注'}};
 const shipped={...shipment,status:'SHIPPED',externalDifference:remark};
 const html=renderDifference(shipped);
 assert.match(html,/data-external-approval="" tabindex="-1"/i);
 assert.match(html,/data-external-difference="" tabindex="-1"/i);
 assert.match(html,/原备注.*更新备注/);
 assert.match(html,/仅同步发货备注/);
 assert.match(html,/变更原因 \*/);
 assert.match(html,/disabled="">预览变更审批<\/button>/);
 assert.doesNotMatch(html,/确认变更并同步到CRM|审批通过后调整应收|核对原因|实际补收|金额差额/);
 const denied=renderDifference({...shipped,externalDifference:{...remark,canSubmitForOrder:false}});
 assert.match(denied,/请联系订单提交人（建单乙）或管理员.*审批人在飞书处理/);
 assert.doesNotMatch(denied,/预览变更审批|<textarea/);
 const blocked=renderDifference({...shipped,externalDifference:{...remark,isOrderSubmitter:true,canSubmitForOrder:false}});
 assert.match(blocked,/你是订单提交人.*飞书账号绑定/);
 assert.doesNotMatch(blocked,/请联系订单提交人|预览变更审批|<textarea/);
 const missing=renderDifference({...shipped,externalDifference:{...remark,canSubmitForOrder:false,submitterName:null}});
 assert.match(missing,/未找到可核实的建单记录/);
 assert.doesNotMatch(missing,/请联系签单人|预览变更审批|<textarea/);
});

test('已出库的数量金额差异只供核对，审批通过后仍保留原金额及待跟进提示',()=>{
 const modified={...change,approvalMode:'REVIEW_ONLY',
   before:{items:[{sku_id:'A',qty:10,price:100,amount:1000}],pay_amount:1000},
   after:{items:[{sku_id:'A',qty:8,price:110,amount:880}],pay_amount:880},difference:-120};
 const shipped={...shipment,status:'SHIPPED',externalDifference:modified};
 const html=renderDifference(shipped);
 assert.match(html,/待飞书核对审批/);assert.match(html,/审批通过后仍需人工跟进/);
 assert.match(html,/10 件 × ¥100.*8 件 × ¥110/);
 assert.match(html,/预览核对审批/);
 assert.doesNotMatch(html,/更新当前执行|审批通过后调整应收|实际退款|确认变更并同步到CRM|核准变更|预览变更审批/);
 const reviewed={...shipped,externalApproval:{id:'approved-review',changeId:modified.id,fingerprint:modified.fingerprint,
  status:'APPROVED',applicationStatus:'REVIEWED',approvalMode:'REVIEW_ONLY',requestedBy:'业务甲',instanceCode:'review-instance'}};
 const result=renderDifference(reviewed);
 assert.match(result,/已审批，待跟进/);assert.match(result,/业务甲/);assert.match(result,/review-instance/);
 assert.doesNotMatch(result,/提交飞书|同步到 CRM|待飞书核对审批|更新当前执行|审批通过后调整应收/);
 assert.match(listStatus(originalApproval,reviewed),/已审批，待跟进/);
 assert.match(listStatus(originalApproval,{externalApproval:{status:'APPROVED',applicationStatus:'REVIEWED'}}),/已审批，待跟进/);
 assert.equal(listAmount(reviewed),'¥ 1000');
 const next=renderDifference({...reviewed,externalDifference:{...change,id:'new-id',fingerprint:'new-fp',approvalMode:'REMARK_ONLY',coreChanged:false}});
 assert.match(next,/待飞书变更审批/);assert.match(next,/>预览变更审批</);
 assert.match(next,/历史变更审批（1）.*已审批，待跟进.*review-instance/);
 assert.doesNotMatch(next,/待飞书核对审批|>同步变更审批</);
});

test('历史飞书核对流程保留，未发货状态和零差额不授权直接换品',()=>{
 const line={sku_id:'before',qty:'8',price:'239',amount:'1912'};
 const modified={...change,approvalMode:'REVIEW_ONLY',difference:'0',before:{items:[line],pay_amount:'1912'},
  after:{items:[{...line,sku_id:'after'}],pay_amount:'1912'}};
 const pending={...shipment,externalDifference:modified,lastExternalObservation:{outbounds:[{status:'OuterConfirming'}]}};
 const html=renderDifference(pending);
 assert.match(html,/外部确认中.*仓库是否已发货/);
 assert.match(html,/填写核对说明/);
 assert.match(html,/预览核对审批/);
 assert.doesNotMatch(html,/订单已出库|>确认变更<|审批通过后调整应收/);
 const readonly=renderToStaticMarkup(React.createElement(Difference,{order,record:pending,api,onUpdate:()=>{}}));
 assert.doesNotMatch(readonly,/填写核对说明|预览核对审批|重新核对聚水潭|变更有误/);
 const valid=renderDifference({...shipment,externalDifference:{...modified,approvalMode:'EXECUTION'}});
 assert.match(valid,/应收、实收均不变/);
 assert.match(valid,/>确认变更</);
 assert.doesNotMatch(valid,/审批通过后调整应收/);
});

test('聚水潭直接确认由订单提交人或管理员处理，账期、全款与有出库单的场景不发起变更审批',()=>{
 const direct={...change,approvalMode:'JST_CONFIRM',submitterName:'建单乙',isOrderSubmitter:true};
 for(const creditFulfillment of [false,true]){
  const pending={...shipment,creditFulfillment,externalDifference:direct};
  const html=renderDifference(pending);
  assert.match(html,/待订单提交人或管理员确认/);
  assert.match(html,/确认后按聚水潭更新当前执行明细和应收，实收不变/);
  assert.match(html,/应收差额 ¥ 20\.00/);
  assert.match(html,/>确认聚水潭变更</);
  assert.match(html,/变更有误.*重新核对聚水潭/);
  assert.doesNotMatch(html,/飞书|预览|textarea|旧现金保护提示|实际补收|核对原因/);
  const manager=renderDifference({...pending,externalDifference:{...direct,isOrderSubmitter:false,canSubmitForOrder:true}});
  assert.match(manager,/>确认聚水潭变更</);
  assert.doesNotMatch(manager,/你是订单提交人|请联系订单提交人/);
  const other=renderDifference({...pending,externalDifference:{...direct,isOrderSubmitter:false,canSubmitForOrder:false}});
  assert.match(other,/请联系订单提交人（建单乙）或管理员确认变更/);
  assert.doesNotMatch(other,/确认聚水潭变更|飞书|预览|textarea/);
  const readonly=renderToStaticMarkup(React.createElement(Difference,{order,record:pending,api,onUpdate:()=>{}}));
  assert.doesNotMatch(readonly,/确认聚水潭变更|飞书|预览|重新核对聚水潭|变更有误/);
  for(const field of ['id','fingerprint'])assert.doesNotMatch(
   renderDifference({...pending,externalDifference:{...direct,[field]:''}}),/确认聚水潭变更/);
  assert.doesNotMatch(renderDifference({...pending,editVersion:null}),/确认聚水潭变更/);
  const checking=renderDifference({...pending,lastExternalObservation:{outbounds:[{status:'OuterConfirming'}]}});
  assert.match(checking,/出库明细.*一致.*外部确认中.*不会标记发货/);
  assert.doesNotMatch(checking,/本单已发货|本单部分发货/);
  assert.match(renderDifference({...pending,status:'SHIPPED'}),/本单已发货/);
  assert.match(renderDifference({...pending,status:'PARTIAL'}),/本单部分发货/);
 }
});

test('聚水潭超收或冲突只显示服务端原因及核对入口，不能确认或送审',()=>{
 for(const message of ['变更后应收小于已收款，请先处理超收。','已有其他申请处理中，请先核实。']){
  const html=renderDifference({...shipment,externalDifference:{...change,approvalMode:'JST_REVIEW',
   creditApprovalEligible:false,creditApprovalMessage:message}});
  assert.ok(html.includes(message));
  assert.match(html,/变更有误.*重新核对聚水潭/);
  assert.doesNotMatch(html,/飞书|预览|textarea|确认聚水潭变更|旧现金保护提示|>确认变更</);
 }
});

test('当前执行和聚水潭确认记录匹配才显示确认人及时间，仅有历史审批时不显示待办',()=>{
 const marker={source:'JUSHUITAN_CONFIRMED',status:'CONFIRMED',changeId:change.id};
 const confirmed={...change,status:'CONFIRMED',approval:marker,confirmedBy:'建单乙',confirmedAt:'2026-12-11T06:10:00Z'};
 const applied={...shipment,externalDifference:undefined,executionApproval:marker,externalChanges:[confirmed],
  effectiveOrder:{total:1020,paid:0,items:[{product:'p2',qty:10,price:102}]},
  externalApprovalHistory:[{id:'prior',status:'CANCELED',instanceCode:'previous-approval'}]};
 const html=renderDifference(applied);
 assert.match(html,/已按聚水潭同步.*确认人.*建单乙.*2026-12-11 14:10:00/);
 assert.match(html,/保留原审批和实际收款记录.*无需重复审批/);
 assert.match(html,/查看本次变更.*变更前.*当次聚水潭记录/);
 assert.match(html,/历史变更审批（1）.*已撤回.*previous-approval/);
 assert.match(html,/聚水潭外部变更记录（1）/);
 assert.doesNotMatch(html,/聚水潭当前|需人工核对|待提交|预览|确认聚水潭变更|同步变更审批/);
 assert.equal(listStatus(originalApproval,applied),approved);
 assert.equal(listAmount(applied),'¥1,020.00');
 assert.match(renderDetails(originalApproval,applied),/当前执行明细.*p2.*对比原审批商品明细/);
 for(const invalid of [
  {executionApproval:{...marker,source:'FEISHU_EXTERNAL_CHANGE'}},
  {executionApproval:{...marker,status:'APPROVED'}},
  {executionApproval:{...marker,changeId:'different'}},
  {externalChanges:[{...confirmed,status:'RESOLVED'}]},
  {externalChanges:[{...confirmed,approval:{source:'FEISHU_EXTERNAL_CHANGE'}}]},
  {externalDifference:{...change,approvalMode:'JST_REVIEW'}}
 ])assert.doesNotMatch(renderDifference({...applied,...invalid}),/已按聚水潭同步/);
});

test('待审批显示独立实例和同步入口，不呈现重复提交按钮',()=>{
 const html=renderDifference({...shipment,externalApproval:{id:'approval-1',status:'PENDING',applicationStatus:'PENDING',instanceCode:'change-native-instance'}});
 assert.match(html,/聚水潭变更飞书审批/);assert.match(html,/同步变更审批/);assert.match(html,/change-native-instance/);
 assert.doesNotMatch(html,/>预览变更审批<|>重新预览变更审批</);
});

test('发货详情申请复用审批面板，执行指令发出与执行结果分开显示',()=>{
 const action={id:'action',approvalMode:'SHIPMENT_ACTION',actionLabel:'变更收件信息',
  instanceCode:'action-1',status:'APPROVED',applicationStatus:'AUTHORIZED'};
 const ready={...shipment,externalDifference:undefined,externalApproval:action};
 const html=renderDifference(ready);
 assert.match(listStatus(originalApproval,ready),/已审批，待执行/);
 assert.match(html,/已审批，待执行.*变更收件信息.*发货详情/);
 assert.doesNotMatch(html,/更新当前执行商品|预览变更审批|确认变更并同步到CRM/);
 const sent=renderDifference({...ready,externalApproval:{...action,applicationStatus:'APPLIED',appliedAt:'2026-12-11T06:10:00Z'}});
 assert.match(sent,/已发出执行指令.*执行结果以后续聚水潭同步为准/);
 assert.doesNotMatch(sent,/已通过并同步到 CRM|同步到 CRM/);
 const active=renderDifference({...shipment,externalApproval:{...action,status:'PENDING',applicationStatus:'PENDING'}});
 assert.match(active,/同步变更审批/);
 assert.doesNotMatch(active,/预览变更审批|<textarea/);
 const superseded=renderDifference({...shipment,externalApproval:action});
 assert.match(superseded,/>预览变更审批</);
 assert.match(superseded,/历史变更审批（1）.*变更收件信息.*审批内容已被后续修改替代/);
 assert.doesNotMatch(superseded,/已审批，待执行/);
});

test('全款差异先走飞书，匹配当前差异的授权才能确认或登记差额',()=>{
 const full={...shipment,creditFulfillment:false,externalDifference:{...change,approvalMode:'FULL_PAYMENT',status:'PENDING',blockedReasons:[]}};
 const authorized={...full,externalApproval:{status:'APPROVED',applicationStatus:'AUTHORIZED',approvalMode:'FULL_PAYMENT',
  changeId:change.id,fingerprint:change.fingerprint}};
 const confirmActions=/实际补收\/退款金额|确认差额已处理并同步到CRM|核准变更，进入差额处理|确认变更并同步到CRM|核对原因/;
 assert.match(renderDifference(full),/预览变更审批/);
 assert.doesNotMatch(renderDifference(full),confirmActions);
 for(const mismatch of [{status:'PENDING'},{applicationStatus:'REVIEWED'},{changeId:'other'},
  {fingerprint:'other'},{approvalMode:'REVIEW_ONLY'}]){
  assert.doesNotMatch(renderDifference({...full,externalApproval:{...authorized.externalApproval,...mismatch}}),confirmActions);
 }
 for(const mismatch of [{creditApprovalEligible:false},{status:'BLOCKED'},{approvalMode:'REMARK_ONLY'}]){
  assert.doesNotMatch(renderDifference({...authorized,externalDifference:{...full.externalDifference,...mismatch}}),confirmActions);
 }
 assert.match(renderDifference(authorized),/核准变更，进入差额处理/);
 assert.match(listStatus(originalApproval,authorized),/已审批，待确认/);
 const awaiting={...authorized,externalDifference:{...full.externalDifference,status:'AWAITING_FUNDS'}};
 const html=renderDifference(awaiting);
 assert.match(html,/实际补收\/退款金额/);assert.match(html,/确认差额已处理并同步到CRM/);
 assert.doesNotMatch(html,/预览变更审批/);
 assert.doesNotMatch(renderDetails(originalApproval,awaiting),confirmActions);
 assert.match(renderDifference({...authorized,externalDifference:{...full.externalDifference,difference:0}}),/确认变更并同步到CRM/);
});

test('全款出库后备注与核对模式均不显示直接确认',()=>{
 for(const approvalMode of ['REMARK_ONLY','REVIEW_ONLY']){
  const full={...shipment,creditFulfillment:false,status:'SHIPPED',externalDifference:{...change,approvalMode,status:'PENDING'}};
  const html=renderDifference(full);
  assert.match(html,approvalMode==='REMARK_ONLY'?/预览变更审批/:/预览核对审批/);
  assert.doesNotMatch(html,/核对原因|核准变更，进入差额处理|实际补收\/退款金额|确认变更并同步到CRM/);
 }
});

test('审批应用后的详情同时显示1020应收、0实收、20运费和新旧收货人',()=>{
 const original=structuredClone(order);
 const applied={...shipment,externalDifference:undefined,externalApproval:{id:'approval-1',status:'APPROVED',applicationStatus:'APPLIED',instanceCode:'change-native-instance'},
  effectiveOrder:{total:1020,paid:1020,freight:20,freeAmount:0,note:'变更后业务备注',items:[{product:'p1',qty:5,price:200}],
   approvalDraft:{recipientName:'新收货人',recipientPhone:'13900000000',recipientAddress:'新地址'}}};
 const html=renderDetails(originalApproval,applied);
 assert.equal(listAmount(applied),'¥1,020.00');assert.equal(listStatus(originalApproval,applied),approved);
 assert.match(html,/<dt>订单总额<\/dt><dd>¥1,020\.00<\/dd>/);
 assert.match(html,/<dt>已收款<\/dt><dd>¥0\.00<\/dd>/);
 assert.match(html,/<dt>待收款<\/dt><dd>¥1,020\.00<\/dd>/);
 assert.match(html,/商品金额 ¥1,000\.00/);assert.match(html,/运费 ¥20\.00/);
 assert.match(html,/当前执行明细/);assert.match(html,/<td>5<\/td>/);
 assert.match(html,/<summary>对比原审批商品明细<\/summary>.*原审批商品明细.*<td>10<\/td>/);
 assert.match(html,/原审批收货信息/);assert.match(html,/原收货人/);assert.match(html,/实际发货收货信息/);assert.match(html,/新收货人/);
 assert.match(html,/original-native-instance/);assert.match(html,/change-native-instance/);assert.match(html,/已通过并同步到 CRM/);
 assert.match(html,/CRM 订单备注/);assert.match(html,/原业务备注/);assert.match(html,/当前发货备注/);assert.match(html,/变更后业务备注/);
 const shipped=renderDetails(originalApproval,{...applied,request:{remark:'出库后核准的发货备注'}});
 assert.match(shipped,/出库后核准的发货备注/);assert.doesNotMatch(shipped,/变更后业务备注/);
 assert.deepEqual(order,original);
});

test('新修改申请独立显示审批中，保留上次执行金额与两次修改审批',()=>{
 const pending={status:'PENDING',instanceCode:'pending-id',submittedAt:'2026-12-12T06:10:00Z',serialNumber:'202612110009'};
 const record={...originalApproval,nativeModificationPending:pending};
 assert.equal(listStatus(originalApproval),approved);
 assert.equal(listStatus(undefined),approved);
 assert.equal(listStatus(record),changing);
 assert.equal(listAmount(),'¥ 1000');
 assert.match(approvalResultMessage(record),/变更审批中/);
 const prior={effectiveOrder:{total:1020,items:order.items}};
 const both={...record,nativeModification:{...modification,applicationStatus:'APPLIED',message:''}};
 assert.equal(listStatus(both,prior),changing);
 assert.equal(listAmount(prior),'¥1,020.00');
 const html=renderDetails(both,prior);
 assert.match(html,/变更审批中.*2026-12-12 14:10:00.*仍按当前执行金额计算/);
 assert.match(html,/pending-id[^>]*>查看进行中的审批/);
 assert.match(html,/上次已通过的修改.*已通过 · 已自动同步.*modified-native-instance/);
 assert.doesNotMatch(html,/对比原审批商品明细/);
 assert.equal(listStatus({...both,nativeModificationPending:undefined},prior),approved);
});

test('只展示当前差异对应的变更状态，过期审批不遮挡新差异',()=>{
 const external=(status,applicationStatus='PENDING',extra={})=>({...shipment,
  externalApproval:{status,applicationStatus,changeId:change.id,fingerprint:change.fingerprint,...extra}});
 for(const status of ['PENDING','QUEUED','SUBMITTING'])assert.equal(listStatus(originalApproval,external(status)),changing);
 for(const status of ['UNKNOWN','FAILED','REJECTED','CANCELED'])assert.equal(listStatus(originalApproval,external(status)),review);
 assert.equal(listStatus(originalApproval,shipment),review);
 assert.equal(listStatus(originalApproval,external('PENDING','STALE')),review);
 assert.equal(listStatus(originalApproval,external('PENDING','PENDING',{changeId:'old'})),review);
 assert.equal(listStatus(originalApproval,external('PENDING','PENDING',{fingerprint:'old'})),review);
 assert.equal(listStatus(originalApproval,external('APPROVED','APPLY_BLOCKED')),review);
 assert.equal(listStatus(originalApproval,external('APPROVED','PENDING')),approved);
 assert.equal(listStatus(originalApproval,external('APPROVED','APPLIED')),review);
 assert.equal(listStatus(originalApproval,{externalApproval:{status:'APPROVED',applicationStatus:'APPLIED'}}),approved);
});

test('原始审批、取消、历史单、退税和预收款沿用原状态',()=>{
 const pending={...originalApproval,nativeModificationPending:{status:'PENDING'}};
 assert.match(listStatus({...pending,status:'PENDING'},shipment),/>飞书审批中</);
 assert.match(listStatus({...pending,status:'REJECTED'},shipment),/>飞书审批已驳回</);
 assert.match(listStatus({...pending,cancelPending:true},shipment),/>取消待确认</);
 assert.match(listStatus(pending,shipment,{...order,status:'已取消'}),/>已取消</);
 assert.match(listStatus(undefined,shipment,{...order,status:'草稿'}),/>草稿</);
 assert.match(listStatus(undefined,shipment,{...order,legacySource:{system:'legacy-feishu-crm',workflowCompleted:true}}),/>历史流程已完成/);
 for(const props of [{type:'预收款订单'},{taxDeclaration:true},{source:'jushuitan-settlement'}])
  assert.match(listStatus(pending,shipment,{...order,...props}),/>飞书审批已通过</);
});

test('超收待财务核对在列表可点击，保留订单原有审批状态',()=>{
 const flagged={...shipment,externalDifference:{present:true,financeReview:true}};
 const status=renderToStaticMarkup(React.createElement(OrderListApprovalStatus,{order,record:originalApproval,shipment:flagged,
  Badge:({children})=>React.createElement('span',null,children),onReview:()=>{}}));
 assert.match(status,/aria-label="超收待财务核对，查看订单 N2612110001 的变更详情"/);
 assert.match(status,/class="order-review-trigger"/);
 assert.equal(listStatus(originalApproval,undefined),approved);
});

test('日结和月结补录在列表简写已批准，保留其他审批状态和完整审批结果',()=>{
 for(const cycle of ['day','month']){
  const sale={...order,source:'jushuitan-settlement',settlement:{cycle}};
  const record={status:'APPROVED'};
  assert.equal(listStatus(record,null,sale),listStatus(record,null,order));
  assert.match(listStatus(record,null,sale),/>已批准</);
  assert.match(listStatus({...record,status:'PENDING'},null,sale),/>飞书审批中</);
  assert.match(listStatus(record,null,{...sale,status:'已取消'}),/>已取消</);
  assert.equal(approvalResultMessage(record),'飞书审批已通过');
 }
});
