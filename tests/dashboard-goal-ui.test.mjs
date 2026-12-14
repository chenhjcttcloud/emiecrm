import {after,before,test} from 'node:test';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import React from 'react';
import {renderToStaticMarkup} from 'react-dom/server';
import {createServer} from 'vite';

let server,DashboardOverview;
before(async()=>{
 server=await createServer({configFile:false,root:fileURLToPath(new URL('../',import.meta.url)),
  appType:'custom',server:{middlewareMode:true,watch:null},logLevel:'error'});
 DashboardOverview=(await server.ssrLoadModule('/src/SalesDashboard.jsx')).DashboardOverview;
});
after(async()=>{await server?.close()});

const summary={orderAmount:'3665287.00',settledAmount:'1749959.16',outstandingAmount:'1915327.84',
 orderCount:180,settledCount:110,pendingCount:70,advanceReceived:'381.00'};
const target={amount:'2250002.00',source:'personnel',personCount:11,achievedAmount:'2054226.16',
 performanceBasis:'legacy-monthly',historicalAsOf:'2026-12-09'};
const Icon=()=>null;
function render(overrides={}){
 return renderToStaticMarkup(React.createElement(DashboardOverview,{data:{summary,target,targetApplicable:true,...overrides},
  month:'2026-11',Icon,onOpenDetails:()=>{},onSalesTargets:()=>{}}));
}
function goalCard(html){return html.match(/<section class="dashboard-goal-card"[\s\S]*?<\/section>/)?.[0]||''}

test('closed historical month uses original monthly performance while business cards retain current amounts',()=>{
 const before=structuredClone({summary,target}),html=render(),goal=goalCard(html);
 assert.match(goal,/原表月度绩效/);assert.match(goal,/截至 2026-12-09/);
 assert.match(goal,/aria-valuetext="91\.3%"/);assert.match(goal,/当前 ¥ 2,054,226\.16/);
 assert.match(goal,/目标 ¥ 2,250,002\.00/);assert.doesNotMatch(goal,/3,665,287/);
 assert.match(html,/<span>订单总金额<\/span><strong>¥ 3,665,287\.00<\/strong>/);
 assert.match(html,/<span>订单累计已回款<\/span><strong>¥ 1,749,959\.16<\/strong>/);
 assert.match(html,/<span>本月新增预收款<\/span><strong>¥ 381\.00<\/strong>/);
 assert.match(html,/<span>待回款金额<\/span><strong>¥ 1,915,327\.84<\/strong>/);
 assert.deepEqual({summary,target},before);
});

test('current business and older API keep the original numerator and percentages exceeding 100',()=>{
 for(const value of [
  {amount:target.amount,source:'personnel',personCount:11},
  {...target,achievedAmount:summary.orderAmount,performanceBasis:'current-business',historicalAsOf:null}
 ]){
  const goal=goalCard(render({target:value}));
  assert.match(goal,/aria-valuetext="162\.9%"/);assert.match(goal,/当前 ¥ 3,665,287\.00/);
  assert.match(goal,/aria-valuenow="100"/);assert.doesNotMatch(goal,/原表月度绩效/);
 }
});

test('explicit zero achievement stays zero rather than reverting to current business',()=>{
 for(const zero of [0,'0.00']){
  const goal=goalCard(render({target:{...target,achievedAmount:zero}}));
  assert.match(goal,/aria-valuetext="0\.0%"/);assert.match(goal,/当前 ¥ 0\.00/);
  assert.doesNotMatch(goal,/3,665,287|待核对/);
 }
});

test('unavailable historical performance does not masquerade as zero or current business',()=>{
 for(const invalid of [null,undefined,'invalid','',false]){
  const html=render({target:{...target,achievedAmount:invalid,performanceBasis:'legacy-unavailable'}}),goal=goalCard(html);
  assert.match(goal,/原表月度绩效/);assert.match(goal,/完成业绩待核对/);
  assert.doesNotMatch(goal,/role="progressbar"|当前 ¥|3,665,287/);
  assert.match(html,/<span>订单总金额<\/span><strong>¥ 3,665,287\.00<\/strong>/);
 }
});

test('owner and customer filtering still suppress company completion calculations',()=>{
 const goal=goalCard(render({targetApplicable:false}));
 assert.match(goal,/当前筛选不计算公司完成率/);assert.match(goal,/公司目标 ¥ 2,250,002\.00/);
 assert.doesNotMatch(goal,/role="progressbar"/);
 const emptyScope=goalCard(render({target:{...target,amount:'0.00',scope:{mode:'selected',departmentIds:[]}}}));
 assert.match(emptyScope,/暂无参与部门/);assert.doesNotMatch(emptyScope,/role="progressbar"/);
});
