import {test} from 'node:test';
import assert from 'node:assert/strict';
import {addOrderProducts} from '../src/orderItems.js';

const products = [
  {id: 'headphones', price: 99},
  {id: 'camera', price: '128.50'},
  {id: 'lamp', price: 0},
];

test('新建订单按勾选顺序生成明细，每行使用对应商品的价格', () => {
  const blank = {product: '', qty: '', price: ''};
  const items = addOrderProducts([blank], products, ['camera', 'lamp', 'headphones']);
  assert.deepEqual(items, [
    {product: 'camera', qty: '', price: '128.50'},
    {product: 'lamp', qty: '', price: 0},
    {product: 'headphones', qty: '', price: 99},
  ]);
});

test('分批添加时保留已有行，按本次勾选顺序追加，跳过重复和不可用商品', () => {
  const existing = [
    {product: 'camera', qty: '2', price: '100', approvalDiscount: '5'},
    {product: 'camera', qty: '1', price: '80'},
  ];
  const items = addOrderProducts(existing, products, ['lamp', 'camera', 'missing', 'headphones', 'lamp']);
  assert.deepEqual(items, [
    ...existing,
    {product: 'lamp', qty: '', price: 0},
    {product: 'headphones', qty: '', price: 99},
  ]);
});
