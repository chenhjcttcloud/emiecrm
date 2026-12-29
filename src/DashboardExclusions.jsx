import React,{useState} from 'react';
import {DASHBOARD_KEYWORD_LENGTH,DASHBOARD_MAX_KEYWORDS,dashboardMoney,normalizeDashboardExclusions} from './dashboardModel';

export function DashboardExclusionSettings({value,onApply,Icon,DialogLayer}){
 const [draft,setDraft]=useState(null);
 const count=Number(value.excludeSam)+value.excludeCustomerNames.length;
 const names=draft?.excludeCustomerNames||[];
 const close=()=>setDraft(null);
 const updateNames=excludeCustomerNames=>setDraft({...draft,excludeCustomerNames});
 function save(event){
  event.preventDefault();
  onApply(normalizeDashboardExclusions(draft));
  close();
 }
 return <>
  <button type="button" className={'secondary dashboard-exclusion-trigger'+(count?' is-active':'')} aria-haspopup="dialog" aria-label="筛选设置" onClick={()=>setDraft(value)}>
   <Icon name="filter" size={16}/>筛选设置{count>0&&<span>{count}</span>}
  </button>
  <DialogLayer open={Boolean(draft)} onClose={close} label="销售看板筛选设置">
   {draft&&<form className="modal dashboard-exclusion-form" onSubmit={save}>
    <div className="modal-title"><h2>销售看板筛选设置</h2><button type="button" aria-label="关闭筛选设置" onClick={close}><Icon name="close"/></button></div>
    <div className="modal-body">
     <p className="dashboard-exclusion-intro">仅对本机当前账号的销售看板生效，切换月份后保留。</p>
     <div className="dashboard-exclusion-presets">
      <label><span><strong>排除山姆订单</strong><small>匹配客户名称中的「山姆」、Sam’s 和 Sams</small></span>
       <input type="checkbox" role="switch" aria-label="排除山姆订单" checked={draft.excludeSam} onChange={e=>setDraft({...draft,excludeSam:e.target.checked})}/>
      </label>
      <div><strong>海外提货单</strong><span><Icon name="check" size={14}/>已自动排除</span></div>
     </div>
     <div className="dashboard-exclusion-heading"><strong>其他排除条件</strong><span>{names.length} / {DASHBOARD_MAX_KEYWORDS}</span></div>
     <p>客户档案名或单据上的客户名称包含任一关键词时排除，不区分大小写。</p>
     {names.map((name,i)=><div className="dashboard-exclusion-row" key={i}>
      <span>客户名称</span><span>不包含</span>
      <input aria-label={'客户名称不包含 '+(i+1)} maxLength={DASHBOARD_KEYWORD_LENGTH} placeholder="输入客户名称关键词" value={name}
       onChange={e=>updateNames(names.map((item,index)=>index===i?e.target.value:item))}/>
      <button type="button" aria-label={'删除条件 '+(i+1)} onClick={()=>updateNames(names.filter((_,index)=>index!==i))}><Icon name="close" size={15}/></button>
     </div>)}
     <button type="button" className="link-btn dashboard-exclusion-add" disabled={names.length>=DASHBOARD_MAX_KEYWORDS} onClick={()=>updateNames([...names,''])}><Icon name="plus" size={14}/>添加条件</button>
     <p className="dashboard-exclusion-note">启用后，公司完成金额按筛选后的订单合计，历史月份也按订单重算。事业部业绩、公司目标和人员业绩保持不变。</p>
    </div>
    <div className="modal-footer">
     <button type="button" className="link-btn" disabled={!draft.excludeSam&&!names.length} onClick={()=>setDraft(normalizeDashboardExclusions(null))}>清空条件</button>
     <button type="button" className="secondary" onClick={close}>取消</button>
     <button type="submit" className="primary" disabled={names.some(name=>!name.trim())}>保存筛选</button>
    </div>
   </form>}
  </DialogLayer>
 </>;
}

export function DashboardExclusionSummary({value,onApply,excludedOrders,Icon}){
 if(!value.excludeSam&&!value.excludeCustomerNames.length)return null;
 return <div className="dashboard-exclusion-summary">
  <span>本机排除</span>
  {value.excludeSam&&<button type="button" aria-label="取消排除山姆" onClick={()=>onApply({...value,excludeSam:false})}>山姆<Icon name="close" size={13}/></button>}
  {value.excludeCustomerNames.map(name=><button type="button" key={name} aria-label={'取消排除 '+name} onClick={()=>onApply({...value,excludeCustomerNames:value.excludeCustomerNames.filter(item=>item!==name)})}>
   <span title={name}>{name}</span><Icon name="close" size={13}/>
  </button>)}
  {excludedOrders&&<span role="status">已排除 {excludedOrders.count} 笔销售订单，合计 <strong>{dashboardMoney(excludedOrders.amount)}</strong></span>}
  <button type="button" className="link-btn" onClick={()=>onApply(normalizeDashboardExclusions(null))}>清空排除</button>
 </div>;
}
