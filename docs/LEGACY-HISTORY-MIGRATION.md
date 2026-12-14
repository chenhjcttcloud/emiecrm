# 旧 CRM 历史归档与续办

历史来源保存在独立归档表；已确认截至 2026-12-09 的历史资金包含在既有期初内，不重复生成原生收款或改变期初余额。后续真实审批、收款和发货仍按现有业务入口及逐单核实条件处理。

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
