import React, {useEffect, useState} from 'react';
import {orderCreatedTime} from './orderListModel';
import {authorizedFetch} from './authApi';
import {prepaymentFileUrl} from './legacyPrepaymentModel';
import OriginalImageViewer from './OriginalImageViewer';
import './LegacyPrepayments.css';

const empty = {rows: [], error: ''};
const amount = new Intl.NumberFormat('zh-CN', {minimumFractionDigits: 2, maximumFractionDigits: 10});
const displayAmount = value => value == null ? '金额待核' : '¥ ' + amount.format(value);

export function useLegacyPrepayments(api, active, scopeRevision) {
  const [reload, setReload] = useState(0);
  const [result, setResult] = useState(null);
  const [selectedId, select] = useState(null);
  useEffect(() => {
    setResult(null);
    select(null);
    if (!active) return;
    const controller = new AbortController();
    const {signal} = controller;
    api('legacy/history/prepayments', undefined, {signal}).then(rows => {
      if (signal.aborted) return;
      if (!Array.isArray(rows) || rows.some(row => !row?.id || !row.orderNumber ||
          row.archiveOnly !== true || row.type !== '预收款订单' ||
          (row.total !== null && !Number.isFinite(row.total)))) {
        throw Error('历史预收款数据格式无效');
      }
      setResult({rows, scopeRevision, error: ''});
    }).catch(error => {
      if (!signal.aborted) setResult({...empty, scopeRevision, error: error.message || '请重试'});
    });
    return () => controller.abort();
  }, [api, active, scopeRevision, reload]);
  const current = active && result && result.scopeRevision === scopeRevision ? result : null;
  return {...(current || empty), loading: active && !current, retry: () => setReload(value => value + 1),
    selectedId, select};
}

const time = value => orderCreatedTime(value) || value || '—';
const present = value => value != null && value !== '';

// The live action menu receives the original business order from the caller.
export function LegacyPrepaymentRow({row, onView, Badge, Person, children}) {
  const created = time(row.created), updated = time(row.updated);
  return <tr>
    <td><button type="button" className="order-id-link" onClick={onView} title={row.orderNumber}
      aria-label={'查看历史预收款 ' + row.orderNumber}>{row.orderNumber}</button>
      {row.sourceNumber && row.sourceNumber !== row.orderNumber &&
        <small className="prepayment-subline" title={row.sourceNumber}>原单 {row.sourceNumber}</small>}
    </td>
    <td>{row.owner ? <Person name={row.owner}/> : '—'}</td>
    <td title={row.customer}><Badge>{row.customer || '—'}</Badge></td>
    <td><Badge tone="purple">预收款 · 只读</Badge></td>
    <td><Badge tone="cyan">{row.status}（历史）</Badge></td>
    <td title={row.note}>{row.note || '—'}</td>
    <td>{row.attachments?.length ? <button className="order-id-link" type="button" onClick={onView}
      aria-label={'查看 ' + row.orderNumber + ' 的原始图片附件'}>原图 {row.attachments.length} 张</button> : '—'}</td>
    <td>{row.total == null ? <Badge tone="warning">金额待核</Badge> : displayAmount(row.total)}
      {row.method && <small className="prepayment-subline" title={row.method}>{row.method}</small>}
    </td>
    <td title={created}>{created.slice(0, 16)}</td><td title={updated}>{updated.slice(0, 16)}</td>
    <td><button type="button" className="link-btn" onClick={onView}>{children ? '原单详情' : '查看详情'}</button>{children}</td>
  </tr>;
}

// Mount only in the detail dialog. Neither the image nor its links use an unauthenticated API URL.
function OriginalImage({file}) {
  const [url, setUrl] = useState(''), [failed, setFailed] = useState(false);
  const [retry, setRetry] = useState(0);
  const [viewing, setViewing] = useState(false);
  const name = file.name || '原始图片附件';
  useEffect(() => {
    const controller = new AbortController(), {signal} = controller;
    let objectUrl;
    async function load() {
      if (!prepaymentFileUrl(file.url)) throw Error('无效的原图地址');
      const response = await authorizedFetch(file.url, {signal, cache:'no-store', redirect:'error'});
      if (!response.ok) throw Error('无法读取原图');
      const blob = await response.blob();
      if (!['image/png','image/jpeg'].includes(blob.type) || (file.type && blob.type !== file.type) ||
          (file.size != null && blob.size !== file.size)) throw Error('原图信息不一致');
      if (signal.aborted) return;
      objectUrl = URL.createObjectURL(blob);
      setUrl(objectUrl);
    }
    load().catch(() => {if (!signal.aborted) setFailed(true)});
    return () => {
      controller.abort();
      if (objectUrl) URL.revokeObjectURL(objectUrl);
    };
  }, [file, retry]);
  return <div className="legacy-original-image">
    {url && <button type="button" className="legacy-original-thumb" aria-haspopup="dialog"
      aria-label={'放大 ' + name} onClick={() => setViewing(true)}>
      <img src={url} alt={name}/>
    </button>}
    <div>
      <span>{file.name}</span>
      {url ? <div className="legacy-original-image-links">
        <button type="button" aria-haspopup="dialog" onClick={() => setViewing(true)}>查看原图</button>
        <a href={url} download={name}>下载原图</a>
      </div> : failed ? <p role="alert">原图加载失败
        <button type="button" className="link-btn" onClick={() => {setFailed(false); setRetry(n => n + 1)}}>重试</button>
      </p> : <p role="status">正在加载原图…</p>}
    </div>
    {viewing && url && <OriginalImageViewer url={url} name={name} onClose={() => setViewing(false)}/>}
  </div>;
}

const productFields = [
  ['name','商品名称'], ['code','商品编号'], ['sku','SKU'], ['model','规格型号'], ['unit','单位'], ['qty','数量'],
  ['price','单价'], ['total','金额'], ['note','备注']
];
const paymentFields = [
  ['method','收款方式'], ['amount','金额'], ['receiptDate','收款日期'], ['note','备注']
];

function SourceLines({title, rows, fields}) {
  if (!rows?.length) return null;
  const blankProducts = fields === productFields && rows.every(row => row.total === 0 &&
    fields.every(([key]) => key === 'total' || !present(row[key])));
  const heading = blankProducts ? '原单商品栏' : title;
  const columns = fields.filter(([key]) => rows.some(row => Object.hasOwn(row, key)));
  if (!columns.length) return null;
  return <section>
    <h3>{heading}</h3>
    {blankProducts && <p className="legacy-products-hint">旧单商品栏未填写，产品信息以原始备注为准。</p>}
    <div className="order-detail-table-scroll">
      <table className="order-detail-table" aria-label={heading}>
        <thead><tr>{columns.map(([key, label]) => <th key={key}>{label}</th>)}</tr></thead>
        <tbody>{rows.map((row, i) => <tr key={i}>
          {columns.map(([key]) => <td key={key} className={key === 'note' ? 'legacy-prepayment-note' : ''}>
            {row[key] ?? '—'}
          </td>)}
        </tr>)}</tbody>
      </table>
    </div>
  </section>;
}

function OriginalNote({note}) {
  const [status, setStatus] = useState('');
  async function copy() {
    try {
      await navigator.clipboard.writeText(note);
      setStatus('已复制');
    } catch {
      setStatus('请选中原文手动复制');
    }
  }
  return <section>
    <div className="legacy-note-heading">
      <h3>原始备注</h3>
      <button type="button" className="link-btn" onClick={copy}>复制原文</button>
      <span role="status">{status}</span>
    </div>
    <p className="legacy-prepayment-note">{note}</p>
  </section>;
}

export function LegacyPrepaymentDetail({row, onClose, DialogLayer, Icon, Badge}) {
  if (!row) return null;
  return <DialogLayer open onClose={onClose} label="历史预收款详情">
    <div className="modal legacy-prepayment-detail">
      <div className="modal-title">
        <h2>历史预收款详情</h2>
        <button type="button" aria-label="关闭" onClick={onClose}><Icon name="close" size={18}/></button>
      </div>
      <div className="modal-body">
        <div className="order-detail-heading">
          <strong>{row.orderNumber}</strong><Badge tone="purple">旧 CRM · 只读</Badge>
        </div>
        <dl className="order-detail-fields">
          <div className="order-detail-wide"><dt>客户名称</dt><dd>{row.customer || '—'}</dd></div>
          {row.sourceNumber && row.sourceNumber !== row.orderNumber && <div><dt>原单号</dt><dd>{row.sourceNumber}</dd></div>}
          <div><dt>签单人</dt><dd>{row.owner || '—'}</dd></div>
          {row.accessShopName && <div><dt>归属店铺</dt><dd>{row.accessShopName}</dd></div>}
          {row.method && <div><dt>收款方式</dt><dd>{row.method}</dd></div>}
          <div><dt>创建时间</dt><dd>{time(row.created)}</dd></div>
          {row.updated && <div><dt>更新时间</dt><dd>{time(row.updated)}</dd></div>}
        </dl>
        <dl className="order-detail-amounts">
          <div><dt>原预收款金额</dt><dd>{displayAmount(row.total)}</dd></div>
          <div><dt>原审批状态</dt><dd>{row.status || '—'}</dd></div>
          <div><dt>原回款状态</dt><dd>{row.collectionStatus || '—'}</dd></div>
          {present(row.orderTotal) && <div><dt>原商品总额</dt><dd>{displayAmount(row.orderTotal)}</dd></div>}
          {present(row.collectedTotal) && <div><dt>旧系统订单收款总额</dt><dd>{displayAmount(row.collectedTotal)}</dd></div>}
          {present(row.businessOrder?.total) && <div><dt>关联业务订单原值</dt><dd>{displayAmount(row.businessOrder.total)}</dd></div>}
        </dl>
        {row.note && <OriginalNote note={row.note}/>}
        {row.attachments?.length > 0 && <section>
          <h3>原始图片附件</h3>
          <div className="legacy-original-images">
            {row.attachments.map((file, i) => <OriginalImage key={file.url + '-' + i} file={file}/>)}
          </div>
        </section>}
        <SourceLines title="商品明细" fields={productFields} rows={row.items}/>
        <SourceLines title="分笔收款明细" fields={paymentFields} rows={row.paymentDetails}/>
        <p className="order-products-caption">
          {row.total == null && '旧系统未填写金额。'}历史归档仅供核对，不计入本页金额汇总，也不改变客户余额。
        </p>
      </div>
    </div>
  </DialogLayer>;
}
