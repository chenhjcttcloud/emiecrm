import React,{useMemo,useState} from 'react';
import {dashboardRanks,rankDetails} from './dashboardRankModel';
import {dashboardMoney as money,sumDashboardMoney as sum} from './dashboardModel';
import Pagination from './Pagination';
import './dashboardRanks.css';

const titles=['销售订单排行','客户成交排行','产品销售额排行'];
const units=['人','家','款'];

export default function DashboardRanks({data,DialogLayer,Icon}){
 const boards=useMemo(()=>dashboardRanks(data),[data]);
 const [selection,select]=useState(null);
 const board=boards[selection?.index];
 const position=board?.findIndex(row=>row.key===selection.key);
 const group=board?.[position];
 const close=()=>select(null);
 return <>
  <div className="rank-boards">{boards.map((board,index)=>{
   return <section className="dashboard-chart-card rank-board" key={index}>
    <div className="dashboard-card-heading"><h2>{titles[index]}</h2><span>共 {board.length} {units[index]}</span></div>
    <div className="rank-scroll">
     {board.map((row,i)=>{
      const width=Number(board[0].total)>0?100*Number(row.total)/Number(board[0].total):0;
      return <button type="button" key={row.key} title={row.name+' · 查看详情'} onClick={()=>select({index,key:row.key})}>
       <span className="rank-number">{i+1}</span>
       <span className="rank-label">{row.name}</span><strong>{money(row.total)}</strong>
       <span className="rank-track"><i style={{width:width+'%'}}/></span>
      </button>;
     })}
     {!board.length&&<div className="empty">{index===2&&!data.canRankProducts?'暂无商品明细查看权限':'暂无符合条件的记录'}</div>}
    </div>
   </section>;
  })}</div>
  <DialogLayer open={Boolean(group)} label="排行数据详情" onClose={close}>
   {group&&<RankDialog group={group} position={position} index={selection.index} month={data.month} Icon={Icon} close={close}/>}
  </DialogLayer>
 </>;
}

function RankDialog({group,index,position,month,Icon,close}){
 const [query,setQuery]=useState('');
 const [page,setPage]=useState(1);
 const product=index===2;
 const person=index===0;
 const {headers,rows}=useMemo(()=>rankDetails(product?2:1,group,month),[product,group,month]);
 const goal=person&&rankDetails(0,group,month).rows[0];
 const stats=product?[
  ['销售额',money(group.total)],['销售数量',Number(group.rows.reduce((n,r)=>n+Number(r.qty),0).toFixed(6)).toLocaleString('zh-CN',{maximumFractionDigits:6})],
  ['关联订单',new Set(group.rows.map(r=>r.order.id)).size+' 笔'],['成交客户',new Set(group.rows.map(r=>r.order.customerId||r.order.customer)).size+' 家']
 ]:[['订单金额',money(group.total)],['累计已回款',money(sum(group.rows.map(r=>r.paid)))],
  ['待回款',money(sum(group.rows.map(r=>r.outstanding)))],['订单数',rows.length+' 笔']];
 const filtered=rows.filter(row=>row.join(' ').toLowerCase().includes(query.trim().toLowerCase()));
 const current=Math.min(page,Math.ceil(filtered.length/20)||1);
 const columns=product?[ [8,9],[6],[7],[10],[11],[12],[5],[1,2],[3],[4] ]:
  [[0,3],[person?1:2],[5],[6],[7],[8],[9],[10]];
 return <div className="modal rank-dialog">
  <div className="modal-title"><div><small>{month}　/　{titles[index]}　/　第 {position+1} 名</small><h2>{group.name}</h2></div>
   <button type="button" aria-label="关闭排行详情" onClick={close}><Icon name="close"/></button></div>
  <div className="modal-body">
   <div className="rank-stats">{stats.map(([label,value])=><div key={label}>{label}<strong>{value}</strong></div>)}</div>
   {person&&<div className="rank-goal">
    <div>目标进度 <b>{goal[7]}</b></div>
    {goal[7]!=='—'&&<div className="dashboard-progress"><span style={{width:Math.min(100,parseFloat(goal[7]))+'%'}}/></div>}
    <div>商品业绩（扣运费） <b>{goal[4]}</b>　 本月目标 <b>{goal[2]}</b>　 待完成 <b>{goal[6]}</b></div>
   </div>}
   <div className="rank-tools"><strong>{product?'销售明细':'订单明细'} · {filtered.length}</strong>
    <label><Icon name="search" size={16}/><input type="search" aria-label="搜索排行详情" placeholder="搜索订单号、客户或关键词" value={query} onChange={e=>{setQuery(e.target.value);setPage(1)}}/></label>
   </div>
   <div className="table-scroll"><table className="dashboard-detail-table"><thead><tr>{columns.map(([j,k])=><th key={j}>{headers[j]}{k!=null&&' / '+headers[k]}</th>)}</tr></thead>
    <tbody>{filtered.slice((current-1)*20,current*20).map((row,i)=><tr key={i}>{columns.map(([j,k])=><td key={j}>
     {!product&&j===6?<span className={'rank-status '+(row[j]==='已回款'?'paid':'')}>{row[j]}</span>:row[j]||'—'}
     {k!=null&&<small>{row[k]||'—'}</small>}</td>)}</tr>)}</tbody></table></div>
   {!filtered.length&&<div className="empty">{query?'未找到匹配记录':'本月暂无订单'}</div>}
   {filtered.length>20&&<Pagination total={filtered.length} page={current} pageSize={20} onPage={setPage} label="排行详情分页"/>}
  </div>
 </div>;
}
