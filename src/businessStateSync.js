// Keep unsuccessful action refreshes pending for the next poll. An older
// confirmation must not clear changes noticed while that confirmation ran.
export function createBusinessStateSync(refresh){
 let changed=0,confirmed=0;
 return {
  markChanged(){changed++},
  needsRefresh(){return changed>confirmed},
  async refresh(){
   const version=changed;
   const state=await refresh({afterInflight:true});
   if(state==null)throw Error('业务数据刷新失败，请重试。');
   confirmed=Math.max(confirmed,version);
   return state;
  }
 };
}
