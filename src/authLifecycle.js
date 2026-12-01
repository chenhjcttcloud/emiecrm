// A lifecycle change invalidates both pending UI results and pending credential writes.
// Effect cleanup deliberately does not advance it: StrictMode reuses the same initializer.
export function createAuthLifecycle(){
 let generation=0;
 return {capture(){const expected=generation;return()=>expected===generation},invalidate(){generation++}};
}

export const AUTH_LOGOUT_KEY='crm-auth-logout';

// Only an opaque notification is shared across tabs. Bearer credentials stay in sessionStorage.
export function createLogoutNotifier({target,storage,onLogout,nonce=()=>Date.now()+'-'+Math.random()}){
 const receive=event=>{
  if(event.key!==AUTH_LOGOUT_KEY||!event.newValue)return;
  if(storage&&event.storageArea&&event.storageArea!==storage)return;
  onLogout();
 };
 target.addEventListener('storage',receive);
 return {
  publish(){try{(storage??target.localStorage).setItem(AUTH_LOGOUT_KEY,nonce())}catch{/* Other tabs still lose server authorization. */}},
  close(){target.removeEventListener('storage',receive)},
 };
}
