import test from 'node:test';
import assert from 'node:assert/strict';
import {dashboardRanks,rankDetails} from '../src/dashboardRankModel.js';

test('rankings preserve customer identities, exact amounts and target basis',()=>{
 const order={owner:'A',customer:'同名',total:'12.10',paid:'5.00',freight:'2.00',items:[{product:'灯',amount:'10.10'}]};
 const [people,customers,products]=dashboardRanks({targetApplicable:true,rankingTargets:{A:'40',B:'10'},orders:[
  {...order,customerId:'1'},{...order,customerId:'2'}]});
 assert.deepEqual(people.map(p=>p.total),['24.20','0.00']);
 assert.equal(customers.length,2);
 assert.equal(products[0].total,'20.20');
 assert.equal(rankDetails(0,people[0],'2026-12').rows[0].at(-1),'50.5%');
 assert.equal(rankDetails(2,products[0]).rows.length,2);
 assert.equal(dashboardRanks({targetApplicable:false,rankingTargets:{A:'40'},orders:[]})[0].length,0);
});
