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
function render(overrides={},props={}){
 return renderToStaticMarkup(React.createElement(DashboardOverview,{data:{summary,target,targetApplicable:true,...overrides},
  month:'2026-11',Icon,onOpenDetails:()=>{},onSalesTargets:()=>{},viewerName:'小王',...props}));
}
function goalCard(html){return html.match(/<section class="dashboard-goal-card"[\s\S]*?<\/section>/)?.[0]||''}

test('closed historical month uses original monthly performance while business cards retain current amounts',()=>{
 const before=structuredClone({summary,target}),html=render(),goal=goalCard(html);
 assert.match(goal,/原表月度绩效/);assert.match(goal,/截至 2026-12-09/);
 assert.match(goal,/仅统计当月已设目标人员的业绩（11 人）/);
 assert.match(goal,/aria-valuetext="91\.3%"/);assert.match(goal,/当前 ¥ 2,054,226\.16/);
 assert.match(goal,/目标 ¥ 2,250,002\.00/);assert.doesNotMatch(goal,/3,665,287/);
 assert.match(html,/<span>订单总金额<\/span><strong>¥ 3,665,287\.00<\/strong>/);
 assert.match(html,/<span>订单累计已回款<\/span><strong>¥ 1,749,959\.16<\/strong>/);
 assert.match(html,/<span>本月新增预收款<\/span><strong>¥ 381\.00<\/strong>/);
 assert.match(html,/<span>待回款金额<\/span><strong>¥ 1,915,327\.84<\/strong>/);
 assert.deepEqual({summary,target},before);
});

test('only personnel goals with a reported achievement identify the included people',()=>{
 const personnel={source:'personnel',amount:'1000.00',personCount:2,achievedAmount:'420.00',
  performanceBasis:'current-business',scope:{mode:'selected',departmentIds:['east']}};
 const html=render({target:personnel}),goal=goalCard(html);
 assert.match(goal,/参与范围内 · 仅统计当月已设目标人员的业绩（2 人）/);
 assert.match(goal,/当前 ¥ 420\.00/);
 assert.match(goal,/aria-valuetext="42\.0%"/);
 assert.match(html,/<span>订单总金额<\/span><strong>¥ 3,665,287\.00<\/strong>/);
 const manual=goalCard(render({target:{...personnel,source:'manual',scope:{mode:'all'},personCount:0}}));
 assert.match(manual,/独立公司目标/);
 assert.doesNotMatch(manual,/仅统计当月已设目标/);
});

test('current business and older API keep percentages exceeding 100',()=>{
 for(const value of [
  {amount:target.amount,source:'personnel',personCount:11},
  {...target,achievedAmount:summary.orderAmount,performanceBasis:'current-business',historicalAsOf:null}
 ]){
  const goal=goalCard(render({target:value}));
  assert.match(goal,/aria-valuetext="162\.9%"/);assert.match(goal,/当前 ¥ 3,665,287\.00/);
  assert.match(goal,/aria-valuenow="100"/);assert.doesNotMatch(goal,/原表月度绩效/);
  if(!Object.hasOwn(value,'achievedAmount'))assert.doesNotMatch(goal,/仅统计当月已设目标/);
 }
});

test('the order card includes freight while current company performance uses goods only',()=>{
 const html=render({target:{amount:'200.00',achievedAmount:'100.00',performanceBasis:'current-business'},
  summary:{...summary,orderCount:1,orderAmount:'112.35',freightAmount:'12.35',settledAmount:'100.00',outstandingAmount:'12.35'}});
 assert.match(goalCard(html),/aria-valuetext="50\.0%"/);
 assert.match(goalCard(html),/当前 ¥ 100\.00/);
 assert.match(html,/<span>订单总金额<\/span><strong>¥ 112\.35<\/strong>/);
 assert.match(html,/含运费 ¥ 12\.35，运费不计入业绩/);
 assert.match(html,/<span>待回款金额<\/span><strong>¥ 12\.35<\/strong>/);
});

test('explicit zero achievement stays zero rather than reverting to current business',()=>{
 for(const zero of [0,'0.00']){
  const goal=goalCard(render({target:{...target,achievedAmount:zero}}));
  assert.match(goal,/aria-valuetext="0\.0%"/);assert.match(goal,/当前 ¥ 0\.00/);
  assert.doesNotMatch(goal,/3,665,287|待核对/);
 }
});

test('customer exclusions show the filtered order basis and the unchanged company goal',()=>{
 const goal=goalCard(render({target:{...target,performanceBasis:'filtered-orders',historicalAsOf:null,achievedAmount:'1125001.00'},
  summary:{...summary,orderAmount:'1500000.00'}}));
 assert.match(goal,/按筛选后订单计算/);
 assert.match(goal,/仅统计当月已设目标人员的业绩（11 人）/);
 assert.match(goal,/aria-valuetext="50\.0%"/);
 assert.match(goal,/当前 ¥ 1,125,001\.00/);
 assert.match(goal,/目标 ¥ 2,250,002\.00/);
 assert.doesNotMatch(goal,/原表月度绩效|截至 2026-12-09/);
});

test('unavailable historical performance does not masquerade as zero or current business',()=>{
 for(const invalid of [null,undefined,'invalid','',false]){
  const html=render({target:{...target,achievedAmount:invalid,performanceBasis:'legacy-unavailable'}}),goal=goalCard(html);
  assert.match(goal,/原表月度绩效/);assert.match(goal,/完成业绩待核对/);
  assert.doesNotMatch(goal,/role="progressbar"|当前 ¥|3,665,287|仅统计当月已设目标/);
  assert.match(html,/<span>订单总金额<\/span><strong>¥ 3,665,287\.00<\/strong>/);
 }
});

test('owner and customer filtering still suppress company completion calculations',()=>{
 const goal=goalCard(render({targetApplicable:false}));
 assert.match(goal,/当前筛选不计算公司完成率/);assert.match(goal,/公司目标 ¥ 2,250,002\.00/);
 assert.doesNotMatch(goal,/role="progressbar"|仅统计当月已设目标/);
 const emptyScope=goalCard(render({target:{...target,amount:'0.00',scope:{mode:'selected',departmentIds:[]}}}));
 assert.match(emptyScope,/暂无参与部门/);assert.doesNotMatch(emptyScope,/role="progressbar"/);
});

test('shop-scoped summary does not offer a path to clear a company restriction or expose company targets',()=>{
 const goal=goalCard(render({shopRestricted:true,targetApplicable:false}));
 assert.match(goal,/已授权店铺/);
 assert.match(goal,/180<small> 笔/);
 assert.match(goal,/查看人员目标/);
 assert.doesNotMatch(goal,/原表月度绩效|切换全部签单人|2,250,002|2,054,226|role="progressbar"/);
});

const departmentTarget={departmentId:'east',department:'华东销售部',amount:'125000.01',personCount:3,
 rows:[{owner:'小陈',amount:'100000.00'},{owner:'小王',amount:'25000.01'},{owner:'小李',amount:'0.00'},{owner:'小林',amount:null}]};

function departmentParts(html){
 assert.match(html,/class="dashboard-department-target"/);
 const details=html.match(/<summary\b[^>]*>[\s\S]*?<\/summary>([\s\S]*?)<\/details>/);
 assert.ok(details,'individual targets must be available in a disclosure');
 const text=value=>value.replace(/<[^>]*>/g,' ').replace(/\s+/g,' ').trim();
 return {headline:text(html.replace(details[1],'')),people:text(details[1])};
}

test('department total and individual targets remain visible with or without a company progress calculation',()=>{
 for(const filters of [{},{targetApplicable:false},{shopRestricted:true,targetApplicable:false}]){
  const html=render({...filters,departmentTarget},{onSalesTargets:undefined});
  assert.equal(goalCard(html),goalCard(render(filters,{onSalesTargets:undefined})));
  const {headline,people}=departmentParts(html);
  assert.match(headline,/华东销售部/);
  assert.match(headline,/部门总目标[^¥]*¥ 125,000\.01/);
  assert.match(headline,/我的目标[^¥]*¥ 25,000\.01/);
  assert.match(people,/小陈[^¥]*¥ 100,000\.00/);
  assert.match(people,/小王[^¥]*¥ 25,000\.01/);
  assert.match(people,/小李[^¥]*¥ 0\.00/);
  assert.match(people,/小林[^¥]*未设置/);
  assert.doesNotMatch(html,/查看人员目标|调整人员目标|设置人员目标/);
  if(filters.shopRestricted)assert.doesNotMatch(html,/2,250,002|2,054,226|原表月度绩效/);
 }
});

test('my target requires a unique viewer match, and a missing department never falls back to company data',()=>{
 for(const missing of [undefined,null])assert.doesNotMatch(render({departmentTarget:missing}),/dashboard-department-target|我的目标/);
 const duplicate={...departmentTarget,rows:departmentTarget.rows.map(row=>row.owner==='小陈'?{...row,owner:'小王'}:row)};
 for(const html of [render({departmentTarget},{viewerName:'王'}),render({departmentTarget},{viewerName:undefined}),render({departmentTarget:duplicate})]){
  const {headline}=departmentParts(html);
  assert.match(headline,/¥ 125,000\.01/);
  assert.doesNotMatch(headline,/¥ (?:25,000\.01|100,000\.00)/);
 }
});

test('department and personal goals distinguish a configured zero from an unset amount',()=>{
 for(const amount of ['0.00',null]){
  const value={...departmentTarget,amount,personCount:amount===null?0:1,rows:[{owner:'小王',amount}]};
  const {headline,people}=departmentParts(render({departmentTarget:value}));
  assert.match(headline,amount===null?/部门总目标[^¥]*未设置/:/部门总目标[^¥]*¥ 0\.00/);
  assert.match(headline,amount===null?/我的目标[^¥]*未设置/:/我的目标[^¥]*¥ 0\.00/);
  assert.match(people,amount===null?/小王[^¥]*未设置/:/小王[^¥]*¥ 0\.00/);
 }
});
