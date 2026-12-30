import {test} from 'node:test';
import assert from 'node:assert/strict';
import {auditStatus,auditSummary,auditValue,matchesAudit} from '../src/orderAuditModel.js';

test('审批通过与执行生效分开展示',()=>{
 const status = applicationStatus=>auditStatus({stage:'DECISION',status:'APPROVED',applicationStatus});
 assert.equal(status('APPLIED'),'审批通过 · 已生效');
 assert.equal(status('AUTHORIZED'),'审批通过 · 待执行');
 assert.equal(status('APPLY_BLOCKED'),'审批通过 · 待核对，未生效');
 assert.equal(status('STALE'),'审批通过 · 已失效');
 for(const code of ['PENDING','OTHER',undefined])assert.doesNotMatch(status(code),/已生效/);
 assert.equal(auditStatus({stage:'DECISION',status:'REJECTED',applicationStatus:'NOT_APPLICABLE'}),'审批驳回');
 for (const [stage,label] of Object.entries({
   REQUESTED:'已发起申请',RETRY:'重试申请',EXECUTING:'执行中',CONFIRMED:'已生效',
   REJECTED:'执行被拒',UNKNOWN:'执行结果待核对',FAILED:'发起失败',STALE:'申请已失效'
 })) assert.equal(auditStatus({stage}),label);
});

test('聚水潭取消、CRM 作废与换单进度单独展示',()=>{
 const d={type:'JST_SHIPMENT_CHANGE',stage:'CONFIRMED',actionKind:'CANCEL'};
 assert.equal(auditStatus(d),'聚水潭发货单已取消');
 assert.equal(auditStatus({...d,crmResult:'REVIEW'}),'聚水潭已取消 · CRM 待确认作废');
 assert.equal(auditStatus({...d,crmResult:'CANCELLED'}),'聚水潭和 CRM 均已取消');
 assert.equal(auditStatus({...d,type:'ORDER_CANCELED'}),'CRM 订单已取消');
 assert.equal(auditStatus({...d,stage:'FAILED'}),'执行失败');
 assert.equal(auditStatus({...d,stage:'ABANDONED'}),'已放弃换单');
 assert.equal(auditStatus({type:'ORDER_EDIT_APPROVAL',stage:'UNKNOWN'}),'审批提交结果待核对');
 assert.equal(auditStatus({stage:'APPLICATION',applicationStatus:'AUTHORIZED'}),'待执行');
 assert.match(auditStatus({stage:'APPLICATION',applicationStatus:'REVIEWED'}),/未改订单/);
 assert.equal(auditStatus({stage:'APPLICATION',applicationStatus:'STALE'}),'已失效');
});

test('管理员代拟、管理员确认和原提交人确认分别记录，确认推送不代表已生效',()=>{
 const detail={type:'ORDER_EXECUTION_CHANGE',actionKind:'ORDER_EDIT',confirmedAs:'ADMIN_DRAFT',stage:'REQUESTED'};
 assert.equal(auditStatus(detail),'已代拟，待原提交人或管理员确认');
 assert.equal(Object.fromEntries(auditSummary(detail))['操作角色'],'管理员代拟');
 assert.equal(auditStatus({...detail,confirmedAs:'ORDER_CREATOR',stage:'EXECUTING'}),'原提交人已确认，换单处理中');
 const confirmed={...detail,confirmedAs:'ADMIN',stage:'EXECUTING',submitterName:'建单乙',operator:'管理员甲'};
 assert.equal(auditStatus(confirmed),'管理员已确认，换单处理中');
 const summary=Object.fromEntries(auditSummary(confirmed));
 assert.equal(summary['操作角色'],'管理员');
 assert.equal(summary['执行人'],'管理员甲');
 assert.equal(summary['原提交人'],'建单乙');
});

test('申请人、原提交人、执行人和审批同步账号分别检索',()=>{
 const entry={user:'飞书审批',action:'发货变更',details:{orderId:'order-abc',orderNumber:'N123',instanceCode:'X987',
   submitterName:'甲',submitterAccount:'account1',requesterDisplayName:'乙',requestedBy:'account2',
   operator:'实际操作员',reason:'特殊包装',confirmedAs:'ADMIN',requestRole:'管理员',signerName:'丙',
   stage:'DECISION',status:'APPROVED',applicationStatus:'AUTHORIZED',changes:[{field:'freight'}]}};
 const values=Object.fromEntries(auditSummary(entry.details));
 assert.equal(values['申请身份'],'管理员');
 assert.equal(values['原提交人'],'甲（account1）');
 assert.equal(values['本次申请人'],'乙（account2）');
 assert.equal(values['执行人'],'实际操作员');
 for(const term of ['飞书审批','order-ABC',' n123 ','x987','甲','乙','丙','特殊包装','待执行','运费','Account2','实际操作员','管理员'])
  assert.ok(matchesAudit(entry,term),term);
 assert.equal(matchesAudit(entry,'已生效'),false);
 assert.equal(matchesAudit({action:'创建用户'},'创建用户'),true);
 assert.equal(matchesAudit({action:'创建用户'},'管理员'),false);
 assert.deepEqual(auditSummary({}),[]);
 assert.equal(auditStatus({status:'APPROVED'}),'');
});

test('商品使用日志冻结的名称和 SKU，保留零元与历史值',()=>{
 const lines=[{product:'p1',qty:3,price:0}];
 assert.equal(auditValue('items',lines,{p1:{name:'商品甲',jstSku:'S1'}}),'商品甲（S1）　3 × ¥0');
 assert.equal(auditValue('items',lines),'p1　3 × ¥0');
 assert.equal(auditValue('attachments',[{name:'图片.png'}]),'图片.png');
 assert.notEqual(auditValue('attachments',[{name:'同名.png',reference:'abc'}]),auditValue('attachments',[{name:'同名.png',reference:'xyz'}]));
 assert.equal(auditValue('freeAmount',0),'0');
 assert.equal(auditValue('note',null),'未填写');
});
