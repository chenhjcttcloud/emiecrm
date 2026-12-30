const stages = {
  REQUESTED:'已发起申请', RETRY:'重试申请', EXECUTING:'执行中', CONFIRMED:'已生效', REJECTED:'执行被拒',
  UNKNOWN:'执行结果待核对', FAILED:'发起失败', STALE:'申请已失效', ABANDONED:'已放弃换单'
};
const decisions = {
  APPROVED:'审批通过', REJECTED:'审批驳回', CANCELED:'审批撤回', DELETED:'审批已删除',
  PENDING:'审批中', QUEUED:'等待提交', FAILED:'发起失败', STALE:'申请已失效'
};
const outcomes = {
  APPLIED:'已生效', AUTHORIZED:'待执行', APPLY_BLOCKED:'待核对，未生效', STALE:'已失效',
  PENDING:'待生效', REVIEWED:'待仓库及财务跟进，未改订单'
};
const actions = {ADDRESS:'修改收货信息', REMARK:'修改发货备注', AMEND:'换单', CANCEL:'取消发货', ORDER_EDIT:'修改订单'};
const fields = {
  note:'备注', remark:'发货备注', status:'审批状态', items:'商品明细', freight:'运费',
  freightMode:'运费处理方式', total:'总金额', pay_amount:'应付金额', free_amount:'优惠金额', freeAmount:'优惠金额',
  paid:'已收金额', customer:'客户', customerId:'客户编号', owner:'签单人', method:'收款方式',
  type:'类型', files:'附件', attachments:'附件', date:'日期', wms_co_id:'发货仓库', warehouseId:'发货仓库',
  receiver_name:'收件人', receiver_mobile:'收件手机', receiver_phone:'收件电话', receiver_state:'省份',
  receiver_city:'城市', receiver_district:'区县', receiver_address:'收件地址', recipient:'收货信息'
};
const lookup = (map,key) => Object.hasOwn(map,key) ? map[key] : '';
export const auditField = field => lookup(fields,field) || field;

export function auditStatus(detail) {
  if (detail.confirmedAs === 'ADMIN_DRAFT' && detail.stage === 'REQUESTED') return '已代拟，待原提交人或管理员确认';
  if (detail.actionKind === 'ORDER_EDIT' && detail.stage === 'EXECUTING') {
    if (detail.confirmedAs === 'ADMIN') return '管理员已确认，换单处理中';
    if (detail.confirmedAs === 'ORDER_CREATOR') return '原提交人已确认，换单处理中';
  }
  if (detail.stage === 'APPLICATION') return lookup(outcomes,detail.applicationStatus);
  if (detail.type === 'JST_SHIPMENT_CHANGE') {
    if (detail.crmResult === 'REVIEW') return '聚水潭已取消 · CRM 待确认作废';
    if (detail.crmResult === 'CANCELLED') return '聚水潭和 CRM 均已取消';
    if (detail.stage === 'FAILED') return '执行失败';
    if (detail.stage === 'CONFIRMED' && detail.actionKind === 'CANCEL') return '聚水潭发货单已取消';
    if (detail.operationStatus === 'SUBMITTING') return '正在提交新发货单';
  }
  if (detail.type === 'ORDER_CANCELED' && detail.stage === 'CONFIRMED') return 'CRM 订单已取消';
  if (detail.stage === 'UNKNOWN' && detail.type?.endsWith?.('_APPROVAL')) return '审批提交结果待核对';
  if (detail.stage && detail.stage !== 'DECISION') return lookup(stages,detail.stage);
  if (!detail.stage && !detail.type?.endsWith?.('_APPROVAL')) return '';
  const decision = lookup(decisions,detail.status);
  if (detail.status !== 'APPROVED') return decision;
  // An approval alone says nothing about whether the CRM or ERP change took effect.
  return [decision,lookup(outcomes,detail.applicationStatus)].filter(Boolean).join(' · ');
}

function person(name,account) {
  return name && account && name !== account ? name+'（'+account+'）' : name || account;
}

export function auditSummary(d) {
  const identity = d.confirmedAs === 'ADMIN_DRAFT' ? '管理员代拟' : d.confirmedAs === 'ADMIN' ? '管理员' : d.confirmedAs === 'ORDER_CREATOR' ? '原提交人' : '';
  const role = [...new Set([identity,d.requestRole || d.role].filter(Boolean))].join(' · ');
  const requester = person(d.requesterDisplayName,d.requestedBy);
  return [
    ['订单号',d.orderNumber || d.orderId],
    ['原提交人',person(d.submitterName,d.submitterAccount)],
    ['本次申请人',requester],
    [requester?'申请身份':'操作角色',role],
    ['执行人',d.operator],
    ['签单人',d.signerName],
    ['操作',d.actionLabel || lookup(actions,d.actionKind)],
    ['原因',d.reason]
  ].filter(([,value]) => typeof value === 'string' && value.trim());
}

export function matchesAudit(entry,query) {
  const term = query.trim().toLowerCase();
  if (!term) return true;
  const d = entry.details || {};
  const values = [entry.id, entry.action, entry.user, entry.time, d.id, d.orderId, d.orderNumber, d.instanceCode, d.operator, d.confirmedAs,
    d.approvalMode, d.actionKind, d.stage, d.status, d.applicationStatus, auditStatus(d),
    ...auditSummary(d).map(([,value])=>value)];
  if (Array.isArray(d.changes)) for (const change of d.changes) values.push(auditField(change?.field));
  return values.some(value => typeof value === 'string' && value.toLowerCase().includes(term));
}

export function auditValue(field,value,productNames) {
  if (value == null || value === '') return '未填写';
  if (Array.isArray(value) && value.length) {
    if (field === 'items') return value.map(line=>{
      const product = productNames?.[line?.product];
      const name = typeof product === 'string' ? product : product?.name;
      const label = name || line?.name || line?.product || line?.sku_id;
      if (!label || line?.qty == null || line?.price == null) return JSON.stringify(line);
      const spec = [product?.model,product?.jstSku || line.sku_id].filter(item=>item && item!==label).join(' · ');
      return label + (spec ? '（'+spec+'）' : '') + '　' + line.qty + ' × ¥' + line.price;
    }).join('\n');
    if (field === 'attachments' && value.every(file=>file?.name)) return value
      .map(file=>file.reference ? file.name+'（'+file.reference+'）' : file.name).join('\n');
  }
  return typeof value === 'object' ? JSON.stringify(value,null,2) : String(value);
}
