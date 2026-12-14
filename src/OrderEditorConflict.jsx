import React from 'react';
import {mergeOrderEditorDraft} from './orderEditorModel';

const labels={
 customers:{name:'名称',entity:'主体',owner:'负责人',contact:'联系人',phone:'电话'},
 products:{name:'名称',code:'产品代码',jstSku:'SKU',model:'型号',unit:'单位',price:'商品资料价格',category:'类别',
  enabled:'启用',historicalOnly:'仅供历史订单使用',source:'来源',jstEnvironment:'所属环境'}
};
const display=value=>value===true?'是':value===false?'否':value==null||value===''?'未填写':String(value);

// Compare only the chosen rows, keeping customer and product identifiers in separate namespaces.
export function changedEditorReferences(previous,latest,draft){
 const changes=[];
 function compare(key,ids){
  const changed=[...new Set(ids)].filter(id=>id&&previous.referenceEtags[key][id]!==latest.referenceEtags[key][id]);
  if(!changed.length)return;
  const before=new Map(previous[key].map(row=>[row.id,row])),after=new Map(latest[key].map(row=>[row.id,row]));
  for(const id of changed){
   const a=before.get(id),b=after.get(id);
   const name=(key==='customers'?'客户「':'商品「')+(a?.name||b?.name||id)+'」';
   if(!b){changes.push(name+'已不可用，请重新选择');continue}
   if(!a){changes.push(name+'已恢复，请确认所选资料');continue}
   for(const [field,label] of Object.entries(labels[key])){
    if(a[field]!==b[field])changes.push(name+'的'+label+'从“'+display(a[field])+'”改为“'+display(b[field])+'”');
   }
  }
 }
 compare('customers',[draft.customerId]);
 compare('products',(draft.items||[]).map(item=>item.product));
 return changes;
}

function describe(key,values,context){
 const [first,second]=values;
 if(key==='items')return first?.map((line,i)=>{
  const name=context.products.find(row=>row.id===line.product)?.name||line.product||'未选商品';
  return (i+1)+'. '+name+'，数量 '+display(line.qty)+'，销售价 '+display(line.price)+(line.approvalDiscount!=null?'，折扣 '+line.approvalDiscount:'');
 }).join('\n')||'无明细';
 if(key==='attachments')return first?.map((file,i)=>file.name||'附件 '+(i+1)).join('、')||'无附件';
 if(key==='paymentDetails')return first?.map(row=>[row.receiptDate,row.method,row.amount].map(display).join(' · ')).join('\n')||display(second);
 if(key==='customerId')return context.customers.find(row=>row.id===first)?.name||second||display(first);
 if(key==='type')return display(first)+(second?'（海外退税）':'');
 if(key==='approvalDraft.shopId'){
  const [shopId,shopName,warehouseId,warehouseName,credit,mode,code,company]=values;
  return [shopName||shopId,warehouseName||warehouseId,credit?'账期发货':'',company||code||(mode==='WAREHOUSE'?'由仓库安排':'')].filter(Boolean).join(' · ')||'未填写';
 }
 return values.filter(value=>value!=null&&value!=='').join(' · ')||'未填写';
}

export default function OrderEditorConflict({value,loading,onReload,onChange,onApply}){
 const differences=value.latest?mergeOrderEditorDraft(value.base,value.mine,value.latest.order||value.base).conflicts:[];
 return <section className="system-error" aria-label="订单更新核对">
  <h3>订单或参考资料已更新，填写内容已保留</h3>
  {!value.latest?<><p>{value.error||'请读取最新资料后核对，再次提交。'}</p><button type="button" className="secondary" disabled={loading} onClick={onReload}>{loading?'正在读取最新资料…':'刷新并核对'}</button></>:<>
   <p>未冲突的修改会合并。审批和收款状态以最新记录为准，核对后请再次提交。</p>
   {differences.map(conflict=><fieldset key={conflict.key}><legend>{conflict.label}被双方修改，请选择</legend>
    {[['mine','保留我填写'],['latest','采用最新']].map(([choice,label])=><label className="field" key={choice}>
     <span><input type="radio" name={'editor-choice-'+conflict.key} checked={value.choices[conflict.key]===choice}
      onChange={()=>onChange(previous=>({...previous,choices:{...previous.choices,[conflict.key]:choice}}))}/>{label}</span>
     <span style={{whiteSpace:'pre-wrap',overflowWrap:'anywhere'}}>{describe(conflict.key,conflict[choice],value.latest)}</span>
    </label>)}
   </fieldset>)}
   {value.changes.length>0&&<>
    <ul>{value.changes.map((line,index)=><li key={index}>{line}</li>)}</ul>
    <label><input type="checkbox" checked={value.referencesReviewed} onChange={event=>{
     const checked=event.target.checked;onChange(previous=>({...previous,referencesReviewed:checked}));
    }}/>已核对更新后的客户和商品资料</label>
   </>}
   <button type="button" className="secondary" disabled={loading||differences.some(row=>!value.choices[row.key])||!value.referencesReviewed} onClick={onApply}>应用核对结果</button>
  </>}
 </section>;
}
