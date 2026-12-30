import React,{useState} from 'react';
import OrderAuditDetails from './OrderAuditDetails';
export default function OrderChangeLog({orderId,orderNumber=orderId,api}){
 const [data,setData]=useState(null),[error,setError]=useState(''),[loading,setLoading]=useState(false);
 const load=async()=>{setLoading(true);setError('');try{const result=await api(`orders/${encodeURIComponent(orderId)}/history`);setData(result);return result}catch(e){setError(e.message);return null}finally{setLoading(false)}};
 const download=async()=>{const result=await load();if(!result)return;const url=URL.createObjectURL(new Blob([JSON.stringify(result,null,2)],{type:'application/json'}));const a=document.createElement('a');a.href=url;a.download=`订单修改日志-${orderNumber}.json`;a.click();URL.revokeObjectURL(url)};
 return <details className="order-change-log" onToggle={e=>{if(e.currentTarget.open&&!data&&!loading)load()}}>
  <summary>修改日志</summary>
  <p className="form-hint">按时间倒序显示修改方案、提交人确认、推送结果和历史审批记录。聚水潭外部变更的详细处理过程请在发货详情查看。</p>
  <button type="button" className="secondary" disabled={loading} onClick={load}>刷新</button>{' '}
  <button type="button" className="secondary" disabled={loading} onClick={download}>导出全部日志</button>
  {error&&<p role="alert">{error}</p>}
  {loading&&<p>正在读取…</p>}
  {data&&!data.entries.length&&<p>暂无详细修改日志，历史操作不会补造记录。</p>}
  {data&&[...data.entries].reverse().map(entry=><section key={entry.id}>
   <strong>{entry.action}</strong>
   <p>{entry.user} · {new Date(entry.time).toLocaleString('zh-CN',{timeZone:'Asia/Shanghai',hour12:false})}</p>
   <OrderAuditDetails detail={entry.details}/>
  </section>)}
 </details>
}
