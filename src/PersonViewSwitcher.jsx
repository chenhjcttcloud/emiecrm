import React,{useCallback,useEffect,useRef,useState} from 'react';
import {api,personDirectoryChannel,previewPerson,returnToSelf} from './authApi';
import './personView.css';

export default function PersonViewSwitcher({user,Icon}){
 const dialog=useRef(null),directory=useRef(null),selection=useRef(null);
 const[opened,setOpened]=useState(false),[loading,setLoading]=useState(false);
 const[people,setPeople]=useState(null),[search,setSearch]=useState('');
 const[error,setError]=useState(''),[switching,setSwitching]=useState('');
 const refresh=useCallback(async (replace=false)=>{
  if(!dialog.current?.open||selection.current||(!replace&&directory.current))return;
  directory.current?.abort();
  const controller=new AbortController();
  directory.current=controller;
  setLoading(true);
  try{
   const rows=await api('auth/view-users',undefined,{signal:controller.signal});
   if(controller.signal.aborted)return;
   setPeople(rows);
   setError('');
  }catch(e){
   if(controller.signal.aborted)return;
   if(e.status===401||e.status===403)setPeople(null);
   setError(e.message);
  }finally{
   if(directory.current===controller){
    directory.current=null;
    setLoading(false);
   }
  }
 },[]);

 useEffect(()=>{
  if(!opened||!user.canSwitchView)return;
  const update=()=>{if(!document.hidden)void refresh()};
  const channel=personDirectoryChannel();
  if(channel)channel.onmessage=()=>{if(!document.hidden)void refresh(true)};
  const timer=setInterval(update,10000);
  window.addEventListener('focus',update);
  document.addEventListener('visibilitychange',update);
  void refresh();
  return ()=>{
   clearInterval(timer);
   window.removeEventListener('focus',update);
   document.removeEventListener('visibilitychange',update);
   channel?.close();
   directory.current?.abort();
   directory.current=null;
   selection.current?.abort();
   selection.current=null;
  };
 },[opened,user.canSwitchView,refresh]);
 if(!user.canSwitchView)return null;

 function open(){
  setSearch('');setPeople(null);setSwitching('');setError('');
  dialog.current.showModal();
  setOpened(true);
 }
 async function select(name){
  if(selection.current)return;
  directory.current?.abort();
  selection.current=new AbortController();
  const {signal}=selection.current;
  setError('');
  setSwitching(name);
  try{await previewPerson(name,signal)}
  catch(e){if(!signal.aborted){selection.current=null;setError(e.message);setSwitching('')}}
 }
 const available=people?.filter(person=>!user.viewingAs||person.name!==user.name).length;
 const query=search.trim().toLowerCase();
 const filtered=people?.filter(person=>[person.displayName,person.department,person.role,person.name]
  .some(value=>value?.toLowerCase().includes(query)));
 return <>
  {user.viewingAs&&<span className="person-view-active" role="status">
   <strong>只读</strong><span title={user.displayName||user.name}>{user.displayName||user.name}</span>
  </span>}
  <button type="button" className="person-view-button" onClick={open} aria-label="切换人员视角" title="切换人员视角" aria-haspopup="dialog">
   <Icon name="customers" size={16}/><span>切换视角</span>
  </button>
  {user.viewingAs&&<button type="button" className="person-view-button person-view-back" onClick={returnToSelf}>返回本人</button>}
  <dialog className="person-view-dialog" ref={dialog} aria-label="切换人员视角"
    onClose={()=>{selection.current?.abort();setOpened(false);setPeople(null)}} onClick={e=>{if(e.target===dialog.current)dialog.current.close()}}>
   <section>
    <div className="person-view-heading">
     <h2>切换人员视角</h2>
     <button type="button" aria-label="关闭" onClick={()=>dialog.current.close()}><Icon name="close"/></button>
    </div>
    <p>仅在当前标签页按所选人员的权限查看，无法提交更改。</p>
    <label className="person-view-search"><Icon name="search" size={16}/>
     <input type="search" autoFocus placeholder="搜索姓名、部门或角色" value={search} onChange={e=>setSearch(e.target.value)}/>
    </label>
    <div className="person-view-tools">
     <span aria-live="polite">{people&&`可切换 ${available} 人`}{query&&people&&` · 匹配 ${filtered.length} 人`}</span>
     <button type="button" aria-label="刷新人员名单" disabled={loading||!!switching} onClick={()=>refresh()}>
      {loading?'刷新中…':'刷新名单'}
     </button>
    </div>
    {error&&<p role="alert">{error}</p>}
    <div className="person-view-list">
     {!people&&!error&&<p role="status">正在加载人员…</p>}
     {filtered?.length===0&&<p role="status">{people.length?'没有匹配的人员':'暂无其他已授权人员'}</p>}
     {filtered?.map(person=>{
      const current=user.viewingAs&&person.name===user.name;
      const name=person.displayName||person.name;
      return <button key={person.name} type="button" className="person-view-option" title={person.name}
        disabled={current||!!switching} onClick={()=>select(person.name)}>
       <span className="person-view-avatar" aria-hidden="true">{name.slice(-2)}</span>
       <span className="person-view-info"><strong>{name}</strong><small>{person.department||'未分配部门'} · {person.role}</small></span>
       {current?'当前视角':switching===person.name?'切换中…':<Icon name="arrow" size={16}/>}
      </button>;
     })}
    </div>
   </section>
  </dialog>
 </>;
}
