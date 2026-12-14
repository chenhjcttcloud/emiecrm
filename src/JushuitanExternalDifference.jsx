import React,{useEffect,useState} from 'react';
import {orderNumber} from './orderNumber';
import {approvalInstanceUrl,approvalTime} from './feishuApprovalModel';
import {canRetryExternalApproval,canSubmitExternalApproval,creditContentChange,externalApprovalLabel,
 externalApprovalNeedsPolling,externalApprovalSubmission} from './externalApprovalModel';
import './externalApproval.css';
const textFields={receiver_name:'收件人',receiver_mobile:'手机',receiver_phone:'电话',receiver_state:'省',receiver_city:'市',receiver_district:'区/县',receiver_address:'详细地址',remark:'备注',wms_co_id:'仓库编号',pay_amount:'应付金额',freight:'运费',free_amount:'优惠金额'};
function DifferenceTable({change}){
 const before=change.before||{},after=change.after||{};
 const goods=items=>(items||[]).map(i=>`${i.sku_id}：${i.qty} 件 × ¥${i.price} = ¥${i.amount}`).join('\n');
 const rows=[];
 if(JSON.stringify(before.items)!==JSON.stringify(after.items))rows.push(['商品 / 数量 / 单价',goods(before.items),goods(after.items)]);
 for(const[key,label]of Object.entries(textFields))if(before[key]!==after[key])rows.push([label,String(before[key]??'未返回'),String(after[key]??'未返回')]);
 return rows.length?<div className="table-scroll"><table className="data-table external-difference-table"><thead><tr><th>变更内容</th><th>CRM确认前</th><th>聚水潭当前</th></tr></thead><tbody>{rows.map(([label,a,b])=><tr key={label}><td>{label}</td><td>{a||'空'}</td><td>{b||'空'}</td></tr>)}</tbody></table></div>:null;
}
export default function JushuitanExternalDifference({order,record,busy,canWrite,canSettle,paymentMethods=[],onConfirm,onExport,api,onUpdate,canRequestExternalApproval=false}){
 const change=record?.externalDifference;
 const creditChange=creditContentChange(record);
 const[reason,setReason]=useState(''),[funds,setFunds]=useState({amount:'',method:'',reference:''});
 useEffect(()=>{setReason(change?.reason||'');setFunds({amount:'',method:'',reference:''})},[change?.id,change?.status]);
 const awaiting=change?.status==='AWAITING_FUNDS';
 return <>{record&&(change||record.externalChanges?.length||record.externalTimeline?.length)&&onExport&&<button type="button" className="secondary" disabled={busy} onClick={onExport}>导出完整变更记录</button>}{change&&<section className="jst-progress external-difference" aria-label="聚水潭外部变更"><h3>聚水潭订单已修改 · {creditChange?'待飞书变更审批':change.status==='BLOCKED'?'需人工核对':awaiting?'待登记补收或退款':'待确认'}</h3><small>{change.id} · {new Date(change.detectedAt).toLocaleString()}</small><p>原订单、原收款记录保留。核对后更新当前执行内容，不会再次向聚水潭推单。</p><DifferenceTable change={change}/>{change.kind==='CONTENT'&&<p>金额差额：¥ {Number(change.difference||0).toFixed(2)}{creditChange?'（审批通过后调整应收，实收保持不变）':Number(change.difference)>0?'（需实际补收）':Number(change.difference)<0?'（需实际退款）':'（无需补收或退款）'}</p>}
 {(!creditChange||!change.creditApprovalEligible)&&change.blockedReasons?.map((message,i)=><p role="alert" key={i}>{message}</p>)}
 {change.approvedBy&&<p>已核准：{change.approvedBy} · {change.reason}</p>}
 {canWrite&&!creditChange&&change.status!=='BLOCKED'&&<><label className="field"><span>核对原因 *</span><textarea maxLength={200} disabled={busy} value={reason} onChange={e=>setReason(e.target.value)}/></label>{awaiting&&<><p>请先在银行或支付渠道完成实际补收/退款，再登记流水。此处不会转账。</p><label className="field"><span>实际补收/退款金额（填写正数）</span><input type="number" min="0.01" step="0.01" disabled={busy||!canSettle} value={funds.amount} onChange={e=>setFunds({...funds,amount:e.target.value})}/></label><label className="field"><span>收退款方式</span><select disabled={busy||!canSettle} value={funds.method} onChange={e=>setFunds({...funds,method:e.target.value})}><option value="">请选择</option>{paymentMethods.filter(x=>x!=='预收款核销').map(x=><option key={x}>{x}</option>)}</select></label><label className="field"><span>银行/支付流水号</span><input maxLength={100} disabled={busy||!canSettle} value={funds.reference} onChange={e=>setFunds({...funds,reference:e.target.value})}/></label>{!canSettle&&<p>需要同时具备订单审批和收款权限的同事登记差额。</p>}</>}
 <button type="button" className="primary" disabled={busy||!reason.trim()||(awaiting&&(!canSettle||!funds.amount||!funds.method||!funds.reference.trim()))} onClick={()=>onConfirm({id:change.id,fingerprint:change.fingerprint,version:record.editVersion,reason,...(awaiting?funds:{})})}>{busy?'核对中…':awaiting?'确认差额已处理并同步到CRM':Number(change.difference)!==0?'核准变更，进入差额处理':'确认变更并同步到CRM'}</button></>}
 </section>}
 <ExternalApprovalPanel order={order} record={record} api={api} onUpdate={onUpdate} busy={busy} canRequest={canRequestExternalApproval}/>
 {record?.externalTimeline?.length>0&&<details className="external-timeline"><summary>完整变更处理日志（{record.externalTimeline.length}）</summary><p>按追加记录保留，不随最近50条同步消息清理。当前未接入聚水潭操作日志，聚水潭修改人标记未知；下面的人员仅是CRM检测或处理人员。</p>{[...record.externalTimeline].reverse().map(entry=><section className="jst-progress" key={entry.id}><strong>{{DETECTED:'检测到修改',APPROVED:'核准变更',SETTLEMENT_RECORDED:'差额流水已登记',CONFIRMED:'确认同步完成',SUPERSEDED:'被后续修改替代',RESOLVED:'聚水潭恢复原内容',ATTEMPT_FAILED:'操作未完成'}[entry.type]||entry.type}</strong><p>{new Date(entry.time).toLocaleString()} · {entry.operatorSource==='SYSTEM_OBSERVER'?'系统检测':entry.operator}</p><small>CRM {entry.orderId===order?.id?orderNumber(order):entry.orderId} · 聚水潭 {entry.soId} / {entry.oId} · {entry.changeId||entry.details?.requestedChangeId}</small><p>原因：{entry.details?.reason||entry.difference?.confirmationReason||entry.difference?.reason||'系统检测'}{entry.details?.result&&<> · 结果：{entry.details.result}</>}</p><DifferenceTable change={entry.difference||{}}/>{entry.difference?.settlement&&<p>差额 ¥ {entry.difference.settlement.amount} · {entry.difference.settlement.method} · {entry.difference.settlement.reference}</p>}<details><summary>查看接口业务快照及关联信息</summary><pre>{JSON.stringify({baselineBefore:entry.baselineBefore,observation:entry.observation,details:entry.details},null,2)}</pre></details></section>)}</details>}
 {record?.externalChanges?.length>0&&<details><summary>聚水潭外部变更记录（{record.externalChanges.length}）</summary>{[...record.externalChanges].reverse().map(c=><section className="jst-progress" key={c.id}><strong>{c.id} · {{CONFIRMED:'已确认同步',SUPERSEDED:'已被后续变更替代',RESOLVED:'聚水潭已恢复原内容'}[c.status]||c.status}</strong><p>{c.confirmationReason||c.reason||'系统检测'} · {c.confirmedBy||c.approvedBy||''}</p><DifferenceTable change={c}/>{c.settlement&&<p>差额流水 ¥ {c.settlement.amount} · {c.settlement.method} · {c.settlement.reference}</p>}</section>)}</details>}
 </>;
}

const nodeLabels={APPROVED:'已通过',DONE:'已处理',PENDING:'审批中',UPCOMING:'待审批',REJECTED:'已驳回',CANCELED:'已撤回',DELETED:'已删除',TRANSFERRED:'已转交',ROLLBACK:'已退回',SKIPPED:'已跳过'};
const eventLabels={START:'发起审批',PASS:'同意',APPROVE:'同意',APPROVED:'审批通过',REJECT:'驳回',REJECTED:'审批驳回',CANCEL:'撤回审批',CANCELED:'撤回审批',COMMENT:'添加意见',MODIFY:'修改申请',TRANSFER:'转交',ROLLBACK:'退回'};

export function ExternalApprovalPanel({order,record,api,onUpdate,busy=false,canRequest=false}){
 const change=record?.externalDifference,approval=record?.externalApproval;
 const[reason,setReason]=useState(''),[working,setWorking]=useState(false),[error,setError]=useState('');
 const[loaded,setLoaded]=useState(null),[flowError,setFlowError]=useState(''),[flowLoading,setFlowLoading]=useState(false),[reload,setReload]=useState(0);
 const flowKey=JSON.stringify([order?.id,approval?.id,approval?.instanceCode,approval?.status,approval?.updatedAt]);
 const flow=loaded?.key===flowKey?loaded.value:null;
 const active=externalApprovalNeedsPolling(approval),endpoint='jst/orders/'+encodeURIComponent(order?.id||'')+'/external/approval';
 useEffect(()=>{setReason(change?.reason||'');setError('')},[change?.id]);
 useEffect(()=>{
  if(!api||!approval?.instanceCode)return;
  let current=true,timer;
  async function load(){
   setFlowLoading(true);
   try{const value=await api(endpoint+'/flow');if(current){setLoaded({key:flowKey,value});setFlowError('')}}
   catch(failure){if(current)setFlowError(failure.message||'读取变更审批流程失败')}
   finally{if(current){setFlowLoading(false);if(active)timer=setTimeout(load,15000)}}
  }
  void load();
  return()=>{current=false;clearTimeout(timer)};
 },[api,endpoint,flowKey,active,reload]);
 if(!creditContentChange(record)&&!approval&&!record?.externalApprovalHistory?.length)return null;
 const pending=busy||working,canSubmit=canRequest&&canSubmitExternalApproval(record),canRetry=canRequest&&canRetryExternalApproval(record);
 const instanceUrl=approvalInstanceUrl(approval?.instanceCode);
 async function submit(retryOriginal=false){
  if(pending)return;setWorking(true);setError('');
  try{const body=externalApprovalSubmission(record,reason,{retryOriginal});const updated=await api(endpoint+'/submit',body);onUpdate?.(updated);setReload(value=>value+1)}
  catch(failure){setError(failure.message||'提交飞书变更审批失败')}
  finally{setWorking(false)}
 }
 async function sync(){
  if(pending)return;setWorking(true);setError('');
  try{const updated=await api(endpoint+'/sync',{});onUpdate?.(updated);setReload(value=>value+1)}
  catch(failure){setError(failure.message||'同步飞书变更审批失败')}
  finally{setWorking(false)}
 }
 return <section className="feishu-flow external-approval" aria-label="聚水潭变更飞书审批">
  <div className="feishu-flow-heading"><h3>聚水潭变更飞书审批</h3><strong role="status">{externalApprovalLabel(approval)}</strong></div>
  <p className="feishu-flow-hint">变更单独提交飞书审批。通过后更新当前执行商品、运费、收货信息及应收，原订单审批和实际收款记录保留。</p>
  {change?.creditApprovalMessage&&<p>{change.creditApprovalMessage}</p>}
  {approval?.message&&<p>{approval.message}</p>}
  {approval?.applicationMessage&&<p role={approval.applicationStatus==='APPLY_BLOCKED'?'alert':'status'}>{approval.applicationMessage}</p>}
  {approval?.appliedAt&&<p>同步到 CRM：{approvalTime(approval.appliedAt)}</p>}
  {(canSubmit||canRetry)&&<label className="field"><span>变更原因 *</span><textarea maxLength={200} disabled={pending} value={reason} onChange={event=>setReason(event.target.value)}/></label>}
  <div className="external-approval-actions">
   {canSubmit&&<button type="button" className="primary" disabled={pending||!reason.trim()} onClick={()=>submit(false)}>{pending?'提交中…':approval?'重新提交飞书变更审批':'提交飞书变更审批'}</button>}
   {canRetry&&<button type="button" className="secondary" disabled={pending||!reason.trim()} onClick={()=>submit(true)}>{pending?'核对中…':approval.status==='UNKNOWN'?'核对原飞书变更审批':'重试原飞书变更审批'}</button>}
   {approval&&api&&<button type="button" className="secondary" disabled={pending} onClick={sync}>{pending?'同步中…':'同步变更审批'}</button>}
   {instanceUrl&&<a className="link-btn" href={instanceUrl} target="_blank" rel="noreferrer">查看飞书变更审批</a>}
   {approval?.instanceCode&&api&&<button type="button" className="link-btn" disabled={flowLoading} onClick={()=>setReload(value=>value+1)}>{flowLoading?'读取中…':'刷新变更流程'}</button>}
  </div>
  {error&&<p className="feishu-flow-error" role="alert">{error}</p>}
  {flowError&&<p className="feishu-flow-error" role="alert">{flowError}</p>}
  {flowLoading&&!flow&&<p className="feishu-flow-hint">正在读取变更审批流程…</p>}
  {Boolean(flow?.nodes?.length)&&<ol className="feishu-flow-nodes" aria-label="变更审批节点">{flow.nodes.map(node=><li key={node.id} data-status={node.status}>
   <div className="feishu-node-heading"><strong>{node.name||'审批节点'}</strong><span>{nodeLabels[node.status]||node.status||'待核对'}</span></div>
   {node.tasks?.length?<ul>{node.tasks.map(task=><li key={task.id}><span>{task.name||'飞书暂未返回姓名'}<small>{nodeLabels[task.status]||task.status||'待核对'}</small></span><time>{approvalTime(task.finishedAt||task.startedAt)}</time></li>)}</ul>:<p className="feishu-flow-hint">审批人由飞书流程确定</p>}
  </li>)}</ol>}
  {flow&&['UNAVAILABLE','PARTIAL'].includes(flow.previewStatus)&&<p className="feishu-flow-hint">飞书暂未返回完整的后续节点，流程以飞书审批为准。</p>}
  {Boolean(flow?.timeline?.length)&&<details className="feishu-flow-timeline" open><summary>变更审批动态</summary><ol>{flow.timeline.map(event=><li key={event.id}><div><strong>{eventLabels[event.type]||event.type||'审批记录'}</strong>{event.name&&<span>{event.name}</span>}<time>{approvalTime(event.at)}</time></div>{event.comment&&<p>{event.comment}</p>}</li>)}</ol></details>}
  {record?.externalApprovalHistory?.length>0&&<details className="feishu-flow-history"><summary>历史变更审批（{record.externalApprovalHistory.length}）</summary><ol>{[...record.externalApprovalHistory].reverse().map((entry,index)=><li key={entry.id||index}><span>{externalApprovalLabel(entry)}</span><time>{approvalTime(entry.updatedAt)}</time>{approvalInstanceUrl(entry.instanceCode)&&<a href={approvalInstanceUrl(entry.instanceCode)} target="_blank" rel="noreferrer">查看飞书审批</a>}</li>)}</ol></details>}
 </section>;
}
