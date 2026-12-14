// Local synthetic HTTP fixture helpers. No application database or external API.
import {createHash} from 'node:crypto';
const pick=(row,keys)=>Object.fromEntries(keys.filter(key=>Object.hasOwn(row,key)).map(key=>[key,row[key]]));
const customerKeys=['id','name','entity','owner','contact','phone'];
const productKeys=['id','name','code','jstSku','source','jstEnvironment','enabled','historicalOnly','model','category','unit','price'];
const token=value=>createHash('sha256').update(JSON.stringify(value)).digest('hex');
const fail=(status,message)=>{const error=Error(message);error.status=status;throw error};
export function fixtureEditorContext(state,{orderId,approval,shipment,taxTransfer}={}){
 const order=orderId?state.orders.find(row=>row.id===orderId&&!row.deletedAt):null;
 if(orderId&&!order)fail(404,'订单不存在');
 const customers=state.customers.map(row=>pick(row,customerKeys)),products=state.products.map(row=>pick(row,productKeys));
 return {editorContext:true,displayOnly:true,revision:state.revision,order,orderEtag:order?token(order):null,customers,products,
  owners:[...new Set([...state.orders,...state.customers].map(row=>row.owner).filter(Boolean))],
  referenceEtags:{customers:Object.fromEntries(customers.map(row=>[row.id,token(row)])),products:Object.fromEntries(products.map(row=>[row.id,token(row)]))},
  ...(approval?.orderId===orderId?{approval}:{}),...(shipment?.orderId===orderId?{shipment}:{}),...(taxTransfer?{taxTransfer}:{})};
}
export function fixtureApplyEditorCommand(state,body,operation){
 const id=body.order.id,prior=state.orders.find(row=>row.id===id),context=fixtureEditorContext(state,{orderId:prior?id:undefined});
 if(body.baseOrderEtag!==context.orderEtag)fail(409,'当前订单已由其他操作更新，请刷新并核对');
 const {customer,products}=body.references;
 const notesOnly=Object.keys(body.order).every(key=>['id','note','attachments'].includes(key));
 if(!notesOnly&&(context.referenceEtags.customers[customer.id]!==customer.etag||products.some(row=>context.referenceEtags.products[row.id]!==row.etag)))fail(409,'客户或商品资料已更新，请刷新并核对');
 const order={...prior,...structuredClone(body.order),paid:prior?.paid??0,status:operation==='submit'?'审批中':prior&&body.order.status!=='草稿'?prior.status:'草稿'};
 const next={...state,revision:state.revision+1,orders:prior?state.orders.map(row=>row.id===id?order:row):[order,...state.orders]};
 const result={compact:true,requestId:body.requestId,order,revision:next.revision,orderEtag:token(order),
  ...(operation==='submit'?{approval:{orderId:id,status:'QUEUED',instanceCode:'synthetic-'+body.requestId}}:{})};
 return {state:next,result};
}
