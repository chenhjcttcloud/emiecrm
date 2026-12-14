import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createBusinessListQuery} from '../src/businessListQuery.js';
import {emptyOrderFilters} from '../src/orderFilterLogic.js';
import {emptyCustomerFilters} from '../src/customerFilterLogic.js';

const orders=[
 {id:'N2612110001',type:'销售订单',customer:'甲客户',owner:'张三',status:'已批准',updated:'2026-12-10T16:00:00Z',items:[{sku:'ABc-001',metadata:{name:'嵌套商品'}}],legacySource:{fields:{原始编号:'旧单-001'}}},
 {id:'N2612110002',type:'销售订单',customer:'乙客户',owner:'李四',status:'审批中',updated:'2026-12-11 23:59:59',items:[{sku:'ABC-002'}]},
 {id:'N2612120001',type:'销售订单',customer:'甲客户',owner:'张三',status:'草稿',updated:'2026-12-12 00:00:00',items:[]}
];

test('搜索保留完整JSON的嵌套字段、字段名、数字及大小写与空白语义',()=>{
 const search=createBusinessListQuery(orders);
 for(const query of ['', '  ', ' abC-001 ', '嵌套商品', '旧单-001', 'METADATA', '261211', '未找到']){
  const normalized=query.trim().toLowerCase();
  const expected=orders.filter(row=>!normalized||JSON.stringify(row).toLowerCase().includes(normalized));
  assert.deepEqual(search({query}),expected,query);
 }
});

test('连续查询缓存搜索文本，新的业务快照会读取更新后的记录',()=>{
 let serializations=0;
 const first={id:'o1',items:[{product:'旧商品'}],toJSON(){serializations++;return {id:this.id,items:this.items}}};
 const search=createBusinessListQuery([first]);
 assert.deepEqual(search(),[first]);
 assert.equal(serializations,0,'无关键字时无需构建搜索文本');
 assert.deepEqual(search({query:'旧商品'}),[first]);
 assert.deepEqual(search({query:'O1'}),[first]);
 assert.deepEqual(search({query:'不存在'}),[]);
 assert.equal(serializations,1,'按键和筛选查询复用同一个记录的完整文本');
 const updated={...first,items:[{product:'新商品'}]};
 const nextSearch=createBusinessListQuery([updated]);
 assert.deepEqual(nextSearch({query:'新商品'}),[updated]);
 assert.deepEqual(nextSearch({query:'旧商品'}),[]);
 assert.equal(serializations,2);
});

test('关键字、通用条件和订单字段及北京日期取交集，排序保留原数据',()=>{
 const search=createBusinessListQuery(orders);
 assert.deepEqual(search({query:'甲客户',filter:'张三',orderFilters:{...emptyOrderFilters(),status:'已批准',updatedFrom:'2026-12-11',updatedTo:'2026-12-11'}}),[orders[0]]);
 assert.deepEqual(search({query:'甲客户',filter:'李四'}),[]);
 assert.deepEqual(search({orderFilters:{...emptyOrderFilters(),customer:'甲客户'},sort:true}),[orders[2],orders[0]]);
 assert.deepEqual(orders.map(row=>row.id),['N2612110001','N2612110002','N2612120001']);
 assert.deepEqual(search(),orders);
});

test('客户字段和余额筛选继续与全字段关键字及通用条件组合',()=>{
 const customers=[{id:'c1',name:'Hello品牌',entity:'亿觅公司',owner:'甲',channel:'线下门店',balance:100,externalLinks:[{name:'品牌合作店'}]},
  {id:'c2',name:'Hello品牌乙',entity:'亿觅公司',owner:'乙',channel:'淘宝店铺',balance:0}];
 const search=createBusinessListQuery(customers);
 assert.deepEqual(search({query:'合作店',filter:'线下门店',customerFilters:{...emptyCustomerFilters(),name:' HELLO ',entity:'亿觅',prepayment:'positive'}}),[customers[0]]);
 assert.deepEqual(search({query:'hello',customerFilters:{...emptyCustomerFilters(),prepayment:'zero'}}),[customers[1]]);
});
