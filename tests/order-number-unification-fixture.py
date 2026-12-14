"""Exercise the real migration CLI against a dedicated, disposable MySQL container.

The fixture host, database and password are intentionally fixed. No application
.env file, production endpoint or user credential is read by this runner.
"""
import copy
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile

DATABASE = 'emiecrm_renumber_test'
CONTAINER = 'emiecrm-renumber-fixture'
NETWORK = 'emiecrm-renumber-test-20261211'
IMAGE = 'emiecrm:order-numbers-test-20261211'
IMAGE_ID = subprocess.check_output(['docker', 'image', 'inspect', '--format', '{{.Id}}', IMAGE], text=True).strip()
ROOT = Path(__file__).resolve().parents[1]
REPORTS = Path(tempfile.mkdtemp(prefix='emiecrm-renumber-fixture-'))
REPORTS.chmod(0o700)


def command(args, *, input=None, success=True):
    result = subprocess.run(args, input=input, text=True, capture_output=True)
    if success:
        assert result.returncode == 0, (args, result.stdout, result.stderr)
    else:
        assert result.returncode != 0, (args, result.stdout, result.stderr)
    return result


def sql(statement):
    assert CONTAINER == 'emiecrm-renumber-fixture' and DATABASE.endswith('_test')
    client = 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -D emiecrm_renumber_test --default-character-set=utf8mb4 --batch --raw --skip-column-names'
    return command(['docker', 'exec', '-i', CONTAINER, 'sh', '-c', client], input=statement).stdout.strip()


def literal(value):
    encoded = json.dumps(value, ensure_ascii=False, separators=(',', ':')).encode().hex()
    return 'CONVERT(0x' + encoded + ' USING utf8mb4)'


def state():
    return json.loads(sql('SELECT payload FROM state WHERE id=1;'))


def stored(table, key):
    assert table in {'legacy_history_order_policy', 'feishu_order_approvals', 'jst_credit_pushes', 'jst_shipments', 'legacy_history_records'}
    assert key in {'order_id', 'id'}
    return sql('SELECT CONCAT(' + key + ",':',SHA2(payload,256)) FROM " + table + ' ORDER BY ' + key + ';')


def cli(mode, filename, *, success=True, checksum=None):
    path = REPORTS / filename
    args = ['docker', 'run', '--rm', '--user', '0', '--network', NETWORK,
            '-e', 'CRM_DB_HOST=' + CONTAINER, '-e', 'CRM_DB_NAME=' + DATABASE,
            '-e', 'CRM_DB_USER=root', '-e', 'CRM_DB_PASSWORD=fixture-only',
            '-v', str(REPORTS) + ':/reports', '--entrypoint', 'java', IMAGE_ID,
            '-Dloader.main=com.emie.crm.tools.OrderNumberUnification',
            '-cp', '/app/crm.jar', 'org.springframework.boot.loader.launch.PropertiesLauncher',
            mode, '/reports/' + filename, DATABASE]
    if mode == 'commit':
        args.append(checksum or hashlib.sha256(path.read_bytes()).hexdigest())
    return command(args, success=success)


def seed():
    sql('DROP TRIGGER IF EXISTS renumber_policy_failure;')
    tables = sql('SHOW TABLES;').splitlines()
    assert 'state' in tables
    for table in tables:
        assert table.replace('_', '').isalnum()
        sql('DELETE FROM `' + table + '`;')
    old = {'id': 'history-order-fixture', 'orderNumber': '2026-11-00001234',
           'type': '销售订单', 'status': '草稿', 'created': '2026-11-24',
           'updated': '2026-11-24T05:00:00', 'customerId': 'c1', 'customer': '合成客户',
           'owner': '合成销售', 'total': '100.00123', 'paid': '101.00',
           'items': [{'product': 'p1', 'qty': '2', 'price': '50.000615'}],
           'legacySource': {'system': 'legacy-feishu-crm', 'workflowCompleted': False}}
    native = {'id': '2026-11-00000001', 'type': '销售订单', 'status': '已批准',
              'created': '2026-11-23T16:30:00Z', 'updated': '2026-11-25 09:00:00',
              'customerId': 'c1', 'customer': '合成客户', 'owner': '合成销售',
              'total': '20.00', 'paid': '20.00',
              'items': [{'product': 'p1', 'qty': 2, 'price': '10.00'}]}
    third = {'id': 'JS-fixture-original-link', 'orderNumber': '2026-11-00000002',
             'type': '预收款订单', 'status': '草稿', 'created': '2026-11-25 00:00:00',
             'customerId': 'c1', 'total': 8, 'paid': 0, 'items': []}
    existing = {'id': 'N2611240002', 'type': '销售订单', 'status': '草稿',
                'created': '2026-11-24 10:00:00', 'total': 1, 'paid': 0, 'items': []}
    data = {'revision': 1, 'customers': [{'id': 'c1', 'name': '合成客户', 'balance': '77.23'}],
            'products': [{'id': 'p1', 'name': '合成商品'}], 'orders': [native, existing, third, old],
            'unrelatedConfiguration': {'keep': 'unchanged'}}
    policy = {'orderId': old['id'], 'baseline': copy.deepcopy(old), 'originalBaseline': copy.deepcopy(old),
              'baselinePaid': old['paid'], 'approvalReady': False, 'shipmentVerified': False,
              'historicalFundsIncludedInOpening': True, 'issues': ['SOURCE_PRECISION']}
    sql('INSERT INTO state(id,payload) VALUES(1,' + literal(data) + ');')
    sql("INSERT INTO legacy_history_order_policy(order_id,payload) VALUES('history-order-fixture'," + literal(policy) + ');')
    sql("INSERT INTO order_number_reservations(actor_name,scope,request_id,number_day,sequence_no,order_number,order_id,consumed) VALUES"
        "('existing','ORDINARY','existing-request-0002','2026-11-24',2,'N2611240002','N2611240002',TRUE),"
        "('pending','ORDINARY','pending-request-0004','2026-11-24',4,'N2611240004','N2611240004',FALSE);")
    approval = {'orderId': native['id'], 'status': 'APPROVED', 'instanceCode': 'fixture-frozen-approval',
                'orderSnapshot': copy.deepcopy(native), 'form': [{'id': 'number', 'value': native['id']}]}
    erp = {'orderId': native['id'], 'status': 'ACCEPTED', 'soId': 'CRM-' + 'a' * 32,
           'oId': 42, 'snapshot': copy.deepcopy(native), 'request': {'so_id': 'CRM-' + 'a' * 32}}
    sql("INSERT INTO feishu_order_approvals(order_id,status,instance_code,payload) VALUES('2026-11-00000001','APPROVED','fixture-frozen-approval'," + literal(approval) + ');')
    for table in ['jst_credit_pushes', 'jst_shipments']:
        sql('INSERT INTO ' + table + "(order_id,payload) VALUES('2026-11-00000001'," + literal(erp) + ');')
    sql("INSERT INTO legacy_history_records(id,base_token,table_id,record_id,table_name,payload) VALUES('raw-fixture','base-fixture','table-fixture','record-fixture','合成原始数据'," + literal({'orderNumber': old['orderNumber'], 'total': old['total']}) + ');')
    return data, policy


def unchanged_numbers_removed(value):
    result = copy.deepcopy(value)
    result.pop('revision', None)
    for order in result['orders']:
        if not order['id'].startswith('N'):
            order.pop('orderNumber', None)
            order.pop('previousOrderNumbers', None)
    return result


assert sql('SELECT DATABASE();') == DATABASE
sql((ROOT / 'backend/src/main/resources/schema.sql').read_text())
cases = []

before, original_policy = seed()
immutable = {table: stored(table, 'id' if table == 'legacy_history_records' else 'order_id')
             for table in ['feishu_order_approvals', 'jst_shipments', 'jst_credit_pushes', 'legacy_history_records']}
cli('preview', 'success.json')
assert state() == before
cli('commit', 'success.json')
after = state()
assert after['revision'] == 2
assert unchanged_numbers_removed(before) == unchanged_numbers_removed(after)
by_id = {row['id']: row for row in after['orders']}
assert by_id['history-order-fixture']['orderNumber'] == 'N2611240005'
assert by_id['2026-11-00000001']['orderNumber'] == 'N2611240006'
assert by_id['JS-fixture-original-link']['orderNumber'] == 'N2611250001'
assert by_id['history-order-fixture']['previousOrderNumbers'] == ['2026-11-00001234']
assert by_id['N2611240002'] == before['orders'][1]
assert sql('SELECT COUNT(*) FROM order_number_reservations;') == '5'
assert sql('SELECT COUNT(*) FROM audit;') == '1'
for table, digest in immutable.items():
    assert stored(table, 'id' if table == 'legacy_history_records' else 'order_id') == digest
policy = json.loads(sql("SELECT payload FROM legacy_history_order_policy WHERE order_id='history-order-fixture';"))
assert policy['originalBaseline'] == original_policy['originalBaseline']
assert policy['baselinePaid'] == original_policy['baselinePaid']
assert policy['baseline']['orderNumber'] == 'N2611240005'
cli('commit', 'success.json')
assert state() == after and sql('SELECT COUNT(*) FROM audit;') == '1'
cli('preview', 'empty.json')
cli('commit', 'empty.json')
assert state() == after and sql('SELECT COUNT(*) FROM audit;') == '1'
cases.append('original-date numbering, reservation collisions, frozen snapshots, financial invariants, same-plan retry and empty rerun')

seed()
cli('preview', 'wrong-hash.json')
before = state()
cli('commit', 'wrong-hash.json', checksum='0' * 64, success=False)
assert state() == before and sql('SELECT COUNT(*) FROM order_number_reservations;') == '2'
cases.append('wrong preview file hash rejected before writes')

seed()
cli('preview', 'stale.json')
before = state(); before['revision'] += 1; before['unrelatedConfiguration']['keep'] = 'concurrent edit'
sql('UPDATE state SET payload=' + literal(before) + ' WHERE id=1;')
cli('commit', 'stale.json', success=False)
assert state() == before and sql('SELECT COUNT(*) FROM order_number_reservations;') == '2'
assert sql('SELECT COUNT(*) FROM audit;') == '0'
cases.append('stale business revision rejected without clobbering a concurrent edit')

seed()
cli('preview', 'reservation-conflict.json')
sql("INSERT INTO order_number_reservations(actor_name,scope,request_id,number_day,sequence_no,order_number,order_id,consumed) VALUES('racer','ORDINARY','racer-request-0005','2026-11-24',5,'N2611240005','N2611240005',FALSE);")
before = state()
cli('commit', 'reservation-conflict.json', success=False)
assert state() == before and sql('SELECT COUNT(*) FROM order_number_reservations;') == '3'
assert sql('SELECT COUNT(*) FROM audit;') == '0'
cases.append('a number reserved after preview rejects the stale plan atomically')

seed()
cli('preview', 'rollback.json')
before = state(); policy_before = stored('legacy_history_order_policy', 'order_id')
sql("CREATE TRIGGER renumber_policy_failure BEFORE UPDATE ON legacy_history_order_policy FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='isolated-renumber-policy-failure';")
cli('commit', 'rollback.json', success=False)
assert state() == before and sql('SELECT COUNT(*) FROM order_number_reservations;') == '2'
assert stored('legacy_history_order_policy', 'order_id') == policy_before
assert sql('SELECT COUNT(*) FROM audit;') == '0'
sql('DROP TRIGGER renumber_policy_failure;')
cases.append('a real MySQL failure rolls back number reservations, policies, state and audit together')

report = {'passed': True, 'database': DATABASE, 'container': CONTAINER, 'imageId': IMAGE_ID, 'cases': cases,
          'reports': str(REPORTS), 'productionCredentialsRead': False, 'externalRequests': 0}
(REPORTS / 'integration-result.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
print(json.dumps(report, ensure_ascii=False, indent=2))
