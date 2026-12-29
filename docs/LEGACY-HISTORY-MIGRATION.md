# 旧 CRM 历史归档与续办

历史来源保存在独立归档表；已确认截至 2026-12-09 的历史资金包含在既有期初内，不重复生成原生收款或改变期初余额。后续真实审批、收款和发货仍按现有业务入口及逐单核实条件处理。

## 旧 CRM 预收款的只读展示

「收款管理 → 预收款」同时展示现有预收款单和「旧CRM预收款核对」中的已批准归档。归档可按旧单号、签单人和客户查询，支持查看详情和导出。归档仅计入列表笔数，不加入本页金额汇总、收款流水、客户余额或经营统计。缺失的预收款金额显示「金额待核」，旧回款状态不能用来推算已收金额。

`GET /api/legacy/history/prepayments` 需要业务读取权限。仅返回已授权归档的展示字段。旧审批单在业务订单中已有原单号、曾用号或原应用记录 ID 时不再展示归档副本。业务保存、收款和审批均不接收归档单。原始档案仍限全公司订单权限查看。

管理员通过「系统管理 → 部门管理 → 核对订单归属」搜索“历史预收款”，可分配、改派或移除店铺。启用订单权限后，未分配记录仅全公司范围可见。分配直接沿用订单权限表和审计记录，按环境隔离。读取时不会按签单人姓名、客户或店铺名称自动授权。

### 首次分配

应用启动不会写入归属。首次批量分配使用单独保管的核对清单，包含聚水潭环境 `environment`、订单权限版本 `revision` 和完整的 `rows` 数组。每行仅含 `id`（`legacy-prepayment-` 加归档表主键）、旧单号 `orderNumber`、店铺编号字符串 `shopId`。未核实归属的行填空字符串，保留在待分配列表。清单及依据保存在私有迁移目录，权限 0600。

```sh
java -Dloader.main=com.emie.crm.tools.LegacyPrepaymentAssignments \
  -cp /app/crm.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  preview INPUT.json EXPECTED_DATABASE EXPECTED_ENVIRONMENT EXPECTED_SCOPE_REVISION
```

批量分配与发布一同安排。核对预览的总数、待分配数、已有数和本次新增数。获授权后将 `preview` 替换为 `commit` 并在末尾追加预览返回的 `inputSha256`。工具在同一事务内校验清单、权限版本及已有归属，仅写入手动归属、权限版本和审计。重放、漏行、重复单据或已有归属冲突都会中止。后续调整使用部门管理页面。

## 旧 CRM 已批准订单的新增回款

旧 CRM 已批准且标记为「待回款」的未完成订单，若唯一待核事项是历史商品未匹配聚水潭 SKU（`productUnverified`），可按原商品明细登记新增回款。服务端核对原审批、当前订单和归档合同，检查客户关联、明细合计、已收基线和剩余应收。疑似重复、客户待核、金额异常或来源变更的订单仍须先核对。

启用飞书收款审批时，审批通过后才按本次分配金额入账。分次回款不重复计入历史已收金额。收款不会修改商品映射、补发销售审批或触发发货，销售审批、聚水潭推单和备份恢复仍按原条件校验。

## 两种备份

- 页面「业务备份」导出当前业务状态、原生收款和历史归档校验清单 `legacyHistory`。清单包含批次来源/输入哈希、四张归档表的精确行数，以及按稳定主键排序生成的 SHA-256 聚合，不嵌入完整历史原始记录。
- **MySQL 全库备份**保存完整历史原始记录、历史收款、批次表元数据及核对状态。迁入前后都应保存并验证全库备份；业务 JSON 不能代替全库备份。

业务 JSON 恢复只适用于仍保有同一历史归档的数据库：服务端在持有业务状态锁后重算清单，任何归档缺失、批次差异、内容变化或核对状态变化都会拒绝恢复。通用恢复不会插入、覆盖或删除归档表；新实例或归档丢失时必须使用经验证的 MySQL 全库备份恢复。

保留现有 API 与代理的 30 MiB 请求限制。清单式业务备份避免把超过 100 MiB 的历史原始资料下载后再次通过普通恢复入口上传，也不为迁移扩大所有业务接口的请求上限。

## 运维命令

先由应用启动或明确的数据库准备步骤建立幂等 schema。`preview` 不创建表、不写入数据、不启动 HTTP、飞书连接或 ERP 后台任务。

```sh
java -Xmx2048m -Dloader.main=com.emie.crm.tools.LegacyHistoryMigration \
  -cp /app/crm.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  preview INPUT.json EXPECTED_DATABASE SOURCE_SHA256 EXPECTED_REVISION
```

核对来源哈希、目标库、版本、记录数和待核实项目后，提交须附预览输出中的整个输入包 SHA-256：

```sh
java -Xmx2048m -Dloader.main=com.emie.crm.tools.LegacyHistoryMigration \
  -cp /app/crm.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  commit INPUT.json EXPECTED_DATABASE SOURCE_SHA256 EXPECTED_REVISION INPUT_SHA256
```

配置由运行环境提供，不把密码写入命令或文档。输入、预览及提交报告包含私密资料，保留 `0600` 权限，不提交版本库。
