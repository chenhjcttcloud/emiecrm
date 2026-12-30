// Full order workspace with a synthetic API and all non-local requests blocked.
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {createServer} from 'vite';
import {fixtureEditorContext} from './order-editor-fixture.mjs';

const {chromium}=await import(process.env.PLAYWRIGHT_MODULE||'playwright-core');
const order=id=>({id,type:'销售订单',status:'已批准',customerId:'c1',customer:'合成客户',owner:'销售甲',
 total:100,paid:0,items:[{product:'p1',qty:1,price:100}],note:'原备注',attachments:[],
 approvalDraft:{creditFulfillment:true},created:'2026-12-16 09:00:00',updated:'2026-12-16 09:00:00'});
const state={revision:1,orders:[order('notes-order'),order('shipped-order'),order('other-order'),order('ready-order')],
 customers:[{id:'c1',name:'合成客户',owner:'销售甲'}],products:[{id:'p1',name:'合成商品',price:100}]};
state.orders[0].attachments=[{name:'客户原图.png',url:'/api/assets/original.png'}];
state.orders[2].attachments=Array.from({length:4},(_,i)=>({name:'多图'+i+'.png',url:'/api/assets/original.png'}));
const approvals=state.orders.map(row=>({orderId:row.id,status:'APPROVED',instanceCode:'original-'+row.id}));
const shipment={orderId:'shipped-order',soId:'simulated',oId:123,status:'SHIPPED',creditFulfillment:true,editVersion:'v1',
 externalDifference:{id:'d1',kind:'CONTENT',fingerprint:'fingerprint1',coreChanged:true,creditApprovalEligible:true,
  approvalMode:'REVIEW_ONLY',canSubmitForOrder:true,signerName:'销售甲',submitterName:'建单乙',difference:100,
  detectedAt:'2026-12-16T01:00:00Z',before:{pay_amount:100},after:{pay_amount:200}}};
const ready={orderId:'ready-order',soId:'simulated-ready',oId:124,status:'ACCEPTED',creditFulfillment:true,editVersion:'v2',
 canSubmitForOrder:true,signerName:'销售甲',submitterName:'建单乙',request:{receiver_name:'客户甲',receiver_mobile:'13800000000',
 receiver_state:'浙江省',receiver_city:'杭州市',receiver_district:'西湖区',receiver_address:'测试路1号',shop_id:1,wms_co_id:2,remark:'原发货备注',items:[{sku_id:'sku-1'}]}};
const actionPath='jst/orders/ready-order/external/approval';
const editPath='orders/ready-order/edit-confirmation';
let editPlan = null, editError = null;
const recheckPath='jst/orders/ready-order/sync',recheckResults=[];
const confirmationPath='jst/orders/ready-order/external/confirm',confirmationResults=[];
const draftSummary={status:'NONE',canSubmit:true,signerName:'销售甲',submitterName:'建单乙'};
let notes=draftSummary;
let flowReads=0;
const notesPath='orders/notes-order/notes-approval',changePath='jst/orders/shipped-order/external/approval';
const responses={
 status:{setup:true,loginRequired:true,testMode:true},'auth/feishu/config':{enabled:false},
 me:{name:'sales',role:'销售',displayName:'销售甲',permissions:['business.read','business.write','order.approve']},
 state,'feishu/approvals':approvals,'feishu/approvals/config':{enabled:true,canSubmit:true,salesEnabled:true},
 'feishu/receipt-approvals/config':{enabled:false},'tax-transfers/config':{enabled:false},
 'jst/config':{configured:true,changesEnabled:true,environment:'sandbox',uploadsEnabled:false},'jst/shipments':[shipment,ready],
 'jst/credit-shipping-options':{enabled:false,mode:'CREDIT',shops:[],warehouses:[]}
};
const writes=[],errors=[];
const server=await createServer({configFile:false,envFile:false,logLevel:'error',
 server:{host:'127.0.0.1',port:0,hmr:false,ws:false,watch:null}});
let browser;
try{
 await server.listen();
 const origin=new URL(server.resolvedUrls.local[0]).origin;
 browser=await chromium.launch({headless:true,executablePath:process.env.UI_BROWSER_EXECUTABLE});
 const page=await browser.newPage({serviceWorkers:'block',viewport:{width:1440,height:1000}});
 const original=Buffer.from(await page.evaluate(()=>{
  const canvas=document.createElement('canvas');
  canvas.width=1200;canvas.height=1600;
  return canvas.toDataURL().split(',')[1];
 }),'base64');
 page.setDefaultTimeout(6500);
 page.on('pageerror',error=>errors.push(error.message));
 await page.addInitScript(()=>sessionStorage.setItem('crm-token','local-fixture'));
 await page.route('**/*',route=>{
  const req=route.request(),url=new URL(req.url());
  if(url.origin!==origin)return route.abort();
  if(!url.pathname.startsWith('/api/'))return route.continue();
  const path=url.pathname.slice(5),send=json=>route.fulfill({json});
  if(req.method()==='GET'){
   if(path==='assets/original.png'){
    if(req.headers().authorization!=='Bearer local-fixture'||url.search)errors.push('附件鉴权异常');
    return route.fulfill({contentType:'image/png',body:original});
   }
   if(path==='jst/shops'&&!responses.me.permissions.includes('order.approve'))errors.push('普通业务账号请求审批人店铺');
   if(path==='jst/warehouses')return send([{id:'2',name:'合成仓库'},{id:'3',name:'合成备用仓'}]);
   if(path==='jst/warehouse-products')return send({warehouseId:url.searchParams.get('warehouseId'),items:[{skuId:'sku-1',qty:20},{skuId:'sku-2',qty:8}]});
   if(path===editPath)return send({canSubmit:true,canConfirm:true,submitterName:'建单乙',
     environment:'sandbox',mode:ready.creditFulfillment?'CREDIT':'AMEND',cancelled:ready.status==='CANCELLED',willPush:true,
     soId:ready.soId,warehouseId:ready.request.wms_co_id,baseOrderEtag:fixtureEditorContext(state,{orderId:ready.orderId}).orderEtag,
     version:'edit-version',currentOrder:state.orders[3],...editPlan});
   if(path==='orders/shipped-order/edit-confirmation')return send({canSubmit:false,blockedReason:'订单已有出库记录，请联系仓库核对'});
   if(path==='orders/editor-context'){
    const orderId=url.searchParams.get('orderId')||undefined;
    return send(fixtureEditorContext(state,{orderId,approval:approvals.find(a=>a.orderId===orderId),shipment:orderId===ready.orderId?ready:shipment}));
   }
   if(path==='orders/list'){
    const rows=structuredClone(state.orders);
    if(notes.status==='PENDING')rows[0].notesApproval='备注变更审批中';
    if(notes.applicationStatus==='APPLIED')rows[0].notesApproval='备注变更已生效';
    return send({displayOnly:true,revision:state.revision,rows,total:rows.length,page:1,pageSize:15,options:{},
     summary:{orderCount:rows.length,pendingCount:0,total:'400.00'},
     shipments:{[shipment.orderId]:{...shipment,externalDifference:{present:true}},
      [ready.orderId]:ready.externalDifference?{...ready,externalDifference:{present:true}}:ready}});
   }
   if(path===notesPath)return send(notes);
   if(path===notesPath+'/flow'){
    flowReads++;
    if(flowReads===2)return route.fulfill({status:503,json:{error:'模拟节点刷新失败'}});
    const pending=notes.status==='PENDING';
    return send({status:notes.status,previewStatus:pending?'PARTIAL':'NOT_APPLICABLE',nodes:[
     {id:'original',name:'销售复核',status:'APPROVED',tasks:[{id:'prior',name:'复核同事',status:'APPROVED'}]},
     {id:'supervisor',name:'主管审批',status:notes.status,tasks:[{id:'current',name:flowReads===1?'主管甲':'主管乙',status:notes.status}]},
     ...(pending?[{id:'next',name:'财务审批',status:'UPCOMING',tasks:[{id:'upcoming',name:'财务丙',status:'UPCOMING'}]}]:[])
    ]});
   }
   if(path==='orders/other-order/notes-approval')return send({...draftSummary,canSubmit:false,
    signerName:'销售乙',submitterName:'建单丙',message:'请联系订单提交人或管理员'});
   if(path.endsWith('/notes-approval'))return send(draftSummary);
   if(path.endsWith('/flow'))return send({nodes:[],timeline:[]});
   if(path.endsWith('/revisions'))return send({rows:[],canReopen:false});
   if(path.endsWith('/history'))return send({entries:[]});
   return send(responses[path]??[]);
  }
  const body=req.postDataJSON();
  writes.push({path,body});
  if(path==='jst/orders/ready-order/cancel-sale'){
   state.orders[3].status='已取消';
   return send({...ready,status:'CANCELLED',nativeStatus:'Cancelled',change:{crmResult:'CANCELLED'}});
  }
  if(req.method()==='POST'&&path===confirmationPath&&confirmationResults.length){
   const next=confirmationResults.shift();
   if(next.error)return route.fulfill({status:409,json:next});
   const change=ready.externalDifference;
   const marker={source:'JUSHUITAN_CONFIRMED',status:'CONFIRMED',changeId:change.id};
   ready.executionApproval=marker;
   ready.externalChanges=[...(ready.externalChanges||[]),{...change,status:'CONFIRMED',approval:marker,
    confirmedBy:responses.me.displayName,confirmedAt:'2026-12-16T05:10:00Z'}];
   ready.effectiveOrder=next;
   Object.assign(ready.request,change.after);
   delete ready.externalDifference;
   return send(ready);
  }
  if(req.method()==='POST'&&path===recheckPath&&recheckResults.length){
   const next=recheckResults.shift();
   if(next?.syncError)return send({...ready,externalReadVerified:false,syncError:next.syncError});
   ready.editVersion=next?'v3':'v4';
   if(next)ready.externalDifference=next;
   else delete ready.externalDifference;
   return send({...ready,externalReadVerified:true});
  }
  if(path===notesPath){
   if(writes.length===1)return route.fulfill({status:503,json:{error:'模拟提交超时'}});
   notes={...draftSummary,id:'notes1',instanceCode:'test-notes',status:'PENDING',canSubmit:false,reason:body.reason,
    proposedNote:body.note,attachmentCount:body.attachments.length};
   return send(notes);
  }
  if(path===notesPath+'/sync'){
   notes={...notes,status:'APPROVED',applicationStatus:'APPLIED',canSubmit:true};
   state.orders[0].note=notes.proposedNote;state.orders[0].attachments=[];state.revision++;
   return send(notes);
  }
  if(path===changePath+'/submit'){
   shipment.externalApproval={id:'approval1',status:'PENDING',applicationStatus:'PENDING',instanceCode:'test-review',
    approvalMode:'REVIEW_ONLY',changeId:body.id,fingerprint:body.fingerprint,reason:body.reason};
   return send(shipment);
  }
  if(path===changePath+'/sync'){
   shipment.externalApproval={...shipment.externalApproval,status:'APPROVED',applicationStatus:'REVIEWED'};
   return send(shipment);
  }
  if(path===editPath){
   if(editError){const error=editError;editError=null;return route.fulfill({status:503,json:{error}})}
   if(body.intent==='DRAFT'){
    editPlan={proposalId:'proposal-1',requestedBy:'管理员乙',reason:body.reason,proposedOrder:{items:body.items,freight:body.freight,total:215}};
    state.orders[3].editDraftBy='manager';
    return send({status:'DRAFT'});
   }
   delete state.orders[3].editDraftBy;
   editPlan=null;
   return send({status:ready.creditFulfillment?'CONFIRMED':'AWAITING_FUNDS'});
  }
  if(path==='jst/orders/ready-order/amend/continue'){
   ready.amendment.status='COMPLETE';
   return send(ready);
  }
  if(path===actionPath+'/shipment'){
   ready.externalApproval={id:'action1',approvalMode:'SHIPMENT_ACTION',actionLabel:'变更发货备注',
    instanceCode:'test-shipment',status:'PENDING',applicationStatus:'PENDING',reason:body.reason};
   return send(ready);
  }
  if(path===actionPath+'/sync'&&ready.externalApproval?.approvalMode==='ORDER_EDIT'){
   Object.assign(ready.externalApproval,{status:'APPROVED',applicationStatus:'APPLY_BLOCKED',applicationMessage:'请先核对聚水潭商品与金额'});
   return send(ready);
  }
  if(path===actionPath+'/sync'){
   ready.externalApproval={...ready.externalApproval,status:'APPROVED',applicationStatus:'AUTHORIZED'};
   return send(ready);
  }
  if(path===actionPath+'/execute'){
   ready.externalApproval={...ready.externalApproval,applicationStatus:'APPLIED'};
   return send(ready);
  }
  errors.push('非预期写入 '+path);
  return route.abort();
 });
 const button=(root,name)=>root.getByRole('button',{name,exact:true});
 const preview=page.getByRole('dialog',{name:'确认变更审批'});
 const edit=page.getByRole('dialog',{name:'修改订单',exact:true});
 const editPreview=page.getByRole('dialog',{name:'确认修改订单',exact:true});
 const draftPreview=page.getByRole('dialog',{name:'确认保存修改方案',exact:true});
 const checkEdit=button(edit,'核对修改内容');
 const confirm=button(preview,'确认提交飞书审批');
 async function checkPreview(trigger,expected,cancel='返回修改'){
  const before=writes.length;
  await trigger.click();
  await preview.waitFor();
  const text=await preview.textContent();
  for(const phrase of ['签单人','销售甲',...expected])assert(text.includes(phrase),phrase+' missing in '+text);
  assert.equal(writes.length,before,'预览不发送请求');
  if(cancel==='Escape')await page.keyboard.press(cancel);
  else await button(preview,cancel).click();
  await preview.waitFor({state:'detached'});
  assert.equal(writes.length,before,'取消预览不发送请求');
 }
 const openAction=async(id,label)=>{
  await button(page,'订单 '+id+' 的操作').click();
  await button(page.getByRole('group',{name:'订单操作',exact:true}),label).click();
 };
 const form=page.getByRole('dialog',{name:'订单与收款表单',exact:true});
 const details=page.getByRole('dialog',{name:'订单详情',exact:true});
 const reviewBadge=id=>button(page,'变更待核对，查看订单 '+id+' 的变更详情');
 async function checkAttachment(root,download=false){
  const thumb=root.getByRole('img',{name:'客户原图.png'});
  const url=await thumb.getAttribute('src');
  assert.match(url,/^blob:/);
  await thumb.click();
  const viewer=page.getByRole('dialog',{name:'原图预览'});
  const image=viewer.getByRole('img',{name:'客户原图.png'});
  await image.evaluate(img=>img.decode());
  assert.equal(await image.getAttribute('src'),url);
  const fit=await image.boundingBox();
  assert(fit.height>500&&fit.height<=1000);
  await button(viewer,'放大').click();
  assert((await image.boundingBox()).height>fit.height);
  await image.click();
  assert.equal((await image.boundingBox()).height,fit.height);
  if(download){
   const [file]=await Promise.all([page.waitForEvent('download'),viewer.getByRole('link',{name:'下载原图'}).click()]);
   assert.equal(file.suggestedFilename(),'客户原图.png');
   assert.deepEqual(await readFile(await file.path()),original);
  }
  await page.keyboard.press('Escape');
  await viewer.waitFor({state:'detached'});
  assert(await thumb.isVisible());
  assert.equal(page.context().pages().length,1);
  assert.equal(writes.length,0);
 }
 await page.goto(origin+'/#sales-orders');
 await checkAttachment(page.locator('.sales-orders-table'),true);
 const lastImage=page.locator('.sales-orders-table').getByRole('img',{name:'多图3.png'});
 await lastImage.click();
 const multiViewer=page.getByRole('dialog',{name:'原图预览'});
 await multiViewer.getByRole('img',{name:'多图3.png'}).waitFor();
 await button(multiViewer,'关闭').click();
 await button(page,'查看订单 notes-order').click();
 await checkAttachment(details);
 await page.keyboard.press('Escape');
 await details.waitFor({state:'detached'});
 await openAction('notes-order','修改备注和附件');
 await checkAttachment(form);
 await form.getByText(/提交人（建单乙）/).waitFor();
 const submit=button(form,'预览变更审批');
 await form.getByLabel(/变更原因/).fill('未改内容');
 await submit.click();
 await form.getByText(/请先修改备注或附件/).waitFor();
 assert.equal(await preview.count(),0,'内容未修改不提交');
 await form.getByLabel(/变更原因/).fill('');
 await form.getByLabel('修改后备注',{exact:true}).fill('客户指定新备注');
 await button(form,'删除附件 客户原图.png').click();
 await submit.click();
 assert.equal(writes.length,0,'原因必填');
 await form.getByLabel(/变更原因/).fill('  客户补充要求  ');
 await checkPreview(submit,['原备注','客户指定新备注','客户原图.png','0 张','客户补充要求','保留原审批'],'Escape');
 assert.equal(await form.getByLabel('修改后备注',{exact:true}).inputValue(),'客户指定新备注');
 assert.equal(await form.getByLabel(/变更原因/).inputValue(),'  客户补充要求  ');
 assert.equal(await button(form,'删除附件 客户原图.png').count(),0);
 await submit.click();
 await confirm.click();
 const retry=button(form,'重试本次提交');
 await checkPreview(retry,['沿用上次的申请编号和内容','客户指定新备注','客户补充要求']);
 await retry.click();
 await confirm.click();
 await form.waitFor({state:'detached'});
 assert.deepEqual(writes[0],writes[1],'网络异常后沿用原申请');
 const {requestId,...body}=writes[0].body;
 assert.ok(requestId);
 assert.deepEqual(body,{confirmed:true,note:'客户指定新备注',reason:'客户补充要求',attachments:[],
  baseOrderEtag:fixtureEditorContext(state,{orderId:'notes-order'}).orderEtag});
 assert.equal(state.orders[0].note,'原备注');
 await button(page,'备注变更审批中').waitFor();
 await openAction('notes-order','变更审批');
 await details.locator('[data-notes-approval]:focus').waitFor();
 await details.getByText(/申请备注.*客户指定新备注/).waitFor();
 await details.getByText('原备注',{exact:true}).waitFor();
 const notesPanel=details.locator('[data-notes-approval]');
 assert.equal(flowReads,0,'未展开审批人时不读取节点');
 await button(notesPanel,'查看审批人').click();
 await notesPanel.getByText('当前办理人 主管甲',{exact:true}).waitFor();
 const nodes=notesPanel.getByRole('list',{name:'备注与附件变更审批节点'});
 assert.match(await nodes.textContent(),/销售复核已通过.*主管审批审批中.*财务审批待审批/);
 await notesPanel.getByText(/暂未返回完整的后续节点/).waitFor();
 await button(notesPanel,'刷新审批人').click();
 await notesPanel.getByRole('alert').filter({hasText:'模拟节点刷新失败'}).waitFor();
 assert.equal(await nodes.count(),0,'读取失败时不展示过期节点');
 await button(notesPanel,'刷新审批人').click();
 await notesPanel.getByText('当前办理人 主管乙',{exact:true}).waitFor();
 await button(details,'同步备注审批').click();
 await details.getByText('已通过并生效').waitFor();
 await details.getByText('客户指定新备注',{exact:true}).waitFor();
 await nodes.locator('[data-status="APPROVED"]').filter({hasText:'主管审批'}).waitFor();
 assert.equal(await notesPanel.getByText('当前办理人').count(),0);
 assert.equal(flowReads,4,'展开时审批终态变化才自动更新节点');
 await button(details,'关闭订单详情').click();
 await details.waitFor({state:'detached'});
 await button(page,'备注变更已生效').click();
 await details.locator('[data-notes-approval]:focus').waitFor();
 await button(notesPanel,'查看审批人').waitFor();
 assert.equal(flowReads,4,'重新打开详情时保持折叠');
 await button(details,'关闭订单详情').click();
 await details.waitFor({state:'detached'});
 await openAction('other-order','修改备注和附件');
 await form.getByText(/提交人.*建单丙/).waitFor();
 assert(await form.getByLabel('修改后备注',{exact:true}).isDisabled());
 assert(await submit.isDisabled());
 await button(form,'取消').click();
 await form.waitFor({state:'detached'});
 await openAction('shipped-order','变更审批');
 await details.locator('[data-external-difference]:focus').waitFor();
 const panel=details.locator('[data-external-approval]');
 const review=button(panel,'预览核对审批');
 assert(await review.isDisabled());
 await panel.getByLabel(/变更原因/).fill('已出库，核对差异');
 await panel.getByText(/订单提交人（建单乙）或管理员可核对/).waitFor();
 await details.getByText('建单乙',{exact:true}).waitFor();
 await checkPreview(review,['提交人','建单乙','100','200','已出库，核对差异','仍需人工跟进','出库记录保持不变']);
 assert.equal(await panel.getByLabel(/变更原因/).inputValue(),'已出库，核对差异');
 await review.click();
 await confirm.click();
 await panel.getByText('审批中',{exact:true}).waitFor();
 assert.equal(await review.count(),0);
 await button(panel,'同步变更审批').click();
 await panel.getByText('已审批，待跟进',{exact:true}).waitFor();
 assert.equal(await review.count(),0);
 assert.deepEqual(writes.map(item=>item.path),[notesPath,notesPath,notesPath+'/sync',changePath+'/submit',changePath+'/sync']);
 assert.deepEqual(writes[3].body,{confirmed:true,id:'d1',fingerprint:'fingerprint1',version:'v1',reason:'已出库，核对差异'});
 assert.equal(state.orders[1].total,100);
 await button(details,'关闭订单详情').click();
 await details.waitFor({state:'detached'});
 await openAction('ready-order','发货详情');
 const shipping=page.getByRole('dialog',{name:'提交发货与物流进度'});
 await button(shipping,'取消销售订单并同步聚水潭').click();
 await shipping.getByLabel(/变更原因/).fill('用户取消订单');
 const cancelPreview=page.getByRole('dialog',{name:'确认取消销售订单'});
 await button(shipping,'核对取消信息').click();
 await cancelPreview.waitFor();
 assert.match(await cancelPreview.textContent(),/无需审批/);
 assert.equal(await button(cancelPreview,'确认提交飞书审批').count(),0);
 await button(cancelPreview,'返回修改').click();
 assert.equal(writes.length,5);
 await button(shipping,'放弃变更').click();
 await button(shipping,'变更发货备注').click();
 await shipping.getByLabel(/新的发货备注/).fill('贴防碎标签');
 const request=button(shipping,'预览变更审批');
 assert(await request.isDisabled());
 assert.equal(writes.length,5,'发货变更同样需要手动填写原因');
 await shipping.getByLabel(/变更原因/).fill('客户要求加固');
 await checkPreview(request,['原发货备注','贴防碎标签','客户要求加固','发货详情中执行']);
 assert.equal(await shipping.getByLabel(/新的发货备注/).inputValue(),'贴防碎标签');
 await request.click();
 await confirm.click();
 const shipPanel=shipping.locator('[data-external-approval]');
 await shipPanel.getByText('审批中',{exact:true}).waitFor();
 assert.equal(await button(shipping,'变更发货备注').count(),0);
 const execute=button(shipping,'执行已批准的变更');
 assert.equal(await execute.count(),0);
 await button(shipPanel,'同步变更审批').click();
 await shipPanel.getByText('已审批，待执行').waitFor();
 assert.equal(writes.length,7,'同步审批不执行变更');
 page.once('dialog',dialog=>dialog.accept());
 await execute.click();
 await shipPanel.getByText('已发出执行指令').waitFor();
 assert.equal(await execute.count(),0);
 assert.deepEqual(writes.slice(5),[
  {path:actionPath+'/shipment',body:{confirmed:true,originalVersion:'',kind:'REMARK',version:'v2',remark:'贴防碎标签',reason:'客户要求加固'}},
  {path:actionPath+'/sync',body:{}},{path:actionPath+'/execute',body:{approvalId:'action1'}}]);
 const noSubmit=async()=>{
  await openAction('ready-order','发货详情');
  await shipping.getByText(/请联系提交人（建单乙）/).waitFor();
  for(const name of ['取消销售订单并同步聚水潭','变更收件信息','取消发货订单','变更发货备注','变更商品与金额','预览变更审批'])
   assert.equal(await button(shipping,name).count(),0);
  await button(shipping,'关闭').last().click();
  await shipping.waitFor({state:'detached'});
  await openAction('shipped-order','变更审批');
  await panel.getByText(/请联系订单提交人（建单乙）/).waitFor();
  assert.equal(await panel.locator('textarea').count(),0);
  assert.equal(await panel.getByRole('button',{name:/预览/}).count(),0);
  await button(details,'关闭订单详情').click();
  await details.waitFor({state:'detached'});
 };
 // The server can deny changes even when the displayed role is administrator.
 responses.me={...responses.me,name:'manager',role:'管理员',displayName:'管理员乙'};
 ready.canSubmitForOrder=shipment.externalDifference.canSubmitForOrder=false;
 ready.externalApproval={...ready.externalApproval,status:'CANCELED',applicationStatus:'NOT_APPLICABLE'};
 shipment.externalApproval={...shipment.externalApproval,status:'CANCELED',applicationStatus:'NOT_APPLICABLE'};
 const before=writes.length;
 await page.reload();
 await noSubmit();
 assert.equal(writes.length,before);
 // A partial server grant for delivery info never implies cancellation or ERP confirmation.
 ready.canEditOrder=true;
 await page.reload();
 await openAction('ready-order','发货详情');
 for(const name of ['取消发货订单','取消销售订单并同步聚水潭'])assert.equal(await button(shipping,name).count(),0);
 await button(shipping,'变更收件信息').waitFor();
 await button(shipping,'变更发货备注').click();
 await shipping.getByLabel(/新的发货备注/).fill('由管理员修改备注');
 await shipping.getByLabel(/变更原因/).fill('客户要求');
 await checkPreview(request,['本次申请人','管理员乙','提交人','建单乙','由管理员修改备注']);
 await button(shipping,'关闭').last().click();
 await shipping.waitFor({state:'detached'});
 await openAction('shipped-order','变更审批');
 await panel.getByText(/请联系订单提交人（建单乙）/).waitFor();
 assert.equal(await panel.getByRole('button',{name:/预览/}).count(),0);
 await button(details,'关闭订单详情').click();
 await details.waitFor({state:'detached'});
 assert.equal(writes.length,before);
 delete ready.canEditOrder;
 ready.canSubmitForOrder=true;
 await page.reload();
 await openAction('ready-order','发货详情');
 await button(shipping,'取消发货订单').click();
 await shipping.getByLabel(/变更原因/).fill('客户暂停发货');
 await checkPreview(request,['本次申请人','管理员乙','提交人','建单乙','仅取消聚水潭发货单','保留原订单和收款记录']);
 await button(shipping,'关闭').last().click();
 await shipping.waitFor({state:'detached'});
 assert.equal(writes.length,before);
 // A creator with business read/write can submit, but cannot execute the approved action.
 responses.me={name:'sales',role:'销售',displayName:'销售甲',permissions:['business.read','business.write']};
 ready.canSubmitForOrder=shipment.externalDifference.canSubmitForOrder=true;
 responses['jst/config'].uploadsEnabled=true;
 ready.creditFulfillment=false;
 ready.canEditSalesItems=true;
 Object.assign(state.orders.find(row=>row.id===ready.orderId),{freight:12.35,total:112.35,paid:112.35});
 Object.assign(ready.request,{freight:12.35,pay_amount:112.35});
 Object.assign(state.products[0],{jstSku:'sku-1',enabled:true,source:'jushuitan',jstEnvironment:'sandbox'});
 await page.reload();
 await openAction('ready-order','发货详情');
 await button(shipping,'变更商品与金额').click();
 await edit.getByLabel('变更原因',{exact:true}).fill('补发商品');
 await edit.getByLabel('数量',{exact:true}).fill('2');
 await checkEdit.click();
 assert.match(await editPreview.textContent(),/合成商品.*2 件.*112\.35.*212\.35.*补收.*100\.00/s);
 await button(editPreview,'返回修改').click();
 assert.equal(await edit.getByLabel('数量',{exact:true}).inputValue(),'2');
 await button(edit,'取消').click();
 assert.equal(writes.length,before,'从发货详情进入修改订单，撤回预览不写入');
 await openAction('ready-order','发货详情');
 await button(shipping,'申请更换发货仓库').click();
 assert.equal(await shipping.getByLabel(/数量/).count(),0,'换仓审批不能修改商品');
 await shipping.getByLabel(/变更原因/).fill('换仓发货');
 await shipping.getByLabel(/新单发货仓库/).selectOption('3');
 await checkPreview(request,['合成商品','1 件 × ¥100','¥ 112.35','合成备用仓']);
 await button(shipping,'放弃变更').click();
 await button(shipping,'取消发货订单').click();
 await shipping.getByLabel(/变更原因/).fill('已协商取消');
 await checkPreview(request,['已协商取消','simulated-ready','退款需另行处理']);
 await button(shipping,'放弃变更').click();
 await button(shipping,'变更收件信息').click();
 await shipping.getByLabel(/变更原因/).fill('客户更换地址');
 await shipping.getByLabel(/详细地址/).fill('测试路2号');
 await checkPreview(request,['测试路1号','测试路2号','客户更换地址']);
 await request.click();
 await confirm.click();
 await shipPanel.getByText('审批中',{exact:true}).waitFor();
 assert.equal(writes.length,before+1);
 assert.equal(writes.at(-1).body.confirmed,true);
 assert.equal(writes.at(-1).body.originalVersion,'action1');
 assert.equal(writes.at(-1).body.recipient.address,'测试路2号');
 await button(shipPanel,'同步变更审批').click();
 await shipPanel.getByText('已审批，待执行').waitFor();
 assert.equal(await execute.count(),0);
 await button(shipping,'关闭').last().click();
 await shipping.waitFor({state:'detached'});
 await openAction('shipped-order','变更审批');
 const another=button(panel,'重新预览核对审批');
 await panel.getByText('已撤回',{exact:true}).waitFor();
 assert(await another.isDisabled(),'撤回后必须重新填写原因');
 await panel.getByLabel(/变更原因/).fill('撤回后重新申请');
 await checkPreview(another,['撤回后重新申请','人工跟进']);
 await another.click();await confirm.click();
 await panel.getByText('审批中',{exact:true}).waitFor();
 assert.deepEqual(writes.at(-1),{path:changePath+'/submit',body:{
  confirmed:true,id:'d1',fingerprint:'fingerprint1',version:'v1',reason:'撤回后重新申请',originalVersion:'approval1'}});
 shipment.externalApproval={...shipment.externalApproval,status:'FAILED',canRetryOriginal:true};
 await page.reload();
 await openAction('shipped-order','变更审批');
 const resend=button(panel,'预览并重试原申请');
 await checkPreview(resend,['撤回后重新申请','重试原申请']);
 assert.equal(await panel.locator('textarea').count(),0);
 await resend.click();await confirm.click();
 await panel.getByText('审批中',{exact:true}).waitFor();
 assert.deepEqual(writes.at(-1).body,{...writes.at(-2).body,retryOriginal:true});
 assert.equal(writes.length,before+4,'只有明确提交和同步允许发出写请求');
 responses.me={...responses.me,name:'manager',role:'管理员',displayName:'管理员乙'};
 notes={...draftSummary,id:'canceled-note',status:'CANCELED',reason:'上次原因',proposedNote:'撤回内容'};
 await page.reload();
 await openAction('notes-order','修改备注和附件');
 await form.getByText('已撤回',{exact:true}).waitFor();
 assert.equal(await form.getByLabel(/变更原因/).inputValue(),'');
 await form.getByLabel('修改后备注',{exact:true}).fill('本次新备注');
 await form.getByLabel(/变更原因/).fill('客户再次确认');
 await checkPreview(submit,['客户指定新备注','本次新备注','客户再次确认','本次申请人','管理员乙','提交人','建单乙']);
 await submit.click();await confirm.click();
 await form.waitFor({state:'detached'});
 assert.equal(writes.at(-1).path,notesPath);
 assert.notEqual(writes.at(-1).body.requestId,requestId);
 assert.equal(writes.at(-1).body.confirmed,true);
 assert.equal(writes.at(-1).body.reason,'客户再次确认');
 responses.me={name:'reader',role:'只读',displayName:'只读丙',permissions:['business.read']};
 shipment.externalApproval.status='CANCELED';
 await page.reload();
 await reviewBadge('shipped-order').press('Enter');
 await details.locator('[data-external-difference]:focus').waitFor();
 await panel.getByText('已撤回',{exact:true}).waitFor();
 assert.equal(await panel.getByRole('button',{name:/预览/}).count(),0);
 assert.equal(await panel.locator('textarea').count(),0);
 assert.equal(writes.length,before+5,'只读账号仍能查看，刷新和查看不发起申请');
 // Respect a legacy draft-only response even for a manager.
 responses.me={name:'sales',role:'销售',displayName:'销售甲',permissions:['business.read','business.write']};
 await page.reload();
 await openAction('shipped-order','修改订单');
 await edit.getByRole('alert').filter({hasText:'订单已有出库记录'}).waitFor();
 assert.equal(await checkEdit.count(),0);
 await button(edit,'关闭').click();
 for(const credit of [false,true]){
  ready.creditFulfillment=credit;
  if(credit){
   responses.me={...responses.me,name:'manager',role:'管理员',displayName:'管理员乙'};
   editPlan={canConfirm:false};
   ready.canEditOrder=true;
  }
  ready.canSubmitForOrder=!credit;
  delete ready.externalApproval;
  await page.reload();
  await openAction('ready-order','修改订单');
  await edit.getByLabel('数量',{exact:true}).fill('2');
  assert.equal(await edit.getByLabel('运费',{exact:true}).isDisabled(),!credit);
  if(credit)await edit.getByLabel('运费',{exact:true}).fill('15');
  await edit.getByLabel('变更原因',{exact:true}).fill('增加数量');
  const previewEdit=credit?draftPreview:editPreview;
  await checkEdit.click();
  const summary=await previewEdit.textContent();
  for(const value of ['增加数量','合成商品',credit?'215.00':'212.35','本次操作人',responses.me.displayName,'提交人','建单乙'])
   assert(summary.includes(value),value+' missing from '+summary);
  assert.doesNotMatch(summary,/确认提交飞书审批/);
  assert.equal(await button(previewEdit,'确认修改并推送').count(),0);
  await button(previewEdit,credit?'保存并交原提交人确认':'确认换单，待处理差额').click();
  await edit.waitFor({state:'detached'});
  const request=writes.at(-1);
  assert.equal(request.path,editPath);
  assert.equal(request.body.version,'edit-version');
  const prior={...state.orders[3]};delete prior.editDraftBy;
  assert.equal(request.body.baseOrderEtag,fixtureEditorContext({...state,orders:[prior]},{orderId:ready.orderId}).orderEtag);
  assert(request.body.requestId);
  assert.equal(request.body.intent,credit?'DRAFT':'CONFIRM');
  assert.equal(request.body.confirmed,true);
  assert.equal(request.body.items[0].qty,2);
  assert.equal(request.body.freight,credit?15:12.35);
 }
 const managerPlan=editPlan;
 assert.equal(state.orders[3].editDraftBy,'manager');
 assert.equal(state.orders[3].total,112.35);
 delete ready.canEditOrder;
 ready.canSubmitForOrder=true;
 responses.me={name:'sales',role:'销售',displayName:'销售甲',permissions:['business.read','business.write']};
 await page.reload();
 await button(page,'改单待确认，查看订单 ready-order 的修改方案').click();
 await edit.getByText(/管理员乙 保存了修改方案/).waitFor();
 assert.equal(await edit.getByLabel('数量',{exact:true}).inputValue(),'2');
 assert.equal(await edit.getByLabel('变更原因',{exact:true}).inputValue(),'增加数量');
 await checkEdit.click();
 await editPreview.getByText(/先取消聚水潭原单/).waitFor();
 await button(editPreview,'返回修改').click();
 await button(edit,'取消').click();
 assert.equal(writes.length,before+7);

 // The old Feishu approval can still be read and synchronized.
 delete state.orders[3].editDraftBy;
 editPlan=null;
 ready.externalApproval={id:'edit-ready',approvalMode:'ORDER_EDIT',instanceCode:'test-edit',status:'PENDING',applicationStatus:'PENDING',
  reason:managerPlan.reason,beforeOrder:state.orders[3],proposedOrder:managerPlan.proposedOrder};
 await page.reload();
 await openAction('ready-order','变更审批');
 await panel.getByText('增加数量',{exact:false}).waitFor();
 await button(panel,'同步变更审批').click();
 await panel.getByText('请先核对聚水潭商品与金额').waitFor();
 assert.equal(state.orders[3].total,112.35);
 assert.equal(writes.length,before+8);

 // A blocked approval with no ERP difference still has an actionable review badge.
 await button(details,'关闭订单详情').click();
 await reviewBadge('ready-order').click();
 await details.locator('[data-external-approval]:focus').waitFor();
 await panel.getByText('请先核对聚水潭商品与金额').waitFor();
 await button(details,'关闭订单详情').click();
 // Historical EXECUTION decisions retain the original Feishu preview and correction path.
 delete ready.externalApproval;
 const item={qty:1,price:100,amount:100};
 ready.externalDifference={...shipment.externalDifference,id:'swap',fingerprint:'fp-swap',approvalMode:'EXECUTION',difference:0,
  before:{pay_amount:112.35,items:[{...item,sku_id:'sku-1'}]},after:{pay_amount:112.35,items:[{...item,sku_id:'sku-2'}]}};
 await page.reload();
 assert.equal(await reviewBadge('ready-order').getAttribute('aria-haspopup'),'dialog');
 assert.equal(await page.getByRole('button',{name:'已批准',exact:true}).count(),0);
 await reviewBadge('ready-order').click();
 const swap=details.locator('[data-external-difference]:focus');
 await swap.waitFor();
 assert.match(await swap.textContent(),/sku-1.*sku-2/s);
 assert(await button(panel,'预览变更审批').isDisabled());
 await page.keyboard.press('Escape');
 await details.waitFor({state:'detached'});
 assert(await reviewBadge('ready-order').evaluate(el=>el===document.activeElement),'关闭详情后焦点回到本单的红色标签');
 // The reason for a Feishu correction under review takes precedence over starting a second approval.
 approvals.find(row=>row.orderId===ready.orderId).nativeModification={status:'APPROVED',applicationStatus:'REVIEW',
  instanceCode:'native-approved',message:'核对已批准的飞书修改',total:112.35};
 await page.reload();
 await reviewBadge('ready-order').press('Space');
 await details.locator('[data-native-review]:focus').getByText('核对已批准的飞书修改',{exact:true}).waitFor();
 assert.equal(writes.length,before+8,'点击或键盘打开核对详情不发起写请求');

 // Recheck an old, unreadable difference before deciding whether the SKU swap is correct.
 delete approvals.find(row=>row.orderId===ready.orderId).nativeModification;
 const baseline={pay_amount:112.35,freight:12.35,free_amount:0,items:[
  {sku_id:'sku-1',qty:3,price:23.50,amount:70.50},{sku_id:'sku-unchanged',qty:1,price:29.50,amount:29.50}]};
 const substituted={...baseline,items:[baseline.items[1],{...baseline.items[0],sku_id:'sku-2'}]};
 Object.assign(ready.request,baseline);
 state.orders[3].paid=0;
 state.orders[3].items=[{product:'p1',qty:3,price:23.50},{product:'p3',qty:1,price:29.50}];
 ready.environment='sandbox';
 state.products.push({id:'p2',name:'替换商品',jstSku:'sku-2',jstEnvironment:'sandbox'},
  {id:'p3',name:'未变商品',jstSku:'sku-unchanged',jstEnvironment:'sandbox'});
 recheckResults.push({syncError:'测试聚水潭查询失败'});
 recheckResults.push({...ready.externalDifference,id:'swap-rechecked',fingerprint:'swap-v3',status:'PENDING',
  isOrderSubmitter:true,submitterName:'销售甲',before:baseline,after:substituted});
 ready.externalDifference={id:'invalid-old',fingerprint:'fp-old',kind:'INVALID',status:'BLOCKED',
  detectedAt:'2026-12-15T01:00:00Z',creditApprovalEligible:false,canSubmitForOrder:false,isOrderSubmitter:true,submitterName:'销售甲',
  blockedReasons:['聚水潭未返回完整商品明细'],before:baseline,after:{}};
 const priorWrites=writes.length,recheck={path:recheckPath,body:{}};
 await page.reload();
 await reviewBadge('ready-order').click();
 const difference=details.locator('[data-external-difference]');
 const refresh=button(difference,'重新核对聚水潭');
 await refresh.waitFor();
 assert.equal(await button(panel,'预览变更审批').count(),0,'旧差异不能直接送审');
 assert.equal(writes.length,priorWrites);
 await refresh.click();
 await details.getByRole('alert').filter({hasText:'测试聚水潭查询失败'}).waitFor();
 assert.equal(await button(difference,'确认变更').count(),0);
 assert.equal(await details.getByText(/聚水潭与 CRM 已一致/).count(),0);
 await refresh.click();
 const checkSwap=async root=>{
  const table=root.locator('.external-difference-table');
  await table.getByText(/sku-2/).first().waitFor();
  const text=await table.innerText();
  assert.match(text,/sku-1/);
  assert.match(text,/合成商品.*替换商品/s);
  assert.doesNotMatch(text,/sku-unchanged|未变商品/);
  assert.equal(text.match(/3\s*件\s*×\s*¥\s*23\.50?/g)?.length,2,'换品前后都列出数量与单价');
  const total=await table.getByRole('row').filter({hasText:'应付金额'}).innerText();
  assert.equal(total.match(/112\.35/g)?.length,2,'同价换品也必须列出两边总额');
 };
 await checkSwap(difference);
 assert.deepEqual(writes.slice(priorWrites),[recheck,recheck]);
 await button(difference,'确认变更').click();
 assert(await panel.getByLabel(/变更原因/).evaluate(el=>el===document.activeElement));
 assert(await button(panel,'预览变更审批').isDisabled());
 await panel.getByLabel(/变更原因/).fill('核对客户要求的同价换品');
 await button(panel,'预览变更审批').click();
 await checkSwap(preview);
 await button(preview,'返回修改').click();
 await button(difference,'变更有误').click();
 const correction=difference.locator('.external-correction');
 await correction.locator('p').filter({hasText:'仓库'}).first().waitFor();
 assert.match(await correction.innerText(),/sku-1.*sku-2/);
 assert(await button(panel,'预览变更审批').isDisabled());
 await button(correction,'复制核对说明').waitFor();
 assert.deepEqual(writes.slice(priorWrites),[recheck,recheck],'预览及显示仓库说明不发送审批或修改请求');
 assert.equal(page.context().pages().length,1,'不自动打开外部应用');
 recheckResults.push(null); // The warehouse restored the original SKU in the ERP.
 await refresh.click();
 await details.getByText(/聚水潭与 CRM 已一致/).waitFor();
 assert.equal(await button(panel,'预览变更审批').count(),0);
 await button(details,'关闭订单详情').click();
 const restoredRow=page.getByRole('row').filter({has:button(page,'查看订单 ready-order')});
 await restoredRow.getByText('已批准',{exact:true}).waitFor();
 assert.equal(await reviewBadge('ready-order').count(),0);
 assert.deepEqual(writes.slice(priorWrites),[recheck,recheck,recheck],'仅三次明确的重新核对调用同步接口');

 // An authorized creator can confirm an ERP change directly.
 const initial=writes.length;
 const direct={id:'direct-swap',fingerprint:'swap-current',kind:'CONTENT',status:'PENDING',approvalMode:'JST_CONFIRM',
  isOrderSubmitter:true,canSubmitForOrder:true,submitterName:'销售甲',creditApprovalEligible:true,coreChanged:true,
  detectedAt:'2026-12-16T04:00:00Z',difference:0,before:baseline,after:substituted};
 ready.externalDifference={...direct,id:'old-invalid',kind:'INVALID',approvalMode:'JST_REVIEW',status:'BLOCKED',
  canSubmitForOrder:false,creditApprovalEligible:false,creditApprovalMessage:'上次商品明细不完整',after:{}};
 ready.lastExternalObservation={outbounds:[{status:'OuterConfirming'}]};
 recheckResults.push(direct);
 await page.reload();
 await reviewBadge('ready-order').click();
 const accept=button(difference,'确认聚水潭变更');
 await difference.getByText('上次商品明细不完整').waitFor();
 assert.equal(await accept.count(),0);
 await refresh.click();
 await checkSwap(difference);
 await difference.getByText(/外部确认中/).waitFor();
 await difference.getByText(/应收和实收不变/).waitFor();
 assert.equal(await panel.count(),0);
 assert.equal(await difference.locator('textarea').count(),0);
 await button(difference,'变更有误').click();
 await button(correction,'复制核对说明').waitFor();
 assert.equal(await accept.count(),0);
 await button(difference,'返回核对').click();
 assert.deepEqual(writes.slice(initial),[recheck],'回查和查看仓库说明不会自动确认变更');
 const directRequest={path:confirmationPath,body:{id:direct.id,fingerprint:direct.fingerprint,version:'v3'}};
 confirmationResults.push({error:'聚水潭商品已再次变动，请重新核对。'});
 await accept.click();
 await details.getByRole('alert').filter({hasText:'聚水潭商品已再次变动'}).waitFor();
 assert.equal(await details.getByText('已按聚水潭同步').count(),0);
 assert.deepEqual(writes.slice(initial),[recheck,directRequest],'失败不自动提交或重试');
 recheckResults.push({...direct,id:'direct-v2',fingerprint:'swap-verified'});
 await refresh.click();
 await details.getByText('已获取新的变更，请重新核对。').waitFor();
 confirmationResults.push({total:112.35,freight:12.35,paid:0,items:[
  {product:'p2',qty:3,price:23.50},{product:'p3',qty:1,price:29.50}]});
 await accept.click();
 const result=details.getByRole('region',{name:'已确认的聚水潭变更'});
 await result.getByText('已按聚水潭同步').waitFor();
 assert.match(await result.innerText(),/销售甲.*2026-12-16 13:10:00/);
 assert.match(await result.innerText(),/本次应收金额不变/);
 await result.getByText('查看本次变更').click();
 await checkSwap(result);
 assert.equal(await panel.count(),0);
 assert.equal(await preview.count(),0);
 assert.deepEqual(writes.slice(initial),[recheck,directRequest,recheck,
  {path:confirmationPath,body:{id:'direct-v2',fingerprint:'swap-verified',version:'v3'}}]);
 await button(details,'关闭订单详情').click();
 await restoredRow.getByText('已批准',{exact:true}).waitFor();
 assert.equal(await reviewBadge('ready-order').count(),0);

 // An authorized admin can also confirm, without changing the order's creator.
 responses.me={...responses.me,name:'manager',role:'管理员',displayName:'管理员乙'};
 ready.creditFulfillment=false;
 ready.status='SHIPPED';
 ready.lastExternalObservation={outbounds:[{status:'Confirmed'}]};
 state.orders[3].approvalDraft.creditFulfillment=false;
 state.orders[3].paid=ready.effectiveOrder.paid=112.35;
 ready.editVersion='v5';
 const repriced={...substituted,pay_amount:137.85,items:[baseline.items[1],{sku_id:'sku-2',qty:4,price:24,amount:96}]};
 ready.externalDifference={...direct,isOrderSubmitter:false,submitterName:'建单乙',
  id:'repriced',fingerprint:'price-v5',before:substituted,after:repriced,difference:25.50};
 await page.reload();
 await openAction('ready-order','发货详情');
 await button(shipping,'确认聚水潭变更').waitFor();
 assert.equal(await shipPanel.count(),0);
 await button(shipping,'关闭').last().click();
 await shipping.waitFor({state:'detached'});
 assert.equal(writes.length,initial+4,'仅查看发货详情不提交变更');
 await reviewBadge('ready-order').click();
 await difference.getByText(/本单已发货/).waitFor();
 await difference.getByText(/应收差额 ¥ 25\.50/).waitFor();
 assert.equal(await panel.count(),0);
 const beforePrice=writes.length;
 confirmationResults.push({total:137.85,freight:12.35,paid:112.35,items:[
  {product:'p2',qty:4,price:24},{product:'p3',qty:1,price:29.50}]});
 await accept.click();
 await result.getByText('已按聚水潭同步').waitFor();
 assert.match(await result.innerText(),/确认人.*管理员乙/);
 assert.deepEqual(writes.slice(beforePrice),[{path:confirmationPath,body:{id:'repriced',fingerprint:'price-v5',version:'v5'}}]);
 assert.match(await details.locator('.order-detail-amounts').innerText(),/137\.85.*112\.35.*25\.50/s);
 await button(details,'关闭订单详情').click();
 await restoredRow.getByText('已批准',{exact:true}).waitFor();
 await restoredRow.getByText('¥137.85',{exact:true}).waitFor();
 ready.externalDifference={...direct,isOrderSubmitter:false,canSubmitForOrder:false,submitterName:'建单乙'};
 await page.reload();
 await reviewBadge('ready-order').click();
 await difference.getByText(/请联系订单提交人（建单乙）/).waitFor();
 assert.equal(await accept.count(),0);
 assert.equal(await panel.count(),0);
 recheckResults.push({...direct,approvalMode:'JST_REVIEW',creditApprovalEligible:false,
  creditApprovalMessage:'变更后应收低于实收，请财务核对超收。'});
 await refresh.click();
 await difference.getByRole('alert').filter({hasText:'财务核对超收'}).waitFor();
 assert.equal(await accept.count(),0);
 assert.equal(await panel.count(),0);
 assert.deepEqual(writes.slice(beforePrice+1),[recheck],'非本人或超收场景只能核对，不发送审批或确认请求');

 // Admin may confirm a stale proposal after reviewing it, never dispatch automatically.
 const beforeRepush=writes.length;
 Object.assign(ready,{creditFulfillment:true,isOrderSubmitter:false,canSubmitForOrder:true,canEditSalesItems:true,status:'CANCELLED',
  nativeStatus:'Cancelled',editVersion:'cancel-v1',signerName:'销售甲',submitterName:'建单乙',
  externalApproval:{id:'old-edit',status:'APPROVED',approvalMode:'ORDER_EDIT',applicationStatus:'STALE'}});
 delete ready.externalDifference;
 delete ready.effectiveOrder;
 delete ready.lastExternalObservation;
 delete ready.shipments;
 Object.assign(state.orders[3],order('ready-order'),{freight:0,paid:0});
 Object.assign(state.products.find(p=>p.id==='p2'),{enabled:true,source:'jushuitan'});
 editPlan={soId:'changed-after-editor-read'};
 await page.reload();
 await openAction('ready-order','修改订单');
 await edit.getByRole('alert').filter({hasText:'发货仓库已变化'}).waitFor();
 assert.equal(await checkEdit.count(),0);
 await button(edit,'关闭').click();
 editPlan={proposedOrder:{items:[{product:'p2',qty:1,price:100}],freight:0,total:100},reason:'同价更换商品'};
 await openAction('ready-order','发货详情');
 await button(shipping,'已在聚水潭取消，修改并重推').click();
 await edit.getByText(/已带入上次未生效的修改/).waitFor();
 await checkEdit.click();
 assert.match(await editPreview.innerText(),/提交人.*建单乙.*本次操作人.*管理员乙/s);
 assert.equal(await draftPreview.count(),0);
 assert.match(await editPreview.innerText(),/合成商品.*sku-1.*替换商品.*sku-2.*同价更换商品.*聚水潭原单已取消/s);
 await page.keyboard.press('Escape');
 await editPreview.waitFor({state:'detached'});
 assert.equal(writes.length,beforeRepush);
 await checkEdit.click();
 editError='模拟回执超时';
 await button(editPreview,'确认修改并推送').click();
 await edit.getByText('模拟回执超时').waitFor();
 assert.equal(writes.length,beforeRepush+1);
 await checkEdit.click();
 await button(editPreview,'确认修改并推送').click();
 await edit.waitFor({state:'detached'});
 assert.deepEqual(writes.at(-1),writes.at(-2),'同一确认重试使用相同请求号');
 assert.equal(writes.at(-1).path,editPath);
 assert.equal(writes.at(-1).body.items[0].product,'p2');
 assert.equal(writes.at(-1).body.intent,'CONFIRM');
 assert(!writes.at(-1).body.proposalId);

 editPlan=managerPlan;
 state.orders[3].editDraftBy='manager';
 await page.reload();
 await button(page,'改单待确认，查看订单 ready-order 的修改方案').click();
 await checkEdit.click();
 await button(editPreview,'确认修改并推送').click();
 await edit.waitFor({state:'detached'});
 assert.equal(writes.at(-1).body.proposalId,'proposal-1');
 assert.equal(writes.at(-1).body.intent,'CONFIRM');
 assert.equal(writes.at(-1).body.freight,15);
 assert.equal(writes.length,beforeRepush+3);
 ready.canContinueAmendment=true;
 ready.amendment={id:'amend-1',status:'UNKNOWN',submitterConfirmed:true,before:{total:100},effectiveOrder:{total:215},difference:115};
 await page.reload();
 await openAction('ready-order','发货详情');
 await button(shipping,'核对换单').click();
 await shipping.getByText('关联变更单 · 已生效').waitFor();
 assert.equal(writes.at(-1).path,'jst/orders/ready-order/amend/continue');
 assert.equal(writes.at(-1).body.amendmentId,'amend-1');
 assert.equal(writes.length,beforeRepush+4);
 await button(shipping,'关闭').last().click();
 await shipping.waitFor({state:'detached'});
 delete ready.amendment;
 delete ready.nativeStatus;
 const previousWrites=writes.length;
 Object.assign(responses['jst/config'],{changesEnabled:false,cancellationEnabled:true});
 Object.assign(ready,{creditFulfillment:true,canSubmitForOrder:true,status:'ACCEPTED',editVersion:'cancel-v1',signerName:'销售甲'});
 delete ready.externalDifference;
 delete ready.externalApproval;
 delete ready.shipments;
 Object.assign(state.orders[3],order('ready-order'));
 await page.reload();
 await openAction('ready-order','发货详情');
 await button(shipping,'取消销售订单并同步聚水潭').click();
 await shipping.getByLabel(/变更原因/).fill('客户取消');
 await button(shipping,'核对取消信息').click();
 assert.match(await cancelPreview.innerText(),/提交人.*建单乙.*本次操作人.*管理员乙/s);
 assert.equal(writes.length,previousWrites);
 await button(cancelPreview,'确认取消并同步聚水潭').click();
 await shipping.waitFor({state:'detached'});
 assert.deepEqual(writes.slice(previousWrites),[{path:'jst/orders/ready-order/cancel-sale',body:{version:'cancel-v1',reason:'客户取消',confirmed:true}}]);
 assert.deepEqual(errors,[]);
 console.log('订单附件、历史审批、提交人和管理员确认、红标定位、仓库核对、换品和改量改价、取消订单、权限与超收限制通过');
}finally{
 await browser?.close();
 await server.close();
}
