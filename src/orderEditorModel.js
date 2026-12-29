import {isCreditSalesOrder} from './feishuApprovalModel.js';
import {moneyCents} from './orderMoney.js';

// Editor projections are views, never complete business snapshots.
const object=value=>value!==null&&typeof value==='object'&&!Array.isArray(value);
const own=(value,key)=>Object.prototype.hasOwnProperty.call(value,key);
const copy=value=>value===undefined?undefined:structuredClone(value);
const orderFields=['id','accessShopId','type','owner','customerId','customer','items','note','attachments','approvalDraft','total','method','paymentDetails','status','taxDeclaration'];
const approvalFields=['recipientName','recipientPhone','recipientProvince','recipientCity','recipientDistrict','recipientAddress','warehouseId','warehouseName','shopId','shopName','creditFulfillment','logisticsMode','logisticsCode','logisticsCompany','receiptDate'];
const project=(value,keys)=>Object.fromEntries(keys.filter(key=>own(value,key)).map(key=>[key,copy(value[key])]));
export function validateOrderEditorContext(value,orderId){
 if(!object(value)||value.editorContext!==true||value.displayOnly!==true||!Array.isArray(value.customers)||!Array.isArray(value.products)||
  !object(value.referenceEtags?.customers)||!object(value.referenceEtags?.products)||own(value,'orders')||own(value,'state'))throw Error('订单编辑数据无效，请重新打开');
 if(orderId&&(!object(value.order)||value.order.id!==orderId||typeof value.orderEtag!=='string'||!value.orderEtag))throw Error('订单已更新或移除，请重新打开');
 if(!orderId&&value.order!==null)throw Error('新建订单编辑数据无效');
 return copy(value);
}
export function editorViewData(context){
 return {editorContext:true,displayOnly:true,customers:context.customers,products:context.products,orders:context.order?[context.order]:[]};
}
export function writableEditorOrder(order){
 const result=project(order,orderFields);
 if(isCreditSalesOrder(order)){
  if(own(order,'freight'))result.freight=order.freight;
  if(own(order,'freightMode'))result.freightMode=order.freightMode;
 }
 if(Array.isArray(result.items))result.items=result.items.map(item=>project(item,['product','qty','price','approvalDiscount']));
 if(object(result.approvalDraft))result.approvalDraft=project(result.approvalDraft,approvalFields);
 return result;
}
export function buildOrderEditorCommand(context,order,requestId,approval,{notesOnly=false}={}){
 if(!context?.editorContext||!context?.displayOnly)throw Error('请先读取订单编辑数据');
 if(notesOnly){
  if(!context.order||context.order.id!==order?.id||!context.orderEtag)throw Error('请重新读取需要修改备注的订单');
  return {requestId,order:{id:order.id,note:order.note??'',attachments:copy(order.attachments||[])},baseOrderEtag:context.orderEtag,references:{customer:null,products:[]}};
 }
 if(!order?.id||!order.customerId)throw Error('订单编号或客户缺失，请重新核对');
 const etag=context.referenceEtags.customers[order.customerId];
 if(typeof etag!=='string'||!etag)throw Error('客户资料已失效，请刷新并核对');
 const ids=[...new Set((order.items||[]).map(item=>item.product).filter(Boolean))];
 const products=ids.map(id=>{const token=context.referenceEtags.products[id];if(typeof token!=='string'||!token)throw Error('商品资料已失效，请刷新并核对');return{id,etag:token}});
 return {requestId,order:writableEditorOrder(order),baseOrderEtag:context.order?context.orderEtag:null,
  references:{customer:{id:order.customerId,etag},products},...(approval===undefined?{}:{approval:copy(approval)})};
}
export function frozenAttemptOrder(attempt){
 return attempt?.displayOrder||attempt?.body?.order||attempt?.body?.data?.orders?.find(order=>order.id===attempt.orderId);
}
export function validateEditorResult(result,attempt){
 if(result?.compact!==true||result.requestId!==attempt.requestId||result.order?.id!==attempt.orderId||typeof result.orderEtag!=='string'||!result.orderEtag||own(result,'state'))
  throw Error('尚未确认订单保存结果，请核对原申请');
 return result;
}
// Arrays have no stable row IDs: preserve row order and duplicates as one unit.
const groups=[['type','taxDeclaration','accessShopId'],['customerId','customer'],['owner'],['items'],['freight','freightMode'],['note'],['attachments'],['paymentDetails','method'],
 ['approvalDraft.recipientName','approvalDraft.recipientPhone','approvalDraft.recipientProvince','approvalDraft.recipientCity','approvalDraft.recipientDistrict','approvalDraft.recipientAddress'],
 ['approvalDraft.shopId','approvalDraft.shopName','approvalDraft.warehouseId','approvalDraft.warehouseName','approvalDraft.creditFulfillment','approvalDraft.logisticsMode','approvalDraft.logisticsCode','approvalDraft.logisticsCompany'],['approvalDraft.receiptDate']];
export const editorConflictLabels={type:'订单类型',customerId:'客户',owner:'签单人',items:'产品明细',freight:'运费',note:'备注',attachments:'图片附件',paymentDetails:'收款明细',
 'approvalDraft.recipientName':'收货资料','approvalDraft.shopId':'店铺、仓库和物流','approvalDraft.receiptDate':'收款发生日期'};
function read(value,path){
 if(path==='freightMode')return value?.freightMode??'SEPARATE';
 if(path==='freight'){
  const cents=moneyCents(value?.freight===''?0:value?.freight??0);
  return cents===null?value?.freight:cents/100;
 }
 return path.split('.').reduce((entry,key)=>entry?.[key],value);
}
function write(value,path,next){const keys=path.split('.');let node=value;for(const key of keys.slice(0,-1))node=node[key]=object(node[key])?{...node[key]}:{};if(next===undefined)delete node[keys.at(-1)];else node[keys.at(-1)]=copy(next)}
function canonical(value){if(Array.isArray(value))return value.map(canonical);if(object(value))return Object.fromEntries(Object.keys(value).sort().map(key=>[key,canonical(value[key])]));return value}
const equal=(a,b)=>JSON.stringify(canonical(a))===JSON.stringify(canonical(b));
export function mergeOrderEditorDraft(base,mine,latest,choices={}){
 const draft=copy(latest||{}),conflicts=[];
 for(const paths of groups){
  if(paths[0]==='freight'&&!isCreditSalesOrder(draft)){delete draft.freight;delete draft.freightMode;continue}
  const before=paths.map(path=>read(base,path)),local=paths.map(path=>read(mine,path)),current=paths.map(path=>read(latest,path));
  const localChanged=!equal(before,local),remoteChanged=!equal(before,current),key=paths[0];
  if(localChanged&&remoteChanged&&!equal(local,current)&&!['mine','latest'].includes(choices[key]))conflicts.push({key,label:editorConflictLabels[key]||key,base:copy(before),mine:copy(local),latest:copy(current)});
  const useMine=localChanged&&(!remoteChanged||equal(local,current)||choices[key]==='mine'||conflicts.some(conflict=>conflict.key===key));
  if(useMine)paths.forEach((path,index)=>write(draft,path,local[index]));
 }
 // Derived totals are recalculated at submit. Protected status/paid/source/IDs
 // are inherited from latest, never from a conflict choice.
 return {draft,conflicts};
}
