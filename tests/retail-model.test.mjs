import assert from 'node:assert/strict';
import test from 'node:test';
import {retailCount,retailMonthToDate,retailPeriod,retailPeriodError,retailReportPath,retailTime,RETAIL_CUSTOMER_NAME} from '../src/retailModel.js';

test('本月范围按北京时间从月初到今天，跨年后重置',()=>{
  assert.deepEqual(retailMonthToDate(new Date('2026-12-25T01:00:00Z')),{start:'2026-12-01',end:'2026-12-25'});
  assert.deepEqual(retailMonthToDate(new Date('2026-12-31T15:59:59Z')),{start:'2026-12-01',end:'2026-12-31'});
  assert.deepEqual(retailMonthToDate(new Date('2026-12-31T16:00:00Z')),{start:'2027-01-01',end:'2027-01-01'});
});
test('上海日期跨年，近 30 天包含当天',()=>{
  assert.deepEqual(retailPeriod(30,new Date('2026-12-31T16:00:00Z')),{start:'2026-12-03',end:'2027-01-01'});
  assert.deepEqual(retailPeriod(1,new Date('2026-12-31T15:59:59Z')),{start:'2026-12-31',end:'2026-12-31'});
});
test('统计范围以自然日计算，最多 93 天',()=>{
  assert.equal(retailPeriodError({start:'2026-07-01',end:'2026-10-01'}),'');
  assert.match(retailPeriodError({start:'2026-07-01',end:'2026-10-02'}),/93/);
  assert.ok(retailPeriodError({start:'2026-02-29',end:'2026-03-01'}));
  assert.ok(retailPeriodError({start:'2026-07-01',end:'2026-06-30'}));
});
test('跨页签不复用订单搜索条件，店铺编号保持精度',()=>{
  const query={...retailPeriod(),shopId:'987654321234567891',basis:'ship',view:'orders',filter:'REVIEW',page:3,q:'  a + b&c  '};
  const params=view=>new URLSearchParams(retailReportPath({...query,view}).split('?')[1]);
  assert.equal(params('orders').get('q'),'a + b&c');
  assert.equal(params('orders').get('shopId'),query.shopId);
  assert.equal(params('orders').get('page'),'3');
  for(const view of ['overview','products','buyers']){
    assert.equal(params(view).has('q'),false);
    assert.equal(params(view).has('filter'),false);
  }
});
test('客户市场应用于所有报表和客户订单，全部市场沿用原查询',()=>{
  const base={...retailPeriod(),shopId:'7',basis:'order',page:1,filter:'SALE'};
  const params=q=>new URLSearchParams(retailReportPath({...base,...q}).split('?')[1]);
  for(const view of ['overview','orders','products','buyers','customers']){
    assert.equal(params({view,market:'ALL'}).has('market'),false);
    for(const market of ['DOMESTIC','OVERSEAS','UNKNOWN'])
      assert.equal(params({view,market}).get('market'),market);
  }
  const drill=params({view:'orders',market:'OVERSEAS',customer:'C-AB12CDEF23145555'});
  assert.equal(drill.get('market'),'OVERSEAS');
  assert.equal(drill.get('shopId'),'7');
  assert.equal(drill.has('start'),false);
});
test('同步时间转为上海时间，原单日期不做时差移位，未知值不伪装为零',()=>{
  assert.equal(retailTime('2026-12-31T16:45:00.000Z'),'2027-01-01 00:45:00');
  assert.equal(retailTime('2026-12-31T16:45:00'),'2026-12-31 16:45:00');
  assert.equal(retailTime(null),'—');
  assert.equal(retailCount(null),'—');
  assert.equal(retailCount(0),'0');
});

test('精确 SKU 筛选不会被编码成模糊查询或跟随至其他页签',()=>{
  const params={...retailPeriod(),view:'orders',page:1,filter:'SALE',basis:'ship',shopId:'1',q:'',sku:'A+1&.02'};
  const query=new URLSearchParams(retailReportPath(params).split('?')[1]);
  assert.equal(query.get('sku'),params.sku);
  assert.equal(query.has('q'),false);
  assert.equal(retailReportPath({...params,view:'products'}).includes('sku='),false);
  assert.equal(retailReportPath({...params,sku:''}).includes('sku='),false);
});

test('客户档案和客户订单覆盖已同步历史，使用独立的精确客户参数',()=>{
  const customer='C-AB12CDEF23145555';
  const query={start:'',end:'',view:'customers',shopId:'1',page:1,basis:'ship',filter:'ALL',q:customer};
  assert.equal(retailPeriodError(query),'');
  const archive=new URLSearchParams(retailReportPath(query).split('?')[1]);
  assert.equal(archive.get('q'),customer);
  assert.equal(archive.has('start'),false);
  const orders={...query,view:'orders',q:'',customer,filter:'SALE'};
  assert.equal(retailPeriodError(orders),'');
  const params=new URLSearchParams(retailReportPath(orders).split('?')[1]);
  assert.equal(params.get('customer'),customer);
  assert.equal(params.get('filter'),'SALE');
  assert.equal(params.has('basis'),false);
});

test('统一显示名称可以搜索，客户明细继续使用原来的精确买家身份与统计日期',()=>{
  const query={...retailPeriod(),view:'orders',shopId:'7',page:1,basis:'ship',filter:'SALE',q:RETAIL_CUSTOMER_NAME};
  const params=new URLSearchParams(retailReportPath(query).split('?')[1]);
  assert.equal(params.has('q'),false);
  const buyers=new URLSearchParams(retailReportPath({...query,view:'customers',q:'亿觅'}).split('?')[1]);
  assert.equal(buyers.has('q'),false);
  const detail=new URLSearchParams(retailReportPath({...query,q:'',periodCustomer:'C-AB12CDEF23145555'}).split('?')[1]);
  assert.equal(detail.get('q'),'C-AB12CDEF23145555');
  assert.equal(detail.get('basis'),'ship');
  assert.equal(detail.get('start'),query.start);
});
