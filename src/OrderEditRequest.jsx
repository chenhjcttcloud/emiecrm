import React, {useEffect, useRef, useState} from 'react';
import ApprovedOrderEdit from './ApprovedOrderEdit';
import {editContextProblem} from './approvedOrderEditModel';
import {recordId} from './recordId';

const messages = {
  DRAFT:'修改方案已保存，待原提交人确认',
  CONFIRMED:'订单修改已确认',
  PENDING:'推送结果待核对，请在发货详情中查看进度，勿重复提交',
  AWAITING_FUNDS:'请在发货详情登记补收或退款后再推送新单',
};

// All entry points use the same server-checked role and the same execution snapshot.
export default function OrderEditRequest({context, requesterName, api, DialogLayer, onClose, onSubmitted}) {
  const {order, products, shipment} = context;
  const endpoint = 'orders/' + encodeURIComponent(order.id) + '/edit-confirmation';
  const [check, setCheck] = useState(null);
  const attempt = useRef(null);
  useEffect(() => {
    const controller = new AbortController();
    api(endpoint, undefined, {signal:controller.signal}).then(result => {
      if (!controller.signal.aborted) setCheck(result || {});
    }).catch(error => {
      if (!controller.signal.aborted) setCheck({error:error.message || '未能读取修改权限，请关闭后重试。'});
    });
    return () => controller.abort();
  }, [api, endpoint]);
  if (!check) return <DialogLayer open kind="drawer" label="修改订单" onClose={onClose}>
    <div className="drawer"><div className="modal-title"><h2>修改订单</h2><button onClick={onClose} aria-label="关闭">×</button></div>
      <div className="modal-body" role="status">正在核对订单和推送状态…</div></div>
  </DialogLayer>;
  const blockedReason = editContextProblem(context,check);
  const execution = {...order,...(!blockedReason && check.currentOrder),
    submitterName:check.submitterName||shipment?.submitterName||context.submitterName||order.submitterName};

  async function submit(body) {
    const payload = {...body, intent:check.canConfirm ? 'CONFIRM' : 'DRAFT', version:check.version, baseOrderEtag:check.baseOrderEtag,
      ...(check.proposalId ? {proposalId:check.proposalId} : {})};
    const key = JSON.stringify(payload);
    if (attempt.current?.key !== key) attempt.current = {key,requestId:recordId('order-edit-')};
    const result = await api(endpoint,{...payload,requestId:attempt.current.requestId});
    if (!Object.hasOwn(messages,result?.status))
      throw Error(result?.message || '提交结果待核对，请刷新订单查看进度，勿重复提交。');
    onSubmitted(result.message || messages[result.status]);
  }
  return <ApprovedOrderEdit order={execution} requesterName={requesterName} products={products} api={api}
    shipment={shipment} check={check} blockedReason={blockedReason}
    onClose={onClose} onSubmit={submit} DialogLayer={DialogLayer}/>;
}
