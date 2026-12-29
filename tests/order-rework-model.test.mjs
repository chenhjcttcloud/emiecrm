import test from 'node:test';
import assert from 'node:assert/strict';
import {creditPushView, orderReworkView} from '../src/feishuApprovalModel.js';

const order = {id:'order',type:'销售订单',status:'草稿',paid:0,total:100,
  approvalDraft:{creditFulfillment:true}};

test('rejected, withdrawn and deleted approvals share one route without treating queued or paused work as editable', () => {
  for (const status of ['REJECTED','CANCELED','DELETED']) {
    const direct = orderReworkView(order,{status});
    assert.equal(direct.label,'修改并重新提交');
    assert.equal(direct.stage,'DIRECT');
    assert.equal(direct.erpBound,false);
    for (const taskStatus of ['QUEUED','PAUSED','BLOCKED','FAILED']) {
      const pending = orderReworkView(order,{status,creditPush:{status:taskStatus}});
      assert.equal(pending.erpBound,true);
      assert.equal(pending.stage,'CHECK');
    }
  }
});

test('uncertain upload remains a verification step and cancellation remains a server verified revision', () => {
  for (const status of ['UNKNOWN','SUBMITTING']) {
    const result = orderReworkView(order,{status:'REJECTED',creditPush:{status}});
    assert.equal(result.stage,'VERIFY');
    assert.equal(result.erpBound,true);
    assert.match(result.message,/待核对/);
  }
  const cancelled=orderReworkView(order,{status:'REJECTED'},
    {status:'CANCELLED',nativeStatus:'Cancelled',soId:'original'});
  assert.equal(cancelled.stage,'REVISION');
  assert.equal(cancelled.label,'修改并重新提交');
  assert.match(cancelled.message,/再次核对/);
});

test('shipped or funded orders direct users to a change process and do not advertise an ordinary editable draft', () => {
  for (const [entry,shipment] of [[{...order,paid:1},null],[order,{status:'PARTIAL'}],
    [order,{status:'SHIPPED'}],[order,{nativeStatus:'Sent'}]]) {
    const result=orderReworkView(entry,{status:'REJECTED'},shipment);
    assert.equal(result.stage,'CHANGE');
    assert.equal(result.label,'查看修改限制');
    assert(!result.canSync);
    assert.match(result.message,/订单变更、退款或退货/);
  }
  for (const status of ['PENDING','APPROVED','UNKNOWN','FAILED'])
    assert.equal(orderReworkView(order,{status}),null);
  for (const entry of [{...order,status:'已取消'},{...order,deletedAt:'today'},
    {...order,taxDeclaration:true},{...order,source:'jushuitan-settlement'},
    {...order,type:'预收款订单'},{...order,approvalDraft:{creditFulfillment:false}},
    {...order,approvalDraft:undefined}]) assert.equal(orderReworkView(entry,{status:'REJECTED'}),null);
});

test('paused pushes explain the next action while preserving actual ERP execution evidence', () => {
  const approval={status:'REJECTED',creditPush:{status:'PAUSED',soId:'original'}};
  const paused=creditPushView(order,approval);
  assert.equal(paused.label,'推单已暂停，待修改');
  assert.match(paused.message,/暂停新的 ERP 推送/);
  assert.match(paused.message,/修改并重新提交/);
  const received=creditPushView(order,approval,{creditFulfillment:true,status:'ACCEPTED',nativeStatus:'WaitFConfirm',oId:12});
  assert.equal(received.label,'聚水潭待财务审核');
  assert.match(received.approvalWarning,/核对聚水潭状态/);
  assert.doesNotMatch(received.message,/暂停新的 ERP 推送/);
});

test('only a known credit shipment offers sync, and cancellation requires both status fields', () => {
  const approval={status:'REJECTED',creditPush:{status:'ACCEPTED'}};
  const shipment={status:'ACCEPTED',creditFulfillment:true,nativeStatus:'WaitFConfirm',oId:123,lastSyncedAt:'2026-12-17T08:25:00Z'};
  const pending=orderReworkView(order,approval,shipment);
  assert.equal(pending.label,'修改并重新提交');
  assert.match(pending.message,/核对并开始修改/);
  assert.equal(pending.progress,'聚水潭待财务审核');
  assert.equal(pending.syncedAt,shipment.lastSyncedAt);
  assert.equal(pending.canSync,true);
  assert(!orderReworkView(order,approval,null).canSync);
  assert.equal(orderReworkView(order,approval,{...shipment,status:'CANCELLED'}).stage,'CHECK');
  assert.equal(orderReworkView(order,approval,{...shipment,nativeStatus:'Cancelled'}).stage,'CHECK');
  assert.equal(orderReworkView(order,approval,{...shipment,shipments:[{}]}).stage,'CHANGE');
});
