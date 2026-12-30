import {csvCell} from './csv';
import FileDropZone from './FileDropZone';
import ReceiptVoucherUpload from './ReceiptVoucherUpload';
import PrepaymentPaymentDetails from './PrepaymentPaymentDetails';
import {canonicalPrepaymentPaymentDetails,prepaymentDetailsForDraft,prepaymentPaymentDetailsForDisplay} from './prepaymentPaymentDetailsModel';
import {privateVoucherUrl} from './receiptVoucherModel';
import {enabledPaymentMethodNames} from './paymentMethodModel';
import {ApprovalFlow,ApprovalFormFields,ApprovalStatus,OrderListApprovalStatus,useFeishuApprovals} from './FeishuOrderApproval';
import {approvalDetails,approvalDraftValues,approvalLabels,approvalLocksOrder,approvalResultMessage,approvalSettings,approvalInstanceUrl,canCancelApprovedOrder,canCancelOrder,canDeleteOrder,canSubmitApproval,creditPushView,orderReworkView,isApprovalOrder,isSalesApprovalOrder,isCreditSalesOrder,isSettlementApprovalOrder,submissionProblem,visibleBusinessOrders,activeBusinessOrders,orderExecutionView,orderListApprovalStatus} from './feishuApprovalModel';
import React,{useState,useEffect,useRef,useMemo,useCallback} from 'react';
import AuthBoundary from './AuthBoundary';
import {api,apiCacheScope,workspaceIdentity,preferenceAccount,uploadImage,uploadCustomerFile} from './authApi';
import CustomerImportDialog from './CustomerImportDialog';
import CustomerExternalLinks,{externalLinkLabel} from './CustomerExternalLinks';
import {customerExportCsv} from './customerExport';
import LegacyCustomerSource,{LegacyCustomerNote} from './LegacyCustomerSource';
import {customerFieldRequired,firstMissingCustomerField,isLegacyCustomer} from './legacyCustomerModel';
import useDatabase from './useDatabase';
import {captureBusinessForm,replaceBusinessFormRecord} from './businessFormSnapshot';
import {editorViewData,buildOrderEditorCommand,frozenAttemptOrder,validateEditorResult,mergeOrderEditorDraft} from './orderEditorModel';
import {createEntryCache,readEditorContext,readEditorRequest,recipientFields} from './orderEditorApi';
import OrderEditorConflict,{changedEditorReferences} from './OrderEditorConflict';
import {recordId} from './recordId';
import {reserveOrderNumber,orderNumber,orderNumberForId} from './orderNumber';
import BusinessImage from './BusinessImage';
import JushuitanProducts,{matchesProductPrefix} from './JushuitanProducts';
import ShipmentDialog,{useJushuitan,shipmentLabel,shipmentProgressLabel} from './JushuitanOrders';
import JushuitanDocuments from './JushuitanDocuments';
import JushuitanSettlement from './JushuitanSettlement';
import {customerOptions} from './customerOptions';
import {orderAmounts,orderTotal,moneyCents} from './orderMoney';
import Pagination from './Pagination';
import{createRoot}from'react-dom/client';
import './styles.css';
import SystemManagement from './SystemManagement';
import OrderChangeLog from './OrderChangeLog';
import OrderRevisions from './OrderRevisions';
import OrderEditRequest from './OrderEditRequest';
import ReceiptOrders from './ReceiptOrders';
import {useReceiptApprovals} from './ReceiptApprovals';
import {receiptApprovalLabels,reservedReceiptOrderIds} from './receiptApprovalModel';
import PaymentMethods from './PaymentMethods';
import SalesDashboard from './SalesDashboard';
import RetailWorkspace from './RetailWorkspace';
import TargetWorkspace from './TargetWorkspace';
import WorkspaceShell from './WorkspaceShell';
import PersonViewSwitcher from './PersonViewSwitcher';
import SalesItems from './SalesItems';
import OrderExport from './OrderExport';
import ReceiptLedger from './ReceiptLedger';
import OrderViewTabs from './OrderViewTabs';
import {dashboardMoney,sumDashboardMoney} from './dashboardModel';
import {salesOrderFinance} from './salesModel';
import './salesOrders.css';
import OrderFilters from './OrderFilters.jsx';
import CustomerFilters from './CustomerFilters.jsx';
import {emptyCustomerFilters} from './customerFilterLogic';
import usePageNavigation from './usePageNavigation';
import BulkProductPicker from './BulkProductPicker';
import {addOrderProducts} from './orderItems';
import {emptyOrderFilters} from './orderFilterLogic';
import {createBusinessListQuery} from './businessListQuery';
import useOrderList from './useOrderList';
import {defaultOrderPageSize,orderPageSizes,savedOrderPageSize,orderCreatedTime,orderListQuery,mergeOrderListShipments} from './orderListModel';
import {notesChangeRows,OrderNotesApproval,useNotesApproval} from './OrderNotesApproval';
import {ChangeRows,useChangeApprovalPreview} from './ChangeApprovalPreview';
import OrderDetails,{OrderListAmount} from './OrderDetails';
import LegacyHistory from './LegacyHistory';
import {LegacyPrepaymentDetail,LegacyPrepaymentRow,useLegacyPrepayments} from './LegacyPrepayments';
import {missingLegacyPaymentLines,prepaymentList,prepaymentSummary,prepaymentCsv} from './legacyPrepaymentModel';
import LegacyOrderSource,{LegacyOrderTag} from './LegacyOrderSource';
import {isCompletedLegacyOrder,isLegacyOrder,legacyWorkflowLabel} from './legacyHistoryModel';
import OrderActionMenu from './OrderActionMenu';
import OrderSelect from './OrderSelect';
import OrderWarehousePicker from './OrderWarehousePicker';
import {useWarehouseProducts,WarehouseProductStatus} from './WarehouseProducts';
import {TaxTransferStatus,TaxTransferSummary,useTaxTransfers} from './TaxTransfers';
import {isTaxDeclarationOrder,taxApprovalDraft,taxTransferLocked,taxTransferView,taxWarehouse} from './taxTransferModel';
const owners=[];
const stamp=()=>new Date().toLocaleString('sv-SE',{timeZone:'Asia/Shanghai'});
const money=n=>'¥ '+Number(n).toLocaleString('zh-CN',{minimumFractionDigits:2,maximumFractionDigits:2});
const prepaymentMethodNote=order=>{if(missingLegacyPaymentLines(order))return order.method||'';const rows=prepaymentPaymentDetailsForDisplay(order);return rows.length+'笔 · '+[...new Set(rows.map(row=>row.method).filter(Boolean))].join('、')};
function Icon({name,size=18,...props}){
const paths={chart:'M4 3v18h17 M8 16v-5 M13 16V7 M18 16v-8',logout:'M9 4H4v16h5 M14 8l4 4-4 4 M8 12h12',orders:'M8 3h8v4H8z M6 5H4v16h16V5h-2 M8 12h8 M8 16h5',cash:'M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18 M12 7v10 M15 9h-4a2 2 0 0 0 0 4h2a2 2 0 0 1 0 4H9',customers:'M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2 M9 3a4 4 0 1 0 0 8 4 4 0 0 0 0-8 M17 4a4 4 0 0 1 0 8 M22 21v-2a4 4 0 0 0-3-3.87',products:'M3 7l9-4 9 4v10l-9 4-9-4V7 M3 7l9 4 9-4 M12 11v10 M7 5l10 4',search:'M11 3a8 8 0 1 0 0 16 8 8 0 0 0 0-16 M17 17l4 4',filter:'M4 5h16l-6 7v7l-4 2v-9L4 5',sort:'M8 3v18 M4 7l4-4 4 4 M16 21V3 M12 17l4 4 4-4',sortDesc:'M3 5h10 M3 10h7 M3 15h4 M17 4v16 M13 16l4 4 4-4',sortAsc:'M3 5h4 M3 10h7 M3 15h10 M17 20V4 M13 8l4-4 4 4',export:'M12 3v12 M8 11l4 4 4-4 M4 15v6h16v-6',settings:'M4 7h16 M4 17h16 M8 4v6 M16 14v6',plus:'M12 5v14 M5 12h14',edit:'M15 5l4 4 M4 20l4-1L21 6a2.8 2.8 0 0 0-4-4L4 15l-1 6z',chevron:'M8 10l4 4 4-4',close:'M6 6l12 12 M6 18L18 6',upload:'M12 16V3 M7 8l5-5 5 5 M4 15v6h16v-6',check:'M5 12l4 4L19 6',layers:'M3 7l9-4 9 4-9 4-9-4 M3 12l9 4 9-4 M3 17l9 4 9-4',clock:'M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18 M12 7v5l3 2',arrow:'M5 12h14 M14 7l5 5-5 5',image:'M3 3h18v18H3z M3 16l5-5 4 4 3-3 6 6 M15 7h.01'};
return <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.65" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true" className="ui-icon" {...props}><path d={paths[name]||paths.products}/></svg>}
function Badge({children,tone='blue'}){return <span className={'badge badge-'+tone}>{children}</span>}
function Person({name=''}){return <span className="person"><span className="avatar" style={{background:['#9b91c3','#c8ac83','#87a7b8','#b1a28f'][Math.max(0,[...name].reduce((sum,c)=>sum+c.charCodeAt(0),0))%4]}}>{name.slice(-2)}</span>{name}</span>}
function OwnerBadge({name=''}){
const palette=[['#e9efff','#3457b1','#cbd8ff'],['#e4f5f1','#217760','#bde5d9'],['#f0eaff','#7150aa','#ded0fa'],['#fff0df','#985b1b','#f3d8b9'],['#fde9ef','#a64565','#f6cbd8'],['#e2f3fc','#286c94','#bedff2'],['#eef3dd','#5e7529','#d7e4b2'],['#fcebe4','#9e563c','#f0d1c3']];
const hash=[...name].reduce((sum,char)=>sum*31+char.codePointAt(0),0)>>>0;
const[background,color,borderColor]=palette[hash%palette.length];
return <span className="owner-name-badge" title={name||'未分配'} aria-label={'负责人：'+(name||'未分配')} style={{background,color,borderColor}}>{name||'未分配'}</span>;
}
function DialogLayer({open,onClose,children,kind='modal',label}){
  const [present,setPresent]=useState(open);
  const content=useRef(children), close=useRef(onClose), layer=useRef(null);
  if(open)content.current=children;
  close.current=onClose;
  useEffect(()=>{if(open){setPresent(true);return}const timer=setTimeout(()=>setPresent(false),180);return()=>clearTimeout(timer)},[open]);
  useEffect(()=>{
    if(!open&&!present)return;
    const previous=document.activeElement,overflow=document.body.style.overflow;
    document.body.style.overflow='hidden';
    const focusable=()=>[...layer.current.querySelectorAll('button,input,select,textarea,a[href],[tabindex]')].filter(el=>!el.disabled&&el.tabIndex>=0&&el.getClientRects().length);
    const frame=requestAnimationFrame(()=>layer.current?.focus({preventScroll:true}));
    const keydown=e=>{if(layer.current!==[...document.querySelectorAll('.dialog-layer.is-open')].at(-1))return;if(e.key==='Escape'){e.preventDefault();close.current();return}if(e.key==='Tab'){const list=focusable();if(!list.length){e.preventDefault();return}const first=list[0],last=list.at(-1);if(e.shiftKey&&(document.activeElement===first||document.activeElement===layer.current)){e.preventDefault();last.focus()}else if(!e.shiftKey&&(document.activeElement===last||document.activeElement===layer.current)){e.preventDefault();first.focus()}}};
    document.addEventListener('keydown',keydown);
    return()=>{cancelAnimationFrame(frame);document.body.style.overflow=overflow;document.removeEventListener('keydown',keydown);if(previous?.isConnected)previous.focus({preventScroll:true})};
  },[open||present]);
  if(!open&&!present)return null;
  return <div ref={layer} tabIndex={-1} role="dialog" aria-modal="true" aria-label={label||(kind==='drawer'?'订单与收款表单':'记录表单')} className={'overlay dialog-layer '+(open?'is-open':'is-closing')+' dialog-'+kind} onMouseDown={e=>{if(e.target===e.currentTarget&&open)close.current()}}>{content.current}</div>;
}
function OrderHeading({view,onViewChange,disabled,orderOnly=false,showTabs=!orderOnly}){
 return <div className="page-heading order-heading">
  <div><h1>订单管理</h1><p>{orderOnly?'只读 · 可查看和导出授权范围内的订单。':'集中查看销售订单、产品及当前回款进度。'}</p></div>
  {showTabs&&<OrderViewTabs view={view} onViewChange={onViewChange} disabled={disabled}/>}
 </div>;
}
function App({user,onLogout}){
 const[page,setPage]=usePageNavigation(user.permissions);
 const businessRead=user.permissions.includes('business.read');
 const canOpenOrders=businessRead||user.permissions.includes('order.read');
 const fullBusinessPage=businessRead&&['advance','receipt-orders','customers','products'].includes(page);
 const database=useDatabase(!user.viewingAs&&user.permissions.includes('business.write'),{deferInitialRead:!fullBusinessPage});
 const orderTabFocus=useRef(null);
 const[orderIntent,setOrderIntent]=useState(null);
 const[salesTargetMonth,setSalesTargetMonth]=useState(null);
 useEffect(()=>{if(page!=='targets-personnel')setSalesTargetMonth(null)},[page]);
 useEffect(()=>{
  if(orderTabFocus.current)document.getElementById('order-view-'+orderTabFocus.current)?.focus();
  orderTabFocus.current=null;
 },[page]);
 const changeOrderTab=view=>{orderTabFocus.current=view;setPage(view==='items'?'order-items':'sales-orders')};
 const openSalesTargets=month=>{setSalesTargetMonth(month||null);setPage('targets-personnel')};
 const openSalesOrder=id=>{setOrderIntent({id,key:Date.now()});setPage('sales-orders')};
 if(!page)return <main className="login-screen"><section className="auth-card"><h1>暂无可访问的模块</h1><p>请联系管理员配置角色权限。</p><PersonViewSwitcher user={user} Icon={Icon}/><button type="button" className="secondary" onClick={onLogout}>退出登录</button></section></main>;
 if(page==='retail')return <WorkspaceShell user={user} onLogout={onLogout} page={page} go={setPage} Icon={Icon}>
   <RetailWorkspace api={api} user={user} Icon={Icon} DialogLayer={DialogLayer}/>
 </WorkspaceShell>;
 if(page==='receipt-orders'&&!businessRead)return <WorkspaceShell user={user} onLogout={onLogout} page={page} go={setPage} Icon={Icon}>
   <div className="page-heading"><div><h1>收款管理</h1><p>只读 · 查看和导出授权范围内的收款流水。</p></div></div>
   <ReceiptLedger api={api} Icon={Icon} DialogLayer={DialogLayer} onOpenOrder={canOpenOrders?openSalesOrder:undefined}/>
 </WorkspaceShell>;
 if(page==='order-items')return <WorkspaceShell user={user} onLogout={onLogout} page={page} go={setPage} Icon={Icon}>
   {canOpenOrders?<OrderHeading view="items" orderOnly={!businessRead} showTabs onViewChange={changeOrderTab}/>:<div className="page-heading"><h1>产品明细</h1></div>}
   {canOpenOrders&&<section hidden role="tabpanel" id="order-panel-list" aria-labelledby="order-view-list"/>}
   <section className="order-view-panel" role={canOpenOrders?"tabpanel":undefined} id="order-panel-items" aria-labelledby={canOpenOrders?"order-view-items":undefined} tabIndex={0}>
     <SalesItems embedded allowCosts={businessRead} orders={database[0].orders} api={api} Icon={Icon} DialogLayer={DialogLayer} revision={database[0].revision} onOpenOrder={canOpenOrders?openSalesOrder:undefined}/>
   </section>
 </WorkspaceShell>;
 if(page==='legacy-history')return <WorkspaceShell user={user} onLogout={onLogout} page={page} go={setPage} Icon={Icon}>{user.shopRestricted?<p className="system-info">历史原始档案需要全公司订单权限，可在订单管理查看获授权的历史订单。</p>:<LegacyHistory api={api} Icon={Icon}/>}</WorkspaceShell>;
 if(page.startsWith('dashboard-')||page.startsWith('sys-')||['targets-company','targets-personnel'].includes(page))return <WorkspaceShell user={user} onLogout={onLogout} page={page} go={setPage} Icon={Icon}>
   {['targets-company','targets-personnel'].includes(page)?<TargetWorkspace api={api} Icon={Icon} DialogLayer={DialogLayer} user={user} view={page==='targets-company'?'company':'personnel'} initialMonth={salesTargetMonth} onPersonnelMonth={openSalesTargets} onViewChange={view=>setPage(view==='company'?'targets-company':'targets-personnel')}/>:page==='dashboard-sales'?<SalesDashboard divisionsOnly={!user.permissions.includes('dashboard.read')} account={preferenceAccount(user)} viewerName={user.displayName||user.name} orderScopeRevision={user.orderScopeRevision} shopRestricted={user.shopRestricted} api={api} Icon={Icon} DialogLayer={DialogLayer} canManageTargets={user.permissions.includes('dashboard.targets.manage')} onManageTargets={()=>setPage('targets-company')} onSalesTargets={user.permissions.includes('business.read')?openSalesTargets:undefined}/>:page==='sys-payment-methods'?<PaymentMethods api={api} Icon={Icon} DialogLayer={DialogLayer}/>:<SystemManagement page={page} api={api} Icon={Icon} DialogLayer={DialogLayer}/>}
 </WorkspaceShell>;
 return <BusinessApp database={database} onChangeOrderView={changeOrderTab} user={user} onLogout={onLogout} page={['sales-orders','order-items'].includes(page)?'orders':page==='receipt-orders'?'receipts':page} navigationPage={page} salesMode={page==='sales-orders'||page==='order-items'} setPage={setPage} orderIntent={orderIntent} onOrderIntentHandled={()=>setOrderIntent(null)} onOpenSalesOrder={openSalesOrder}/>;
}
const emptyEntry={customers:[],products:[],orders:[]};
function BusinessApp({database,onChangeOrderView,user,onLogout,page,setPage,navigationPage=page,salesMode=false,orderIntent,onOrderIntentHandled,onOpenSalesOrder}){const pagedOrders=navigationPage==='sales-orders';const[customerFilters,setCustomerFilters]=useState(emptyCustomerFilters);const[bulkProducts,setBulkProducts]=useState(false);const[orderFilters,setOrderFilters]=useState(emptyOrderFilters);const[db,save,setDatabase,loading,loadError,retryLoad,refreshData,refreshing,refreshError,fullLoaded,markDatabaseStale,ensureFreshData]=database;const[query,search]=useState('');const[filter,setFilter]=useState('');const[sort,setSort]=useState(false);const[modal,setModal]=useState(null);const[draft,setDraft]=useState({});const[message,notify]=useState('');const[showFilter,toggleFilter]=useState(false);
const orderOnly=!user.permissions.includes('business.read');
const showOrderTabs=!orderOnly||user.permissions.includes('order.items.read');
const[inquiry,setInquiry]=useState(null);
const[detailsOrder,setDetailsOrder]=useState(null);
const[editingApproved,setEditingApproved]=useState(false);
const[focusChange,setFocusChange]=useState(false);
const[editorContext,setEditorContext]=useState(null),[editorConflict,setEditorConflict]=useState(null),[editorReloading,setEditorReloading]=useState(false);
const editorRef=useRef(null),editorBase=useRef(null),editorTarget=useRef(null),editorTicket=useRef(0),editorController=useRef(null);
const setEditor=value=>{editorRef.current=value;setEditorContext(value)};
useEffect(()=>()=>{editorTicket.current++;editorController.current?.abort();openingRequest.current=false},[navigationPage]);
const[revisionFooter,setRevisionFooter]=useState(null);
const[revisionEdit,setRevisionEdit]=useState(null);const[revisionWorking,setRevisionWorking]=useState(false);const[revisionCapabilityData,setRevisionCapabilityData]=useState(null);
const listedOrders=useMemo(()=>visibleBusinessOrders(db.orders),[db.orders]);const activeOrders=useMemo(()=>activeBusinessOrders(db.orders),[db.orders]);
const[jstOrder,setJstOrder]=useState(null);const[documentOrder,setDocumentOrder]=useState(null);const[settlementOpen,setSettlementOpen]=useState(false);
const needsShipments=page!=='customers'&&page!=='products';
const fullJst=useJushuitan(api,pagedOrders&&!fullLoaded?null:db.revision,needsShipments);
const[customerImportOpen,setCustomerImportOpen]=useState(false);
const[receiptEntry,setReceiptEntry]=useState(false);const[receiptAttempt,setReceiptAttempt]=useState(null);const[salesOrderType,setSalesOrderType]=useState(orderOnly||user.role==='财务'?'all':'销售订单');const handledOrderIntent=useRef(null);
const [cancelTarget,setCancelTarget]=useState(null);
const [cancelBusy,setCancelBusy]=useState(false);
const[submitting,setSubmitting]=useState(false);const[submitError,setSubmitError]=useState('');const[unconfirmed,setUnconfirmed]=useState(false);const submittingRequest=useRef(false);const approvalAttempt=useRef(null);const orderNumberReservation=useRef(null);
const[uploading,setUploading]=useState(false);const[listPage,setListPage]=useState(1);
const[opening,setOpening]=useState(false);const[openingTarget,setOpeningTarget]=useState('');const openingRequest=useRef(false);const dialogActive=useRef(false);const formSnapshot=useRef(null);const activePage=useRef(navigationPage);activePage.current=navigationPage;
const[tablePageSize,setTablePageSize]=useState(20);
const[customerPageSize,setCustomerPageSize]=useState(50);
const orderPageSizeKey='crm-order-page-size:'+encodeURIComponent(preferenceAccount(user));
const[orderPageSize,setOrderPageSize]=useState(()=>{
 try{return savedOrderPageSize(JSON.parse(localStorage.getItem(orderPageSizeKey)))}catch{return defaultOrderPageSize}
});
useEffect(()=>{try{localStorage.setItem(orderPageSizeKey,JSON.stringify({pageSize:orderPageSize}))}catch{}},[orderPageSizeKey,orderPageSize]);
const isCustomerPage=page==='customers';
const pageSize=isCustomerPage?customerPageSize:pagedOrders?orderPageSize:tablePageSize;
const setPageSize=value=>{
 if(isCustomerPage)setCustomerPageSize(value);else if(pagedOrders)setOrderPageSize(value);else setTablePageSize(value);
 setListPage(1);
};
const [orderDescending,setOrderDescending]=useState(true);
const orderListParams={query,type:salesOrderType,filters:orderFilters,sort:orderDescending};
const orderList=useOrderList(api,pagedOrders,{...orderListParams,page:listPage,pageSize});
const orderListBusy=pagedOrders&&(orderList.loading||orderList.refreshing);
const entryCache=useMemo(()=>createEntryCache(api,apiCacheScope),[navigationPage,user.name,user.canDeclareOverseasTax]);
// The list can still show its previous page while a newer full snapshot is available.
const entryRevision=pagedOrders&&orderList.data?.revision!=null?Math.max(orderList.data.revision,db.revision??0):db.revision;
const canPrepareEntry=!orderOnly&&(pagedOrders?Boolean(orderList.data):page==='advance'&&fullLoaded)&&user.permissions.includes('business.write');
const [entryError,setEntryError]=useState('');
const waitingForEntry=(modal==='order'||settlementOpen)&&!editorContext;
useEffect(()=>()=>entryCache.clear(),[entryCache]);
useEffect(()=>{
 if(!canPrepareEntry||entryRevision==null||dialogActive.current||document.visibilityState==='hidden')return;
 // Prepare only after the list has loaded. A click joins this same request.
 void entryCache.read(entryRevision).catch(()=>{});
},[entryCache,canPrepareEntry,entryRevision]);
const shipmentRecords=useMemo(()=>pagedOrders?mergeOrderListShipments(fullJst.records,orderList.data?.shipments):fullJst.records,[pagedOrders,fullJst.records,orderList.data?.shipments]);
const editorShipment=editorContext?.order?{...shipmentRecords,[editorContext.order.id]:editorContext.shipment}:null;
const jst={...fullJst,records:editorShipment||(dialogActive.current?fullJst.records:shipmentRecords),update:record=>{fullJst.update(record);if(pagedOrders)void orderList.refresh({afterInflight:true})}};
const refreshVisibleData=useCallback(options=>{
 if(editorRef.current||waitingForEntry)return pagedOrders?orderList.refresh(options):Promise.resolve(editorRef.current);
 if(!pagedOrders)return refreshData(options);
 const list=orderList.refresh(options);
 if(!dialogActive.current||editorRef.current)return list;
 return Promise.all([list,refreshData(options)]).then(([rows,state])=>rows&&state?state:null);
},[pagedOrders,orderList.refresh,refreshData,waitingForEntry]);
// Entering the list already starts a fresh read. Only queue another if the snapshot changes while it is open.
const previousListRevision=useRef(null);
useEffect(()=>{
 const previous=previousListRevision.current;
 previousListRevision.current=pagedOrders?{loaded:fullLoaded,revision:db.revision}:null;
 if(pagedOrders&&fullLoaded&&previous&&(!previous.loaded||previous.revision!==db.revision))
  void orderList.refresh({afterInflight:true});
},[pagedOrders,fullLoaded,db.revision,orderList.refresh]);
const approvals=useFeishuApprovals(api,user.permissions.includes('business.read'),setDatabase,refreshVisibleData);
const receiptApprovals=useReceiptApprovals(api,user.permissions.includes('business.read'),setDatabase,refreshVisibleData);
const canDeclareOverseasTax=user.canDeclareOverseasTax===true;
const canViewOverseasTax=canDeclareOverseasTax||user.canViewOverseasTax===true;
const taxTransfers=useTaxTransfers(api,canDeclareOverseasTax&&user.permissions.includes('business.read'),setDatabase,refreshVisibleData);
const canRegisterReceipt=['business.read','business.write','payment.write'].every(permission=>user.permissions.includes(permission));
const receiptReservations=useMemo(()=>reservedReceiptOrderIds(receiptApprovals.rows,receiptApprovals.blockedOrderIds),[receiptApprovals.rows,receiptApprovals.blockedOrderIds]);
useEffect(()=>{if(receiptAttempt&&receiptApprovals.rows.some(row=>row.id===receiptAttempt.requestId||row.requestId===receiptAttempt.requestId))setReceiptAttempt(null)},[receiptAttempt,receiptApprovals.rows]);
const formApprovals=editorContext?.order?{...approvals,records:{...approvals.records,[editorContext.order.id]:editorContext.approval}}:approvals;
const draftApprovalRecord=formApprovals.records[draft.id];
const draftTaxTransfer=editorContext?.order&&editorContext.order.id===draft.id?editorContext.taxTransfer:taxTransfers.records[draft.id];
const taxOrder=isTaxDeclarationOrder(draft);
const salesAmounts=modal==='order'&&isCreditSalesOrder(draft)?orderAmounts(draft.items,draft.freight):null;
const taxLocked=modal==='order'&&taxTransferLocked(draft,draftTaxTransfer);
const pendingTaxLocked=modal==='order'&&taxOrder&&draft.status==='审批中'&&(!draftApprovalRecord||approvalLocksOrder(draftApprovalRecord));
const formApprovalConfig=approvals.config;
const orderLocked=modal==='order'&&(taxLocked||pendingTaxLocked||['已批准','已取消'].includes(draft.status)||approvalLocksOrder(draftApprovalRecord)||unconfirmed);
const needsNotesApproval=modal==='order'&&draft.status==='已批准'&&!taxOrder&&!isCompletedLegacyOrder(draft)&&draft.source!=='jushuitan-settlement';
const notesApproval=useNotesApproval(api,needsNotesApproval?draft.id:null);
const notesBlocked=needsNotesApproval&&!notesApproval.canSubmit&&!unconfirmed;
const notesPreview=useChangeApprovalPreview(JSON.stringify([modal,draft.id,editorContext?.orderEtag,
 notesApproval.record?.id,notesApproval.record?.status,notesApproval.canSubmit,notesApproval.record?.signerName,notesApproval.record?.submitterName,user.name]));
const hasDraftRevision=revisionEdit?.orderId===draft.id&&revisionEdit?.status==='DRAFT';
const revisionCapabilityCurrent=revisionCapabilityData?.orderId===draft.id&&revisionCapabilityData?.contextRevision===editorContext?.revision;
const editingRevision=hasDraftRevision&&revisionCapabilityCurrent&&revisionCapabilityData?.editMode==='ACTIVE_REVISION'&&revisionCapabilityData?.canEditCore===true;
const draftRework=modal==='order'?orderReworkView(draft,draftApprovalRecord,jst.records[draft.id]):null;
const orderERPBound=modal==='order'&&!editingRevision&&Boolean(jst.records[draft.id]||draftApprovalRecord?.creditPush);
const reworkDirect=revisionCapabilityCurrent&&revisionCapabilityData?.editMode==='DIRECT'&&revisionCapabilityData?.canEditCore===true;
const reworkNeedsCheck=Boolean((draftRework||hasDraftRevision)&&!editingRevision&&(orderERPBound||!reworkDirect));
const orderCoreLocked=orderLocked||orderERPBound||revisionWorking||reworkNeedsCheck||Boolean(editorConflict)||editorReloading;
const recipientEditVersion=useRef(0);
const recipientCustomer=modal==='order'&&!draft.id&&isCreditSalesOrder(draft)&&!orderCoreLocked
 &&user.permissions.includes('business.write')?draft.customerId:null;
useEffect(()=>{
 if(!recipientCustomer)return;
 const controller=new AbortController();
 const editVersion=recipientEditVersion.current,ticket=editorTicket.current;
 api('orders/recent-recipient?'+new URLSearchParams({customerId:recipientCustomer}),undefined,{signal:controller.signal})
  .then(({recipient})=>{
   if(!recipient||controller.signal.aborted||submittingRequest.current||editorTicket.current!==ticket
     ||recipientEditVersion.current!==editVersion)return;
   setDraft(current=>{
    if(controller.signal.aborted||current.id||current.customerId!==recipientCustomer||!isCreditSalesOrder(current)
      ||recipientFields.some(field=>current.approvalDraft?.[field]!=null))return current;
    return {...current,approvalDraft:{...current.approvalDraft,...recipient}};
   });
  }).catch(()=>{}); // Manual entry stays available when a lookup fails.
 return()=>controller.abort();
},[recipientCustomer]);
const orderSubmissionProblem=modal==='order'&&!orderLocked?submissionProblem(approvals.config,draft,approvals.error):'';
const hasCustomerFilters=Boolean(query||filter||Object.values(customerFilters).some(Boolean));
function clearCustomerSearch(){
  search('');
  setFilter('');
  setCustomerFilters(emptyCustomerFilters());
  setListPage(1);
}
const [admin,setAdmin]=useState(false);const[receipts,setReceipts]=useState([]);const[accounts,setAccounts]=useState([]);const[logs,setLogs]=useState([]);
const formData=useMemo(()=>editorContext?editorViewData(editorContext):null,[editorContext])||(waitingForEntry?emptyEntry:formSnapshot.current||db);
const formCustomerOptions=useMemo(()=>{if(modal!=='order')return [];const byId=new Map(formData.customers.map(customer=>[customer.id,customer]));return customerOptions(formData.customers).map(option=>({...option,detail:byId.get(option.value)?.entity||''}))},[modal,formData.customers]);
const editProducts=modal==='order'&&!orderCoreLocked&&!waitingForEntry;
// Legacy tax drafts may still name a domestic warehouse. The overseas CRM checks stock at dispatch.
const plannedWarehouse=taxOrder?taxWarehouse:draft.approvalDraft;
const scopedWarehouse=editProducts&&isSalesApprovalOrder(draft)?plannedWarehouse?.warehouseId:'';
const productCatalog=useWarehouseProducts(api,scopedWarehouse,editProducts?formData.products:null,draft.items,taxOrder);
const productPickerDisabled=waitingForEntry||submitting||orderCoreLocked||productCatalog.loading||Boolean(productCatalog.error);
useEffect(()=>{if(!editingApproved&&!modal&&!detailsOrder&&!settlementOpen&&!customerImportOpen&&!receiptEntry&&!jstOrder&&!documentOrder&&!admin&&!opening){dialogActive.current=false;formSnapshot.current=null;setEditor(null);setEditorConflict(null)}},[editingApproved,modal,detailsOrder,settlementOpen,customerImportOpen,receiptEntry,jstOrder,documentOrder,admin,opening]);
const mainArea=useRef(null);useEffect(()=>{mainArea.current?.scrollTo({top:0,left:0,behavior:'instant'})},[page]);
const[staff,setStaff]=useState([]),[staffLoading,setStaffLoading]=useState(true),[staffError,setStaffError]=useState(''),[staffVersion,setStaffVersion]=useState(0);
useEffect(()=>{
 if(orderOnly)return;
 let active=true;setStaffLoading(true);setStaffError('');
 api('system/member-names').then(names=>{if(active)setStaff(names)})
  .catch(error=>{if(active)setStaffError(error.message||'读取失败')})
  .finally(()=>{if(active)setStaffLoading(false)});
 return()=>{active=false};
},[page,orderOnly,user.name,staffVersion]);
const memberNames=useMemo(()=>[...new Set([...owners,...staff,...(editorContext?.owners||formData.orders.map(o=>o.owner)),...formData.customers.map(c=>c.owner),user.displayName||user.name].filter(Boolean))],[staff,formData.orders,formData.customers,editorContext?.owners,user.displayName,user.name]);
const[paymentMethods,setPaymentMethods]=useState([]),[paymentMethodsLoading,setPaymentMethodsLoading]=useState(true),[paymentMethodsError,setPaymentMethodsError]=useState(''),[paymentMethodsVersion,setPaymentMethodsVersion]=useState(0);
useEffect(()=>{if(orderOnly)return;let active=true;setPaymentMethodsLoading(true);setPaymentMethodsError('');setPaymentMethods([]);api('system/payment-methods').then(rows=>{const names=enabledPaymentMethodNames(rows);if(active)setPaymentMethods(names)}).catch(e=>{if(active){setPaymentMethods([]);setPaymentMethodsError(e.message);toast(e.message)}}).finally(()=>{if(active)setPaymentMethodsLoading(false)});return()=>{active=false}},[page,modal,paymentMethodsVersion,orderOnly]);
const prepaymentMethodProblem=modal==='order'&&draft.type==='预收款订单'&&!orderLocked?(paymentMethodsLoading?'正在读取收款方式配置…':paymentMethodsError?'无法读取收款方式配置，请重新加载':!paymentMethods.length?'暂无启用的收款方式，请先在系统管理中配置':''):'';
useEffect(()=>{search('');setFilter('');toggleFilter(false);setOrderFilters(emptyOrderFilters());setCustomerFilters(emptyCustomerFilters());setModal(null);setSettlementOpen(false);setEntryError('');setOpening(false);setOpeningTarget('');setEditor(null);setEditorConflict(null);setEditorReloading(false);setEditingApproved(false);setDetailsOrder(null);setBulkProducts(false);setReceiptEntry(false);setCustomerImportOpen(false)},[page]);const isSystem=page.startsWith('sys-');
const orderItemsView=page==='orders'&&navigationPage==='order-items';
const title={orders:'订单管理',receipts:'收款',advance:'预收款',customers:'客户管理',products:'产品管理','sys-users':'用户管理','sys-roles':'角色权限','sys-departments':'部门管理','sys-audit':'操作日志','sys-backup':'数据备份'}[page];
function toast(text){notify(text);setTimeout(()=>notify(''),3000)}
function go(p){if(submittingRequest.current||unconfirmed)return toast('请先完成或核对当前订单提交');if(receiptAttempt)return toast('请先完成或核对本次收款申请');setOrderFilters(emptyOrderFilters());setCustomerFilters(emptyCustomerFilters());setPage(p);search('');setFilter('');toggleFilter(false)}
function changeOrderView(view){
 if(submittingRequest.current||unconfirmed)return toast('请先完成或核对当前订单提交');
 if(receiptAttempt)return toast('请先完成或核对本次收款申请');
 onChangeOrderView(view);
}
function openItemOrder(id){
 if(submittingRequest.current||unconfirmed)return toast('请先完成或核对当前订单提交');
 if(receiptAttempt)return toast('请先完成或核对本次收款申请');
 onOpenSalesOrder(id);
}
function activateDialog(show,current){
 formSnapshot.current=captureBusinessForm(current);dialogActive.current=true;
 try{show(formSnapshot.current)}catch(error){dialogActive.current=false;formSnapshot.current=null;throw error}
}
function currentOrder(current,row){const latest=current.orders.find(order=>order.id===row.id&&!order.deletedAt);if(!latest)throw Error('订单已更新或移除，请刷新列表后重试');return latest}
async function withCurrentData(show){
 if(pagedOrders)return withFreshData(show,'action');
 if(openingRequest.current||dialogActive.current)return;
 openingRequest.current=true;setOpening(true);
 const requestedPage=navigationPage;
 try{const current=await ensureFreshData();if(activePage.current!==requestedPage)return;if(!current)throw Error('数据刷新失败，请重试后再打开表单');activateDialog(show,current)}
 catch(error){toast(error.message)}finally{openingRequest.current=false;setOpening(false)}
}
async function loadEntry(){
 const ticket=++editorTicket.current;
 setEntryError('');
 try{
  const context=await entryCache.read(entryRevision);
  if(ticket===editorTicket.current&&activePage.current===navigationPage)setEditor(context);
 }catch(error){
  if(ticket===editorTicket.current&&activePage.current===navigationPage)setEntryError(error.message||'加载失败');
 }
}
function openEntry(show){
 if(openingRequest.current||dialogActive.current)return;
 dialogActive.current=true;formSnapshot.current=null;editorTarget.current=null;setEditor(null);
 try{show(emptyEntry);void loadEntry()}
 catch(error){dialogActive.current=false;toast(error.message)}
}
function closeSettlement(){
 editorTicket.current++;setSettlementOpen(false);
}
const entryNotice=waitingForEntry&&(entryError?
 <p className="system-error" role="alert">{entryError} <button type="button" className="link-btn" onClick={loadEntry}>重新加载</button></p>:
 <p className="form-hint" role="status">{settlementOpen?'正在加载客户资料…':'正在加载客户和商品资料…'}</p>);
async function withEditorContext(row,show){
 if(openingRequest.current||dialogActive.current)return;
 const ticket=++editorTicket.current,requestedPage=navigationPage,controller=new AbortController();editorController.current?.abort();editorController.current=controller;
 openingRequest.current=true;setOpening(true);setOpeningTarget('order:'+row.id);
 try{
  const context=await readEditorContext(api,row.id,{signal:controller.signal,referenceContext:entryCache.peek()});
  if(controller.signal.aborted||ticket!==editorTicket.current||activePage.current!==requestedPage)return;
  entryCache.remember(context);
  editorTarget.current=row.id;setEditor(context);formSnapshot.current=null;dialogActive.current=true;
  try{show(editorViewData(context))}catch(error){setEditor(null);dialogActive.current=false;throw error}
 }catch(error){if(!controller.signal.aborted&&ticket===editorTicket.current)toast(error.message)}
 finally{if(ticket===editorTicket.current){openingRequest.current=false;setOpening(false);setOpeningTarget('')}}
}
async function withFreshData(show,target){
 if(openingRequest.current||dialogActive.current)return;
 openingRequest.current=true;setOpening(true);setOpeningTarget(target);
 const requestedPage=navigationPage;
 try{
  const current=await refreshData({afterInflight:true});
  if(activePage.current!==requestedPage)return;
  if(!current){toast('数据刷新失败，请重试后再打开表单');return}
  if(pagedOrders){
   await fullJst.refreshShipments();
   if(activePage.current!==requestedPage)return;
  }
  activateDialog(show,current);
 }catch(error){toast(error.message)}
 finally{openingRequest.current=false;setOpening(false);setOpeningTarget('')}
}
function open(kind,row){if(submittingRequest.current||unconfirmed)return;const show=current=>{
 setSubmitError('');setEditorConflict(null);setRevisionEdit(null);setRevisionCapabilityData(null);approvalAttempt.current=null;orderNumberReservation.current=null;
 const collection=kind==='customer'?'customers':kind==='product'?'products':'orders';
 const latest=row?current[collection].find(entry=>entry.id===row.id&&!entry.deletedAt):null;
 const latestApproval=kind==='order'&&editorRef.current?editorRef.current.approval:approvals.records[latest?.id];
 const latestTransfer=kind==='order'&&editorRef.current?editorRef.current.taxTransfer:taxTransfers.records[latest?.id];
 if(row&&!latest)throw Error('这条记录已更新或移除，请刷新列表后重试');
 if(kind==='order'&&!canDeclareOverseasTax&&isTaxDeclarationOrder(latest))throw Error('订单不存在');
 if(kind==='order'&&latest?.status==='已取消')throw Error('已取消订单不能编辑，可查看订单详情');
 if(kind==='order'&&taxTransferLocked(latest,latestTransfer))throw Error('海外退税订单国内审批已通过或已转交，请查看订单详情');
 if(kind==='order'&&isTaxDeclarationOrder(latest)&&latest.status==='审批中'&&(!latestApproval||approvalLocksOrder(latestApproval)))throw Error('海外退税订单正在国内审批，请先在飞书撤回或等待审批结果再编辑');
 if(kind==='payment'&&isTaxDeclarationOrder(latest))throw Error('海外退税订单的收款由海外 CRM 处理');
 if(kind==='payment'){
  if(!canRegisterReceipt)throw Error('当前账号没有登记收款权限');
  if(receiptAttempt){setReceiptEntry(true);return}
  const execution=latest&&orderExecutionView(latest,jst.records[latest.id]);
  if(!latest||latest.status!=='已批准'||moneyCents(execution.paid)>=moneyCents(execution.total))throw Error('订单状态已变化，仅已批准且未结清的订单可以登记收款');
  if(receiptReservations.has(latest.id))throw Error(receiptApprovals.blockedOrderIds.has(latest.id)?'该订单已有收款审批在处理':'该订单已有未完成的收款审批，请在收款管理中查看');
  setReceiptEntry(latest.id);return;
 }
 if(salesMode&&page==='orders'&&kind==='order')setSalesOrderType(latest?(latest.type==='预收款订单'?'all':latest.type):'销售订单');
 const next=latest?{...structuredClone(latest),...(kind==='payment'?{method:paymentMethods[0]||''}:{})}:kind==='customer'?{name:'',entity:'',owner:'',status:'',channel:'',links:'',contact:'',position:'',phone:'',wechat:'',balance:0}:kind==='product'?{name:'',code:'',category:'',unit:'',price:'',model:'',cost:'',image:''}:{type:page==='advance'?'预收款订单':'销售订单',owner:user.displayName||user.name,customer:'',note:'',total:'',method:'',items:page==='advance'?[]:[{product:'',qty:'',price:''}],attachments:[]};
 if(kind==='order'&&!latest&&next.type==='预收款订单')next.paymentDetails=prepaymentDetailsForDraft(next);
 if(['order','payment'].includes(kind)&&!Array.isArray(next.items))next.items=[];
 if(kind==='order')editorBase.current=structuredClone(next);
 setModal(kind);setDraft(next);
};if(kind==='order')return row?withEditorContext(row,show):openEntry(show);setEditor(null);return row?withFreshData(show,kind+':'+row.id):withCurrentData(show)}
async function viewOrder(row,change=false){
 if(orderOnly){
  if(openingRequest.current||inquiry)return;
  const ticket=++editorTicket.current,controller=new AbortController();
  editorController.current=controller;
  openingRequest.current=true;setOpening(true);
  try{
   const detail=await api('orders/'+encodeURIComponent(row.id)+'/detail',undefined,{signal:controller.signal});
   if(controller.signal.aborted||ticket!==editorTicket.current)return;
   if(detail.order?.id!==row.id||!Array.isArray(detail.products))throw Error('订单详情无效，请刷新后重试');
   setInquiry(detail);
  }catch(error){if(!controller.signal.aborted)toast(error.message)}
  finally{if(ticket===editorTicket.current){openingRequest.current=false;setOpening(false)}}
  return;
 }
 return withFreshData(current=>{
  const latest=current.orders.find(order=>order.id===row.id&&!order.deletedAt);
  if(!latest||(!canViewOverseasTax&&isTaxDeclarationOrder(latest)))throw Error('订单已更新或移除，请刷新列表后重试');
  setFocusChange(change);setDetailsOrder({...structuredClone(latest),submitterName:row.submitterName});
 },'details:'+row.id);
}
useEffect(()=>{if(!orderIntent||loading||loadError||page!=='orders'||handledOrderIntent.current===orderIntent.key)return;handledOrderIntent.current=orderIntent.key;onOrderIntentHandled?.();void viewOrder({id:orderIntent.id})},[orderIntent?.key,loading,loadError,page]);
const canRefresh=!editingApproved&&!loading&&!detailsOrder&&!modal&&!jstOrder&&!documentOrder&&!settlementOpen&&!admin&&!opening&&!receiptEntry&&!customerImportOpen;
useEffect(()=>{
 if(!canRefresh)return;
 const refreshVisible=()=>{if(document.visibilityState!=='hidden')void refreshVisibleData({maxAgeMs:3000})};
 if(page==='customers')refreshVisible();
 window.addEventListener('focus',refreshVisible);
 document.addEventListener('visibilitychange',refreshVisible);
 return()=>{window.removeEventListener('focus',refreshVisible);document.removeEventListener('visibilitychange',refreshVisible)};
},[page,canRefresh,refreshVisibleData]);
function patch(k,v,shopAssignment){
 if(submittingRequest.current||unconfirmed||editorConflict||editorReloading||taxLocked||pendingTaxLocked||draft.status==='已取消'||(orderCoreLocked&&!['note','attachments'].includes(k)))return;
 if(k==='customerId'&&v===draft.customerId)return;
 if(k==='approvalDraft'&&recipientFields.some(field=>v?.[field]!==draft.approvalDraft?.[field]))
  recipientEditVersion.current++;
 setSubmitError('');
 setDraft(d=>{
  const next={...d,[k]:v};
  if((k==='type'||k==='taxDeclaration')&&!isCreditSalesOrder(next)){delete next.freight;delete next.freightMode;}
  if(isTaxDeclarationOrder(d)&&!isTaxDeclarationOrder(next)&&d.approvalDraft){
   const {warehouseId,warehouseName,...other}=d.approvalDraft;
   next.approvalDraft=other;
  }
  if(k==='approvalDraft'&&shopAssignment!==undefined)next.accessShopId=shopAssignment;
  if((k==='type'||k==='taxDeclaration')&&next.type==='销售订单'&&!next.taxDeclaration&&next.accessShopId&&!next.approvalRequestId)next.accessShopId=null;
  if(k==='taxDeclaration'&&v)next.approvalDraft=taxApprovalDraft(d.approvalDraft);if(k==='type'&&v!=='销售订单')delete next.taxDeclaration;if(k==='customerId'){next.customer=formData.customers.find(c=>c.id===v)?.name||'';if(isSalesApprovalOrder(d))next.approvalDraft={...d.approvalDraft,recipientName:undefined,recipientPhone:undefined,recipientProvince:undefined,recipientCity:undefined,recipientDistrict:undefined,recipientAddress:undefined}}if(k==='type'&&v!=='预收款订单')delete next.paymentDetails;if(k==='type'&&next.approvalDraft){if(v!=='销售订单'){const{shopId,shopName,creditFulfillment,...other}=next.approvalDraft;next.approvalDraft=other}if(!['销售订单','海外提货单'].includes(v)){const{warehouseId,warehouseName,...other}=next.approvalDraft;next.approvalDraft=other}}return next});
}
function revisionCapabilities(value,contextRevision){setRevisionCapabilityData(value?{...value,orderId:draft.id,contextRevision}:null);if(value?.editMode==='BLOCKED')setRevisionEdit(null)}
function revisionBusy(value){setRevisionWorking(value);submittingRequest.current=value}
function revisionActive(revision){setRevisionEdit(current=>current?.id===revision.id&&current?.orderId===draft.id?current:{...revision,orderId:draft.id})}
async function refreshRevisionContext(){
 const ticket=editorTicket.current;
 setEditorReloading(true);
 try{
  const context=await readEditorContext(api,draft.id,{signal:editorController.current?.signal,referenceContext:editorRef.current||entryCache.peek()});
  if(ticket!==editorTicket.current)return false;
  entryCache.remember(context);
  const base=editorBase.current;
  const merged=mergeOrderEditorDraft(base,draft,context.order);
  if(merged.conflicts.length){
   const changes=changedEditorReferences(editorRef.current,context,draft);
   setEditorConflict({base,mine:draft,latest:context,choices:{},changes,referencesReviewed:changes.length===0});
   return false;
  }
  setEditor(context);editorBase.current=structuredClone(context.order);setDraft(merged.draft);
  if(pagedOrders)void orderList.refresh({afterInflight:true});
  return context;
 }catch(error){
  if(ticket===editorTicket.current){setEditorConflict({error:error.message});toast(error.message)}
  return false;
 }finally{if(ticket===editorTicket.current)setEditorReloading(false)}
}
async function revisionReopened(result){
 const current=result?.state,entry=current?.orders?.find(order=>order.id===draft.id);
 if(!entry)throw Error('修订响应缺少原订单，请刷新后重新打开');
 setDatabase(current);
 const context=await refreshRevisionContext();
 if(!context)return false;
 if(result.revision)revisionActive(result.revision);else setRevisionEdit(null);setSubmitError('');approvals.retry();
 return context;
}
function closeForm(){
 if(uploading||submittingRequest.current||unconfirmed)return;
 editorTicket.current++;editorController.current?.abort();setEditorReloading(false);setModal(null);
}
function finishEditorResult(result,attempt){
 validateEditorResult(result,attempt);
 if(result.approval)approvals.remember(result.approval);
 markDatabaseStale();setUnconfirmed(false);approvalAttempt.current=null;setEditorConflict(null);setModal(null);
 toast(attempt.operation==='submit'?'订单已保存，'+(approvalLabels[result.approval?.status]||'正在处理审批'):'订单已保存');
 void orderList.refresh({afterInflight:true});
 if(!pagedOrders)void refreshData({afterInflight:true});
}
async function submitNotesChange(entry,reason){
 let attempt=approvalAttempt.current;
 if(!notesApproval.canSubmit||!needsNotesApproval)throw Error('请先核对修改权限和变更审批状态');
 if(!attempt){
  if(!reason||reason.length>200)throw Error('请填写变更原因（不超过200字）');
  const requestId=recordId('order-notes-');
  const {order,baseOrderEtag}=buildOrderEditorCommand(editorRef.current,entry,requestId,undefined,{notesOnly:true});
  attempt={orderId:order.id,operation:'notes-approval',requestId,displayOrder:structuredClone(entry),
   body:{requestId,baseOrderEtag,reason,note:order.note,attachments:order.attachments}};
 }
 const prior=editorRef.current.order;
 const rows=notesChangeRows(prior,attempt.body);
 if(!rows.length)throw Error('请先修改备注或附件，再预览变更');
 if(!await notesPreview.preview({title:unconfirmed?'重试备注与附件变更审批':'备注与附件变更审批',
  order:prior,requesterName:user.displayName||user.name,signerName:notesApproval.record.signerName,submitterName:notesApproval.record.submitterName,reason:attempt.body.reason,
  children:<ChangeRows rows={rows}/>,
  impact:(unconfirmed?'沿用上次的申请编号和内容。':'')+'审批通过后更新 CRM 备注和附件，保留原审批、发货备注和收款记录。'}))return;
 attempt.body.confirmed=true;
 approvalAttempt.current=attempt;
 try{
  const result=await api('orders/'+encodeURIComponent(attempt.orderId)+'/notes-approval',attempt.body);
  if(!result?.status||result.status==='NONE')throw Error('审批状态暂未确认');
  setUnconfirmed(false);approvalAttempt.current=null;
  if(['FAILED','STALE','REJECTED','DELETED','CANCELED'].includes(result.status)){
   await notesApproval.reload();setSubmitError(result.message||'本次审批未生效，请核对后重试');return;
  }
  markDatabaseStale();setModal(null);
  toast(result.applicationStatus==='APPLIED'?'备注与附件变更已通过并生效':'已提交变更申请，可在订单详情查看飞书审批进度');
  void orderList.refresh({afterInflight:true});
  if(!pagedOrders)void refreshData({afterInflight:true});
 }catch(error){
  if(error.status>=400&&error.status<500){
   approvalAttempt.current=null;setUnconfirmed(false);
   if(error.status===409)setEditorConflict({error:error.message});
   void notesApproval.reload();throw error;
  }
  setUnconfirmed(true);
  throw Error('暂未确认审批提交结果。请重试本次提交，系统会沿用原申请编号。');
 }
}
async function saveCompactOrder(entry,details,operation,options={}){
 const wasUnknown=unconfirmed;
 let attempt=approvalAttempt.current;
 if(!attempt){
  const requestId=recordId('order-editor-');
  const approval=details===undefined?undefined:{...details,...(draftApprovalRecord?.retryVersion?{retryVersion:draftApprovalRecord.retryVersion}:{})};
  attempt={orderId:entry.id,requestId,operation,displayOrder:structuredClone(entry),body:buildOrderEditorCommand(editorRef.current,entry,requestId,approval,options)};
  approvalAttempt.current=attempt;
 }
 try{
  if(unconfirmed){const confirmed=await readEditorRequest(api,attempt);if(confirmed){finishEditorResult(confirmed,attempt);return true}}
  const result=await approvals.request(attempt.orderId,'editor-'+attempt.operation,attempt.body);
  if(!result){if(!wasUnknown)approvalAttempt.current=null;return false}
  finishEditorResult(result,attempt);return true;
 }catch(error){
  if(!wasUnknown&&error.status>=400&&error.status<500){
   approvalAttempt.current=null;setUnconfirmed(false);
   if(error.status===409)setEditorConflict({error:error.message});
   throw error;
  }
  try{const confirmed=await readEditorRequest(api,attempt);if(confirmed){finishEditorResult(confirmed,attempt);return true}}catch{}
  setUnconfirmed(true);
  throw Error('暂未确认订单保存结果。请保留当前表单并重试本次提交，系统会沿用原订单编号和申请编号。');
 }
}
async function saveAndSubmitOrder(entry,details={}){return saveCompactOrder(entry,details,'submit')}
async function reloadEditorConflict(){
 if(editorReloading||submittingRequest.current)return;
 const ticket=editorTicket.current;
 setEditorReloading(true);
 try{
  const latest=await readEditorContext(api,editorTarget.current,{signal:editorController.current?.signal,referenceContext:editorRef.current||entryCache.peek()});
  if(ticket!==editorTicket.current)return;
  entryCache.remember(latest);
  const changes=changedEditorReferences(editorRef.current,latest,draft);
  setEditorConflict({base:structuredClone(editorBase.current),mine:structuredClone(draft),latest,choices:{},changes,referencesReviewed:changes.length===0});
 }catch(error){if(ticket===editorTicket.current){setEditorConflict(previous=>({...previous,error:error.message}));setSubmitError(error.message)}}
 finally{if(ticket===editorTicket.current)setEditorReloading(false)}
}
function applyEditorReview(){
 if(!editorConflict?.latest)return;
 const {base,mine,latest,choices,referencesReviewed}=editorConflict;
 const merged=mergeOrderEditorDraft(base,mine,latest.order||base,choices);
 if(merged.conflicts.length||!referencesReviewed)return;
 setEditor(latest);editorBase.current=structuredClone(latest.order||base);setDraft(merged.draft);setEditorConflict(null);setSubmitError('资料已核对，请再次提交。');
}
async function retryTaxOrder(order){
 try{await taxTransfers.request(order.id,'retry');toast('正在重试同步海外，将沿用原订单编号')}
 catch(error){toast(error.message)}
}
async function submit(e,status){
 e.preventDefault();
 if(modal==='order'&&!editorRef.current)return;
 const form=e.currentTarget.tagName==='FORM'?e.currentTarget:e.currentTarget.form;
 const submittedFields=form?new FormData(form):null;
 if(uploading||submittingRequest.current)return;
 if(!user.permissions.includes(modal==='payment'?'payment.write':'business.write'))return toast('当前账号只有查看权限');
 if(unconfirmed&&status==='草稿')return;
 submittingRequest.current=true;setSubmitting(true);setSubmitError('');
 try{
  const kind=modal;const frozen=unconfirmed&&frozenAttemptOrder(approvalAttempt.current);let entry=frozen?structuredClone(frozen):{...draft};
  if(kind==='order'&&unconfirmed&&approvalAttempt.current?.operation==='notes-approval'){await submitNotesChange(entry);return}
  if(kind==='order'&&unconfirmed&&approvalAttempt.current){await saveCompactOrder(entry,undefined,approvalAttempt.current.operation);return}
  if(kind==='order'&&(editorConflict||editorReloading))throw Error('请先完成订单更新核对');
  if(kind==='order'&&entry.status==='已取消')throw Error('已取消订单不能编辑');
  if(kind==='order'&&taxTransferLocked(entry,draftTaxTransfer)&&!unconfirmed)throw Error('海外退税订单已转交海外处理，不能修改');
  if(kind==='order'&&pendingTaxLocked&&!unconfirmed)throw Error('国内审批中的海外退税订单全部内容已锁定，请先在飞书撤回审批再编辑');
  if(kind==='customer'||kind==='product'){
   if(kind==='customer'){const missing=firstMissingCustomerField(entry,formData.customers.find(customer=>customer.id===entry.id));if(missing)throw Error('请填写'+missing[1])}
   if(!entry.name.trim())throw Error('请填写名称');
   const key=kind==='customer'?'customers':'products';entry.id ||= recordId(kind==='customer'?'c':'p');
   await save(replaceBusinessFormRecord(formData,key,entry));
  }else if(kind==='payment'){
   throw Error('请从“登记收款”打开收款审批申请，审批通过后入账');
  }else{
   if(needsNotesApproval){await submitNotesChange(entry,String(submittedFields?.get('notesChangeReason')||'').trim());return}
   if((orderLocked||status==='备注和附件')&&!unconfirmed){
    const prior=formData.orders.find(order=>order.id===entry.id);
    if(!prior)throw Error('订单已变化，请重新打开订单');
    await saveCompactOrder({...prior,note:entry.note,attachments:entry.attachments},undefined,'draft',{notesOnly:true});return;
   }
   if(reworkNeedsCheck&&!unconfirmed)throw Error('请先在“修改并重新提交”中核对原任务并开始修改');
   if(!entry.id)entry.type=page==='advance'?'预收款订单':'销售订单';
   if(!entry.customerId)throw Error('请选择客户，历史订单需重新确认客户关联');
   if(!status&&submittedFields?.get('draftOnlyShop')==='true')throw Error('该店铺仅可保存草稿，正式提交前请核对聚水潭推送资格');
   if(user.shopRestricted&&!entry.id&&!entry.accessShopId&&!entry.approvalDraft?.shopId)
    throw Error(user.orderShops?.length?'请先选择已授权的归属店铺':'当前账号没有已授权的店铺，请联系管理员');
   if(entry.type==='预收款订单'){
    if(!frozen){
     let rows=entry.paymentDetails;
     if(submittedFields?.has('prepaymentPaymentDetails')){
      try{rows=JSON.parse(submittedFields.get('prepaymentPaymentDetails'))}catch{throw Error('预收款明细格式无效，请重新打开表单')}
     }
     const explicit=Object.hasOwn(entry,'paymentDetails')||submittedFields?.has('prepaymentPaymentDetails');
     const plan=canonicalPrepaymentPaymentDetails(explicit?rows:prepaymentDetailsForDraft(entry));
     if(plan.paymentDetails.some(row=>!paymentMethods.includes(row.method)))throw Error('请选择每行已启用的收款方式');
     entry.paymentDetails=plan.paymentDetails;entry.total=plan.total;entry.method=plan.method;
     entry.approvalDraft={...entry.approvalDraft,receiptDate:plan.receiptDate};
    }
    const amountCents=moneyCents(entry.total);if(amountCents===null||amountCents<=0)throw Error('预收款金额须大于零且最多两位小数');
    entry.total=amountCents/100;entry.items??=[];
    if(entry.items.length&&(entry.items.some(item=>!item.product||!(Number(item.qty)>0)||item.price===''||Number(item.price)<0)||orderTotal(entry.items)===null))throw Error('请完整填写选填产品的数量和销售价，或移除该行');
   }else{
    if(!entry.items.length||entry.items.some(x=>!x.product||!(Number(x.qty)>0)||x.price===''||Number(x.price)<0))throw Error('请完整填写产品、数量和销售价');
    const amounts=orderAmounts(entry.items,isCreditSalesOrder(entry)?entry.freight:0);
    if(amounts.goods===null)throw Error('数量最多六位小数，销售价最多六位小数，请检查金额与数量');
    if(amounts.freight===null||form?.elements.namedItem('freight')?.validity.badInput)throw Error('运费须为非负金额，最多两位小数');
    if(amounts.total===null)throw Error('含运费的订单总额不能超过999999999999.99元');
    if(isCreditSalesOrder(entry)&&!orderCoreLocked){
     entry.freight=amounts.freight;
     if(entry.freightMode==='PRODUCT'&&amounts.freight>0&&entry.items.some(item=>formData.products.find(product=>product.id===item.product)?.jstSku==='EMIE20190515001'))
      throw Error('已选择自动运费商品，请移除手动添加的运费链接商品');
    }
    entry.total=amounts.total;
   }
   entry.created ||= stamp();entry.updated=stamp();entry.paid ||= 0;
   const entryTax=isTaxDeclarationOrder(entry);
   if(entryTax)entry.approvalDraft=taxApprovalDraft(entry.approvalDraft);
   const entryConfig=approvals.config;
   const settings=approvalSettings(approvals.config,entry);
   if(!unconfirmed){
    const extra=approvalDraftValues(entryConfig,entry,submittedFields);
    if(Object.keys(extra).length)entry.approvalDraft={...entry.approvalDraft,...extra};
   }
   if(!status&&!orderCoreLocked&&isSalesApprovalOrder(entry)){
    if(String(entry.approvalDraft?.warehouseId??'').trim()!==productCatalog.warehouseId)throw Error('发货仓库已变化，请重新核对商品');
    if(productCatalog.problem)throw Error(productCatalog.problem);
   }
   const external=(!orderLocked||unconfirmed)&&!status&&isApprovalOrder(entry)&&(settings?.required||settings?.enabled||!settings);
   let details;
   if(external){
    const problem=submissionProblem(approvals.config,entry,approvals.error);if(problem)throw Error(problem);
    details=approvalAttempt.current?.body?.approval??approvalDetails(approvals.config,entry,submittedFields);
   }
   if(!entry.id){
    if(approvalAttempt.current?.orderId)entry.id=approvalAttempt.current.orderId;
    else{
     orderNumberReservation.current??={requestId:recordId('order-number-')};
     entry.id=await reserveOrderNumber(api,orderNumberReservation.current);
    }
   }
   if(external){
    entry.status='审批中';
    if(await saveAndSubmitOrder(entry,details))setModal(null);
    return;
   }
   if(entryTax)entry.approvalDraft=taxApprovalDraft(entry.approvalDraft);
   entry.status=orderLocked?draft.status:status||(draft.status==='已批准'?'已批准':'审批中');
   await saveCompactOrder(entry,undefined,'draft');return;
  }
  setModal(null);toast(status==='草稿'?'草稿已保存':'保存成功');
 }catch(error){setSubmitError(error.message);toast(error.message)}
 finally{submittingRequest.current=false;setSubmitting(false)}
}
function orderFinance(order){
 if(isTaxDeclarationOrder(order))return {status:'海外处理',tone:'cyan',paid:0,outstanding:0};
 const shipment=jst.records[order.id];
 const creditExecuted=shipment?.creditFulfillment===true&&(['ACCEPTED','PARTIAL','SHIPPED','EXCEPTION'].includes(shipment.status)||Boolean(shipment.oId));
 if(order.status==='已取消'&&(!creditExecuted||shipment?.status==='CANCELLED'))return {status:'已取消',tone:'warning',paid:Number(order.paid||0),outstanding:0};
 return salesOrderFinance(order,shipment?.effectiveOrder,shipment?.creditFulfillment===true);
}
function orderJstProgress(order){
 if(isTaxDeclarationOrder(order))return '由海外 CRM 处理';
 if(order.type!=='销售订单'||order.source==='jushuitan-settlement')return '—';
 if(jst.error)return '进度加载失败';
 const record=approvals.records[order.id],shipment=jst.records[order.id];
 const progress=creditPushView(order,record,shipment);
 if(isCompletedLegacyOrder(order)&&!progress&&!shipment)return legacyWorkflowLabel(order);
 const label=progress?.label||(orderListApprovalStatus(order,record,shipment)?shipmentProgressLabel(shipment):shipmentLabel(shipment));
 return <>{label}{progress?.approvalWarning&&<small className="credit-approval-warning">{progress.approvalAttentionLabel||'飞书审批待核对'}，请核对聚水潭原单</small>}</>;
}
async function pushCreditOrder(orderId,body){
 await api('jst/orders/'+encodeURIComponent(orderId)+'/credit-push',{...body,creditFulfillment:true,accountingMode:'ON_ACCOUNT_TENDER'});
 approvals.retry();
 try{const rows=await api('jst/shipments');rows.forEach(jst.update)}catch{toast('推送资料已保存，发货进度暂未刷新，请稍后查看');return}
 toast('账期推送资料已保存，请查看聚水潭处理进度');
}
async function retryCreditOrder(orderId){
 try{await api('jst/orders/'+encodeURIComponent(orderId)+'/credit-push/retry',{});approvals.retry();if(pagedOrders)void orderList.refresh({afterInflight:true});toast('正在核对原聚水潭单号和推送进度')}
 catch(error){toast(error.message)}
}
async function requestOrderApproval(order,action,body={}){
 try{const result=await approvals.request(order.id,action,body);if(result)toast(approvalResultMessage(result))}
 catch(error){toast(error.message)}
}
async function cancelApprovedOrder(event){
 event.preventDefault();
 if(cancelBusy||!cancelTarget)return;
 const reason=new FormData(event.currentTarget).get('reason').trim();
 if(!reason){toast('请填写取消原因');return}
 setCancelBusy(true);
 try{
  await api('orders/'+encodeURIComponent(cancelTarget.order.id)+'/revisions/cancel-approved',{reason,revision:cancelTarget.revision});
  setCancelTarget(null);
  toast('订单已取消，原飞书审批记录已保留');
 }catch(error){setCancelTarget(null);toast(error.message)}
 finally{setCancelBusy(false);void refreshVisibleData({afterInflight:true})}
}
async function cancelOrder(order){
 if(!confirm('确认取消订单“'+orderNumber(order)+'”？正在进行的飞书审批会先撤回，确认后订单不再计入待回款。'))return;
 try{
  const result=await approvals.request(order.id,'cancel',{});
  if(result)toast(result.approval?.instanceCode?'订单已取消，飞书审批已撤回':'订单已取消');
 }catch(error){void refreshVisibleData({afterInflight:true});toast(error.message)}
}
async function deleteOrder(order){
 if(!confirm('确认删除订单“'+orderNumber(order)+'”？删除后该订单会从列表隐藏，历史记录保留。'))return;
 try{const result=await approvals.request(order.id,'delete',{});if(result)toast('订单已删除')}
 catch(error){void refreshVisibleData({afterInflight:true});toast(error.message)}
}
function openApprovedEdit(order){
 return withEditorContext(order,current=>{
  const latest=currentOrder(current,order);
  if(latest.status!=='已批准'||latest.type!=='销售订单'||isTaxDeclarationOrder(latest)||isLegacyOrder(latest)||latest.source==='jushuitan-settlement')
   throw Error('订单状态已变化，请刷新后重试');
  setEditingApproved(true);
 });
}
function editFromShipment(){
 const order=jstOrder;
 setJstOrder(null);
 dialogActive.current=false;
 formSnapshot.current=null;
 return openApprovedEdit(order);
}
function actionsForOrder(order){
 if(orderOnly)return [{key:'details',label:'查看详情',disabled:opening,onSelect:()=>viewOrder(order)}];
 const record=approvals.records[order.id],shipment=jst.records[order.id];
 const busy=Boolean(approvals.busy[order.id]||submitting||opening);
 const canWrite=user.permissions.includes('business.write');
 const canSettle=user.permissions.includes('payment.write');
 const canApprove=user.permissions.includes('order.approve');
 const lifecycle=canWrite&&Boolean(approvals.config)&&!approvals.error;
 const canceled=order.status==='已取消';
 const completedHistory=isCompletedLegacyOrder(order);
 const rework=orderReworkView(order,record,shipment);
 const submission=canWrite&&!approvals.error&&canSubmitApproval(order,record,approvals.config);
 const link=approvalInstanceUrl(record?.instanceCode);
 if(isTaxDeclarationOrder(order)){
  if(!canDeclareOverseasTax)return canViewOverseasTax
   ?[{key:'details',label:'查看详情',disabled:busy,onSelect:()=>viewOrder(order)}]:[];
  const transfer=taxTransfers.records[order.id],locked=taxTransferLocked(order,transfer);
  const taxBusy=busy||Boolean(taxTransfers.busy[order.id]);
  return [
   {key:'details',label:'查看详情',disabled:taxBusy,onSelect:()=>viewOrder(order)},
   canWrite&&!locked&&!canceled&&!(order.status==='审批中'&&(!record||approvalLocksOrder(record)))&&{key:'edit',label:approvalLocksOrder(record)?'修改备注和附件':'编辑',disabled:taxBusy,onSelect:()=>open('order',order)},
   !locked&&submission&&{key:'submit',label:record?'重新发起国内飞书审批':'发起国内飞书审批',disabled:taxBusy,onSelect:()=>open('order',order)},
   record&&{key:'sync',label:'同步国内审批状态',disabled:taxBusy,onSelect:()=>requestOrderApproval(order,'sync')},
   !locked&&canWrite&&['UNKNOWN','FAILED'].includes(record?.status)&&record.canRetryOriginal&&record.originalVersion&&{key:'retry',label:'重试原国内审批',disabled:taxBusy,onSelect:()=>requestOrderApproval(order,'submit',{retryOriginal:true,originalVersion:record.originalVersion})},
   link&&{key:'feishu',label:'在飞书查看国内审批',href:link,disabled:taxBusy},
   !locked&&lifecycle&&canCancelOrder(order,record,shipment)&&{key:'cancel',label:record?.cancelPending?'核对并取消订单':'取消订单',disabled:taxBusy,danger:true,onSelect:()=>cancelOrder(order)},
   !locked&&lifecycle&&canDeleteOrder(order,record,shipment)&&{key:'delete',label:'删除订单',disabled:taxBusy,danger:true,onSelect:()=>deleteOrder(order)},
   order.status==='已批准'&&taxTransferView(order,transfer)?.canRetry&&canWrite&&{key:'tax-retry',label:'重试同步海外',disabled:taxBusy,onSelect:()=>retryTaxOrder(order)},
  ].filter(Boolean);
 }
 return [
  {key:'details',label:'查看详情',disabled:busy,onSelect:()=>viewOrder(order)},
  page==='orders'&&canWrite&&order.status==='已批准'&&order.type==='销售订单'&&!isLegacyOrder(order)&&order.source!=='jushuitan-settlement'&&
   {key:'edit-approved',label:'修改订单',disabled:busy,onSelect:()=>openApprovedEdit(order)},
  !completedHistory&&(shipment?.externalDifference||shipment?.externalApproval||order.notesApproval||order.editApproval)&&{key:'change-approval',label:'变更审批',disabled:busy,onSelect:()=>viewOrder(order,order.editApproval&&!shipment?.externalApproval&&!shipment?.externalDifference?'edit':true)},
  !completedHistory&&canWrite&&!canceled&&order.source!=='jushuitan-settlement'&&{key:'edit',label:rework?.label||(approvalLocksOrder(record)||order.status==='已批准'||shipment||record?.creditPush?'修改备注和附件':'编辑'),disabled:busy,onSelect:()=>open('order',order)},
  submission&&!rework&&{key:'submit',label:record?'重新发起飞书审批':'发起飞书审批',disabled:busy,onSelect:()=>isSettlementApprovalOrder(order)?viewOrder(order):open('order',order)},
  record&&{key:'sync',label:'同步审批状态',disabled:busy,onSelect:()=>requestOrderApproval(order,'sync')},
  !completedHistory&&canWrite&&['UNKNOWN','FAILED'].includes(record?.status)&&record.canRetryOriginal&&record.originalVersion&&{key:'retry',label:'重试原审批',disabled:busy,onSelect:()=>requestOrderApproval(order,'submit',{retryOriginal:true,originalVersion:record.originalVersion})},
  link&&{key:'feishu',label:'在飞书查看相关审批',href:link,disabled:busy},
  (!completedHistory||shipment)&&page==='orders'&&order.type==='销售订单'&&order.source!=='jushuitan-settlement'&&order.status==='已批准'&&canWrite&&(canApprove||(shipment&&user.permissions.includes('business.read')))&&{key:'ship',label:shipment?'发货详情':'聚水潭推送资料',disabled:busy,onSelect:()=>shipment?withCurrentData(current=>setJstOrder(currentOrder(current,order))):viewOrder(order)},
  !completedHistory&&canWrite&&canApprove&&(!rework||record?.creditPush?.status==='UNKNOWN')&&['FAILED','UNKNOWN','BLOCKED'].includes(record?.creditPush?.status)&&{key:'credit-retry',label:record.creditPush.status==='UNKNOWN'?'核对原聚水潭单':'重试账期推送',disabled:busy,onSelect:()=>retryCreditOrder(order.id)},
  ['销售订单','海外提货单'].includes(order.type)&&user.permissions.includes('business.read')&&{key:'documents',label:completedHistory?'查看关联单据':'关联单据',disabled:busy,onSelect:()=>withCurrentData(current=>setDocumentOrder(currentOrder(current,order)))},
  !completedHistory&&!canceled&&order.status==='已批准'&&moneyCents(orderExecutionView(order,shipment).paid)<moneyCents(orderExecutionView(order,shipment).total)&&canSettle&&
   (receiptApprovals.blockedOrderIds.has(order.id)?{key:'payment',label:'收款审批中',disabled:true}:
    {key:'payment',label:receiptReservations.has(order.id)?'查看收款审批':'登记收款',disabled:busy,onSelect:()=>receiptReservations.has(order.id)?go('receipt-orders'):open('payment',order)}),
  page==='orders'&&canCancelApprovedOrder(order,record,shipment,user)&&
   {key:'cancel-approved',label:'取消已批准订单',disabled:busy||cancelBusy,danger:true,onSelect:()=>setCancelTarget({order,revision:orderList.data?.revision??db.revision})},
  lifecycle&&canCancelOrder(order,record,shipment)&&{key:'cancel',label:record?.cancelPending?'核对并取消订单':'取消订单',disabled:busy,danger:true,onSelect:()=>cancelOrder(order)},
  lifecycle&&canDeleteOrder(order,record,shipment)&&{key:'delete',label:'删除订单',disabled:busy,danger:true,onSelect:()=>deleteOrder(order)},
 ].filter(Boolean);
}
async function deleteCustomer(customer){
 if(db.orders.some(o=>o.customerId===customer.id||(!o.customerId&&o.customer===customer.name))||Number(customer.balance||0)!==0)return toast('该客户有关联订单或预收款余额，不能删除');
 if(!confirm('确认删除客户“'+customer.name+'”？删除后无法恢复。'))return;
 try{await save({...db,customers:db.customers.filter(c=>c.id!==customer.id)});toast('客户已删除')}catch(e){toast(e.message)}
}
async function deleteProduct(product){
 if(db.orders.some(order=>order.items?.some(item=>item.product===product.id)))return toast('该商品已被订单使用，不能删除');
 if(!confirm('确认删除商品“'+product.name+'”？删除后无法恢复。'))return;
 try{await save({...db,products:db.products.filter(p=>p.id!==product.id)});toast('商品已删除')}catch(e){toast(e.message)}
}
async function upload(files,product=false){
 if(revisionWorking||submittingRequest.current)return;
 if(uploading||taxLocked||pendingTaxLocked)return;
 if(files.some(f=>!f.size||f.size>5*1024*1024))return toast('图片须大于零且不能超过5MB');
 if(!files.length)return;setUploading(true);
 try{const images=await Promise.all(files.map(uploadImage));if(product)patch('image',images[0]?.url||'');else setDraft(d=>({...d,attachments:[...(d.attachments||[]),...images]}))}catch(e){toast(e.message)}finally{setUploading(false)}
}
const catalogProducts=useMemo(()=>page==='products'?db.products.filter(matchesProductPrefix):[],[page,db.products]);
const archives=useLegacyPrepayments(api,page==='advance',user.orderScopeRevision);
const listRecords=useMemo(()=>{
 if(pagedOrders||page==='receipts')return [];
 if(page==='customers')return db.customers;
 if(page==='products')return catalogProducts;
 if(page==='advance')return prepaymentList(listedOrders,archives.rows);
 return listedOrders.filter(r=>!salesMode||salesOrderType==='all'||r.type===salesOrderType);
},[page,pagedOrders,db.customers,catalogProducts,listedOrders,salesMode,salesOrderType,archives.rows]);
const queryList=useMemo(()=>createBusinessListQuery(listRecords),[listRecords]);
const localRows=useMemo(()=>queryList({query,filter,sort,customerFilters:page==='customers'?customerFilters:undefined,orderFilters:page==='orders'?orderFilters:undefined}),[queryList,query,filter,sort,page,customerFilters,orderFilters]);
const rows=pagedOrders?(orderList.data?.rows||[]):localRows;
useEffect(()=>setListPage(1),[page,query,filter,sort,orderFilters,customerFilters,pageSize]);
const totalRows=pagedOrders?(orderList.data?.total||0):rows.length;
const currentListPage=pagedOrders?(orderList.data?.page||listPage):Math.min(listPage,Math.max(1,Math.ceil(rows.length/pageSize)));const pageRows=pagedOrders?rows:rows.slice((currentListPage-1)*pageSize,currentListPage*pageSize);
const visibleRows=canViewOverseasTax?pageRows:pageRows.filter(row=>!isTaxDeclarationOrder(row));
async function exportData(){const keys=page==='customers'?['name','entity','balance','owner','status','channel','contact','phone','wechat']:page==='products'?['code','name','category','unit','price']:['id','owner','type','status','customer','total','paid','note'];const csv=page==='customers'?customerExportCsv(rows):page==='advance'?prepaymentCsv(rows):'\uFEFF'+[keys,...rows.map(r=>keys.map(k=>(k==='id'&&page==='orders'?orderNumber(r):salesMode&&['total','paid'].includes(k)?jst.records[r.id]?.effectiveOrder?.[k]??r[k]:r[k])??''))].map(a=>a.map(csvCell).join(',')).join('\r\n');const url=URL.createObjectURL(new Blob([csv],{type:'text/csv;charset=utf-8'}));const a=document.createElement('a');a.href=url;a.download=title+'.csv';a.click();URL.revokeObjectURL(url)}
const fields=(label,key,options,type='text',required=false)=>options?
 <OrderSelect label={label} required={required} disabled={(key==='owner'&&staffLoading)||submitting||Boolean(editorConflict)||editorReloading||revisionWorking||unconfirmed||taxLocked||pendingTaxLocked||(editingRevision&&key==='type')||notesBlocked||(orderCoreLocked&&key!=='note')} value={String(draft[key]||'')}
  onChange={value=>patch(key,value)} placeholder={'请选择'+label} searchPlaceholder={'搜索'+label}
  options={options.map(value=>({value,label:value==='预收款订单'?'预收款':value}))}/>:
 <label className="field"><span>{label}{required&&<em>*</em>}</span><input disabled={submitting||Boolean(editorConflict)||editorReloading||revisionWorking||unconfirmed||taxLocked||pendingTaxLocked||(editingRevision&&key==='type')||notesBlocked||(orderCoreLocked&&key!=='note')} required={required} type={type} step={type==='number'?'any':undefined} min={type==='number'?0:undefined} value={draft[key]??''} placeholder={type==='number'?'请输入数字':'请输入文本'} onChange={e=>patch(key,e.target.value)}/></label>;
const originalCustomer=formData.customers.find(customer=>customer.id===draft.id);
const customerFields=(label,key,options,type='text')=>fields(label,key,options&&isLegacyCustomer(originalCustomer)&&draft[key]&&!options.includes(draft[key])?[draft[key],...options]:options,type,customerFieldRequired(originalCustomer,key));
const newButton=!orderOnly&&<button className="primary" disabled={opening||!user.permissions.includes('business.write')} onClick={()=>open(page==='customers'?'customer':page==='products'?'product':'order')}><Icon name="plus" size={17}/>{salesMode?'新建销售订单':'新建'}</button>;
const sortLabel=pagedOrders
 ? (orderDescending?'切换排序，当前按创建时间从新到旧，点击改为从旧到新':'切换排序，当前按创建时间从旧到新，点击改为从新到旧')
 : '切换排序';
function toggleSort(){
 if(pagedOrders){setOrderDescending(value=>!value);setListPage(1)}
 else setSort(value=>!value);
}
const tools=<div className="toolbar-actions">{salesMode&&page==='orders'&&<select className="sales-order-type-select" aria-label="销售订单类型" value={salesOrderType} onChange={e=>{setSalesOrderType(e.target.value);setListPage(1)}}><option value="销售订单">销售订单</option><option value="海外提货单">海外提货单</option><option value="all">全部订单类型</option></select>}{isCustomerPage&&<button type="button" className="secondary" aria-label="刷新客户" disabled={refreshing||opening} onClick={()=>refreshData()}>{refreshing?'正在刷新…':'刷新客户'}</button>}<div className="search"><Icon name="search" size={17}/><input aria-label="搜索" placeholder="搜索" value={query} onChange={e=>search(e.target.value)}/></div><button title="筛选" aria-label="筛选" aria-expanded={showFilter} className="secondary filter-toggle" onClick={()=>toggleFilter(!showFilter)}><Icon name="filter" size={16}/>筛选</button><button title={sortLabel} aria-label={sortLabel} className="icon-btn" onClick={toggleSort}>
 <Icon name={pagedOrders?(orderDescending?'sortDesc':'sortAsc'):'sort'}/>
</button>{pagedOrders?<OrderExport Icon={Icon} query={orderListQuery(orderListParams,true)} details={showOrderTabs} disabled={orderListBusy||Boolean(orderList.error)||!totalRows}/>:page!=='products'&&<><button title="导出CSV" className="icon-btn" disabled={archives.loading||Boolean(archives.error)} onClick={exportData}><Icon name="export"/></button></>}</div>;
const advance=useMemo(()=>page==='advance'?prepaymentSummary(rows):null,[page,rows]);
const advanceDescription=advance?.archived
 ? '当前结果含 '+advance.archived+' 笔只读历史归档。下方金额汇总不含归档。'
 : '统一管理客户预收款及收款记录。';
const summary=useMemo(()=>pagedOrders?[['订单数',orderList.data?.summary.orderCount??0,'orders'],['待审批',orderList.data?.summary.pendingCount??0,'clock'],['订单总额',orderList.data?dashboardMoney(orderList.data.summary.total):'—','cash']]:salesMode&&page==='orders'?[['订单数',listedOrders.filter(o=>salesOrderType==='all'||o.type===salesOrderType).length,'orders'],['待审批',listedOrders.filter(o=>(salesOrderType==='all'||o.type===salesOrderType)&&o.status==='审批中').length,'clock'],['订单总额',dashboardMoney(sumDashboardMoney(activeOrders.filter(o=>!isTaxDeclarationOrder(o)&&(salesOrderType==='all'||o.type===salesOrderType)).map(o=>jst.records[o.id]?.effectiveOrder?.total??o.total))),'cash']]:page==='products'?[['产品总数',catalogProducts.length,'products'],['产品分类',new Set(catalogProducts.map(p=>p.category).filter(Boolean)).size,'layers'],['已设置售价',catalogProducts.filter(p=>p.price!==''&&p.price!=null).length,'cash']]:page==='customers'?[['客户总数',db.customers.length,'customers'],['合作客户',db.customers.filter(c=>c.status==='达成合作').length,'check'],['预收款余额',money(db.customers.reduce((a,c)=>a+Number(c.balance||0),0)),'cash']]:page==='advance'?[['预收款',advance.count,'orders'],['预收款金额',dashboardMoney(advance.total),'cash'],['已收金额',dashboardMoney(advance.paid),'check']]:[['订单总数',listedOrders.length,'orders'],['待审批',listedOrders.filter(r=>r.status==='审批中').length,'clock'],['订单总额',money(activeOrders.filter(order=>!isTaxDeclarationOrder(order)).reduce((a,r)=>a+Number(jst.records[r.id]?.effectiveOrder?.total??r.total),0)),'cash']],[pagedOrders,orderList.data?.summary,salesMode,page,salesOrderType,listedOrders,activeOrders,jst.records,catalogProducts,db.customers,advance]);
const orderViewDisabled=Boolean(editingApproved||opening||uploading||submitting||unconfirmed||receiptAttempt||modal||detailsOrder||settlementOpen||receiptEntry||jstOrder||documentOrder||admin);
const OrderListPanel=page==='orders'?'section':React.Fragment;
const orderListPanelProps=!showOrderTabs?{className:'order-view-panel'}:page==='orders'?{className:'order-view-panel',role:'tabpanel',id:'order-panel-list','aria-labelledby':'order-view-list',tabIndex:0}:{};
if(!pagedOrders&&loading)return <WorkspaceShell user={user} onLogout={onLogout} page={navigationPage} go={go} Icon={Icon}><div className="empty" role="status">正在加载数据…</div></WorkspaceShell>;
if(!pagedOrders&&loadError)return <WorkspaceShell user={user} onLogout={onLogout} page={navigationPage} go={go} Icon={Icon}>
  <section className="auth-card">
    <h1>数据加载失败</h1>
    <p className="auth-error" role="alert">{loadError}</p>
    <button type="button" className="primary" onClick={retryLoad}>重试</button>
  </section>
</WorkspaceShell>;
return <><WorkspaceShell user={user} onLogout={onLogout} page={navigationPage} go={go} Icon={Icon} mainArea={mainArea}>{receiptAttempt&&!receiptEntry&&page!=='receipts'&&<div className="receipt-approval-notice receipt-approval-resume" role="status"><span>上次收款申请结果待核对，原申请编号和填写内容已保留。</span><button type="button" className="secondary" onClick={()=>withCurrentData(()=>setReceiptEntry(true))}>继续核对收款申请</button></div>}{page==='sys-payment-methods'?<PaymentMethods api={api} Icon={Icon} DialogLayer={DialogLayer}/>:isSystem?<SystemManagement page={page} api={api} Icon={Icon} DialogLayer={DialogLayer}/>:page==='receipts'?<ReceiptOrders api={api} db={db} Icon={Icon} save={save} DialogLayer={DialogLayer} paymentMethods={paymentMethods} approvals={receiptApprovals} canRegister={canRegisterReceipt} attempt={receiptAttempt} onAttemptChange={setReceiptAttempt} shipments={jst.records} onOpenOrder={id=>receiptAttempt?toast('请先完成或核对本次收款申请'):onOpenSalesOrder(id)}/>:<>
{page==='orders'?<>
  <OrderHeading orderOnly={orderOnly} showTabs={showOrderTabs} view={orderItemsView?'items':'list'} onViewChange={changeOrderView} disabled={orderViewDisabled}/>
  {showOrderTabs&&<section hidden role="tabpanel" id={orderItemsView?'order-panel-list':'order-panel-items'} aria-labelledby={orderItemsView?'order-view-list':'order-view-items'}/>}
</>:<div className="page-heading"><div><h1>{title}</h1><p>{({advance:advanceDescription,customers:'沉淀客户信息，让每一次合作都有迹可循。',products:'商品资料和仓库库存以聚水潭为准，CRM只读使用。'})[page]}</p></div></div>}
{orderItemsView?<section className="order-view-panel" role="tabpanel" id="order-panel-items" aria-labelledby="order-view-items" tabIndex={0}><SalesItems embedded orders={db.orders} api={api} Icon={Icon} DialogLayer={DialogLayer} revision={db.revision} onOpenOrder={openItemOrder}/></section>:<OrderListPanel {...orderListPanelProps}><div className="summary-grid">{summary.map(([label,value,icon])=><div className="summary-card" key={label}><span className="summary-icon"><Icon name={icon} size={21}/></span><div><span className="summary-label">{label}</span><strong>{value}</strong></div></div>)}</div>
{archives.error&&<p className="system-error" role="alert">历史预收款加载失败，当前仅显示业务单据。{archives.error}<button type="button" onClick={archives.retry}>重试</button></p>}
{archives.loading&&<p className="legacy-history-context" role="status">正在加载历史预收款…</p>}
{['orders','advance'].includes(page)&&approvals.error&&<p className="system-error" role="alert">飞书审批状态读取失败：{approvals.error}<button type="button" onClick={approvals.retry}>重试</button></p>}
{page==='products'?<JushuitanProducts Icon={Icon} DialogLayer={DialogLayer} db={db} api={api} onSynced={next=>setDatabase(previous=>Number(next.revision)>=Number(previous.revision)?next:previous)} canWrite={user.permissions.includes('business.write')}/>:<section className="panel"><div className={'table-toolbar business-table-toolbar'+(salesMode?' sales-order-toolbar':'')}><div className="toolbar-primary-actions">{newButton}{isCustomerPage&&user.permissions.includes('business.write')&&<button type="button" className="secondary" disabled={opening} onClick={()=>withCurrentData(()=>setCustomerImportOpen(true))}><Icon name="upload" size={16}/>导入客户</button>}{page==='orders'&&!orderOnly&&user.permissions.includes('business.write')&&<button type="button" className="secondary" disabled={opening} onClick={()=>openEntry(()=>setSettlementOpen(true))}>聚水潭结算补录</button>}</div>{tools}
  {orderListBusy&&<div className="order-list-progress" role="status">
    <span>{orderList.loading?'正在加载订单…':'正在更新订单…'}</span>
  </div>}
</div>
{page==='orders'&&<OrderFilters options={pagedOrders?orderList.data?.options:undefined} orders={db.orders} customers={db.customers} members={memberNames} value={orderFilters} onChange={setOrderFilters} expanded={showFilter} onExpanded={toggleFilter} Icon={Icon}/>}
{page==='customers'&&<CustomerFilters customers={db.customers} members={memberNames} value={customerFilters} onChange={setCustomerFilters} expanded={showFilter} onExpanded={toggleFilter} Icon={Icon}/>}
{page==='advance'&&showFilter&&<div className="filter-panel"><span>筛选条件</span>
 <select aria-label="筛选预收款" value={filter} onChange={e=>setFilter(e.target.value)}>
  <option value="">全部记录</option>
  {[['owner','签单人'],['customer','客户名称'],['status','审批状态']].map(([key,label])=>
   <optgroup key={key} label={label}>{[...new Set(listRecords.map(row=>row[key]).filter(Boolean))].map(value=><option key={value}>{value}</option>)}</optgroup>)}
 </select><button className="link-btn" onClick={()=>{setFilter('');search('')}}>清除</button></div>}
{isCustomerPage&&<div className="customer-list-results">
  <span aria-live="polite">共 {db.customers.length} 位客户，当前匹配 {rows.length} 位</span>
  {refreshError&&<span role="alert">刷新失败：{refreshError}，当前保留上次数据，请重试。</span>}
  {hasCustomerFilters&&<button type="button" className="link-btn" onClick={clearCustomerSearch}>清除搜索和筛选</button>}
</div>}
{pagedOrders&&orderList.error&&<p className="system-error" role="alert">{orderList.error}<button type="button" onClick={()=>orderList.refresh()}>重试</button></p>}
<div className="table-scroll" aria-busy={orderListBusy||archives.loading}><table className={'data-table'+(page==='advance'?' prepayments-table':'')+(isCustomerPage?' customer-table':'')+(salesMode&&page==='orders'?' sales-orders-table':'')}><thead><tr>{(page==='customers'?['客户名称','客户主体','客户预付款','负责人','客户状态','销售渠道','线上销售店铺&链接','联系人名称','联系人职位','联系人手机','联系人微信','操作']:page==='advance'?['订单编号','签单人','客户名称','订单类型','审批状态','备注','图片附件','预收款金额','创建时间','更新时间','操作']:['订单编号','签单人',...(pagedOrders?['提交人']:[]),'订单类型','审批状态','客户名称','回款状态','订单总额',...(salesMode?['累计已收','待回款']:[]),'备注','图片附件','创建时间','更新时间','聚水潭进度','操作']).map(h=><th key={h} aria-sort={pagedOrders&&h==='创建时间'?(orderDescending?'descending':'ascending'):undefined}>{page==='advance'?h.replaceAll('订单',''):h}{salesMode&&h==='订单编号'&&<span className="order-payment-inline"> / 回款状态</span>}</th>)}</tr></thead><tbody>{visibleRows.map(r=>{
 if(page==='advance'&&r.archiveOnly)return <LegacyPrepaymentRow key={r.id} row={r} onView={()=>archives.select(r.id)} Badge={Badge} Person={Person}>
  {r.businessOrder&&<OrderActionMenu orderId={r.businessOrder.id} orderNumber={orderNumber(r.businessOrder)} actions={actionsForOrder(r.businessOrder)} Icon={Icon} disabled={opening||submitting}/>}
 </LegacyPrepaymentRow>;
 const created=pagedOrders?orderCreatedTime(r.created):page==='advance'?orderCreatedTime(r.created).slice(0,16):r.created;
 const finance=page==='customers'||page==='advance'?null:orderFinance(r);
 const paymentBadge=finance&&<Badge tone={finance.tone}>{finance.status}</Badge>;
 return <tr key={r.id}>{page==='customers'?<><td title={r.name}>{r.name}{r.externalLinks?.length>0&&<small className="customer-identity-note" title={r.externalLinks.map(externalLinkLabel).join('；')}>{r.externalLinks.map(externalLinkLabel).join('；')}</small>}<LegacyCustomerNote customer={r}/></td><td title={r.entity||''}>{r.entity||'--'}</td><td>{money(r.balance)}</td><td><OwnerBadge name={r.owner}/></td><td><Badge>{r.status}</Badge></td><td><Badge tone={r.channel==='其他'?'lilac':'yellow'}>{r.channel}</Badge></td><td>{r.links||'--'}</td><td>{r.contact||'--'}</td><td>{r.position||'--'}</td><td>{r.phone||'--'}</td><td>{r.wechat||'--'}</td><td><button className="link-btn" disabled={opening} aria-busy={openingTarget==='customer:'+r.id} style={{minWidth:56}} onClick={()=>open('customer',r)}>{openingTarget==='customer:'+r.id?'打开中…':'编辑'}</button>{user.permissions.includes('business.write')&&<button className="link-btn" onClick={()=>deleteCustomer(r)}>删除</button>}</td></>:<>
 <td>
  <div className="order-number-line">
   <button type="button" className="order-id-link" aria-label={'查看订单 '+orderNumber(r)} title={orderNumber(r)} disabled={opening} onClick={()=>viewOrder(r)}>{orderNumber(r)}</button>
   <LegacyOrderTag order={r}/>
   {isTaxDeclarationOrder(r)&&<span className="tax-order-marker"><Badge tone="yellow">海外退税订单</Badge></span>}
  </div>
  {pagedOrders&&created&&<time className="order-created-at" dateTime={created.replace(' ','T')} title={'创建时间 '+created} aria-label={'创建时间 '+created}>{created.slice(0,16)}</time>}
  {salesMode&&<span className="order-payment-inline">{paymentBadge}</span>}
 </td>
 <td className={pagedOrders?'order-signer':undefined} title={r.owner}>{pagedOrders?(r.owner||'—'):<Person name={r.owner}/>}</td>
 {pagedOrders&&<td className="order-submitter" title={r.submitterName||'暂无建单记录'}>{r.submitterName||'—'}</td>}
 {page==='advance'?<><td><Badge>{r.customer}</Badge></td><td><Badge tone="green">{r.type==='预收款订单'?'预收款':r.type}</Badge></td><td><span className="tax-transfer-status">{(!isTaxDeclarationOrder(r)||approvals.records[r.id]||!taxTransfers.records[r.id])&&<ApprovalStatus order={r} record={approvals.records[r.id]} config={approvals.config} error={approvals.error} Badge={Badge}/>}{!orderOnly&&canDeclareOverseasTax&&isTaxDeclarationOrder(r)&&<TaxTransferStatus order={r} transfer={taxTransfers.records[r.id]} Badge={Badge}/>}</span></td></>:<><td><Badge tone={r.type==='预收款订单'?'green':'purple'}>{r.source==='jushuitan-settlement'?(r.settlement.cycle==='month'?'月结补录':'日结补录'):r.type}</Badge></td><td><span className="tax-transfer-status">{orderOnly||isTaxDeclarationOrder(r)&&!canDeclareOverseasTax?<Badge>{r.status} · 只读</Badge>:(!isTaxDeclarationOrder(r)||approvals.records[r.id]||!taxTransfers.records[r.id])&&<OrderListApprovalStatus shipment={jst.records[r.id]} onReview={()=>viewOrder(r,'review')} disabled={opening||submitting||Boolean(approvals.busy[r.id])} order={r} record={approvals.records[r.id]} config={approvals.config} error={approvals.error} Badge={Badge}/>}{!orderOnly&&r.editDraftBy&&r.status==='已批准'&&user.permissions.includes('business.write')&&<button type="button" className="order-edit-draft" disabled={opening||submitting} onClick={()=>openApprovedEdit(r)} aria-label={'改单待确认，查看订单 '+orderNumber(r)+' 的修改方案'}>改单待确认</button>}{!orderOnly&&!r.editDraftBy&&r.editApproval&&<button type="button" className="order-id-link" disabled={opening} onClick={()=>viewOrder(r,'edit')}>{r.editApproval}</button>}{!orderOnly&&r.notesApproval&&<button type="button" className="order-id-link" disabled={opening} onClick={()=>viewOrder(r,'notes')}>{r.notesApproval}</button>}{!orderOnly&&canDeclareOverseasTax&&isTaxDeclarationOrder(r)&&<TaxTransferStatus order={r} transfer={taxTransfers.records[r.id]} Badge={Badge}/>}</span></td><td title={r.customer}><Badge>{r.customer}</Badge></td>
 <td>{paymentBadge}</td>
 <td><OrderListAmount order={r} shipment={jst.records[r.id]}/></td>{salesMode&&<><td>{isTaxDeclarationOrder(r)?'—':dashboardMoney(finance.paid)}</td><td>{isTaxDeclarationOrder(r)||r.status==='已驳回'?'—':finance.difference!==undefined?<span>{finance.difference<0?'超收待核':'差额待核'} {dashboardMoney(finance.difference===null?null:Math.abs(finance.difference))}</span>:dashboardMoney(finance.outstanding)}</td></>}</>}<td>{r.note||'--'}</td><td>{r.attachments?.length?<div className="order-list-attachments">{r.attachments.map((a,i)=>r.type!=='预收款订单'||privateVoucherUrl(a.url)?<BusinessImage key={a.url+'-'+i} preview className="attachment" src={a.url} alt={a.name||"图片附件"} title={a.name}/>:<span key={i}>历史凭证暂不可预览</span>)}</div>:'--'}</td>{<>{page==='advance'&&<td>¥ {r.total}<small className="prepayment-payment-method-note">{prepaymentMethodNote(r)}</small>{jst.records[r.id]?.effectiveOrder&&<small className="form-hint">当前执行 ¥ {Number(jst.records[r.id].effectiveOrder.total).toFixed(2)}</small>}</td>}<td title={r.created}>{created}</td><td title={r.updated}>{page==='advance'?orderCreatedTime(r.updated).slice(0,16)||'—':r.updated}</td>{page==='orders'&&<td>{orderJstProgress(r)}</td>}</>}<td><OrderActionMenu orderId={r.id} orderNumber={orderNumber(r)} actions={actionsForOrder(r)} Icon={Icon} disabled={opening||submitting}/>
</td></>}</tr>
})}</tbody></table>{!rows.length&&!archives.loading&&!archives.error&&!(pagedOrders&&(orderList.loading||orderList.error))&&<div className="empty">暂无符合条件的记录</div>}</div><Pagination total={totalRows} page={currentListPage} pageSize={pageSize} onPage={setListPage} onPageSize={setPageSize} pageSizes={isCustomerPage?[5,10,20,50]:pagedOrders?orderPageSizes:undefined}/></section>}</OrderListPanel>}</>}</WorkspaceShell>
{page==='advance'&&<LegacyPrepaymentDetail row={listRecords.find(row=>row.archiveOnly&&row.id===archives.selectedId)}
 onClose={()=>archives.select(null)} DialogLayer={DialogLayer} Icon={Icon} Badge={Badge}/>}
<CustomerImportDialog open={customerImportOpen} onClose={()=>setCustomerImportOpen(false)} api={api} uploadFile={uploadCustomerFile} customers={formData.customers} owners={memberNames} environment={jst.config?.environment||'production'} DialogLayer={DialogLayer} Icon={Icon} onImported={result=>{setDatabase(previous=>Number(result.state.revision)>=Number(previous.revision)?result.state:previous);setCustomerImportOpen(false);clearCustomerSearch();toast(`客户导入完成：新增 ${result.summary.created}，关联 ${result.summary.linked}，跳过 ${result.summary.skipped}`)}}/>
{receiptEntry&&<ReceiptOrders entryOnly api={api} db={formData} Icon={Icon} save={save} DialogLayer={DialogLayer} paymentMethods={paymentMethods} approvals={receiptApprovals} canRegister={canRegisterReceipt} attempt={receiptAttempt} onAttemptChange={setReceiptAttempt} initialOrderId={typeof receiptEntry==='string'?receiptEntry:undefined} shipments={jst.records} onEntryClose={()=>setReceiptEntry(false)} onRegistered={record=>{setReceiptEntry(false);toast(record.direct?'收款已登记':record.status==='APPROVED'&&record.booked!==true?'收款审批已通过，入账待处理':'收款申请已记录：'+(receiptApprovalLabels[record.status]||'请查看审批状态'))}}/>}
<JushuitanSettlement open={settlementOpen} api={api} customers={formData.customers} customerNotice={entryNotice} owners={memberNames} submitter={user.displayName||user.name} approvals={approvals} DialogLayer={DialogLayer} Icon={Icon} onClose={closeSettlement} onCreated={result=>{const next=result.state;setDatabase(previous=>Number(next.revision)>=Number(previous.revision)?next:previous);if(result.approval)approvals.remember(result.approval);else approvals.retry();closeSettlement();toast('结算补录单已保存，'+(approvalLabels[result.approval?.status]||'请查看飞书审批状态'))}}/>
{editingApproved&&editorContext?.order&&<OrderEditRequest requesterName={user.displayName||user.name} key={editorContext.order.id} context={editorContext} api={api} DialogLayer={DialogLayer}
 onClose={()=>setEditingApproved(false)} onSubmitted={message=>{
   setEditingApproved(false);entryCache.clear();markDatabaseStale();
   if(pagedOrders)void orderList.refresh({afterInflight:true});else void refreshData({afterInflight:true});
   toast(message);
 }}/>}
{inquiry&&<OrderDetails orderOnly order={inquiry.order} submitterName={inquiry.order.submitterName}
 customer={inquiry.customer} products={inquiry.products} shipment={inquiry.shipment} approvals={approvals}
 readOnlyTax={isTaxDeclarationOrder(inquiry.order)} api={api} DialogLayer={DialogLayer} Badge={Badge} Icon={Icon}
 onClose={()=>setInquiry(null)}/>}
{detailsOrder&&<OrderDetails submitterName={detailsOrder.submitterName} focusChange={focusChange} onNotesSynced={result=>{void orderList.refresh({afterInflight:true});if(result.applicationStatus==='APPLIED')void refreshData({afterInflight:true})}} customers={db.customers} revision={db.revision} canReviewHistory={user.permissions.includes('system.manage')} onHistoryReviewed={state=>{setDatabase(state);setDetailsOrder(previous=>state.orders.find(order=>order.id===previous?.id)||previous)}} key={detailsOrder.id} order={db.orders.find(order=>order.id===detailsOrder.id)||detailsOrder} customer={db.customers.find(customer=>customer.id===detailsOrder.customerId)} products={db.products} approvals={approvals} taxTransfer={taxTransfers.records[detailsOrder.id]} taxError={taxTransfers.error} taxBusy={taxTransfers.busy[detailsOrder.id]} readOnlyTax={!canDeclareOverseasTax&&isTaxDeclarationOrder(detailsOrder)} onRetryTax={canDeclareOverseasTax&&user.permissions.includes('business.write')?()=>retryTaxOrder(detailsOrder):undefined} shipment={jst.records[detailsOrder.id]} api={api} DialogLayer={DialogLayer} Badge={Badge} Icon={Icon} onClose={()=>setDetailsOrder(null)} canRequestExternalApproval={user.permissions.includes('business.read')&&user.permissions.includes('business.write')} onShipmentUpdate={jst.update} canCreditPush={user.permissions.includes('business.write')&&user.permissions.includes('order.approve')} onCreditPush={body=>pushCreditOrder(detailsOrder.id,body)} onSubmitApproval={user.permissions.includes('business.write')?async order=>{const record=approvals.records[order.id];const result=await approvals.request(order.id,'submit',{orderUpdated:order.updated,...(record?.retryVersion?{retryVersion:record.retryVersion}:{})});if(result)toast(approvalLabels[result.status]||'飞书审批状态已更新')}:undefined}/>}
<JushuitanDocuments order={documentOrder} api={api} canSettle={user.permissions.includes('payment.write')&&!isCompletedLegacyOrder(documentOrder)} canWrite={user.permissions.includes('business.write')&&!isCompletedLegacyOrder(documentOrder)} Icon={Icon} DialogLayer={DialogLayer} onClose={()=>setDocumentOrder(null)}/>
{notesPreview.dialog}
<DialogLayer open={Boolean(cancelTarget)} label="取消已批准订单" onClose={()=>{if(!cancelBusy)setCancelTarget(null)}}>
 {cancelTarget&&<form className="modal" onSubmit={cancelApprovedOrder} onClick={e=>e.stopPropagation()}>
  <div className="modal-title"><h2>取消已批准订单</h2></div>
  <div className="modal-body">
   <p><strong>{orderNumber(cancelTarget.order)}</strong>　{cancelTarget.order.customer}　{money(cancelTarget.order.total)}</p>
   <p>聚水潭已取消。返回可保留 CRM 订单，确认后将重新核对出库及收款记录。作废后无法恢复，此单不再计入业绩和待回款，原飞书审批记录保留。</p>
   <label className="field"><span>取消原因<em>*</em></span><textarea name="reason" required maxLength={200} rows={3} disabled={cancelBusy} placeholder="如重复开单，请注明保留的订单号"/></label>
  </div>
  <div className="modal-footer"><button type="button" className="secondary" disabled={cancelBusy} onClick={()=>setCancelTarget(null)}>返回</button>
   <button type="submit" className="primary" style={{background:'#bf3636'}} disabled={cancelBusy}>{cancelBusy?'正在核对订单…':'确认取消订单'}</button></div>
 </form>}
</DialogLayer>
<ShipmentDialog onEditOrder={editFromShipment} requesterName={user.displayName||user.name} onCancellation={()=>{setJstOrder(null);void refreshVisibleData({afterInflight:true});toast('聚水潭和 CRM 订单均已取消')}} canRequestExternalApproval={user.permissions.includes('business.read')&&user.permissions.includes('business.write')} canSettle={user.permissions.includes('payment.write')} paymentMethods={paymentMethods} order={jstOrder} db={formData} api={api} record={jstOrder?jst.records[jstOrder.id]:null} config={jst.config} onUpdate={jst.update} onClose={()=>setJstOrder(null)} DialogLayer={DialogLayer} canWrite={user.permissions.includes('order.approve')&&user.permissions.includes('business.write')}/><DialogLayer open={Boolean(modal)} onClose={closeForm} kind={['order','payment'].includes(modal)?'drawer':'modal'}>{modal&&<form aria-busy={submitting||waitingForEntry} onSubmit={submit} onClick={e=>e.stopPropagation()} className={['order','payment'].includes(modal)?'drawer':'modal'}><div className="modal-title"><h2>{modal==='order'?(page==='advance'?(draft.id?'编辑预收款':'新建预收款'):(draft.id?(draftRework?(reworkNeedsCheck?'核对订单修改条件':'修改并重新提交'):orderCoreLocked?'修改订单备注和附件':'编辑订单'):'新建订单')):modal==='payment'?'编辑回款信息':modal==='customer'?(draft.id?'编辑客户':'新建客户'):draft.id?'编辑记录':'创建记录'}</h2><button type="button" disabled={uploading||submitting||unconfirmed||revisionWorking} onClick={closeForm} aria-label="关闭"><Icon name="close" size={18}/></button></div><div className="modal-body">{modal==='order'&&<LegacyOrderSource order={draft} approval={draftApprovalRecord}/>} {orderERPBound&&!orderLocked&&!draftRework&&<p className="approval-lock-note">订单已登记聚水潭推送任务，核心信息暂时锁定。可单独保存备注和附件，重新发起审批时沿用已冻结的原资料。</p>}{needsNotesApproval&&<>
 <p className="approval-lock-note">备注和附件需提交飞书变更审批，通过后更新 CRM。原审批、发货备注及收款记录保持不变。</p>
 <OrderNotesApproval editing approval={notesApproval} disabled={submitting||unconfirmed} onSynced={result=>{if(result.applicationStatus==='APPLIED')setEditorConflict({error:'审批已生效，请重新核对最新订单'})}}/>
</>}{orderLocked&&!needsNotesApproval&&!unconfirmed&&<p className="approval-lock-note">{taxOrder?'海外退税订单国内审批中或已批准，全部订单内容已锁定。请在飞书撤回审批后再修改；国内通过后自动同步海外。':'订单已提交审批，核心信息已锁定，可补充备注和附件。修改备注和附件不会更新已提交的飞书审批内容。'}</p>}{modal==='order'&&draft.id&&draft.type==='销售订单'&&!taxOrder&&draft.source!=='jushuitan-settlement'&&<OrderRevisions key={'revision-'+draft.id} order={draft} api={api} stateRevision={editorContext?.revision??formData.revision} canWrite={user.permissions.includes('business.write')} busy={submitting||uploading||unconfirmed||editorReloading||Boolean(editorConflict)} showBlockedReason={Boolean(draftRework)} workflow={draftRework} footer={revisionFooter} onSynced={refreshRevisionContext} onCapability={revisionCapabilities} onReopened={revisionReopened} onActiveRevision={revisionActive} onBusyChange={revisionBusy}/>} {['order','payment'].includes(modal)&&draft.id&&<OrderChangeLog key={draft.id} orderId={draft.id} orderNumber={orderNumber(draft)} api={api}/>} {modal==='customer'?<><LegacyCustomerSource customer={draft}/>{customerFields('客户名称','name')}{customerFields('客户主体','entity')}<div className="read-field">客户预付款<p>{money(draft.balance)}</p><small>{isLegacyCustomer(draft)?'根据期初预收款、预收款和核销记录自动计算。':'根据预收款和核销记录自动计算。'}</small></div>{customerFields('负责人','owner',memberNames)}{customerFields('客户状态','status',['达成合作','跟进中','潜在客户','暂停合作'])}{customerFields('销售渠道','channel',['线下门店','淘宝店铺','其他','电商平台'])}<label className="field"><span>线上销售店铺&链接</span><div className="rich-toolbar">店铺名称与链接</div><textarea aria-label="线上销售店铺和链接" value={draft.links||''} onChange={e=>patch('links',e.target.value)} placeholder="请输入文本"/></label>{customerFields('联系人名称','contact')}{fields('联系人职位','position')}{customerFields('联系人手机','phone',null,'tel')}{fields('联系人微信','wechat')}<CustomerExternalLinks value={draft.externalLinks||[]} onChange={value=>patch('externalLinks',value)} disabled={!user.permissions.includes('business.write')} environment={jst.config?.environment||'production'}/></>:modal==='product'?<>{fields('产品长代码','code')}{fields('聚水潭 SKU 编码','jstSku')}{fields('产品名称','name',null,'text',true)}{fields('产品类型','category',['配件类','主机类','数码类','家电类','其他'])}{fields('单位','unit',['个','件','套','箱'])}<label className="field"><span>产品图片</span><FileDropZone label="上传产品图片" disabled={uploading||submitting||unconfirmed} accept="image/png,image/jpeg,image/gif,image/webp" onFiles={files=>upload(files,true)}>{draft.image&&<BusinessImage className="drop-image-preview" src={draft.image} alt="产品图片"/>}</FileDropZone><small>请上传 0MB-5MB 的图片</small></label>{fields('销售价','price',null,'number')}{fields('规格型号','model')}{fields('成本价','cost',null,'number')}</>:<>{modal==='payment'?<><div className="read-field">订单编号<p>{orderNumber(draft)}</p></div><div className="read-field">签单人<p><Person name={draft.owner}/></p></div><div className="read-field">客户名称<p><Badge>{draft.customer}</Badge></p></div></>:<>{draft.id?fields(page==='advance'?'类型':'订单类型','type',['销售订单','预收款订单','海外提货单'],'text',true):<div className="read-field">{page==='advance'?'类型':'订单类型'}<p>{page==='advance'?'预收款':'销售订单'}</p></div>}{fields('签单人','owner',memberNames,'text',true)}
{staffLoading&&<p className="form-hint" role="status">正在加载签单人名单…</p>}{staffError&&<p className="system-error" role="alert">签单人名单读取失败。<button type="button" className="link-btn" onClick={()=>setStaffVersion(version=>version+1)}>重新加载人员</button></p>}
<div className="read-field" data-order-submitter="">提交人<p>{draft.id?(editorContext?.submitterName||'暂无建单记录'):(user.displayName||user.name)}</p><small>首次保存时自动记录建单人</small></div><div>{draft.id&&!draft.customerId&&<p className="form-hint">历史客户：{draft.customer||'未填写'}。请重新选择客户以确认归属。</p>}{entryNotice}<OrderSelect disabled={waitingForEntry||submitting||orderCoreLocked} label="客户名称" required placeholder="请选择客户" searchPlaceholder="搜索客户名称、主体、联系人或电话" options={formCustomerOptions} value={draft.customerId||''} onChange={id=>patch('customerId',id)}/></div></>}
{modal==='order'&&canDeclareOverseasTax&&draft.type==='销售订单'&&draft.source!=='jushuitan-settlement'&&
 <label className="tax-declaration-option">
  <input type="checkbox" checked={taxOrder} disabled={submitting||orderCoreLocked||editingRevision}
   aria-labelledby="tax-order-label" aria-describedby="tax-order-hint" onChange={event=>patch('taxDeclaration',event.target.checked)}/>
  <span>
   <strong id="tax-order-label">海外退税订单</strong>
   <small id="tax-order-hint">国内飞书审批通过后，订单自动同步至海外，无需再次审批。收款和发货由海外处理。</small>
  </span>
 </label>}
{modal==='order'&&user.orderScopeEnabled&&draft.source!=='jushuitan-settlement'&&(draft.type!=='销售订单'||taxOrder)&&
 <OrderSelect label="订单归属店铺" value={draft.accessShopId||''} required={user.shopRestricted} placeholder={user.orderShops?.length?'请选择归属店铺':'暂无授权店铺'} searchPlaceholder="搜索店铺名称或编号"
  options={(user.orderShops||[]).map(shop=>({value:shop.id,label:shop.name,detail:'编号 '+shop.id}))}
  disabled={submitting||orderCoreLocked||Boolean(draft.id&&(draft.status!=='草稿'||draft.approvalRequestId))}
  onChange={value=>patch('accessShopId',value)}/>}
{modal==='order'&&isSalesApprovalOrder(draft)&&<OrderWarehousePicker api={api} assignedShops={user.orderShops} order={draft} owner={draft.owner} value={draft.approvalDraft} disabled={submitting||orderCoreLocked} onChange={(value,shopAssignment)=>patch('approvalDraft',value,shopAssignment)}/>}{(modal==='order'||draft.type!=='预收款订单')&&<><div className="field"><div className="order-editor-products-tools"><span>{modal==='payment'?'产品明细':draft.type==='预收款订单'?'产品明细（选填）':'订单产品明细'} {draft.type!=='预收款订单'&&<em>*</em>}</span>{modal==='order'&&<button type="button" className="link-btn" disabled={productPickerDisabled} onClick={()=>setBulkProducts(true)}>添加产品明细</button>}</div>
 <WarehouseProductStatus catalog={productCatalog} name={plannedWarehouse?.warehouseName} lines={draft.items}/>
 <div className="line-items"><div className="line-head"><span></span><span>产品名称</span><span>规格型号</span><span>数量</span><span>销售价</span><span>总金额</span></div>{draft.items.map((item,i)=><div className="line-row" key={i}><span className="row-index">{i+1}</span>{modal==='payment'?<span>{formData.products.find(p=>p.id===item.product)?.name||'--'}</span>:<button type="button" disabled={productPickerDisabled} aria-invalid={productCatalog.missing.has(item.product)||undefined} className="payment-picker-trigger product-batch-trigger" aria-label={'选择产品（第'+(i+1)+'行）'} title="添加商品" onClick={()=>setBulkProducts(true)}><span>{formData.products.find(p=>p.id===item.product)?.name||'请选择产品'}</span><Icon name="chevron" size={14}/></button>}<span>{formData.products.find(p=>p.id===item.product)?.model||'--'}</span>{['qty','price'].map(k=>modal==='payment'?<span key={k}>{item[k]}</span>:<input disabled={submitting||orderCoreLocked} key={k} aria-label={k==='qty'?'数量':'销售价'} type="number" min={k==='qty'?0.000001:0} step="any" value={item[k]} onChange={e=>patch('items',draft.items.map((x,n)=>n===i?{...x,[k]:e.target.value}:x))}/>)}<span className="line-total" aria-label={'总金额（第'+(i+1)+'行）'}>{orderTotal([item])===null?'—':'¥ '+orderTotal([item]).toFixed(2)}</span>{modal!=='payment'&&(draft.type==='预收款订单'||draft.items.length>1||productCatalog.missing.has(item.product))&&<button type="button" className="remove-line" disabled={submitting||orderCoreLocked} onClick={()=>patch('items',draft.items.filter((_,n)=>n!==i))} aria-label={'移除产品明细（第'+(i+1)+'行）'}><Icon name="close" size={18}/></button>}</div>)}{!draft.items.length&&<p className="form-hint">暂无产品明细，可点击“添加产品明细”选择商品。</p>}</div></div>
 {salesAmounts?<div className="order-editor-amounts">
  <label className="field"><span>运费（客户承担，元）</span>
   <input name="freight" aria-label="运费" type="number" inputMode="decimal" min="0" max="999999999999.99" step="0.01" placeholder="0.00"
    value={draft.freight??0} onChange={e=>patch('freight',e.target.value)} disabled={submitting||orderCoreLocked}
    aria-invalid={salesAmounts.freight===null||undefined}/>
  </label>
  <div className="read-field">商品合计<p>{salesAmounts.goods===null?'—':money(salesAmounts.goods)}</p></div>
  <div className="read-field">订单总额<p aria-live="polite">{salesAmounts.total===null?'—':money(salesAmounts.total)}</p></div>
  <label className="field freight-mode-field"><span>聚水潭运费处理方式</span>
    <select name="freightMode" aria-label="聚水潭运费处理方式" value={draft.freightMode??'SEPARATE'}
     onChange={event=>patch('freightMode',event.target.value)} disabled={submitting||orderCoreLocked}>
     <option value="SEPARATE">独立运费</option>
     <option value="PRODUCT">运费链接商品</option>
     <option value="ALLOCATED">分摊至商品单价</option>
    </select>
    <small>{draft.freightMode==='PRODUCT'?'推送时自动添加运费链接商品 EMIE20190515001，数量 1。':
      draft.freightMode==='ALLOCATED'?'推送时按商品金额比例分摊运费，商品数量和订单总额保持一致。':'推送时运费保留为聚水潭独立运费。'}</small>
  </label>
 </div>:<div className="read-field">{draft.type==='预收款订单'?'商品明细合计':'订单总额'}<p>¥ {modal==='payment'?draft.total:(orderTotal(draft.items)??0).toFixed(2)}</p>{draft.type==='预收款订单'&&<small>预收款金额独立填写，添加商品不会改变预收款金额。</small>}</div>}</>}{modal==='payment'&&<><div className="read-field">回款状态<p><Badge tone="warning">{draft.paid?'部分回款':'待回款'}</Badge></p></div><p>已收款 ¥ {draft.paid}　待收款 ¥ {(draft.total-draft.paid).toFixed(2)}</p>{fields('本次收款金额','payment',null,'number',true)}{<div><OrderSelect label="收款方式" required disabled={submitting} placeholder="请选择收款方式" options={[...paymentMethods,...(draft.type==='预收款订单'||draft.source==='jushuitan-settlement'?[]:['预收款核销'])].map(value=>({value,label:value}))} value={draft.method||''} onChange={value=>patch('method',value)}/></div>}</>}{modal==='payment'&&draft.source==='jushuitan-settlement'&&fields('实际到账日期','receivedOn',null,'date',true)}{needsNotesApproval&&<p className="form-hint order-detail-note">原备注　{editorContext?.order?.note||'无'}　·　原附件 {editorContext?.order?.attachments?.length||0} 张</p>}
{fields(needsNotesApproval?'修改后备注':'备注','note')}
{needsNotesApproval&&<label className="field"><span>变更原因<em>*</em></span><textarea name="notesChangeReason" rows={2} required maxLength={200} placeholder="说明修改备注或附件的原因" disabled={notesBlocked||unconfirmed||submitting}/></label>}{modal==='order'&&!taxOrder&&!orderLocked&&!orderERPBound&&draft.type==='销售订单'&&draft.source!=='jushuitan-settlement'&&<p className="form-hint">该备注会传至聚水潭，供仓库发货参考。</p>}{modal==='order'&&draft.type==='预收款订单'?<ReceiptVoucherUpload value={draft.attachments||[]} onChange={images=>patch('attachments',images)} disabled={notesBlocked||submitting||unconfirmed||editorReloading||Boolean(editorConflict)} onBusyChange={setUploading}/>:<div className="field"><span>图片附件</span><FileDropZone label="上传图片附件" disabled={uploading||submitting||revisionWorking||unconfirmed||Boolean(editorConflict)||editorReloading||taxLocked||pendingTaxLocked||notesBlocked} accept="image/png,image/jpeg,image/gif,image/webp" multiple onFiles={upload}/><div className="attachment-list">{draft.attachments?.map((a,i)=><span key={a.url+'-'+i}><BusinessImage preview src={a.url} alt={a.name||"图片附件"}/><button className="remove-attachment" type="button" disabled={submitting||revisionWorking||unconfirmed||editorReloading||Boolean(editorConflict)||taxLocked||pendingTaxLocked||notesBlocked} onClick={()=>patch('attachments',draft.attachments.filter((_,n)=>n!==i))} aria-label={'删除附件 '+(a.name||i+1)}><Icon name="close" size={18}/></button></span>)}</div></div>}{modal==='order'&&draft.type==='预收款订单'&&<PrepaymentPaymentDetails
 order={frozenAttemptOrder(approvalAttempt.current)||draft}
 methods={paymentMethods} loading={paymentMethodsLoading} error={paymentMethodsError} disabled={submitting||orderCoreLocked||uploading}
 locked={orderCoreLocked} onChange={value=>patch('paymentDetails',value)} onRefresh={()=>setPaymentMethodsVersion(value=>value+1)} Icon={Icon}/>}{modal==='order'&&<ApprovalFormFields prepaymentDetails={draft.type==='预收款订单'} key={'fields-'+(draft.id||'new')} order={draft} config={formApprovalConfig} disabled={submitting||orderCoreLocked} customer={formData.customers.find(customer=>customer.id===draft.customerId)} products={formData.products} onChange={value=>patch('approvalDraft',value)} onDiscountChange={(index,value)=>patch('items',draft.items.map((item,position)=>position===index?{...item,approvalDiscount:value}:item))}/>} {modal==='order'&&(!taxOrder||draftApprovalRecord||!taxTransfers.records[draft.id])&&<ApprovalFlow key={draft.id||'new'} order={draft} approvals={formApprovals} api={api} Badge={Badge}/>} {modal==='order'&&taxOrder&&draft.id&&<TaxTransferSummary order={draft} transfer={draftTaxTransfer} error={taxTransfers.error} Badge={Badge}/>}</>}{modal==='order'&&editorConflict&&<OrderEditorConflict value={editorConflict} loading={editorReloading} onReload={reloadEditorConflict} onChange={setEditorConflict} onApply={applyEditorReview}/>} {submitError&&<p className="system-error approval-submit-error" role="alert">{submitError}</p>}</div><div className="modal-footer"><button type="button" className="secondary" disabled={uploading||submitting||unconfirmed||revisionWorking} onClick={closeForm}>取消</button>{modal==='order'&&!orderCoreLocked&&user.permissions.includes('business.write')&&<button type="button" className="secondary" disabled={waitingForEntry||uploading||submitting||Boolean(editorConflict)||editorReloading||revisionWorking||unconfirmed} onClick={e=>submit(e,'草稿')}>保存草稿</button>}{modal==='order'&&(orderERPBound||reworkNeedsCheck)&&!orderLocked&&user.permissions.includes('business.write')&&<button type="button" className="secondary" disabled={uploading||submitting||Boolean(editorConflict)||editorReloading||revisionWorking||unconfirmed} onClick={e=>submit(e,'备注和附件')}>保存备注和附件</button>}{reworkNeedsCheck&&!unconfirmed?<span className="revision-footer" ref={setRevisionFooter}/>:<button className="primary" type="submit" disabled={waitingForEntry||uploading||submitting||Boolean(editorConflict)||editorReloading||revisionWorking||taxLocked||pendingTaxLocked||notesBlocked||reworkNeedsCheck||(!needsNotesApproval&&Boolean(productCatalog.problem))||Boolean(orderSubmissionProblem)||Boolean(prepaymentMethodProblem)||!user.permissions.includes(modal==='payment'?'payment.write':'business.write')}>{submitting?'正在提交…':uploading?'图片上传中…':unconfirmed?'重试本次提交':modal==='order'&&draftRework?'修改后重新提交':needsNotesApproval?'预览变更审批':modal==='order'&&orderLocked?'保存备注和附件':modal==='order'&&taxOrder?'提交国内飞书审批':modal==='order'&&draft.type==='销售订单'&&draft.source!=='jushuitan-settlement'?(orderERPBound?'重新发起飞书审批':'提交订单'):modal==='order'&&isApprovalOrder(draft)?'提交飞书审批':'提交'}</button>}</div></form>}</DialogLayer>
<BulkProductPicker key={productCatalog.warehouseId} open={bulkProducts&&editProducts&&!productPickerDisabled}
 onClose={()=>setBulkProducts(false)} onConfirm={ids=>{patch('items',addOrderProducts(draft.items,productCatalog.available,ids));setBulkProducts(false)}}
 products={productCatalog.available} stock={productCatalog.stock} warehouseName={productCatalog.name||plannedWarehouse?.warehouseName||'仓库 '+productCatalog.warehouseId}
 DialogLayer={DialogLayer} Icon={Icon}/>
<DialogLayer open={admin} onClose={()=>setAdmin(false)}><div className="management" onClick={e=>e.stopPropagation()}><div className="modal-title"><h2>本地数据管理</h2><button onClick={()=>setAdmin(false)} aria-label="关闭"><Icon name="close" size={18}/></button></div><div className="modal-body"><div className="management-actions">{user.role==='管理员'&&<><button className="secondary" onClick={async()=>{try{const backup=await api('backup');const url=URL.createObjectURL(new Blob([JSON.stringify(backup,null,2)],{type:'application/json'}));const a=document.createElement('a');a.href=url;a.download='亿觅CRM备份-'+new Date().toISOString().slice(0,10)+'.json';a.click();URL.revokeObjectURL(url)}catch(e){toast(e.message)}}}>备份全部业务数据</button><FileDropZone label="恢复备份" accept="application/json,.json" onFiles={async files=>{try{const backup=JSON.parse(await files[0].text());if(!confirm('恢复会替换当前全部业务数据和收款流水。请先备份当前数据。确认恢复？'))return;await api('restore',backup);location.reload()}catch(e){toast(e.message)}}}/></>}</div><h3>收款流水</h3><div className="table-scroll"><table className="ledger"><thead><tr>{['时间','订单','客户','金额','方式','操作人'].map(x=><th key={x}>{x}</th>)}</tr></thead><tbody>{receipts.map(r=><tr key={r.id}><td>{new Date(r.time).toLocaleString()}</td><td>{r.orderNumber||orderNumberForId(r.orderId||r.order,db.orders)}</td><td>{r.customer}</td><td>¥ {r.amount}</td><td>{r.method}</td><td>{r.operator}</td></tr>)}</tbody></table>{!receipts.length&&<p>暂无收款流水</p>}</div><h3>操作日志</h3>{logs.map(r=><p key={r.time+r.action}>{new Date(r.time).toLocaleString()} · {r.user} · {r.action}</p>)}</div></div></DialogLayer>{message&&<div className="toast">✓ {message}</div>}</>}
createRoot(document.getElementById('root')).render(<AuthBoundary>{(user,onLogout)=><App key={workspaceIdentity(user)} user={user} onLogout={onLogout}/>}</AuthBoundary>);
