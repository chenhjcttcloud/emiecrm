import {moneyCents, orderTotal, unitPriceMoney} from './orderMoney.js';

// A shipment can be replaced between opening the drawer and loading the confirmation terms.
export function editContextProblem({orderEtag,referencesEtag,shipment}, check) {
  if (check.error || check.blockedReason) return check.error || check.blockedReason;
  if (check.canSubmit !== true || typeof check.canConfirm !== 'boolean' || !check.version ||
      !check.baseOrderEtag || !Array.isArray(check.currentOrder?.items) || !check.currentOrder.items.length)
    return '无法确认修改权限和订单版本，请关闭后重新打开。';
  const mode = !shipment ? 'UNSENT' : shipment.creditFulfillment ? 'CREDIT' : 'AMEND';
  if (referencesEtag && check.referencesEtag && referencesEtag !== check.referencesEtag)
    return '商品或客户资料已更新，请刷新后重新打开。';
  if (orderEtag !== check.baseOrderEtag || mode !== check.mode || (shipment &&
      (!check.soId || shipment.soId !== check.soId || !check.warehouseId ||
      String(shipment.request?.wms_co_id) !== String(check.warehouseId) ||
      (shipment.status === 'CANCELLED') !== check.cancelled)))
    return '订单、聚水潭单号或发货仓库已变化，请刷新后重新打开。';
  return '';
}

// The editor and its final confirmation must describe the same side effects.
export function editConfirmation({canConfirm, mode, cancelled, willPush}, difference) {
  if (!canConfirm) return {
    title:'确认保存修改方案', action:'保存并交原提交人确认',
    impact:'仅保存修改方案。原提交人需在订单列表中核对并确认，当前订单和聚水潭暂不变更。',
  };
  const title = '确认修改订单';
  if (mode === 'UNSENT') return {
    title, action:willPush ? '确认修改并推送' : '确认修改',
    impact:'确认后直接更新订单明细和应收，保留原审批和实收记录。' +
      (willPush ? '新明细将加入聚水潭推送队列。' : '此单暂不推送聚水潭。'),
  };
  const funds = mode === 'AMEND' && difference;
  const original = cancelled ? '聚水潭原单已取消。' : '确认后先取消聚水潭原单。';
  const next = funds ? '核实未出库后，请在发货详情登记' + (difference > 0 ? '补收 ' : '退款 ') + unitPriceMoney(Math.abs(difference)) +
    ' 后再推送新单。' : '核实未出库后，按修改后的明细推送新单。';
  return {title, action:funds ? '确认换单，待处理差额' : '确认修改并推送',
    impact:original + next + '保留 CRM 订单号、原审批和实收记录。'};
}

// An inactive duplicate still makes the SKU ambiguous when the server verifies the approved lines.
export function approvedOrderProducts(products, environment) {
  const rows = products.filter(p => p.source === 'jushuitan' && (!environment || p.jstEnvironment === environment)
    && typeof p.jstSku === 'string');
  const counts = new Map();
  for (const product of rows) {
    const sku = product.jstSku.trim();
    counts.set(sku, (counts.get(sku) || 0) + 1);
  }
  return rows.filter(p => p.enabled === true && !p.historicalOnly && p.jstSku && p.jstSku.length <= 40
    && p.jstSku === p.jstSku.trim() && counts.get(p.jstSku) === 1);
}

// Compare the price itself, even when a six-decimal change leaves the rounded total unchanged.
function priceKey(value) {
  const [whole, fraction = ''] = String(value).split('.');
  return whole.replace(/^0+(?=\d)/, '') + '.' + fraction.padEnd(6, '0');
}

export function approvedOrderChange(order, items, freight, replacement = false) {
  const goods = orderTotal(items);
  const charge = moneyCents(freight === '' ? 0 : freight);
  const discount = moneyCents(order.freeAmount ?? 0);
  const current = moneyCents(order.total);
  const paid = moneyCents(order.paid ?? 0);
  const cents = goods === null || charge === null || discount === null
    ? null : moneyCents(goods) + charge - discount;
  const total = cents === null || cents < 0 || cents > 99999999999999 ? null : cents / 100;
  const difference = current === null || total === null ? null : (cents - current) / 100;
  const changed = charge !== moneyCents(order.freight ?? 0) || items.length !== order.items.length ||
    items.some(({product,qty,price}, index) => {
      const before = order.items[index];
      return product !== before.product || Number(qty) !== Number(before.qty) || priceKey(price) !== priceKey(before.price);
    });
  let problem = '';
  if (!items.length || items.some(item => !item.product)) problem = '请为每一行选择商品。';
  else if (items.some(({qty}) => !Number.isInteger(Number(qty)) || Number(qty) <= 0 || Number(qty) > 1e9))
    problem = '数量须为正整数，最多 10 亿。';
  else if (goods === null) problem = '请检查商品金额。单价须为非负数，最多六位小数。';
  else if (charge === null) problem = '运费须为非负金额，最多两位小数。';
  else if (current === null || discount === null || paid === null) problem = '原单金额异常，请先核对订单。';
  else if (replacement && charge !== moneyCents(order.freight ?? 0)) problem = '全款换单须沿用原运费。';
  else if (total === null || total <= 0) problem = '扣除优惠后的订单总额须大于零，且不能超过 999999999999.99 元。';
  else if (!replacement && cents < paid) problem = '变更后订单总额低于已收款，请先核对退款。';
  else if (!changed) problem = '请先修改商品、数量、单价' + (replacement ? '' : '或运费') + '。';
  return {goods, freight: charge === null ? null : charge / 100, freeAmount: order.freeAmount ?? 0,
    total, difference, changed, problem};
}
