import DashboardRanks from './DashboardRanks';
import React,{useEffect,useMemo,useRef,useState} from 'react';
import Pagination from './Pagination';
import {apiCacheScope} from './authApi';
import {dashboardReports,divisionReports,dashboardReportKey,DASHBOARD_FILTER_DELAY_MS} from './dashboardReportCache';
import {DashboardExclusionSettings,DashboardExclusionSummary} from './DashboardExclusions';
import {orderNumber,orderNumberForId} from './orderNumber';
import{viewerTarget,DASHBOARD_FILTER_KEY,currentDashboardMonth,shiftDashboardMonth,normalizeDashboardFilters,normalizeDashboardExclusions,targetProgress,dashboardTargetAchievedAmount,dashboardMoney,dashboardTime,dashboardDetailRows,sumDashboardMoney}from'./dashboardModel';
import {approvalLabels,jstNativeStatusLabel} from './feishuApprovalModel';
import './dashboard.css';

function loadFilters(key,scope){
 try{
  const saved=JSON.parse(localStorage.getItem(key));
  // The old unscoped preference can supply a month, never another user's signer or customer.
  if(saved?.scope===scope)return normalizeDashboardFilters(saved);
  const month=saved?.month??JSON.parse(localStorage.getItem(DASHBOARD_FILTER_KEY))?.month;
  return normalizeDashboardFilters({month});
 }catch{return normalizeDashboardFilters(null)}
}
const metricTitles={orders:'订单明细',settled:'已结清订单',pending:'待回款订单',amount:'订单金额明细',paid:'累计已回款明细',outstanding:'待回款明细',advance:'新增预收款明细',day:'每日订单明细'};
const count=value=>value!==null&&value!==undefined&&Number.isFinite(Number(value))?Number(value).toLocaleString('zh-CN'):'—';

function reviewReason(row){
 if(row.reviewReason)return row.reviewReason;
 const erp=({PARTIAL:'已有出库',SHIPPED:'已发货',EXCEPTION:'聚水潭异常',CANCELLED:'聚水潭已取消'})[row.erpStatus]
  ||jstNativeStatusLabel(row.nativeStatus)||'聚水潭已接单';
 const approval=approvalLabels[row.approvalStatus]?.replace(/^飞书/,'')||'审批待核实';
 return erp+'，'+approval;
}

function OrderReminders({rows}){
 if(!rows.length)return null;
 const items=rows.map(row=><li key={row.orderId}>
  <strong>{row.orderNumber||row.orderId}</strong>
  <span>{reviewReason(row)}</span>
  <span className="dashboard-review-customer">{row.customer}</span>
 </li>);
 if(rows.length===1)return <div className="dashboard-fulfillment-exceptions dashboard-single-review">
  <strong>待核对</strong><ul>{items}</ul>
 </div>;
 return <details className="dashboard-fulfillment-exceptions">
  <summary>{count(rows.length)} 笔订单待核对</summary>
  <ul>{items}</ul>
 </details>;
}

export default function SalesDashboard({divisionsOnly=false,api,Icon,DialogLayer,account,viewerName,orderScopeRevision=0,shopRestricted=false,canManageTargets=false,onManageTargets,onSalesTargets}){
 const reports=divisionsOnly?divisionReports:dashboardReports;
 const preferencesKey=DASHBOARD_FILTER_KEY+(divisionsOnly?':divisions:':':')+encodeURIComponent(account);
 const preferenceScope=JSON.stringify([orderScopeRevision,shopRestricted]);
 const[filters,setFilters]=useState(()=>loadFilters(preferencesKey,preferenceScope)),[refresh,setRefresh]=useState(0),[selection,setSelection]=useState(null),[detailPage,setDetailPage]=useState(1);
 const exclusionsKey='emie-crm-dashboard-exclusions-v1:'+encodeURIComponent(account);
 const[exclusions,setExclusions]=useState(()=>{
  try{return normalizeDashboardExclusions(JSON.parse(localStorage.getItem(exclusionsKey)))}
  catch{return normalizeDashboardExclusions(null)}
 });
 const[storageError,setStorageError]=useState(false);
 function applyExclusions(next){
  setExclusions(next);
  try{localStorage.setItem(exclusionsKey,JSON.stringify(next));setStorageError(false)}
  catch{setStorageError(true)}
 }
 const filterKey=JSON.stringify({...filters,scope:preferenceScope}),key=divisionsOnly?'month='+filters.month:dashboardReportKey({...filters,...exclusions}),scope=apiCacheScope();
 const cached=reports.peek(api,key,scope);
 const[report,setReport]=useState(()=>({api,key,scope,data:cached?.data||null,loading:!cached?.fresh,error:''}));
 const request=useRef(0),previous=useRef({api,key,scope,refresh});
 const matching=report.api===api&&report.key===key&&report.scope===scope;
 const data=matching?report.data:cached?.data||null;
 const loading=matching?report.loading:!cached?.fresh,error=matching?report.error:'';
 useEffect(()=>{try{localStorage.setItem(preferencesKey,filterKey)}catch{}},[preferencesKey,filterKey]);
 useEffect(()=>{
  const id=++request.current,prior=previous.current;
  const force=prior.refresh!==refresh,changedFilters=prior.api===api&&prior.scope===scope&&prior.key!==key;
  previous.current={api,key,scope,refresh};
  setSelection(null);
  const entry=reports.peek(api,key,scope);
  if(entry?.fresh&&!force){setReport({api,key,scope,data:entry.data,loading:false,error:''});return}
  setReport(current=>({api,key,scope,data:entry?.data||(current.api===api&&current.key===key&&current.scope===scope?current.data:null),loading:true,error:''}));
  const controller=new AbortController();let active=true,timer;
  const load=()=>reports.read(api,key,{scope,getScope:apiCacheScope,signal:controller.signal,force}).then(next=>{
   if(active&&request.current===id)setReport({api,key,scope,data:next,loading:false,error:''});
  }).catch(problem=>{
   if(!active||request.current!==id)return;
   if(problem?.name==='AbortError'){
    // A write or background /me can change scope without a parent render. A
    // single render picks up that new scope; cancelled effects never retry.
    if(!controller.signal.aborted&&apiCacheScope()!==scope)
     setReport(current=>({...current,loading:false,error:''}));
    return;
   }
   setReport(current=>({...current,loading:false,error:problem.message||'加载失败，请重试'}));
  });
  if(changedFilters&&!force)timer=setTimeout(load,DASHBOARD_FILTER_DELAY_MS);else void load();
  return()=>{active=false;clearTimeout(timer);controller.abort()};
 },[api,key,scope,refresh,reports]);
 const update=(key,value)=>setFilters(previous=>({...previous,[key]:value}));
 const currentMonth=currentDashboardMonth();
 const hasFilters=Boolean(filters.owner||filters.customerId);
 const options=data?.options||{owners:[],customers:[]};
 const maxAmount=Math.max(0,...(data?.daily||[]).map(day=>Number(day.amount)||0));
 const detailRows=useMemo(()=>dashboardDetailRows(data,matching?selection:null),[data,selection,matching]);
 const currentDetailPage=Math.min(detailPage,Math.max(1,Math.ceil(detailRows.length/20)));
 const visibleDetails=detailRows.slice((currentDetailPage-1)*20,currentDetailPage*20);
 function openDetails(kind,date){setDetailPage(1);setSelection({kind,date})}
 const selectedCustomer=options.customers.find(customer=>customer.id===filters.customerId)?.name;
 const context=[filters.month,filters.owner||'全部签单人',selectedCustomer||(filters.customerId?'所选客户':'全部客户'),data?.excludedOrders&&'已应用本机排除条件'].filter(Boolean).join(' · ');
 const fulfillmentRows=Array.isArray(data?.fulfillmentExceptions?.rows)?data.fulfillmentExceptions.rows:[];
 return <div className="sales-dashboard" aria-busy={loading}>
  <div className="page-heading"><div><div className="breadcrumb">经营看板 <span>/</span> 销售看板</div><h1>销售看板</h1><p>{divisionsOnly?'全员可查看两个事业部的月度业绩。':data?.shopRestricted?'事业部业绩全员可见，订单与回款仅统计授权店铺。':'事业部业绩按月汇总，不受签单人、客户和排除条件影响。'}</p></div><div className="dashboard-heading-actions">
   {!divisionsOnly&&<DashboardExclusionSettings value={exclusions} onApply={applyExclusions} Icon={Icon} DialogLayer={DialogLayer}/>}
   {canManageTargets&&<button type="button" className="secondary" onClick={onManageTargets}><Icon name="settings" size={16}/>业绩目标</button>}
  </div></div>
  <section className="dashboard-filters" aria-label="销售看板筛选">
   <div className="dashboard-filter-controls">
    <div className="dashboard-month-switch" role="group" aria-label="切换统计月份">
     <button type="button" className="dashboard-month-step" aria-label="上个月" title="上个月" disabled={filters.month==='2000-01'} onClick={()=>setFilters(previous=>({...previous,month:shiftDashboardMonth(previous.month,-1)}))}><Icon name="chevron" size={15} style={{transform:'rotate(90deg)'}}/></button>
     <label className="dashboard-month-control"><span className="dashboard-visually-hidden">统计月份</span><input aria-label="统计月份" type="month" min="2000-01" max="9999-12" value={filters.month} onChange={e=>{const value=e.target.value;if(/^\d{4}-(0[1-9]|1[0-2])$/.test(value)&&value>='2000-01'&&value<='9999-12')update('month',value)}}/></label>
     <button type="button" className="dashboard-month-step" aria-label="下个月" title="下个月" disabled={filters.month==='9999-12'} onClick={()=>setFilters(previous=>({...previous,month:shiftDashboardMonth(previous.month,1)}))}><Icon name="chevron" size={15} style={{transform:'rotate(-90deg)'}}/></button>
    </div>
    {!divisionsOnly&&<>
    <label className="dashboard-filter-control"><span>签单人</span><select aria-label="签单人" value={filters.owner} onChange={e=>update('owner',e.target.value)}><option value="">全部签单人</option>{filters.owner&&!options.owners.includes(filters.owner)&&<option value={filters.owner}>{filters.owner}</option>}{options.owners.map(owner=><option key={owner} value={owner}>{owner}</option>)}</select></label>
    <label className="dashboard-filter-control dashboard-customer-control"><span>客户</span><select aria-label="客户" value={filters.customerId} onChange={e=>update('customerId',e.target.value)}><option value="">全部客户</option>{filters.customerId&&!options.customers.some(customer=>customer.id===filters.customerId)&&<option value={filters.customerId}>已选择客户</option>}{options.customers.map(customer=><option key={customer.id} value={customer.id}>{customer.name}</option>)}</select></label>
    </>}
   </div>
   <div className="dashboard-toolbar-end">
    <span className="dashboard-toolbar-status" role="status">{loading?'正在更新…':error?'更新失败':data&&<>更新于 <time dateTime={data.generatedAt} title={dashboardTime(data.generatedAt)}>{new Date(data.generatedAt).toLocaleTimeString('zh-CN',{timeZone:'Asia/Shanghai',hour12:false})}</time></>}</span>
    <div className="dashboard-filter-actions">
     {!divisionsOnly&&hasFilters&&<button type="button" className="dashboard-reset-button" aria-label="重置签单人与客户" onClick={()=>setFilters(previous=>({...previous,owner:'',customerId:''}))}><Icon name="close" size={13}/>重置</button>}
     <button type="button" className="dashboard-today-button" aria-pressed={filters.month===currentMonth} onClick={()=>update('month',currentMonth)}>本月</button>
     <button type="button" className="dashboard-refresh-button" aria-label="刷新数据" disabled={loading} onClick={()=>setRefresh(value=>value+1)}><Icon name="clock" size={14}/>{loading?'更新中':'刷新'}</button>
    </div>
   </div>
   {!divisionsOnly&&<DashboardExclusionSummary value={exclusions} onApply={applyExclusions} excludedOrders={data?.excludedOrders} Icon={Icon}/>}
   {storageError&&<span role="alert" className="dashboard-storage-error">当前筛选已应用，浏览器无法保存。重新打开看板时请核对排除条件。</span>}
  </section>
  {error&&<div className="dashboard-state dashboard-error" role="alert"><Icon name="clock" size={25}/><strong>{data?'看板更新失败，当前保留上次数据':'看板加载失败'}</strong><p>{error}</p><button type="button" className="secondary" onClick={()=>setRefresh(value=>value+1)}>重新加载</button></div>}
  {loading&&!data&&<div className="dashboard-state" role="status" aria-live="polite"><span className="dashboard-loading-mark"/><strong>正在汇总销售数据…</strong><p>{divisionsOnly?'读取事业部月度业绩':'读取订单、回款与预收款记录'}</p></div>}
  {data&&divisionsOnly&&<div className="dashboard-canvas"><DivisionPerformance rows={data.divisions}/></div>}
  {data&&!divisionsOnly&&<>
   <OrderReminders rows={fulfillmentRows}/>
   <div className="dashboard-canvas">
    <DashboardOverview data={data} viewerName={viewerName} month={filters.month} Icon={Icon} canManageTargets={canManageTargets} onManageTargets={onManageTargets} onSalesTargets={onSalesTargets} onOpenDetails={openDetails}/>
    <section className="dashboard-chart-card"><div className="dashboard-chart-heading"><div><h2>每日订单金额</h2><p>已批准销售订单，金额单位：元</p></div><button type="button" className="link-btn" onClick={()=>openDetails('orders')}>全部订单明细 <Icon name="arrow" size={14}/></button></div>
     <div className="dashboard-chart" role="group" aria-label={filters.month+'每日订单金额柱状图，点击日期查看明细'}>
      <div className="dashboard-chart-y" aria-hidden="true">{[1,.75,.5,.25,0].map(scale=><span key={scale}>{axisAmount(maxAmount*scale)}</span>)}</div>
      <div className="dashboard-chart-plot"><div className="dashboard-chart-grid" aria-hidden="true">{[0,1,2,3,4].map(n=><span key={n}/>)}</div><div className="dashboard-chart-columns">{data.daily.map(day=><button type="button" key={day.date} className={'dashboard-chart-column'+(Number(day.amount)>0?' has-value':'')} aria-label={day.date+'，订单金额 '+dashboardMoney(day.amount)+'，'+day.count+' 笔，查看订单'} title={day.date+' · '+dashboardMoney(day.amount)+' · '+day.count+' 笔'} onClick={()=>openDetails('day',day.date)}><span className="dashboard-column-space"><span className="dashboard-column-fill" style={{height:(maxAmount>0?Math.max(0,Number(day.amount))/maxAmount*100:0)+'%'}}/></span><span className="dashboard-column-date">{day.date.slice(-2)}</span></button>)}</div></div>
     </div>
     {maxAmount===0&&<div className="dashboard-chart-empty">所选月份暂无销售订单金额，点击日期可查看明细。</div>}
    </section>
    <DashboardRanks key={key} data={data} DialogLayer={DialogLayer} Icon={Icon}/>
   </div>
   <div className="dashboard-footnotes"><div><Icon name="cash" size={17}/><span>当前预收款余额 <strong>{dashboardMoney(data.summary.advanceBalance)}</strong><small>{data.shopRestricted?'客户余额跨店铺共享，不在此处显示':data.summary.advanceBalance===null?'签单人筛选下不分摊客户余额':'按当前客户余额统计，不随月份回溯'}</small></span></div><p>普通订单按创建日期归属；订单回款为截至当前的累计结算，后续补收会更新历史月份。</p></div>
   {data.warnings?.length>0&&<details className="dashboard-warnings"><summary>统计口径与数据提示（{data.warnings.length}）</summary><ul>{data.warnings.map((warning,index)=><li key={index}>{warning}</li>)}</ul></details>}
   <DialogLayer open={Boolean(selection)&&matching} onClose={()=>setSelection(null)} kind="drawer" label="看板统计明细"><div className="drawer dashboard-detail"><div className="modal-title"><h2>{selection?.kind==='day'?selection.date+' 订单明细':metricTitles[selection?.kind]||'统计明细'}</h2><button type="button" aria-label="关闭明细" onClick={()=>setSelection(null)}><Icon name="close" size={18}/></button></div><div className="modal-body"><p className="dashboard-detail-context">{context}</p><div className="dashboard-detail-total">共 {detailRows.length} 条记录 <strong>{dashboardMoney(sumDashboardMoney(detailRows.map(row=>selection?.kind==='advance'?row.amount:selection?.kind==='paid'?row.paid:selection?.kind==='outstanding'?row.outstanding:row.total)))}</strong></div><div className="table-scroll"><table className="dashboard-detail-table"><thead><tr>{(selection?.kind==='advance'?['登记日期','编号 / 客户','收款方式','收款金额']:['归属日期','订单 / 客户','签单人','订单金额','累计已回款','待回款']).map(header=><th key={header}>{header}</th>)}</tr></thead><tbody>{visibleDetails.map(row=>selection?.kind==='advance'?<tr key={row.id}><td>{row.date}</td><td>{row.orderNumber||orderNumberForId(row.order,data.orders)}<small>{row.customer}</small></td><td>{row.method}</td><td>{dashboardMoney(row.amount)}</td></tr>:<tr key={row.id}><td>{row.date}</td><td>{orderNumber(row)}<small>{row.customer}</small>{row.source==='jushuitan-settlement'&&<small>结算补录</small>}</td><td>{row.owner||'—'}</td><td>{dashboardMoney(row.total)}{Number(row.freight)>0&&<small>含运费 {dashboardMoney(row.freight)}</small>}</td><td>{dashboardMoney(row.paid)}</td><td>{dashboardMoney(row.outstanding)}</td></tr>)}</tbody></table></div>{!detailRows.length&&<div className="empty">暂无符合条件的记录</div>}<Pagination total={detailRows.length} page={currentDetailPage} pageSize={20} onPage={setDetailPage} label="看板明细分页"/><p className="dashboard-detail-context">订单金额使用已生效的执行金额；回款包含核销，金额不代表本月现金流入。</p></div><div className="modal-footer"><button type="button" className="secondary" onClick={()=>setSelection(null)}>关闭明细</button></div></div></DialogLayer>
  </>}
 </div>;
}

function DivisionPerformance({rows}){
 return <section className="dashboard-divisions" aria-label="事业部月度业绩">
  {rows.map(row=>{
   const progress=targetProgress(row.achievedAmount,row.amount);
   const percent=progress.state==='active'?progress.percent.toLocaleString('zh-CN',{maximumFractionDigits:1})+'%':null;
   const unavailable=row.performanceBasis==='unavailable';
   const historical=row.performanceBasis==='legacy-monthly'||row.performanceBasis==='legacy-unavailable';
   return <article key={row.department} aria-label={row.department+'业绩'}>
    <div className="division-heading"><h2>{row.department}</h2>
     {percent&&<span>完成率 <b>{percent}</b></span>}
    </div>
    {unavailable?<p>部门未启用、归属不明或未参与目标统计</p>:<>
     <dl>
      <div><dt>已完成业绩</dt><dd>{row.achievedAmount==null?'待核对':dashboardMoney(row.achievedAmount)}</dd></div>
      <div><dt>月度目标</dt><dd>{row.amount==null?'未设置':dashboardMoney(row.amount)}</dd></div>
     </dl>
     {percent&&<div className="dashboard-progress" role="progressbar" aria-label={row.department+'月度业绩完成率'} aria-valuemin={0} aria-valuemax={100} aria-valuenow={progress.width} aria-valuetext={percent}><span style={{width:progress.width+'%'}}/></div>}
     <p>{row.amount==null?'统计本部门全部成员':'仅统计当月已设目标人员'}{historical?' · 原表月度绩效（截至 '+row.historicalAsOf+'）':' · 不含运费'}</p>
    </>}
   </article>;
  })}
 </section>;
}

export function DashboardOverview({data,month,viewerName,Icon,canManageTargets=false,onManageTargets,onSalesTargets,onOpenDetails}){
 const achievedAmount=dashboardTargetAchievedAmount(data);
 const progress=targetProgress(achievedAmount,data.target.amount,data.targetApplicable);
 const selectedTargetScope=data.target.scope?.mode==='selected';
 const emptyTargetScope=selectedTargetScope&&!data.target.scope?.departmentIds?.length;
 const automaticTarget=data.target.source==='personnel'||selectedTargetScope;
 const showPersonnelBasis=automaticTarget&&progress.state==='active'&&Object.hasOwn(data.target,'achievedAmount');
 const historicalPerformance=['legacy-monthly','legacy-unavailable'].includes(data.target.performanceBasis);
 const historicalAsOf=typeof data.target.historicalAsOf==='string'&&/^\d{4}-\d{2}-\d{2}$/.test(data.target.historicalAsOf)?data.target.historicalAsOf:'';
 return <>
  {data.divisions&&<DivisionPerformance rows={data.divisions}/>}
  {data.departmentTarget&&<DepartmentTarget goal={data.departmentTarget} viewerName={viewerName} Icon={Icon}/>}
  <div className="dashboard-top-grid">
   {data.shopRestricted?<section className="dashboard-goal-card" aria-label="授权店铺订单">
    <div className="dashboard-card-heading"><h2>销售订单</h2><span>已授权店铺</span></div>
    <strong className="dashboard-goal-percent">{count(data.summary.orderCount)}<small> 笔</small></strong>
    <div className="dashboard-goal-source"><span>当前范围不计算公司目标完成率</span>
     {onSalesTargets&&<button type="button" className="link-btn" onClick={()=>onSalesTargets(month)}>查看人员目标 <Icon name="arrow" size={13}/></button>}
    </div>
   </section>:<section className="dashboard-goal-card" aria-label="公司月度业绩目标"><div className="dashboard-card-heading"><h2>公司业绩目标</h2><span>{data.target.performanceBasis==='filtered-orders'?'按筛选后订单计算':historicalPerformance?'原表月度绩效':selectedTargetScope?'参与部门目标汇总':automaticTarget?'销售目标自动汇总':'公司月度目标'}</span></div>
    {progress.state==='active'?<><strong className="dashboard-goal-percent">{progress.percent.toLocaleString('zh-CN',{maximumFractionDigits:1})}<small>%</small></strong><div className="dashboard-progress" role="progressbar" aria-label="月度业绩目标完成率" aria-valuemin={0} aria-valuemax={100} aria-valuenow={progress.width} aria-valuetext={progress.percent.toFixed(1)+'%'}><span style={{width:progress.width+'%'}}/></div><div className="dashboard-goal-amounts"><span>当前 {dashboardMoney(achievedAmount)}</span><span>目标 {dashboardMoney(data.target.amount)}</span></div></>:<div className="dashboard-goal-empty"><strong>{progress.state==='filtered'?'当前筛选不计算公司完成率':progress.state==='unavailable'?'完成业绩待核对':progress.state==='zero'?(emptyTargetScope?'暂无参与部门':'本月目标为 0 元'):'本月目标未设置'}</strong><span>{progress.state==='filtered'?'切换全部签单人与客户，查看公司目标进度。':progress.state==='unavailable'?'暂不计算完成率，请核对月度绩效数据。':progress.state==='zero'?(emptyTargetScope?'请先选择参与部门，再设置人员目标。':automaticTarget?'调整参与范围或人员目标后显示完成率。':'设置大于零的目标后显示完成率。'):'设置销售人员月目标，自动汇总公司目标。'}</span>{canManageTargets&&!onSalesTargets&&!automaticTarget&&['unset','zero'].includes(progress.state)&&<button type="button" className="link-btn" onClick={onManageTargets}>设置公司目标 <Icon name="arrow" size={14}/></button>}</div>}
    <div className="dashboard-goal-source">
     <span>{automaticTarget?<>{selectedTargetScope&&'参与范围内 · '}
      {showPersonnelBasis?<>仅统计当月已设目标人员的业绩（{count(data.target.personCount)} 人）</>:<>已设置 {count(data.target.personCount)} 人</>}
      {progress.state==='filtered'&&<> · 公司目标 {dashboardMoney(data.target.amount)}</>}
     </>:data.target.source==='manual'?'独立公司目标':'人员目标按月自动汇总'}
     {historicalPerformance&&<><br/>{historicalAsOf&&<>截至 {historicalAsOf} · </>}订单与回款的当前统计另列。</>}</span>
     {onSalesTargets&&<button type="button" className="link-btn" onClick={()=>onSalesTargets(month)}>{selectedTargetScope&&data.target.personCount===0?'查看参与范围':canManageTargets?(automaticTarget?'调整人员目标':'设置人员目标'):'查看人员目标'}<Icon name="arrow" size={13}/></button>}
    </div>
   </section>}
   <button type="button" className="dashboard-count-card dashboard-count-settled" onClick={()=>onOpenDetails('settled')}><span>已结清订单数量</span><strong>{count(data.summary.settledCount)}</strong><small>查看订单 <Icon name="arrow" size={14}/></small></button>
   <button type="button" className="dashboard-count-card dashboard-count-pending" onClick={()=>onOpenDetails('pending')}><span>待回款订单数量</span><strong>{count(data.summary.pendingCount)}</strong><small>包含部分回款 <Icon name="arrow" size={14}/></small></button>
  </div>
  <div className="dashboard-money-grid">
   <Metric title="订单总金额" value={data.summary.orderAmount} note={Number(data.summary.freightAmount)>0?count(data.summary.orderCount)+' 笔 · 含运费 '+dashboardMoney(data.summary.freightAmount)+'，运费不计入业绩':'已批准销售订单 · '+count(data.summary.orderCount)+' 笔'} tone="orange" Icon={Icon} onClick={()=>onOpenDetails('amount')}/>
   <Metric title="订单累计已回款" value={data.summary.settledAmount} note="截至当前，包含预收款核销" tone="blue" Icon={Icon} onClick={()=>onOpenDetails('paid')}/>
   <Metric title="本月新增预收款" value={data.summary.advanceReceived} note="按收款登记日期统计" tone="olive" Icon={Icon} onClick={()=>onOpenDetails('advance')}/>
   <Metric title="待回款金额" value={data.summary.outstandingAmount} note="所选月份订单截至当前未结清金额" tone="blue" Icon={Icon} onClick={()=>onOpenDetails('outstanding')}/>
  </div>
 </>;
}

function DepartmentTarget({goal,viewerName,Icon}){
 const mine=viewerTarget(goal.rows,viewerName);
 const amount=value=>value==null?'未设置':dashboardMoney(value);
 return <details className="dashboard-department-target">
  <summary>
   <span className="dashboard-department-name"><strong>{goal.department}</strong><span>已设置 {goal.personCount} / {goal.rows.length} 人</span></span>
   <span>部门总目标<strong>{amount(goal.amount)}</strong></span>
   {mine&&<span>我的目标<strong>{amount(mine.amount)}</strong></span>}
   <span className="dashboard-department-toggle">个人目标 <Icon name="chevron" size={16}/></span>
  </summary>
  {goal.rows.length?<dl>{goal.rows.map((row,index)=><div key={index} className={row===mine?'is-mine':undefined}>
   <dt>{row.owner}{row===mine&&<small>我</small>}</dt>
   <dd>{amount(row.amount)}</dd>
  </div>)}</dl>:<p>暂无可确认归属的部门成员，请核对人员姓名和所属部门。</p>}
 </details>;
}

function Metric({title,value,note,tone,Icon,onClick}){
 return <button type="button" className={'dashboard-money-card dashboard-tone-'+tone} onClick={onClick}><span>{title}</span><strong>{dashboardMoney(value)}</strong><small>{note}<Icon name="arrow" size={15}/></small></button>;
}

function axisAmount(value){
 if(value>=100000000)return(value/100000000).toLocaleString('zh-CN',{maximumFractionDigits:1})+'亿';
 if(value>=10000)return(value/10000).toLocaleString('zh-CN',{maximumFractionDigits:1})+'万';
 return value.toLocaleString('zh-CN',{maximumFractionDigits:0});
}
