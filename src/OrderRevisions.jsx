import React,{useEffect,useRef,useState} from 'react';

const statusLabel={DRAFT:'修改中，待重新提交',SUBMITTED:'已提交重审'};
const timeLabel=value=>value&&Number.isFinite(new Date(value).getTime())?new Date(value).toLocaleString('zh-CN'):'—';

export default function OrderRevisions({order,api,stateRevision,canWrite=false,busy=false,showBlockedReason=false,workflow=null,onCapability,onReopened,onActiveRevision,onBusyChange}){
 const[data,setData]=useState(null),[loading,setLoading]=useState(true),[error,setError]=useState(''),[working,setWorking]=useState(false),[version,setVersion]=useState(0);
 const handlers=useRef({onReopened,onActiveRevision,onBusyChange,onCapability});handlers.current={onReopened,onActiveRevision,onBusyChange,onCapability};
 const alive=useRef(true),requesting=useRef(false);
 const path='orders/'+encodeURIComponent(order.id)+'/revisions';
 useEffect(()=>{alive.current=true;return()=>{alive.current=false}},[]);
 useEffect(()=>{
  let active=true;setLoading(true);setError('');handlers.current.onCapability?.(null);
  api(path).then(value=>{if(active){setData(value);handlers.current.onCapability?.(value);if(value.activeRevision?.status==='DRAFT'&&value.editMode==='ACTIVE_REVISION'&&value.canEditCore===true)handlers.current.onActiveRevision?.(value.activeRevision)}})
   .catch(problem=>{if(active)setError(problem.message||'读取订单修订记录失败')})
   .finally(()=>{if(active)setLoading(false)});
  return()=>{active=false};
 },[api,path,stateRevision,version]);
 async function reopen(){
  if(requesting.current||busy||!canWrite||!data?.canReopen)return;
  requesting.current=true;setWorking(true);setError('');handlers.current.onBusyChange?.(true);
  try{
   const result=await api(path,{revision:stateRevision});
   if(!alive.current)return;
   handlers.current.onReopened?.(result);handlers.current.onCapability?.({...result,editMode:result.editMode||(result.revision?'ACTIVE_REVISION':'DIRECT'),canEditCore:true});
   setData(value=>({...value,canReopen:false,editMode:result.editMode,activeRevision:result.revision??null,
    rows:result.revision?[...(value?.rows||[]).filter(row=>row.id!==result.revision.id),result.revision]:value?.rows||[]}));
  }catch(problem){if(alive.current)setError(problem.message||'核对旧单失败，订单仍保持锁定')}
  finally{requesting.current=false;if(alive.current)setWorking(false);handlers.current.onBusyChange?.(false)}
 }
 const rows=Array.isArray(data?.rows)?data.rows:[],active=data?.activeRevision;
 if(!loading&&!error&&!data?.canReopen&&!active&&!rows.length&&!workflow&&!(showBlockedReason&&data?.reason))return null;
 return <section className="feishu-flow order-revisions" aria-label="订单修订与重审">
  <div className="feishu-flow-heading"><h3>修改并重新提交</h3>{active&&<strong>{statusLabel[active.status]||active.status}</strong>}</div>
  {loading&&<p className="form-hint">正在核对修改条件及历史…</p>}
  {!loading&&data?.editMode==='DIRECT'&&data?.canEditCore&&<p className="feishu-flow-hint" role="status">{data.nextStep||'原订单未产生 ERP 执行任务，可直接修改后重新提交；保存草稿不会推送 ERP。'}</p>}
  {data?.canReopen&&active?.status!=='DRAFT'&&<><p className="feishu-flow-hint">{data.nextStep||'保留原 CRM 单号。系统将核对旧任务和资金记录，确认安全后开放客户、商品、数量、价格和收货信息；重新提交时建立新的关联 ERP 执行任务，旧任务和审批历史保留。'}</p>
   {canWrite&&<button type="button" className="secondary" disabled={busy||working||loading} onClick={reopen}>{working?'正在核对原任务…':'核对并开始修改'}</button>}
  </>}
  {active?.status==='DRAFT'&&<p className="feishu-flow-hint" role="status">已进入修订，保留原 CRM 单号。订单类型及账期履约方式沿用原单；保存草稿不会推送 ERP，提交后重新走飞书审批和 ERP 推送。</p>}
  {showBlockedReason&&!loading&&!data?.canReopen&&active?.status!=='DRAFT'&&data?.editMode!=='DIRECT'&&<div role="status"><p className="form-hint">{data?.reason||workflow?.message||'请核对原任务的执行情况后再开始修改。'}</p>{data?.nextStep&&data.nextStep!==data.reason&&<p className="form-hint">下一步：{data.nextStep}</p>}</div>}
  {error&&<p className="system-error" role="alert">{error} <button type="button" className="link-btn" disabled={working||busy} onClick={()=>setVersion(value=>value+1)}>重新读取</button></p>}
  {rows.length>0&&<details open><summary>修订及关联 ERP 历史（{rows.length}）</summary><div className="table-scroll"><table><thead><tr>{['修订','原 ERP 执行号','重审执行号','进度','操作时间'].map(label=><th key={label}>{label}</th>)}</tr></thead><tbody>{[...rows].reverse().map(row=><tr key={row.id}><td>{row.revisionNo}</td><td>{row.oldSoId||'—'}</td><td>{row.newSoId||'—'}</td><td>{statusLabel[row.status]||row.status}</td><td>{timeLabel(row.createdAt)}</td></tr>)}</tbody></table></div></details>}
 </section>;
}
