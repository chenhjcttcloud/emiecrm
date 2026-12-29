import React,{useEffect,useRef,useState} from 'react';
import {authorizedFetch} from './authApi';
import './orderExport.css';

const excelType='application/vnd.openxmlformats-officedocument.spreadsheetml.sheet';

export default function OrderExport({Icon,query,items=false,details=true,disabled=false}){
  const [pending,setPending]=useState('');
  const [error,setError]=useState('');
  const active=useRef(null);
  useEffect(()=>{
    setPending('');
    setError('');
    return ()=>{active.current?.abort();active.current=null};
  },[query,items,details]);

  async function download(lines){
    if(active.current||disabled)return;
    const label=lines?'订单明细':'订单汇总';
    const request=new AbortController();
    active.current=request;
    setError('');
    setPending(label);
    try{
      const path=items?'sales/items/export.xlsx?'+query:'orders/export.xlsx?'+query+'&details='+lines;
      const response=await authorizedFetch('/api/'+path,{signal:request.signal,cache:'no-store'});
      if(!response.ok){
        const problem=await response.json().catch(()=>null);
        throw Error(problem?.error||'导出失败，请刷新后重试');
      }
      if(!response.headers.get('content-type')?.includes(excelType))throw Error('未收到 Excel 文件，请刷新后重试');
      const file=await response.blob();
      if(request.signal.aborted)return;
      if(!file.size)throw Error('文件为空，请重试');
      const url=URL.createObjectURL(file);
      const link=document.createElement('a');
      link.href=url;
      link.download=label+'-'+new Date().toLocaleDateString('sv-SE',{timeZone:'Asia/Shanghai'})+'.xlsx';
      link.click();
      setTimeout(()=>URL.revokeObjectURL(url),30000);
    }catch(problem){
      if(!request.signal.aborted)setError(problem.message||'导出失败，请重试');
    }finally{
      if(active.current===request){active.current=null;setPending('')}
    }
  }

  return <div className="order-excel" aria-busy={Boolean(pending)}>
    {(items?[true]:details?[false,true]:[false]).map(lines=>{
      const label=lines?'订单明细':'订单汇总';
      return <button type="button" key={label} className="secondary" aria-label={'导出'+label}
        title={'Excel · 导出全部筛选结果，'+(lines?'每个商品一行':'每张订单一行')}
        disabled={disabled||Boolean(pending)} onClick={()=>download(lines)}>
        <Icon name="export" size={15}/>{pending===label?'正在导出…':'导出'+label}
      </button>;
    })}
    {error&&<span className="order-excel-error" role="alert">{error}</span>}
  </div>;
}
