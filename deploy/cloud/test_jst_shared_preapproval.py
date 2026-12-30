"""Offline shared gateway contract tests. No service source, tokens or live connections."""
from contextlib import closing
from copy import deepcopy
from hashlib import sha256
import importlib.util
import json
import os
from pathlib import Path
import re
import sqlite3
import tempfile
import time
from types import SimpleNamespace
import unittest
from unittest.mock import patch


SPEC = importlib.util.spec_from_file_location(
    'jst_shared_preapproval', Path(__file__).with_name('jst_shared_preapproval.py'))
patcher = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(patcher)

SHOP, OID, SO = 19, 33, 'N2612300012-R1'
LOOKUP, UPLOAD, OUT = 'order-lookup', 'order-upload', '/open/orders/out/simple/query'
FLAGS = ('JST_ALLOW_DOMESTIC_ORDER_WRITE', 'JST_ALLOW_ORDER_UPLOAD', 'JST_ALLOW_ORDER_CHANGE',
         'JST_ALLOW_PREAPPROVAL', 'JST_ALLOW_ORDER_CANCEL')


def number(n):
    return type(n) is int and 0 < n < 2**63


def receipt(oid=OID, so=SO):
    return dict(code=0, data=dict(datas=[dict(so_id=so, o_id=oid, issuccess=True)]))


def response_id(result, so):
    rows = (result.get('data') or {}).get('datas') or result.get('datas') or []
    hits = [r['o_id'] for r in rows if r.get('so_id') == so and r.get('issuccess') is True]
    if len(hits) == 1 and number(hits[0]):
        return hits[0]


def exact_order(reply, shop, so):
    rows = reply['data']['orders']
    if reply['code'] or len(rows) != 1 or reply['data'].get('has_next'):
        raise ValueError('Ambiguous order')
    if str(rows[0]['shop_id']) != shop or rows[0]['so_id'] != so:
        raise ValueError('Different identity')
    return rows[0]['o_id']


def validate_upload(body):
    if body[0].get('shop_status') != 'WAIT_SELLER_SEND_GOODS':
        raise ValueError('Invalid ordinary upload')
    return body[0]


class SharedPreapproval(unittest.TestCase):
    def setUp(self):
        env = patch.dict(os.environ, {**dict.fromkeys(FLAGS, '1'), 'JST_PREAPPROVAL_SHOPS': str(SHOP)}, clear=True)
        env.start()
        self.addCleanup(env.stop)
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = str(Path(tmp.name) / 'test.db')
        with closing(sqlite3.connect(self.path)) as db:
            db.executescript("""
            CREATE TABLE uploads(env,shop,so,digest,status,response,updated,PRIMARY KEY(env,shop,so));
            CREATE TABLE crm_upload_origin(env,shop,so,client,PRIMARY KEY(env,shop,so));
            CREATE TABLE overseas_order_binding(env,o_id,shop,so,PRIMARY KEY(env,o_id),UNIQUE(env,shop,so));
            """)
        self.key = ('production', str(SHOP), SO)
        self.release_key = self.key[:2] + ('release:' + SO,)
        self.order = dict(shop_id=SHOP, so_id=SO, shop_status='WAIT_BUYER_PAY', is_cod=False,
                          pay_amount=0.01, freight=0, wms_co_id=12, order_date='2026-12-30 09:00:00',
                          receiver_name='测试', receiver_mobile='10000000000', receiver_address='虚拟地址',
                          remark='不发货', items=[dict(sku_id='TEST', qty=1, price=0.01, amount=0.01)])
        self.live = dict(deepcopy(self.order), status='WaitPay', paid_amount=0, o_id=OID)
        self.paid = dict(deepcopy(self.order), shop_status='WAIT_SELLER_SEND_GOODS',
                         pay=dict(outer_pay_id=SO+'-PAY', pay_date=self.order['order_date'], amount=0.01,
                                  buyer_account=SO, seller_account='EMIE-CRM', payment='账期挂账（非实收）'))
        self.calls, self.outbound = [], {}
        self.release_reply = receipt()
        self.hold_timeout = False
        self.gateway = dict(os=os, re=re, sqlite3=sqlite3, time=time, json=json, sha256=sha256,
                            closing=closing, server=SimpleNamespace(DATABASE=self.path),
                            ORDER_LOOKUP=LOOKUP, ORDER_UPLOAD=UPLOAD, order_number=number,
                            valid_crm_order_identity=lambda so: so == SO,
                            order_identity=lambda o: ('production', str(o['shop_id']), o['so_id']),
                            upload_record=self.record, upload_response_id=response_id, exact_order=exact_order,
                            owns_order=self.owns, validate_order_upload=validate_upload,
                            upload_order=self.first_upload, direct_query=self.upstream)
        exec(compile(patcher.STAGES, '<public stages>', 'exec'), self.gateway)

    def sql(self, query, *args):
        with closing(sqlite3.connect(self.path)) as db, db:
            return db.execute(query, args).fetchall()

    def record(self, key):
        rows = self.sql('SELECT digest,status,response,updated FROM uploads WHERE env=? AND shop=? AND so=?', *key)
        return rows[0] if rows else None

    def owns(self, oid, shop, client):
        return bool(self.sql('SELECT 1 FROM overseas_order_binding JOIN crm_upload_origin USING(env,shop,so)'
                             ' WHERE o_id=? AND shop=? AND client=?', oid, shop, client))

    def first_upload(self, order, client):
        # Simulate the existing ordinary gateway persisting an uncertain write before I/O.
        self.calls.append('hold')
        self.assertEqual(client, 'domestic')
        self.assertEqual(order, self.order)
        self.assertFalse(self.record(self.key))
        digest = sha256(json.dumps(order, sort_keys=True, ensure_ascii=False).encode()).hexdigest()
        self.sql('INSERT INTO uploads VALUES(?,?,?,?,?,?,?)', *self.key, digest, 'unknown', None, 1)
        if self.hold_timeout:
            return 502, {}
        self.sql('UPDATE uploads SET status=?,response=? WHERE so=?', 'accepted', json.dumps(receipt()), SO)
        self.sql('INSERT INTO overseas_order_binding VALUES(?,?,?,?)', 'production', OID, str(SHOP), SO)
        return 200, receipt()

    def upstream(self, path, biz, timeout):
        self.calls.append(path)
        if path == UPLOAD:
            self.assertEqual(biz, [self.paid])
            self.assertEqual(self.record(self.release_key)[1], 'unknown')
            if isinstance(self.release_reply, Exception):
                raise self.release_reply
            return self.release_reply
        self.assertEqual((biz['shop_id'], biz['so_ids']), (SHOP, [SO]))
        if path == LOOKUP:
            return dict(code=0, data=dict(orders=[self.live]))
        self.assertEqual(path, OUT)
        self.calls[-1] = (OUT, biz['archive'])
        return self.outbound.get(biz['archive'], dict(code=0, data=dict(datas=[])))

    def stage(self, stage, *, client='domestic', order=None, oid=None):
        if order is None:
            order = self.paid if stage == 'release' else self.order
        if oid is None:
            oid = OID if stage == 'release' else 0
        return self.gateway['staged_order'](dict(stage=stage, order=deepcopy(order), oId=oid), client)

    def test_disabled_and_overseas_do_not_claim_orders(self):
        ready = self.gateway['staged_ready']
        disabled = dict(preapproval_enabled=False, preapproval_shop_ids=[])
        self.assertEqual(ready('overseas', True), {})
        self.assertEqual(ready('domestic', False), disabled)
        self.assertEqual(self.stage('hold', client='overseas')[0], 403)
        for flag in FLAGS:
            with self.subTest(flag=flag), patch.dict(os.environ, {flag: '0'}):
                self.assertEqual(ready('domestic', True), disabled)
                self.assertEqual(self.stage('hold')[0], 403)
        for value in ['', '0', '019', '19,', '19,-2', '19, 20', str(2**63)]:
            with self.subTest(value=value), patch.dict(os.environ, JST_PREAPPROVAL_SHOPS=value):
                self.assertEqual(ready('domestic', True), disabled)
        with patch.dict(os.environ, JST_PREAPPROVAL_SHOPS='20,19,20'):
            self.assertEqual(ready('domestic', True), dict(preapproval_enabled=True, preapproval_shop_ids=[19, 20]))
        self.assertEqual(self.stage('hold', order=dict(self.order, shop_id=20))[0], 403)
        self.assertFalse(self.sql('SELECT * FROM crm_upload_origin'))
        self.assertFalse(self.calls)

    def test_bad_payload_never_claims(self):
        for change in [dict(pay={}), dict(is_cod=True), dict(so_id='bad'), dict(pay_amount=0),
                       dict(pay_amount=True), dict(pay_amount=float('nan')), dict(items=[]),
                       dict(items=[dict(self.order['items'][0], qty=True)]),
                       dict(items=[dict(self.order['items'][0], price=False)]),
                       dict(wms_co_id=0), dict(shop_status='WAIT_SELLER_SEND_GOODS')]:
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.stage('hold', order=dict(self.order, **change))
        with self.assertRaises(ValueError):
            self.stage('hold', oid=OID)
        self.assertFalse(self.sql('SELECT * FROM crm_upload_origin'))
        self.assertFalse(self.calls)

    def test_lookup_and_release_cannot_create(self):
        for action in ['lookup', 'release']:
            self.assertEqual(self.stage(action)[0], 403)
        self.assertFalse(self.sql('SELECT * FROM crm_upload_origin'))
        self.assertFalse(self.calls)

    def test_ordinary_and_other_client_orders_are_ineligible(self):
        self.first_upload(self.order, 'domestic')
        for owner in (None, 'domestic', 'overseas'):
            self.sql('DELETE FROM crm_upload_origin')
            if owner:
                self.sql('INSERT INTO crm_upload_origin VALUES(?,?,?,?)', *self.key, owner)
            for action in ['hold', 'lookup', 'release']:
                self.assertEqual(self.stage(action)[0], 403)
        self.assertEqual(self.calls, ['hold'])

    def test_hold_once_lookup_and_exact_repeat(self):
        for action in ['hold', 'hold', 'lookup']:
            self.assertEqual(self.stage(action), (200, receipt()))
        self.assertEqual(self.stage('hold', order=dict(self.order, remark='different'))[0], 409)
        self.assertEqual(self.calls, ['hold'])

    def test_uncertain_hold_even_if_old_is_read_only(self):
        self.hold_timeout = True
        self.assertEqual(self.stage('hold')[0], 502)
        for action in ['hold', 'lookup', 'release']:
            self.assertEqual(self.stage(action)[0], 409)
        self.assertEqual(self.calls, ['hold'])
        self.assertEqual(self.record(self.key)[1], 'unknown')

    def test_binding_and_foreign_identity(self):
        self.stage('hold')
        self.assertEqual(self.stage('release', oid=OID+1)[0], 409)
        self.sql('UPDATE overseas_order_binding SET so=?', 'different')
        self.sql('INSERT INTO crm_upload_origin VALUES(?,?,?,?)', 'production', str(SHOP), 'different', 'domestic')
        self.assertEqual(self.stage('release')[0], 409)
        self.sql('DELETE FROM overseas_order_binding')
        self.assertEqual(self.stage('release')[0], 409)
        self.assertEqual(self.calls, ['hold'])

    def test_release_frozen_fields_and_full_non_cash_tender(self):
        self.stage('hold')
        for change in [dict(amount=0), dict(amount=0.02), dict(payment='现金'), dict(outer_pay_id='different'),
                       dict(buyer_account='other'), dict(extra=True)]:
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.stage('release', order=dict(self.paid, pay=dict(self.paid['pay'], **change)))
        with self.assertRaises(ValueError):
            self.stage('release', order=dict(self.paid, pay_amount=1, pay=dict(self.paid['pay'], amount=True)))
        for change in [dict(receiver_address='other'), dict(wms_co_id=20),
                       dict(pay_amount=1, pay=dict(self.paid['pay'], amount=1))]:
            self.assertEqual(self.stage('release', order=dict(self.paid, **change))[0], 409)
        self.assertEqual(self.calls, ['hold'])

    def test_changed_vendor_order_blocks_release(self):
        self.stage('hold')
        initial = self.live
        for change in [dict(o_id=OID+1), dict(status='Cancelled'), dict(shop_status='WAIT_SELLER_SEND_GOODS'),
                       dict(paid_amount=0.01), dict(paid_amount=False), dict(pay_amount=0.02),
                       dict(is_cod=True), dict(wms_co_id=13), dict(items=[dict(initial['items'][0], qty=True)]),
                       dict(send_date='sent'), dict(express_no='sent'), dict(freight=1), dict(free_amount=1),
                       dict(receiver_name='other'), dict(receiver_address='different'), dict(receiver_mobile='changed'),
                       dict(items=[dict(initial['items'][0], sku_id='OTHER')])]:
            with self.subTest(change=change):
                self.live = dict(initial, **change)
                self.assertEqual(self.stage('release')[0], 409)
        self.assertNotIn(UPLOAD, self.calls)
        self.assertIsNone(self.record(self.release_key))

    def test_live_or_archived_outbound_or_incomplete_response_blocks(self):
        self.stage('hold')
        for archive in [True, False]:
            for response in [dict(code=0, data=dict(datas=[{}])), dict(code=0, data=dict(datas=[], has_next=True)),
                             dict(code=1, data=dict(datas=[])), dict(code=0, data={})]:
                with self.subTest(archive=archive, response=response):
                    self.outbound = {archive: response}
                    self.assertEqual(self.stage('release')[0], 409)
        self.assertNotIn(UPLOAD, self.calls)
        self.assertIsNone(self.record(self.release_key))

    def test_release_preserves_hold_and_idempotently_reuses_same_receipt(self):
        self.stage('hold')
        frozen = self.record(self.key)
        self.assertEqual(self.stage('release'), (200, receipt()))
        self.live['status'] = 'WaitConfirm'
        self.assertEqual(self.stage('release'), (200, receipt()))
        self.assertEqual(self.stage('lookup'), (200, receipt()))
        self.assertEqual(self.calls, ['hold', LOOKUP, (OUT, False), (OUT, True), UPLOAD])
        self.assertEqual(self.record(self.key), frozen)
        self.assertEqual(self.record(self.release_key)[1], 'accepted')

    def test_timeout_release_never_resent(self):
        self.stage('hold')
        self.release_reply = TimeoutError('synthetic timeout')
        with self.assertRaises(TimeoutError):
            self.stage('release')
        self.assertEqual(self.stage('release')[0], 409)
        self.assertEqual(self.record(self.release_key)[1], 'unknown')
        self.assertEqual(self.calls.count(UPLOAD), 1)

    def test_mismatched_receipt_rejected_without_retry(self):
        self.stage('hold')
        self.release_reply = receipt(OID+1)
        self.assertEqual(self.stage('release')[0], 409)
        self.assertEqual(self.stage('release')[0], 409)
        self.assertEqual(self.record(self.release_key)[1], 'unknown')
        self.assertEqual(self.calls.count(UPLOAD), 1)


if __name__ == '__main__':
    unittest.main()
