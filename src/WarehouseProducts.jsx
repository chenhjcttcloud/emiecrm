import React, {useEffect, useMemo, useState} from 'react';
import {warehouseIdentifier} from './feishuApprovalModel';
import {taxWarehouse} from './taxTransferModel';

function stockIndex(result, warehouseId) {
  if (result?.warehouseId !== warehouseId || !Array.isArray(result.items))
    throw Error('返回的商品目录与发货仓库不符');
  const stock = new Map();
  for (const item of result.items) {
    if (typeof item?.skuId !== 'string' || !item.skuId.trim() || stock.has(item.skuId) || !Number.isFinite(item.qty))
      throw Error('仓库库存记录格式异常');
    stock.set(item.skuId, item.qty);
  }
  return stock;
}

export function useWarehouseProducts(api, warehouse, products, lines, taxOrder = false) {
  const warehouseId = String(warehouse ?? '').trim();
  const [attempt, setAttempt] = useState(0);
  const [response, setResponse] = useState(null);
  // A new selection must hide the old catalog immediately, even on A → B → A.
  const request = useMemo(() => ({warehouseId, attempt, taxOrder}), [warehouseId, attempt, taxOrder]);
  useEffect(() => {
    if (!warehouseId) return;
    if (!warehouseIdentifier(warehouse)) {
      setResponse({request, error: '发货仓库编号无效，请重新选择'});
      return;
    }
    const controller = new AbortController();
    const {signal} = controller;
    // Let quick successive selections settle before starting a full inventory scan.
    const timer = setTimeout(async () => {
      try {
        const result = await api('jst/warehouse-products?warehouseId=' + encodeURIComponent(warehouseId), undefined, {signal});
        if (taxOrder && result?.warehouseName !== taxWarehouse.warehouseName)
          throw Error('国际贸易仓名称不符，请核对聚水潭仓库资料');
        if (!signal.aborted) setResponse({request, stock: stockIndex(result, warehouseId),
          name: typeof result.warehouseName === 'string' ? result.warehouseName.trim() : ''});
      } catch (error) {
        if (signal.aborted) return;
        // A domestic installation without a gateway can still submit for overseas fulfillment.
        const offline = taxOrder && (await api('jst/config', undefined, {signal}).catch(() => null))?.configured === false;
        if (!signal.aborted) setResponse({request, offline, error: error.message || '仓库商品读取失败'});
      }
    }, 180);
    return () => {clearTimeout(timer); controller.abort()};
  }, [api, warehouse, warehouseId, request, taxOrder]);

  const current = response?.request === request ? response : null;
  const stock = current?.stock;
  const loading = !!warehouseId && !current;
  const offline = current?.offline;
  const error = offline ? undefined : current?.error;
  const available = useMemo(() => {
    if (!products || (warehouseId && !stock && !offline)) return [];
    return products.filter(p => p.source === 'jushuitan' && p.enabled && !p.historicalOnly
      && (!warehouseId || offline || stock.has(p.jstSku)));
  }, [products, warehouseId, stock, offline]);
  const ids = useMemo(() => new Set(available.map(p => p.id)), [available]);
  const missing = new Set();
  if (stock) for (const line of lines ?? []) {
    if (line.product && !ids.has(line.product)) missing.add(line.product);
  }
  const problem = loading ? '正在读取所选仓库的商品，请稍候' : error ? '仓库商品读取失败，请重新加载商品' :
    missing.size ? (taxOrder ? '部分商品在国际贸易仓无库存记录，请核对商品明细' : '部分商品在当前仓库无库存记录，请移除或更换发货仓库') : '';
  return {warehouseId, name: current?.name, available, stock, missing, loading, error, problem, taxOrder, offline,
    retry: () => setAttempt(value => value + 1)};
}

export function WarehouseProductStatus({catalog, name, lines}) {
  const {warehouseId, loading, error, available, missing, retry} = catalog;
  if (!warehouseId) return null;
  if (loading) return <p className="warehouse-products-note" role="status">正在读取所选仓库的商品，可先填写其他信息…</p>;
  if (catalog.offline) return <p className="warehouse-products-note" role="status">国内未接入聚水潭，可从已同步商品中选品，海外发货前会核对库存。</p>;
  if (error) return <p className="order-warehouse-error" role="alert">{error}
    <button type="button" className="link-btn" onClick={retry}>重新加载商品</button>
  </p>;
  const affected = lines.map((line, index) => missing.has(line.product) ? index + 1 : null).filter(Boolean);
  return <div className="warehouse-products-note" role="status">
    {catalog.name || name || '仓库 ' + warehouseId} · {available.length ? available.length + ' 种商品有库存记录' : '没有匹配库存记录的已启用商品'}
    {affected.length > 0 && <div className="warehouse-products-warning">
      第 {affected.join('、')} 行商品在当前仓库无库存记录，{catalog.taxOrder ? '请核对商品明细。' : '请更换仓库或调整明细。'}
    </div>}
  </div>;
}
