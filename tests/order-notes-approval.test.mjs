import {after,before,test} from 'node:test';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import React from 'react';
import {renderToStaticMarkup} from 'react-dom/server';
import {createServer} from 'vite';

let server,OrderNotesApproval,useNotesApproval;
before(async()=>{
 server=await createServer({configFile:false,root:fileURLToPath(new URL('../',import.meta.url)),appType:'custom',
  server:{middlewareMode:true,watch:null,hmr:false,ws:false},logLevel:'error'});
 ({OrderNotesApproval,useNotesApproval}=await server.ssrLoadModule('/src/OrderNotesApproval.jsx'));
});
after(async()=>{await server?.close()});

const pending={id:'notes-1',status:'PENDING',instanceCode:'approval-1',requestedBy:'销售乙',signerName:'销售甲',
 reason:'客户要求补充说明',proposedNote:'更新后的内容',attachmentCount:2,canSubmit:false,
 proposedAttachments:[{url:'/api/assets/sample.png'},{url:'https://untrusted.invalid/image'}]};
const render=(record,options={})=>renderToStaticMarkup(React.createElement(OrderNotesApproval,{approval:{record,...options}}));

test('空订单关闭请求，暂无申请时仅显示权限提示',()=>{
 function Disabled(){
  const approval=useNotesApproval(()=>assert.fail('未选择订单时不发请求'),'');
  assert.equal(approval.loading,false);assert.equal(approval.canSubmit,false);
  return React.createElement(OrderNotesApproval,{approval});
 }
 assert.equal(renderToStaticMarkup(React.createElement(Disabled)),'');
 assert.equal(render({status:'NONE',canSubmit:true}),'');
 const editable=renderToStaticMarkup(React.createElement(OrderNotesApproval,{
  approval:{record:{status:'NONE',canSubmit:true,signerName:'销售甲',submitterName:'建单乙'}},editing:true}));
 assert.match(editable,/提交人（建单乙）或管理员可发起.*确认提交至飞书/);
 assert.doesNotMatch(editable,/同步备注审批|textarea/);
 const denied=render({status:'NONE',canSubmit:false,signerName:'销售甲',submitterName:'建单乙',message:'请联系订单提交人或管理员'});
 assert.match(denied,/请联系订单提交人或管理员/);assert.match(denied,/建单乙/);
 assert.doesNotMatch(denied,/同步备注审批|查看飞书审批/);
});

test('改单确认人按当前和历史记录分别展示，不把管理员操作归给原提交人',()=>{
 const confirmed={status:'CONFIRMED',applicationStatus:'APPLIED'};
 const record={...confirmed,submitterName:'建单乙',requestedBy:'管理员甲',confirmedAs:'ADMIN',history:[
  {...confirmed,id:'old',requestedBy:'建单乙',source:'SUBMITTER_CONFIRMATION'},
  {...confirmed,id:'admin',requestedBy:'管理员丙',source:'ADMIN_CONFIRMATION'},
  {...confirmed,id:'unknown',requestedBy:'未知账号'}]};
 const html=renderToStaticMarkup(React.createElement(OrderNotesApproval,{approval:{record},edit:true}));
 assert.match(html,/role="status">管理员已确认并生效/);
 assert.match(html,/提交人　建单乙.*变更发起人　管理员甲/);
 assert.match(html,/建单乙　提交人已确认并生效.*管理员丙　管理员已确认并生效.*未知账号　已确认并生效/);
});

test('备注变更可查看提议和飞书审批，展开前不加载图片且排除外部链接',()=>{
 const html=render(pending);
 assert.match(html,/备注与附件变更审批/);assert.match(html,/飞书审批中/);
 assert.match(html,/销售乙/);assert.match(html,/客户要求补充说明/);assert.match(html,/更新后的内容/);
 assert.match(html,/预览申请中的图片（1）/);assert.doesNotMatch(html,/untrusted|sample.png|正在加载图片/);
 assert.match(html,/approval-1[^>]*>查看飞书审批/);assert.match(html,/同步备注审批/);
 assert.doesNotMatch(html,/textarea|提交飞书|已通过并生效/);
 assert.doesNotMatch(render({...pending,instanceCode:'invalid/code'}),/查看飞书审批/);
});

test('仅可恢复的申请提供同步，审批通过与变更生效分别显示',()=>{
 for(const status of ['QUEUED','SUBMITTING','UNKNOWN','PENDING'])assert.match(render({...pending,status}),/同步备注审批/);
 const blocked=render({...pending,status:'APPROVED',applicationStatus:'APPLY_BLOCKED',message:'订单发生变化'});
 assert.match(blocked,/已通过，待核对/);assert.match(blocked,/订单发生变化/);assert.match(blocked,/同步备注审批/);
 const applied=render({...pending,status:'APPROVED',applicationStatus:'APPLIED',appliedAt:'2026-12-11T06:10:00Z'});
 assert.match(applied,/已通过并生效/);assert.match(applied,/2026-12-11 14:10:00/);assert.doesNotMatch(applied,/同步备注审批/);
 for(const status of ['FAILED','REJECTED','CANCELED','DELETED','STALE'])assert.doesNotMatch(render({...pending,status}),/同步备注审批/);
 const failed=render(null,{error:'无法读取申请'});
 assert.match(failed,/无法读取申请/);assert.match(failed,/重新读取备注审批/);
});
