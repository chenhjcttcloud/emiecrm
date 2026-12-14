# 旧订单统一 N 编号

用户已确认：旧订单采用 `NyyMMdd流水`，日期沿用原创建日期，以北京时间归日；同日按原创建时间、旧业务号、内部 ID 确定顺序。流水至少四位，超过 9999 自动扩位，避让全部已有 N 号和已消费、未消费预留号。缺少有效创建日期、重复业务号、异常 N 号或历史基线不一致时整批拒绝执行，不推算日期或忽略异常。

迁移只更改 `state.orders[*].orderNumber` 并维护 `previousOrderNumbers`。原内部 ID、创建及更新时间、商品、客户、金额、已收、状态和余额保持原值。当前订单与已消费预留号绑定；历史政策仅同步 `baseline` 的编号字段，`originalBaseline`、`baselinePaid` 和原始归档保留。现有飞书表单、实例与快照、收款流水及分配、ERP 内外单号、请求和去重记录继续沿用原值。已标记海外退税或已有海外同步的旧号订单需先单独处理，通用迁移拒绝直接改号。

`previousOrderNumbers` 为系统只读字段，普通保存不能添加、修改或移除。订单详情展示原号；订单列表、商品明细和收款查询同时接受新旧号。收款读取时投影为当前业务号，存在不同的原流水编号时以 `recordedOrderNumber` 供追溯，不写回流水本体。

## 预览和执行

使用已验证的应用 JAR、显式目标数据库，以及维护环境中已有的数据库连接配置。命令不会启动 HTTP、应用初始化器、飞书连接或聚水潭任务，也不会自动创建或迁移 schema。迁移前先验证 MySQL 全库备份，保留当前应用镜像及编排。

```sh
java -Xmx1024m -Dloader.main=com.emie.crm.tools.OrderNumberUnification \
  -cp /app/crm.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  preview /private-maintenance/order-numbers.json EXPECTED_DATABASE
```

预览文件包含完整旧新编号映射、当前业务版本、业务状态、预留号及历史政策摘要。文件以 `0600` 写入，控制台只打印摘要和该文件的 SHA-256。检查映射范围、原创建日期、已有 N 号保留数量以及是否有异常后，附上完整预览文件的哈希：

```sh
java -Xmx1024m -Dloader.main=com.emie.crm.tools.OrderNumberUnification \
  -cp /app/crm.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  commit /private-maintenance/order-numbers.json EXPECTED_DATABASE PREVIEW_FILE_SHA256
```

执行在同一事务持有业务状态锁，重新计算计划并拒绝陈旧版本、预留号变动或任何内容不一致。原始金额及其他业务内容需逐字段相等后才可提交；占号、历史基线、业务状态和一条完整迁移审计一起成功或回滚。业务版本只增加一次。相同预览重试时同时核对审计、当前编号、旧号、占号归属和政策基线，不重复占号或写审计；迁移后的空预览也不会新增变更。

迁移前的业务 JSON 备份不能用于回退新业务号或历史核对清单。完整 MySQL 备份用于应急恢复时，必须先处理备份之后的真实新增业务；不能用旧快照覆盖新增订单或资金记录。

## 隔离验证

`tests/order-number-unification-fixture.py` 使用固定的内部测试网络、`emiecrm-renumber-fixture` 容器及 `emiecrm_renumber_test` 数据库，只使用合成资料和固定测试密码，不读取项目 `.env` 或生产凭据。运行前为该测试建立独立 MySQL 容器并构建 `emiecrm:order-numbers-test-20261211` 测试镜像。

脚本通过真正的 CLI 和 MySQL 验证日期转换、预留号冲突、现有 N 号及外部快照保持、原始政策和资金数据一致、JSON 预览文件哈希、陈旧版本拒绝、同计划重试及空计划重跑，并使用 MySQL 故障触发器验证占号、政策、状态和审计全部回滚。

```sh
python3 tests/order-number-unification-fixture.py
```

测试容器和内部网络属于专用可销毁测试资源；清理只针对该容器和测试网络，保留业务 MySQL 和卷。
