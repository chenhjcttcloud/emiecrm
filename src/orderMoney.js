const maxCents=99999999999999n;

// Sum decimal products exactly, then round the total to cents once (same as the backend).
function goodsCents(items){
 let units=0n;
 for(const item of items){
  const qty=String(item.qty??''),price=String(item.price??'');
  if(!/^\d+(?:\.\d{1,6})?$/.test(qty)||!/^\d+(?:\.\d{1,6})?$/.test(price)||qty.length>20||price.length>20)return null;
  const scaled=(value,digits)=>{const[whole,fraction='']=value.split('.');return BigInt(whole)*10n**BigInt(digits)+BigInt(fraction.padEnd(digits,'0'))};
  const quantity=scaled(qty,6),unitPrice=scaled(price,6);
  if(quantity<=0n||quantity>1000000000000000n||unitPrice>999999999999990000n)return null;
  units+=quantity*unitPrice;
 }
 const cents=(units+5000000000n)/10000000000n;
 return cents>maxCents?null:Number(cents);
}

export function orderTotal(items){
 const cents=goodsCents(items);
 return cents===null?null:cents/100;
}

// An empty freight input clears a draft's previous charge. Keep it separate from SKU prices.
export function orderAmounts(items,freight=0){
 const goods=goodsCents(items),charge=moneyCents(freight===''?0:freight);
 return {
  goods:goods===null?null:goods/100,
  freight:charge===null?null:charge/100,
  total:goods===null||charge===null||goods+charge>maxCents?null:(goods+charge)/100
 };
}

const unitPriceFormat=new Intl.NumberFormat('zh-CN',{style:'currency',currency:'CNY',minimumFractionDigits:2,maximumFractionDigits:6});
export const unitPriceMoney=value=>value===null||value===undefined||value===''||!Number.isFinite(Number(value))?'—':unitPriceFormat.format(String(value));

export function moneyCents(value){
 const text=String(value??'');
 if(!/^\d+(?:\.\d{1,2})?$/.test(text)||text.length>20)return null;
 const[whole,fraction='']=text.split('.');const cents=BigInt(whole)*100n+BigInt(fraction.padEnd(2,'0'));
 return cents>maxCents?null:Number(cents);
}
