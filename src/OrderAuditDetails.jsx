import React,{useState} from 'react';
import {auditField,auditStatus,auditSummary,auditValue} from './orderAuditModel';
import './OrderAuditDetails.css';

function AuditChanges({detail}) {
  if (!Array.isArray(detail.changes)) return null;
  const changes = detail.changes.filter(change=>typeof change?.field === 'string');
  if (!changes.length) return null;
  const applied = detail.stage === 'CONFIRMED' || (detail.stage === 'DECISION' && detail.applicationStatus === 'APPLIED');
  const proposed = !applied && (detail.stage || detail.proposed);
  return <div className="order-audit-changes">
    {changes.map(({field,before,after},index)=>
      <div className="order-audit-change" key={field+index}>
        <strong>{auditField(field)}</strong>
        {/^receiver_|^recipient/.test(field) ? <span>{proposed?'拟变更':'已变更'}（已脱敏）</span> :
          <div className="order-audit-pair">
            <div><span>修改前</span><pre>{auditValue(field,before,detail.productNames)}</pre></div>
            <div><span>{proposed?'拟修改为':'修改后'}</span><pre>{auditValue(field,after,detail.productNames)}</pre></div>
          </div>}
      </div>)}
  </div>;
}

export default function OrderAuditDetails({detail,compact=false}) {
  const [open,setOpen] = useState(false);
  if (!detail) return null;
  const status = auditStatus(detail);
  const summary = detail.orderId || detail.orderNumber ? auditSummary(detail) : [];
  return <div className="order-audit">
    {status&&<span className="order-audit-status">{status}</span>}
    {summary.length>0&&<dl>{summary.map(([key,value])=>
      <div key={key} className={key==='原因'?'order-audit-reason':''}><dt>{key}</dt><dd>{value}</dd></div>)}</dl>}
    {!compact&&<AuditChanges detail={detail}/>}
    <details className="audit-detail" onToggle={e=>setOpen(e.currentTarget.open)}>
      <summary>{compact?'修改详情':'完整修改快照'}</summary>
      {open&&<>
        {compact&&<AuditChanges detail={detail}/>}
        <pre>{JSON.stringify(detail,null,2)}</pre>
      </>}
    </details>
  </div>;
}
