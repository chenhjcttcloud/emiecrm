import test from 'node:test';
import assert from 'node:assert/strict';
import {createBusinessListQuery} from '../src/businessListQuery.js';
import {missingLegacyPaymentLines, prepaymentList, prepaymentSummary, prepaymentCsv, prepaymentFileUrl} from '../src/legacyPrepaymentModel.js';

const live = {id:'current', orderNumber:'N2610010001', previousOrderNumbers:['OLD-1'],
  type:'预收款订单', owner:'签单人甲', customer:'客户甲', status:'已批准',
  created:'2026-10-01 10:30:00', total:10.25, paid:5};
const archive = {archiveOnly:true, id:'legacy-prepayment-2', orderNumber:'OLD-2',
  type:'预收款订单', owner:'签单人乙', customer:'客户乙', status:'已批准',
  created:'2026-10-01T05:00:00Z', collectionStatus:'已回款', total:66.78};
const unknown = {...archive, id:'legacy-prepayment-3', orderNumber:'OLD-3', owner:'签单人丙',
  created:'2026-09-11', customer:'=客户丙', total:null, collectionStatus:''};
const imported = {...live, total:0, paid:0, legacySource:{system:'legacy-feishu-crm'}};
const original = {...archive, id:'legacy-prepayment-1', orderNumber:live.orderNumber, nativeOrderId:live.id,
  sourceNumber:'OLD-1', total:2200, orderTotal:0, collectedTotal:2200, method:'银行转账',
  note:'  原始备注，含"引号"\n 第二行  ', updated:'2026-12-14T18:11:02',
  attachments:[{url:'/api/legacy/history/prepayments/files/900001/1',name:'原始凭证.png',sha256:'私有摘要'}],
  items:[{name:'商品甲',sku:'SKU-60',model:'白色',qty:2,price:0,total:0}],
  paymentDetails:[{method:'银行转账',amount:2200,receiptDate:'2026-07-15',note:'转账凭据'}]};

test('归档与业务预收款合并展示，按北京时间排序并排除现号、曾用号和归档重复', () => {
  const orders = [live, {id:'sale', type:'销售订单'}];
  const archives = [unknown, archive, {...archive, orderNumber:live.orderNumber},
    {...archive, orderNumber:'OLD-1'}, {...archive, id:'duplicate'}];
  const before = structuredClone({orders, archives});
  const rows = prepaymentList(orders, archives);
  assert.deepEqual(rows, [archive, live, unknown]);
  assert.deepEqual({orders, archives}, before);
  const search = createBusinessListQuery(rows);
  assert.deepEqual(search({filter:'签单人丙'}), [unknown]);
  assert.deepEqual(search({query:'old-2'}), [archive]);
  assert.deepEqual(search({query:'客户乙'}), [archive]);
  assert.deepEqual(search({sort:true}), [unknown, live, archive]);
});

test('归档只计笔数，原回款状态不推算已收金额，业务金额按分汇总', () => {
  const rows = [archive, live, unknown, {...live, total:'0.10', paid:'0.01'},
    {...live, status:'已取消', total:100, paid:0}];
  assert.deepEqual(prepaymentSummary(rows), {count:5, archived:2, total:'10.35', paid:'5.01'});
  assert.deepEqual(prepaymentSummary([archive, unknown]), {count:2, archived:2, total:null, paid:null});
});

test('导出使用原单号，已收及缺失金额留空，保留只读标识并防止公式注入', () => {
  const csv = prepaymentCsv([live, archive, unknown]);
  assert.match(csv, /"N2610010001".*"10.25","5"/);
  assert.match(csv, /"OLD-2".*"66.78","","","历史归档（只读）","已回款"/);
  assert.match(csv, /"OLD-3".*"'=客户丙","","","","历史归档（只读）",""/);
  assert.doesNotMatch(csv, /legacy-prepayment|null|undefined/);
});

test('匹配到归档原单时保留业务对象，按旧预收金额显示，归档数据不重复计数或入账', () => {
  const before = structuredClone({imported, original});
  const rows = prepaymentList([imported], [original, {...original, id:'duplicate'}]);
  assert.equal(rows.length,1);
  assert.equal(rows[0].businessOrder,imported);
  assert.equal(rows[0].total,2200);
  assert.equal(rows[0].businessOrder.total,0);
  assert.deepEqual({imported, original},before);
  assert.deepEqual(prepaymentSummary(rows),{count:1,archived:1,total:'0.00',paid:'0.00'});
  const search = createBusinessListQuery(rows);
  for (const query of ['原始备注','第二行','银行转账','原始凭证.png','SKU-60','转账凭据','OLD-1','2200'])
    assert.equal(search({query}).length,1,query);
  const csv = prepaymentCsv(rows);
  assert.match(csv, /"2200","","  原始备注，含""引号""\n 第二行  "/);
  for (const expected of ['OLD-1','银行转账','2026-12-14T18:11:02','原始凭证.png','SKU-60','转账凭据'])
    assert.ok(csv.includes(expected));
  assert.doesNotMatch(csv, /私有摘要|\/api\/|legacySource|nativeOrderId/);
});

test('无可见原单、非旧系统单、旧号或当前编号不符时绝不把关联详情降为独立归档', () => {
  for (const order of [null, live, {...imported, deletedAt:'2026-12-01'}, {...imported,type:'销售订单'},
      {...imported,id:'other'}, {...imported,previousOrderNumbers:['different']}, {...imported,orderNumber:'new'}]) {
    const orders = order ? [order] : [];
    assert.deepEqual(prepaymentList(orders,[original]),prepaymentList(orders,[]));
  }
  for (const sourceNumber of ['',imported.id,imported.orderNumber])
    assert.deepEqual(prepaymentList([imported],[{...original,sourceNumber}]),[imported]);
  assert.deepEqual(prepaymentList([],[{...archive,businessOrder:imported}]),[]);
});

test('旧 CRM 没有真实分笔明细时不以商品总额推算收款，保留正常业务单的兼容规则', () => {
  assert.equal(missingLegacyPaymentLines(live),false);
  assert.equal(missingLegacyPaymentLines(imported),true);
  assert.equal(missingLegacyPaymentLines({...imported,paymentDetails:[]}),true);
  assert.equal(missingLegacyPaymentLines({...imported,paymentDetails:original.paymentDetails}),false);
});

test('原图仅接受旧预收款文件接口的数字记录编号与正整数序号', () => {
  assert.equal(prepaymentFileUrl(original.attachments[0].url),true);
  for (const invalid of ['https://example.org/proof.png','/api/assets/1','//example.org/file',
      ...['id/1','12/0','12/../1','12/1?q=x','12/2#x','12/1/'].map(path=>'/api/legacy/history/prepayments/files/'+path)])
    assert.equal(prepaymentFileUrl(invalid),false,invalid);
});
