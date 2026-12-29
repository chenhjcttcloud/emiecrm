import {test} from 'node:test';
import assert from 'node:assert/strict';
import {orderAmounts,orderTotal,moneyCents,unitPriceMoney} from '../src/orderMoney.js';
import {customerOptions} from '../src/customerOptions.js';
test('金额按十进制汇总后四舍五入，避免浮点误差',()=>{
 assert.equal(orderTotal([{qty:'1.005',price:'1.00'}]),1.01);
 assert.equal(orderTotal([{qty:'1',price:'0.10'},{qty:'1',price:'0.20'}]),0.3);
 assert.equal(orderTotal([{qty:'0.005',price:'1.00'},{qty:'0.005',price:'1.00'}]),0.01);
});
test('商品合计只舍入一次，另加客户承担的运费，旧单和清空运费均按零计算',()=>{
 const items=[{qty:1,price:'0.054999'},{qty:1,price:'0.045001'}];
 assert.deepEqual(orderAmounts(items,'0.20'),{goods:0.1,freight:0.2,total:0.3});
 assert.deepEqual(orderAmounts(items),{goods:0.1,freight:0,total:0.1});
 assert.deepEqual(orderAmounts(items,''),orderAmounts(items));
 assert.equal(orderAmounts([{qty:30,price:42.8333}],15.25).total,1300.25);
});
test('运费为非负两位金额，商品合计加运费后也不可超限',()=>{
 const items=[{qty:1,price:1}];
 for(const fee of ['-1','0.001','1e2','NaN','1000000000000']){
  assert.deepEqual(orderAmounts(items,fee),{goods:1,freight:null,total:null});
 }
 assert.equal(orderAmounts(items,'999999999998.99').total,999999999999.99);
 assert.equal(orderAmounts(items,'999999999999').total,null);
});
test('拒绝超过精度、负数、非数字和超限金额',()=>{
 for(const item of [{qty:'1',price:'0.0000001'},{qty:'1.0000001',price:'1'},{qty:'-1',price:'1'},{qty:'1',price:'-1'},{qty:'NaN',price:'1'},{qty:'1e3',price:'1'},{qty:'1000000001',price:'1'},{qty:'1',price:'1000000000000'}])assert.equal(orderTotal([item]),null);
});
test('单价支持六位小数，按原始精度乘数量后统一舍入到分',()=>{
 assert.equal(orderTotal([{qty:'30',price:'42.8333'}]),1285);
 assert.equal(orderTotal([{qty:30,price:42.8333}]),1285);
 assert.equal(orderTotal([{qty:'1000000',price:'0.000001'}]),1);
 assert.equal(orderTotal([{qty:'2.5',price:'1.234567'}]),3.09);
 assert.equal(orderTotal([{qty:'1',price:'0.004'},{qty:'1',price:'0.004'}]),0.01);
 assert.equal(orderTotal([{qty:'1',price:'0.005'}]),0.01);
 assert.equal(orderTotal([{qty:'1',price:'999999999999.99'}]),999999999999.99);
 assert.equal(orderTotal([{qty:'1',price:'999999999999.990001'}]),null);
 assert.equal(orderTotal([{qty:'2',price:'999999999999.99'}]),null);
});
test('单价显示保留有效小数，金额仍保持分精度',()=>{
 assert.equal(unitPriceMoney('42.8333'),'¥42.8333');
 assert.equal(unitPriceMoney('999999999999.123456'),'¥999,999,999,999.123456');
 assert.equal(unitPriceMoney('1.234567'),'¥1.234567');
 assert.equal(unitPriceMoney('42.830000'),'¥42.83');
 assert.equal(unitPriceMoney('42'),'¥42.00');
 assert.equal(unitPriceMoney(''),'—');
});
test('同名客户选项按ID区分并保留搜索信息',()=>{
 const options=customerOptions([{id:'c1',name:'同名客户',entity:'主体甲'},{id:'c2',name:'同名客户',entity:'主体乙'},{id:'c3',name:'唯一客户'}]);
 assert.deepEqual(options.map(c=>c.value),['c1','c2','c3']);assert.notEqual(options[0].label,options[1].label);assert.equal(options[2].label,'唯一客户');
});

test('收款金额保持分精度，不静默舍入',()=>{
 assert.equal(moneyCents('0.01'),1);assert.equal(moneyCents('1.20'),120);assert.equal(moneyCents('0.004'),null);assert.equal(moneyCents('1.005'),null);assert.equal(moneyCents(''),null);assert.equal(moneyCents('999999999999.99'),99999999999999);
});
