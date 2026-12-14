import React from 'react';
import {isCompletedLegacyOrder,legacyOrderView} from './legacyHistoryModel';
import './legacyHistory.css';

export function LegacyOrderTag({order}){
 return legacyOrderView(order)?<span className="legacy-order-tag">{isCompletedLegacyOrder(order)?'历史已结清':'历史单据'}</span>:null;
}

export default function LegacyOrderSource({order,approval}){
 const view=legacyOrderView(order);if(!view)return null;
 const completed=isCompletedLegacyOrder(order);
 return <section className="legacy-order-source" aria-label="历史单据来源"><div><strong>{completed?'历史已结清':'历史单据'}</strong><span>历史已收基线 {view.baseline}</span></div>
  <p>{view.cutoffDate?`截至 ${view.cutoffDate} 的历史款已包含现有期初。`:'历史款已包含现有期初。'}{completed?'这笔历史基线不再重复入账。':'后续新增收款按正常流程登记，不重复计入这笔历史基线。'}</p>
  {completed?<p>用户确认历史流程已完成，仅供查阅，不再办理新增审批、收款或发货。{!approval&&'未关联本系统飞书审批记录。'}</p>:!approval&&<p>原始记录不代表飞书审批已通过。核对客户、商品、金额和独立来源后，可继续发起真实审批；发货还须核实原有ERP单据和发货情况。</p>}
  {view.issueCount>0&&<p role="status">{completed?`保留 ${view.issueCount} 项原始来源提示。`:`来源记录有 ${view.issueCount} 项核对提示，请结合最新核对状态处理。`}</p>}
  {view.reportingExcluded&&<p role="status">待核实记录暂不计入经营统计。</p>}
 </section>;
}
