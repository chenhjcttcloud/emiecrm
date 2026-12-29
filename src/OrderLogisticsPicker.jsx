import React, {useCallback, useEffect, useRef, useState} from 'react';
import OrderSelect from './OrderSelect';
import {logisticsOptionValue, plannedLogistics, validLogisticsCode, WAREHOUSE_LOGISTICS_OPTION} from './orderLogisticsModel';

function validCompanyName(name) {
  return typeof name === 'string' && name.trim() && name.length <= 191 && !/[\u0000-\u001f\u007f-\u009f]/.test(name);
}

function companyRows(result) {
  if (!Array.isArray(result)) throw Error('物流目录格式无效，请重试');
  const seen = new Set();
  return result.filter(row => {
    if (!validLogisticsCode(row?.code) || !validCompanyName(row.name) || seen.has(row.code)) return false;
    seen.add(row.code);
    return true;
  });
}

function hasAlias({name, displayName}) {
  return validCompanyName(displayName) && displayName !== name;
}

function companyOption(row) {
  const {code, name, displayName} = row;
  const alias = hasAlias(row);
  return {
    value: logisticsOptionValue(code),
    label: alias ? displayName : name,
    detail: (alias ? '分仓原名 ' + name + ' · ' : '') + '编码 ' + code,
  };
}

export default function OrderLogisticsPicker({api, value = {}, warehouseId = '', disabled = false, onChange}) {
  if (disabled) return <div className="order-logistics-picker">
    <div className="read-field"><span>计划物流</span><p>{plannedLogistics(value)}</p></div>
    {['logisticsMode', 'logisticsCode', 'logisticsCompany'].map(key =>
      <input key={key} type="hidden" name={key} disabled value={value[key] ?? (key === 'logisticsMode' ? 'WAREHOUSE' : '')}/>)}
  </div>;

  // Keep the draft in the parent, but never carry a menu or its results across warehouses.
  return <WarehouseLogistics key={warehouseId} api={api} warehouseId={warehouseId} value={value} onChange={onChange}/>;
}

function WarehouseLogistics({api, warehouseId, value, onChange}) {
  const mode = value.logisticsMode || 'WAREHOUSE', code = value.logisticsCode || '', company = value.logisticsCompany || '';
  const [rows, setRows] = useState([]);
  const [loading, setLoading] = useState(Boolean(warehouseId));
  const [error, setError] = useState('');
  const pending = useRef(null);

  const refresh = useCallback(async () => {
    if (!warehouseId || pending.current) return;
    const request = new AbortController();
    pending.current = request;
    setLoading(true);
    setError('');
    try {
      const result = await api('jst/logistics-companies?warehouseId=' + encodeURIComponent(warehouseId), undefined, {signal: request.signal});
      if (!request.signal.aborted) setRows(companyRows(result));
    } catch (problem) {
      if (request.signal.aborted) return;
      setRows([]);
      setError(problem.message || '物流目录加载失败');
    } finally {
      if (pending.current === request) {
        pending.current = null;
        setLoading(false);
      }
    }
  }, [api, warehouseId]);

  useEffect(() => {
    if (!warehouseId) return;
    const onVisibilityChange = () => {
      if (document.visibilityState === 'visible') refresh();
    };
    refresh();
    document.addEventListener('visibilitychange', onVisibilityChange);
    return () => {
      document.removeEventListener('visibilitychange', onVisibilityChange);
      pending.current?.abort();
      pending.current = null;
    };
  }, [warehouseId, refresh]);

  const currentCatalog = Boolean(warehouseId) && !loading && !error;
  const ready = mode === 'WAREHOUSE' || currentCatalog;
  const match = rows.find(row => row.code === code);
  // A different warehouse may reuse the same code for a differently named service.
  const unresolved = mode === 'CARRIER' && (!match || match.name !== company);
  const unavailable = unresolved && currentCatalog;
  const selected = mode === 'WAREHOUSE' ? WAREHOUSE_LOGISTICS_OPTION : unresolved ? 'saved-carrier' : logisticsOptionValue(code);
  const warning = match
    ? '当前仓库的编码 ' + code + ' 对应“' + match.name + '”，与原选物流名称不同，请重新选择。'
    : '原选物流在当前仓库不可用，请重新选择或改为由仓库安排。';
  const menuStatus = loading ? '正在更新物流目录…' : error ? '更新失败，可重新展开重试'
    : unavailable ? '原选物流已变化，请重新选择' : '当前仓库有 ' + rows.length + ' 个物流选项';

  function select(next) {
    if (next === WAREHOUSE_LOGISTICS_OPTION) {
      const {logisticsMode, logisticsCode, logisticsCompany, ...other} = value;
      onChange?.(other);
      return;
    }
    const row = rows.find(entry => logisticsOptionValue(entry.code) === next);
    if (row) onChange?.({...value, logisticsMode: 'CARRIER', logisticsCode: row.code, logisticsCompany: row.name});
  }

  return <section className="order-logistics-picker" aria-label="计划物流">
    <OrderSelect label="物流公司" required searchable value={selected} disabled={!warehouseId} onOpen={refresh}
      placeholder={!warehouseId ? '请先选择发货仓库' : '请选择物流公司'} searchPlaceholder="搜索物流公司或编码"
      menuStatus={menuStatus}
      options={[{value: WAREHOUSE_LOGISTICS_OPTION, label: warehouseId ? '由仓库安排' : '请先选择发货仓库'},
        ...rows.map(companyOption),
        ...(unresolved ? [{value: selected, label: company || '原选物流待核对',
          detail: (code ? '编码 ' + code : '未完成选择') + (unavailable ? ' · 当前仓库不可用' : ' · 等待目录核对')}] : [])]}
      onChange={select}/>
    {!warehouseId && <p className="form-hint">请先选择发货仓库，再选择该仓库配置的物流公司。</p>}
    {error && <p className="order-warehouse-error" role="status">{error}，可选择由仓库安排。
      <button type="button" className="link-btn" onClick={refresh}>重新加载物流</button></p>}
    {unavailable && <p className="order-warehouse-error" role="status">{warning}</p>}
    {currentCatalog && !rows.length && !unavailable && <p className="form-hint">当前仓库没有返回可选物流，可选择由仓库安排。</p>}
    <input type="hidden" name="logisticsMode" value={mode}/>
    <input type="hidden" name="logisticsCode" value={mode === 'CARRIER' ? code : ''}/>
    <input type="hidden" name="logisticsCompany" value={mode === 'CARRIER' ? company : ''}/>
    <input type="hidden" name="logisticsReady" value={ready ? 'true' : 'false'}/>
    <input type="hidden" name="logisticsChoiceValid" value={unavailable ? 'false' : 'true'}/>
    <p className="form-hint" role="status">{loading ? '正在更新当前仓库的物流目录…' : '展开时自动更新物流目录。'}
      {rows.some(hasAlias)
        ? '同编码名称不同时显示主仓名，保存和推单使用分仓原名。'
        : '实际承运公司和运单号以出库回传为准。'}</p>
  </section>;
}
