import {test} from 'node:test';
import assert from 'node:assert/strict';
import {approvedOrderChange, approvedOrderProducts, editConfirmation, editContextProblem} from '../src/approvedOrderEditModel.js';

const items = [{product:'p1', qty:1, price:'10.00'}];
const order = {items, total:10, paid:0};

test('编辑上下文与确认请求中的订单版本、取消状态、发货单和仓库必须一致',()=>{
  const context = {orderEtag:'a',shipment:{creditFulfillment:true,status:'CANCELLED',soId:'old',request:{wms_co_id:12}}};
  const check = {mode:'CREDIT',canSubmit:true,canConfirm:true,baseOrderEtag:'a',version:'v',currentOrder:order,
    soId:'old',warehouseId:'12',cancelled:true};
  assert.equal(editContextProblem(context, check),'');
  for (const changed of [{baseOrderEtag:'b'},{warehouseId:34},{soId:'replaced'},{cancelled:false},{mode:'AMEND'}])
    assert.match(editContextProblem(context,{...check,...changed}),/请刷新/);
  assert.match(editContextProblem(context,{...check,canConfirm:undefined}),/无法确认/);
  assert.match(editContextProblem({...context,referencesEtag:'catalog-1'},{...check,referencesEtag:'catalog-2'}),/资料已更新/);
  assert.equal(editContextProblem(context,{canSubmit:false,blockedReason:'已出库'}),'已出库');
});

test('只提供当前环境启用且 SKU 唯一的商品', () => {
  const product = {id:'p1', source:'jushuitan', jstEnvironment:'sandbox', jstSku:'A', enabled:true};
  const variants = [{jstEnvironment:'production'}, {source:'manual'}, {jstSku:'B'}, {jstSku:'B', enabled:false},
    {jstSku:'C', historicalOnly:true}, {jstSku:' '}, {jstSku:' D '}, {jstSku:null}, {jstSku:'X'.repeat(41)}];
  const products = [product, ...variants.map((row,index) => ({...product,id:'p'+(index+2),...row}))];
  assert.deepEqual(approvedOrderProducts(products,'sandbox'),[product]);
});

test('编辑以当前执行金额为基准，商品汇总仅舍入一次，再加运费、扣除原优惠', () => {
  const before = {...order, freeAmount:'0.10', freight:'0.20', total:'10.10'};
  const lines = [{product:'p2', qty:1, price:'1.004'}, {product:'p2', qty:1, price:'1.004'}];
  const result = approvedOrderChange(before,lines,'0.30');
  assert.deepEqual(result, {goods:2.01, freight:0.3, freeAmount:'0.10', total:2.21, difference:-7.89, changed:true, problem:''});
  assert.equal(before.items[0].product, 'p1');
  assert.equal(before.freeAmount, '0.10');
});

test('仅格式变化不能确认，替换等价商品、增删行、微调单价或清除运费可确认', () => {
  const edit = lines => approvedOrderChange(order, lines, 0);
  assert.match(edit([{product:'p1',qty:'1',price:'010.000000'}]).problem, /请先修改/);
  assert.equal(edit([{...items[0],product:'p2'}]).problem, '');
  assert.equal(edit([{...items[0],price:'10.000001'}]).problem, '');
  assert.equal(edit([...items,...items]).total, 20);
  assert.equal(approvedOrderChange({...order, items:[...items,...items], total:20},items,0).difference,-10);
  assert.deepEqual(approvedOrderChange({...order,freight:1,total:11},items,''),
    {goods:10,freight:0,freeAmount:0,total:10,difference:-1,changed:true,problem:''});
});

test('二次确认按服务端确认权限和实际推送方式说明影响', () => {
  const view = {mode:'CREDIT',willPush:true,canConfirm:true};
  assert.match(editConfirmation(view,0).impact,/先取消聚水潭原单/);
  assert.match(editConfirmation({...view,cancelled:true},0).impact,/原单已取消/);
  for (const difference of [-10,0,10]) {
    const credit = editConfirmation(view,difference);
    assert.equal(credit.action,'确认修改并推送');
    assert.doesNotMatch(credit.impact,/补收|退款/);
    const full = editConfirmation({...view,mode:'AMEND'},difference);
    assert.match(full.impact,difference > 0 ? /补收.*10\.00/ : difference < 0 ? /退款.*10\.00/ : /按修改后的明细推送/);
    const draft = editConfirmation({...view,canConfirm:false},difference);
    assert.match(draft.action,/交原提交人确认/);
    assert.doesNotMatch(draft.impact,/先取消|补收|退款/);
  }
  assert.match(editConfirmation({...view,mode:'UNSENT',willPush:false},0).impact,/暂不推送/);
});

test('禁止空商品、分数数量、超额、超精度、无效优惠及非正总额', () => {
  const edit = values => approvedOrderChange(order, [{...items[0],...values}], 1);
  assert.match(approvedOrderChange(order,[],0).problem, /商品/);
  assert.match(edit({product:''}).problem, /商品/);
  for (const qty of [0, -1, 0.5, 1000000001]) assert.match(edit({qty}).problem, /正整数/);
  assert.equal(edit({qty:'1000000000',price:'0.000001'}).total, 1001);
  for (const price of ['', '-1', '0.0000001', '1000000000000']) assert.match(edit({price}).problem, /单价/);
  for (const freight of ['-1','1.001']) assert.match(approvedOrderChange(order,items,freight).problem, /运费/);
  assert.match(approvedOrderChange({...order,freeAmount:'-1'},items,0).problem, /原单金额/);
  assert.match(approvedOrderChange({...order,freeAmount:10},items,0).problem, /大于零/);
  assert.match(edit({price:'999999999999.99'}).problem, /不能超过/);
});

test('普通订单不得低于已收款，全款换单可登记退款但须沿用运费', () => {
  const paid = {...order, paid:10};
  const reduced = [{...items[0], price:'8.00'}];
  assert.match(approvedOrderChange(paid,reduced,0).problem, /已收款/);
  assert.equal(approvedOrderChange(paid,reduced,0,true).problem, '');
  assert.match(approvedOrderChange(paid,reduced,1,true).problem, /沿用原运费/);
});
