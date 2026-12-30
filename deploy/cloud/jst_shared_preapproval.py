"""Install domestic staged orders on the verified shared gateway without rewriting its credential code."""
from hashlib import sha256

BASE = 'd6a51ce3c2f6c56f6e4a68a17f577a162a8f1d8b02befc6c47fc015d59ee94fb'

# This block runs inside the existing single-request gateway process (Python 3.6).
STAGES = '''
def preapproval_shops(client):
    if client != 'domestic' or any(os.getenv(k) != '1' for k in
            ('JST_ALLOW_DOMESTIC_ORDER_WRITE','JST_ALLOW_ORDER_UPLOAD','JST_ALLOW_ORDER_CHANGE',
             'JST_ALLOW_PREAPPROVAL','JST_ALLOW_ORDER_CANCEL')):
        return []
    values = os.getenv('JST_PREAPPROVAL_SHOPS','').split(',')
    if len(values) > 100 or not all(re.fullmatch(r'[1-9][0-9]{0,18}', n) and order_number(int(n)) for n in values):
        return []
    return sorted(set(map(int, values)))


def staged_ready(client, writable):
    if client != 'domestic':
        return {}
    shops = preapproval_shops(client) if writable else []
    return dict(preapproval_enabled=bool(shops), preapproval_shop_ids=shops)


def stage_digest(order):
    return sha256(json.dumps(order, sort_keys=True, ensure_ascii=False, allow_nan=False).encode()).hexdigest()


def stage_owner(db, identity):
    return db.execute('SELECT client FROM crm_upload_origin WHERE env=? AND shop=? AND so=?', identity).fetchone()


def stage_reference(key, create):
    # A separate marker is required even when a legacy order happens to have identical fields.
    marker = key[:2] + ('hold:' + key[2],)
    with closing(sqlite3.connect(server.DATABASE, timeout=1)) as db, db:
        db.execute('BEGIN IMMEDIATE')
        if create and not stage_owner(db, key) and not stage_owner(db, marker):
            if db.execute('SELECT 1 FROM uploads WHERE env=? AND shop=? AND so=?', key).fetchone():
                return False
            for k in (key,marker):
                db.execute('INSERT INTO crm_upload_origin VALUES(?,?,?,?)', (*k,'domestic'))
        return stage_owner(db,key) == stage_owner(db,marker) == ('domestic',)


def staged_receipt(result, so):
    rows = (result.get('data') or {}).get('datas') or result.get('datas', [])
    if result.get('code') == 0 and len(rows) == 1:
        return upload_response_id(result, so)


def live_hold(order, oid):
    # Re-read the specific order at the write boundary. Releasing cannot change its destination.
    shop, so = order['shop_id'], order['so_id']
    filters = dict(shop_id=shop, so_ids=[so], page_index=1, page_size=20)
    reply = direct_query(ORDER_LOOKUP, filters, timeout=5)
    if exact_order(reply,str(shop),so) != oid:
        return False
    row = reply['data']['orders'][0]
    if (row.get('status') != 'WaitPay' or row.get('shop_status') != 'WAIT_BUYER_PAY'
            or type(row.get('paid_amount')) not in (int,float) or type(row.get('pay_amount')) not in (int,float)
            or row.get('paid_amount') != 0 or row.get('pay_amount') != order['pay_amount']
            or row.get('is_cod') is not False or row.get('wms_co_id') != order['wms_co_id']
            or row.get('send_date') or row.get('express_no')):
        return False
    for field in ('receiver_name','receiver_mobile','receiver_phone','receiver_state','receiver_city',
                  'receiver_district','receiver_address','remark'):
        if (row.get(field) or '') != (order.get(field) or ''):
            return False
    def lines(o):
        return sorted([(i.get('sku_id'),i.get('qty'),i.get('price'),i.get('amount')) for i in o.get('items',[])])
    if (not isinstance(row.get('items'),list) or not all(isinstance(i,dict) and isinstance(i.get('sku_id'),str)
            and type(i.get('qty')) in (int,float) and type(i.get('amount')) in (int,float)
            and type(i.get('price')) in (int,float) for i in row['items']) or lines(row) != lines(order)):
        return False
    if any(row.get(k,0) != order.get(k,0) for k in ('freight','free_amount')):
        return False
    for archive in (False,True):
        check = direct_query('/open/orders/out/simple/query',dict(filters,archive=archive),timeout=4)
        data = check.get('data') or {}
        if check.get('code') != 0 or data.get('datas') != [] or data.get('has_next'):
            return False
    return True


def staged_order(body, client):
    shops = preapproval_shops(client)
    if not shops:
        return 403, {'error':'preapproval_disabled'}
    if set(body) != {'stage','order','oId'} or body.get('stage') not in ('hold','lookup','release'):
        raise ValueError('Invalid stage')
    stage, order, oid = body['stage'], body['order'], body['oId']
    if not isinstance(order,dict) or not order_number(order.get('shop_id')) or order['shop_id'] not in shops:
        return 403, {'error':'shop_not_enabled'}
    hold = dict(order)
    so, amount = order.get('so_id'), order.get('pay_amount')
    if (not valid_crm_order_identity(so) or not order_number(order.get('wms_co_id'))
            or type(amount) not in (float,int) or not 0 < amount <= 999999999999.99
            or order.get('is_cod',False) is not False or not order.get('order_date')
            or not isinstance(order.get('items'),list) or not order['items']
            or not all(isinstance(x,dict) and isinstance(x.get('sku_id'),str) and x.get('sku_id')
            and order_number(x.get('qty')) and type(x.get('price')) in (int,float)
            and type(x.get('amount')) in (int,float) for x in order['items'])):
        raise ValueError('Invalid order')
    if stage == 'release':
        validate_order_upload([order])
        if (not order_number(oid) or not isinstance(order.get('pay'),dict)
                or type(order['pay'].get('amount')) not in (int,float) or hold.pop('pay',None) != {
                'outer_pay_id':so+'-PAY','pay_date':order['order_date'],'amount':amount,
                'buyer_account':so,'seller_account':'EMIE-CRM','payment':'账期挂账（非实收）'}):
            raise ValueError('Non-cash tender required')
        hold['shop_status'] = 'WAIT_BUYER_PAY'
    elif type(oid) is not int or oid != 0 or 'pay' in order or order.get('shop_status') != 'WAIT_BUYER_PAY':
        raise ValueError('Unpaid order required')
    key = order_identity(order)
    digest = stage_digest(hold)
    if not stage_reference(key, stage == 'hold'):
        return 403, {'error':'not_staged_by_domestic_client'}
    rec = upload_record(key)
    if stage == 'hold' and not rec:
        # The ordinary path checks for a vendor collision and persists "unknown" before sending once.
        return upload_order(hold, client)
    if not rec or rec[0] != digest or rec[1] != 'accepted':
        return 409, {'error':'no_confirmed_hold'}
    ack = json.loads(rec[2])
    bound = staged_receipt(ack,so)
    if not bound or not owns_order(bound,key[1],client):
        return 409, {'error':'hold_not_bound'}
    with closing(sqlite3.connect(server.DATABASE, timeout=1)) as db:
        binding = db.execute('SELECT o_id FROM overseas_order_binding WHERE env=? AND shop=? AND so=?',key).fetchone()
    if binding != (bound,):
        return 409, {'error':'hold_identity_mismatch'}
    if stage != 'release':
        return 200, ack
    if oid != bound:
        return 409, {'error':'hold_identity_mismatch'}
    release = key[:2] + ('release:' + so,)
    digest = stage_digest(order)
    prior = upload_record(release)
    if prior:
        if prior[0] == digest and prior[1] == 'accepted':
            return 200, json.loads(prior[2])
        return 409, {'error':'reconcile_release_only'}
    if not live_hold(hold, oid):
        return 409, {'error':'hold_changed_or_outbound'}
    with closing(sqlite3.connect(server.DATABASE,timeout=1)) as db, db:
        db.execute('BEGIN IMMEDIATE')
        if db.execute('INSERT OR IGNORE INTO uploads VALUES(?,?,?,?,?,?,?)',
                      (*release,digest,'unknown',None,int(time.time()))).rowcount != 1:
            return 409, {'error':'reconcile_release_only'}
        db.execute('INSERT INTO crm_upload_origin VALUES(?,?,?,?)',(*release,client))
    result = direct_query(ORDER_UPLOAD,[order],timeout=12)
    if staged_receipt(result,so) != oid:
        return 409, {'error':'release_unconfirmed'}
    with closing(sqlite3.connect(server.DATABASE,timeout=1)) as db, db:
        db.execute("UPDATE uploads SET status='accepted',response=?,updated=? WHERE env=? AND shop=? AND so=? AND digest=? AND status='unknown'",
                   (json.dumps(result,ensure_ascii=False),int(time.time()),*release,digest))
    return 200, result


'''


def patch_source(raw):
    if sha256(raw.encode()).hexdigest() != BASE:
        raise ValueError('Unexpected shared gateway version')
    def replace(source, before, after):
        if source.count(before) != 1:
            raise ValueError('Unexpected gateway layout')
        return source.replace(before, after)
    insert = 'def validate_order_upload(body):'
    raw = replace(raw, insert, STAGES + insert)
    field = "            'callbacks_enabled': False,"
    raw = replace(raw, field, field + '\n            **staged_ready(self.client(), writable),')
    original = """                    order = validate_order_upload(body)
                    path = ORDER_UPLOAD
                    status, result = upload_order(order, self.client())"""
    replacement = """                    path = ORDER_UPLOAD
                    if isinstance(body, dict):
                        status, result = staged_order(body, self.client())
                    else:
                        order = validate_order_upload(body)
                        status, result = upload_order(order, self.client())"""
    raw = replace(raw, original, replacement)
    compile(raw, '<shared gateway>', 'exec')
    return raw

