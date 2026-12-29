import React,{useEffect,useRef,useState} from 'react';
import{viewerTarget,currentDashboardMonth,dashboardMoney,dashboardTime,shiftDashboardMonth,targetProgress,validTargetAmount,normalizeDashboardFilters,summarizeSalesTargets}from'./dashboardModel';
import{salesTargetStatus,salesTargetDepartmentStates,salesTargetDepartmentStatus,salesTargetDepartmentLabel,matchesSalesTargetFilters}from'./salesModel';
import SalesTargetDepartmentSettings from './SalesTargetDepartmentSettings';
import {subscribeToSalesTargetUpdates} from './salesTargetUpdates';
import './sales.css';

export default function SalesTargets({api,Icon,DialogLayer,viewerName,canManageTargets:managePermission=false,canConfigureDepartments=false,onCompanyTargets,initialMonth,embedded=false,onBusyChange}){
 const[month,setMonth]=useState(()=>normalizeDashboardFilters({month:initialMonth}).month),[query,setQuery]=useState(''),[department,setDepartment]=useState(''),[scopeOpen,setScopeOpen]=useState(false),[reload,setReload]=useState(0),[state,setState]=useState({key:'',loading:true,data:null,error:''}),[editing,setEditing]=useState(null),[busy,setBusy]=useState(false),[formError,setFormError]=useState(''),[notice,setNotice]=useState(''),[conflict,setConflict]=useState(false);
 const mounted=useRef(true),saving=useRef(false),editTrigger=useRef(null);
 useEffect(()=>{onBusyChange?.(busy||scopeOpen);return()=>onBusyChange?.(false)},[busy,scopeOpen,onBusyChange]);
 useEffect(()=>{mounted.current=true;return()=>{mounted.current=false}},[]);
 const requestKey=month+':'+reload;
 useEffect(()=>{
  const controller=new AbortController();
  let inFlight=false, refreshPending=false;
  const path='sales/targets?'+new URLSearchParams({month});
  async function load(background){
   if(controller.signal.aborted)return;
   if(inFlight){refreshPending=true;return;}
   inFlight=true;
   try{
    const data=await api(path,undefined,{signal:controller.signal});
    if(controller.signal.aborted)return;
    if(!Array.isArray(data?.rows)||!Array.isArray(data.options?.owners)||!Array.isArray(data.options?.departments??[]))throw Error('人员目标数据格式无效，请重试');
    setState({key:requestKey,loading:false,data,error:''});
   }catch(error){
    if(controller.signal.aborted)return;
    const message=error.message||'人员目标加载失败，请重试';
    setState(previous=>{
     if(background&&previous.key===requestKey&&previous.data&&error.status!==401&&error.status!==403)return previous;
     return {key:requestKey,loading:false,data:null,error:message};
    });
   }finally{
    inFlight=false;
    if(refreshPending){
     refreshPending=false;
     void load(true);
    }
   }
  }
  setState({key:requestKey,loading:true,data:null,error:''});
  void load(false);
  const unsubscribe=subscribeToSalesTargetUpdates(()=>void load(true));
  return()=>{
   controller.abort();
   unsubscribe();
  };
 },[api,month,requestKey]);
 const loading=state.key!==requestKey||state.loading;
 const data=!loading?state.data:null;
 const error=!loading?state.error:'';
 const currentTarget=data?.rows.find(row=>row.owner===editing?.owner);
 const stale=Boolean(editing&&(conflict||(currentTarget&&editing.revision!==currentTarget.revision)));
 const rows=(data?.rows||[]).filter(row=>matchesSalesTargetFilters(row,{query,department}));
 const rollup=summarizeSalesTargets(data?.rows);
 const filteredRollup=summarizeSalesTargets(rows);
 const departments=data?.options?.departments||[];
 const selectedScope=data?.scope?.mode==='selected';
 const canManageTargets=managePermission&&!data?.departmentOnly;
 const departmentOnly=!canManageTargets;
 const mine=departmentOnly&&viewerTarget(data?.rows,viewerName);
 const departmentMessage=data?.departmentStatus==='unassigned'?'账号尚未归属启用中的部门，请联系管理员核对。'
  :data?.departmentStatus==='excluded'?'本部门未参与业绩目标统计。'
  :departmentOnly&&data&&!data.rows.length?'暂无可确认归属的部门成员，请核对人员姓名和所属部门。':'';
 const rollupAmount=selectedScope&&rollup.personCount===0?'0.00':rollup.amount;
 const hasFilters=Boolean(query.trim()||department);
 useEffect(()=>{
  if(!data)return;
  if(department&&(department.startsWith('department:')&&!departments.some(item=>department==='department:'+item.id)||selectedScope&&department.startsWith('status:'))){setDepartment('');setNotice('原选部门已不在可选范围，已切换全部参与人员。')}
  if(editing&&!data.rows.some(row=>row.owner===editing.owner)){setEditing(null);setFormError('');setConflict(false);setNotice('该人员已不在参与范围内，已关闭目标编辑；原有目标已保留。')}
 },[data,department,editing]);
 function scopeSaved(){setScopeOpen(false);setReload(value=>value+1);setNotice('参与部门已更新，人员列表和公司目标将按新范围汇总。')}
 function changeMonth(value){if(busy||!/^\d{4}-(0[1-9]|1[0-2])$/.test(value)||Number(value.slice(0,4))<2000)return;setMonth(value);setEditing(null);setFormError('');setNotice('');setConflict(false)}
 function edit(row,event){editTrigger.current=event.currentTarget;setEditing({month,owner:row.owner,amount:row.amount==null?'':String(row.amount),revision:row.revision});setFormError('');setNotice('');setConflict(false)}
 function cancel(){if(busy)return;setEditing(null);setFormError('');setConflict(false);editTrigger.current?.focus()}
 async function save(event){
  event.preventDefault();if(saving.current||busy||loading||!data||stale||!editing||!canManageTargets)return;
  if(!validTargetAmount(editing.amount)){setFormError('目标须为 0 至 999,999,999,999.99 元，最多两位小数');return}
  const draft={...editing};saving.current=true;setBusy(true);setFormError('');setNotice('');
  try{await api('sales/targets',draft);if(!mounted.current)return;setEditing(null);setNotice(draft.month+' · '+draft.owner+' 的销售目标已保存');setReload(value=>value+1)}
  catch(error){if(!mounted.current)return;if(error.status===409){setConflict(true);setReload(value=>value+1)}setFormError(error.status===409?'目标已被其他人修改。已保留您填写的金额，请核对最新目标后重新保存。':error.message||'保存失败，请重试')}
  finally{saving.current=false;if(mounted.current)setBusy(false)}
 }
 function acceptVersion(){if(busy||loading||!currentTarget)return;setEditing(previous=>({...previous,revision:currentTarget.revision}));setConflict(false);setFormError('');setNotice('已采用最新版本，保存将使用输入框中的目标金额。')}
 return <div className="sales-targets sales-page">
  {!embedded&&<div className="page-heading"><div><div className="breadcrumb">业绩目标 <span>/</span> 人员目标</div><h1>人员目标</h1><p>{departmentOnly?'查看本部门的月度总目标和个人目标。':'设置人员月度目标，自动汇总到公司销售看板。'}</p></div>{canManageTargets&&onCompanyTargets&&<button type="button" className="secondary" onClick={onCompanyTargets}>公司目标概览 <Icon name="arrow" size={15}/></button>}</div>}
  <section className="sales-toolbar" aria-label="人员目标筛选"><div className="sales-toolbar-controls"><div className="sales-month-switch"><button type="button" className="sales-month-step" aria-label="上个月" disabled={busy||month==='2000-01'} onClick={()=>changeMonth(shiftDashboardMonth(month,-1))}><Icon name="chevron" size={15} style={{transform:'rotate(90deg)'}}/></button><label><span className="sales-sr-only">人员目标月份</span><input type="month" min="2000-01" max="9999-12" aria-label="人员目标月份" disabled={busy} value={month} onChange={e=>changeMonth(e.target.value)}/></label><button type="button" className="sales-month-step" aria-label="下个月" disabled={busy||month==='9999-12'} onClick={()=>changeMonth(shiftDashboardMonth(month,1))}><Icon name="chevron" size={15} style={{transform:'rotate(-90deg)'}}/></button></div>
  {!departmentOnly&&<label className="sales-inline-control sales-department-control"><span>部门</span><select aria-label="销售人员部门" disabled={busy} value={department} onChange={event=>setDepartment(event.target.value)}><option value="">{selectedScope?'全部参与部门':'全部部门'}</option>{department.startsWith('department:')&&!departments.some(item=>department==='department:'+item.id)&&<option value={department}>已选部门</option>}{departments.map(item=><option key={item.id} value={'department:'+item.id}>{item.name}</option>)}{!selectedScope&&salesTargetDepartmentStates.map(item=><option key={item.status} value={'status:'+item.status}>{item.label}</option>)}</select></label>}
  <label className="sales-search-control sales-owner-search"><Icon name="search" size={16}/><input aria-label="搜索销售人员" maxLength={191} value={query} onChange={e=>setQuery(e.target.value)} placeholder="搜索销售人员"/></label></div><div className="sales-toolbar-actions">{canConfigureDepartments&&<button type="button" className="sales-quiet-button" aria-label="参与部门设置" disabled={busy} onClick={()=>setScopeOpen(true)}><Icon name="settings" size={15}/>参与部门设置</button>}<button type="button" className="sales-quiet-button" disabled={busy} aria-pressed={month===currentDashboardMonth()} onClick={()=>changeMonth(currentDashboardMonth())}>本月</button>{(query||department)&&<button type="button" className="sales-quiet-button" aria-label="重置人员与部门筛选" onClick={()=>{setQuery('');setDepartment('')}}>重置筛选</button>}<button type="button" className="sales-refresh-button" disabled={loading||busy} onClick={()=>setReload(value=>value+1)}><Icon name="clock" size={14}/>{loading?'加载中':'刷新'}</button></div></section>
  {data&&!departmentOnly&&<p className="sales-target-scope-caption">参与范围：{selectedScope?(departments.length?'已选择 '+departments.length+' 个部门':'暂无参与部门'):'全部部门（自动包含新部门）'}{selectedScope&&<span>人员及目标按参与范围汇总</span>}</p>}
  {data&&!departmentMessage&&<section className="sales-target-rollup" aria-label="当月人员目标汇总"><div><span>{departmentOnly?(departments[0]?.name||'本部门')+' · 部门总目标':'本月参与人员目标合计'}</span><strong>{rollupAmount===null?(rollup.personCount?'合计暂不可用':'未设置'):dashboardMoney(rollupAmount)}</strong></div>
   {mine&&<div><span>我的目标</span><strong>{mine.amount==null?'未设置':dashboardMoney(mine.amount)}</strong></div>}
   <div><span>已设置 {rollup.personCount} / {data.rows.length} 人</span><small>{departmentOnly?'本部门人员月度目标':selectedScope&&!data.rows.length?'当前范围暂无参与人员':rollup.personCount?'已自动汇总到公司月度目标':'设置人员目标后自动汇总'}</small></div>{hasFilters&&<div className="sales-target-filter-total" aria-label="当前筛选目标汇总"><span>当前筛选 · {rows.length} 人</span><strong>{filteredRollup.amount===null?(filteredRollup.personCount?'合计暂不可用':'未设置'):dashboardMoney(filteredRollup.amount)}</strong><small>目标合计 · 已设置 {filteredRollup.personCount} 人</small></div>}</section>}
  {notice&&<p className="sales-notice" role="status">{notice}</p>}
  {editing&&canManageTargets&&<form className="sales-target-editor" aria-label="编辑销售人员业绩目标" onSubmit={save}><div className="sales-target-editor-main"><div className="sales-target-editor-person"><span>个人销售目标 · {editing.month}</span><strong>{editing.owner}</strong></div><label className="sales-target-input"><span>目标金额</span><div><span aria-hidden="true">¥</span><input key={editing.month+':'+editing.owner} type="text" aria-label="销售人员目标金额（元）" inputMode="decimal" autoFocus required maxLength={15} disabled={busy} value={editing.amount} placeholder="请输入目标金额" onChange={e=>setEditing(previous=>({...previous,amount:e.target.value}))}/><span aria-hidden="true">元</span></div></label><div className="sales-target-editor-actions"><button type="button" className="secondary" disabled={busy} onClick={cancel}>取消</button><button type="submit" className="primary" disabled={busy||loading||!data||stale}>{busy?'正在保存…':'保存目标'}</button></div></div><p className="sales-target-hint">目标按月、按签单人独立保存；设为 0 时不计算完成率。</p>{formError&&<p className="sales-form-error" role="alert">{formError}</p>}{stale&&<div className="sales-conflict" role="status">{currentTarget?<span>当前最新目标：{dashboardMoney(currentTarget.amount)} · {currentTarget.updatedBy||'其他管理员'}更新</span>:<span>{loading?'正在读取最新目标…':'最新目标读取失败，请刷新后核对。'}</span>}<button type="button" className="sales-quiet-button" disabled={loading||busy||!currentTarget} onClick={acceptVersion}>核对后使用最新版本</button></div>}</form>}
  <section className="panel sales-list-panel"><div className="sales-list-heading"><span>{month.replace('-',' 年 ')} 月业绩 <small>{data?'共 '+rows.length+' 位销售人员':'按商品金额计算完成率'}</small></span><span className="sales-heading-note">{rows.some(row=>row.flagshipSales)?'旗舰店按买家实付计业绩 · CRM 订单业绩不含运费':'业绩不含运费 · 回款含已收运费'}</span></div><div className="table-scroll"><table className={departmentOnly?"sales-target-table is-department":"sales-target-table"}><thead><tr>{['月份','销售人员','所属部门','本月目标','已完成订单业绩','订单累计已回款','待完成金额','完成进度',...(canManageTargets?['最近修改人','更新时间','操作']:[])].map(label=>label==='完成进度'
    ?<th key={label} aria-sort="descending" title="按完成率从高到低排列，未设置目标的人员排在最后">{label} <span aria-hidden="true">↓</span></th>
    :<th key={label}>{label}</th>)}</tr></thead><tbody>{rows.map(row=>{const progress=targetProgress(row.orderAmount,row.amount),departmentStatus=salesTargetDepartmentStatus(row);return <tr key={row.owner} className={editing?.owner===row.owner?'is-editing':''}><td>{month}</td><td className="sales-owner-name">{row.owner}</td><td className={'sales-target-department'+(departmentStatus==='assigned'?'':' is-unresolved')} title={salesTargetDepartmentLabel(row)}>{salesTargetDepartmentLabel(row)}</td><td className="sales-number">{row.amount==null?<span className="sales-target-status is-unset">未设置</span>:dashboardMoney(row.amount)}</td><td className="sales-number sales-total" title={row.flagshipSales?'含旗舰店销售额 '+dashboardMoney(row.flagshipSales):undefined}>{dashboardMoney(row.orderAmount)}</td><td className="sales-number">{dashboardMoney(row.settledAmount)}</td><td className="sales-number">{dashboardMoney(row.remaining)}</td><td>{progress.state==='active'?<div className="sales-target-progress"><span>{progress.percent.toLocaleString('zh-CN',{maximumFractionDigits:1})}%</span><div role="progressbar" aria-label={row.owner+'月度目标完成率'} aria-valuemin={0} aria-valuemax={100} aria-valuenow={progress.width} aria-valuetext={progress.percent.toFixed(1)+'%'}><span style={{width:progress.width+'%'}}/></div></div>:<span className={'sales-target-status '+(progress.state==='zero'?'is-zero':'is-unset')}>{salesTargetStatus(row.amount)}</span>}</td>{canManageTargets&&<><td>{row.updatedBy||'—'}</td><td>{row.updatedAt?dashboardTime(row.updatedAt):'—'}</td><td><button type="button" className="sales-quiet-button" disabled={busy} onClick={event=>edit(row,event)}><Icon name="edit" size={14}/>{row.amount==null?'设置目标':'编辑'}</button></td></>}</tr>})}</tbody></table></div>{(loading||error||!rows.length)&&<div className={'sales-list-state'+(error?' is-error':'')} role={error?'alert':'status'}>{loading?'正在加载人员目标…':error||departmentMessage||(selectedScope&&!data?.rows.length?(departments.length?'当前参与部门暂无可匹配的销售人员':'当前暂无参与部门，目标合计为 0'):'暂无符合条件的销售人员')}{error&&<button type="button" className="sales-quiet-button" onClick={()=>setReload(value=>value+1)}>重新加载</button>}</div>}</section>
  {data?.warnings?.length>0&&<details className="sales-data-warnings"><summary>业绩统计提示（{data.warnings.length}）</summary><ul>{data.warnings.map((warning,index)=><li key={index}>{warning}</li>)}</ul></details>}
  <p className="sales-page-note">{departmentOnly?'部门总目标按本部门已设置的个人月目标合计，搜索人员不影响总额。':'参与范围内的人员月目标自动汇总为公司目标，页面筛选不影响公司合计。所属部门取用户资料当前设置，调整参与范围会保留已有个人目标。'}</p>
  {canConfigureDepartments&&<SalesTargetDepartmentSettings api={api} Icon={Icon} DialogLayer={DialogLayer} open={scopeOpen} onClose={()=>setScopeOpen(false)} onSaved={scopeSaved}/>}
 </div>;
}
