import {OrderEditComparison} from './ApprovedOrderEdit';
import React,{useEffect,useRef,useState} from 'react';
import {orderNumber} from './orderNumber';
import {ChangeRows,useChangeApprovalPreview} from './ChangeApprovalPreview';
import {approvalInstanceUrl,approvalTime} from './feishuApprovalModel';
import {canRetryExternalApproval,canSubmitExternalApproval,externalApprovalContext,externalApprovalLabel,
 externalApprovalNeedsPolling,externalApprovalSubmission,externalItemChanges} from './externalApprovalModel';
import './externalApproval.css';
const textFields={receiver_name:'收件人',receiver_mobile:'手机',receiver_phone:'电话',receiver_state:'省',receiver_city:'市',receiver_district:'区/县',receiver_address:'详细地址',remark:'备注',wms_co_id:'仓库编号',pay_amount:'应付金额',freight:'运费',free_amount:'优惠金额'};
function DifferenceTable({change,products,environment,archived=false}){
 const before=change.before||{},after=change.after||{};
 const items=externalItemChanges(before.items||[],after.items||[]);
 const changed=items.before.length>0||items.after.length>0;
 const rows=[];
 if(changed){
  const names=new Map();
  for(const product of products||[]){
   if(!product.jstSku||product.jstEnvironment!==environment)continue;
   names.set(product.jstSku,names.has(product.jstSku)?null:product.name);
  }
  const label=i=>[names.get(i.sku_id),i.sku_id].filter(Boolean).join('\n');
  const amount=i=>`${i.qty} 件 × ¥${i.price} = ¥${i.amount}`;
  if(items.before.length===1&&items.after.length===1){
   rows.push(['商品',label(items.before[0]),label(items.after[0])],
    ['数量与单价',amount(items.before[0]),amount(items.after[0])]);
  }else{
   const goods=lines=>lines.map(i=>label(i)+'\n'+amount(i)).join('\n\n')||'—';
   rows.push(['变动商品',goods(items.before),goods(items.after)]);
  }
 }
 for(const[key,label]of Object.entries(textFields)){
  if(before[key]===after[key]&&!(changed&&key==='pay_amount'&&before[key]!=null))continue;
  const display=value=>value==null?'未返回':['pay_amount','freight','free_amount'].includes(key)?'¥'+value:String(value);
  rows.push([label,display(before[key]),display(after[key])]);
 }
 return <ChangeRows rows={rows} before={archived?'变更前':'CRM确认前'} after={archived?'当次聚水潭记录':'聚水潭当前'}/>;
}

function confirmedJstChange(record){
 const marker=record?.executionApproval;
 if(marker?.source!=='JUSHUITAN_CONFIRMED'||marker.status!=='CONFIRMED'||!marker.changeId)return null;
 return record.externalChanges?.find(entry=>entry.id===marker.changeId&&entry.status==='CONFIRMED'
  &&entry.approval?.source===marker.source);
}

function ConfirmedJstChange({change,products,environment}){
 return <section className="jst-progress external-confirmed" aria-label="已确认的聚水潭变更">
  <h3><span role="status">已按聚水潭同步</span></h3>
  <p>确认人　{change.confirmedBy||'—'}　<time>{approvalTime(change.confirmedAt)||'—'}</time></p>
  <p>{change.difference!=null&&Number(change.difference)===0?'本次应收金额不变':'已更新当前执行明细及应收'}，保留原审批和实际收款记录，无需重复审批。</p>
  <details><summary>查看本次变更</summary>
   <DifferenceTable change={change} products={products} environment={environment} archived/>
  </details>
 </section>;
}

function JstConfirmationInfo({record,canConfirm,unchangedAmount}){
 const change=record.externalDifference;
 const name=change.submitterName||record.submitterName;
 const sent=record.status==='SHIPPED'?'已发货':record.status==='PARTIAL'?'部分发货':'';
 const checking=record.lastExternalObservation?.outbounds?.some(out=>out.status==='OuterConfirming');
 return <>
  {change.approvalMode==='JST_REVIEW'?
   <p role="alert">{change.creditApprovalMessage||'本次变更暂不能确认，请先核对订单。'}</p>:
   <>
    <p>确认后按聚水潭更新当前执行明细{unchangedAmount?'，应收和实收不变':'和应收，实收不变'}，无需重复审批。</p>
    {!canConfirm&&<p>{change.isOrderSubmitter?'你是订单提交人，请核对店铺读写权限及最新订单信息。':
     name?'请联系订单提交人（'+name+'）或管理员确认变更。':'请联系订单提交人或管理员核对变更。'}</p>}
   </>}
  {sent&&<p className="external-warehouse-hint">本单{sent}，请核对实际发货商品和数量。确认不会修改出库记录。</p>}
  {checking&&<p className="external-warehouse-hint">{change.approvalMode==='JST_CONFIRM'?
   '出库明细与聚水潭商品和数量一致。有出库单处于「外部确认中」，确认变更不会标记发货。':
   '有出库单处于「外部确认中」，请先向仓库核实发货情况。'}</p>}
 </>;
}

function WarehouseCorrection({order,record}){
 const [feedback,setFeedback]=useState('');
 const number=orderNumber(order);
 const reference=record.soId&&record.soId!==number?'（聚水潭 '+record.soId+'）':'';
 const change=record.externalDifference;
 const items=externalItemChanges(change.before?.items||[],change.after?.items||[]);
 const goods=lines=>lines.map(item=>item.sku_id+' × '+item.qty).join('、')||'无';
 const changes=items.before.length||items.after.length?'变动商品在 CRM 为 '+goods(items.before)+'，聚水潭为 '+goods(items.after)+'。':'';
 const note='请仓库核对订单 '+number+reference+' 的变更和实际出库情况。'+changes+'若尚未发货，请先核实并在聚水潭更正后回复。若已发货，请反馈实际商品和数量，联系售后、财务跟进。';
 async function copy(){
  try{await navigator.clipboard.writeText(note);setFeedback('已复制，请发给仓库。')}
  catch{setFeedback('请手动复制上方说明发给仓库。')}
 }
 return <div className="external-correction">
  <strong>请先联系仓库核实变更</strong>
  <p>{note}</p>
  <button type="button" className="link-btn" onClick={copy}>复制核对说明</button>
  <span role="status">{feedback}</span>
  <p>更正后点击「重新核对聚水潭」。内容一致时，系统会自动解除这次差异。</p>
 </div>;
}

export default function JushuitanExternalDifference({order,products,record,busy,canWrite,canSettle,paymentMethods=[],onConfirm,onExport,api,onUpdate,canRequestExternalApproval=false}){
 const change=record?.externalDifference;
 const direct=change?.approvalMode==='JST_CONFIRM';
 const localReview=change?.approvalMode==='JST_REVIEW';
 const jstOnly=direct||localReview;
 const confirmed=!change&&confirmedJstChange(record);
 const approvalReason=useRef(null);
 const {approval,reviewOnly,remarkOnly,reviewed,fullPayment,paymentAuthorized}=externalApprovalContext(record);
 const reviewRequired=change&&change.creditApprovalEligible!==true;
 const cancelledWithoutRequest=reviewRequired&&['CANCELED','CANCELLED'].includes(record.status)
  &&!record.externalApproval&&!record.externalApprovalHistory?.length;
 const[reason,setReason]=useState(''),[funds,setFunds]=useState({amount:'',method:'',reference:''});
 const[action,setAction]=useState(''),[correction,setCorrection]=useState(null),[notice,setNotice]=useState(null);
 const canCheck=change&&canRequestExternalApproval&&api&&onUpdate&&(jstOnly||(!paymentAuthorized&&!externalApprovalNeedsPolling(approval)));
 const canConfirm=Boolean(direct&&canCheck&&change.canSubmitForOrder===true&&change.id&&change.fingerprint&&record.editVersion);
 const correcting=canCheck&&correction===change.id;
 const unchangedAmount=change?.difference!=null&&Number(change.difference)===0;
 function startConfirmation(){
  approvalReason.current?.focus({preventScroll:true});
  approvalReason.current?.scrollIntoView({block:'center'});
 }
 async function confirmJstChange(){
  if(!canConfirm||correcting||action||busy)return;
  setAction('confirm');setNotice(null);
  try{
   const updated=await api('jst/orders/'+encodeURIComponent(order.id)+'/external/confirm',
    {id:change.id,fingerprint:change.fingerprint,version:record.editVersion});
   if(updated?.orderId!==order.id)throw Error('订单信息已变化，请刷新后重试。');
   onUpdate(updated);
   if(updated.externalDifference||confirmedJstChange(updated)?.id!==change.id){
    setNotice({id:updated.externalDifference?.id,error:true,message:updated.syncError||'未能确认本次变更，请重新核对聚水潭。'});
   }
  }catch(error){setNotice({id:change.id,error:true,message:error.message||'确认失败，请重新核对聚水潭。'})}
  finally{setAction('')}
 }
 async function recheck(){
  if(!canCheck||action||busy)return;
  setAction('recheck');setNotice(null);
  try{
   const updated=await api('jst/orders/'+encodeURIComponent(order.id)+'/sync',{});
   if(updated?.orderId!==order.id)throw Error('订单信息已变化，请刷新后重试。');
   onUpdate(updated);
   if(updated.syncError||updated.externalReadVerified!==true)throw Error(updated.syncError||'未能核实聚水潭订单，请稍后重新核对。');
   const next=updated.externalDifference;
   if(!next&&confirmedJstChange(updated)?.id===change.id)return;
   setNotice({id:next?.id,message:!next?'聚水潭与 CRM 已一致，本次差异已解除。':
    next.id===change.id&&next.fingerprint===change.fingerprint?'聚水潭仍有相同差异，请核实变更内容。':'已获取新的变更，请重新核对。'});
  }catch(error){setNotice({id:change.id,error:true,message:error.message||'重新核对失败，请稍后重试。'})}
  finally{setAction('')}
 }
 useEffect(()=>{setReason(change?.reason||'');setFunds({amount:'',method:'',reference:''})},[order?.id,change?.id,change?.fingerprint,change?.status]);
 const awaiting=change?.status==='AWAITING_FUNDS';
 const title=direct?'待订单提交人或管理员确认':localReview?'需人工核对':
  reviewed?'已审批，待跟进':paymentAuthorized?(awaiting?'待登记补收或退款':'已审批，待确认'):
  reviewRequired||['FAILED','UNKNOWN'].includes(approval?.status)||['AUTHORIZED','APPLY_BLOCKED'].includes(approval?.applicationStatus)?'需人工核对':
  externalApprovalNeedsPolling(approval)?'变更审批中':reviewOnly?'待飞书核对审批':'待飞书变更审批';
 return <>{record&&(change||record.externalChanges?.length||record.externalTimeline?.length)&&onExport&&<button type="button" className="secondary" disabled={busy} onClick={onExport}>导出完整变更记录</button>}
 {confirmed&&<ConfirmedJstChange change={confirmed} products={products} environment={record.environment}/>}
 {change&&<section className="jst-progress external-difference" data-external-difference="" tabIndex={-1} aria-label="聚水潭外部变更">
 <h3>聚水潭订单已修改 · {title}</h3>
 <small title={change.id}>检测时间　{approvalTime(change.detectedAt)||'—'}</small>
 {jstOnly?<JstConfirmationInfo record={record} canConfirm={canConfirm} unchangedAmount={unchangedAmount}/>:<p>{reviewOnly?'已有出库记录，请与仓库核实实际发货商品和数量。核对审批不会修改商品、应收、实收或出库记录。':
   reviewRequired?'当前差异不能直接更新应收，原订单和收款记录保留。':
   remarkOnly?'已有出库记录，审批通过后仅同步发货备注，金额和出库记录保持不变。':
   fullPayment?'全款订单须先通过飞书变更审批，再核对执行内容和收退款差额。':
   '审批通过并核对一致后更新当前执行内容，保留原订单和收款记录，不会再次向聚水潭推单。'}</p>}
 {!jstOnly&&reviewOnly&&record.lastExternalObservation?.outbounds?.some(out=>out.status==='OuterConfirming')&&
  <p className="external-warehouse-hint">有出库单处于「外部确认中」，请先确认仓库是否已发货。</p>}
 <DifferenceTable change={change} products={products} environment={record.environment}/>
 {jstOnly?!unchangedAmount&&change.difference!=null&&Number.isFinite(Number(change.difference))&&<p>应收差额 ¥ {Number(change.difference).toFixed(2)}</p>:
 change.kind==='CONTENT'&&!remarkOnly&&<p>金额差额：¥ {Number(change.difference||0).toFixed(2)}
  {reviewOnly?'（不自动调整应收）':reviewRequired?'（待核对）':!fullPayment?(unchangedAmount?'（应收、实收均不变）':'（审批通过后调整应收，实收保持不变）'):Number(change.difference)>0?'（需实际补收）':Number(change.difference)<0?'（需实际退款）':'（无需补收或退款）'}</p>}
 {!jstOnly&&cancelledWithoutRequest&&change.creditApprovalMessage&&<p role="alert">{change.creditApprovalMessage}</p>}
 {!jstOnly&&reviewRequired&&change.blockedReasons?.map((message,i)=><p role="alert" key={i}>{message}</p>)}
 {canCheck&&<div className="external-approval-actions">
  {!correcting&&canConfirm&&<button type="button" className="primary" disabled={busy||Boolean(action)}
   onClick={confirmJstChange}>{action==='confirm'?'确认中…':'确认聚水潭变更'}</button>}
  {!jstOnly&&!correcting&&canSubmitExternalApproval(record)&&<button type="button" className="primary" disabled={busy||Boolean(action)}
   onClick={startConfirmation}>{reviewOnly?'填写核对说明':'确认变更'}</button>}
  <button type="button" className="secondary" aria-expanded={Boolean(correcting)} disabled={busy||Boolean(action)}
   onClick={()=>{setNotice(null);setCorrection(correcting?null:change.id)}}>{correcting?'返回核对':'变更有误'}</button>
  <button type="button" className="link-btn" disabled={busy||Boolean(action)} onClick={recheck}>{action==='recheck'?'正在核对…':'重新核对聚水潭'}</button>
 </div>}
 {correcting&&<WarehouseCorrection key={change.id} order={order} record={record}/>}
 {change.approvedBy&&<p>已核准：{change.approvedBy} · {change.reason}</p>}
 {canWrite&&paymentAuthorized&&<><label className="field"><span>核对原因 *</span><textarea maxLength={200} disabled={busy} value={reason} onChange={e=>setReason(e.target.value)}/></label>{awaiting&&<><p>请先在银行或支付渠道完成实际补收/退款，再登记流水。此处不会转账。</p><label className="field"><span>实际补收/退款金额（填写正数）</span><input type="number" min="0.01" step="0.01" disabled={busy||!canSettle} value={funds.amount} onChange={e=>setFunds({...funds,amount:e.target.value})}/></label><label className="field"><span>收退款方式</span><select disabled={busy||!canSettle} value={funds.method} onChange={e=>setFunds({...funds,method:e.target.value})}><option value="">请选择</option>{paymentMethods.filter(x=>x!=='预收款核销').map(x=><option key={x}>{x}</option>)}</select></label><label className="field"><span>银行/支付流水号</span><input maxLength={100} disabled={busy||!canSettle} value={funds.reference} onChange={e=>setFunds({...funds,reference:e.target.value})}/></label>{!canSettle&&<p>需要同时具备订单审批和收款权限的同事登记差额。</p>}</>}
 <button type="button" className="primary" disabled={busy||!reason.trim()||(awaiting&&(!canSettle||!funds.amount||!funds.method||!funds.reference.trim()))} onClick={()=>onConfirm({id:change.id,fingerprint:change.fingerprint,version:record.editVersion,reason,...(awaiting?funds:{})})}>{busy?'核对中…':awaiting?'确认差额已处理并同步到CRM':Number(change.difference)!==0?'核准变更，进入差额处理':'确认变更并同步到CRM'}</button></>}
 </section>}
 {notice&&notice.id===change?.id&&<p role={notice.error?'alert':'status'} className="external-check-result">{notice.message}</p>}
 {jstOnly||(!change&&!approval)?<ApprovalHistory products={products} history={[...(record?.externalApprovalHistory||[]),...(record?.externalApproval?[record.externalApproval]:[])]}/>:
 !cancelledWithoutRequest&&<ExternalApprovalPanel products={products} order={order} record={record} api={api} onUpdate={onUpdate} busy={busy||correcting} action={action} setAction={setAction} reasonRef={approvalReason} canRequest={canRequestExternalApproval}/>}
 {record?.externalTimeline?.length>0&&<details className="external-timeline"><summary>完整变更处理日志（{record.externalTimeline.length}）</summary><p>按追加记录保留，不随最近50条同步消息清理。当前未接入聚水潭操作日志，聚水潭修改人标记未知；下面的人员仅是CRM检测或处理人员。</p>{[...record.externalTimeline].reverse().map(entry=><section className="jst-progress" key={entry.id}><strong>{{DETECTED:'检测到修改',APPROVED:'核准变更',REVIEWED:'核对审批通过，待跟进',AUTHORIZED:'变更审批已授权',SETTLEMENT_RECORDED:'差额流水已登记',CONFIRMED:'确认同步完成',SUPERSEDED:'被后续修改替代',RESOLVED:'聚水潭恢复原内容',ATTEMPT_FAILED:'操作未完成'}[entry.type]||entry.type}</strong><p>{new Date(entry.time).toLocaleString()} · {entry.operatorSource==='SYSTEM_OBSERVER'?'系统检测':entry.operator}</p><small>CRM {entry.orderId===order?.id?orderNumber(order):entry.orderId} · 聚水潭 {entry.soId} / {entry.oId} · {entry.changeId||entry.details?.requestedChangeId}</small><p>原因：{entry.details?.reason||entry.difference?.confirmationReason||entry.difference?.reason||'系统检测'}{entry.details?.result&&<> · 结果：{entry.details.result}</>}</p><DifferenceTable change={entry.difference||{}} products={products} environment={record.environment} archived/>{entry.difference?.settlement&&<p>差额 ¥ {entry.difference.settlement.amount} · {entry.difference.settlement.method} · {entry.difference.settlement.reference}</p>}<details><summary>查看接口业务快照及关联信息</summary><pre>{JSON.stringify({baselineBefore:entry.baselineBefore,observation:entry.observation,details:entry.details},null,2)}</pre></details></section>)}</details>}
 {record?.externalChanges?.length>0&&<details><summary>聚水潭外部变更记录（{record.externalChanges.length}）</summary>{[...record.externalChanges].reverse().map(c=><section className="jst-progress" key={c.id}><strong>{c.id} · {{CONFIRMED:'已确认同步',SUPERSEDED:'已被后续变更替代',RESOLVED:'聚水潭已恢复原内容'}[c.status]||c.status}</strong><p>{c.confirmationReason||c.reason||'系统检测'} · {c.confirmedBy||c.approvedBy||''}</p><DifferenceTable change={c} products={products} environment={record.environment} archived/>{c.settlement&&<p>差额流水 ¥ {c.settlement.amount} · {c.settlement.method} · {c.settlement.reference}</p>}</section>)}</details>}
 </>;
}

const nodeLabels={APPROVED:'已通过',DONE:'已处理',PENDING:'审批中',UPCOMING:'待审批',REJECTED:'已驳回',CANCELED:'已撤回',DELETED:'已删除',TRANSFERRED:'已转交',ROLLBACK:'已退回',SKIPPED:'已跳过'};
const eventLabels={START:'发起审批',PASS:'同意',APPROVE:'同意',APPROVED:'审批通过',REJECT:'驳回',REJECTED:'审批驳回',CANCEL:'撤回审批',CANCELED:'撤回审批',COMMENT:'添加意见',MODIFY:'修改申请',TRANSFER:'转交',ROLLBACK:'退回'};

export function ChangeApprovalNodes({flow,label='变更审批节点'}){
 if(!flow)return null;
 const nodes=flow.nodes||[];
 const current=nodes.filter(node=>node.status==='PENDING').flatMap(node=>
  (node.tasks||[]).filter(task=>task.status==='PENDING').map(task=>task.name||'飞书暂未返回姓名'));
 return <>
  {current.length>0&&(!flow.status||flow.status==='PENDING')&&<p><strong>当前办理人</strong>　{current.join('、')}</p>}
  {nodes.length>0&&<ol className="feishu-flow-nodes" aria-label={label}>{nodes.map(node=><li key={node.id} data-status={node.status}>
   <div className="feishu-node-heading"><strong>{node.name||'审批节点'}</strong><span>{nodeLabels[node.status]||'状态待核对'}</span></div>
   {node.tasks?.length?<ul aria-label="节点审批人">{node.tasks.map(task=><li key={task.id}><span>{task.name||'飞书暂未返回姓名'}<small>{nodeLabels[task.status]||'状态待核对'}</small></span><time>{approvalTime(task.finishedAt||task.startedAt)}</time></li>)}</ul>:<p className="feishu-flow-hint">审批人由飞书流程确定</p>}
  </li>)}</ol>}
  {['UNAVAILABLE','PARTIAL'].includes(flow.previewStatus)&&<p className="feishu-flow-hint">飞书暂未返回完整的后续节点，流程以飞书审批为准。</p>}
 </>;
}

function ExternalApprovalPanel({order,products,record,api,onUpdate,busy,action,setAction,reasonRef,canRequest}){
 const change=record?.externalDifference;
 const {approval,previous,reviewOnly,reviewed,remarkOnly,fullPayment,paymentAuthorized,shipmentAction}=externalApprovalContext(record);
 const history=[...(record?.externalApprovalHistory||[])];
 if(previous)history.push(previous);
 const[reason,setReason]=useState(''),[error,setError]=useState('');
 const[loaded,setLoaded]=useState(null),[flowError,setFlowError]=useState(''),[flowLoading,setFlowLoading]=useState(false),[reload,setReload]=useState(0);
 const flowKey=JSON.stringify([order?.id,approval?.id,approval?.instanceCode,approval?.status,approval?.updatedAt]);
 const flow=loaded?.key===flowKey?loaded.value:null;
 const active=externalApprovalNeedsPolling(approval),endpoint='jst/orders/'+encodeURIComponent(order?.id||'')+'/external/approval';
 const confirmation=useChangeApprovalPreview(JSON.stringify([order?.id,record?.editVersion,change?.id,change?.fingerprint,
  change?.approvalMode,change?.creditApprovalEligible,change?.canSubmitForOrder,change?.signerName,change?.submitterName,canRequest,
  record?.externalApproval?.id,approval?.status,approval?.canRetryOriginal,approval?.applicationStatus]));
 useEffect(()=>{setReason('');setError('')},[order?.id,change?.id,change?.fingerprint,approval?.id]);
 useEffect(()=>{
  if(!api||!approval?.instanceCode){setFlowError('');setFlowLoading(false);setLoaded(null);return}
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
 if(!change&&!approval&&!history.length)return null;
 const pending=busy||Boolean(action),canSubmit=canRequest&&canSubmitExternalApproval(record),canRetry=canRequest&&canRetryExternalApproval(record);
 const instanceUrl=approvalInstanceUrl(approval?.instanceCode);
 const signerName=change?.signerName||order?.owner;
 const submitterName=change?.submitterName;
 const needsApplicant=change?.creditApprovalEligible&&!reviewed&&(!approval||canSubmit||canRetry||['REJECTED','CANCELED','DELETED','FAILED'].includes(approval.status));
 const submitLabel=reviewOnly?'预览核对审批':'预览变更审批';
 async function submit(retryOriginal=false){
  if(pending||!(retryOriginal?canRetry:canSubmit))return;
  const currentReason=(retryOriginal?approval.reason:reason)?.trim();
  if(!currentReason)return;
  const impact=reviewOnly?'已有出库记录，审批通过后仍需人工跟进。商品、应收、实收和出库记录保持不变。':
   remarkOnly?'审批通过后仅同步发货备注，金额和出库记录保持不变。':
   fullPayment?'通过后还需在发货详情核对全款变更。补收或退款须另行登记。':
   '审批通过后更新当前执行内容和应收，保留原订单审批和实际收款记录。';
  if(!await confirmation.preview({order,signerName,submitterName,reason:currentReason,impact,
   title:(retryOriginal?'重试原申请 · ':'')+(reviewOnly?'聚水潭核对审批':'聚水潭变更审批'),
   children:<DifferenceTable change={change} products={products} environment={record.environment}/>}))return;
  setAction('submit');setError('');
  try{const body=externalApprovalSubmission(record,currentReason,{retryOriginal,confirmed:true});const updated=await api(endpoint+'/submit',body);onUpdate?.(updated);setReload(value=>value+1)}
  catch(failure){setError(failure.message||'提交飞书变更审批失败')}
  finally{setAction('')}
 }
 async function sync(){
  if(pending)return;setAction('sync');setError('');
  try{const updated=await api(endpoint+'/sync',{});onUpdate?.(updated);setReload(value=>value+1)}
  catch(failure){setError(failure.message||'同步飞书变更审批失败')}
  finally{setAction('')}
 }
 return <section className="feishu-flow external-approval" data-external-approval="" tabIndex={-1} aria-label="聚水潭变更飞书审批">
  <div className="feishu-flow-heading"><h3>聚水潭变更飞书审批</h3><strong role="status">{!approval&&change?.creditApprovalEligible!==true?'需人工核对':externalApprovalLabel(approval)}</strong></div>
  <OrderEditComparison before={approval?.beforeOrder} after={approval?.proposedOrder} products={products}/>
  {approval?.approvalMode==='ORDER_EDIT'?<p>{approval.applicationStatus==='STALE'
   ?'这次修改未生效。原提交人或管理员可在“修改订单”中重新核对明细，确认后按新内容推送。'
   :'这是原流程的改单审批记录。新修改由原提交人或管理员在“修改订单”中核对确认。'}</p>:
   shipmentAction?<p>{approval.actionLabel||'发货变更'} · {approval.applicationStatus==='AUTHORIZED'?'请在“发货详情”中执行已批准的变更。':
    approval.applicationStatus==='APPLIED'?'执行结果以后续聚水潭同步为准。':'审批人在飞书处理，审批通过后需在“发货详情”中执行。'}</p>:
   reviewOnly?<p className="external-review-notice">{reviewed?'本次核对已通过，请人工跟进差异。':'本次仅提交核对审批，审批通过后仍需人工跟进。'}系统不会自动调整应收或修改出库记录。</p>:
   remarkOnly?<p>本次审批仅涉及发货备注，原订单审批和收款记录保留。</p>:
   fullPayment?<p>{paymentAuthorized?'请在“发货详情”中确认变更。确认需要“批准订单”权限，有差额时还需登记实际补收或退款。':'审批通过后仍需在发货详情中核对全款变更，审批不会自动登记收退款。'}</p>:
   change?.creditApprovalEligible!==false&&<p className="feishu-flow-hint">变更单独提交飞书审批。通过后更新当前执行商品、运费、收货信息及应收，原订单审批和实际收款记录保留。</p>}
  {needsApplicant&&<p>{change.isOrderSubmitter&&!canSubmit&&!canRetry
   ? '你是订单提交人，暂时无法提交。请核对店铺读写权限、飞书账号绑定和原审批状态。'
   : canRetry ? '仅原申请人可重试原申请，审批人在飞书处理。'
   : submitterName
   ? <>{canSubmit?'':'请联系'}订单提交人（{submitterName}）或管理员{canSubmit?'可':''}核对并确认提交，审批人在飞书处理。</>
   : '未找到可核实的建单记录，请联系管理员核对订单提交人。'}</p>}
  {change?.creditApprovalEligible===false&&change.creditApprovalMessage&&<p role="alert">{change.creditApprovalMessage}</p>}
  {approval?.requestedBy&&<p>变更发起人　{approval.requestedBy}</p>}
  {approval?.reason&&<p>变更原因　{approval.reason}</p>}
  {approval?.message&&<p>{approval.message}</p>}
  {approval?.applicationMessage&&<p role={approval.applicationStatus==='APPLY_BLOCKED'?'alert':'status'}>{approval.applicationMessage}</p>}
  {approval?.reviewedAt&&<p>审批时间　{approvalTime(approval.reviewedAt)}</p>}
  {!reviewOnly&&approval?.appliedAt&&<p>{shipmentAction?'指令发出时间':'同步到 CRM'}　{approvalTime(approval.appliedAt)}</p>}
  {canSubmit&&<label className="field"><span>变更原因 *</span><textarea ref={reasonRef} maxLength={200} disabled={pending} value={reason}
   placeholder={reviewOnly?'请说明变更原因和仓库核对结果':'请说明变更原因，预览并确认后才会提交飞书审批'} onChange={event=>setReason(event.target.value)}/></label>}
  {confirmation.dialog}
  <div className="external-approval-actions">
   {canSubmit&&<button type="button" className="primary" disabled={pending||!reason.trim()} onClick={()=>submit(false)}>{action==='submit'?'提交中…':approval?'重新'+submitLabel:submitLabel}</button>}
   {canRetry&&<button type="button" className="secondary" disabled={pending||!approval.reason?.trim()} onClick={()=>submit(true)}>{action==='submit'?'核对中…':'预览并重试原申请'}</button>}
   {approval&&api&&<button type="button" className="secondary" disabled={pending} onClick={sync}>{action==='sync'?'同步中…':'同步变更审批'}</button>}
   {instanceUrl&&<a className="link-btn" href={instanceUrl} target="_blank" rel="noreferrer">查看飞书变更审批</a>}
   {approval?.instanceCode&&api&&<button type="button" className="link-btn" disabled={flowLoading} onClick={()=>setReload(value=>value+1)}>{flowLoading?'读取中…':'刷新变更流程'}</button>}
  </div>
  {error&&<p className="feishu-flow-error" role="alert">{error}</p>}
  {flowError&&<p className="feishu-flow-error" role="alert">{flowError}</p>}
  {flowLoading&&!flow&&<p className="feishu-flow-hint">正在读取变更审批流程…</p>}
  <ChangeApprovalNodes flow={flow}/>
  {Boolean(flow?.timeline?.length)&&<details className="feishu-flow-timeline" open><summary>变更审批动态</summary><ol>{flow.timeline.map(event=><li key={event.id}><div><strong>{eventLabels[event.type]||event.type||'审批记录'}</strong>{event.name&&<span>{event.name}</span>}<time>{approvalTime(event.at)}</time></div>{event.comment&&<p>{event.comment}</p>}</li>)}</ol></details>}
  <ApprovalHistory history={history} products={products}/>
 </section>;
}

function ApprovalHistory({history,products}){
 if(!history.length)return null;
 return <details className="feishu-flow-history"><summary>历史变更审批（{history.length}）</summary><ol>{[...history].reverse().map((entry,index)=><li key={entry.id||index}>
   <OrderEditComparison before={entry.beforeOrder} after={entry.proposedOrder} products={products}/>
   {entry.actionLabel&&<span>{entry.actionLabel}</span>}
   <span>{entry.applicationStatus==='AUTHORIZED'?'审批内容已被后续修改替代':externalApprovalLabel(entry)}</span>
   <time>{approvalTime(entry.updatedAt)}</time>{approvalInstanceUrl(entry.instanceCode)&&<a href={approvalInstanceUrl(entry.instanceCode)} target="_blank" rel="noreferrer">查看飞书审批</a>}</li>)}</ol></details>;
}
