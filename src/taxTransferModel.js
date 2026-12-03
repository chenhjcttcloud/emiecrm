export const isTaxDeclarationOrder = order => order?.taxDeclaration === true && order?.type === '销售订单' && order?.source !== 'jushuitan-settlement';

export function taxTransferLocked(order, transfer) {
  return isTaxDeclarationOrder(order) && Boolean(transfer || ['审批中', '已批准', '已取消'].includes(order.status));
}

export function taxTransferView(order, transfer) {
  if (!isTaxDeclarationOrder(order)) return null;
  const status = transfer?.status;
  const failed = ['FAILED', 'BLOCKED', 'UNKNOWN'].includes(status);
  const labels = {QUEUED: '待同步海外', SENDING: '正在同步海外', SUBMITTING: '正在同步海外',
    PENDING: '正在同步海外', SYNCING: '正在同步海外', SYNCED: '已同步海外', DELIVERED: '已同步海外',
    COMPLETED: '已同步海外', SUCCESS: '已同步海外', FAILED: '同步失败', BLOCKED: '同步待处理', UNKNOWN: '同步结果待核对'};
  const approvalLabels = {QUEUED: '海外审批待发起', SUBMITTING: '海外审批提交中', PENDING: '海外审批中',
    APPROVED: '海外审批已通过', REJECTED: '海外审批已驳回', CANCELED: '海外审批已撤回', DELETED: '海外审批已删除',
    FAILED: '海外审批提交失败', UNKNOWN: '海外审批待核对'};
  return {label: labels[status] || (transfer?.targetOrderId ? '已同步海外' : transfer ? '同步处理中' : order.status === '草稿' || !order.status ? '海外退税订单草稿' : '同步状态待确认'),
    tone: failed ? 'warning' : transfer?.targetOrderId ? 'green' : 'cyan',
    message: transfer?.message || '', canRetry: failed,
    approvalLabel: approvalLabels[transfer?.approvalStatus] || transfer?.targetStatus || '',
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

// The overseas order is approved first and shipped there later. Never carry a
// domestic automatic credit-shipping plan into either the draft or transfer.
export function taxApprovalDraft(draft = {}) {
  const result = {...draft, creditFulfillment: false};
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
