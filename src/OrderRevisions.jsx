import React,{useEffect,useRef,useState} from 'react';
import {createPortal} from 'react-dom';

const statusLabel={DRAFT:'修改中，待重新提交',SUBMITTED:'已提交重审'};
const timeLabel=value=>value&&Number.isFinite(new Date(value).getTime())?new Date(value).toLocaleString('zh-CN'):'—';

export default function OrderRevisions({order,api,stateRevision,canWrite=false,busy=false,showBlockedReason=false,workflow=null,footer=null,onSynced,onCapability,onReopened,onActiveRevision,onBusyChange}){
 const[data,setData]=useState(null),[loading,setLoading]=useState(true),[error,setError]=useState(''),[working,setWorking]=useState(false),[version,setVersion]=useState(0);
 const handlers=useRef();handlers.current={onSynced,onReopened,onActiveRevision,onBusyChange,onCapability};
 const panel=useRef(null),alive=useRef(true),requesting=useRef(false),autoStarted=useRef(false);
 const path='orders/'+encodeURIComponent(order.id)+'/revisions';
 useEffect(()=>{alive.current=true;return()=>{alive.current=false}},[]);
 useEffect(()=>{
  let active=true;setLoading(true);setData(null);setError('');handlers.current.onCapability?.(null);
  api(path).then(value=>{if(active){setData(value);handlers.current.onCapability?.(value,stateRevision);if(value.activeRevision?.status==='DRAFT'&&value.editMode==='ACTIVE_REVISION'&&value.canEditCore===true)handlers.current.onActiveRevision?.(value.activeRevision)}})
   .catch(problem=>{if(active)setError(problem.message||'读取订单修订记录失败')})
   .finally(()=>{if(active)setLoading(false)});
  return()=>{active=false};
 },[api,path,stateRevision,version]);
 const rows=Array.isArray(data?.rows)?data.rows:[],active=data?.activeRevision;
 const editing=active?.status==='DRAFT'&&data?.editMode==='ACTIVE_REVISION'&&data?.canEditCore;
 const direct=data?.editMode==='DIRECT'&&data?.canEditCore;
 const ready=data?.canReopen&&!active&&!loading;
 const blocked=showBlockedReason&&data?.editMode==='BLOCKED'&&!loading;
 const canSync=blocked&&workflow?.canSync&&!active;
 async function run(action){
  if(requesting.current||busy||!canWrite||loading||(action==='sync'?!canSync:!ready))return;
  const retrying=Boolean(error);
  panel.current?.scrollIntoView({block:'start'});
  autoStarted.current=true;
  requesting.current=true;setWorking(action);setError('');handlers.current.onBusyChange?.(true);
  try{
   let reopenedContext;
   if(action==='sync'){
    const record=await api('jst/orders/'+encodeURIComponent(order.id)+'/sync',{});
    if(!alive.current)return;
    if(record?.orderId!==order.id)throw Error('未获取到当前订单的聚水潭状态，请重试');
    if(record.syncError)throw Error(record.syncError);
    const context=await handlers.current.onSynced();
    if(!alive.current||!context)return;
    // One action checks the latest ERP state and, once the server confirms
    // eligibility, opens the revision using the freshly read business version.
    const capability=await api(path);
    if(!alive.current)return;
    setData(capability);handlers.current.onCapability?.(capability,context.revision);
    if(capability.canReopen&&!capability.activeRevision){
     setWorking('reopen');
     const result=await api(path,{revision:context.revision});
     if(!alive.current)return;
     reopenedContext=await handlers.current.onReopened(result);
    }
   }else{
    const context=retrying?await handlers.current.onSynced():null;
    if(!alive.current||(retrying&&!context))return;
    const result=await api(path,{revision:context?.revision??stateRevision});
    if(!alive.current)return;
    reopenedContext=await handlers.current.onReopened(result);
   }
   // A new editor context revision already triggers the history effect.
   // Only reread explicitly when the business version did not advance.
   if(alive.current&&(!reopenedContext||reopenedContext.revision===stateRevision)){setLoading(true);setVersion(value=>value+1)}
  }catch(problem){
   if(alive.current)setError(problem.message||(action==='sync'?'同步聚水潭失败，请重试':'核对旧单失败，订单仍保持锁定'));
  }finally{
   requesting.current=false;
   if(alive.current){setWorking(false);handlers.current.onBusyChange?.(false)}
  }
 }
 // The user has already chosen "修改并重新提交". A server-confirmed
 // revision can be opened immediately, while its core fields stay locked
 // until the live cancellation check and fresh editor context both succeed.
 useEffect(()=>{
  if(autoStarted.current||requesting.current||busy||!canWrite||!ready||workflow?.label!=='修改并重新提交')return;
  void run('reopen');
 },[ready,canWrite,busy,workflow?.label]);
 if(!loading&&!error&&!data?.canReopen&&!active&&!rows.length&&!workflow&&!blocked)return null;
 const title=working?'正在核对原订单，请稍候…':loading?'正在核对修改条件…':editing?'已进入修改':direct?'可直接修改':error?'订单修改条件待核对':ready?'核对通过后即可修改':canSync?'核对原订单后即可修改':blocked?'暂时只能修改备注和附件':'修订记录';
 const action=canWrite&&(ready||canSync)&&<button type="button" className="primary" disabled={busy||!!working} onClick={()=>run(ready?'reopen':'sync')}>
  {working==='sync'?'正在同步聚水潭…':working?'正在核对…':'核对并开始修改'}
 </button>;
 return <section ref={panel} className="feishu-flow order-revisions" aria-label="订单修订与重审" data-state={blocked?'blocked':editing||direct?'editable':'check'}>
  <div className="feishu-flow-heading">
   <h3 aria-live="polite">{title}</h3>
   {workflow?.progress&&!editing&&!direct&&<span>{workflow.progress}{workflow.syncedAt&&<time> · 上次同步 {timeLabel(workflow.syncedAt)}</time>}</span>}
  </div>
  {direct&&<p role="status">{data.nextStep||'可修改订单后重新提交。保存草稿不会推送聚水潭。'}</p>}
  {ready&&<p>{workflow?.stage==='REVISION'?workflow.message:data.nextStep||'核对原任务并归档后，即可修改客户、商品、金额和收货信息。'}</p>}
  {editing&&<p role="status">保留原 CRM 单号。{active.newSoId&&<>重新提交时，聚水潭线上订单号为 <strong>{active.newSoId}</strong>。</>}保存草稿不会推送聚水潭，重新提交后会再次发起飞书审批。</p>}
  {blocked&&<div role="status">
   <p>{data.reason||'请核对原任务的执行情况后再开始修改。'}</p>
   {workflow?.message&&['CHANGE','VERIFY','CHECK'].includes(workflow.stage)&&<p>{workflow.message}</p>}
   {data.nextStep&&data.nextStep!==data.reason&&<p>{data.nextStep}</p>}
  </div>}
  {error&&<p className="system-error" role="alert">{error}</p>}
  {!loading&&<div className="revision-actions">
   {action&&(footer&&!error?createPortal(action,footer):action)}
   {!canSync&&(error||blocked)&&<button type="button" className="secondary" disabled={busy||!!working} onClick={()=>setVersion(value=>value+1)}>重新核对修改条件</button>}
  </div>}
  {rows.length>0&&<details open><summary>修订及聚水潭订单历史（{rows.length}）</summary><div className="table-scroll"><table><thead><tr>{['修订','原聚水潭线上订单号','修订后线上订单号','进度','操作时间'].map(label=><th key={label}>{label}</th>)}</tr></thead><tbody>{[...rows].reverse().map(row=><tr key={row.id}><td>{row.revisionNo}</td><td>{row.oldSoId||'—'}</td><td>{row.newSoId||'—'}</td><td>{statusLabel[row.status]||row.status}</td><td>{timeLabel(row.createdAt)}</td></tr>)}</tbody></table></div></details>}
 </section>;
}
