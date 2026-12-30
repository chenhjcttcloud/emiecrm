"""Sandbox only. Probe same-order transitions, never audit or dispatch goods."""
import argparse
import json
import os
import runpy
from datetime import datetime
from pathlib import Path
from uuid import uuid4
from zoneinfo import ZoneInfo

api = runpy.run_path(str(Path(__file__).with_name('jushuitan-credit-probe.py')))
ROOT = Path('/data/approval-probe')
UPLOAD = '/open/jushuitan/orders/upload'


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def save_once(path, value):
    with path.open('x', encoding='utf8') as file:
        json.dump(value, file, ensure_ascii=False)
        file.flush()
        os.fsync(file.fileno())


def run(case, action):
    check(os.environ.get('JST_ENV') == 'sandbox' and __debug__, 'Sandbox and Python assertions required')
    directory = ROOT / case
    directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    marker = directory / 'order.json'
    now = datetime.now(ZoneInfo('Asia/Shanghai')).strftime('%Y-%m-%d %H:%M:%S')
    if action == 'create':
        order = json.loads(Path('/data/sandbox-credit-probe.json').read_text())['order']
        check(len(order['items']) == 1 and order['pay_amount'] == 0.01, 'Unexpected sandbox fixture')
        number = 'EMIE-TEST-' + uuid4().hex[:16]
        order.update(so_id=number, shop_buyer_id=number, order_date=now, shop_status='WAIT_BUYER_PAY',
                     remark='沙箱审批测试，禁止发货')
        order.pop('pay', None)
        order.pop('question_desc', None)
        order['items'][0]['outer_oi_id'] = number + '-1'
        save_once(marker, order)
        print(number, flush=True)
        result = api['call'](UPLOAD, [order])
        check(result.get('code') == 0, 'Upload uncertain, inspect only')
    else:
        order = json.loads(marker.read_text())
    rows = api['query'](order)
    check(len(rows) == 1 and rows[0]['so_id'] == order['so_id'] and
          type(rows[0]['o_id']) is int and rows[0]['o_id'] > 0, 'Expected exactly one matching ERP order')
    row = rows[0]
    print(json.dumps(row, ensure_ascii=False))
    if action == 'inspect':
        return
    check(row['status'] == 'WaitPay' and row['shop_status'] == 'WAIT_BUYER_PAY'
          and float(row['paid_amount']) == 0 and float(row['pay_amount']) == 0.01, 'Unexpected initial state')
    if action == 'create':
        save_once(directory / 'initial.json', row)
        return
    initial = json.loads((directory / 'initial.json').read_text())
    check(initial['o_id'] == row['o_id'] and initial['so_id'] == row['so_id'], 'Order identity changed')
    save_once(directory / 'attempt.json', dict(action=action, time=now))
    if case == 'approved':
        order.update(shop_status='WAIT_SELLER_SEND_GOODS',
                     pay=dict(outer_pay_id=order['so_id'] + '-PAY', pay_date=now, amount=0.01,
                              payment='账期挂账（非实收）', seller_account='EMIE-CRM', buyer_account=order['so_id']))
        result = api['call'](UPLOAD, [order])
        expected = {'WaitConfirm', 'WaitFConfirm'}
    else:
        result = api['call']('/open/jushuitan/orderbyoid/cancel',
                             dict(o_ids=[row['o_id']], cancel_type='不需要了', remark='沙箱测试 ' + case))
        expected = {'Cancelled'}
    check(result.get('code') == 0, 'Transition uncertain, inspect only')
    final = api['query'](order)
    save_once(directory / 'final.json', final)
    print(json.dumps(final, ensure_ascii=False))
    check(len(final) == 1 and final[0]['so_id'] == order['so_id'] and final[0]['o_id'] == row['o_id']
          and final[0]['status'] in expected, 'Unexpected transition, inspect only')
    if case == 'approved':
        check(final[0]['shop_status'] == 'WAIT_SELLER_SEND_GOODS' and float(final[0]['paid_amount']) == 0.01,
              'Tender mismatch')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('case', choices=['approved', 'rejected', 'withdrawn'])
    parser.add_argument('action', choices=['create', 'inspect', 'transition'])
    args = parser.parse_args()
    run(args.case, args.action)
