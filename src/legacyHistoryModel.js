import {moneyCents} from './orderMoney.js';

export const isLegacyOrder=order=>order?.legacySource?.system==='legacy-feishu-crm';
export const isCompletedLegacyOrder=order=>isLegacyOrder(order)&&order.legacySource.workflowCompleted===true;
// An explicit source verdict distinguishes restored approvals from the
// earlier manually confirmed orders, including in paged list projections.
export const hasLegacyApproval=order=>isLegacyOrder(order)&&order.status==='已批准'&&
 order.legacySource.originalAppApprovalStatus==='已批准'&&typeof order.legacySource.workflowCompleted==='boolean';
export const isRejectedLegacyOrder=order=>isCompletedLegacyOrder(order)&&order.status==='已驳回';

// Only apply the archived collection status to the original figures. Subsequent
// receipts and ERP adjustments must use the current execution amounts.
export function legacyCollectionView(order,total=order.total,paid=order.paid){
 if(!hasLegacyApproval(order))return null;
 const {originalCollectionStatus:status,paidBaseline}=order.legacySource;
 if(!['已回款','待回款','待批准'].includes(status))return null;
 const amount=moneyCents(total),received=moneyCents(paid);
 if(amount!==moneyCents(order.total)||received!==moneyCents(paidBaseline)||received!==moneyCents(order.paid))return null;
 const difference=amount===null||received===null?null:(amount-received)/100;
 const conflict=difference===null||(status==='已回款'?difference!==0:difference<=0);
 return {status,conflict,difference};
}

export function legacyWorkflowLabel(order){
 if(isRejectedLegacyOrder(order))return '历史已驳回';
 const source=legacyCollectionView(order);
 if(source?.conflict)return '历史回款待核';
 if(hasLegacyApproval(order)&&!source)return '历史单据';
 return isCompletedLegacyOrder(order)?'历史已结清':'历史单据';
}

export function legacyOrderView(order){
 if(!isLegacyOrder(order))return null;
 const source=order.legacySource;
 const amount=source.paidBaseline;
 const baseline=amount!==null&&amount!==undefined&&amount!==''&&Number.isFinite(Number(amount))
  ?new Intl.NumberFormat('zh-CN',{style:'currency',currency:'CNY',minimumFractionDigits:2,maximumFractionDigits:10}).format(Number(amount)):'待核实';
 return {baseline,cutoffDate:/^\d{4}-\d{2}-\d{2}$/.test(source.cutoffDate??'')?source.cutoffDate:'',
  issueCount:Array.isArray(source.issues)?source.issues.length:0,reportingExcluded:source.reportingExcluded===true};
}

export function legacyHistoryQuery({tableId,page=1,pageSize=20,q=''}){
 const size=Number.isInteger(Number(pageSize))?Math.min(100,Math.max(1,Number(pageSize))):20;
 const current=Number.isInteger(Number(page))?Math.max(1,Number(page)):1;
 return new URLSearchParams({tableId:String(tableId??''),page:String(current),pageSize:String(size),q:String(q??'').trim()}).toString();
}

// Exports may contain display column names, while API metadata uses field objects.
export function legacyHistoryColumns(columns,metadata=[]){
 if(!Array.isArray(columns)||!columns.length)columns=Array.isArray(metadata)?metadata:[];
 const known=Array.isArray(metadata)?metadata.filter(column=>column&&typeof column==='object'):[];
 return columns.flatMap(column=>{
  if(typeof column==='string'){
   const field=known.find(field=>field.name===column||field.id===column);
   return [{id:field?.id??column,name:field?.name??column,...(field?.type!==undefined?{type:field.type}:{})}];
  }
  if(!column||typeof column!=='object')return [];
  const name=typeof column.name==='string'?column.name:typeof column.id==='string'?column.id:'';
  return name?[{id:column.id??name,name,...(column.type!==undefined?{type:column.type}:{})}]:[];
 });
}

// Show source business values, never arbitrary source object JSON or person IDs.
export function legacyCellText(value,column={}){
 if(typeof column==='string')column={name:column};
 if(value===null||value===undefined||value==='')return '—';
 if(/token|secret|password|access.?key|口令|密码|密钥/i.test(column.name??''))return '已隐藏';
 const type=String(column.type??'').toLowerCase();
 const person=['11','1003','1004','person','created_by','modified_by'].includes(type)||(!type&&/^(创建人|创建者|修改人|更新人|最后修改人|负责人|签单人)$/.test(column.name??''));
 if(person&&typeof value==='string'){
  if(/^[\[{]/.test(value.trim())){try{return legacyCellText(JSON.parse(value),column)}catch{return '人员信息已保存'}}
  return /^(?:ou_|on_|user_|union_|open_id)|^\d{10,}$/.test(value)?'人员信息已保存':value;
 }
 if(person&&typeof value==='object'){
  const users=Array.isArray(value)?value:Array.isArray(value.users)?value.users:[];
  const names=users.map(user=>typeof user==='string'?null:user?.name||user?.displayName).filter(name=>typeof name==='string'&&name);
  return names.length?names.join('、'):'人员信息已保存';
 }
 if(['17','attachment'].includes(type))return Array.isArray(value)?`${value.length} 个附件`:'附件信息已保存';
 if(typeof value==='boolean')return value?'是':'否';
 if(typeof value==='number'||typeof value==='string')return String(value);
 if(Array.isArray(value)){
  const texts=value.map(item=>typeof item==='string'||typeof item==='number'?String(item):typeof item?.text==='string'?item.text:'').filter(Boolean);
  return texts.length?texts.join('、'):'来源内容已保存';
 }
 if(typeof value.text==='string')return value.text;
 return '来源内容已保存';
}

export const legacyMappingProducts=products=>(products??[]).filter(product=>product.source==='jushuitan'&&product.enabled===true&&!product.historicalOnly&&String(product.jstSku??'').trim());
export const legacyOwnerAccounts=users=>(users??[]).filter(user=>user.status==='启用'&&typeof user.name==='string'&&user.name&&Boolean(String(user.openId??'').trim()||String(user.feishuUserId??'').trim()));

export function legacyReviewBody({revision,customerId,ownerAccount,mappings={},evidence='',independentOrderConfirmed=false,noPreviousShipmentConfirmed=false,noExistingErpOrderConfirmed=false},{customers=[],products=[],users=[],itemCount=0,originalCustomerId=''}={}){
 if(!Number.isInteger(revision)||revision<0)throw Error('业务版本尚未读取，请刷新后核对');
 const note=String(evidence).trim();
 if(note.length>2000)throw Error('核实依据最多2000字');
 if(ownerAccount&&!legacyOwnerAccounts(users).some(user=>user.name===ownerAccount))throw Error('请选择已启用且绑定飞书的续办负责人');
 const allowed=new Set(legacyMappingProducts(products).map(product=>product.id));
 const items=Object.entries(mappings).filter(([,id])=>id).map(([position,productId])=>{
  const index=Number(position);if(!Number.isInteger(index)||index<0||index>=itemCount||!allowed.has(productId))throw Error('请选择有效的已启用聚水潭商品');
  return {index,productId};
 });
 const ownerOnly=ownerAccount&&(!customerId||customerId===originalCustomerId)&&!items.length&&independentOrderConfirmed!==true&&noPreviousShipmentConfirmed!==true&&noExistingErpOrderConfirmed!==true;
 if(ownerOnly){if(note&&note.length<10)throw Error('请填写至少10字的核实依据');return {revision,ownerAccount,...(note?{evidence:note}:{})};}
 if(customerId&&!customers.some(customer=>customer.id===customerId))throw Error('请选择现有客户');
 if(note.length<10)throw Error('请填写至少10字的核实依据');
 return {revision,...(customerId?{customerId}:{}),...(ownerAccount?{ownerAccount}:{}),items,evidence:note,
  independentOrderConfirmed:independentOrderConfirmed===true,noPreviousShipmentConfirmed:noPreviousShipmentConfirmed===true,noExistingErpOrderConfirmed:noExistingErpOrderConfirmed===true};
}

export function legacyRecordValue(row,column){
 if(typeof column==='string')column={name:column,id:column};
 const values=row?.values;
 if(!values||typeof values!=='object'||Array.isArray(values))return null;
 return Object.hasOwn(values,column.name)?values[column.name]:values[column.id]??null;
}
