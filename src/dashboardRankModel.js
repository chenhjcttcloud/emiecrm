import {dashboardMoney as money,sumDashboardMoney as sum,targetProgress} from './dashboardModel.js';

function add(groups,key,name,row){
 if(!groups.has(key))groups.set(key,{key,name,rows:[]});
 groups.get(key).rows.push(row);
}

export function dashboardRanks(data){
 const people=new Map(),customers=new Map(),products=new Map();
 const targets=data.rankingTargets?new Map(Object.entries(data.rankingTargets)):
  new Map((data.departmentTarget?.rows||[]).map(row=>[row.owner,row.amount]));
 for(const order of data.orders||[]){
  add(people,order.owner,order.owner||'未指定签单人',order);
  add(customers,order.customerId?'id:'+order.customerId:'name:'+order.customer,order.customer||'未知客户',order);
  for(const item of order.items||[]){
   if(item.amount==null)continue;
   const name=item.product||item.sku||'未命名产品';
   add(products,name,name,{...item,order,total:item.amount});
  }
 }
 if(data.targetApplicable&&!data.excludedOrders){
  for(const [name,target] of targets)if(target!=null&&!people.has(name))people.set(name,{key:name,name,rows:[]});
 }
 return [people,customers,products].map((groups,index)=>Array.from(groups.values(),group=>({
  ...group,total:sum(group.rows.map(row=>row.total)),target:index===0?targets.get(group.key):null
 })).sort((a,b)=>Number(b.total)-Number(a.total)||a.name.localeCompare(b.name,'zh-CN')));
}

export function rankDetails(index,group,month){
 const {rows,name,total,target}=group;
 if(index===0){
  const freight=sum(rows.map(row=>row.freight||0));
  const goods=sum([total,'-'+freight]);
  const progress=targetProgress(goods,target);
  const remaining=target==null?null:sum([target,'-'+goods]);
  return {headers:['月份','销售人员','本月目标','订单金额','商品业绩（扣运费）','累计已回款','待完成','目标进度'],
   rows:[[month,name,money(target),money(total),money(goods),money(sum(rows.map(row=>row.paid))),money(Number(remaining)<0?0:remaining),
    progress.percent==null?'—':Number(progress.percent.toFixed(1))+'%']]};
 }
 if(index===1)return {headers:['订单编号','客户名称','签单人','归属日期','订单类型','产品明细','回款状态','订单金额','累计已回款','待回款','备注'],
  rows:rows.map(row=>[row.orderNumber||row.id,row.customer,row.owner,row.date,'销售订单',row.items?.map(item=>item.product+' × '+item.qty).join('、'),
   row.settled?'已回款':Number(row.paid)>0?'部分回款':'未回款',money(row.total),money(row.paid),money(row.outstanding),row.note])};
 return {headers:['产品名称','产品代码','商品编码','条形码','上市日期','规格型号','客户名称','签单人','订单编号','归属日期','数量','销售价','销售额'],
  rows:rows.map(({order,...item})=>[name,item.code,item.sku,item.barcode,item.listedOn,item.model,order.customer,order.owner,order.orderNumber||order.id,order.date,item.qty,
   String(item.price).split('.')[1]?.length>2?'¥ '+item.price:money(item.price),money(item.amount)])};
}
