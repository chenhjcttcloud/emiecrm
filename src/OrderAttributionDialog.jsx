import React,{useEffect,useRef,useState} from 'react';

const endpoint = 'system/order-scope/orders';
const pageSize = 30;

export default function OrderAttributionDialog({data,api,DialogLayer,Icon,close,reload,onSaved}) {
  const {orderScope:scope,departments} = data;
  const [request,setRequest] = useState({filter:'unassigned',q:'',page:1});
  const [query,setQuery] = useState(''),[result,setResult] = useState(null),[loading,setLoading] = useState(true);
  const [selected,setSelected] = useState([]),[target,setTarget] = useState(''),[busy,setBusy] = useState(false);
  const [error,setError] = useState(''),[conflict,setConflict] = useState(false),[notice,setNotice] = useState('');
  const saving = useRef(false);
  const manual = request.filter==='manual';
  const shops = new Map();
  for (const group of scope.departments) {
    const department = departments.find(row=>row.id===group.departmentId);
    for (const shop of group.shops) shops.set(shop.id,(department?.name||'未命名部门')+' · '+shop.name+'（'+shop.id+'）');
  }

  function show(next) {
    setRequest({...request,...next});
    setSelected([]);setTarget('');setNotice('');setLoading(true);
  }
  useEffect(()=>{
    let active = true;
    setLoading(true);setError('');setResult(null);
    api(endpoint+'?'+new URLSearchParams({...request,pageSize})).then(data=>{
      if (!active) return;
      if (data.revision!==scope.revision) {
        setConflict(true);setError('订单权限已更新，请刷新后重新核对。');return;
      }
      if (!Array.isArray(data.rows)||data.rows.some(row=>!row.id||!row.etag)) throw Error('订单归属数据不完整，请重新读取');
      setResult(data);
    }).catch(e=>{if(active)setError(e.message||'订单读取失败')})
      .finally(()=>{if(active)setLoading(false)});
    return ()=>{active=false};
  },[api,request,scope.revision]);

  const rows = result?.rows||[];
  const pages = Math.max(1,Math.ceil((result?.total||0)/pageSize));
  const locked = busy||loading||conflict;
  const remove = manual&&target==='remove';
  const canSave = !locked&&(remove||shops.has(target))&&rows.some(row=>selected.includes(row.id)&&row.shopId!==target);
  async function save() {
    if (!canSave||saving.current) return;
    const orders = rows.filter(row=>selected.includes(row.id)).map(({id,etag})=>({id,etag}));
    saving.current=true;setBusy(true);setError('');setNotice('');
    try {
      const response = await api(endpoint,{revision:scope.revision,shopId:remove?'':target,orders});
      if (!Number.isSafeInteger(response?.revision)) throw Error('保存结果无法确认，请刷新后核对');
      setNotice('已'+(remove?'移除':'设置')+' '+orders.length+' 笔订单的手动归属');
      setSelected([]);setTarget('');setLoading(true);
      setRequest({...request,page:result.page});
      onSaved(response.revision);
    } catch(e) {
      if (e.status===409) {
        setConflict(true);setError('订单或权限已发生变化，当前选择已保留。请刷新后重新核对。');
      } else setError(e.message||'保存失败，请重新核对');
    } finally {saving.current=false;setBusy(false)}
  }
  const dismiss = ()=>{if(!saving.current)close()};
  return <DialogLayer open onClose={dismiss} label="核对订单归属">
    <div className="modal order-scope-modal scope-review">
      <div className="modal-title"><h2>核对订单归属</h2><button type="button" aria-label="关闭订单归属" disabled={busy} onClick={dismiss}><Icon name="close"/></button></div>
      <div className="modal-body">
        <div className="scope-context">手动归属仅影响订单访问权限，不修改业务单据，也不会同步到聚水潭。搜索“历史预收款”可单独核对归档记录。已有聚水潭店铺归属的订单不在此列。</div>
        <div className="scope-review-tools">
          <div>
            <button type="button" disabled={locked} aria-pressed={!manual} onClick={()=>show({filter:'unassigned',page:1,q:query.trim()})}>待分配{result?'（'+result.unassigned+'）':''}</button>
            <button type="button" disabled={locked} aria-pressed={manual} onClick={()=>show({filter:'manual',page:1,q:query.trim()})}>已手动分配</button>
          </div>
          <form onSubmit={e=>{e.preventDefault();if(!locked)show({page:1,q:query.trim()})}}>
            <input type="search" aria-label="搜索待核对订单" placeholder="订单编号、客户或签单人" value={query} maxLength={100} disabled={locked} onChange={e=>setQuery(e.target.value)}/>
            <button type="submit" className="secondary" disabled={locked}>搜索</button>
          </form>
        </div>
        {loading?<p role="status">正在读取订单…</p>:result&&<>
          {rows.length?<div className="table-scroll">
            <table>
              <thead><tr>
                <th><input type="checkbox" disabled={locked} aria-label="选择本页全部订单" checked={selected.length===rows.length} onChange={e=>setSelected(e.target.checked?rows.map(row=>row.id):[])}/></th>
                <th>订单编号 / 日期</th><th>类型</th><th>客户</th><th>签单人</th>{manual&&<th>当前手动归属</th>}
              </tr></thead>
              <tbody>{rows.map(row=><tr key={row.id} className={selected.includes(row.id)?'chosen':''}>
                <td><input type="checkbox" disabled={locked} aria-label={'选择订单 '+(row.orderNumber||row.id)} checked={selected.includes(row.id)}
                  onChange={e=>setSelected(e.target.checked?[...selected,row.id]:selected.filter(id=>id!==row.id))}/></td>
                <td>{row.orderNumber||row.id}<small>{String(row.created||'').slice(0,10)}</small></td>
                <td>{row.archiveOnly?'历史预收款（只读）':row.type||'—'}</td><td>{row.customer||'—'}</td><td>{row.owner||'—'}</td>
                {manual&&<td>{shops.get(row.shopId)||'未配置店铺（'+row.shopId+'）'}</td>}
              </tr>)}</tbody>
            </table>
          </div>:<p className="scope-review-empty">{request.q?'没有匹配的订单':manual?'暂无手动指定归属的订单':'暂无待分配订单'}</p>}
          <div className="scope-pagination">
            <span>共 {result.total} 笔 · 已选本页 {selected.length} 笔</span>
            <div>
              <button type="button" className="link-btn" disabled={locked||result.page<=1} onClick={()=>show({page:result.page-1})}>上一页</button>
              {result.page} / {pages}
              <button type="button" className="link-btn" disabled={locked||result.page>=pages} onClick={()=>show({page:result.page+1})}>下一页</button>
            </div>
          </div>
        </>}
      </div>
      {notice&&<p role="status" className="scope-review-success">{notice}</p>}
      {error&&<div role="alert" className="system-error">{error}
        {conflict?<button type="button" className="link-btn" onClick={reload}>刷新并重新核对</button>:
          !result&&<button type="button" className="link-btn" onClick={()=>show({})}>重新读取</button>}
      </div>}
      <div className="modal-footer">
        <div className="scope-review-target">
          <select disabled={locked} aria-label="指定归属店铺" value={target} onChange={e=>setTarget(e.target.value)}>
            <option value="">{shops.size?'请选择归属店铺':'请先在部门权限中配置店铺'}</option>
            {[...shops].map(([id,label])=><option key={id} value={id}>{label}</option>)}
            {manual&&<option value="remove">移除手动归属</option>}
          </select>
          {remove&&<small>移除后，订单将回到待分配列表。</small>}
        </div>
        <button type="button" className="secondary" disabled={busy} onClick={dismiss}>关闭</button>
        <button type="button" className="primary" disabled={!canSave} onClick={save}>{busy?'保存中…':remove?'确认移除归属':'保存订单归属'}</button>
      </div>
    </div>
  </DialogLayer>;
}
