import React,{useEffect,useRef,useState} from 'react';
import {createPortal} from 'react-dom';
import {orderNumber} from './orderNumber';
import './externalApproval.css';

// A decision applies only to the version and permissions shown in the preview.
export function useChangeApprovalPreview(scope){
 const [request,setRequest]=useState(null);
 const choice=useRef(null);
 function close(accepted){
  const pending=choice.current;
  choice.current=null;
  setRequest(null);
  pending?.resolve(accepted&&pending.scope===scope);
 }
 useEffect(()=>()=>{
  if(choice.current?.scope===scope){
   choice.current.resolve(false);
   choice.current=null;
  }
 },[scope]);
 function preview(details){
  if(choice.current)return Promise.resolve(false);
  return new Promise(resolve=>{
   choice.current={scope,resolve};
   setRequest({...details,scope});
  });
 }
 return {preview,dialog:request?.scope===scope&&choice.current?
  <ChangeApprovalPreview {...request} onDecide={close}/>:null};
}

function ChangeApprovalPreview({title,order,signerName,submitterName,requesterName,reason,impact,directCancellation=false,editAction,children,onDecide}){
 const ref=useRef(null);
 useEffect(()=>{
  const dialog=ref.current;
  dialog.showModal();
  return ()=>dialog.close();
 },[]);
 return createPortal(<dialog ref={ref} className="change-approval-preview" aria-label={editAction?title:directCancellation?'确认取消销售订单':'确认变更审批'}
  onKeyDown={event=>event.stopPropagation()}
  onCancel={event=>{event.preventDefault();onDecide(false)}}>
  <div className="modal-title"><h2>{title}</h2></div>
  <div className="modal-body">
   <p>订单　{orderNumber(order)}　{order.customer}</p>
   <p>签单人　<strong>{signerName||order.owner||'未指定'}</strong></p>
   {submitterName&&<p>提交人　<strong>{submitterName}</strong></p>}
   {requesterName&&<p>{editAction||directCancellation?'本次操作人':'本次申请人'}　<strong>{requesterName}</strong></p>}
   {children}
   <p className="change-reason"><strong>变更原因</strong>　{reason}</p>
   <p className="change-impact">{impact}</p>
  </div>
  <div className="modal-footer">
   <button type="button" className="secondary" onClick={()=>onDecide(false)}>返回修改</button>
   <button type="button" className="primary" onClick={()=>onDecide(true)}>{editAction||(directCancellation?'确认取消并同步聚水潭':'确认提交飞书审批')}</button>
  </div>
 </dialog>,document.body);
}

export function ChangeRows({rows,before='变更前',after='变更后'}){
 if(!rows.length)return null;
 return <div className="table-scroll"><table className="data-table external-difference-table">
  <thead><tr><th>变更内容</th><th>{before}</th><th>{after}</th></tr></thead>
  <tbody>{rows.map(([label,a,b])=><tr key={label}><td>{label}</td><td>{a||'空'}</td><td>{b||'空'}</td></tr>)}</tbody>
 </table></div>;
}
