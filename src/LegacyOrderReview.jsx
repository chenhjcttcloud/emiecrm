import React,{useEffect,useRef,useState} from 'react';
import OrderSelect from './OrderSelect';
import {hasLegacyApproval,legacyMappingProducts,legacyOwnerAccounts,legacyReviewBody} from './legacyHistoryModel';

export default function LegacyOrderReview({order,api,customers,products,revision,canReview,onState}){
 const[policy,setPolicy]=useState(null),[loading,setLoading]=useState(true),[error,setError]=useState(''),[saved,setSaved]=useState('');
 const[customerId,setCustomerId]=useState(order.customerId||''),[mappings,setMappings]=useState({}),[evidence,setEvidence]=useState('');
 const[independent,setIndependent]=useState(false),[unshipped,setUnshipped]=useState(false),[noErp,setNoErp]=useState(false),[busy,setBusy]=useState(false);
 const[users,setUsers]=useState([]),[ownerAccount,setOwnerAccount]=useState(''),[ownerLoading,setOwnerLoading]=useState(false),[ownerError,setOwnerError]=useState(''),[ownerReload,setOwnerReload]=useState(0);
 const submitting=useRef(false);
 useEffect(()=>{let current=true;setLoading(true);api(`legacy/history/orders/${encodeURIComponent(order.id)}/policy`).then(result=>{if(current)setPolicy(result)}).catch(failure=>{if(current)setError(failure.message||'读取来源核对状态失败')}).finally(()=>{if(current)setLoading(false)});return()=>{current=false}},[api,order.id]);
 useEffect(()=>{if(!canReview)return;let current=true;setOwnerLoading(true);setOwnerError('');api('system/users').then(rows=>{if(!Array.isArray(rows))throw Error('账号列表格式无效');if(current)setUsers(rows)}).catch(failure=>{if(current)setOwnerError(failure.message||'无法读取续办账号')}).finally(()=>{if(current)setOwnerLoading(false)});return()=>{current=false}},[api,canReview,ownerReload]);
 const choices=legacyMappingProducts(products);
 async function submit(event){
  event.preventDefault();if(submitting.current||!canReview)return;
  setError('');setSaved('');let body;
  try{body=legacyReviewBody({revision,customerId,ownerAccount,mappings,evidence,independentOrderConfirmed:independent,noPreviousShipmentConfirmed:unshipped,noExistingErpOrderConfirmed:noErp},{customers,products,users,itemCount:order.items?.length??0,originalCustomerId:order.customerId||''})}
  catch(failure){setError(failure.message);return;}
  submitting.current=true;setBusy(true);
  try{
   const result=await api(`legacy/history/orders/${encodeURIComponent(order.id)}/review`,body);
   if(result.state)onState?.(result.state);if(result.policy)setPolicy(result.policy);
   setIndependent(false);setUnshipped(false);setNoErp(false);setMappings({});setOwnerAccount('');setEvidence('');setSaved('核对已保存。发起审批和发货仍需分别执行原业务操作。');
  }catch(failure){setError(failure.message||'保存核对失败')}
  finally{submitting.current=false;setBusy(false)}
 }
 return <section className="legacy-order-review" aria-label="历史单据核对续办"><h3>核对续办</h3>
  <p className="form-hint">{loading?'正在读取核对状态…':hasLegacyApproval(order)
   ?policy?.approvalReady===true?'历史审批已保留，来源核对已完成。':'已保留历史审批。续办前请核实客户、商品、金额和来源。'
   :policy?.approvalReady===true?'来源核对已完成，可按订单当前状态办理真实审批。':'客户、商品、金额及独立来源须核实后才能补审。'}{policy?.shipmentVerified===true?'未发货及ERP依据已记录。':'发货前还须核实既有ERP单据及是否已经发货。'}</p>
  {policy?.ownerAccount&&<p className="form-hint">当前续办负责人：{policy.continuationOwnerDisplayName||policy.ownerAccount}。历史签单人保持原记录，不改变历史业绩归属。</p>}
  {error&&<p className="system-error" role="alert">{error}</p>}{saved&&<p className="legacy-review-success" role="status">{saved}</p>}
  {canReview?<details><summary>填写核实依据与映射</summary><form onSubmit={submit}>
   <OrderSelect label="续办负责人（用于当前新审批）" value={ownerAccount} disabled={busy||ownerLoading||Boolean(ownerError)} options={legacyOwnerAccounts(users).map(user=>({value:user.name,label:user.displayName||user.name,detail:user.name}))} placeholder={ownerLoading?'正在读取账号…':'保留当前负责人或明确选择承接账号'} onChange={setOwnerAccount}/>
   {ownerError&&<p className="form-hint" role="alert">{ownerError} <button type="button" className="link-btn" onClick={()=>setOwnerReload(value=>value+1)}>重新读取</button></p>}
   <p className="form-hint">仅负责人变更可单独保存，无需勾选尚未核实的事实；历史签单人与业绩归属保持不变。</p>
   <OrderSelect label="对应客户" value={customerId} disabled={busy} options={customers.map(customer=>({value:customer.id,label:customer.name,detail:customer.entity||customer.id}))} placeholder="选择现有客户" onChange={setCustomerId}/>
   {Boolean(order.items?.length)&&<div className="legacy-review-items"><h4>商品对应</h4>{order.items.map((item,index)=>{
    const current=products.find(product=>product.id===item.product);
    return <div key={index}><p>第 {index+1} 行：{current?.name||item.name||item.product||'来源商品待核实'}<small>数量与单价保持原值。</small></p><OrderSelect label={`第${index+1}行对应聚水潭商品`} value={mappings[index]||''} disabled={busy} options={choices.map(product=>({value:product.id,label:product.name,detail:product.jstSku}))} placeholder="保留当前映射或选择已启用SKU" onChange={id=>setMappings(previous=>({...previous,[index]:id}))}/></div>;
   })}</div>}
   <label className="field"><span>核实依据</span><textarea value={evidence} onChange={event=>setEvidence(event.target.value)} disabled={busy} maxLength={2000} placeholder="填写核对过的原始单据、客户商品对应及业务确认依据，至少10字。"/></label>
   <div className="legacy-review-confirmations">
    <label><input type="checkbox" checked={independent} disabled={busy} onChange={event=>setIndependent(event.target.checked)}/><span>已核实这是独立业务单据，与现有订单不重复。</span></label>
    <label><input type="checkbox" checked={unshipped} disabled={busy} onChange={event=>setUnshipped(event.target.checked)}/><span>已核实该笔业务尚未发货。</span></label>
    <label><input type="checkbox" checked={noErp} disabled={busy} onChange={event=>setNoErp(event.target.checked)}/><span>已核实该笔业务尚未生成ERP订单。</span></label>
   </div>
   <p className="form-hint">仅勾选有依据的事实。保存核对不会发起审批、推单或发货。</p><button type="submit" className="secondary" disabled={busy}>{busy?'正在保存…':'保存核对'}</button>
  </form></details>:<p className="form-hint">请管理员完成来源核对和商品映射，业务审批与发货权限沿用现有设置。</p>}
 </section>;
}
