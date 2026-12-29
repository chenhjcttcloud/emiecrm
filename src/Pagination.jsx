import React, {useRef} from 'react';

export default function Pagination({total, page, pageSize, onPage, onPageSize, pageSizes = [5, 10, 20], label = '分页'}) {
  const pages = Math.max(1, Math.ceil(total / pageSize));
  const bar = useRef(null);

  function change(callback, value) {
    // Some lists unmount the pager while loading. Reposition only the current list before that happens.
    const panel = bar.current.parentElement;
    const main = panel.closest('.main');
    const list = panel.querySelector(':scope > .table-scroll, :scope > .catalog-grid');
    if (main && list && !panel.closest('[role="dialog"]')) {
      const top = list.getBoundingClientRect().top;
      if (top < main.getBoundingClientRect().top || top >= bar.current.getBoundingClientRect().top) {
        list.scrollIntoView({block: 'start', inline: 'nearest'});
      }
    }
    callback(value);
  }

  return <div className="pagination" ref={bar} role="group" aria-label={label}>
    <span>共 {total} 条</span>
    {onPageSize && <select aria-label={label + '每页条数'} value={pageSize} onChange={event => change(onPageSize, Number(event.target.value))}>
      {pageSizes.map(n => <option key={n} value={n}>每页 {n} 条</option>)}
    </select>}
    <div className="pagination-controls">
      <button type="button" className="secondary" disabled={page <= 1} onClick={() => change(onPage, page - 1)}>上一页</button>
      <span aria-live="polite">第 {page} / {pages} 页</span>
      <button type="button" className="secondary" disabled={page >= pages} onClick={() => change(onPage, page + 1)}>下一页</button>
    </div>
  </div>;
}
