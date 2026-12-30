import React, {useMemo, useRef, useState} from 'react';
import {ChangeRows, useChangeApprovalPreview} from './ChangeApprovalPreview';
import OrderSelect from './OrderSelect';
import {useWarehouseProducts, WarehouseProductStatus} from './WarehouseProducts';
import {approvalInstanceUrl, shippingWarehouseId} from './feishuApprovalModel';
import {orderTotal, unitPriceMoney as money} from './orderMoney';
import {orderNumber} from './orderNumber';
import {approvedOrderChange, approvedOrderProducts, editConfirmation} from './approvedOrderEditModel';
import './approvedOrderEdit.css';

function itemText(item, products) {
  if (!item) return '—';
  const product = products.find(p => p.id === item.product);
  const name = product?.name || item.name || item.product;
  const code = product?.jstSku || item.skuId || product?.code;
  return [name, code, item.qty + ' 件 × ' + money(item.price)].filter(Boolean).join(' · ');
}

export function OrderEditComparison({before, after, products = []}) {
  if (!before?.items || !after?.items) return null;
  const rows = Array.from({length: Math.max(before.items.length, after.items.length)}, (_, index) =>
    ['商品 ' + (index + 1), itemText(before.items[index], products), itemText(after.items[index], products)]);
  rows.push(['商品合计', money(orderTotal(before.items)), money(orderTotal(after.items))],
    ['运费', money(before.freight ?? 0), money(after.freight ?? 0)]);
  if (Number(before.freeAmount) || Number(after.freeAmount))
    rows.push(['优惠', money(before.freeAmount ?? 0), money(after.freeAmount ?? 0)]);
  rows.push(['订单总额', money(before.total), money(after.total)]);
  return <ChangeRows rows={rows}/>;
}

export default function ApprovedOrderEdit({order, requesterName, products, shipment, check, blockedReason,
  onClose, onSubmit, DialogLayer, api}) {
  const canSubmit = !blockedReason;
  const proposal = check.proposedOrder?.items?.length ? check.proposedOrder : null;
  const [items, setItems] = useState(() => (proposal || order).items.map(({product,qty,price}, key) => ({key,product,qty,price})));
  const nextKey = useRef(Math.max(order.items.length,items.length));
  const [freight, setFreight] = useState(proposal?.freight ?? order.freight ?? 0);
  const [reason, setReason] = useState(proposal ? check.reason || '' : '');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const replacement = check.mode === 'AMEND';
  const environment = check.environment || shipment?.environment;
  const warehouse = api && canSubmit ? check.warehouseId || shippingWarehouseId(order, shipment) : '';
  const eligible = useMemo(() => approvedOrderProducts(products, environment), [products, environment]);
  const catalog = useWarehouseProducts(api, warehouse, eligible, items);
  const options = useMemo(() => catalog.available.map(p => ({
    value:p.id, label:p.name, detail:p.jstSku, keywords:[p.code,p.model,p.category].join(' '),
  })), [catalog.available]);
  const available = useMemo(() => new Map(catalog.available.map(p => [p.id,p])), [catalog.available]);
  const unavailable = items.some(item => item.product && !available.has(item.product));
  const change = approvedOrderChange(order, items, freight, replacement);
  const {title, action, impact} = editConfirmation(check, change.difference);
  const problem = catalog.problem || (unavailable ? '部分商品已不可选，请移除或更换。' : change.problem);
  const preview = useChangeApprovalPreview(JSON.stringify([order.id, order.updated, order.items, order.total, order.paid,
    order.freight, order.freeAmount, requesterName, check.version, check.proposalId, action, impact, canSubmit, problem, items, freight, reason]));
  const link = approvalInstanceUrl(shipment?.externalApproval?.instanceCode);
  const dismiss = () => {if (!busy) onClose()};
  function patch(index, values) {
    setError('');
    setItems(items.map((item,i) => i === index ? {...item, ...values} : item));
  }
  async function submit(event) {
    event.preventDefault();
    if (busy || !canSubmit || problem || !reason.trim()) return;
    setError('');
    const body = {items:items.map(({product,qty,price}) => ({product,qty:Number(qty),price})),
      freight:change.freight, reason:reason.trim(), confirmed:true};
    if (!await preview.preview({title, editAction:action, order, requesterName, signerName:shipment?.signerName,
      submitterName:order.submitterName, reason:body.reason, impact,
      children:<>
        {check.soId && <p>原聚水潭单号　<strong>{check.soId}</strong></p>}
        {warehouse && <p>发货仓库　<strong>{catalog.name || '仓库 ' + warehouse}</strong></p>}
        <OrderEditComparison before={order} after={{...change, items:body.items}} products={products}/>
      </>})) return;
    setBusy(true);
    try {await onSubmit(body)}
    catch (failure) {setError(failure.message || '修改结果待核对，请刷新查看订单状态。')}
    finally {setBusy(false)}
  }
  return <DialogLayer open kind="drawer" label="修改订单" onClose={dismiss}>
    <form className="drawer approved-order-edit" aria-busy={busy} onSubmit={submit} onChange={() => setError('')}>
      <div className="modal-title"><h2>修改订单</h2>
        <button type="button" aria-label="关闭修改订单" disabled={busy} onClick={dismiss}>×</button>
      </div>
      <div className="modal-body">
        <div className="approved-edit-heading">
          <strong>{orderNumber(order)} · {order.customer}</strong><span>提交人　{order.submitterName||'暂无建单记录'}</span>
        </div>
        {!canSubmit ? <>
          <p className="system-error" role="alert">{blockedReason}</p>
          {check.reason && <p>变更原因　{check.reason}</p>}
          {link && <a href={link} target="_blank" rel="noreferrer">查看飞书审批</a>}
          <OrderEditComparison before={order} after={proposal} products={products}/>
        </> : <>
          {proposal && <p className="approved-edit-proposal" role="status">
            {check.proposalId ? (check.requestedBy || '管理员') + ' 保存了修改方案，待原提交人确认。' : '已带入上次未生效的修改，请重新核对。'}
          </p>}
          <p className="approval-lock-note">{impact}</p>
          <div className="approved-edit-heading">
            <strong>商品明细</strong>
            <span>当前总额 {money(order.total)}　已收款 {money(order.paid ?? 0)}</span>
          </div>
          <WarehouseProductStatus catalog={catalog} name={shipment ? '' : order.approvalDraft?.warehouseName} lines={items}/>
          {items.map((item,index) => {
            const original = order.items[item.key];
            const missing = item.product && !available.has(item.product);
            const existing = missing && products.find(p => p.id === item.product);
            return <fieldset key={item.key} className="approved-edit-item" disabled={busy} aria-label={'商品明细 ' + (index+1)}>
              <OrderSelect label="商品" required value={item.product} placeholder="请选择商品" searchPlaceholder="搜索名称、规格或编码"
                options={missing ? [{value:item.product, label:existing?.name || item.product}, ...options] : options}
                disabled={busy || catalog.loading || Boolean(catalog.error)}
                onChange={product => patch(index,{product,price:available.get(product)?.price ?? ''})}/>
              <label className="field"><span>数量</span>
                <input aria-label="数量" required type="number" inputMode="numeric" min="1" max="1000000000" step="1"
                  value={item.qty} onChange={event => patch(index,{qty:event.target.value})}/>
              </label>
              <label className="field"><span>单价</span>
                <input aria-label="单价" required type="number" inputMode="decimal" min="0" max="999999999999.99" step="any"
                  value={item.price} onChange={event => patch(index,{price:event.target.value})}/>
              </label>
              <div className="approved-edit-line">
                <small>{original ? '原明细　' + itemText(original,products) : '新增商品'}</small>
                <span>小计 {money(orderTotal([item]))}</span>
                <button type="button" className="link-btn" disabled={items.length === 1}
                  onClick={() => setItems(items.filter(line => line !== item))}>移除商品</button>
              </div>
            </fieldset>;
          })}
          <button type="button" className="link-btn approved-edit-add" disabled={busy || catalog.loading}
            onClick={() => setItems([...items,{key:nextKey.current++, product:'',qty:1,price:''}])}>添加商品</button>
          <div className="order-editor-amounts">
            <label className="field"><span>运费（元）</span>
              <input type="number" aria-label="运费" inputMode="decimal" min="0" step="0.01" placeholder="0.00"
                value={freight} disabled={busy || replacement} onChange={event => setFreight(event.target.value)}/>
              <small>原运费 {money(order.freight ?? 0)}{replacement && ' · 换单沿用原运费'}</small>
            </label>
            <div className="read-field">商品合计<p>{money(change.goods)}</p><small>沿用优惠 {money(change.freeAmount)}</small></div>
            <div className="read-field" aria-live="polite">修改后总额<p>{money(change.total)}</p>
              <small>{change.difference === null ? '请核对明细' : change.difference === 0 ? '总额不变' :
                (change.difference > 0 ? '增加 ' : '减少 ') + money(Math.abs(change.difference))}</small>
            </div>
          </div>
          <label className="field"><span>变更原因<em>*</em></span>
            <textarea aria-label="变更原因" required maxLength={replacement ? 160 : 200} disabled={busy}
              placeholder="说明修改订单的原因" value={reason} onChange={event => setReason(event.target.value)}/>
          </label>
          {problem && !catalog.problem && <p className="approved-edit-hint" role="status">{problem}</p>}
          {error && <p className="system-error" role="alert">{error}</p>}
        </>}
      </div>
      <div className="modal-footer">
        <button type="button" className="secondary" disabled={busy} onClick={dismiss}>{canSubmit ? '取消' : '关闭'}</button>
        {canSubmit && <button type="submit" className="primary" disabled={busy || Boolean(problem) || !reason.trim()}>
          {busy ? '正在提交…' : '核对修改内容'}
        </button>}
      </div>
      {preview.dialog}
    </form>
  </DialogLayer>;
}
