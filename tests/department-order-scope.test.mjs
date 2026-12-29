import {test} from 'node:test';
import assert from 'node:assert/strict';
import {changeShops,departmentDraft,readOrderScope,scopeWithDraft,shopEntry} from '../src/departmentOrderScopeModel.js';

const first = {id:'231',name:'一店'}, second = {id:'939',name:'二店'}, offline = {id:'0',name:'线下'};
const other = {name:'agent3',departmentId:'other',mode:'selected',shopIds:['0']};
const scope = {enabled:false,revision:4,environment:'sandbox',
  departments:[{departmentId:'a',shops:[first,second]},{departmentId:'other',shops:[offline]}],
  members:[{name:'agent1',departmentId:'a',mode:'selected',shopIds:['231','939']},other]};
const users = [
  {displayName:'小周',name:'agent1',role:'销售',departmentId:'a'},
  {displayName:'小周',name:'agent2',role:'销售',departmentId:'a'},
  {displayName:'部门管理员',name:'admin',role:'管理员',departmentId:'a'},
  {displayName:'小吴',name:'agent3',role:'销售',departmentId:'other'},
  {displayName:'小林',name:'finance',role:'财务',departmentId:null},
];

test('shop IDs retain precision, including offline 0, and malformed IDs and names are rejected',()=>{
  assert.deepEqual(shopEntry(' 0 ',' 线下 '),offline);
  assert.equal(shopEntry('9223372036854775807','旗舰店').id,'9223372036854775807');
  for(const id of ['00','+1','-1','1.1','1e2','9223372036854775808',9007199254740992,'',null])
    assert.throws(()=>shopEntry(id,'旗舰店'));
  for(const name of [' ','a\nb','a'.repeat(192)]) assert.throws(()=>shopEntry(2,name));
});

test('permissions use login names, preserve unrelated departments, and let multiple members share a shop',()=>{
  const draft = departmentDraft(readOrderScope(scope),'a',users);
  assert.deepEqual(draft.members.map(member=>member.mode),['selected','none','company']);
  draft.members[1].mode='selected';
  assert.throws(()=>scopeWithDraft(scope,draft),/选择本部门/);
  draft.members[1].shopIds=['939'];
  const updated=scopeWithDraft(scope,draft);
  assert.deepEqual(updated.members,[other,scope.members[0],{name:'agent2',departmentId:'a',mode:'selected',shopIds:['939']}]);
  assert.equal(updated.revision,4);
  assert.equal(updated.enabled,false);
  assert.equal(updated.environment,'sandbox');
  assert.deepEqual(updated.departments.find(d=>d.departmentId==='other'),scope.departments[1]);
  assert.equal(scope.members.length,2);
});

test('shop removal prunes member grants and exclusive ownership prohibits cross-department grants',()=>{
  const draft=departmentDraft(scope,'a',users);
  draft.members[1].mode='department';
  const smaller=changeShops(draft,[first]);
  assert.deepEqual(smaller.members[0].shopIds,['231']);
  const empty=changeShops(smaller,[]);
  assert.deepEqual(empty.members.map(m=>m.mode),['none','department','company']);
  assert.deepEqual(scopeWithDraft(scope,empty).members,[other,{name:'agent2',departmentId:'a',mode:'department',shopIds:[]}]);
  assert.throws(()=>scopeWithDraft(scope,changeShops(draft,[offline])),/只能分配给一个部门/);
  draft.members[0].shopIds=['0'];
  assert.throws(()=>scopeWithDraft(scope,draft),/选择本部门/);
});

test('unassigned users require explicit company access and moved users never inherit a previous grant',()=>{
  const draft=departmentDraft(scope,'',users);
  assert.equal(draft.members[0].mode,'none');
  draft.members[0].mode='department';
  assert.throws(()=>scopeWithDraft(scope,draft),/未分配部门/);
  draft.members[0].mode='company';
  const result=scopeWithDraft(scope,draft);
  assert.deepEqual(result.members.at(-1),{name:'finance',departmentId:'',mode:'company',shopIds:[]});
  assert.deepEqual(result.departments,scope.departments);
  assert.equal(departmentDraft(scope,'other',[{...users[0],departmentId:'other'}]).members[0].mode,'none');
  assert.throws(()=>readOrderScope({...scope,revision:null}),/无法读取/);
});
