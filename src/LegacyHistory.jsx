import React,{useEffect,useState} from 'react';
import Pagination from './Pagination';
import {legacyCellText,legacyHistoryColumns,legacyHistoryQuery,legacyRecordValue} from './legacyHistoryModel';
import './legacyHistory.css';

export default function LegacyHistory({api,Icon}){
 const[summary,setSummary]=useState(null),[tables,setTables]=useState([]),[tableId,setTableId]=useState('');
 const[query,setQuery]=useState(''),[search,setSearch]=useState(''),[page,setPage]=useState(1),[pageSize,setPageSize]=useState(20);
 const[data,setData]=useState(null),[loading,setLoading]=useState(true),[metaLoading,setMetaLoading]=useState(true),[error,setError]=useState(''),[reload,setReload]=useState(0);
 useEffect(()=>{
  let current=true;setMetaLoading(true);setError('');
  Promise.all([api('legacy/history/summary'),api('legacy/history/tables')]).then(([info,rows])=>{
   if(!current)return;if(!Array.isArray(rows))throw Error('历史数据表列表格式无效');
   setSummary(info);setTables(rows);setTableId(previous=>rows.some(row=>row.tableId===previous)?previous:rows[0]?.tableId||'');
  }).catch(failure=>{if(current)setError(failure.message||'读取历史数据失败')}).finally(()=>{if(current)setMetaLoading(false)});
  return()=>{current=false};
 },[api,reload]);
 useEffect(()=>{const timer=setTimeout(()=>{setSearch(query.trim());setPage(1)},300);return()=>clearTimeout(timer)},[query]);
 useEffect(()=>{
  if(!tableId){setLoading(false);return;}
  let current=true;setLoading(true);setError('');setData(null);
  api('legacy/history/records?'+legacyHistoryQuery({tableId,page,pageSize,q:search})).then(result=>{
   if(!current)return;
   if(!Array.isArray(result?.columns)||!Array.isArray(result?.rows)||!Number.isFinite(result.total))throw Error('历史数据格式无效');
   setData(result);
  }).catch(failure=>{if(current)setError(failure.message||'读取历史记录失败')}).finally(()=>{if(current)setLoading(false)});
  return()=>{current=false};
 },[api,tableId,page,pageSize,search,reload]);
 const selected=tables.find(table=>table.tableId===tableId);
 const columns=legacyHistoryColumns(data?.columns??selected?.columns??[],selected?.columns);
 const busy=metaLoading||loading;
 return <section className="legacy-history">
  <div className="page-heading"><div><div className="breadcrumb">业务管理 <span>/</span> 历史数据</div><h1>历史数据</h1><p>查看旧系统的全部来源表和原始字段，原始记录只读保留。</p></div><div className="page-heading-symbol"><Icon name="clock" size={30}/></div></div>
  {summary&&<div className="legacy-history-summary" aria-label="历史数据概况"><span>来源表 <strong>{tables.length}</strong></span><span>来源记录 <strong>{summary.records??'—'}</strong></span><span>待核实订单 <strong>{summary.pendingReviewOrders??'—'}</strong></span></div>}
  {summary?.historicalFundsIncludedInOpening&&<p className="legacy-history-context">截至 {summary.cutoffDate||'导入基准日'} 的历史款已包含现有期初。来源收款记录供追溯，后续新业务按正常审批和收款流程办理。</p>}
  <section className="panel">
   <div className="legacy-history-toolbar"><label className="legacy-history-table-picker"><span>来源表</span><select aria-label="历史来源表" value={tableId} disabled={metaLoading||!tables.length} onChange={event=>{setTableId(event.target.value);setPage(1)}}>{tables.map(table=><option key={table.tableId} value={table.tableId}>{table.name}（{table.recordCount??0}）</option>)}</select></label><div className="search"><Icon name="search" size={17}/><input aria-label="搜索历史记录" placeholder="搜索当前来源表" value={query} onChange={event=>setQuery(event.target.value)}/></div><button type="button" className="secondary" disabled={busy} onClick={()=>setReload(value=>value+1)}>刷新</button></div>
   {error&&<div className="system-error" role="alert"><span>{error}</span><button type="button" className="link-btn" onClick={()=>setReload(value=>value+1)}>重试</button></div>}
   <div className="table-scroll" aria-busy={busy}><table className="legacy-history-table" aria-label={selected?.name||'历史来源记录'}><thead><tr><th scope="col">来源记录ID</th>{columns.map(column=><th scope="col" key={column.id??column.name}>{column.name}</th>)}</tr></thead><tbody>{!busy&&data?.rows.map(row=><tr key={row.recordId??row.id}><td>{row.recordId??row.id}</td>{columns.map(column=><td key={column.id??column.name}>{legacyCellText(legacyRecordValue(row,column),column)}</td>)}</tr>)}</tbody></table>{busy?<div className="empty" role="status">正在读取历史记录…</div>:!error&&!data?.rows.length&&<div className="empty">{search?'当前来源表没有匹配记录。':tables.length?'当前来源表没有记录。':'暂无已迁入的历史来源数据。'}</div>}</div>
   {data&&!busy&&<Pagination total={data.total} page={data.page??page} pageSize={data.pageSize??pageSize} pageSizes={[20,50,100]} onPage={setPage} onPageSize={size=>{setPageSize(size);setPage(1)}} label="历史记录分页"/>}
  </section>
  <p className="form-hint legacy-history-footnote">人员仅显示姓名，附件仅显示数量。未匹配、占位及未进入业务列表的记录仍保留在各来源表中。</p>
 </section>;
}
