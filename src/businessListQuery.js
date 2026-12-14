import {matchesCustomerFilters} from './customerFilterLogic.js';
import {matchesOrderFilters} from './orderFilterLogic.js';

// Business snapshots are immutable. Keep each record's full JSON search text
// for this list's lifetime, including nested fields used by existing searches.
export function createBusinessListQuery(records){
 const searchTexts=new WeakMap();
 return ({query='',filter='',customerFilters,orderFilters,sort=false}={})=>{
  const term=query.trim().toLowerCase();
  const rows=records.filter(record=>{
   if(term){
    let text=searchTexts.get(record);
    if(text===undefined){text=JSON.stringify(record).toLowerCase();searchTexts.set(record,text)}
    if(!text.includes(term))return false;
   }
   if(filter&&![record.status,record.owner,record.customer,record.channel].includes(filter))return false;
   if(customerFilters&&!matchesCustomerFilters(record,customerFilters))return false;
   return !orderFilters||matchesOrderFilters(record,orderFilters);
  });
  return sort?rows.reverse():rows;
 };
}
