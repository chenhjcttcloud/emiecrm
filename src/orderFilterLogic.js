export const emptyOrderFilters=()=>({customer:'',status:'',owner:'',updatedFrom:'',updatedTo:''});
const beijingDateFormatter=new Intl.DateTimeFormat('sv-SE',{timeZone:'Asia/Shanghai'});
export function orderDate(value){
 if(!value)return '';
 if(/(?:Z|[+-]\d{2}:?\d{2})$/i.test(value)){
  const date=new Date(value);
  return Number.isNaN(date.getTime())?'':beijingDateFormatter.format(date);
 }
 return /^\d{4}-\d{2}-\d{2}/.test(value)?value.slice(0,10):'';
}
export function matchesOrderFilters(order,filters){
 if(filters.customer&&order.customer!==filters.customer)return false;
 if(filters.status&&order.status!==filters.status)return false;
 if(filters.owner&&order.owner!==filters.owner)return false;
 if(!filters.updatedFrom&&!filters.updatedTo)return true;
 const date=orderDate(order.updated);
 if((filters.updatedFrom||filters.updatedTo)&&!date)return false;
 return (!filters.updatedFrom||date>=filters.updatedFrom)&&(!filters.updatedTo||date<=filters.updatedTo);
}
