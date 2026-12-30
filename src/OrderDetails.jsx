import React, {useState,useEffect,useRef} from 'react';
import {OrderNotesApproval,useNotesApproval} from './OrderNotesApproval';
import BusinessImage from './BusinessImage';
import OrderChangeLog from './OrderChangeLog';
import CreditOrderPush from './CreditOrderPush';
import {SettlementProducts} from './ReceiptProductDetails';
import {ReceiptVoucherGallery} from './ReceiptVoucherUpload';
import {PrepaymentPaymentSummary} from './PrepaymentPaymentDetails';
import OrderLogistics from './OrderLogistics';
import {plannedLogistics} from './orderLogisticsModel';
import {ApprovalFlow, ApprovalStatus} from './FeishuOrderApproval';
import {shipmentLabel} from './JushuitanOrders';
import {orderTotal,unitPriceMoney} from './orderMoney';
import {orderNumber} from './orderNumber';
import {approvalInstanceUrl,approvalResultMessage,approvalTime,approvedNativeModification,nativeModificationMessage,pendingNativeModification,canSubmitApproval,creditPushView,isLegacyApprovedSettlement,isSettlementApprovalOrder,orderExecutionView,plannedCreditShop,plannedOrderWarehouse,recipientAddressText,submissionProblem} from './feishuApprovalModel';
import './orderWarehousePicker.css';
import './OrderDetails.css';
import {isTaxDeclarationOrder,taxWarehouse} from './taxTransferModel';
import {TaxTransferStatus,TaxTransferSummary} from './TaxTransfers';
import LegacyOrderSource,{LegacyOrderTag} from './LegacyOrderSource';
import LegacyOrderReview from './LegacyOrderReview';
import {isCompletedLegacyOrder,isLegacyOrder,isRejectedLegacyOrder,legacyCollectionView} from './legacyHistoryModel';
import JushuitanExternalDifference from './JushuitanExternalDifference';
import {executionCostBreakdown,executionRecipient} from './externalApprovalModel';

const money = value => value === null || value === undefined || value === '' || !Number.isFinite(Number(value))
  ? '—' : new Intl.NumberFormat('zh-CN', {style: 'currency', currency: 'CNY'}).format(Number(value));
const display = value => value === undefined || value === null || value === '' ? '—' : value;
const modificationLabels = {
  REVIEW: '待核对', SYNCING: '正在核对聚水潭', APPLIED: '已自动同步', MATCHED: '执行金额一致',
};

export function OrderListAmount({order, shipment}) {
  const current = shipment?.effectiveOrder?.total;
  return current == null ? <>¥ {order.total}</> : money(current);
}

function PendingModificationDetails({record, Badge}) {
  const pending = pendingNativeModification(record);
  if (!pending) return null;
  const url = approvalInstanceUrl(pending.instanceCode);
  return <section className="feishu-flow order-modification" aria-label="待审批的飞书修改">
    <div className="order-detail-section-heading">
      <h3>飞书修改审批</h3>
      <Badge tone="order-changing">变更审批中</Badge>
    </div>
    <dl className="order-detail-fields">
      <div><dt>审批编号</dt><dd>{display(pending.serialNumber)}</dd></div>
      <div><dt>提交时间</dt><dd>{display(approvalTime(pending.submittedAt))}</dd></div>
    </dl>
    <p role="status">{approvalResultMessage(record)}</p>
    {url && <a href={url} target="_blank" rel="noreferrer">查看进行中的审批</a>}
  </section>;
}

function NativeModificationDetails({record, Badge}) {
  const change = approvedNativeModification(record);
  if (!change) return null;
  const status = change.applicationStatus;
  const tone = status === 'REVIEW' ? 'warning' : status === 'APPLIED' ? 'green' : 'cyan';
  const url = approvalInstanceUrl(change.instanceCode);
  return <section className="feishu-flow order-modification" aria-label="飞书修改审批"
    data-native-review={status === 'REVIEW' ? '' : undefined} tabIndex={status === 'REVIEW' ? -1 : undefined}>
    <div className="order-detail-section-heading">
      <h3>{pendingNativeModification(record) ? '上次已通过的修改' : '飞书修改审批'}</h3>
      <Badge tone={tone}>已通过 · {modificationLabels[status]}</Badge>
    </div>
    <dl className="order-detail-fields">
      <div><dt>修改后金额</dt><dd>{money(change.total)}</dd></div>
      <div><dt>审批编号</dt><dd>{display(change.serialNumber)}</dd></div>
      <div><dt>通过时间</dt><dd>{display(approvalTime(change.approvedAt))}</dd></div>
    </dl>
    <p role="status">{nativeModificationMessage(change)}</p>
    {url && <a href={url} target="_blank" rel="noreferrer">查看修改审批</a>}
  </section>;
}

function itemsDiffer(original, current) {
  return original.length !== current.length || original.some((item, index) => {
    const next = current[index];
    return (item.product || item.sku) !== (next.product || next.sku)
      || Number(item.qty) !== Number(next.qty) || Number(item.price) !== Number(next.price);
  });
}

function ProductTable({items, catalog, label}) {
  return items.length ? <div className="order-detail-table-scroll"><table className="order-detail-table" aria-label={label}>
    <thead><tr><th scope="col">商品 / SKU</th><th scope="col">规格型号</th><th scope="col">数量</th><th scope="col">单价</th><th scope="col">小计</th></tr></thead>
    <tbody>{items.map((item, index) => {const product = catalog.get(item.product);return <tr key={`${item.product}-${index}`}>
      <td>{display(product?.name || item.name || item.product)}<small>{product?.jstSku || product?.code || item.sku || ''}</small></td>
      <td>{display(product?.model || item.model)}</td><td>{display(item.qty)}</td><td>{unitPriceMoney(item.price)}</td><td>{money(orderTotal([item]))}</td>
    </tr>;})}</tbody>
  </table></div> : <p className="order-detail-empty">暂无产品明细。</p>;
}

export default function OrderDetails({order, orderOnly=false, submitterName, customer, products, approvals, shipment, api, DialogLayer, Badge, Icon, onClose, onSubmitApproval,canCreditPush=false,onCreditPush,taxTransfer,taxError,taxBusy,onRetryTax,readOnlyTax=false,customers=[],revision,canReviewHistory=false,onHistoryReviewed,canRequestExternalApproval=false,onShipmentUpdate,focusChange=false,onNotesSynced}) {
  const [submitting, setSubmitting] = useState(false);
  const [submitError, setSubmitError] = useState('');
  const showNotes = !orderOnly && order?.status==='已批准' && !isTaxDeclarationOrder(order) && !isCompletedLegacyOrder(order) && !isSettlementApprovalOrder(order);
  const notesApproval=useNotesApproval(api,showNotes?order.id:null);
  const showEdits=showNotes&&(focusChange==='edit'||notesApproval.record?.hasOrderEdits);
  const editApproval=useNotesApproval(api,showEdits?order.id:null,true);
  const record = approvals.records[order?.id];
  const changes=useRef(null);
  const focused=useRef(false);
  useEffect(()=>{
    if (!focusChange||focused.current) return;
    const selector=focusChange==='notes'?'[data-notes-approval]':
      focusChange==='edit'?'[data-edit-approval]':
      focusChange==='review'?'[data-native-review],[data-external-difference],[data-external-approval]':
      '[data-external-difference],[data-external-approval],[data-edit-approval],[data-notes-approval]';
    const target=changes.current?.querySelector(selector);
    if(!target)return;
    const frame=requestAnimationFrame(()=>{
      target.focus({preventScroll:true});target.scrollIntoView({block:'start'});focused.current=true;
    });
    return ()=>cancelAnimationFrame(frame);
  },[focusChange,shipment,record,notesApproval.record,editApproval.record]);
  if (!order) return null;
  const taxOrder = isTaxDeclarationOrder(order);
  const completedHistory = isCompletedLegacyOrder(order);
  const execution = orderExecutionView(order, shipment);
  const collection = legacyCollectionView(order,execution.total,execution.paid);
  const balance = isRejectedLegacyOrder(order) ? [] : collection?.conflict
    ? [[collection.difference<0?'超收差额（待核）':'回款差额（待核）',collection.difference===null?null:Math.abs(collection.difference)]]
    : [['待收款',execution.unpaid]];
  const costs=executionCostBreakdown(order,shipment);
  const items = execution.items;
  const catalog = new Map(products.map(product => [product.id, product]));
  const recipient = order.approvalDraft;
  const warehouse = plannedOrderWarehouse(order);
  const shop = plannedCreditShop(order);
  const hasRecipient = recipient?.recipientName || recipient?.recipientPhone || recipient?.recipientAddress;
  const actualRecipient = executionRecipient(order,shipment);
  const shippingNote = shipment?.request?.remark ?? shipment?.effectiveOrder?.note;
  const distinctNote = typeof shippingNote==='string' && shippingNote!==(order.note||'');
  const actualAddress = actualRecipient ? recipientAddressText(actualRecipient) : '';
  const actualDiffers = Boolean(actualRecipient && (actualAddress || actualRecipient.recipientName || actualRecipient.recipientPhone)
    && (actualAddress !== recipientAddressText(recipient) || String(actualRecipient.recipientName ?? '') !== String(recipient?.recipientName ?? '')
      || String(actualRecipient.recipientPhone ?? '') !== String(recipient?.recipientPhone ?? '')));
  const canceled = order.status === '已取消';
  const prepayment = order.type === '预收款订单';
  const settlement = isSettlementApprovalOrder(order);
  const creditPush = creditPushView(order,record,shipment);
  const legacyApproved = isLegacyApprovedSettlement(order, record);
  const canSubmit = !readOnlyTax && (settlement||isLegacyOrder(order)) && Boolean(onSubmitApproval) && canSubmitApproval(order, record, approvals.config);
  const problem = !orderOnly && !readOnlyTax && (settlement||isLegacyOrder(order)) && ['草稿', '审批中'].includes(order.status)
    ? submissionProblem(approvals.config, order, approvals.error) : '';
  const busy = submitting || Boolean(approvals.busy[order.id]);
  const close = () => { if (!busy) onClose(); };
  async function submitApproval() {
    if (!canSubmit || busy) return;
    setSubmitting(true);
    setSubmitError('');
    try { await onSubmitApproval(order); }
    catch (error) { setSubmitError(error.message); }
    finally { setSubmitting(false); }
  }
  const fields = [
    ['客户名称', order.customer || customer?.name], ['客户主体', customer?.entity], ['签单人', order.owner],
    ['提交人', shipment?.submitterName || shipment?.externalDifference?.submitterName || submitterName || '—'],
    ['订单类型', prepayment ? '预收款' : order.type], ['创建时间', order.created], ['更新时间', order.updated],
  ];
  const previousNumbers = Array.isArray(order.previousOrderNumbers)
    ? [...new Set(order.previousOrderNumbers.filter(number => typeof number === 'string' && number.trim() && number !== orderNumber(order)))] : [];
  if(previousNumbers.length)fields.unshift(['原订单编号',previousNumbers.join('、')]);
  if(taxOrder)fields.push(['海外推送仓库',taxWarehouse.warehouseName+'（编号 '+taxWarehouse.warehouseId+'）']);
  else if(warehouse)fields.push(['计划发货仓库',(warehouse.name||'仓库')+'（编号 '+warehouse.id+'）']);
  if(shop)fields.push(['聚水潭店铺',(shop.name||'店铺')+'（编号 '+shop.id+'）']);
  if(taxOrder)fields.push(['订单标记','海外退税订单'],['处理系统','海外 CRM']);
  if(!completedHistory&&!taxOrder&&order.type==='销售订单'&&order.source!=='jushuitan-settlement')fields.push(['计划物流',plannedLogistics(order.approvalDraft)]);
  if (!taxOrder && order.type === '销售订单' && order.source !== 'jushuitan-settlement' && (!completedHistory || creditPush || shipment)) fields.push([creditPush?'聚水潭进度':'发货状态', creditPush?.label||shipmentLabel(shipment)]);
  if (order.source === 'jushuitan-settlement') fields.push(['订单来源', '聚水潭结算补录']);
  return <DialogLayer open kind="drawer" label="订单详情" onClose={close}>
    <div className="drawer order-detail-drawer">
      <div className="modal-title"><h2>{prepayment ? '预收款详情' : '订单详情'}</h2>
        <button type="button" disabled={busy} aria-label="关闭订单详情" onClick={close}><Icon name="close" size={18}/></button>
      </div>
      <div className="modal-body">
        <div className="order-detail-heading"><strong>{orderNumber(order)}</strong>
          <LegacyOrderTag order={order}/>
          {orderOnly || readOnlyTax ? <Badge>{order.status} · 只读</Badge> : (!taxOrder || record || !taxTransfer) && <ApprovalStatus order={order} record={record} config={approvals.config} error={approvals.error} Badge={Badge}/>}
          {taxOrder && !readOnlyTax && <TaxTransferStatus order={order} transfer={taxTransfer} Badge={Badge}/>}
        </div>
        <LegacyOrderSource order={order} approval={record} execution={execution}/>
        {!orderOnly&&!readOnlyTax&&isLegacyOrder(order)&&!completedHistory&&<LegacyOrderReview order={order} api={api} customers={customers} products={products} revision={revision} canReview={canReviewHistory} onState={onHistoryReviewed}/>}
        {canceled && <p className="order-detail-source">{creditPush?.oId && shipment?.status !== 'CANCELLED' ? 'CRM订单已取消，聚水潭原单及真实应收须单独核对。' : '订单已取消，不再计入待回款金额。'}</p>}
        <dl className="order-detail-fields">{fields.map(([label, value]) => <div key={label}><dt>{label}</dt><dd>{display(value)}</dd></div>)}</dl>
        <dl className="order-detail-amounts">{[[prepayment ? '预收款金额' : '订单总额', execution.total],
          ...(taxOrder ? [] : [['已收款', execution.paid], ...balance])].map(([label, value]) =>
          <div key={label}><dt>{label}</dt><dd>{money(value)}</dd></div>)}</dl>
        {execution.effective && <p className="order-products-caption">当前执行金额以上方为准，{approvedNativeModification(record) ? '原审批金额' : '原订单总额'}为 {money(order.total)}。</p>}
        {costs&&<div className="order-execution-costs" aria-label="当前执行金额构成"><span>商品金额 {money(costs.goods)}</span><span>运费 {money(costs.freight)}</span>{Number(costs.freight)>0&&<span>运费处理方式：{({PRODUCT:"运费链接商品",ALLOCATED:"分摊至商品单价"})[(shipment?.effectiveOrder||order).freightMode]||"独立运费"}</span>}{execution.effective&&<span>优惠金额 {money(costs.freeAmount)}</span>}</div>}
        <PendingModificationDetails record={record} Badge={Badge}/>
        <div ref={changes} className="order-change-approvals">
        <NativeModificationDetails record={record} Badge={Badge}/>
        {!orderOnly&&!taxOrder&&shipment&&<JushuitanExternalDifference products={products} order={order} record={shipment} busy={busy} canWrite={false} canSettle={false} api={api} onUpdate={onShipmentUpdate} canRequestExternalApproval={canRequestExternalApproval&&!completedHistory}/>}
        {showEdits&&<OrderNotesApproval edit approval={editApproval} onSynced={onNotesSynced}/>}
        {showNotes&&<OrderNotesApproval approval={notesApproval} onSynced={onNotesSynced}/>}
        </div>
        {prepayment&&<PrepaymentPaymentSummary order={order}/>}
        {readOnlyTax ? <p className="order-detail-source">海外退税订单仅供财务查看。收款和核销由海外 CRM 处理。</p> : taxOrder&&<TaxTransferSummary order={order} transfer={taxTransfer} error={taxError} busy={taxBusy} onRetry={onRetryTax} Badge={Badge}/>}
        {creditPush&&<section className="order-credit-push-status" aria-label="聚水潭账期订单推送">
          <h3>聚水潭推送</h3><Badge tone={creditPush.tone==='success'?'green':creditPush.tone==='info'?'cyan':'warning'}>{creditPush.label}</Badge>
          <p role={['warning','error'].includes(creditPush.tone)?'status':undefined}>{creditPush.message}</p>
          {creditPush.approvalWarning&&<p className="credit-approval-warning" role="alert">{creditPush.approvalWarning}</p>}
          <dl className="order-detail-fields">
            <div><dt>聚水潭外部订单号</dt><dd>{display(creditPush.soId)}</dd></div>
            <div><dt>聚水潭内部单号</dt><dd>{display(creditPush.oId)}</dd></div>
          </dl>
          <p>账期推送不登记收款；已收款和待收款按上方实际入账金额显示。</p>
        </section>}
        {!taxOrder&&shipment&&order.type==='销售订单'&&order.source!=='jushuitan-settlement'&&<section aria-label="实际出库物流"><h3>实际出库物流</h3><OrderLogistics shipments={shipment.shipments}/></section>}
        {hasRecipient && <section><h3>{actualDiffers ? '原审批收货信息' : '收货信息'}</h3><dl className="order-detail-fields">
          <div><dt>收货人</dt><dd>{display(recipient.recipientName)}</dd></div>
          <div><dt>收货电话</dt><dd>{display(recipient.recipientPhone)}</dd></div>
          <div className="order-detail-wide"><dt>收货地址</dt><dd>{display(recipientAddressText(recipient))}</dd></div>
        </dl></section>}
        {actualDiffers && <section aria-label="实际发货收货信息"><h3>实际发货收货信息</h3><dl className="order-detail-fields">
          <div><dt>收货人</dt><dd>{display(actualRecipient.recipientName)}</dd></div>
          <div><dt>收货电话</dt><dd>{display(actualRecipient.recipientPhone)}</dd></div>
          <div className="order-detail-wide"><dt>收货地址</dt><dd>{display(actualAddress)}</dd></div>
        </dl><p className="form-hint">以上为本次聚水潭发货资料，原审批内容保留。</p></section>}
        <CreditOrderPush key={order.id} order={order} approval={record} shipment={shipment} api={api} canWrite={canCreditPush} onPush={onCreditPush}/>
        {settlement ? <section><h3>结算补录信息</h3>
          <dl className="order-detail-fields">
            <div><dt>结算方式</dt><dd>{order.settlement?.cycle === 'month' ? '月结' : '日结'}</dd></div>
            <div><dt>发货账期</dt><dd>{display(order.settlement?.periodStart)} 至 {display(order.settlement?.periodEnd)}</dd></div>
            <div><dt>聚水潭合计</dt><dd>{money(order.settlement?.erpAmount)}</dd></div>
            {order.settlement?.adjustmentReason && <div className="order-detail-wide"><dt>差额说明</dt><dd>{order.settlement.adjustmentReason}</dd></div>}
          </dl>
          <h3>商品明细</h3>
          <SettlementProducts key={order.id} order={order} api={api}/>
          <p className="order-products-caption">{legacyApproved ? '历史已批准的结算补录，保留原确认结果；无飞书审批记录。' : '结算补录须经飞书审批通过后生效。'}</p>
        </section> : <section><h3>{execution.executionItems ? '当前执行明细' : prepayment ? '产品明细（选填）' : '产品明细'}</h3>
          <ProductTable items={items} catalog={catalog} label="订单产品明细"/>
          {execution.executionItems && order.items?.length > 0 && itemsDiffer(order.items, items) &&
            <details className="order-original-items"><summary>对比原审批商品明细</summary>
              <ProductTable items={order.items} catalog={catalog} label="原审批商品明细"/>
            </details>}
          {prepayment && <p className="order-products-caption">商品明细合计 {money(orderTotal(items))}，预收款金额独立填写。</p>}
        </section>}
        {order.note && <section><h3>{distinctNote?'CRM 订单备注':'备注'}</h3><p className="order-detail-note">{order.note}</p></section>}
        {distinctNote&&<section><h3>当前发货备注</h3><p className="order-detail-note">{shippingNote||'已清空'}</p></section>}
        {prepayment?<ReceiptVoucherGallery attachments={order.attachments} empty/>:Boolean(order.attachments?.length) && <section><h3>图片附件</h3><div className="order-detail-attachments">
          {order.attachments.map((image, index) => <BusinessImage key={`${image.url}-${index}`} preview src={image.url}
            alt={image.name || `订单图片 ${index + 1}`} title={image.name} loading="lazy"/>)}
        </div></section>}
        {!orderOnly && !readOnlyTax && (!taxOrder || record || !taxTransfer) && <ApprovalFlow order={order} approvals={approvals} api={api} Badge={Badge}/>}
        {problem && <p className="system-error" role="alert">{problem}</p>}
        {submitError && <p className="system-error" role="alert">{submitError}</p>}
        {!orderOnly && !readOnlyTax && <section><OrderChangeLog key={order.id} orderId={order.id} orderNumber={orderNumber(order)} api={api}/></section>}
      </div>
      <div className="modal-footer"><button type="button" className="secondary" disabled={busy} onClick={close}>关闭</button>
        {canSubmit && <button type="button" className="primary" disabled={busy || Boolean(problem)} onClick={submitApproval}>{busy ? '正在提交…' : record ? '重新发起飞书审批' : '发起飞书审批'}</button>}
      </div>
    </div>
  </DialogLayer>;
}
