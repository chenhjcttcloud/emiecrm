import React,{useCallback,useEffect,useRef,useState} from 'react';
import {OrderEditComparison} from './ApprovedOrderEdit';
import BusinessImage from './BusinessImage';
import {approvalInstanceUrl,approvalTime} from './feishuApprovalModel';
import {ChangeApprovalNodes} from './JushuitanExternalDifference';
import {privateVoucherUrl} from './receiptVoucherModel';
import './externalApproval.css';

const labels={
 NONE:'暂无申请',QUEUED:'待发起',SUBMITTING:'提交中',UNKNOWN:'结果待核对',PENDING:'飞书审批中',
 APPROVED:'已通过',CONFIRMED:'已确认',FAILED:'提交失败',REJECTED:'已驳回',CANCELED:'已撤回',DELETED:'已删除',STALE:'申请已失效'
};
const empty={path:'',record:null,loading:false,error:''};
const awaitingDecision=record=>['QUEUED','SUBMITTING','UNKNOWN','PENDING'].includes(record?.status);
const canSync=record=>awaitingDecision(record)||
 (record?.status==='APPROVED'&&record.applicationStatus==='APPLY_BLOCKED');
const needsPoll=record=>awaitingDecision(record)||
 (record?.status==='APPROVED'&&record.applicationStatus==='PENDING');

export function useNotesApproval(api,orderId,edit=false){
 const path=api&&orderId?'orders/'+encodeURIComponent(orderId)+(edit?'/edit-approval':'/notes-approval'):'';
 const [snapshot,setSnapshot]=useState(empty);
 const pending=useRef(null);
 const load=useCallback(async(sync=false)=>{
  if(!path||pending.current)return null;
  const request={};
  pending.current=request;
  setSnapshot(last=>({path,loading:true,error:'',record:last.path===path?last.record:null}));
  try{
   const record=await (sync?api(path+'/sync',{}):api(path));
   if(pending.current!==request)return null;
   if(!Object.hasOwn(labels,record?.status))throw Error('变更审批状态无效，请重新读取。');
   setSnapshot({path,record,loading:false,error:''});
   return record;
  }catch(error){
   if(pending.current===request)setSnapshot(last=>({...last,loading:false,error:error.message||'读取变更审批失败'}));
   return null;
  }finally{
   if(pending.current===request)pending.current=null;
  }
 },[api,path]);
 useEffect(()=>{
  if(path)void load();
  else setSnapshot(empty);
  return ()=>{pending.current=null};
 },[load,path]);
 // A switch must hide the previous order's proposal before the next effect runs.
 const {record,loading,error}=snapshot.path===path?snapshot:{...empty,loading:Boolean(path)};
 const polling=needsPoll(record);
 useEffect(()=>{
  if(!polling)return;
  const refresh=()=>{if(document.visibilityState!=='hidden')void load()};
  const timer=setInterval(refresh,15000);
  document.addEventListener('visibilitychange',refresh);
  return ()=>{clearInterval(timer);document.removeEventListener('visibilitychange',refresh)};
 },[polling,load]);
 const reload=useCallback(()=>load(),[load]);
 const sync=useCallback(()=>canSync(record)?load(true):Promise.resolve(null),[load,record]);
 const readFlow=useCallback(signal=>api(path+'/flow',undefined,{signal}),[api,path]);
 return {record,loading,error,canSubmit:!loading&&!error&&record?.canSubmit===true,sync,reload,readFlow:path?readFlow:null};
}

function NotesApprovers({readFlow,status,edit}){
 const [open,setOpen]=useState(false),[version,refresh]=useState(0);
 const [result,setResult]=useState(null);
 const current=open&&result?.version===version&&result.status===status?result:null;
 useEffect(()=>{
  if(!open)return;
  const controller=new AbortController();
  async function read(){
   try{
    const flow=await readFlow(controller.signal);
    if(!Array.isArray(flow?.nodes))throw Error('审批节点信息不完整，请刷新后重试。');
    if(!controller.signal.aborted)setResult({version,status,flow});
   }catch(error){
    if(!controller.signal.aborted)setResult({version,status,error:error.message||'读取审批人失败'});
   }
  }
  void read();
  return ()=>controller.abort();
 },[open,version,status,readFlow]);
 return <>
  <div className="external-approval-actions">
   <button type="button" className="link-btn" aria-expanded={open} onClick={()=>{setOpen(!open);setResult(null)}}>{open?'收起审批人':'查看审批人'}</button>
   {open&&<button type="button" className="link-btn" disabled={!current} onClick={()=>refresh(value=>value+1)}>刷新审批人</button>}
  </div>
  {open&&!current&&<p role="status">正在读取审批人…</p>}
  {current?.error&&<p role="alert" className="feishu-flow-error">{current.error}</p>}
  {current?.flow?.nodes.length===0&&<p className="feishu-flow-hint">飞书暂未返回审批节点。</p>}
  <ChangeApprovalNodes flow={current?.flow} label={edit?'订单修改审批节点':'备注与附件变更审批节点'}/>
 </>;
}

function ProposedImages({images}){
 const [open,setOpen]=useState(false);
 return <details className="feishu-flow-history" onToggle={event=>setOpen(event.currentTarget.open)}>
  <summary>预览申请中的图片（{images.length}）</summary>
  {open&&<div className="order-detail-attachments">{images.map((image,index)=>
   <BusinessImage key={image.url+index} preview src={image.url} alt={image.name||'订单图片 '+(index+1)} loading="lazy"/>
  )}</div>}
 </details>;
}

function AttachmentList({images}){
 return <>{images.length} 张{images.map((image,index)=>
  <span key={index} className="change-image">
   {privateVoucherUrl(image?.url)&&<BusinessImage preview src={image.url} alt={image.name||'附件 '+(index+1)}/>}
   {image?.name||'图片 '+(index+1)}
  </span>)}</>;
}

export function notesChangeRows(before,after){
 const rows=[];
 if((before.note||'')!==(after.note||''))rows.push(['CRM 备注',before.note,after.note||'清空备注']);
 const original=before.attachments||[],proposed=after.attachments||[];
 if(original.length!==proposed.length||original.some((file,i)=>file?.url!==proposed[i]?.url||file?.name!==proposed[i]?.name))
  rows.push(['图片附件',<AttachmentList images={original}/>,<AttachmentList images={proposed}/>]);
 return rows;
}

function confirmedEditLabel(record){
 const role=record.confirmedAs || (record.source==='ADMIN_CONFIRMATION'?'ADMIN':record.source==='SUBMITTER_CONFIRMATION'?'ORDER_CREATOR':'');
 return (role==='ADMIN'?'管理员':role==='ORDER_CREATOR'?'提交人':'')+'已确认并生效';
}

function EditSnapshot({record}){
 const products=Object.entries(record.productNames||{}).map(([id,product])=>({id,...product}));
 return <OrderEditComparison before={record.beforeOrder} after={record.proposedOrder} products={products}/>;
}

export function OrderNotesApproval({approval,disabled=false,editing=false,onSynced,edit=false}){
 const {record,loading,error,sync,reload,readFlow}=approval||{};
 const hasRequest=record&&record.status!=='NONE';
 const previous=useRef(null);
 useEffect(()=>{
  const last=previous.current;
  previous.current=record;
  if(!record||!last||last.id!==record.id||needsPoll(record))return;
  // A fresh parent callback or re-reading an unchanged terminal decision must not refresh the order again.
  if(needsPoll(last)||(canSync(last)&&!canSync(record)))onSynced?.(record);
 },[record,onSynced]);
 if(!hasRequest&&!loading&&!error&&(edit||!record||(!editing&&record.canSubmit)))return null;
 const instanceUrl=approvalInstanceUrl(record?.instanceCode);
 const images=Array.isArray(record?.proposedAttachments)?record.proposedAttachments.filter(image=>privateVoucherUrl(image?.url)):[];
 const confirmed=edit&&record?.status==='CONFIRMED';
 const status=confirmed?confirmedEditLabel(record):record?.applicationStatus==='APPLIED'?'已通过并生效':
  record?.applicationStatus==='APPLY_BLOCKED'?'已通过，待核对':
  record?.applicationStatus==='STALE'?'申请已失效':labels[record?.status];
 const title=edit?(confirmed?'订单修改记录':'订单修改审批'):'备注与附件变更审批';
 return <section className="feishu-flow external-approval" data-notes-approval={edit?undefined:''} data-edit-approval={edit?'':undefined} tabIndex={-1} aria-label={title} aria-busy={loading}>
  <div className="feishu-flow-heading"><h3>{title}</h3>
   <strong role="status">{loading?'正在读取…':status}</strong>
  </div>
  {record?.message&&<p>{record.message}</p>}
  {!edit&&record&&(editing||!hasRequest)?<p>订单提交人{record.submitterName?'（'+record.submitterName+'）':''}或管理员可发起。填写原因并预览后，确认提交至飞书。</p>:
   record?.submitterName&&<p>提交人　{record.submitterName}</p>}
  {hasRequest&&<>
   {record.requestedBy&&<p>变更发起人　{record.requestedBy}　{approvalTime(record.createdAt)}</p>}
   {record.reason&&<p>变更原因　{record.reason}</p>}
   {edit&&<><EditSnapshot record={record}/>
    {record.history?.length>0&&<details className="feishu-flow-history"><summary>历史订单修改（{record.history.length}）</summary>
     {record.history.map(entry=><article key={entry.id}>
      <p>{approvalTime(entry.createdAt)}　{entry.requestedBy}　{entry.status==='CONFIRMED'?confirmedEditLabel(entry):entry.applicationStatus==='APPLIED'?'已通过并生效':entry.applicationStatus==='STALE'?'已失效':labels[entry.status]}</p>
      <p>{entry.reason}</p><EditSnapshot record={entry}/>
      {approvalInstanceUrl(entry.instanceCode)&&<a href={approvalInstanceUrl(entry.instanceCode)} target="_blank" rel="noreferrer">查看飞书审批</a>}
     </article>)}</details>}</>}
   {typeof record.proposedNote==='string'&&<p className="order-detail-note">申请备注　{record.proposedNote||'清空备注'}</p>}
   {Number.isInteger(record.attachmentCount)&&<p>申请附件　{record.attachmentCount} 张</p>}
   {images.length>0&&<ProposedImages key={record.id} images={images}/>}
   {record.applicationStatus==='APPLIED'&&record.appliedAt&&<p>生效时间　{approvalTime(record.appliedAt)}</p>}
  </>}
  {error&&<p className="feishu-flow-error" role="alert">{error}</p>}
  <div className="external-approval-actions">
   {error&&<button type="button" className="secondary" disabled={disabled||loading} onClick={reload}>{edit?'重新读取修改审批':'重新读取备注审批'}</button>}
   {canSync(record)&&<button type="button" className="secondary" disabled={disabled||loading} onClick={sync}>{edit?'同步修改审批':'同步备注审批'}</button>}
   {instanceUrl&&<a href={instanceUrl} target="_blank" rel="noreferrer">查看飞书审批</a>}
  </div>
  {instanceUrl&&readFlow&&<NotesApprovers key={JSON.stringify([record.orderId,record.id,record.instanceCode])}
   edit={edit} status={record.status} readFlow={readFlow}/>}
 </section>;
}

export default OrderNotesApproval;
