import JushuitanExternalDifference from './JushuitanExternalDifference';
import JushuitanAuthorization from './JushuitanAuthorization';
import {useWarehouseProducts,WarehouseProductStatus} from './WarehouseProducts';
import React,{useState,useEffect,useRef,useCallback} from 'react';
import {orderAmounts} from './orderMoney';
import {orderNumber} from './orderNumber';
import {canEditShipmentOrder,jstNativeStatusLabel,shippingWarehouseId} from './feishuApprovalModel';
import {isCompletedLegacyOrder} from './legacyHistoryModel';
import {externalApprovalLabel,externalApprovalNeedsPolling,shipmentPollingDelay} from './externalApprovalModel';
import {ChangeRows,useChangeApprovalPreview} from './ChangeApprovalPreview';

const labels={SUBMITTING:'提交中',UNKNOWN:'待核对',FAILED:'提交失败',ACCEPTED:'待发货',PARTIAL:'部分发货',SHIPPED:'已发货',EXCEPTION:'聚水潭异常',CANCELLED:'已取消'};
export const shipmentProgressLabel=record=>jstNativeStatusLabel(record?.nativeStatus)||(record?(record.creditFulfillment&&record.status==='ACCEPTED'?'聚水潭已接单 / 待核对审核进度':labels[record.status]||'待核对'):'未提交');
export const shipmentLabel=record=>{
 const change=record?.externalDifference;
 if(!change)return shipmentProgressLabel(record);
 if(change.approvalMode==='JST_CONFIRM')return '聚水潭变更待确认';
 if(change.approvalMode==='JST_REVIEW')return '聚水潭变更待核对';
 return record.externalApproval?'聚水潭变更'+externalApprovalLabel(record.externalApproval):'聚水潭变更待核对';
};
export function useJushuitan(api,revision,needsShipments=true){
 const[records,setRecords]=useState({});const[config,setConfig]=useState(null);const[error,setError]=useState('');
 const mounted=useRef(false),inFlight=useRef(null),currentApi=useRef(api),updateVersion=useRef(0);currentApi.current=api;
 useEffect(()=>{mounted.current=true;return()=>{mounted.current=false}},[]);
 const refreshShipments=useCallback(()=>{
  if(inFlight.current)return inFlight.current;
  const version=updateVersion.current;
  const request=api('jst/shipments').then(rows=>{
   if(mounted.current&&currentApi.current===api&&version===updateVersion.current){setRecords(Object.fromEntries(rows.map(r=>[r.orderId,r])));setError('')}
   return rows;
  }).catch(e=>{if(mounted.current&&currentApi.current===api)setError(e.message);throw e})
   .finally(()=>{if(inFlight.current===request)inFlight.current=null});
  inFlight.current=request;return request;
 },[api]);
 const pollDelay=shipmentPollingDelay(records);
 useEffect(()=>{
  if(revision==null)return;let active=true;
  const load=()=>{
   if(document.visibilityState==='hidden')return;
   api('jst/config').then(value=>{if(active)setConfig(value)}).catch(e=>{if(active)setError(e.message)});
   if(needsShipments)void refreshShipments().catch(()=>{});
  };
  load();const timer=setInterval(load,pollDelay);
  window.addEventListener('focus',load);document.addEventListener('visibilitychange',load);
  return()=>{active=false;clearInterval(timer);window.removeEventListener('focus',load);document.removeEventListener('visibilitychange',load)};
 },[api,revision,refreshShipments,pollDelay,needsShipments]);
 return {records,config,error,refreshShipments,update:record=>{updateVersion.current++;setRecords(rows=>({...rows,[record.orderId]:record}))}};
}
const changeTitles={CANCEL_CRM:'取消销售订单并同步聚水潭',CORE:'关联变更单',CORE_MANUAL:'核对手工取消并重推',ADDRESS:'变更收件信息',REMARK:'变更发货备注',CANCEL:'取消发货订单'};
const recipientFields=[['name','收件人','receiver_name'],['phone','联系电话','receiver_mobile'],['province','省','receiver_state'],
 ['city','市','receiver_city'],['district','区/县','receiver_district'],['address','详细地址','receiver_address']];
function shipmentPreview(body,record,shippingOrder,db,warehouses){
 const current=record.request,rows=[];
 let impact='审批通过后，仍需有执行权限的人员在发货详情中执行。';
 if(body.kind==='REMARK'){
  if((current.remark||'')!==body.remark)rows.push(['发货备注',current.remark,body.remark||'清空备注']);
  impact+='执行后覆盖聚水潭卖家备注，保留 CRM 订单备注。';
 }else if(body.kind==='ADDRESS'){
  for(const [key,label,field] of recipientFields){
   if((current[field]||'')!==body.recipient[key])rows.push([label,current[field],body.recipient[key]]);
  }
  impact+='执行后将按新的收件信息发货。';
 }else if(body.kind==='CANCEL'){
  rows.push(['发货订单',record.soId||record.oId,'取消发货']);
  if(body.cancelCrm){
   rows.push(['CRM 销售订单','已批准','核对后作废']);
   impact='确认后立即向聚水潭发送取消请求，无需审批。核实取消且无出库、无收款后，CRM 同步作废并移除业绩和待回款。此操作无法恢复。';
  }else impact+='仅取消聚水潭发货单，保留原订单和收款记录，退款需另行处理。';
 }else if(body.kind==='AMEND'){
  const warehouse=id=>warehouses.find(w=>String(w.id)===String(id))?.name||String(id||'未指定');
  const goods=(items,mappings)=>items.map(({product,qty,price},i)=>{
   const sku=mappings?.[i]?.skuId||mappings?.[i]?.sku_id;
   return (db.products.find(p=>p.id===product)?.name||product)+(sku?'（'+sku+'）':'')+' · '+qty+' 件 × ¥'+price;
  }).join('\n');
  const {total}=orderAmounts(body.items,shippingOrder.freight);
  rows.push(['仓库',warehouse(current.wms_co_id),warehouse(body.warehouseId)],
   ['商品 / 数量 / 单价',goods(shippingOrder.items,current.items),goods(body.items,body.mappings)],
   ['金额','¥ '+Number(shippingOrder.total).toFixed(2),'¥ '+Number(total).toFixed(2)]);
  impact+=(body.manualCancellation?'先核对手工取消结果。':'先取消旧发货单。')+'差额 ¥ '+(total-Number(shippingOrder.total)).toFixed(2)+'，如有补收或退款需登记后再推送新单。';
 }
 return {rows,impact};
}

export default function ShipmentDialog({onCancellation,order,requesterName,db,api,record,config,onUpdate,onClose,DialogLayer,canWrite:writeAllowed,canSettle:settleAllowed,paymentMethods=[],canRequestExternalApproval=false}){
 const completedHistory=isCompletedLegacyOrder(order),canWrite=writeAllowed&&!completedHistory,canSettle=settleAllowed&&!completedHistory;
 const isSubmitter=canRequestExternalApproval&&!completedHistory&&record?.canSubmitForOrder===true;
 const canEdit=canRequestExternalApproval&&!completedHistory&&canEditShipmentOrder(record);
 const [approvalVersion,setApprovalVersion]=useState('');
 const confirmation=useChangeApprovalPreview(JSON.stringify([order?.id,record?.editVersion||record?.updatedAt,record?.externalApproval?.id,
  record?.externalApproval?.status,record?.externalDifference?.id,record?.signerName,record?.submitterName,requesterName,isSubmitter,canEdit,config?.changesEnabled,config?.cancellationEnabled,config?.uploadsEnabled]));
 const[replacementWarehouse,setReplacementWarehouse]=useState('');
 const[lines,setLines]=useState([]);const[settlement,setSettlement]=useState({amount:'',method:'',reference:''});const[changeKind,setChangeKind]=useState('');const[reason,setReason]=useState('');const[remark,setRemark]=useState('');const[changeVersion,setChangeVersion]=useState('');const[form,setForm]=useState(null);const[shops,setShops]=useState([]);const[warehouses,setWarehouses]=useState([]);const[busy,setBusy]=useState(false);const[error,setError]=useState('');const[stocks,setStocks]=useState({});
 useEffect(()=>{if(!order){setForm(null);return}let active=true;setError('');setStocks({});setSettlement({amount:'',method:'',reference:''});setChangeKind('');setReason('');setRemark('');
 const shippingOrder=record?.effectiveOrder||order;
 const c=db.customers.find(c=>c.id===order.customerId)||{};const prior=record?.request;
 setForm({shopId:prior?.shop_id||'',warehouseId:shippingWarehouseId(order,record),recipient:{name:prior?.receiver_name||c.contact||'',phone:prior?.receiver_mobile||c.phone||'',province:prior?.receiver_state||'',city:prior?.receiver_city||'',district:prior?.receiver_district||'',address:prior?.receiver_address||''},items:(shippingOrder.items||[]).map((line,i)=>({skuId:prior?.items?.[i]?.sku_id||db.products.find(p=>p.id===line.product)?.jstSku||''}))});
 if(config?.configured&&(canWrite||canEdit))Promise.all([canWrite?api('jst/shops'):[],api('jst/warehouses')]).then(([rows,ws])=>{if(active){setShops(rows);setWarehouses(ws)}}).catch(e=>{if(active)setError(e.message)});
 return()=>{active=false};},[order?.id,record?.soId,config?.configured,canWrite,canEdit]);
 useEffect(()=>{if(record?.externalDifference)setChangeKind('')},[record?.externalDifference?.id]);
 useEffect(()=>{setSettlement({amount:'',method:'',reference:''})},[order?.id,record?.amendment?.id]);
 useEffect(()=>{
  if(!record?.request||changeKind)return;
  const r=record.request;
  setForm(f=>f?{...f,shopId:r.shop_id||'',warehouseId:r.wms_co_id||'',items:(r.items||[]).map(line=>({skuId:line.sku_id||''})),recipient:{name:r.receiver_name||'',phone:r.receiver_mobile||'',province:r.receiver_state||'',city:r.receiver_city||'',district:r.receiver_district||'',address:r.receiver_address||''}}:f);
 },[record?.request,changeKind]);
 useEffect(()=>{
  if(order?.id&&record?.orderId===order.id&&record?.change?.crmResult==='CANCELLED'&&order.status==='已批准')onCancellation?.();
 },[order?.id,record?.orderId,record?.change?.crmResult]);
 const manualCancellation=changeKind==='CORE_MANUAL';
 const replacing=changeKind==='CORE'||manualCancellation;
 const replacement=warehouses.find(warehouse=>String(warehouse.id)===String(replacementWarehouse));
 const selectedReplacementWarehouse=replacement?replacementWarehouse:'';
 const replacementCatalog=useWarehouseProducts(api,replacing&&order?selectedReplacementWarehouse:'',replacing?db.products:null,lines);
 const loadingProducts=replacementCatalog.loading||Boolean(replacementCatalog.error);
 if(!order||!form)return null;
 const editable=canWrite&&(!record||(record.status==='FAILED'&&!record.upstreamAttempted));
 const canSubmit=!record?.creditFulfillment&&canWrite&&config?.configured&&config?.uploadsEnabled&&!record?.externalDifference&&(!record||record.status==='FAILED');
 const shippingOrder=record?.effectiveOrder||order;
 const replacementTotal=replacing?orderAmounts(lines,shippingOrder.freight).total:null;
 const amendment=record?.amendment;const activeAmendment=amendment&&!['COMPLETE','ABANDONED'].includes(amendment.status);
 const amendmentLabels={DRAFT:'待取消原单',WAIT_CANCEL:'原单取消待核对',AWAITING_FUNDS:'待登记补收或退款',READY:'待推送新单',SUBMITTING:'新单提交中',UNKNOWN:'新单结果待核对',FAILED:'新单提交失败',COMPLETE:'已生效',ABANDONED:'已放弃'};
 const unresolved=['PENDING','UNKNOWN'].includes(record?.change?.status);
 const pendingApproval=record?.externalApproval;
 const approvedAction=pendingApproval?.approvalMode==='SHIPMENT_ACTION'&&pendingApproval?.status==='APPROVED'&&pendingApproval?.applicationStatus==='AUTHORIZED'&&!record?.externalDifference;
 const approvalLocked=approvedAction||externalApprovalNeedsPolling(pendingApproval)||pendingApproval?.applicationStatus==='APPLY_BLOCKED';
 const canManage=canRequestExternalApproval&&!completedHistory&&!approvalLocked&&config?.configured&&record?.oId>0&&record.request
  &&!unresolved&&!activeAmendment&&!record?.externalDifference;
 const canChange=canManage&&config?.changesEnabled&&['ACCEPTED','EXCEPTION'].includes(record?.status);
 const canCancelSale=canManage&&(config?.changesEnabled||config?.cancellationEnabled)&&record.creditFulfillment&&
  order.status==='已批准'&&order.paid!=null&&Number(order.paid)===0&&['ACCEPTED','EXCEPTION'].includes(record.status)&&!record.shipments?.length;
 const canReplaceManually=!record?.creditFulfillment&&canManage&&config?.uploadsEnabled&&['ACCEPTED','EXCEPTION','CANCELLED'].includes(record?.status);
 const version=record?.editVersion||record?.updatedAt;
 const currentApprovalId=pendingApproval?.id||'';
 function canStart(kind){
  switch(kind){
   case 'CANCEL_CRM': return isSubmitter&&canCancelSale;
   case 'CANCEL': return isSubmitter&&canChange;
   case 'CORE_MANUAL': return canEdit&&canReplaceManually;
   case 'CORE': return canEdit&&canChange&&!record.creditFulfillment&&config.uploadsEnabled;
   case 'ADDRESS': case 'REMARK': return canEdit&&canChange;
   default: return false;
  }
 }
 const canApply=canStart(changeKind)&&changeVersion===version&&approvalVersion===currentApprovalId;

 function beginChange(kind){
  if(!canStart(kind))return;
  setChangeKind(kind);
  setChangeVersion(version);
  setApprovalVersion(currentApprovalId);
  setReason('');
  setError('');
  const request=record.request;
  setRemark(request.remark||'');
  if(kind==='CORE'||kind==='CORE_MANUAL'){
   setLines(shippingOrder.items.map((line,index)=>({...line,skuId:request.items?.[index]?.sku_id||''})));
   setReplacementWarehouse(request.wms_co_id||'');
  }
  setForm(current=>({...current,recipient:{
   name:request.receiver_name||'',phone:request.receiver_mobile||'',province:request.receiver_state||'',
   city:request.receiver_city||'',district:request.receiver_district||'',address:request.receiver_address||''
  }}));
 }

 async function exportExternal(){if(busy)return;setBusy(true);setError('');try{const history=await api('jst/orders/'+encodeURIComponent(order.id)+'/external/history');const url=URL.createObjectURL(new Blob([JSON.stringify(history,null,2)],{type:'application/json;charset=utf-8'}));const link=document.createElement('a');link.href=url;link.download=orderNumber(order).replace(/[^a-zA-Z0-9_-]/g,'_')+'-聚水潭变更记录.json';document.body.appendChild(link);link.click();link.remove();setTimeout(()=>URL.revokeObjectURL(url),1000)}catch(e){setError(e.message)}finally{setBusy(false)}}
 async function confirmExternal(body){if(busy)return;setBusy(true);setError('');try{onUpdate(await api('jst/orders/'+encodeURIComponent(order.id)+'/external/confirm',body))}catch(e){setError(e.message);try{onUpdate(await api('jst/orders/'+encodeURIComponent(order.id)+'/sync',{}))}catch{}}finally{setBusy(false)}}
 async function continueAmend(abandon=false){if(busy)return;setBusy(true);setError('');try{onUpdate(await api('jst/orders/'+encodeURIComponent(order.id)+'/amend/continue',{...settlement,abandon}));setSettlement({amount:'',method:'',reference:''})}catch(e){setError(e.message)}finally{setBusy(false)}}
 async function change(e){
  e.preventDefault();
  if(busy||!canApply||!reason.trim())return;
  if(replacing&&(!selectedReplacementWarehouse||replacementCatalog.problem||replacementTotal===null)){
   setError(replacementCatalog.problem||'请核对仓库和商品明细');return;
  }
  const body={kind:replacing?'AMEND':changeKind,version:changeVersion,originalVersion:approvalVersion,reason:reason.trim()};
  if(changeKind==='CANCEL_CRM')Object.assign(body,{kind:'CANCEL',cancelCrm:true});
  if(changeKind==='REMARK')body.remark=remark;
  if(changeKind==='ADDRESS')body.recipient=form.recipient;
  if(replacing)Object.assign(body,{manualCancellation,warehouseId:Number(selectedReplacementWarehouse),
   items:lines.map(({product,qty,price})=>({product,qty:Number(qty),price:Number(price)})),
   mappings:lines.map(line=>({skuId:line.skuId}))});
  const {rows,impact}=shipmentPreview(body,record,shippingOrder,db,warehouses);
  if(!rows.length){setError('请先修改发货信息，再预览变更');return}
  setError('');
  if(!await confirmation.preview({directCancellation:body.cancelCrm,title:changeTitles[changeKind],order,requesterName:body.cancelCrm?undefined:requesterName,signerName:record.signerName,submitterName:record.submitterName,
    reason:body.reason,impact,children:<ChangeRows rows={rows}/>}))return;
  setBusy(true);
  try{
   const path='jst/orders/'+encodeURIComponent(order.id);
   const r=body.cancelCrm
    ?await api(path+'/cancel-sale',{reason:body.reason,version:body.version,confirmed:true})
    :await api(path+'/external/approval/shipment',{...body,confirmed:true});
   onUpdate(r);setChangeKind('');
  }catch(e){setError(e.message)}finally{setBusy(false)}
 }
 async function executeApproved(){
  if(busy||!approvedAction||!window.confirm('确认执行已批准的「'+pendingApproval.actionLabel+'」？请先在飞书核对已批准的内容。'))return;
  setBusy(true);setError('');
  try{
   const r=await api('jst/orders/'+encodeURIComponent(order.id)+'/external/approval/execute',{approvalId:pendingApproval.id});
   onUpdate(r);
   if(r.change?.message&&r.change.status!=='CONFIRMED')setError(r.change.message);
  }catch(e){setError(e.message)}finally{setBusy(false)}
 }
 async function submit(e){e.preventDefault();if(busy||!canSubmit)return;setError('');setBusy(true);try{const r=await api('jst/orders/'+encodeURIComponent(order.id)+'/submit',{...form,shopId:Number(form.shopId),warehouseId:Number(form.warehouseId)});onUpdate(r);if(['FAILED','UNKNOWN'].includes(r.status))setError(r.message)}catch(e){setError(e.message)}finally{setBusy(false)}}
 async function sync(){setBusy(true);setError('');try{onUpdate(await api('jst/orders/'+encodeURIComponent(order.id)+'/sync',{}))}catch(e){setError(e.message)}finally{setBusy(false)}}
 async function stock(index){setBusy(true);setError('');try{const rows=await api('jst/inventory',{skuId:(form.items[index]?.skuId||record?.request?.items?.[index]?.sku_id||''),warehouseId:Number(form.warehouseId)});setStocks(s=>({...s,[index]:rows}))}catch(e){setError(e.message)}finally{setBusy(false)}}
 return <DialogLayer open={!!order} onClose={()=>{if(!busy)onClose()}} kind="drawer" label="提交发货与物流进度"><form className="drawer" onClick={e=>e.stopPropagation()} onSubmit={changeKind?change:submit}><div className="modal-title"><h2>发货与物流进度</h2><button type="button" disabled={busy} onClick={onClose} aria-label="关闭">×</button></div><div className="modal-body jst-form">
 <p className="jst-environment">{completedHistory?'历史发货记录':config?.environment==='production'?'正式环境 · 提交后将进入聚水潭仓库流程':'测试环境 · 仅用于联调，禁止实际投递'}</p>
 <JushuitanAuthorization authorization={config?.authorization}/>
 <JushuitanExternalDifference products={db.products} order={order} record={record} busy={busy} canWrite={canWrite} canSettle={canSettle} paymentMethods={paymentMethods} onConfirm={confirmExternal} onExport={exportExternal} api={api} onUpdate={onUpdate} canRequestExternalApproval={canRequestExternalApproval&&!completedHistory}/>
 {config?.configured&&!config?.uploadsEnabled&&<p role="status">当前为只读连接，订单推送尚未开启。</p>}
 {!config?.configured&&<p role="alert">尚未配置云端服务，请联系管理员。</p>}
 <div className="read-field">CRM订单<p>{orderNumber(order)} · {order.customer}</p><small>原订单金额 ¥ {Number(order.total).toFixed(2)}{Number(order.freight)>0&&<>（含运费 ¥ {Number(order.freight).toFixed(2)}）</>} · 原单已收 ¥ {Number(order.paid||0).toFixed(2)}{record?.effectiveOrder&&<> · 当前执行金额 ¥ {Number(shippingOrder.total).toFixed(2)}</>}</small></div>
 <p>{completedHistory?'历史流程已完成（用户确认），保留已有聚水潭发货和物流记录供查阅。':record?.creditFulfillment?'本单按账期挂账推送。聚水潭显示已付时，CRM 实收仍以实际到账为准。可在此核对仓库、物流及收件信息。':'批准且全额收款的销售订单可提交。提交后可在此变更收件信息、发货备注或取消发货。在 CRM 修改商品、数量或金额需通过关联变更单处理，原订单及收款记录保留。'}</p>
 {record&&<section className="jst-progress"><strong>{shipmentLabel(record)}</strong><p>{record.message}</p>{record.syncError&&<p role="alert">{record.syncError}（保留上次状态）</p>}<small>聚水潭订单号：{record.soId}<br/>内部单号：{record.oId||'待回传'}<br/>最后同步：{record.lastSyncedAt?new Date(record.lastSyncedAt).toLocaleString():'尚未同步'}</small></section>}
 {record?.change&&<section className="jst-progress" role="status"><strong>订单变更 · {{PENDING:'待核对',UNKNOWN:'结果待核对',CONFIRMED:'已生效',REJECTED:'已拒绝'}[record.change.status]||record.change.status}</strong><p>{record.change.message}</p><small>操作人：{record.change.operator} · 原因：{record.change.reason}</small></section>}
 {record&&!config?.changesEnabled&&!config?.cancellationEnabled&&<p>订单变更服务尚未启用，请联系管理员开通接口并启用同步服务。</p>}
 {record?.status==='CANCELLED'&&record.creditFulfillment&&order.status==='已批准'&&<p role="status">聚水潭已取消，CRM 订单仍然有效。请原提交人核对后在订单列表的“操作”中确认是否作废。</p>}
 {approvedAction&&canWrite&&<div className="management-actions">
  <button type="button" className="primary" disabled={busy} onClick={executeApproved}>执行已批准的变更</button>
 </div>}
 {confirmation.dialog}
 {(canChange||canReplaceManually)&&<p>{canEdit?'':'请联系'}提交人{record.submitterName&&'（'+record.submitterName+'）'}或管理员{canEdit?'可':''}申请修改。</p>}
 {(canChange||canCancelSale)&&<p>取消操作仅限原提交人。</p>}
 {!changeKind&&(canStart('ADDRESS')||canStart('CORE_MANUAL')||canStart('CANCEL')||canStart('CANCEL_CRM'))&&<div className="management-actions">
  {canStart('CANCEL_CRM')&&<button type="button" className="secondary" disabled={busy} onClick={()=>beginChange('CANCEL_CRM')}>取消销售订单并同步聚水潭</button>}
  {canStart('CORE')&&<button type="button" className="secondary" disabled={busy} onClick={()=>beginChange('CORE')}>变更商品与金额</button>}
  {canStart('CORE_MANUAL')&&<button type="button" className="secondary" disabled={busy} onClick={()=>beginChange('CORE_MANUAL')}>已在聚水潭取消，修改并重推</button>}
  {canStart('ADDRESS')&&<button type="button" className="secondary" disabled={busy} onClick={()=>beginChange('ADDRESS')}>变更收件信息</button>}
  {canStart('REMARK')&&<button type="button" className="secondary" disabled={busy} onClick={()=>beginChange('REMARK')}>变更发货备注</button>}
  {canStart('CANCEL')&&<button type="button" className="secondary" disabled={busy} onClick={()=>beginChange('CANCEL')}>取消发货订单</button>}
 </div>}
 {changeKind&&<section className="jst-progress"><h3>{changeTitles[changeKind]}</h3>{changeKind!=='CANCEL_CRM'&&<p>填写原因并预览后，确认提交至飞书。通过后由有发货操作权限的人员在这里执行，结果以聚水潭同步为准。</p>}{!canApply&&<p role="alert">发货记录或申请权限已变化，请重新核对后再编辑。</p>}{changeKind==='CANCEL_CRM'&&<p>提交人本人确认后直接取消，无需飞书审批。聚水潭取消成功且核对无出库、无收款后，CRM 订单同步作废。</p>}{changeKind==='CANCEL'&&<p>仅取消聚水潭发货订单，CRM原订单和收款保留；退款及重新下单需另行处理。</p>}<label className="field"><span>变更原因 *</span><input required maxLength={replacing?160:200} disabled={busy} value={reason} onChange={e=>setReason(e.target.value)}/></label>{replacing&&<>
  <p>{manualCancellation?'请先在聚水潭取消旧单。CRM 核对旧单状态和出库记录后，方可推送新单。':'保留原单及原收款，先取消旧发货单，再按差额补收或退款。'}</p>
  <p>当前单金额 ¥ {Number(shippingOrder.total).toFixed(2)}{Number(shippingOrder.freight)>0&&<> · 新单沿用运费 ¥ {Number(shippingOrder.freight).toFixed(2)}</>}</p>
  <label className="field">
   <span>新单发货仓库 *</span>
   <select required disabled={busy} value={selectedReplacementWarehouse} onChange={event=>setReplacementWarehouse(event.target.value)}>
    <option value="">请选择发货仓库</option>
    {warehouses.map(warehouse=><option key={warehouse.id} value={warehouse.id}>
     {warehouse.name}{warehouse.main?'（本仓）':''}（{warehouse.id}）
    </option>)}
   </select>
  </label>
  <WarehouseProductStatus catalog={replacementCatalog} name={replacement?.name} lines={lines}/>
  {lines.map((line,i)=><fieldset key={i} disabled={busy}><legend>商品 {i+1}</legend>
   <label className="field"><span>商品 *</span>
    <select required disabled={loadingProducts} value={line.product} aria-invalid={replacementCatalog.missing.has(line.product)||undefined}
     onChange={e=>{
      const p=replacementCatalog.available.find(p=>p.id===e.target.value);
      setLines(rows=>rows.map((r,n)=>n===i?{...r,product:p?.id||'',price:p?.price||0,skuId:p?.jstSku||''}:r));
     }}>
     <option value="">请选择商品</option>
     {line.product&&(loadingProducts||replacementCatalog.missing.has(line.product))&&
      <option disabled value={line.product}>{db.products.find(p=>p.id===line.product)?.name||line.skuId} · {loadingProducts?'待核对':'当前仓库无库存记录'}</option>}
     {replacementCatalog.available.map(p=><option key={p.id} value={p.id}>
      {p.name}（{p.jstSku}）{replacementCatalog.stock?' · 实物库存 '+replacementCatalog.stock.get(p.jstSku):''}
     </option>)}
    </select>
   </label>
   {[['qty','数量'],['price','单价'],['skuId','聚水潭SKU']].map(([key,label])=><label className="field" key={key}><span>{label} *</span><input readOnly={key==='skuId'} required type={key==='skuId'?'text':'number'} min={key==='qty'?1:0} step={key==='qty'?1:'0.000001'} maxLength={40} value={line[key]} onChange={e=>setLines(rows=>rows.map((r,n)=>n===i?{...r,[key]:e.target.value}:r))}/></label>)}<button type="button" className="link-btn" disabled={lines.length<=1} onClick={()=>setLines(rows=>rows.filter((_,n)=>n!==i))}>移除此商品</button></fieldset>)}<button type="button" className="secondary" disabled={busy||loadingProducts} onClick={()=>setLines(rows=>[...rows,{product:'',qty:1,price:0,skuId:''}])}>添加商品</button><p>变更后金额 ¥ {replacementTotal?.toFixed(2)??'请检查明细'} · 差额 ¥ {replacementTotal!==null?(replacementTotal-Number(shippingOrder.total)).toFixed(2):'—'}</p></>}{changeKind==='REMARK'&&<label className="field"><span>新的发货备注（覆盖聚水潭卖家备注）</span><textarea maxLength={400} disabled={busy} value={remark} onChange={e=>setRemark(e.target.value)}/></label>}</section>}
 {amendment&&<section className="jst-progress"><h3>关联变更单 · {amendmentLabels[amendment.status]||amendment.status}</h3><small>{amendment.id}</small><p>{amendment.reason}</p><p>原金额 ¥ {Number(amendment.before.total).toFixed(2)} → 新金额 ¥ {Number(amendment.effectiveOrder.total).toFixed(2)}<br/>{Number(amendment.difference)>0?'需补收':Number(amendment.difference)<0?'需退款':'无差额'} ¥ {Math.abs(Number(amendment.difference)).toFixed(2)}</p><p>原聚水潭单号：{amendment.oldSoId}<br/>新聚水潭单号：{amendment.newSoId}<br/>新单发货仓库：{warehouses.find(warehouse=>warehouse.id===amendment.request?.wms_co_id)?.name||amendment.request?.wms_co_id||'—'}</p>
 {amendment.cancellationVerifiedAt&&<p>已核对聚水潭手工取消，核对时间 {new Date(amendment.cancellationVerifiedAt).toLocaleString()}</p>}{amendment.message&&<p>{amendment.message}</p>}{amendment.settlement&&<p>差额已登记：¥ {Number(amendment.settlement.amount).toFixed(2)} · {amendment.settlement.method} · 流水号 {amendment.settlement.reference}</p>}{activeAmendment&&canWrite&&<>{amendment.status==='AWAITING_FUNDS'&&!amendment.settlement&&<><p>请先在银行或支付渠道完成实际{Number(amendment.difference)>0?'补收':'退款'}，再登记下方流水。本操作不会划转资金。</p><label className="field"><span>实际{Number(amendment.difference)>0?'补收':'退款'}金额</span><input disabled={!canSettle||busy} type="number" min="0.01" step="0.01" value={settlement.amount} onChange={e=>setSettlement({...settlement,amount:e.target.value})}/></label><label className="field"><span>收退款方式</span><select disabled={!canSettle||busy} value={settlement.method} onChange={e=>setSettlement({...settlement,method:e.target.value})}><option value="">请选择</option>{paymentMethods.map(name=><option key={name}>{name}</option>)}</select></label><label className="field"><span>银行/支付流水号</span><input disabled={!canSettle||busy} maxLength={100} value={settlement.reference} onChange={e=>setSettlement({...settlement,reference:e.target.value})}/></label>{!canSettle&&<p>请有收款权限的同事登记差额。</p>}</>}<button className="primary" type="button" disabled={busy||(amendment.status==='AWAITING_FUNDS'&&!canSettle)} onClick={()=>continueAmend()}>{busy?'处理中…':amendment.status==='AWAITING_FUNDS'?'确认差额已完成并推送新单':amendment.status==='READY'?'推送新发货单':'核对并继续变更'}</button>{amendment.status==='DRAFT'&&<button className="secondary" type="button" disabled={busy||unresolved} onClick={()=>continueAmend(true)}>放弃未执行变更单</button>}</>}</section>}
 {record?.amendments?.length>0&&<details><summary>历史关联变更单（{record.amendments.length}）</summary>{record.amendments.map(a=><p key={a.id}>{a.id} · {a.reason}<br/>¥ {Number(a.before.total).toFixed(2)} → ¥ {Number(a.effectiveOrder.total).toFixed(2)} · 差额 ¥ {Number(a.difference).toFixed(2)}<br/>{a.oldSoId} → {a.newSoId}</p>)}</details>}
 <label className="field"><span>聚水潭店铺 *</span><select required disabled={!editable||busy} value={form.shopId} onChange={e=>setForm({...form,shopId:e.target.value})}><option value="">请选择店铺</option>{record?.request?.shop_id&&!shops.some(s=>String(s.id)===String(form.shopId))&&<option value={form.shopId}>店铺 {form.shopId}</option>}{shops.map(shop=><option key={shop.id} value={shop.id}>{shop.name}（{shop.id}）</option>)}</select></label>
 <label className="field"><span>发货仓库 *</span><select required disabled={!editable||busy} value={form.warehouseId} onChange={e=>{setForm({...form,warehouseId:e.target.value});setStocks({})}}><option value="">请手工选择仓库</option>{form.warehouseId&&!warehouses.some(w=>String(w.id)===String(form.warehouseId))&&<option value={form.warehouseId}>仓库 {form.warehouseId}</option>}{warehouses.map(w=><option key={w.id} value={w.id}>{w.name}{w.main?'（本仓）':''}（{w.id}）</option>)}</select></label>
 {record?.warehouseMismatch&&<p role="alert">聚水潭实际仓库与手工选择不一致，请先核对仓库再发货。</p>}
 {record?.actualWarehouseIds?.length>0&&<p>聚水潭实际仓库：{[...new Set(record.actualWarehouseIds)].map(id=>warehouses.find(w=>w.id===id)?.name||id).join('、')}</p>}
 <fieldset disabled={(!editable&&changeKind!=='ADDRESS')||busy} className="jst-recipient"><legend>收货信息</legend>{recipientFields.map(([key,label])=><label className="field" key={key}><span>{label} *</span><input required maxLength={key==='address'?200:50} value={form.recipient[key]} onChange={e=>setForm({...form,recipient:{...form.recipient,[key]:e.target.value}})}/></label>)}</fieldset>
 <h3>商品 SKU 对应</h3>{(shippingOrder.items||[]).map((line,index)=><section className="jst-sku" key={index}><p>{db.products.find(p=>p.id===line.product)?.name||line.product} · {line.qty} 件</p><label className="field"><span>聚水潭 SKU *</span><input required maxLength={40} readOnly disabled={!editable||busy} value={(form.items[index]?.skuId||record?.request?.items?.[index]?.sku_id||'')} onChange={e=>setForm({...form,items:form.items.map((item,i)=>i===index?{skuId:e.target.value}:item)})}/></label><button className="link-btn" type="button" disabled={busy||!config?.configured||!form.warehouseId||!(form.items[index]?.skuId||record?.request?.items?.[index]?.sku_id||'')} onClick={()=>stock(index)}>查询库存</button>{stocks[index]&&<div className="jst-stock">{stocks[index].length?stocks[index].map((row,i)=><p key={i}>实物 {row.qty??0} · 订单占用 {row.order_lock??0} · 仓库待发 {row.pick_lock??0}</p>):'未找到库存记录'}<small>所选仓库的聚水潭实时库存快照，CRM不维护或扣减库存。</small></div>}</section>)}
 {record?.shipments?.length>0&&<section><h3>出库与物流</h3>{record.shipments.map(s=><div className="jst-progress" key={s.id}><strong>{s.company||'物流公司待回传'} · {s.trackingNumber||'单号待回传'}</strong><p>出库单 {s.id}</p>{s.items.map((line,i)=><p key={i}>{line.skuId} × {line.quantity}</p>)}</div>)}</section>}
 {record?.changes?.length>0&&<details><summary>订单变更记录（{record.changes.length}）</summary>{[...record.changes].reverse().map(c=><section className="jst-progress" key={c.id}><strong>{{ADDRESS:'收件信息',REMARK:'发货备注',CANCEL:'取消发货'}[c.kind]} · {c.status==='CONFIRMED'?'已生效':'已拒绝'}</strong><p>{c.reason} · {c.operator}</p><small>{new Date(c.createdAt).toLocaleString()}</small>{c.kind==='ADDRESS'&&<p>原收件信息：{c.before?.receiver_name} · {c.before?.receiver_mobile} · {c.before?.receiver_state}{c.before?.receiver_city}{c.before?.receiver_district}{c.before?.receiver_address}<br/>变更为：{c.target?.receiver_name} · {c.target?.receiver_mobile} · {c.target?.receiver_state}{c.target?.receiver_city}{c.target?.receiver_district}{c.target?.receiver_address}</p>}{c.kind==='REMARK'&&<p>原备注：{c.before?.remark}<br/>变更为：{c.target?.remark}</p>}</section>)}</details>}
 {record?.events?.length>0&&<details><summary>同步记录</summary>{[...record.events].reverse().map((event,i)=><p key={i}><small>{new Date(event.time).toLocaleString()} · {event.message}</small></p>)}</details>}
 {error&&<p role="alert" className="jst-error">{error}</p>}
 </div><div className="modal-footer"><button className="secondary" type="button" disabled={busy} onClick={onClose}>关闭</button>{record&&canWrite&&<button className="secondary" type="button" disabled={busy} onClick={sync}>{busy?'处理中…':'同步状态'}</button>}{changeKind&&<><button type="button" className="secondary" disabled={busy} onClick={()=>setChangeKind('')}>放弃变更</button><button type="submit" className="primary" disabled={busy||!canApply||!reason.trim()||(replacing&&(!selectedReplacementWarehouse||Boolean(replacementCatalog.problem)))}>{busy?'正在处理…':changeKind==='CANCEL_CRM'?'核对取消信息':'预览变更审批'}</button></>}{canSubmit&&!changeKind&&<button className="primary" type="submit" disabled={busy}>{busy?'正在提交…':record?'重试原订单':'提交发货'}</button>}</div></form></DialogLayer>;
}
