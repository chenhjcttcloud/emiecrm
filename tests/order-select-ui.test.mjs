import {after, before, test} from 'node:test';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import React from 'react';
import {renderToStaticMarkup} from 'react-dom/server';
import {createServer} from 'vite';

let server, OrderSelect;
before(async () => {
  server = await createServer({
    configFile: false, root: fileURLToPath(new URL('../', import.meta.url)),
    appType: 'custom', server: {middlewareMode: true, watch: null, hmr: false}, logLevel: 'error',
  });
  OrderSelect = (await server.ssrLoadModule('/src/OrderSelect.jsx')).default;
});
after(async () => { await server?.close(); });

const customers = Array.from({length: 5000}, (_, i) => ({value: 'c' + i, label: '客户' + i}));
const history = {value: 'old', label: '原选店铺', detail: '当前不可用', badge: '历史'};

function render(props, popover = true) {
  const original = globalThis.HTMLElement;
  globalThis.HTMLElement = popover ? class { showPopover() {} } : class {};
  try {
    return renderToStaticMarkup(React.createElement(OrderSelect, {
      options: customers, value: '', required: true, name: 'choice', label: '客户', onChange() {}, ...props,
    }));
  } finally {
    if (original === undefined) delete globalThis.HTMLElement;
    else globalThis.HTMLElement = original;
  }
}

test('必填选择器收起时，空值及已移除的客户仅渲染空校验项', () => {
  for (const value of ['', 'missing']) {
    const html = render({value});
    assert.equal(html.match(/<option /g)?.length, 1);
    assert.match(html, /<select[^>]*required=""/);
    assert.match(html, /<select[^>]*name="choice"/);
    assert.match(html, /<option value="" selected=""/);
    assert.doesNotMatch(html, /客户0|role="listbox"/);
  }
});

test('必填选择器只校验当前值，保留目录末尾和历史选项的回显', () => {
  const html = render({value: 'c4999'});
  assert.equal(html.match(/<option /g)?.length, 1);
  assert.match(html, /<option value="c4999" selected="">客户4999<\/option>/);
  const saved = render({options: [{value: '', label: '请选择店铺'}, history], value: 'old', disabled: true});
  assert.match(saved, /原选店铺.*当前不可用.*历史/);
  assert.match(saved, /<select[^>]*disabled=""[^>]*><option value="old" selected=""/);
});

test('无 Popover 支持时原生选择器仍保留完整目录、空选项及历史说明', () => {
  const html = render({options: [{value: '', label: '请选择店铺'}, customers[0], history], value: 'old'}, false);
  assert.equal(html.match(/<option /g)?.length, 3);
  assert.match(html, /<option value="">请选择店铺<\/option>/);
  assert.match(html, /<option value="c0">客户0<\/option>/);
  assert.match(html, /<option value="old" selected="">原选店铺 · 当前不可用 · 历史<\/option>/);
});
