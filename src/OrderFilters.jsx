import React,{useMemo} from 'react';
import PaymentMethodPicker from './PaymentMethodPicker';
import {emptyOrderFilters} from './orderFilterLogic';
export default function OrderFilters({orders,customers,members,options,value,onChange,expanded,onExpanded,Icon}){
 const customerOptions=useMemo(()=>expanded?(options?.customers||[...new Set([...customers.map(c=>c.name),...orders.map(o=>o.customer)])].filter(Boolean)):[],[expanded,options,customers,orders]);
 const statusOptions=useMemo(()=>expanded?(options?.statuses||[...new Set(['草稿','审批中','已批准',...orders.map(o=>o.status)])].filter(Boolean)):[],[expanded,options,orders]);
 const ownerOptions=useMemo(()=>expanded?(options?.owners||[...new Set([...members,...orders.map(o=>o.owner)])].filter(Boolean)):[],[expanded,options,members,orders]);
 const patch=(key,next)=>onChange({...value,[key]:next});
 const dateText=[value.updatedFrom||'不限',value.updatedTo||'不限'].join(' 至 ');
 const fields=[['customer','客户名称',value.customer],['status','审批状态',value.status],['owner','签单人',value.owner],['updated','更新时间',value.updatedFrom||value.updatedTo?dateText:'']];
 const clear=key=>onChange({...value,...(key==='updated'?{updatedFrom:'',updatedTo:''}:{[key]:''})});
 const active=fields.filter(([, , text])=>text);
 return <>
 {active.length>0&&<div className="filters">
   {active.map(([key,label,text])=><div className="order-filter-chip has-value" key={key}>
     <button type="button" onClick={()=>onExpanded(true)} aria-expanded={expanded}>{label}<strong title={text}>：{text}</strong><Icon name="chevron" size={13}/></button>
     <button type="button" aria-label={'清除'+label+'筛选'} onClick={()=>clear(key)}><Icon name="close" size={12}/></button>
   </div>)}
   <button type="button" className="link-btn" onClick={()=>onChange(emptyOrderFilters())}>重置筛选</button>
 </div>}
 {expanded&&<div className="order-filter-panel"><div className="order-filter-grid"><div className="field"><span>客户名称</span><PaymentMethodPicker label="筛选客户" options={customerOptions} value={value.customer} onChange={v=>patch('customer',v)}/></div><label className="field"><span>审批状态</span><select value={value.status} onChange={e=>patch('status',e.target.value)}><option value="">全部审批状态</option>{statusOptions.map(s=><option key={s}>{s}</option>)}</select></label><div className="field"><span>签单人</span><PaymentMethodPicker label="筛选签单人" options={ownerOptions} value={value.owner} onChange={v=>patch('owner',v)}/></div><div className="field"><span>更新时间（北京时间）</span><div className="order-filter-dates"><input type="date" aria-label="更新开始日期" max={value.updatedTo||undefined} value={value.updatedFrom} onChange={e=>patch('updatedFrom',e.target.value)}/><span>至</span><input type="date" aria-label="更新结束日期" min={value.updatedFrom||undefined} value={value.updatedTo} onChange={e=>patch('updatedTo',e.target.value)}/></div></div></div>{value.updatedFrom&&value.updatedTo&&value.updatedFrom>value.updatedTo&&<p className="system-error" role="alert">开始日期不能晚于结束日期，请调整日期范围。</p>}<div className="order-filter-caption">多个条件同时生效，日期范围包含开始和结束当天。<button type="button" className="link-btn" onClick={()=>onChange(emptyOrderFilters())}>清空全部条件</button></div></div>}</>;
}
