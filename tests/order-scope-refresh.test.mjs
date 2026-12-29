import {test} from 'node:test';
import assert from 'node:assert/strict';
import {apiIdentity,workspaceIdentity} from '../src/authApi.js';

const sale={name:'seller',role:'销售',permissions:['business.read','business.write'],
  orderScopeEnabled:true,shopRestricted:true,orderScopeRevision:18,orderAssignmentKey:'visible-A',
  orderShops:[{id:'11',name:'一店'},{id:'22',name:'二店'}]};

test('无关授权修改刷新读取缓存，保留原工作区和未提交表单',()=>{
  const after={...sale,orderScopeRevision:19,orderShops:[...sale.orderShops].reverse()};
  assert.notEqual(apiIdentity(after),apiIdentity(sale));
  assert.equal(workspaceIdentity(after),workspaceIdentity(sale));
  for(const role of ['财务','管理员']){
    const company={...sale,role,shopRestricted:false,orderAssignmentKey:''};
    const updated={...company,orderScopeRevision:19,orderShops:[...sale.orderShops,{id:'33'}]};
    assert.notEqual(apiIdentity(updated),apiIdentity(company));
    assert.equal(workspaceIdentity(updated),workspaceIdentity(company));
  }
});

test('本人失权、店铺部分变化、手工归属变化都应清空工作区',()=>{
  for(const change of [{permissions:['business.read']},{orderShops:[sale.orderShops[0]]},
      {orderShops:[sale.orderShops[0],{id:'33'}]},{orderAssignmentKey:'visible-B'},
      {shopRestricted:false},{canViewOverseasTax:true},{canDeclareOverseasTax:true}]){
    const changed={...sale,...change};
    assert.notEqual(apiIdentity(changed),apiIdentity(sale));
    assert.notEqual(workspaceIdentity(changed),workspaceIdentity(sale));
  }
  const legacy={...sale,orderAssignmentKey:undefined};
  assert.notEqual(workspaceIdentity(legacy),workspaceIdentity({...legacy,orderScopeRevision:19}));
});
