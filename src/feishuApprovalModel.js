import {isTaxDeclarationOrder, taxWarehouse} from './taxTransferModel.js';
import {hasLegacyApproval,isCompletedLegacyOrder,isLegacyOrder,isRejectedLegacyOrder} from './legacyHistoryModel.js';

export const approvalLabels = {
  QUEUED: '飞书审批待发起', SUBMITTING: '飞书审批提交中', PENDING: '飞书审批中',
  APPROVED: '飞书审批已通过', REJECTED: '飞书审批已驳回', CANCELED: '飞书审批已撤回',
  DELETED: '飞书审批已删除', UNKNOWN: '飞书审批待核对', FAILED: '飞书审批提交失败',
};

export const isSalesApprovalOrder = order => order?.source !== 'jushuitan-settlement' && ['销售订单', '海外提货单'].includes(order?.type);
export const isCreditSalesOrder = order => order?.source !== 'jushuitan-settlement' && order?.type === '销售订单' && !isTaxDeclarationOrder(order);
export const isSettlementApprovalOrder = order => order?.source === 'jushuitan-settlement' && order?.type === '销售订单';
export const isLegacyApprovedSettlement = (order, record) => !isLegacyOrder(order) && isSettlementApprovalOrder(order) && order.status === '已批准' && !record;
export const isApprovalOrder = order => isSalesApprovalOrder(order) || isSettlementApprovalOrder(order) || (order?.source !== 'jushuitan-settlement' && order?.type === '预收款订单');
export const approvalLocksOrder = record => ['QUEUED', 'SUBMITTING', 'PENDING', 'UNKNOWN', 'APPROVED'].includes(record?.status);
export const completedApproval = record => ['APPROVED', 'REJECTED', 'CANCELED', 'DELETED'].includes(record?.status);

const nativeModificationMessages = {
  REVIEW: '飞书修改已通过，应收暂未变更，请核对。',
  SYNCING: '飞书修改已通过，正在核对聚水潭订单，应收暂未变更。',
  APPLIED: '飞书修改已自动同步，实收不变。',
  MATCHED: '当前执行金额与飞书修改金额一致。',
};

export function approvedNativeModification(record) {
  const change = record?.nativeModification;
  return record?.status === 'APPROVED' && change?.status === 'APPROVED' &&
    Object.hasOwn(nativeModificationMessages, change.applicationStatus) ? change : null;
}

export function pendingNativeModification(record) {
  const pending = record?.nativeModificationPending;
  return record?.status === 'APPROVED' && pending?.status === 'PENDING' ? pending : null;
}

const approved = {label: '已批准', tone: 'order-approved'};
const changing = {label: '变更审批中', tone: 'order-changing'};
const review = {label: '变更待核对', tone: 'order-review'};

function activeConfirmedEdit(shipment) {
  const amendment = shipment?.amendment;
  return amendment?.submitterConfirmed === true && !['COMPLETE','ABANDONED'].includes(amendment.status);
}

// The original approval remains valid while a separate change is in progress.
export function orderListApprovalStatus(order, record, shipment) {
  if (isCompletedLegacyOrder(order) || order?.status === '已取消' || record?.cancelPending) return null;
  if (isSettlementApprovalOrder(order)) {
    return record?.status === 'APPROVED' && !pendingNativeModification(record) ? approved : null;
  }
  if (!isCreditSalesOrder(order)) return null;
  if (record ? record.status !== 'APPROVED' : order.status !== '已批准' || isLegacyOrder(order)) return null;
  if (activeConfirmedEdit(shipment))
    return {label:shipment.amendment.status === 'AWAITING_FUNDS' ? '待处理差额' : '换单待核对',
      tone:'order-review', title:'修改已确认，请在发货详情核对换单进度'};
  if (shipment?.status === 'CANCELLED' && (order.editDraftBy ||
      shipment.externalApproval?.approvalMode === 'ORDER_EDIT' && shipment.externalApproval.applicationStatus === 'STALE'))
    return {label:'原单已取消',tone:'order-review',title:'原提交人或管理员可在“修改订单”中核对并确认后重新推送'};
  if (shipment?.creditFulfillment && shipment.status === 'CANCELLED' && shipment.nativeStatus === 'Cancelled' &&
      order.status === '已批准' && moneyCents(order.paid) === 0 && !isLegacyOrder(order))
    return {label:'待确认作废', tone:'order-review', title:'聚水潭已取消，CRM 仍计入业绩和待回款，待原提交人或管理员确认是否作废'};
  if (pendingNativeModification(record)) return changing;

  const application = approvedNativeModification(record)?.applicationStatus;
  const external = shipment?.externalApproval, difference = shipment?.externalDifference;
  if (difference?.financeReview === true) return {label: '超收待财务核对', tone: 'order-review'};
  if (difference && external && (
    (difference.id && external.changeId && difference.id !== external.changeId) ||
    (difference.fingerprint && external.fingerprint && difference.fingerprint !== external.fingerprint)
  )) return review;
  if (external && external.applicationStatus !== 'STALE') {
    if (external.status==='APPROVED' && external.applicationStatus==='REVIEWED') return {label:'已审批，待跟进', tone:'order-review'};
    if (external.status==='APPROVED' && external.applicationStatus==='AUTHORIZED') return {
      label:external.approvalMode==='SHIPMENT_ACTION'?'已审批，待执行':'已审批，待确认', tone:'order-review'
    };
    if (external.applicationStatus==='APPLY_BLOCKED' || ['FAILED', 'UNKNOWN'].includes(external.status)) return review;
    if (['QUEUED', 'SUBMITTING', 'PENDING'].includes(external.status)) return changing;
    if (external.status === 'APPROVED' && external.applicationStatus === 'PENDING') return approved;
  }
  if (application === 'REVIEW' || (difference && application !== 'SYNCING')) return review;
  return approved;
}

export function nativeModificationMessage(change) {
  return change.message || nativeModificationMessages[change.applicationStatus];
}

export function approvalResultMessage(record) {
  if (pendingNativeModification(record)) return '变更审批中，仍按当前执行金额计算。';
  const change = approvedNativeModification(record);
  if (change) return nativeModificationMessage(change);
  return approvalLabels[record.status] || '审批状态已更新';
}

export function approvalSettings(config, order) {
  if (!config) return null;
  if (!isApprovalOrder(order)) return {required: false, enabled: false, canSubmit: false};
  const prefix = isSalesApprovalOrder(order) || isSettlementApprovalOrder(order) ? 'sales' : order?.type === '预收款订单' ? 'prepayment' : null;
  if (!prefix) return {required: false, enabled: false, canSubmit: false};
  const enabled = Boolean(config[prefix + 'Enabled'] ?? config.enabled);
  return {required: true, enabled,
    canSubmit: enabled && Boolean(config[prefix + 'CanSubmit'] ?? config.canSubmit),
    message: config[prefix + 'Message'] || ''};
}

export function submissionProblem(config, order, error = '') {
  if (!isApprovalOrder(order) || isCompletedLegacyOrder(order)) return '';
  const draftHint = isSettlementApprovalOrder(order) ? '' : '可先保存草稿。';
  if (error) return '无法读取飞书审批设置，请重试。' + draftHint;
  const settings = approvalSettings(config, order);
  if (!settings) return '正在读取飞书审批设置…';
  if (settings.message) return settings.message + '。' + draftHint;
  if (!settings.enabled) return '飞书审批尚未接通：请管理员配置该类型的审批模板。' + draftHint;
  if (!settings.canSubmit) return '当前账号暂不能发起飞书审批，请核对应用配置、业务权限和飞书身份绑定。' + draftHint;
  return '';
}

export function canSubmitApproval(order, record, config) {
  return Boolean(!order?.deletedAt && !isCompletedLegacyOrder(order) && isApprovalOrder(order) && ['草稿', '审批中'].includes(order.status) &&
    approvalSettings(config, order)?.canSubmit && !approvalLocksOrder(record) &&
    (!record || Boolean(record.retryVersion)));
}

export function approvalStatus(order, record, config, error = '') {
  if (order.status === '已取消') return '已取消';
  if (record?.cancelPending) return '取消待确认';
  if (record) return approvalLabels[record.status] || '飞书审批状态待核对';
  if (isRejectedLegacyOrder(order)) return '已驳回（历史）';
  if (hasLegacyApproval(order)) return '已批准（历史）';
  if (isCompletedLegacyOrder(order)) return '历史流程已完成（用户确认）';
  if (isLegacyOrder(order)) return '历史单据，待核实/补审';
  if (!isApprovalOrder(order) || order.status !== '审批中') return order.status || '待提交';
  if (error) return '审批状态加载失败';
  const settings = approvalSettings(config, order);
  if (!settings) return '审批状态加载中';
  if (!settings.enabled) return '飞书审批未接通';
  return settings.enabled ? '待发起飞书审批' : order.status;
}

// Earlier shipment responses only grant the creator permission. An explicit denial always wins.
export function canEditShipmentOrder(shipment) {
  return shipment?.canEditOrder === undefined ? shipment?.canSubmitForOrder === true : shipment.canEditOrder === true;
}

export function canCancelApprovedOrder(order, record, shipment, user) {
  return !activeConfirmedEdit(shipment) && shipment?.canSubmitForOrder === true && user?.permissions?.includes('business.read') && user.permissions.includes('business.write') &&
    isCreditSalesOrder(order) && !isLegacyOrder(order) && !order.deletedAt && order.status === '已批准' &&
    order.approvalDraft?.creditFulfillment === true && moneyCents(order.paid) === 0 &&
    record?.status === 'APPROVED' && shipment?.creditFulfillment === true &&
    shipment.status === 'CANCELLED' && shipment.nativeStatus === 'Cancelled';
}

export function canCancelOrder(order, record, shipment) {
  if (isCompletedLegacyOrder(order) || !isApprovalOrder(order) || isSettlementApprovalOrder(order) || order.deletedAt || shipment || record?.creditPush || !['草稿', '审批中'].includes(order.status) || moneyCents(order.paid ?? 0) !== 0) return false;
  return record ? record.canCancel === true : true;
}

export function canDeleteOrder(order, record, shipment) {
  if (isCompletedLegacyOrder(order) || isTaxDeclarationOrder(order) || !isSalesApprovalOrder(order) || order.deletedAt || shipment || record?.creditPush || moneyCents(order.paid ?? 0) !== 0) return false;
  return record ? record.canDelete === true : ['草稿', '已取消'].includes(order.status);
}

export const visibleBusinessOrders = orders => orders.filter(order => !order.deletedAt);
export const activeBusinessOrders = orders => orders.filter(order => !order.deletedAt && order.status !== '已取消' && !(isLegacyOrder(order)&&order.legacySource.reportingExcluded===true));

export function orderExecutionView(order, shipment) {
  const effective = shipment?.effectiveOrder;
  const total = effective?.total ?? order.total;
  const paid = shipment?.creditFulfillment === true ? order.paid ?? 0 : effective?.paid ?? order.paid ?? 0;
  const creditExecuted = shipment?.creditFulfillment === true && (['ACCEPTED', 'PARTIAL', 'SHIPPED', 'EXCEPTION'].includes(shipment.status) || Boolean(shipment.oId));
  const totalCents = moneyCents(total), paidCents = moneyCents(paid);
  return {total, paid, effective: Boolean(effective), executionItems: Array.isArray(effective?.items),
    items: Array.isArray(effective?.items) ? effective.items : Array.isArray(order.items) ? order.items : [],
    unpaid: isTaxDeclarationOrder(order) || isRejectedLegacyOrder(order) || order.status === '已取消' && (!creditExecuted || shipment?.status === 'CANCELLED') ? 0 : totalCents === null || paidCents === null ? null : Math.max(0, totalCents - paidCents) / 100};
}

export function approvalInstanceUrl(instanceCode) {
  return /^[A-Za-z0-9_-]{1,128}$/.test(instanceCode ?? '')
    ? 'https://applink.feishu.cn/client/mini_program/open?mode=appCenter&appId=cli_9cb844403dbb9108&path=' +
      encodeURIComponent('pc/pages/in-process/index?instanceId=' + instanceCode) : null;
}

export function approvalDraftValues(config, order, fields) {
  const result = {};
  if (isSalesApprovalOrder(order)) {
    const draft = order.approvalDraft ?? {};
    const hasCreditField = fields?.has?.('creditFulfillment') || fields?.get?.('creditFulfillment') != null;
    const creditValue = hasCreditField ? fields.get('creditFulfillment') : draft.creditFulfillment;
    const credit = isCreditSalesOrder(order) && (creditValue === true || creditValue === 'true');
    if (config?.salesRecipientRequired || credit)
      for (const key of ['recipientName', 'recipientPhone', 'recipientAddress'])
        result[key] = String(fields?.get(key) ?? (credit ? draft[key] : '') ?? '');
    for (const key of ['recipientProvince', 'recipientCity', 'recipientDistrict']) {
      const present = fields?.has?.(key) || fields?.get?.(key) != null;
      if (present || Object.hasOwn(draft, key)) result[key] = String(present ? fields.get(key) ?? '' : draft[key] ?? '');
    }
    const hasWarehouseField = fields?.has?.('warehouseId') || fields?.get?.('warehouseId') != null;
    if (isTaxDeclarationOrder(order)) Object.assign(result, taxWarehouse);
    else if (hasWarehouseField || Object.hasOwn(draft, 'warehouseId')) {
      result.warehouseId = String(hasWarehouseField ? fields.get('warehouseId') ?? '' : draft.warehouseId ?? '');
      result.warehouseName = result.warehouseId.trim()
        ? String(hasWarehouseField ? fields.get('warehouseName') ?? '' : draft.warehouseName ?? '') : '';
    }
    if (isCreditSalesOrder(order)) {
      Object.assign(result,logisticsDraftValues(draft,fields));
      if (hasCreditField || Object.hasOwn(draft, 'creditFulfillment')) {
        result.creditFulfillment = credit;
      }
      const hasShopField = fields?.has?.('shopId') || fields?.get?.('shopId') != null;
      if (hasShopField || Object.hasOwn(draft, 'shopId')) {
        result.shopId = String(hasShopField ? fields.get('shopId') ?? '' : draft.shopId ?? '');
        result.shopName = result.shopId.trim()
          ? String(hasShopField ? fields.get('shopName') ?? '' : draft.shopName ?? '') : '';
      }
    }
  }
  if (order.type === '预收款订单') {
    const rows = explicitPrepaymentDetails(order, fields);
    if (rows !== undefined) result.receiptDate = canonicalPrepaymentPaymentDetails(rows).receiptDate;
    else if (config?.prepaymentReceiptForm) result.receiptDate = String(fields?.get('receiptDate') ?? '');
  }
  return result;
}

// Only an explicitly edited draft supplies rows. Never upgrade a legacy frozen
// approval while reading its date or retrying its original request.
function explicitPrepaymentDetails(order, fields) {
  const hasField = fields?.has?.('prepaymentPaymentDetails') || fields?.get?.('prepaymentPaymentDetails') != null;
  if (hasField) {
    const value = fields.get('prepaymentPaymentDetails');
    if (typeof value !== 'string') throw Error('预收款明细格式无效');
    try { return JSON.parse(value); }
    catch { throw Error('预收款明细格式无效'); }
  }
  return Object.hasOwn(order, 'paymentDetails') ? order.paymentDetails ?? null : undefined;
}

// Old full addresses remain unchanged; structured regions are only added by explicit entry.
export function recipientAddressText(draft = {}) {
  const [province, city, district, address] = ['recipientProvince', 'recipientCity', 'recipientDistrict', 'recipientAddress']
    .map(key => String(draft?.[key] ?? '').trim());
  const grouping = ['市辖区', '县', '省直辖县', '省直辖县级行政区划', '自治区直辖县级行政区划', '省直辖行政单位', '自治区直辖行政单位'];
  return [province, city === province || grouping.includes(city) ? '' : city, district, address].filter(Boolean).join('');
}

export function warehouseIdentifier(value) {
  if (typeof value !== 'string' && !(typeof value === 'number' && Number.isSafeInteger(value))) return '';
  const id = String(value).trim();
  return /^[1-9][0-9]{0,18}$/.test(id) && (id.length < 19 || id <= '9223372036854775807') ? id : '';
}

export function plannedOrderWarehouse(order) {
  if (!isSalesApprovalOrder(order)) return null;
  const id = warehouseIdentifier(order.approvalDraft?.warehouseId);
  return id ? {id, name: String(order.approvalDraft?.warehouseName ?? '').trim()} : null;
}

export function plannedCreditShop(order) {
  if (!isCreditSalesOrder(order)) return null;
  const id = warehouseIdentifier(order.approvalDraft?.shopId);
  return id ? {id, name: String(order.approvalDraft?.shopName ?? '').trim()} : null;
}

// A unique exact owner-name match is a suggestion only. The form never selects it silently.
export function suggestedCreditShop(shops, owner) {
  const name = String(owner ?? '').trim();
  if (!name) return null;
  const matches = (shops ?? []).filter(shop => String(shop?.name ?? '').trim() === name && warehouseIdentifier(shop?.id));
  return matches.length === 1 ? {id: warehouseIdentifier(matches[0].id), name} : null;
}

export function jstNativeStatusLabel(status) {
  return {WaitPay: '聚水潭待付款 / 账期待处理', WaitConfirm: '聚水潭待销售审核',
    WaitFConfirm: '聚水潭待财务审核', Delivering: '聚水潭发货中', WaitOuterSent: '等待外仓发货',
    Sent: '聚水潭已发货', Cancelled: '聚水潭已取消', Question: '聚水潭订单异常'}[status] || '';
}

export function creditPushView(order, approval, shipment) {
  if (!isCreditSalesOrder(order)) return null;
  const push = approval?.creditPush;
  if (isCompletedLegacyOrder(order) && !push && !shipment) return null;
  if (!push && shipment?.creditFulfillment !== true && order.approvalDraft?.creditFulfillment !== true) return null;
  const nativeStatus = shipment?.nativeStatus || push?.nativeStatus || '';
  const actual = shipment?.creditFulfillment ? shipment.status : '';
  const accepted = ['ACCEPTED', 'PARTIAL', 'SHIPPED', 'EXCEPTION'].includes(actual)
    || ['ACCEPTED', 'PARTIAL', 'SHIPPED', 'EXCEPTION'].includes(push?.status)
    || Boolean(shipment?.oId || push?.oId);
  if ((order.deletedAt || order.status === '已取消') && !accepted && !shipment) return null;
  const statuses = {PRE_APPROVAL: ['审批预推核对中', 'info'], WAITING_APPROVAL: ['等待飞书审批通过', 'info'], QUEUED: ['待自动推送', 'info'], BLOCKED: ['自动推送需补充资料', 'warning'],
    SUBMITTING: ['正在推送聚水潭', 'info'], UNKNOWN: ['聚水潭推送结果待核对', 'warning'],
    FAILED: ['聚水潭推送失败', 'error'], ACCEPTED: ['聚水潭已接单', 'info'],
    PARTIAL: ['聚水潭部分发货', 'success'], SHIPPED: ['聚水潭已发货', 'success']};
  statuses.EXCEPTION = ['聚水潭订单异常', 'error'];
  statuses.CANCELLED = ['聚水潭订单已取消', 'warning'];
  statuses.PAUSED = ['推单已暂停，待修改', 'warning'];
  const status = ['ACCEPTED', 'PARTIAL', 'SHIPPED', 'EXCEPTION', 'CANCELLED'].includes(actual) ? actual : push?.status || actual;
  const draftOnly = !push && !shipment && order.status === '草稿';
  const [label, tone] = statuses[status] || [draftOnly ? '草稿未推送' : '飞书审批通过后推送', 'info'];
  const nativeMessage = {WaitPay: '聚水潭返回待付款状态，请核对账期挂账资料；CRM实收按实际入账记录。',
    WaitConfirm: '尚未进入待财务审核，需在聚水潭完成销售审核；账期挂账已付不代表审核通过。',
    WaitFConfirm: '聚水潭原单已客审，等待财务审核放行；后续发货进度以聚水潭回传为准。',
    Sent: '聚水潭已返回发货状态，仅表示已发货；不据此推定销售审核或财务审核履历。'}[nativeStatus];
  const issue = status !== 'PRE_APPROVAL' && accepted && !['CANCELLED'].includes(actual) && nativeStatus !== 'Cancelled'
    && (['FAILED', 'REJECTED', 'CANCELED', 'DELETED', 'UNKNOWN'].includes(approval?.status) || order.status === '已取消' || order.deletedAt);
  const shippedWhilePending = accepted && (['PARTIAL', 'SHIPPED'].includes(actual) || nativeStatus === 'Sent')
    && (['PENDING', 'QUEUED', 'SUBMITTING'].includes(approval?.status) || (!approval?.status && order.status === '审批中'));
  const approvalAttentionLabel = issue ? approval?.status === 'UNKNOWN' ? '飞书结果待核对' : '飞书审批异常'
    : shippedWhilePending ? '飞书审批并行处理中' : '';
  const actualLabel = ['PARTIAL', 'SHIPPED'].includes(actual) ? label : jstNativeStatusLabel(nativeStatus) || label;
  const paused = status === 'PAUSED' && !accepted && !nativeStatus;
  return {label: actualLabel, tone: nativeStatus === 'WaitPay' ? 'warning' : ['WaitConfirm', 'WaitFConfirm'].includes(nativeStatus) ? 'info' : tone,
    message: paused ? '飞书审批已结束，已暂停新的 ERP 推送。请从“修改并重新提交”核对原任务后开始修改。' : nativeMessage || shipment?.message || push?.message || (isCompletedLegacyOrder(order) ? '历史流程已完成（用户确认），保留已有聚水潭记录供查阅。' : draftOnly ? '保存草稿不会推送聚水潭。' : accepted && !nativeStatus
      ? '聚水潭已接单，尚未回传审核状态，请在聚水潭核对进度。' : '飞书审批通过后自动推送聚水潭，审核和发货进度以聚水潭回传为准。'),
    approvalWarning: issue ? approvalAttentionLabel + (isCompletedLegacyOrder(order) ? '，请核对聚水潭原单。' : '，请核对聚水潭原单。驳回或撤回不会自动取消聚水潭已接收的订单。如需修改并重新提交，请先核对聚水潭状态。')
      : shippedWhilePending ? '飞书审批并行处理中，聚水潭已发货或部分发货，请核对原单。' : '',
    approvalAttentionLabel,
    nativeStatus, soId: shipment?.soId || push?.soId, oId: shipment?.oId || push?.oId,
    trigger: push?.trigger, orderSubmissionId: push?.submissionId || push?.orderSubmissionId};
}

// This view only routes the user. The server revision capability authorizes edits.
export function orderReworkView(order, approval, shipment) {
  if (!isCreditSalesOrder(order) || order.approvalDraft?.creditFulfillment !== true || isCompletedLegacyOrder(order) || order.deletedAt || order.status === '已取消'
      || !['REJECTED', 'CANCELED', 'DELETED'].includes(approval?.status)) return null;
  const push = approval.creditPush;
  const erpBound = Boolean(push || shipment);
  const label = '修改并重新提交';
  const progress = creditPushView(order, approval, shipment);
  const info = {erpBound, progress: erpBound ? progress?.label : '', syncedAt: shipment?.lastSyncedAt};
  if (moneyCents(order.paid ?? 0) !== 0 || ['PARTIAL', 'SHIPPED'].includes(shipment?.status)
      || shipment?.nativeStatus === 'Sent' || shipment?.shipments?.length || shipment?.lastExternalObservation?.outbounds?.length)
    return {...info, label: '查看修改限制', stage: 'CHANGE', message: '请核对收款和出库记录，按实际情况办理订单变更、退款或退货。'};
  if (!erpBound) return {...info, label, stage: 'DIRECT', message: '飞书审批已结束，可修改订单后重新提交。'};
  const canSync = shipment?.creditFulfillment === true && Boolean(shipment.oId || shipment.upstreamAttempted || shipment.status === 'ACCEPTED');
  if (['PRE_APPROVAL','UNKNOWN','SUBMITTING'].includes(push?.status) || ['UNKNOWN','SUBMITTING'].includes(shipment?.status))
    return {...info, label: '核对聚水潭状态', canSync, stage: 'VERIFY', message: '聚水潭推送结果待核对，请勿重复推单。'};
  if (shipment?.status === 'CANCELLED' && shipment?.nativeStatus === 'Cancelled')
    return {...info, label, canSync, stage: 'REVISION', message: '系统将再次核对原单是否已取消、有无出库和收款。通过后归档原单，保留原 CRM 单号。'};
  return {...info, label, canSync, stage: 'CHECK',
    message: canSync ? '若已在聚水潭取消原单，点击“核对并开始修改”，系统将同步状态，核对通过后即可编辑。' : '请先核对原推送任务。'};
}

export function shippingWarehouseId(order, record) {
  if (record?.request) return record.request.wms_co_id ?? '';
  return plannedOrderWarehouse(order)?.id ?? '';
}

export function approvalDiscount(value) {
  const entered = String(value ?? '').trim() || '0';
  const invalid = () => Error('商品折扣须在0至999999999999.99之间，最多六位小数');
  if (entered.length > 64) throw invalid();
  const match = /^([+-]?)(\d+(?:\.\d*)?|\.\d+)(?:e([+-]?\d+))?$/i.exec(entered);
  if (!match) throw invalid();
  const [, sign, amount, exponentText = '0'] = match;
  const [whole, fraction = ''] = amount.split('.');
  const digits = (whole + fraction).replace(/^0+/, '');
  const significant = digits.replace(/0+$/, '');
  const exponent = Number(exponentText), power = exponent - fraction.length;
  if (Math.abs(exponent) > 2_147_483_647 || Math.abs(power) > 2_147_483_647) throw invalid();
  if (!significant) return entered;
  const scale = -(power + digits.length - significant.length);
  if (sign === '-' || scale > 6 || significant.length - scale > 12 ||
    BigInt(significant.padEnd(significant.length + 6 - scale, '0')) > 999_999_999_999_990_000n) throw invalid();
  return entered;
}

export function approvalDetails(config, order, fields) {
  const input = approvalDraftValues(config, order, fields);
  if (isSalesApprovalOrder(order)) {
    const result = {};
    const credit = isCreditSalesOrder(order) && input.creditFulfillment === true;
    if (input.warehouseId?.trim()) {
      const id = warehouseIdentifier(input.warehouseId);
      if (!id) throw Error('请选择有效的发货仓库');
      const name = input.warehouseName.trim();
      if (name.length > 191) throw Error('发货仓库名称最多191字');
      result.warehouseId = id;
      result.warehouseName = name;
    }
    if (credit) {
      Object.assign(result,logisticsDetails(order.approvalDraft,fields));
      if ((fields?.has?.('creditShippingReady') || fields?.get?.('creditShippingReady') != null)
          && fields.get('creditShippingReady') !== 'true')
        throw Error('聚水潭账期推送设置暂不可用，请重新加载后提交；可先保存草稿。');
      if (fields?.get?.('creditShippingChoiceValid') === 'false')
        throw Error('所选聚水潭店铺或仓库当前不可用，请重新选择后提交；可先保存草稿。');
      const shopId = warehouseIdentifier(input.shopId);
      if (!shopId) throw Error('请选择有效的聚水潭店铺，飞书审批通过后将推送原单。');
      if (!result.warehouseId) throw Error('请选择发货仓库，飞书审批通过后将推送原单。');
      const shopName = String(input.shopName ?? '').trim();
      if (shopName.length > 191 || /[\u0000-\u001f\u007f-\u009f]/.test(shopName)) throw Error('聚水潭店铺名称无效，最多191字');
      result.creditFulfillment = true;
      result.shopId = shopId;
      result.shopName = shopName;
    }
    if (config?.salesRecipientRequired || credit) {
      const limits = credit ? [50, 30, 200] : [100, 50, 500];
      for (const [index, [key, label]] of [['recipientName', '收货人'], ['recipientPhone', '收货电话'], ['recipientAddress', '收货地址']].entries()) {
        const max = limits[index];
        const value = String(input[key] ?? '').trim();
        if (!value || value.length > max) throw Error('请填写有效的' + label + '，最多' + max + '字');
        result[key] = value;
      }
      // Validate ERP limits before approval; approved recipient details are immutable.
      if (credit && !/^[0-9+() -]{7,30}$/.test(result.recipientPhone))
        throw Error('收货电话须为7至30位数字，可包含 +、括号、空格或连字符');
      if (credit) for (const [key, label] of [['recipientProvince', '省份'], ['recipientCity', '城市'], ['recipientDistrict', '区 / 县']]) {
        const value = String(input[key] ?? '').trim();
        if (!value || value.length > 50) throw Error('请填写有效的' + label + '，最多50字');
        result[key] = value;
      }
    }
    if (config?.salesDiscountRequired) result.discounts = (order.items ?? []).map((item, index) => approvalDiscount(fields?.get('approvalDiscount-' + index) ?? (credit ? item.approvalDiscount : undefined)));
    return result;
  }
  if (order.type !== '预收款订单') return {};
  const rows = explicitPrepaymentDetails(order, fields);
  if (rows !== undefined) {
    const {receiptDate, paymentDetails} = canonicalPrepaymentPaymentDetails(rows);
    return {receiptDate, paymentDetails};
  }
  if (!config?.prepaymentReceiptForm) return {};
  const receiptDate = input.receiptDate.trim();
  const parsed = /^\d{4}-\d{2}-\d{2}$/.test(receiptDate) ? new Date(receiptDate + 'T00:00:00Z') : null;
  if (!parsed || Number.isNaN(parsed.getTime()) || parsed.toISOString().slice(0, 10) !== receiptDate)
    throw Error('请选择有效的收款发生日期');
  return {receiptDate};
}

export function approvalTime(value) {
  if (value === undefined || value === null || value === '') return '';
  const numeric = typeof value === 'number' || /^\d+$/.test(String(value));
  let time = numeric ? Number(value) : Date.parse(value);
  if (numeric && time > 0 && time < 100_000_000_000) time *= 1000;
  if (!Number.isFinite(time) || time <= 0) return '';
  const date = new Date(time);
  return Number.isNaN(date.getTime()) ? '' : date.toLocaleString('sv-SE', {timeZone: 'Asia/Shanghai'});
}
import {moneyCents} from './orderMoney.js';
import {logisticsDetails,logisticsDraftValues} from './orderLogisticsModel.js';
import {canonicalPrepaymentPaymentDetails} from './prepaymentPaymentDetailsModel.js';
