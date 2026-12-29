import {test} from 'node:test';
import assert from 'node:assert/strict';
import {validateOrderEditorContext,editorViewData,buildOrderEditorCommand,frozenAttemptOrder,mergeOrderEditorDraft,validateEditorResult} from '../src/orderEditorModel.js';
const base=()=>({id:'o',type:'销售订单',status:'草稿',paid:0,source:'legacy-safe',owner:'A',customerId:'c',customer:'C',note:'before',attachments:[],items:[{product:'p',qty:1,price:'0.002612'},{product:'p',qty:2,price:'1'}],approvalDraft:{warehouseId:'1',recipientName:'old'}});
const context=()=>({editorContext:true,displayOnly:true,revision:10,order:base(),orderEtag:'order-base',customers:[{id:'c',name:'C'}],products:[{id:'p',name:'P'}],referenceEtags:{customers:{c:'customer-base'},products:{p:'product-base'}}});
test('编辑投影最多一订单，标记保留，不返回完整业务数据',()=>{
 const c=validateOrderEditorContext(context(),'o'),view=editorViewData(c);
 assert.equal(view.displayOnly,true);assert.equal(view.editorContext,true);assert.equal(view.orders.length,1);assert.equal(view.revision,undefined);
 assert.throws(()=>validateOrderEditorContext({...context(),orders:[]},'o'));
 assert.throws(()=>validateOrderEditorContext({...context(),order:{id:'other'}},'o'));
 assert.throws(()=>validateOrderEditorContext(context()));
});
test('命令只送目标可写字段和去重选中引用，保留六位价格和重复产品行',()=>{
 const c=context(),order={...base(),legacySource:{large:'server'},created:'old',updated:'new',approvalRequestId:'server',extra:'never-send'};
 const command=buildOrderEditorCommand(c,order,'request-id',{recipientName:'R'});
 assert.deepEqual(Object.keys(command),['requestId','order','baseOrderEtag','references','approval']);
 assert.deepEqual(command.references,{customer:{id:'c',etag:'customer-base'},products:[{id:'p',etag:'product-base'}]});
 assert.equal(command.order.items.length,2);assert.equal(command.order.items[0].price,'0.002612');
 for(const key of ['paid','source','legacySource','created','updated','approvalRequestId','extra'])assert.equal(Object.hasOwn(command.order,key),false);
 order.items[0].price='999';assert.equal(command.order.items[0].price,'0.002612');
});
test('新单使用null base、缺失选中引用不能静默省略或复用其他token',()=>{
 const c={...context(),order:null,orderEtag:null};assert.equal(buildOrderEditorCommand(c,base(),'request').baseOrderEtag,null);
 assert.throws(()=>buildOrderEditorCommand(c,{...base(),customerId:'missing'},'request'),/客户/);
 assert.throws(()=>buildOrderEditorCommand(c,{...base(),items:[{product:'missing'}]},'request'),/商品/);
});
test('仅国内销售订单传送独立运费，清空明确传零，备注命令不能修改运费',()=>{
 const sales={...base(),freight:20.25,total:22.25};
 for(const fee of [0,20.25])assert.equal(buildOrderEditorCommand(context(),{...sales,freight:fee},'request').order.freight,fee);
 for(const other of [{taxDeclaration:true},{type:'预收款订单'},{type:'海外提货单'},{source:'jushuitan-settlement'}]){
  assert.equal(Object.hasOwn(buildOrderEditorCommand(context(),{...sales,...other},'request').order,'freight'),false);
 }
 assert.equal(Object.hasOwn(buildOrderEditorCommand(context(),sales,'request',undefined,{notesOnly:true}).order,'freight'),false);
});
test('运费按分核对冲突，独立于商品合并，切换退税不能夹带运费',()=>{
 const b=base(),mine={...b,freight:'20.00'},latest={...b,freight:15};
 assert.deepEqual(mergeOrderEditorDraft(b,mine,latest).conflicts.map(row=>row.label),['运费']);
 assert.equal(mergeOrderEditorDraft(b,mine,latest,{freight:'mine'}).draft.freight,20);
 assert.equal(mergeOrderEditorDraft(b,mine,latest,{freight:'latest'}).draft.freight,15);
 assert.deepEqual(mergeOrderEditorDraft(b,mine,{...b,freight:20}).conflicts,[]);
 assert.equal(mergeOrderEditorDraft(latest,{...latest,freight:''},{...latest,items:[]}).draft.freight,0);
 assert.equal(mergeOrderEditorDraft(b,mine,{...b,taxDeclaration:true}).draft.freight,undefined);
});
test('冻结重试支持compact和旧预收款体，外部draft修改不进入原请求',()=>{
 const body=buildOrderEditorCommand(context(),base(),'request');const attempt={orderId:'o',body};
 const frozen=frozenAttemptOrder(attempt);assert.strictEqual(frozen,body.order);
 assert.equal(frozenAttemptOrder({orderId:'o',body:{data:{orders:[base()]}}}).id,'o');
 assert.equal(frozenAttemptOrder({orderId:'other',body:{data:{orders:[base()]}}}),undefined);
});
test('只接受同request/order的compact成功，不把fullstate或别单结果当成功',()=>{
 const attempt={orderId:'o',requestId:'request'},result={compact:true,requestId:'request',order:base(),orderEtag:'new'};
 assert.strictEqual(validateEditorResult(result,attempt),result);
 for(const bad of [{...result,requestId:'other'},{...result,order:{id:'other'}},{...result,state:{}},{...result,compact:false}])assert.throws(()=>validateEditorResult(bad,attempt));
});
test('非重叠本地备注和服务端明细/财务变化合并，server字段不能选mine',()=>{
 const b=base(),mine={...structuredClone(b),note:'mine',paid:999,status:'已批准',source:'spoof'},latest={...structuredClone(b),paid:10,status:'审批中',items:[{product:'p',qty:5,price:'2'}]};
 const r=mergeOrderEditorDraft(b,mine,latest,{status:'mine',paid:'mine'});
 assert.deepEqual(r.conflicts,[]);assert.equal(r.draft.note,'mine');assert.deepEqual(r.draft.items,latest.items);assert.equal(r.draft.paid,10);assert.equal(r.draft.status,'审批中');assert.equal(r.draft.source,'legacy-safe');
});
test('双方不同备注需显式选择，相同变化不冲突，保持原base/draft不可变',()=>{
 const b=base(),mine={...b,note:'mine'},latest={...b,note:'latest'};
 const r=mergeOrderEditorDraft(b,mine,latest);assert.deepEqual(r.conflicts.map(c=>c.key),['note']);assert.equal(r.draft.note,'mine');
 assert.equal(mergeOrderEditorDraft(b,mine,latest,{note:'latest'}).draft.note,'latest');
 assert.equal(mergeOrderEditorDraft(b,mine,latest,{note:'mine'}).draft.note,'mine');assert.equal(b.note,'before');
 assert.equal(mergeOrderEditorDraft(b,mine,{...b,note:'mine'}).conflicts.length,0);
});
test('items和附件数组按整体冲突，保留重复产品、排序、删除，不按SKU拼接',()=>{
 const b=base(),mine=structuredClone(b),latest=structuredClone(b);mine.items[0].qty=7;latest.items.reverse();mine.attachments=[{url:'mine'}];latest.attachments=[{url:'latest'}];
 const r=mergeOrderEditorDraft(b,mine,latest);assert.deepEqual(r.conflicts.map(c=>c.key),['items','attachments']);
 const chosen=mergeOrderEditorDraft(b,mine,latest,{items:'mine',attachments:'latest'});assert.equal(chosen.conflicts.length,0);assert.deepEqual(chosen.draft.items,mine.items);assert.deepEqual(chosen.draft.attachments,latest.attachments);
});
test('收货与仓库关联字段原子核对，普通note与收货非重叠可合并',()=>{
 const b=base(),mine=structuredClone(b),latest=structuredClone(b);mine.approvalDraft.recipientName='mine';latest.approvalDraft.recipientPhone='123';
 assert.deepEqual(mergeOrderEditorDraft(b,mine,latest).conflicts.map(c=>c.key),['approvalDraft.recipientName']);
 const clean=mergeOrderEditorDraft(b,{...b,note:'mine'},latest);assert.equal(clean.conflicts.length,0);assert.equal(clean.draft.approvalDraft.recipientPhone,'123');
});
test('历史缺客户或SKU可用严格notes-only命令，不携带任何核心字段或引用',()=>{
 for(const order of [{...base(),customerId:undefined},{...base(),items:[{product:'missing'}]}]){
  const c={...context(),order};const command=buildOrderEditorCommand(c,{...order,note:'new'},'request',undefined,{notesOnly:true});
  assert.deepEqual(command.order,{id:'o',note:'new',attachments:[]});assert.deepEqual(command.references,{customer:null,products:[]});assert.equal(command.baseOrderEtag,'order-base');
 }
 assert.throws(()=>buildOrderEditorCommand({...context(),order:null},base(),'request',undefined,{notesOnly:true}));
 const display=base(),attempt={displayOrder:display,body:{order:{id:'o',note:'note',attachments:[]}}};assert.strictEqual(frozenAttemptOrder(attempt),display);
});

test('运费方式随草稿及提交保存，和运费作为一组冲突核对',()=>{
 const b={...base(),freight:30},mine={...b,freightMode:'PRODUCT'},latest={...b,freight:40,freightMode:'ALLOCATED'};
 assert.equal(buildOrderEditorCommand(context(),mine,'mode-request').order.freightMode,'PRODUCT');
 assert.equal(buildOrderEditorCommand(context(),{...mine,taxDeclaration:true},'mode-request').order.freightMode,undefined);
 assert.deepEqual(mergeOrderEditorDraft(b,mine,latest).conflicts.map(row=>row.key),['freight']);
 const kept=mergeOrderEditorDraft(b,mine,latest,{freight:'mine'}).draft;
 assert.equal(kept.freight,30);assert.equal(kept.freightMode,'PRODUCT');
});
