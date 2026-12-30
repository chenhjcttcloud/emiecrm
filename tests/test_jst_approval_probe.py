import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import jst_approval_probe as probe


class ProbeTest(unittest.TestCase):
    def test_production_blocked(self):
        with patch.dict(os.environ, JST_ENV='production'), patch.dict(probe.api, call=self.fail, query=self.fail):
            with self.assertRaises(RuntimeError):
                probe.run('approved', 'create')

    def test_transitions(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(probe, 'ROOT', Path(temp)), \
                patch.dict(os.environ, JST_ENV='sandbox'):
            original = Path.read_text
            def read(path):
                if path.name == 'sandbox-credit-probe.json':
                    return '{"order":{"items":[{}],"pay_amount":0.01,"shop_id":1}}'
                return original(path)
            for case in ['approved', 'withdrawn', 'rejected']:
                row = dict(o_id=12, paid_amount=0, pay_amount=0.01, status='WaitPay', shop_status='WAIT_BUYER_PAY')
                calls = []
                def call(path, body):
                    calls.append(path)
                    if len(calls) == 1:
                        self.assertNotIn('pay', body[0])
                        row.update(so_id=body[0]['so_id'])
                    elif case == 'approved':
                        self.assertEqual(body[0]['so_id'], row['so_id'])
                        row.update(status='WaitConfirm', paid_amount=body[0]['pay']['amount'], shop_status=body[0]['shop_status'])
                    else:
                        self.assertEqual(body['o_ids'], [12])
                        row.update(status='Cancelled')
                    return dict(code=0)
                with patch.object(Path, 'read_text', read), patch.dict(probe.api, call=call, query=lambda order: [row.copy()]):
                    probe.run(case, 'create')
                    with self.assertRaises(FileExistsError):
                        probe.run(case, 'create')
                    row['o_id'] = 13
                    with self.assertRaises(RuntimeError):
                        probe.run(case, 'transition')
                    row['o_id'] = 12
                    probe.run(case, 'transition')
                    probe.run(case, 'inspect')
                    row.update(status='WaitPay', paid_amount=0, shop_status='WAIT_BUYER_PAY')
                    with self.assertRaises(FileExistsError):
                        probe.run(case, 'transition')
                    self.assertEqual(len(calls), 2)
