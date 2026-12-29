export const isTaxDeclarationOrder = order => order?.taxDeclaration === true && order?.type === '销售订单' && order?.source !== 'jushuitan-settlement';
export const taxWarehouse = Object.freeze({warehouseId: '16181624', warehouseName: '亿觅国际贸易有限公司'});

export function taxTransferLocked(order, transfer) {
  return isTaxDeclarationOrder(order) && Boolean(transfer || order.status === '已批准');
}

export function taxTransferView(order, transfer) {
  if (!isTaxDeclarationOrder(order)) return null;
  const status = transfer?.status;
  const failed = ['FAILED', 'BLOCKED', 'UNKNOWN', 'REVIEW_REQUIRED'].includes(status);
  const labels = {QUEUED: '待同步海外', SENDING: '正在同步海外', SUBMITTING: '正在同步海外',
    PENDING: '正在同步海外', SYNCING: '正在同步海外', SYNCED: '已同步海外', DELIVERED: '已同步海外',
    COMPLETED: '已同步海外', SUCCESS: '已同步海外', FAILED: '同步失败', BLOCKED: '同步已暂停', UNKNOWN: '同步结果待核对', REVIEW_REQUIRED: '历史转交待核对'};
  const approvalLabels = {QUEUED: '海外审批待发起', SUBMITTING: '海外审批提交中', PENDING: '海外审批中',
    APPROVED: '海外审批已通过', REJECTED: '海外审批已驳回', CANCELED: '海外审批已撤回', DELETED: '海外审批已删除',
    FAILED: '海外审批提交失败', UNKNOWN: '海外审批待核对', BLOCKED: '历史海外审批已停发/待核对'};
  const waiting = order.status === '已批准' ? '待同步海外' : order.status === '已取消' ? '已取消' : '国内审批通过后同步';
  const domesticApproved = transfer?.domesticApprovalStatus === 'APPROVED';
  const targetLabel = transfer?.targetStatus === '草稿' ? '历史海外草稿待核对'
    : transfer?.targetStatus ? '海外状态：' + transfer.targetStatus : '';
  return {label: labels[status] || (transfer?.targetOrderId ? '已同步海外' : transfer ? '同步处理中' : waiting),
    tone: failed ? 'warning' : transfer?.targetOrderId ? 'green' : 'cyan',
    message: transfer?.message || '', canRetry: order.status === '已批准' && ['FAILED', 'UNKNOWN'].includes(status),
    approvalLabel: domesticApproved ? '国内已批准同步，无需海外再次订单审批' : approvalLabels[transfer?.approvalStatus] || targetLabel,
    targetOrderId: transfer?.targetOrderId || ''};
}

export function taxSubmissionProblem(config, error = '') {
  if (error) return '无法读取海外退税订单同步设置，请重试；可先保存草稿。';
  if (!config) return '正在读取海外退税订单同步设置…';
  return config.enabled ? '' : '海外退税订单同步尚未接通，请联系管理员；可先保存草稿。';
}

export function taxApprovalConfig(config) {
  return {...config, salesRecipientRequired: config?.salesRecipientRequired ?? true,
    salesDiscountRequired: config?.salesDiscountRequired ?? true};
}

// Transferred orders use domestic approval. Never carry a domestic automatic
// credit-shipping plan into either the draft or transfer.
export function taxApprovalDraft(draft = {}) {
  const result = {...draft, ...taxWarehouse, creditFulfillment: false};
  const regionKeys = ['recipientProvince', 'recipientCity', 'recipientDistrict'];
  if (regionKeys.some(key => String(result[key] ?? '').trim())) {
    const province = String(result.recipientProvince ?? '').trim();
    const grouping = ['市辖区', '县', '省直辖县', '省直辖县级行政区划', '自治区直辖县级行政区划', '省直辖行政单位', '自治区直辖行政单位'];
    const city = String(result.recipientCity ?? '').trim();
    result.recipientAddress = [province, city === province || grouping.includes(city) ? '' : city,
      result.recipientDistrict, result.recipientAddress].map(value => String(value ?? '').trim()).filter(Boolean).join('');
  }
  for (const key of ['shopId', 'shopName', 'logisticsMode', 'logisticsCode', 'logisticsCompany', ...regionKeys]) delete result[key];
  return result;
}
