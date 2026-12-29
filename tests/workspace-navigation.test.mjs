import {test} from 'node:test';
import assert from 'node:assert/strict';
import {canonicalWorkspacePage,defaultWorkspacePage,resolveWorkspacePage} from '../src/workspaceNavigation.js';

test('dashboard permissions grant an independent module without business access',()=>{
  assert.equal(defaultWorkspacePage(['dashboard.read']),'dashboard-sales');
  assert.equal(resolveWorkspacePage('orders',['dashboard.read']),'dashboard-sales');
  assert.equal(resolveWorkspacePage('dashboard-sales',['dashboard.read']),'dashboard-sales');
  assert.equal(resolveWorkspacePage('dashboard-targets',['dashboard.read']),'dashboard-sales');
});
test('target management and viewing are separate permissions',()=>{
  assert.equal(defaultWorkspacePage(['dashboard.targets.manage']),'targets-company');
  assert.equal(resolveWorkspacePage('dashboard-sales',['dashboard.targets.manage']),'dashboard-sales');
  assert.equal(resolveWorkspacePage('dashboard-targets',['business.read']),'sales-orders');
});
test('existing business entry and browser routes remain available',()=>{
  const permissions=['business.read','dashboard.read','dashboard.targets.manage','system.manage'];
  assert.equal(defaultWorkspacePage(permissions),'sales-orders');
  for(const page of ['sales-orders','order-items','targets-personnel','advance','receipt-orders','customers','products','sys-roles','dashboard-sales','targets-company'])assert.equal(resolveWorkspacePage(page,permissions),page);
  assert.equal(resolveWorkspacePage('unknown',permissions),'sales-orders');
  assert.equal(resolveWorkspacePage('toString',permissions),'sales-orders');
  assert.equal(resolveWorkspacePage('orders',permissions),'sales-orders');
  assert.equal(resolveWorkspacePage('receipts',permissions),'receipt-orders');
  assert.equal(resolveWorkspacePage('sales-receipts',permissions),'receipt-orders');
  assert.equal(resolveWorkspacePage('receipt-orders',['business.read']),'receipt-orders');
  assert.equal(resolveWorkspacePage('receipt-orders',['dashboard.read']),'dashboard-sales');
  assert.equal(resolveWorkspacePage('receipt-orders',[]),'dashboard-sales');
  for(const page of ['sales-orders','sales-items','order-items','sales-receipts','sales-targets'])assert.equal(resolveWorkspacePage(page,['dashboard.read']),'dashboard-sales');
  assert.equal(defaultWorkspacePage([]),'dashboard-sales');
});

test('order product detail view preserves its legacy link and business permission boundary',()=>{
  assert.equal(canonicalWorkspacePage('sales-items'),'order-items');
  assert.equal(canonicalWorkspacePage('order-items'),'order-items');
  assert.equal(canonicalWorkspacePage('orders'),'sales-orders');
  for(const page of ['sales-items','order-items']){
    assert.equal(resolveWorkspacePage(page,['business.read']),'order-items');
    assert.equal(resolveWorkspacePage(page,['business.read','dashboard.read']),'order-items');
    assert.equal(resolveWorkspacePage(page,['dashboard.read']),'dashboard-sales');
    assert.equal(resolveWorkspacePage(page,['dashboard.targets.manage']),'targets-company');
    assert.equal(resolveWorkspacePage(page,['system.manage']),'sys-users');
    assert.equal(resolveWorkspacePage(page,[]),'dashboard-sales');
  }
  assert.equal(defaultWorkspacePage(['business.read']),'sales-orders');
});

test('unified target views preserve legacy links and separate company and personnel permissions',()=>{
  const combined=['business.read','dashboard.targets.manage'];
  assert.equal(canonicalWorkspacePage('dashboard-targets'),'targets-company');
  assert.equal(canonicalWorkspacePage('sales-targets'),'targets-personnel');
  for(const page of ['dashboard-targets','targets-company']){
    assert.equal(resolveWorkspacePage(page,combined),'targets-company');
    assert.equal(resolveWorkspacePage(page,['dashboard.targets.manage']),'targets-company');
    assert.equal(resolveWorkspacePage(page,['business.read']),'sales-orders');
    assert.equal(resolveWorkspacePage(page,['dashboard.read']),'dashboard-sales');
    assert.equal(resolveWorkspacePage(page,[]),'dashboard-sales');
  }
  for(const page of ['sales-targets','targets-personnel']){
    assert.equal(resolveWorkspacePage(page,combined),'targets-personnel');
    assert.equal(resolveWorkspacePage(page,['business.read']),'targets-personnel');
    assert.equal(resolveWorkspacePage(page,['dashboard.targets.manage']),'targets-company');
    assert.equal(resolveWorkspacePage(page,['system.manage']),'sys-users');
    assert.equal(resolveWorkspacePage(page,[]),'dashboard-sales');
  }
});

test('retail read grants an independent workspace without permitting access to business orders',()=>{
  assert.equal(defaultWorkspacePage(['retail.read']),'retail');
  assert.equal(resolveWorkspacePage('retail',['business.read','dashboard.read']),'sales-orders');
  assert.equal(resolveWorkspacePage('retail',['retail.manage']),'dashboard-sales');
  assert.equal(resolveWorkspacePage('sales-orders',['retail.read']),'retail');
  assert.equal(resolveWorkspacePage('retail',['retail.read','business.read']),'retail');
});

test('订单只读账号只能从业务管理进入订单列表',()=>{
  const permissions=['order.read'];
  assert.equal(defaultWorkspacePage(permissions),'sales-orders');
  for(const page of ['orders','order-items','customers','products','receipt-orders','advance','legacy-history','targets-personnel','sys-roles'])
    assert.equal(resolveWorkspacePage(page,permissions),'sales-orders');
  assert.equal(resolveWorkspacePage('sales-orders',['order.read','dashboard.read']),'sales-orders');
});

test('财务可只读查看产品明细和收款流水，两个报表支持独立授权',()=>{
  const permissions=['order.read','order.items.read','payment.read'];
  assert.equal(defaultWorkspacePage(permissions),'sales-orders');
  assert.equal(resolveWorkspacePage('sales-items',permissions),'order-items');
  assert.equal(resolveWorkspacePage('receipts',permissions),'receipt-orders');
  for(const page of ['customers','products','advance','legacy-history','targets-personnel'])
    assert.equal(resolveWorkspacePage(page,permissions),'sales-orders');
  assert.equal(defaultWorkspacePage(['order.items.read']),'order-items');
  assert.equal(defaultWorkspacePage(['payment.read']),'receipt-orders');
});

test('所有已授权员工能进入事业部汇总，其他角色仍保留原有首页',()=>{
  for(const permissions of [[],['business.read'],['order.read'],['payment.read'],['system.manage'],['retail.read']])
    assert.equal(resolveWorkspacePage('dashboard-sales',permissions),'dashboard-sales');
  assert.equal(defaultWorkspacePage(['system.manage']),'sys-users');
  assert.equal(defaultWorkspacePage(['retail.read']),'retail');
});
