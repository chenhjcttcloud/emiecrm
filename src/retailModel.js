const DAY = 86400000;
const shanghai = {timeZone:'Asia/Shanghai'};

export const RETAIL_CUSTOMER_NAME='亿觅官方旗舰店';
export const retailMarkets={ALL:'全部',DOMESTIC:'国内',OVERSEAS:'海外',UNKNOWN:'未分类'};

export const retailFilters = {
  ALL:'全部记录', SALE:'计入销售', CANCELLED:'已取消', REFUND:'退款类订单',
  REVIEW:'待核对', UNMATCHED:'含未匹配 SKU', AFTERSALE:'补发与换货', OTHER:'其他',
};

export const retailSaleStatuses = {
  WaitConfirm:'待审核', WaitFConfirm:'待财审', WaitOuterSent:'待外仓发货', Delivering:'发货中', Sent:'已发货',
};

const retailDay=new Intl.DateTimeFormat('sv-SE',shanghai);

export function retailMonthToDate(now=new Date()){
  const end=retailDay.format(now);
  return {start:end.slice(0,7)+'-01',end};
}

export function retailPeriod(days=30, now=new Date()){
  const end=retailDay.format(now);
  const start=new Date(Date.parse(end)-(days-1)*DAY).toISOString().slice(0,10);
  return {start,end};
}

export function retailPeriodError({start,end,view,customer}){
  if(view==='customers'||customer) return '';
  const isDay=value=>/^\d{4}-\d{2}-\d{2}$/.test(value)
    && Number.isFinite(Date.parse(value)) && new Date(value).toISOString().slice(0,10)===value;
  if(!isDay(start)||!isDay(end)) return '请填写完整日期';
  if(start>end) return '开始日期不能晚于结束日期';
  if(Date.parse(end)-Date.parse(start)>=93*DAY) return '每次最多查询 93 天';
  return '';
}

export function retailReportPath({start,end,shopId,market='ALL',basis,view,page,filter,q='',sku,customer,periodCustomer}){
  const params=new URLSearchParams({shopId,view,page,pageSize:20});
  if(market!=='ALL') params.set('market',market);
  if(view!=='customers'&&!customer){params.set('start',start);params.set('end',end);params.set('basis',basis)}
  const keyword=q.trim();
  const search=keyword&&RETAIL_CUSTOMER_NAME.includes(keyword)?'':keyword;
  if(view==='orders'){
    params.set('filter',filter);
    if(periodCustomer||search) params.set('q',periodCustomer||search);
    if(sku) params.set('sku',sku);
    if(customer) params.set('customer',customer);
  }else if(view==='customers'&&search){
    params.set('q',search);
  }
  return 'retail/report?'+params;
}

export function retailTime(value){
  if(!value) return '—';
  // ERP timestamps without an offset are already in the shop's wall time.
  if(/^\d{4}-\d\d-\d\d(?:[ T]\d\d:\d\d(?::\d\d(?:\.\d+)?)?)?$/.test(value))
    return value.replace('T',' ').slice(0,19);
  const time=new Date(value);
  return Number.isNaN(time.getTime())?'—':time.toLocaleString('sv-SE',shanghai);
}

export function retailCount(value){
  return value==null||value===''||!Number.isFinite(Number(value))?'—':Number(value).toLocaleString('zh-CN',{maximumFractionDigits:6});
}

const moneyFormat = new Intl.NumberFormat('zh-CN',{minimumFractionDigits:2,maximumFractionDigits:6});
export function retailMoney(value,currency){
  if(value==null||value===''||!Number.isFinite(Number(value))) return '—';
  // Never infer RMB when the platform has not supplied a currency.
  const code=currency&&currency!=='UNKNOWN'?currency:'币种未标注';
  return moneyFormat.format(String(value))+' '+code;
}

export function orderStatus(value){
  return {
    WaitPay:'待付款', WaitConfirm:'待审核', WaitFConfirm:'待财审', Delivering:'发货中',
    WaitOuterSent:'待外仓发货', Sent:'已发货', Cancelled:'已取消', Question:'异常',
    None:'—',SentCancelled:'发货后取消',Replaced:'已替换',Split:'已拆单', Merged:'已合单', Delete:'已删除',
  }[value]||value||'—';
}

export function refundStatus(value){
  return {WAITING:'退款中', SUCCESS:'已标记退款成功', NONE:'无退款标记', UNKNOWN:'退款状态待核对'}[value]||value||'—';
}
