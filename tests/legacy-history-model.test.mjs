import {test} from 'node:test';
import assert from 'node:assert/strict';
import {isCompletedLegacyOrder,isLegacyOrder,legacyOrderView,legacyCellText,legacyRecordValue,legacyHistoryColumns,legacyHistoryQuery,legacyReviewBody,legacyMappingProducts,legacyOwnerAccounts} from '../src/legacyHistoryModel.js';
import {approvalStatus,canSubmitApproval,canCancelOrder,canDeleteOrder,creditPushView,orderExecutionView,submissionProblem,isLegacyApprovedSettlement,activeBusinessOrders,visibleBusinessOrders} from '../src/feishuApprovalModel.js';
import {resolveWorkspacePage} from '../src/workspaceNavigation.js';

const historic={id:'legacy-order',type:'销售订单',status:'草稿',paid:80,legacySource:{system:'legacy-feishu-crm',recordId:'source-record',paidBaseline:'12.345',cutoffDate:'2026-12-09',issues:['待核实'],reportingExcluded:true}};
const config={salesEnabled:true,salesCanSubmit:true};

test('历史识别使用明确来源，已收基线保持导入值而非后续paid',()=>{
 assert.equal(isLegacyOrder(historic),true);assert.equal(isLegacyOrder({...historic,legacySource:{system:'another'}}),false);
 const before=legacyOrderView(historic),after=legacyOrderView({...historic,paid:900});
 assert.equal(before.baseline,after.baseline);assert.equal(before.cutoffDate,'2026-12-09');assert.equal(before.issueCount,1);assert.equal(before.reportingExcluded,true);
 assert.match(before.baseline,/12\.345/);
 assert.equal(legacyOrderView({...historic,legacySource:{system:'legacy-feishu-crm'}}).baseline,'待核实');
 assert.equal(legacyOrderView({}),null);
});

test('历史状态不伪装飞书批准，真实新审批仍按原入口流转',()=>{
 assert.equal(approvalStatus({...historic,status:'已批准'},null,config),'历史单据，待核实/补审');
 assert.equal(approvalStatus(historic,{status:'APPROVED'},config),'飞书审批已通过');
 assert.equal(approvalStatus({...historic,status:'已取消'},null,config),'已取消');
 assert.equal(isLegacyApprovedSettlement({...historic,source:'jushuitan-settlement',status:'已批准'},null),false);
 assert.equal(canSubmitApproval(historic,null,config),true);
 assert.equal(approvalStatus({type:'销售订单',status:'已批准'},null,config),'已批准');
});

test('历史完成只接受明确旧系统来源与布尔true',()=>{
 assert.equal(isCompletedLegacyOrder(null),false);
 for(const workflowCompleted of [undefined,false,'true',1])
  assert.equal(isCompletedLegacyOrder({...historic,legacySource:{...historic.legacySource,workflowCompleted}}),false);
 assert.equal(isCompletedLegacyOrder({...historic,legacySource:{...historic.legacySource,workflowCompleted:true}}),true);
 assert.equal(isCompletedLegacyOrder({...historic,legacySource:{system:'another',workflowCompleted:true}}),false);
});

test('用户确认完成历史单不再补审或操作，但保留真实审批与原金额',()=>{
 const completed={...historic,total:100,paid:100,legacySource:{...historic.legacySource,workflowCompleted:true}};
 const before=structuredClone(completed);
 assert.equal(approvalStatus(completed,null,config),'历史流程已完成（用户确认）');
 assert.equal(approvalStatus(completed,{status:'REJECTED'},config),'飞书审批已驳回');
 assert.equal(approvalStatus(completed,{status:'APPROVED'},config),'飞书审批已通过');
 assert.equal(canSubmitApproval(completed,null,config),false);
 assert.equal(canSubmitApproval(completed,{status:'FAILED',retryVersion:'old'},config),false);
 assert.equal(canCancelOrder({...completed,paid:0},null,null),false);
 assert.equal(canDeleteOrder({...completed,paid:0},null,null),false);
 assert.equal(submissionProblem(null,completed,'network'), '');
 assert.deepEqual(orderExecutionView(completed,null),{total:100,paid:100,effective:false,executionItems:false,items:[],unpaid:0});
 assert.deepEqual(completed,before);
});

test('完成历史单不凭草稿伪造ERP待推送，已有聚水潭记录继续显示',()=>{
 const completed={...historic,status:'已批准',approvalDraft:{creditFulfillment:true},legacySource:{...historic.legacySource,workflowCompleted:true}};
 assert.equal(creditPushView(completed,null,null),null);
 const actual=creditPushView(completed,{status:'APPROVED',creditPush:{status:'SHIPPED',soId:'native-order',oId:12}},
  {creditFulfillment:true,status:'SHIPPED',nativeStatus:'Sent',soId:'native-order',oId:12});
 assert.equal(actual.label,'聚水潭已发货');assert.equal(actual.soId,'native-order');assert.equal(actual.oId,12);
 assert.match(actual.message,/仅表示已发货/);
});

test('历史页保留业务读取权限边界',()=>{
 assert.equal(resolveWorkspacePage('legacy-history',['business.read']),'legacy-history');
 assert.equal(resolveWorkspacePage('legacy-history',['system.manage']),'sys-users');
 assert.equal(resolveWorkspacePage('legacy-history',[]),'dashboard-sales');
});

test('显式待核实历史单仍在列表中，但不进入订单页经营总额',()=>{
 const ordinary={id:'ordinary',status:'草稿'},confirmed={...historic,id:'confirmed',legacySource:{...historic.legacySource,reportingExcluded:false}};
 const rows=[historic,ordinary,confirmed];
 assert.equal(visibleBusinessOrders(rows).length,3);
 assert.deepEqual(activeBusinessOrders(rows).map(order=>order.id),['ordinary','confirmed']);
});

test('分页查询有界，中文查询与来源ID作为参数编码',()=>{
 const q=new URLSearchParams(legacyHistoryQuery({tableId:'table&other=1',page:-2,pageSize:500,q:' 客户甲 '}));
 assert.equal(q.get('tableId'),'table&other=1');assert.equal(q.get('page'),'1');assert.equal(q.get('pageSize'),'100');assert.equal(q.get('q'),'客户甲');
 assert.equal(new URLSearchParams(legacyHistoryQuery({page:'invalid',pageSize:'invalid'})).get('pageSize'),'20');
});

test('默认来源视图不展开人员内部字段、附件token或任意原始对象',()=>{
 const person={name:'测试人员',userId:'private-user-id',avatarUrl:'secret-avatar',token:'secret-token'};
 assert.equal(legacyCellText({users:[person]},{type:11}),'测试人员');
 assert.equal(legacyCellText(JSON.stringify({users:[person]}),{type:11}),'测试人员');
 assert.equal(legacyCellText('ou_secret',{type:11}),'人员信息已保存');
 assert.equal(legacyCellText([{file_token:'secret'}],{type:17}),'1 个附件');
 assert.equal(legacyCellText('private-token',{name:'分享口令'}),'已隐藏');
 assert.equal(legacyCellText({secret:'do-not-render'}),'来源内容已保存');
 assert.equal(legacyCellText('12.34567',{type:2}),'12.34567');
 assert.equal(legacyCellText(0),'0');assert.equal(legacyCellText(null),'—');
 const row={values:{名称:'业务值',fieldId:'字段ID值'},originalRecord:{person}};
 assert.equal(legacyRecordValue(row,{name:'名称',id:'fieldId'}),'业务值');assert.equal(legacyRecordValue(row,{name:'其他',id:'fieldId'}),'字段ID值');
 assert.equal(legacyRecordValue({originalRecord:{value:'private'}},{name:'value'}),null);
});

test('来源列兼容真实字符串列头和字段对象，中文名优先并保留ID回退与零值',()=>{
 const fields=[{id:'field-person',name:'创建人',type:11},{id:'field-amount',name:'金额原值',type:2}];
 const stringColumns=legacyHistoryColumns(['创建人','金额原值']);
 assert.deepEqual(stringColumns,[{id:'创建人',name:'创建人'},{id:'金额原值',name:'金额原值'}]);
 assert.deepEqual(legacyHistoryColumns(['创建人','金额原值'],fields),fields);
 assert.deepEqual(legacyHistoryColumns(fields),fields);
 assert.deepEqual(legacyHistoryColumns([],['创建人','金额原值']),stringColumns);
 assert.deepEqual(legacyHistoryColumns([],fields),fields);
 assert.deepEqual(legacyHistoryColumns([],[]),[]);
 const row={values:{创建人:JSON.stringify({users:[{name:'测试人员',userId:'RAW-PERSON-ID',token:'RAW-TOKEN'}]}),金额原值:'12.34567','field-amount':999}};
 for(const columns of [stringColumns,legacyHistoryColumns(fields)]){
  assert.equal(legacyCellText(legacyRecordValue(row,columns[0]),columns[0]),'测试人员');
  assert.equal(legacyRecordValue(row,columns[1]),'12.34567');
 }
 assert.equal(legacyRecordValue(row,'金额原值'),'12.34567');
 assert.equal(legacyRecordValue({values:{'field-amount':0}},fields[1]),0);
 assert.equal(legacyRecordValue({values:{金额原值:false}},'金额原值'),false);
});

const products=[{id:'sku',source:'jushuitan',enabled:true,jstSku:'TEST-SKU'},
 {id:'disabled',source:'jushuitan',enabled:false,jstSku:'DISABLED'},
 {id:'archive',source:'jushuitan',enabled:true,historicalOnly:true,jstSku:'ARCHIVE'},
 {id:'old',source:'legacy-feishu-crm',enabled:true,jstSku:'OLD'}];
const context={customers:[{id:'customer'}],products,itemCount:1};
test('核对请求默认不作事实确认，且不复制金额、数量或客户端策略字段',()=>{
 assert.deepEqual(legacyMappingProducts(products).map(p=>p.id),['sku']);
 const body=legacyReviewBody({revision:4,customerId:'customer',mappings:{0:'sku'},evidence:' 已核对原始客户商品对应资料 ',approvalReady:true,qty:999,paidBaseline:999},context);
 assert.deepEqual(body,{revision:4,customerId:'customer',items:[{index:0,productId:'sku'}],evidence:'已核对原始客户商品对应资料',independentOrderConfirmed:false,noPreviousShipmentConfirmed:false,noExistingErpOrderConfirmed:false});
 const explicit=legacyReviewBody({revision:4,evidence:'已明确确认原始业务单据依据',independentOrderConfirmed:true,noPreviousShipmentConfirmed:'true',noExistingErpOrderConfirmed:true},context);
 assert.equal(explicit.independentOrderConfirmed,true);assert.equal(explicit.noPreviousShipmentConfirmed,false);assert.equal(explicit.noExistingErpOrderConfirmed,true);
});

test('无依据、无有效版本、跨行或失效SKU映射不能生成核对请求',()=>{
 for(const draft of [{revision:null,evidence:'已核对原始业务单据依据'}, {revision:4,evidence:'太短'},
  {revision:4,evidence:'已核对原始业务单据依据',customerId:'missing'},
  {revision:4,evidence:'已核对原始业务单据依据',mappings:{1:'sku'}},
  ...['disabled','archive','old','missing'].map(id=>({revision:4,evidence:'已核对原始业务单据依据',mappings:{0:id}}))]){
  assert.throws(()=>legacyReviewBody(draft,context));
 }
});

test('续办账号须启用且绑定飞书，仅负责人变更不捏造核实事实或改历史签单人',()=>{
 const users=[{name:'enabled',status:'启用',openId:'ou_test'},{name:'user-id-bound',status:'启用',openId:'',feishuUserId:'u_test'},
  {name:'disabled',status:'停用',openId:'ou_old'},{name:'unbound',status:'启用'}];
 assert.deepEqual(legacyOwnerAccounts(users).map(user=>user.name),['enabled','user-id-bound']);
 const args={revision:5,ownerAccount:'enabled',customerId:'customer',owner:'forged-history-owner'};
 assert.deepEqual(legacyReviewBody(args,{...context,users,originalCustomerId:'customer'}),{revision:5,ownerAccount:'enabled'});
 assert.deepEqual(legacyReviewBody({...args,customerId:'unresolved-source-customer'},{...context,users,originalCustomerId:'unresolved-source-customer'}),{revision:5,ownerAccount:'enabled'});
 assert.throws(()=>legacyReviewBody({...args,ownerAccount:'disabled'},{...context,users,originalCustomerId:'customer'}));
 assert.throws(()=>legacyReviewBody({...args,independentOrderConfirmed:true},{...context,users,originalCustomerId:'customer'}),/至少10字/);
 assert.throws(()=>legacyReviewBody({...args,customerId:'changed-customer'},{...context,users,originalCustomerId:'customer'}));
});
