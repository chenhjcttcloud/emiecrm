# 订单编辑接口

主订单表单（含预收款）使用独立编辑上下文，只发送当前订单。客户、收款、修订、结算补录等原有完整状态接口继续使用原合同。

所有接口使用 Bearer 登录及现有业务权限，返回 `Cache-Control: private, no-store`。

| 接口 | 用途 |
| --- | --- |
| `GET /api/orders/editor-context` | 新建表单所需资料 |
| `GET /api/orders/editor-context?orderId=…` | 当前目标及其审批、发货、退税状态 |
| `POST /api/orders/{id}/editor-draft` | 保存草稿或允许修改的内容 |
| `POST /api/orders/{id}/editor-submit` | 保存并按原规则提交飞书审批 |
| `GET /api/orders/{id}/editor-requests/{requestId}` | 查询原请求是否已经提交成功 |

上下文包括 `editorContext:true`、`displayOnly:true`、`revision`、`order`（新建时为 null）、`orderEtag`、精简的 `customers/products`、`owners` 和 `referenceEtags.customers/products`。它不包含历史订单数组，也不能用于完整状态保存。

以下示例保存一笔销售订单草稿。

```json
{
  "requestId": "83f01bf1-b9f3-4118-9e37-2ed457726f57",
  "order": {
    "id": "N2612140001", "type": "销售订单", "status": "草稿",
    "customerId": "c1", "owner": "张三", "total": 12,
    "items": [{"product": "p1", "qty": 1, "price": 12}]
  },
  "baseOrderEtag": null,
  "references": {
    "customer": {"id": "c1", "etag": "上下文中的客户token"},
    "products": [{"id": "p1", "etag": "上下文中的商品token"}]
  }
}
```

示例中的订单号、客户、商品和版本标识需换成实际值。新建须先通过原订单号预留接口取得编号。每次独立操作生成新的 `requestId`，长度为 16 至 128 位，仅允许英文字母、数字、下划线和短横线。已有订单携带打开时的 `baseOrderEtag`，每个选中的商品需携带其 token。正式提交还需按原业务规则传入 `approval` 中的收货资料、仓库等信息。

已存在的历史订单仅补充备注和附件时，发送严格的 `order:{id,note,attachments}`，引用为 `references:{customer:null,products:[]}`。该窄命令仍校验目标 etag，并执行原历史、审批、财务和 ERP 保护；它不能用于修改金额、客户、商品或状态。

成功返回 `compact:true,requestId,order,revision,orderEtag` 以及可选的 `approval`，不返回整份 `state`。完整状态缓存只能标记过期，不能把精简结果或其 revision 写成完整缓存。

并发与重试：

- 无关订单或库存、同步时间等变化不会使当前命令冲突。目标订单、所选业务资料或有效锁状态变化会返回 409；不写业务数据、审批队列、请求账本或消耗新号。
- 请求账本按账号和请求编号唯一，绑定操作、订单及语义内容。同一请求重放不重复应用；改变内容或操作却复用编号会返回 409。重放展示当前获授权的目标状态。
- 状态、审计、审批与 ERP 意图、请求结果在同一事务提交，之后才派发外部任务。原审批配置未完成时仍不能绕过审批。
- 网络中断或结果不确定时保留原 body、requestId、订单号。查询 `found:false` 可能表示原请求尚未完成，不能据此分配新编号。仅沿用原请求重试。
- 真正的冲突保留草稿，显式读取最新资料并核对；双方修改同一组内容时由用户选择。商品行、附件等数组整体核对，保留顺序及重复行。

未知结果和冲突草稿仅保留在当前打开的编辑器内；此版本不增加跨刷新存储。

验证包括 `tests/order-editor-model.test.mjs`、`tests/business-data-store.test.mjs`、浏览器订单流程，以及独立 MySQL 的 `OrderEditorDatabaseTest`。后者需显式 `CRM_ORDER_EDITOR_DB_TEST=1`，只连接代码指定的可丢弃测试库；HTTP 合同 `tests/order-editor-api.test.mjs` 同样限制在专用测试库和 `testMode` 服务，禁止指向生产。
