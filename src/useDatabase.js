import {useCallback,useEffect,useRef,useState} from 'react';
import {api} from './authApi';
import {createBusinessDataStore} from './businessDataStore';

export default function useDatabase(canWrite,{deferInitialRead=false}={}){
 const store=useRef(null);
 const[snapshot,setSnapshot]=useState(()=>{
  store.current=createBusinessDataStore(api,setSnapshotLater);
  return store.current.getSnapshot();
 });
 function setSnapshotLater(value){setSnapshot(value)}

 useEffect(()=>{
  store.current.start(canWrite,{deferInitialRead:true});
  return()=>store.current.dispose();
 },[canWrite]);
 // Navigation only changes whether this page needs the complete snapshot. Keep
 // the session's store and in-flight read alive when another module is shown.
 useEffect(()=>{
  if(!deferInitialRead)void store.current.refresh({maxAgeMs:3000});
 },[canWrite,deferInitialRead]);

 const save=useCallback((next,receiptVerification)=>store.current.save(next,receiptVerification),[]);
 const setDatabase=useCallback(update=>store.current.setData(update),[]);
 const retry=useCallback(()=>store.current.retry(),[]);
 const refresh=useCallback(options=>store.current.refresh(options),[]);
 const markStale=useCallback(()=>store.current.markStale(),[]);
 const ensureFresh=useCallback(()=>store.current.ensureFresh(),[]);
 return[snapshot.data,save,setDatabase,snapshot.loading,snapshot.loadError,retry,
  refresh,snapshot.refreshing,snapshot.refreshError,snapshot.loaded,markStale,ensureFresh];
}
