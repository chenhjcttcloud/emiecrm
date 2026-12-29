import React,{useEffect,useRef,useState} from 'react';
import './workspace.css';
import PersonViewSwitcher from './PersonViewSwitcher';

export default function WorkspaceShell({user,onLogout,page,go,Icon,mainArea,children}){
  const permissions=user.permissions;
  const canTargets=permissions.includes('dashboard.targets.manage');
  const canPersonnelTargets=permissions.includes('business.read');
  const targets=['targets-company','targets-personnel'].includes(page);
  const dashboard=page==='dashboard-sales'||targets;
  const system=page.startsWith('sys-');
  const orders=['sales-orders','order-items','orders'].includes(page);
  const payments=['advance','receipt-orders'].includes(page);
  const[dashboardExpanded,setDashboardExpanded]=useState(dashboard);
  const[systemExpanded,setSystemExpanded]=useState(system);
  const[paymentsExpanded,setPaymentsExpanded]=useState(payments);
  const localArea=useRef(null),area=mainArea||localArea;
  useEffect(()=>{
    if(dashboard)setDashboardExpanded(true);
    if(system)setSystemExpanded(true);
    if(payments)setPaymentsExpanded(true);
    area.current?.scrollTo({top:0,left:0,behavior:'instant'});
  },[page]);
  const caret=expanded=><span className="nav-caret"><Icon name="chevron" style={{transform:expanded?'rotate(180deg)':undefined}}/></span>;
  return <div className="app"><header className="topbar">
    <div className="brand"><span className="brand-mark"><Icon name="layers" size={22}/></span><span>亿觅 CRM</span></div>
    <div className="header-end">
      {!user.viewingAs&&<span className="current-user"><span className="status-dot"/><span title={user.displayName||user.name}>{user.displayName||user.name}</span></span>}
      <PersonViewSwitcher user={user} Icon={Icon}/>
      <button type="button" className="logout-button" aria-label="退出登录" onClick={onLogout}><Icon name="logout" size={16}/>退出登录</button></div>
  </header><div className="shell"><nav className="sidebar" aria-label="主导航">
    <div className="workspace-module">
      <div className="nav-section-label">经营分析</div>
      <button type="button" title="经营看板" aria-expanded={dashboardExpanded} className={'nav-item '+(dashboard?'active-parent':'')} onClick={()=>{setDashboardExpanded(!dashboardExpanded);if(!dashboardExpanded)go('dashboard-sales')}}><Icon name="chart"/><span>经营看板</span>{caret(dashboardExpanded)}</button>
      {dashboardExpanded&&<div className="nav-sub">
        <button type="button" aria-current={page==='dashboard-sales'?'page':undefined} className={page==='dashboard-sales'?'active':''} onClick={()=>go('dashboard-sales')}>销售看板</button>
        {(canTargets||canPersonnelTargets)&&<button type="button" aria-current={targets?'page':undefined} className={targets?'active':''} onClick={()=>go(targets?page:canTargets?'targets-company':'targets-personnel')}>业绩目标</button>}
      </div>}
    </div>
    {['business.read','order.read','order.items.read','payment.read'].some(key=>permissions.includes(key))&&<div className="nav-section-label">业务管理</div>}
    {(permissions.includes('business.read')||permissions.includes('order.read'))?<>
      <button type="button" title="订单管理" aria-current={orders?'page':undefined} className={'nav-item '+(orders?'active':'')} onClick={()=>go(orders?page:'sales-orders')}><Icon name="orders"/><span>订单管理</span></button>
    </>:permissions.includes('order.items.read')&&<button type="button" className={'nav-item '+(orders?'active':'')} onClick={()=>go('order-items')}><Icon name="orders"/><span>产品明细</span></button>}
    {!permissions.includes('business.read')&&permissions.includes('payment.read')&&
      <button type="button" aria-current={payments?'page':undefined} className={'nav-item '+(payments?'active':'')} onClick={()=>go('receipt-orders')}><Icon name="cash"/><span>收款管理</span></button>}
    {permissions.includes('business.read')&&<>
      <button type="button" title="收款管理" aria-expanded={paymentsExpanded} className={'nav-item '+(payments?'active-parent':'')} onClick={()=>setPaymentsExpanded(!paymentsExpanded)}><Icon name="cash"/><span>收款管理</span>{caret(paymentsExpanded)}</button>
      {paymentsExpanded&&<div className="nav-sub">{[['advance','预收款'],['receipt-orders','收款']].map(([key,label])=><button type="button" key={key} aria-current={page===key?'page':undefined} className={page===key?'active':''} onClick={()=>go(key)}>{label}</button>)}</div>}
      <button type="button" title="客户管理" className={'nav-item '+(page==='customers'?'active':'')} onClick={()=>go('customers')}><Icon name="customers"/><span>客户管理</span></button>
      <button type="button" title="产品管理" className={'nav-item '+(page==='products'?'active':'')} onClick={()=>go('products')}><Icon name="products"/><span>产品管理</span></button>
      {!user.shopRestricted&&<button type="button" title="历史数据" aria-current={page==='legacy-history'?'page':undefined} className={'nav-item '+(page==='legacy-history'?'active':'')} onClick={()=>go('legacy-history')}><Icon name="clock"/><span>历史数据</span></button>}
    </>}
    {permissions.includes('retail.read')&&<>
      <div className="nav-section-label">零售业务</div>
      <button type="button" title="零售管理" aria-current={page==='retail'?'page':undefined} className={'nav-item '+(page==='retail'?'active':'')} onClick={()=>go('retail')}>
        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.65" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true" className="ui-icon"><path d="M4 10v11h16V10M3 8l2-5h14l2 5a3 3 0 0 1-6 0 3 3 0 0 1-6 0 3 3 0 0 1-6 0ZM9 8l1-5m5 5-1-5M9 21v-6h6v6"/></svg>
        <span>零售管理</span>
      </button>
    </>}
    {permissions.includes('system.manage')&&<>
      <div className="nav-section-label system-section-label">系统设置</div>
      <button type="button" title="系统管理" aria-expanded={systemExpanded} className={'nav-item '+(system?'active-parent':'')} onClick={()=>{setSystemExpanded(!systemExpanded);if(!systemExpanded)go('sys-users')}}><Icon name="settings"/><span>系统管理</span>{caret(systemExpanded)}</button>
      {systemExpanded&&<div className="nav-sub">{[['sys-users','用户管理'],['sys-roles','角色权限'],['sys-departments','部门管理'],['sys-audit','操作日志'],['sys-payment-methods','收款方式'],['sys-backup','数据备份']].map(([key,label])=><button type="button" className={page===key?'active':''} key={key} onClick={()=>go(key)}>{label}</button>)}</div>}
    </>}
  </nav><main className="main" ref={area}>{children}</main></div></div>;
}
