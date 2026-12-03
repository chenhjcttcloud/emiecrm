# 隔离的国内→海外 HTTP 端到端测试

从项目根目录执行 `sh tests/tax-transfer-e2e/run.sh`。需要 Docker；海外代码目录位于同级的 `emiecrm-overseas`。

此测试构建独立测试镜像，在专属内部网络运行两套真实 Spring Boot 应用、两个独立 MySQL `tmpfs` 测试库及本地飞书 HTTP 替身。不会读取业务 `.env`，不会连接现有业务数据库或共享聚水潭网关，也不会创建真实飞书审批。仅 `ui-proxy` 固定转发至临时国内测试站点，并随机绑定 `127.0.0.1` 端口供可选浏览器检查；两套 CRM 和数据库不发布宿主端口，并始终留在内部网络。测试完成自动移除本测试项目；`TAX_E2E_KEEP=1` 可以暂时保留它，完成检查后使用下方命令清理。

```sh
docker compose --env-file /dev/null -p emiecrm-tax-http-e2e -f tests/tax-transfer-e2e/compose.yaml down --remove-orphans
```

测试覆盖真实登录和接口鉴权、国内税单提交、持久队列后台 sender、跨应用 HTTP、海外事务接收、SKU/客户映射、海外审批调度、实际审批 HTTP 客户端的 token/模板/创建/查询、审批结果回传、重复请求与内容冲突、失败重试，以及未勾选订单仍走国内原审批。测试商品和订单均为明确标注的零金额测试数据，ERP 网关关闭，不登记收款或发货。权威商品目录和应用身份仅通过受数据库名称校验保护的临时 SQL 夹具初始化。

飞书平台为可控本地替身。测试通过可证明真实双应用/API/数据库/后台队列/HTTP 客户端链路，不能代替真实飞书租户模板、权限、发起人身份或业务审批验收。两套代码仅在 `CRM_TEST_MODE=1` 且数据库名以 `_test` 结尾时接受 `CRM_FEISHU_TEST_BASE_URL`，地址只允许 HTTP 的 localhost、127.0.0.1 或 feishu-fixture，入口必须为 `/open-apis`；默认官方地址和正常构造行为保持。

保留现有审批调度的 45 秒初始等待、60 秒间隔，以及国内审批摘要 60 秒回读，完整测试通常需数分钟。脱敏结果写入被 Git 忽略的 `artifacts/report.json`；其中没有登录令牌或应用密钥。

已另行授权的真实飞书平台检查可使用 [compose.live.yaml](compose.live.yaml) 覆盖配置；私密配置、最小启动及与本地替身测试的边界见 [LIVE.md](LIVE.md)。默认测试仍使用本地飞书替身。
