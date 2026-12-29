import {csvCell} from './csv.js';
import {sumDashboardMoney} from './dashboardModel.js';
import {orderCreatedTime} from './orderListModel.js';
import {orderNumber} from './orderNumber.js';
import {isLegacyOrder} from './legacyHistoryModel.js';

export const prepaymentFileUrl = url =>
  typeof url === 'string' && /^\/api\/legacy\/history\/prepayments\/files\/\d+\/[1-9]\d*$/.test(url);

// Imported business totals can be the original goods total. They are not evidence of a receipt.
export const missingLegacyPaymentLines = order => isLegacyOrder(order) && !order.paymentDetails?.length;

// This projection is for the advance list only. Never add an archive row to
// the business snapshot, even when an old number matches a current order.
export function prepaymentList(orders, archives) {
  const rows = orders.filter(order => order.type === '预收款订单' && !order.deletedAt);
  const numbers = new Set(), native = new Map();
  for (const [index, row] of rows.entries()) {
    if (row.id && isLegacyOrder(row)) native.set(row.id, index);
    numbers.add(row.id);
    numbers.add(orderNumber(row));
    for (const old of row.previousOrderNumbers || []) numbers.add(old);
  }
  for (const row of archives) {
    if (row.archiveOnly !== true || row.type !== '预收款订单' || Object.hasOwn(row, 'businessOrder')) continue;
    // A linked record is never a standalone archive, even while /state is loading.
    if (Object.hasOwn(row, 'nativeOrderId')) {
      const index = native.get(row.nativeOrderId), order = rows[index];
      if (!order || orderNumber(order) !== row.orderNumber || !row.sourceNumber ||
          !Array.isArray(order.previousOrderNumbers) || !order.previousOrderNumbers.includes(row.sourceNumber)) continue;
      rows[index] = {...row, businessOrder: order};
      native.delete(row.nativeOrderId);
      continue;
    }
    if (numbers.has(row.orderNumber) || numbers.has(row.sourceNumber)) continue;
    numbers.add(row.orderNumber);
    if (row.sourceNumber) numbers.add(row.sourceNumber);
    rows.push(row);
  }
  const times = new Map(rows.map(row => [row, orderCreatedTime(row.created)]));
  return rows.sort((a, b) => times.get(b).localeCompare(times.get(a)));
}

export function prepaymentSummary(rows) {
  const active = rows.map(row => row.archiveOnly ? row.businessOrder : row).filter(Boolean);
  const onlyArchives = rows.length > 0 && active.length === 0;
  return {
    count: rows.length,
    archived: rows.filter(row => row.archiveOnly).length,
    total: onlyArchives ? null : sumDashboardMoney(active.filter(row => row.status !== '已取消').map(row => row.total)),
    paid: onlyArchives ? null : sumDashboardMoney(active.map(row => row.paid ?? 0))
  };
}

export function prepaymentCsv(rows) {
  const header = ['id','owner','type','status','customer','total','paid','note',
    'source','collectionStatus','created','sourceNumber','updated','method','orderTotal',
    'collectedTotal','businessOrderTotal','attachments','items','paymentDetails'];
  const data = rows.map(row => [orderNumber(row), row.owner, row.type, row.status, row.customer,
    row.total, row.archiveOnly ? '' : row.paid, row.note,
    row.archiveOnly ? '历史归档（只读）' : '业务单据', row.collectionStatus, row.created,
    row.sourceNumber, row.updated, row.method, row.orderTotal, row.collectedTotal, row.businessOrder?.total,
    row.attachments?.map(file => file.name).join('\n'),
    row.archiveOnly && row.items?.length ? JSON.stringify(row.items) : '',
    row.archiveOnly && row.paymentDetails?.length ? JSON.stringify(row.paymentDetails) : '']);
  return '\uFEFF' + [header, ...data].map(line => line.map(csvCell).join(',')).join('\r\n');
}
