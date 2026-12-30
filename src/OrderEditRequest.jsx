import React, {useEffect, useRef, useState} from 'react';
import ApprovedOrderEdit from './ApprovedOrderEdit';
import {canEditShipmentOrder, orderExecutionView} from './feishuApprovalModel';
import {externalApprovalNeedsPolling} from './externalApprovalModel';
import {recordId} from './recordId';

function shipmentBlock(shipment, order, config) {
  if (!canEditShipmentOrder(shipment)) return '订单提交人或管理员可申请修改，请核对店铺权限和飞书账号绑定。';
  const approval = shipment.externalApproval;
  if (externalApprovalNeedsPolling(approval) || ['AUTHORIZED', 'APPLY_BLOCKED'].includes(approval?.applicationStatus))
    return approval.applicationMessage || '已有变更审批正在处理，请先在订单详情核对审批进度。';
  if (shipment.externalDifference) return '已有聚水潭变更，请先在「变更审批」中核对差异。';
  if (['PARTIAL', 'SHIPPED'].includes(shipment.status) || shipment.shipments?.length || shipment.nativeStatus === 'Sent')
    return '订单已有出库记录，请联系仓库或售后核对。';
  if (!shipment.oId || !shipment.request || !['ACCEPTED','EXCEPTION'].includes(shipment.status))
    return '聚水潭订单暂不可修改，请先在发货详情核对接单状态。';
  if (['PENDING','UNKNOWN'].includes(shipment.change?.status) ||
      (shipment.amendment && !['COMPLETE','ABANDONED'].includes(shipment.amendment.status)))
    return '有尚未执行完成的变更，请先在发货详情核对。';
  if (!shipment.creditFulfillment) {
    if (Number(order.freeAmount)) return '该全款订单有额外优惠，请先核对换单金额。';
    if (!config?.uploadsEnabled || !config?.changesEnabled) return '当前未启用聚水潭换单，请联系管理员核对推送和变更权限。';
  }
  return '';
}

// Keep the editor bound to the exact order and ERP version that the requester opened.
export default function OrderEditRequest({context, requesterName, api, DialogLayer, onClose, onSubmitted}) {
  const {order, products, shipment} = context;
  const id = encodeURIComponent(order.id);
  const endpoint = 'orders/' + id + '/edit-approval';
  const [check, setCheck] = useState(null);
  const attempt = useRef(null);
  useEffect(() => {
    const controller = new AbortController();
    const path = shipment ? 'jst/config' : endpoint;
    api(path, undefined, {signal:controller.signal}).then(result => {
      if (!controller.signal.aborted) setCheck(result);
    }).catch(error => {
      if (!controller.signal.aborted) setCheck({error:error.message || '未能读取修改权限，请关闭后重试。'});
    });
    return () => controller.abort();
  }, [api, endpoint, shipment]);
  if (!check) return <DialogLayer open kind="drawer" label="修改订单" onClose={onClose}>
    <div className="drawer"><div className="modal-title"><h2>修改订单</h2><button onClick={onClose} aria-label="关闭">×</button></div>
      <div className="modal-body" role="status">正在核对订单和审批状态…</div></div>
  </DialogLayer>;
  const execution = {...order,submitterName:shipment?.submitterName||context.submitterName||order.submitterName,...shipment?.effectiveOrder,...orderExecutionView(order,shipment)};
  const approval = shipment ? shipment.externalApproval : check;
  const blockedReason = check.error || (shipment ? shipmentBlock(shipment,execution,check) :
    check.canSubmit === true ? '' : check.blockedReason || '请核对修改权限和原订单审批状态。');

  async function submit(body) {
    let updated, result;
    if (!shipment) {
      const key = JSON.stringify(body);
      if (attempt.current?.key !== key) attempt.current = {key,requestId:recordId('order-edit-')};
      result = await api(endpoint,{...body,requestId:attempt.current.requestId,baseOrderEtag:context.orderEtag});
    } else {
      const base = {version:shipment.editVersion || shipment.updatedAt, originalVersion:approval?.id || '',
        reason:body.reason, confirmed:body.confirmed, items:body.items};
      const credit = shipment.creditFulfillment === true;
      const request = credit ? {...base, freight:body.freight} : {...base, kind:'AMEND', manualCancellation:false,
        warehouseId:Number(shipment.request.wms_co_id),
        mappings:body.items.map(item => ({skuId:products.find(product => product.id === item.product)?.jstSku}))};
      updated = await api('jst/orders/' + id + '/external/approval/' + (credit ? 'order' : 'shipment'),request);
      result = updated?.externalApproval;
    }
    if (!result?.id || !result?.status) throw Error('提交结果待核对，请查看订单详情中的变更审批。');
    if (['FAILED','STALE','REJECTED','DELETED','CANCELED'].includes(result.status) || result.applicationStatus === 'STALE')
      throw Error(result.message || result.applicationMessage || '申请尚未生效，请关闭后重新核对。');
    onSubmitted(updated, result);
  }
  return <ApprovedOrderEdit order={execution} requesterName={requesterName} products={products} api={api} environment={check.environment}
    shipment={shipment} approval={approval} canSubmit={!blockedReason} blockedReason={blockedReason}
    onClose={onClose} onSubmit={submit} DialogLayer={DialogLayer}/>;
}
