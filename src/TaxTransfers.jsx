import React, {useEffect, useRef, useState} from 'react';
import {taxTransferView} from './taxTransferModel';
import './taxTransfers.css';
import {createBusinessStateSync} from './businessStateSync';

export function useTaxTransfers(api, active, onStateUpdate, refreshData) {
  const [config, setConfig] = useState(null), [records, setRecords] = useState({});
  const [error, setError] = useState(''), [reload, setReload] = useState(0), [busy, setBusy] = useState({});
  const operations = useRef(new Set()), version = useRef(0), onState = useRef(onStateUpdate);
  onState.current = onStateUpdate;
  const refreshState = useRef(refreshData), stateSync = useRef(null);
  refreshState.current = refreshData;
  if(!stateSync.current)stateSync.current=createBusinessStateSync(options=>refreshState.current(options));
  useEffect(() => {
    if (!active) return;
    let current = true, loading = false, timer;
    async function load() {
      if (!current || loading || document.visibilityState === 'hidden') return;
      clearTimeout(timer); loading = true;
      const requestedVersion = version.current;
      try {
        const results = await Promise.allSettled([api('tax-transfers/config'), api('tax-transfers')]);
        const failure = results.find(result => result.status === 'rejected');
        if (failure) throw failure.reason;
        if (!current || requestedVersion !== version.current) return;
        const [settings, rows] = results.map(result => result.value);
        if (!Array.isArray(rows)) throw Error('海外退税订单同步状态格式无效');
        setConfig(settings); setRecords(Object.fromEntries(rows.map(row => [row.orderId, row]))); setError('');
        if(stateSync.current.needsRefresh())await stateSync.current.refresh();
      } catch (failure) {
        if (current && requestedVersion === version.current) setError(failure.message || '读取海外退税订单同步状态失败');
      } finally { loading = false; if (current) timer = setTimeout(load, 10000); }
    }
    void load(); window.addEventListener('focus', load); document.addEventListener('visibilitychange', load);
    return () => {current = false; clearTimeout(timer); window.removeEventListener('focus', load); document.removeEventListener('visibilitychange', load);};
  }, [api, active, reload]);
  async function request(orderId, action, body = {}) {
    if (operations.current.has(orderId)) return null;
    operations.current.add(orderId); version.current++; setBusy(previous => ({...previous, [orderId]: true}));
    try {
      const result = await api(`tax-transfers/orders/${encodeURIComponent(orderId)}/${action}`, body);
      const transfer = result.transfer || result;
      if (transfer.orderId) setRecords(previous => ({...previous, [orderId]: transfer}));
      if (result.state) onState.current(result.state);
      else if (action === 'retry') {
        stateSync.current.markChanged();
        await stateSync.current.refresh();
      }
      return result;
    } finally {
      operations.current.delete(orderId); version.current++; setBusy(previous => ({...previous, [orderId]: false})); setReload(value => value + 1);
    }
  }
  return {config, records, error, busy, request, retry: () => setReload(value => value + 1)};
}

export function TaxTransferStatus({order, transfer, Badge}) {
  const view = taxTransferView(order, transfer);
  if (!view) return null;
  return <span className="tax-transfer-status"><Badge tone={view.tone}>{view.label}</Badge>
    {view.approvalLabel && <small>{view.approvalLabel}</small>}</span>;
}

export function TaxTransferSummary({order, transfer, error, problem, busy, onRetry, Badge}) {
  const view = taxTransferView(order, transfer);
  if (!view) return null;
  return <section className="tax-transfer-summary" aria-label="海外退税订单同步状态"><h3>海外退税订单 · 海外处理</h3>
    <TaxTransferStatus order={order} transfer={transfer} Badge={Badge}/>
    <p>先完成国内飞书销售审批，通过后同步为海外已批准订单，无需海外再次发起订单审批。后续收款和发货由海外人员处理。</p>
    <p>海外人员手工新建的订单、预收款和收款等仍按海外原流程审批。</p>
    {transfer && transfer.domesticApprovalStatus !== 'APPROVED' && (order.status !== '已批准' || transfer.targetOrderId) && <p>{transfer.targetOrderId || transfer.status === 'SYNCED'
      ? '此订单保留历史转交记录，海外状态以现有记录为准，不会自动补发或提升审批结果。' : '此订单保留旧版转交记录，请先核对海外接收情况再处理。'}</p>}
    {view.targetOrderId && <p>海外订单编号：{view.targetOrderId}</p>}
    {view.message && <p role={view.canRetry ? 'status' : undefined}>{view.message}</p>}
    {transfer?.status === 'REVIEW_REQUIRED' && <p role="status">原转交结果需要人工核对，请先确认海外是否已有订单，避免重复创建。</p>}
    {transfer?.status === 'BLOCKED' && <p role="status">同步已暂停，请联系管理员核对原国内审批和转交记录。</p>}
    {problem && <p className="system-error" role="status">{problem}</p>}
    {error && (order.status === '已批准' || transfer) && <p className="system-error" role="alert">同步状态读取失败：{error}</p>}
    {view.canRetry && onRetry && <button type="button" className="secondary" disabled={busy} onClick={onRetry}>{busy ? '正在重试…' : '重试同步海外'}</button>}
  </section>;
}
