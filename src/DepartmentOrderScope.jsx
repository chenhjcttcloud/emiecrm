import React,{useEffect,useRef,useState} from 'react';
import {changeShops,departmentDraft,readOrderScope,scopeWithDraft,shopEntry} from './departmentOrderScopeModel';
import './departmentOrderScope.css';

const unassigned = {id:'',name:'未分配部门'};
const environmentName = scope => scope.environment === 'production' ? '正式环境' : '沙箱环境';

export function OrderScopeBar({data,open,reload,Icon}) {
  const {orderScope:scope,scopeError,users,meta} = data;
  if (!scope) return <div className="system-error" role="alert">{scopeError || '订单权限读取失败'}
    <button type="button" className="link-btn" onClick={reload}>重新加载</button>
  </div>;
  return <section className="order-scope-bar" aria-label="订单数据权限">
    <div>
      <h2>订单数据权限 <span className={'state-pill '+(scope.enabled?'enabled':'disabled')}>{scope.enabled?'已启用':'未启用'}</span>
        <small>{environmentName(scope)}</small></h2>
      <p>{scope.enabled?'成员按授权店铺访问订单，未授权成员无权访问。':'当前沿用原权限。可先为各部门配置店铺和成员，再统一启用。'}
        {!meta.loginRequired&&' 免登录访问使用管理员权限。'}</p>
    </div>
    <div className="order-scope-actions">
      <button type="button" className="link-btn" onClick={()=>open(unassigned)}>未分配部门的成员（{users.filter(u=>!u.departmentId).length}）</button>
      <button type="button" className="secondary" onClick={()=>open({review:true})}>核对订单归属</button>
      <button type="button" className="secondary" onClick={()=>open({toggle:true})}>
        <Icon name="settings" size={15}/>{scope.enabled?'关闭订单权限限制':'启用订单权限限制'}
      </button>
    </div>
  </section>;
}

function ShopPicker({api,scope,departments,draft,update,Icon}) {
  const [catalog,setCatalog] = useState([]),[loading,setLoading] = useState(true),[error,setError] = useState('');
  const [query,setQuery] = useState(''),[attempt,setAttempt] = useState(0),[manual,setManual] = useState(false);
  const [id,setId] = useState(''),[name,setName] = useState(''),[invalid,setInvalid] = useState('');
  useEffect(()=>{
    let active = true;
    setLoading(true);setError('');
    api('system/order-scope/shops').then(rows=>{
      if (!active) return;
      const shops = rows.map(shop=>shopEntry(shop.id,shop.name));
      setCatalog(shops);
    }).catch(e=>{if (active) setError(e.message||'暂时无法读取聚水潭店铺')})
      .finally(()=>{if (active) setLoading(false)});
    return ()=>{active=false};
  },[api,attempt]);
  const occupied = new Map();
  for (const group of scope.departments) {
    if (group.departmentId === draft.departmentId) continue;
    const owner = departments.find(row=>row.id===group.departmentId)?.name||'其他部门';
    for (const shop of group.shops) occupied.set(shop.id,owner);
  }
  const {shops} = draft;
  const selected = new Set(shops.map(shop=>shop.id));
  const matches = catalog.filter(shop=>!selected.has(shop.id)
    && (shop.name+' '+shop.id).toLocaleLowerCase().includes(query.trim().toLocaleLowerCase()));
  function add(shop) {
    update(changeShops(draft,[...shops,shop]));
    setInvalid('');
  }
  function addManual() {
    try {
      const shop = shopEntry(id,name);
      if (selected.has(shop.id)) throw Error('本部门已选中这家店铺');
      if (occupied.has(shop.id)) throw Error('该店铺已归属'+occupied.get(shop.id));
      const current = catalog.find(row=>row.id===shop.id);
      if (current && current.name!==shop.name) throw Error('该编号对应的店铺为「'+current.name+'」，请核对名称');
      add(shop);setId('');setName('');setManual(false);
    } catch(e) {setInvalid(e.message)}
  }
  return <section className="scope-shops">
    <div className="scope-heading"><h3>部门店铺 <small>已选 {shops.length} 家</small></h3>
      <button type="button" className="link-btn" aria-expanded={manual} onClick={()=>setManual(!manual)}>{manual?'收起手动录入':'手动添加店铺'}</button>
    </div>
    <p>每家店铺只能归属一个部门。移除店铺会同时取消本部门成员对该店铺的授权。</p>
    {shops.length>0&&<div className="scope-tags">{shops.map(shop=><button type="button" key={shop.id}
      aria-label={'移除店铺 '+shop.name+' '+shop.id} onClick={()=>update(changeShops(draft,shops.filter(row=>row.id!==shop.id)))}>
      {shop.name}<small>{shop.id}</small><Icon name="close" size={14}/></button>)}</div>}
    {manual&&<div className="scope-manual">
      <input aria-label="店铺编号" placeholder="聚水潭店铺编号" inputMode="numeric" maxLength={19} value={id} onChange={e=>setId(e.target.value)}/>
      <input aria-label="店铺名称" placeholder="店铺名称" maxLength={191} value={name} onChange={e=>setName(e.target.value)}/>
      <button type="button" className="secondary" onClick={addManual}>添加到部门</button>
      {invalid&&<span role="alert">{invalid}</span>}
    </div>}
    <div className="scope-catalog">
      <div className="scope-search"><Icon name="search" size={15}/><input aria-label="搜索聚水潭店铺" placeholder="搜索聚水潭店铺名称或编号" value={query} onChange={e=>setQuery(e.target.value)}/></div>
      {loading?<p role="status">正在读取聚水潭店铺…</p>:error?<p role="alert">{error}，可手动添加店铺。<button type="button" className="link-btn" onClick={()=>setAttempt(n=>n+1)}>重试</button></p>:
        matches.length?<div className="scope-shop-options">{matches.map(shop=><button type="button" key={shop.id} onClick={()=>add(shop)} disabled={occupied.has(shop.id)}
          aria-label={'添加店铺 '+shop.name+' '+shop.id}>
          <span>{shop.name}<small>{shop.id}</small></span>
          {occupied.has(shop.id)?<small>归属{occupied.get(shop.id)}</small>:<Icon name="plus" size={15}/>}
        </button>)}</div>:<p>{query?'没有匹配的店铺':'暂无其他可选店铺'}</p>}
    </div>
  </section>;
}

function Members({draft,update}) {
  const {members,shops,departmentId} = draft;
  function change(member,mode,shopIds=[]) {
    update({...draft,members:members.map(row=>row===member?{...member,mode,shopIds}:row)});
  }
  return <section className="scope-members">
    <h3>成员订单权限 <small>{members.length} 人</small></h3>
    <p>新成员默认无权限。查看、编辑、收款等操作仍受角色权限控制。{!departmentId&&'未分配部门的成员仅可单独授予全公司范围。'}</p>
    {!members.length&&<p className="scope-empty">暂无成员，可在用户管理中分配部门。</p>}
    {members.map(member=>{
      const {user,mode,shopIds} = member;
      const admin = user.role==='管理员';
      return <div key={user.name} className="scope-member">
        <div><strong>{user.displayName}</strong>{user.status==='停用'&&<small>已停用</small>}
          <div className="scope-identity">{user.name} · {user.role}</div>
        </div>
        <select aria-label={user.displayName+' 的订单范围'} disabled={admin} value={mode} onChange={e=>change(member,e.target.value)}>
          <option value="none">无权限</option>
          {departmentId&&<><option value="selected">指定店铺</option><option value="department">本部门全部</option></>}
          <option value="company">全公司</option>
        </select>
        <div className="scope-grant">
          {mode==='selected'&&shops.map(shop=><label key={shop.id}>
            <input type="checkbox" aria-label={user.displayName+' 授权 '+shop.name+' '+shop.id}
              checked={shopIds.includes(shop.id)} onChange={e=>change(member,mode,e.target.checked?[...shopIds,shop.id]:shopIds.filter(id=>id!==shop.id))}/>
            <span>{shop.name}<small>{shop.id}</small></span>
          </label>)}
          {mode==='selected'&&!shops.length&&'请先添加部门店铺'}
          {mode==='department'&&('本部门 '+shops.length+' 家店铺，含后续新增店铺')}
          {mode==='none'&&'无法访问订单'}
          {mode==='company'&&(admin?'管理员固定为全公司':<span className="scope-caution">包括其他部门及归属不明的订单{user.role==='财务'&&'，财务还可查看及导出海外退税订单，申报权限仍由海外事业部管理'}</span>)}
        </div>
      </div>;
    })}
  </section>;
}

function ToggleNotice({data}) {
  const {orderScope:scope,users} = data;
  const active = users.filter(u=>u.role!=='管理员'&&u.status==='启用');
  const blocked = active.filter(u=>{
    const member = scope.members.find(row=>row.name===u.name&&row.departmentId===(u.departmentId||''));
    if (member?.mode==='company') return false;
    if (!member) return true;
    const shops = scope.departments.find(row=>row.departmentId===u.departmentId)?.shops;
    return !shops?.some(shop=>member?.mode==='department'||member?.shopIds.includes(shop.id));
  });
  return <div className="scope-toggle">
    {scope.enabled?<><h3>所有部门将同时解除限制</h3>
      <p>关闭后，成员可按原有角色权限访问其他店铺和部门的订单。已保存的店铺归属和成员授权会保留。</p></>:<>
      <h3>所有部门将同时启用限制</h3>
      <p>只有管理员和授权全公司的成员可访问归属不明的订单。全公司范围的财务可只读查看海外退税单，申报仍限海外事业部。</p>
      <p className="scope-caution">除管理员外，{active.length} 名启用成员中有 {blocked.length} 名没有可访问的店铺。新成员默认无权限。</p>
      {blocked.length>0&&<details><summary>查看未授权成员</summary><p>{blocked.map(u=>u.displayName+'（'+u.name+'）').join('、')}</p></details>}
    </>}
    {!data.meta.loginRequired&&<p className="scope-caution">当前允许免登录访问，免登录用户使用管理员权限。</p>}
  </div>;
}

export default function DepartmentOrderScope({target,data,api,Icon,DialogLayer,close,reload,saved}) {
  const scope = data.orderScope;
  const [draft,setDraft] = useState(()=>target.toggle?null:departmentDraft(scope,target.id,data.users));
  const [error,setError] = useState(''),[conflict,setConflict] = useState(false),[busy,setBusy] = useState(false);
  const saving = useRef(false);
  const title = target.toggle?(scope.enabled?'关闭订单权限限制':'启用订单权限限制'):target.name+' · 权限设置';
  function edit(next) {setDraft(next);setError('')}
  async function save() {
    if (saving.current||conflict) return;
    saving.current=true;setBusy(true);setError('');
    try {
      const body = target.toggle?{...scope,enabled:!scope.enabled}:scopeWithDraft(scope,draft);
      saved(readOrderScope(await api('system/order-scope',body)));
    } catch(e) {
      if (e.status===409) {
        setConflict(true);setError('配置或人员资料已变更。已保留本次选择，请核对后重新加载。');
      } else setError(e.message||'权限保存失败，请重试');
    } finally {saving.current=false;setBusy(false)}
  }
  const dismiss = ()=>{if (!saving.current) close()};
  return <DialogLayer open onClose={dismiss} label={title}>
    <div className={'modal order-scope-modal'+(target.toggle?' scope-confirm':'')}>
      <div className="modal-title"><h2>{title}</h2><button type="button" aria-label="关闭权限设置" onClick={dismiss} disabled={busy}><Icon name="close"/></button></div>
      <div className="modal-body">
        <div className="scope-context">{environmentName(scope)} · {scope.enabled?'订单权限限制已启用，保存后生效':'当前未启用限制，保存后可在部门管理统一启用'}</div>
        {target.toggle?<ToggleNotice data={data}/>:<fieldset disabled={busy||conflict}>
          {target.id&&<ShopPicker api={api} scope={scope} departments={data.departments} draft={draft} update={edit} Icon={Icon}/>}
          <Members draft={draft} update={edit}/>
        </fieldset>}
      </div>
      {error&&<div role="alert" className="system-error">{error}{conflict&&<button type="button" className="link-btn" onClick={()=>{close();reload()}}>放弃草稿并重新加载</button>}</div>}
      <div className="modal-footer"><button type="button" className="secondary" disabled={busy} onClick={dismiss}>取消</button>
        <button type="button" className="primary" disabled={busy||conflict} onClick={save}>
          {busy?'保存中…':target.toggle?(scope.enabled?'确认关闭':'确认启用'):'保存权限'}
        </button>
      </div>
    </div>
  </DialogLayer>;
}
