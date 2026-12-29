import React,{useEffect,useRef,useState} from 'react';
import {workspaceIdentity} from './authApi';
import Pagination from './Pagination';
import {
  retailFilters,retailMarkets,retailMonthToDate,retailPeriod,retailPeriodError,retailReportPath,retailTime,
  retailCount as count,retailMoney as money,orderStatus,refundStatus,retailSaleStatuses,RETAIL_CUSTOMER_NAME,
} from './retailModel';
import './retail.css';

const views={overview:'零售看板',orders:'零售订单',products:'商品销量',buyers:'消费者分析',customers:'客户档案',shops:'店铺管理'};
const shopSaleStatuses=shop=>shop.saleStatuses||['Sent'];
const syncing=shop=>shop.enabled&&['IDLE','RUNNING'].includes(shop.sync?.status);
const messageOf=error=>error?.message||'请求失败，请稍后重试';

// A new path must never render the previous shop's results, even before effect cleanup.
function useRead(api,path,refresh){
  const [result,setResult]=useState(null);
  useEffect(()=>{
    if(!path){setResult(null);return}
    const ctrl=new AbortController();
    setResult(old=>({api,path,loading:true,data:old?.api===api&&old.path===path?old.data:null}));
    api(path,undefined,{signal:ctrl.signal}).then(data=>{
      if(ctrl.signal.aborted) return;
      if(!data||!(path.startsWith('retail/report?')
        ?data.summary&&Array.isArray(data.rows)&&Array.isArray(data.trend)&&Array.isArray(data.byShop)
        :Array.isArray(data.shops)))
        throw Error('零售数据不完整，请刷新重试');
      setResult({api,path,data});
    }).catch(e=>{
      if(!ctrl.signal.aborted) setResult({api,path,error:messageOf(e)});
    });
    return ()=>ctrl.abort();
  },[api,path,refresh]);
  return result?.api===api&&result.path===path?result:{loading:!!path};
}

export default function RetailWorkspace(props){
  const {user}=props;
  if(!user.permissions.includes('retail.read')) return null;
  return <RetailPage {...props} key={workspaceIdentity(user)}/>;
}

function RetailPage({api,user,Icon,DialogLayer}){
  const [selection,setQuery]=useState(()=>({monthToDate:true,view:'overview',basis:'order',market:'ALL',shopId:'',filter:'ALL',page:1,q:'',sku:'',customer:'',periodCustomer:''}));
  const query=selection.monthToDate?{...selection,...retailMonthToDate()}:selection;
  const [stamp,reload]=useState(0);
  const [tick,poll]=useState(0);
  const [editor,edit]=useState(null);
  const [busy,lock]=useState('');
  const [notice,notify]=useState(null);
  const pending=useRef(false);
  const config=useRead(api,'retail/shops',stamp+tick);
  const shops=config.data?.shops||[];
  const canManage=config.data?.canManage&&user.permissions.includes('retail.manage');
  const {view,market}=query;
  const invalid=retailPeriodError(query);
  const marketShops=shops.filter(s=>market==='ALL'||s.market===market);
  const selected=marketShops.filter(s=>!query.shopId||s.id===query.shopId);
  const waiting=shops.some(syncing);
  const version=JSON.stringify([stamp,selected.map(s=>[s.id,s.revision,s.sync?.lastSuccessAt])]);
  const report=useRead(api,view!=='shops'&&selected.length&&!invalid?retailReportPath(query):'',version);
  function update(changes){
    const changesDate='start' in changes||'end' in changes;
    setQuery(old=>({...old,...(changesDate&&old.monthToDate?retailMonthToDate():{}),
      page:1,monthToDate:!changesDate&&old.monthToDate,...changes}));
  }
  function go(next,changes={}){
    update({view:next,filter:'ALL',q:'',sku:'',customer:'',periodCustomer:'',returnTo:null,...changes});
    notify(null);
  }
  const refresh=()=>reload(n=>n+1);
  useEffect(()=>{
    if(config.loading||busy) return;
    const timer=setTimeout(()=>poll(n=>n+1),waiting?5000:60000);
    return ()=>clearTimeout(timer);
  },[config.loading,busy,waiting,tick]);
  async function save(path,body){
    if(!canManage||pending.current) return;
    pending.current=true;
    lock(body.id);
    notify(null);
    try{
      await api(path,body);
      edit(null);
      notify({text:path==='retail/sync'?'同步任务已提交，可在店铺列表查看进度。':'店铺设置已保存。'});
      refresh();
    }catch(e){
      notify({text:messageOf(e),error:true});
      if(e.status===403||e.status===409){edit(null);refresh()}
    }finally{pending.current=false;lock('')}
  }
  function openEditor(shop){
    notify(null);
    edit(shop);
  }
  const loading=config.loading||report.loading;
  const error=config.error||report.error;
  const showIssue=selected.some(s=>s.enabled&&s.sync?.status==='FAILED');
  return <div className="retail">
    <header className="page-heading">
      <div><div className="breadcrumb">零售业务 <span>/</span> 零售管理</div>
        <h1>零售管理</h1>
        <p>聚水潭店铺订单 · 自动汇总销售额和消费者档案</p>
      </div>
      <button className="secondary" type="button" disabled={loading||!!busy} onClick={refresh}><Icon name="clock" size={15}/>刷新</button>
    </header>
    <div className="rt-tabs" role="tablist" aria-label="零售管理视图">
      {Object.entries(views).map(([id,label],index)=><button key={id} type="button" role="tab" id={'rt-tab-'+id}
        aria-selected={view===id} aria-controls="rt-panel" tabIndex={view===id?0:-1}
        onClick={()=>{if(view!==id)go(id)}}
        onKeyDown={e=>{
          const ids=Object.keys(views);
          const pos={ArrowLeft:(index+ids.length-1)%ids.length,ArrowRight:(index+1)%ids.length,Home:0,End:ids.length-1}[e.key];
          if(pos===undefined)return;
          e.preventDefault();
          document.getElementById('rt-tab-'+ids[pos])?.focus();
          go(ids[pos]);
        }}>{label}{id==='shops'&&waiting&&<span className="rt-dot" aria-label="同步中"/>}</button>)}
    </div>
    <section id="rt-panel" role="tabpanel" aria-labelledby={'rt-tab-'+view} aria-busy={!!loading}>
      {notice&&!editor&&<div className={'rt-note '+(notice.error?'rt-error':'')} role={notice.error?'alert':'status'}>{notice.text}</div>}
      {view!=='shops'&&!!shops.length&&<>
        <Filters {...{query,update,go,invalid,Icon}} shops={marketShops} hasUnknown={shops.some(s=>s.market==='UNKNOWN')}/>
        {showIssue&&<div role="alert" className="rt-note rt-warn">部分店铺同步失败，数据可能不完整。<button className="link-btn" onClick={()=>go('shops')}>查看店铺</button></div>}
        {selected.some(syncing)&&<div className="rt-note" role="status">店铺正在同步，完成后会自动刷新。<button className="link-btn" onClick={()=>go('shops')}>查看进度</button></div>}
      </>}
      {error?<Empty title={error} retry={refresh} error/>:
        !config.data?<Empty title="正在读取店铺…"/>:
        view==='shops'?<ShopList {...{shops,canManage,Icon,busy,openEditor,save}} environment={config.data.environment}/>:
        !shops.length?<Empty title="尚无可查看的零售店铺" detail={canManage?'选择聚水潭中的零售店铺，启用后自动读取近 30 天更新的订单。':'请联系管理员配置零售店铺及访问范围。'}
          action={canManage&&<button className="primary" onClick={()=>go('shops')}><Icon name="settings" size={16}/>配置店铺</button>}/>:
        !marketShops.length?<Empty title={market==='UNKNOWN'?'暂无未分类的店铺':'暂无可查看的'+retailMarkets[market]+'店铺'}
          action={<button className="secondary" onClick={()=>go(query.returnTo?.view||view,{market:'ALL',shopId:''})}>查看全部市场</button>}/>:
        !selected.length?<Empty title="所选店铺已不可用" action={<button className="secondary" onClick={()=>query.customer||query.periodCustomer?go(query.customer?'customers':'buyers',{shopId:''}):update({shopId:''})}>查看全部店铺</button>}/>:
        invalid?null:
        !report.data?<Empty title="正在读取零售数据…"/>:
        <RetailReport {...{query,update,go,Icon,DialogLayer}} data={report.data} shops={selected}/>}
    </section>
    <DialogLayer open={!!editor&&!!canManage} label={editor?.id?'修改店铺设置':'添加零售店铺'} onClose={()=>{if(!busy)openEditor(null)}}>
      {editor&&<ShopEditor api={api} Icon={Icon} shop={editor} configured={shops} busy={!!busy}
        error={notice?.error?notice.text:''} close={()=>openEditor(null)} onSave={body=>save('retail/shops',body)}/>}
    </DialogLayer>
  </div>;
}

function Empty({title,detail,error,retry,action}){
  return <div className={'rt-empty '+(error?'rt-error':'')} role={error?'alert':'status'}>
    <strong>{title}</strong>{detail&&<p>{detail}</p>}
    {retry&&<button type="button" className="secondary" onClick={retry}>重试</button>}{action}
  </div>;
}

function Filters({shops,hasUnknown,query,update,go,invalid,Icon}){
  const {market,basis,shopId,start,end,filter,q,sku,customer,periodCustomer}=query;
  const selectedCustomer=customer||periodCustomer;
  const archive=query.view==='customers';
  const [text,setText]=useState(q);
  useEffect(()=>setText(q),[q,query.view]);
  return <div className="rt-filters">
    <div className="rt-controls">
      <div className="rt-market" role="group" aria-label="客户市场">
        客户市场
        <div>{Object.entries(retailMarkets).map(([key,label])=>
          (key!=='UNKNOWN'||hasUnknown||market===key)&&<button type="button" key={key}
            aria-pressed={market===key} disabled={!!selectedCustomer}
            onClick={()=>{if(market!==key)update({market:key,shopId:''})}}>{label}</button>)}</div>
      </div>
      <label className="rt-shop-filter">店铺<select value={shopId} disabled={!!selectedCustomer} onChange={e=>update({shopId:e.target.value})}>
        <option value="">全部店铺</option>
        {shops.map(s=><option key={s.id} value={s.id}>{s.name} · {s.id}{s.enabled?'':'（停用）'}</option>)}
      </select></label>
      {!archive&&!customer&&<><label>日期口径<select value={basis} onChange={e=>update({basis:e.target.value})}>
        <option value="order">下单日</option><option value="ship">发货日</option>
      </select></label>
      <div className="rt-range">
        <div className="rt-dates">
          <input type="date" aria-label="开始日期" value={start} onChange={e=>update({start:e.target.value})}/>
          <span>至</span>
          <input type="date" aria-label="结束日期" value={end} onChange={e=>update({end:e.target.value})}/>
        </div>
        <div className="rt-actions">
          <button type="button" aria-pressed={query.monthToDate} className="link-btn" onClick={()=>update({monthToDate:true})}>本月</button>
          {[7,30].map(days=>{
          const range=retailPeriod(days);
          return <button type="button" key={days} aria-pressed={!query.monthToDate&&start===range.start&&end===range.end}
            className="link-btn" onClick={()=>update(range)}>近 {days} 天</button>;
        })}</div>
      </div></>}
      {selectedCustomer&&<><span className="rt-pill">{RETAIL_CUSTOMER_NAME}</span><button type="button" className="link-btn" onClick={()=>go(customer?'customers':'buyers',query.returnTo)}>{customer?'返回客户档案':'返回消费者分析'}</button></>}
    </div>
    {archive&&<form className="rt-controls rt-query" onSubmit={e=>{e.preventDefault();update({q:text.trim()})}}>
      <input type="search" value={text} onChange={e=>{setText(e.target.value);if(!e.target.value&&q)update({q:''})}} maxLength={512}
        aria-label="搜索客户档案" placeholder="客户名称"/>
      <button className="secondary" type="submit"><Icon name="search" size={15}/>查询</button>
      {(text||q)&&<button type="button" className="link-btn" onClick={()=>{setText('');update({q:''})}}>清除搜索</button>}
    </form>}
    {query.view==='orders'&&!selectedCustomer&&<form className="rt-controls rt-query" onSubmit={e=>{e.preventDefault();update({q:text.trim()});setText(text.trim())}}>
      {sku&&<button type="button" className="rt-sku" aria-label="清除 SKU 筛选" onClick={()=>update({sku:''})}>
        <span>SKU 精确匹配 · {sku}</span><Icon name="close" size={14}/>
      </button>}
      <label>分类<select value={filter} onChange={e=>update({filter:e.target.value})}>
        {Object.entries(retailFilters).map(([key,title])=><option key={key} value={key}>{title}</option>)}
      </select></label>
      <input type="search" value={text} onChange={e=>{setText(e.target.value);if(!e.target.value&&q)update({q:''})}} maxLength={512}
        aria-label="搜索零售订单" placeholder="订单号、SKU 或客户名称"/>
      <button className="secondary" type="submit"><Icon name="search" size={15}/>查询</button>
      {(filter!=='ALL'||text||q||sku)&&<button type="button" className="link-btn" onClick={()=>{setText('');update({q:'',filter:'ALL',sku:''})}}>清除订单筛选</button>}
    </form>}
    {query.view==='orders'&&filter==='UNMATCHED'&&<div className="rt-muted">包括已取消、已替换等明细。可在订单详情中查看待匹配的商品编码。</div>}
    {invalid&&<div className="rt-error" role="alert">{invalid}</div>}
  </div>;
}

function MarketTag({market}){
  return <span className={'rt-pill rt-market-tag '+(market==='OVERSEAS'?'good':market==='DOMESTIC'?'':'muted')}>
    {retailMarkets[market]||retailMarkets.UNKNOWN}
  </span>;
}

function ShopList({shops,canManage,Icon,busy,openEditor,save,environment}){
  const enabled=shops.filter(s=>s.enabled).length;
  return <section className="panel rt-box">
    <header><div><h2>已配置店铺</h2><p>聚水潭{environment==='production'?'正式环境':'沙箱环境'} · 启用 {enabled} 家 · 每 15 分钟自动同步</p></div>
      {canManage&&<button type="button" className="primary" disabled={!!busy} onClick={()=>openEditor({})}><Icon name="plus" size={15}/>添加店铺</button>}
    </header>
    {!shops.length?<Empty title={canManage?'添加第一家零售店铺':'暂无可查看的店铺'}
      detail={canManage?'请只选择面向消费者的店铺，避免将批发单混入零售统计。':'请联系管理员配置店铺及访问范围。'}/>:
    <div className="table-scroll"><table className="rt-table">
      <thead><tr><th>店铺 / 编号</th><th>来源</th><th>负责人</th><th>计入销售的状态</th><th>同步状态</th><th>上次成功</th>{canManage&&<th>操作</th>}</tr></thead>
      <tbody>{shops.map(s=>{
        const sync=s.sync||{};
        const failed=s.enabled&&sync.status==='FAILED';
        const state=s.enabled?{IDLE:'等待同步',RUNNING:'同步中',COMPLETE:'已同步',FAILED:'同步失败'}[sync.status]||'已启用':'已停用';
        return <tr key={s.id}>
          <td><b>{s.name}</b><MarketTag market={s.market}/><small>{s.site} · {s.id}</small></td>
          <td>{s.acceptedSource||<span className="rt-pill warn">待核对</span>}</td>
          <td>{s.owner||'未分配'}</td>
          <td>{shopSaleStatuses(s).map(orderStatus).join('、')}</td>
          <td><span className={'rt-pill '+(failed?'warn':!s.enabled?'muted':syncing(s)?'':'good')}>{state}</span>
            {sync.status==='RUNNING'&&s.enabled&&<small>已读取 {count(sync.processed)} 条</small>}
            {failed&&<small className="rt-error">{sync.error||'请稍后重试'}</small>}</td>
          <td>{retailTime(sync.lastSuccessAt)}</td>
          {canManage&&<td><div className="rt-actions">
            <button type="button" disabled={!!busy} className="link-btn" onClick={()=>openEditor(s)}>设置</button>
            {s.enabled&&<button type="button" disabled={!!busy||sync.status==='RUNNING'} className="link-btn"
              onClick={()=>save('retail/sync',{id:s.id})}>{busy===s.id?'提交中…':failed?'重新同步':'立即同步'}</button>}
          </div></td>}
        </tr>;
      })}</tbody>
    </table></div>}
  </section>;
}

function ShopEditor({api,Icon,shop,configured,busy,error,close,onSave}){
  const editing=!!shop.id;
  const [stamp,retry]=useState(0);
  const catalog=useRead(api,editing?'':'retail/catalog',stamp);
  const choices=(catalog.data?.shops||[]).filter(s=>!configured.some(c=>c.id===s.id));
  const [id,setId]=useState(shop.id||'');
  const [marketMode,setMarketMode]=useState(shop.marketMode||'AUTO');
  const [owner,setOwner]=useState(shop.owner||'');
  const [enabled,setEnabled]=useState(shop.enabled??true);
  const [saleStatuses,setSaleStatuses]=useState(()=>shopSaleStatuses(shop));
  const selected=editing?shop:choices.find(s=>s.id===id);
  return <form className="modal rt-editor" onSubmit={e=>{
    e.preventDefault();
    if(selected&&!busy&&saleStatuses.length) onSave({id:selected.id,owner:owner.trim(),enabled,revision:shop.revision??0,saleStatuses,marketMode});
  }}>
    <div className="modal-title"><h2>{editing?'修改店铺设置':'添加零售店铺'}</h2>
      <button type="button" aria-label="关闭" disabled={busy} onClick={close}><Icon name="close"/></button>
    </div>
    <div className="modal-body">
      {error&&<div className="rt-note rt-error" role="alert">{error}</div>}
      {editing?<b>{shop.name} · {shop.site} · {shop.id}</b>:
        catalog.error?<Empty title={catalog.error} error retry={()=>retry(n=>n+1)}/>:
        catalog.loading?<p role="status">正在读取聚水潭店铺…</p>:
        !choices.length?<p role="status">聚水潭目录中暂无可添加的店铺。</p>:
        <label className="field"><span>聚水潭店铺</span>
          <select value={id} disabled={busy} required onChange={e=>{setId(e.target.value);setMarketMode('AUTO')}}>
            <option value="">请选择零售店铺</option>
            {choices.map(s=><option key={s.id} value={s.id}>{s.name} · {s.site} · {s.id}{s.acceptedSource?'':'（来源待核对）'}</option>)}
          </select>
        </label>}
      {selected&&!selected.acceptedSource&&<div className="rt-note rt-warn">该平台的订单来源尚未验证，同步的记录将列为待核对，暂不计入销售。</div>}
      {selected&&<>
        <label className="field"><span>客户市场</span>
          <select value={marketMode} disabled={busy} onChange={e=>setMarketMode(e.target.value)}>
            <option value="AUTO">按平台自动识别（{retailMarkets[selected.defaultMarket]||retailMarkets.UNKNOWN}）</option>
            <option value="DOMESTIC">国内</option>
            <option value="OVERSEAS">海外</option>
          </select>
        </label>
        <p className="rt-market-help">该店铺的历史订单和客户档案也会按所选市场统计。</p>
        <label className="field"><span>运营负责人（选填）</span><input value={owner} maxLength={100} disabled={busy} onChange={e=>setOwner(e.target.value)} placeholder="仅作标注，不改变店铺访问权限"/></label>
        <fieldset className="rt-statuses" disabled={busy}>
          <legend>计入销售的订单状态</legend>
          <div>{Object.entries(retailSaleStatuses).map(([key,label])=><label key={key} className="rt-toggle">
            <input type="checkbox" checked={saleStatuses.includes(key)} onChange={e=>setSaleStatuses(old=>e.target.checked?[...old,key]:old.filter(status=>status!==key))}/>{label}
          </label>)}</div>
          <p>符合所选状态且金额和退款状态正常的订单自动计入销售，并按买家 ID 汇总客户。</p>
          {!saleStatuses.length&&<p className="rt-error" role="alert">请至少选择一个状态</p>}
        </fieldset>
        <label className="rt-toggle"><input type="checkbox" checked={enabled} disabled={busy} onChange={e=>setEnabled(e.target.checked)}/>启用自动同步</label>
        <p>{enabled?'首次读取近 30 天更新的订单，此后每 15 分钟同步。停用后保留历史记录。':'不再读取新数据，已同步的历史订单仍可查看。'}</p>
      </>}
    </div>
    <div className="modal-footer">
      <button type="button" className="secondary" onClick={close} disabled={busy}>取消</button>
      <button type="submit" className="primary" disabled={!selected||busy||!saleStatuses.length}>{busy?'保存中…':enabled&&!shop.enabled?'保存并启用':'保存'}</button>
    </div>
  </form>;
}

function paidAmount(item){
  if(item.buyerPaid!=null) return money(item.buyerPaid,item.currency);
  const unit=item.currency&&item.currency!=='UNKNOWN'?item.currency:'币种未标注';
  return <span className="rt-missing">{unit} · 实付缺失</span>;
}

function Amounts({values,field='buyerPaid'}){
  if(!values?.length) return '—';
  return values.map(item=><span className="rt-amount" key={item.currency}>
    {field==='buyerPaid'?paidAmount(item):money(item[field],item.currency)}
  </span>);
}

function Metric({label,value,hint,select}){
  const content=<><span>{label}</span><strong>{value}</strong><small>{hint}</small></>;
  return select?<button type="button" className="rt-metric" onClick={select}>{content}</button>:<div className="rt-metric">{content}</div>;
}

function BuyerCount({summary,archive=false,open,split}){
  const {buyers,repeatBuyers,buyersByMarket:markets}=summary;
  return <Metric label={archive?'累计客户数':'店内买家数'} value={count(buyers)} select={open} hint={<>
    {split&&markets&&<span className="rt-buyer-split">
      国内 {count(markets.DOMESTIC||0)} · 海外 {count(markets.OVERSEAS||0)}
      {!!markets.UNKNOWN&&' · 未分类 '+count(markets.UNKNOWN)}
    </span>}
    {open?'复购买家 '+count(repeatBuyers)+' 个':'同一编号跨店分别统计'}
  </>}/>;
}

function RetailReport({query,data,update,go,Icon,DialogLayer,shops}){
  const {view,basis}=query;
  const archive=view==='customers';
  const {summary:s,rows,total,page,pageSize}=data;
  const openOrders=(filter='ALL',params={})=>go('orders',{filter,...params,returnTo:params.customer||params.periodCustomer?query:null});
  const openShop=shopId=>update({shopId});
  const split=query.market==='ALL'&&!query.shopId;
  return <>
    <div className="rt-context">
      {archive||query.customer?'已同步的全部历史订单':`已同步订单 · 按${basis==='ship'?'发货日统计，无发货日期的记录不在范围内':'下单日统计'}`} · 北京时间 · 按店铺划分市场
    </div>
    {view==='overview'?<Overview data={data} shops={shops} openOrders={openOrders} openShop={openShop} go={go} split={split}/>:
      <>
        {(view==='buyers'||archive)&&<div className="rt-metrics">
          <BuyerCount summary={s} archive={archive} split={split}/>
          <Metric label="复购买家数" value={count(s.repeatBuyers)} hint={archive?'累计至少两单计入销售':'区间内至少两单计入销售'}/>
          <Metric label="复购买家占比" value={s.buyers?(100*s.repeatBuyers/s.buyers).toFixed(1)+'%':'—'} hint="仅统计有买家编号的订单"/>
          <Metric label="匿名订单" value={count(s.anonymous)} hint="缺少买家编号，不合并"/>
        </div>}
        <section className="panel rt-box">
          <header><div><h2>{query.customer||query.periodCustomer?'客户订单':views[view]}</h2><p>{view==='orders'?'可点开订单号查看商品和退款标记。':archive?'符合各店铺销售规则的订单自动建立客户档案，同店买家自动归集。':view==='buyers'?'按店铺归集消费者购买记录。':'按 SKU 汇总计入销售的商品数量，未匹配的编码保留在列表中。'}</p></div>
            {view==='products'&&!!s.unmatchedSkus&&<button type="button" className="link-btn" onClick={()=>openOrders('UNMATCHED')}>
              查看含未匹配 SKU 的订单
            </button>}
          </header>
          {rows.length?view==='orders'?<Orders {...{rows,Icon,DialogLayer}}/>:view==='products'?<Products rows={rows} openOrders={openOrders}/>:<Buyers rows={rows} openOrders={openOrders} archive={archive}/>:
            view!=='orders'&&s.total>0&&!s.sales?<Empty title="本期有订单，暂无计入销售的记录"
              action={<button className="secondary" type="button" onClick={()=>openOrders()}>查看零售订单</button>}/>:
            <Empty title={total?'此页已无记录':'暂无符合条件的记录'} detail={archive?'可调整店铺，或前往店铺管理查看同步进度。':query.customer||query.periodCustomer?'该客户当前没有符合销售规则的订单。':'可调整店铺和日期范围，或前往店铺管理查看同步进度。'}/>}
          {total>0&&<Pagination total={total} page={page} pageSize={pageSize} onPage={page=>update({page})} label={views[view]+'分页'}/>}
        </section>
      </>}
    <p className="rt-caption">按各店铺设置的订单状态汇总销售，排除退款中、退款成功和待核对记录。买家实付按原单记录。{s.missingPaid>0&&'有 '+count(s.missingPaid)+' 单缺少买家实付金额。'}</p>
  </>;
}

function Overview({data,shops,openOrders,openShop,go,split}){
  const {summary:s,trend,byShop}=data;
  const configured=new Map(shops.map(shop=>[shop.id,shop]));
  const shopSales=[...byShop].sort((a,b)=>b.sales-a.sales||b.total-a.total||a.shopName.localeCompare(b.shopName,'zh-CN'));
  const counts={ALL:s.total,CANCELLED:s.cancelled,AFTERSALE:s.afterSales,REVIEW:s.review,OTHER:s.other};
  return <>
    <div className="rt-metrics">
      <Metric label="计入销售" value={count(s.sales)} hint={'共 '+count(s.total)+' 条记录'} select={()=>openOrders('SALE')}/>
      <Metric label="销售额（买家实付）" value={<Amounts values={s.amounts}/>}
        hint={s.missingPaid>0?<span className="rt-missing">{count(s.missingPaid)} 单缺少实付，未按应付补算</span>:'按币种分别汇总'}/>
      <Metric label="退款类订单" value={count(s.refunds)} hint={'其中 '+count(s.pendingRefunds)+' 单退款中 · 不含取消单'} select={()=>openOrders('REFUND')}/>
      <BuyerCount summary={s} split={split} open={()=>go('buyers')}/>
    </div>
    <div className="rt-breakdown">
      {Object.entries(counts).map(([filter,value])=>
        <button key={filter} className="link-btn" type="button" onClick={()=>openOrders(filter)}>
          {retailFilters[filter]} <b>{count(value)}</b>
        </button>)}
      <button type="button" className="link-btn" onClick={()=>openOrders('UNMATCHED')}>全部记录未匹配 SKU <b>{count(s.unmatchedSkus)}</b></button>
    </div>
    <section className="panel rt-box">
      <header><div><h2>各店铺销售额</h2><p>按销售订单数量排序，金额按原币种列示，点击销售额查看订单明细。</p></div></header>
      <div className="table-scroll"><table className="rt-table"><thead><tr>
        <th>店铺 / 负责人</th><th>销售订单 / 全部记录</th><th>销售额（买家实付）</th><th>订单应付</th><th>买家数</th><th>退款类订单</th><th>待核对</th>
      </tr></thead><tbody>{shopSales.map(shop=>{
        const info=configured.get(shop.shopId);
        return <tr key={shop.shopId}>
          <td><button type="button" className="link-btn" onClick={()=>openShop(shop.shopId)}>{shop.shopName}</button><MarketTag market={shop.market}/>
            <small>{info?.site&&info.site+' · '}{shop.owner||'未分配'}</small>
            {info&&!info.acceptedSource&&<span className="rt-pill warn">来源未核验</span>}
          </td>
          <td>{!shop.total?<span className="rt-pill muted">{syncing(info||{})?'同步中':info?.enabled&&info.sync?.status==='FAILED'?'同步失败':'本期无记录'}</span>:
            <>{count(shop.sales)} / {count(shop.total)}{!shop.sales&&<small>有记录，未计入销售</small>}</>}</td>
          <td>{shop.sales>0?<button type="button" className="link-btn rt-sales-amount" aria-label={shop.shopName+'销售额明细'}
            onClick={()=>openOrders('SALE',{shopId:shop.shopId})}><Amounts values={shop.amounts}/></button>:<Amounts values={shop.amounts}/>}
            {shop.missingPaid>0&&<small className="rt-missing">{count(shop.missingPaid)} 单实付缺失</small>}</td>
          <td><Amounts values={shop.amounts} field="payAmount"/></td>
          <td>{count(shop.buyers)}</td><td>{count(shop.refunds)}</td>
          <td>{shop.review>0?<button type="button" className="link-btn" aria-label={shop.shopName+'待核对 '+shop.review+' 单'}
            onClick={()=>openOrders('REVIEW',{shopId:shop.shopId})}>{count(shop.review)} 单</button>:'0'}</td>
        </tr>;
      })}</tbody></table></div>
    </section>
    {s.total?<Trend rows={trend} openOrders={openOrders}/>:
      <div className="rt-note">选定时段内暂无零售记录<button type="button" className="link-btn" onClick={()=>go('shops')}>查看同步进度</button></div>}
  </>;
}

function Trend({rows,openOrders}){
  const [hoverDate,hover]=useState('');
  const day=rows.find(item=>item.date===hoverDate);
  const peak=Math.max(0,...rows.map(row=>row.sales));
  const interval=Math.max(1,Math.ceil(rows.length/7));
  return <section className="panel rt-box rt-trend">
    <header><div><h2>每日销售单量</h2><p>选择日期可查看当日计入销售的订单。</p></div>
      <b>{day?day.date+' · '+count(day.sales)+' 单':'单日最高 '+count(peak)+' 单'}</b>
    </header>
    {peak?<div className="rt-plot">
      <div className="rt-bars" onMouseLeave={()=>hover(null)}>{rows.map((row,i)=>
        <button type="button" key={row.date} aria-label={row.date+'，'+count(row.sales)+' 单'} onMouseEnter={()=>hover(row.date)}
          onFocus={()=>hover(row.date)} onBlur={()=>hover(null)} onClick={()=>openOrders('SALE',{start:row.date,end:row.date})}>
          <span style={{height:row.sales?Math.max(.8,row.sales/peak*100)+'%':'0%'}}/>
        </button>)}
      </div>
      <div className="rt-axis" aria-hidden="true">{rows.map((row,i)=><span key={row.date}>{i%interval===0?row.date.slice(5).replace('-','/') :''}</span>)}</div>
    </div>:<div className="rt-muted">该时段没有计入销售的订单。</div>}
  </section>;
}

function Products({rows,openOrders}){
  return <div className="table-scroll"><table className="rt-table">
    <thead><tr><th>商品名称 / SKU</th><th>商品目录</th><th>销售数量</th><th>订单数</th></tr></thead>
    <tbody>{rows.map(item=><tr key={item.sku}>
      <td><b>{item.name||item.sku}</b><small>{item.sku}</small></td>
      <td><span className={'rt-pill '+(item.matched?'good':'warn')}>{item.matched?'已匹配':'待匹配'}</span></td>
      <td>{count(item.qty)}</td>
      <td><button type="button" className="link-btn" onClick={()=>openOrders('SALE',{sku:item.sku})}>查看 {count(item.orders)} 单</button></td>
    </tr>)}</tbody></table></div>;
}

function Buyers({rows,openOrders,archive}){
  return <div className="table-scroll"><table className="rt-table">
    <thead><tr><th>客户名称</th><th>店铺</th><th>{archive?'累计订单数':'订单数'}</th><th>{archive?'累计消费金额':'买家实付'}</th>{archive&&<th>首次下单</th>}<th>最近下单</th></tr></thead>
    <tbody>{rows.map(item=><tr key={item.shopId+'-'+item.buyerCode}>
      <td><button type="button" className="link-btn" onClick={()=>openOrders('SALE',archive?{shopId:item.shopId,customer:item.buyerCode}:{shopId:item.shopId,periodCustomer:item.buyerCode})}>{RETAIL_CUSTOMER_NAME}</button><MarketTag market={item.market}/></td>
      <td>{item.shopName}</td><td>{count(item.orders)} {item.orders>1&&<span className="rt-pill">复购</span>}</td>
      <td><Amounts values={item.amounts}/></td>{archive&&<td>{retailTime(item.firstOrderDate)}</td>}<td>{retailTime(item.lastOrderDate)}</td>
    </tr>)}</tbody></table></div>;
}

function Orders({rows,Icon,DialogLayer}){
  const [chosen,choose]=useState(null);
  const item=rows.find(row=>row.oId===chosen?.oId&&row.shopId===chosen?.shopId);
  return <>
    <div className="table-scroll"><table className="rt-table">
      <thead><tr><th>平台单号 / 店铺</th><th>下单 / 发货</th><th>客户名称</th><th>买家实付 / 订单应付</th><th>状态</th><th>分类</th></tr></thead>
      <tbody>{rows.map(row=><tr key={row.shopId+'-'+row.oId}>
        <td><button type="button" className="link-btn" onClick={()=>choose(row)}>{row.soId||'聚水潭 '+row.oId}</button><small>{row.shopName}</small></td>
        <td>{retailTime(row.orderDate)}<small>{retailTime(row.shipDate)}</small></td>
        <td>{RETAIL_CUSTOMER_NAME}<MarketTag market={row.market}/></td>
        <td>{(row.saleStatusMatched??row.status==='Sent')&&row.category!=='AFTERSALE'?paidAmount(row):money(row.buyerPaid,row.currency)}<small>{money(row.payAmount,row.currency)}</small></td>
        <td>{orderStatus(row.status)}{row.refund&&row.refund!=='NONE'&&<small>{refundStatus(row.refund)}</small>}</td>
        <td><span className={'rt-pill '+({SALE:'good',REFUND:'warn',REVIEW:'warn',CANCELLED:'muted'}[row.category]||'')}>{retailFilters[row.category]||'其他'}</span></td>
      </tr>)}</tbody>
    </table></div>
    <DialogLayer kind="drawer" open={!!item} label="零售订单详情" onClose={()=>choose(null)}>
      {item&&<div className="drawer rt-detail">
        <div className="modal-title"><h2>零售订单详情</h2>
          <button type="button" onClick={()=>choose(null)} aria-label="关闭"><Icon name="close"/></button>
        </div>
        <div className="modal-body">
          <div className="rt-note">{retailFilters[item.category]||'其他'}{item.reason&&' · '+item.reason}</div>
          <dl>
            {[['店铺',item.shopName+' · '+item.shopId],['客户市场',retailMarkets[item.market]||retailMarkets.UNKNOWN],['来源',item.source],['平台单号',item.soId],['聚水潭内部单号',item.oId],
              ['客户名称',RETAIL_CUSTOMER_NAME],['订单类型',item.type],['订单状态',orderStatus(item.status)],['退款状态',refundStatus(item.refund)],
              ['买家实付',(item.saleStatusMatched??item.status==='Sent')&&item.category!=='AFTERSALE'?paidAmount(item):money(item.buyerPaid,item.currency)],['订单应付',money(item.payAmount,item.currency)],
              ['下单时间',retailTime(item.orderDate)],['发货时间',retailTime(item.shipDate)],['聚水潭更新时间',retailTime(item.modified)],
            ].map(([label,value])=><div key={label}><dt>{label}</dt><dd>{value||'—'}</dd></div>)}
          </dl>
          <h3>商品明细</h3>
          <div className="table-scroll"><table className="rt-table">
            <thead><tr><th>商品 / SKU</th><th>数量</th><th>商品状态</th><th>退款状态</th></tr></thead>
            <tbody>{item.items.map((line,index)=><tr key={index}>
              <td><b>{line.name||'—'}</b><small>{line.sku||'缺少编码'} {!line.matched&&' · 待匹配'}</small></td>
              <td>{count(line.qty)}</td><td>{orderStatus(line.status)}</td><td>{refundStatus(line.refund)}</td>
            </tr>)}</tbody>
          </table></div>
          {!item.items.length&&<p>该单缺少商品明细。</p>}
          <p className="rt-caption">退款标记来自聚水潭商品明细。退款金额和到账情况需按平台账单核对。</p>
        </div>
      </div>}
    </DialogLayer>
  </>;
}
