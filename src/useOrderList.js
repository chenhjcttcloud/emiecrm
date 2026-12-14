import {useCallback,useEffect,useRef,useState} from 'react';
import {createOrderListStore,orderListQuery} from './orderListModel';

export default function useOrderList(api,enabled,params){
 const store=useRef(null),latest=useRef(params),active=useRef(enabled),timer=useRef(null);
 latest.current=params;active.current=enabled;
 const [snapshot,setSnapshot]=useState(()=>{
  store.current=createOrderListStore(api,value=>setSnapshot(value));
  return store.current.getSnapshot();
 });
 const key=orderListQuery(params),previousQuery=useRef(params.query);
 useEffect(()=>{
  if(enabled)store.current.start(latest.current);
  return()=>{clearTimeout(timer.current);store.current.dispose()};
 },[enabled,api]);
 useEffect(()=>{
  if(!enabled)return;
  store.current.configure(latest.current);
  clearTimeout(timer.current);
  const changed=previousQuery.current!==latest.current.query;
  previousQuery.current=latest.current.query;
  if(changed)timer.current=setTimeout(()=>store.current.refresh(),180);
  else void store.current.refresh();
  return()=>clearTimeout(timer.current);
 },[enabled,key]);
 useEffect(()=>{
  if(!enabled)return;
  const poll=setInterval(()=>{if(document.visibilityState!=='hidden')store.current.refresh()},60000);
  return()=>clearInterval(poll);
 },[enabled]);
 const refresh=useCallback(options=>{
  if(!active.current)return Promise.resolve(null);
  clearTimeout(timer.current);store.current.configure(latest.current);
  return store.current.refresh(options);
 },[]);
 return {...snapshot,refresh};
}
