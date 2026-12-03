# 独立测试库与真实飞书平台的受控检查

这是已有授权下的真实平台检查配置。与默认本地飞书替身测试分开运行；本次仅创建一笔海外真实审批，查询后由原发起人撤回，不在国内创建真实审批。仅启动配置本身不会创建审批。执行前准备一份任务专用 `/tmp` 配置文件，权限设为 `600`，其中仅需以下三个变量。真实值不要写入仓库、命令行参数、报告或终端输出。

```dotenv
TAX_LIVE_OVERSEAS_FEISHU_APP_ID=
TAX_LIVE_OVERSEAS_FEISHU_APP_SECRET=
TAX_LIVE_OVERSEAS_SALES_APPROVAL_CODE=
```

在项目根目录使用两份 Compose 文件，显式指定项目名和私密配置文件。以下 `/tmp/tax-live-task.env` 是占位路径，替换为本次任务的实际路径。不要使用默认 `run.sh` 或默认 `runner.mjs` 做真实平台验收；它们属于本地替身的多场景测试。

```sh
docker compose --env-file /tmp/tax-live-task.env -p emiecrm-tax-live-e2e \
  -f tests/tax-transfer-e2e/compose.yaml -f tests/tax-transfer-e2e/compose.live.yaml \
  config --quiet

docker compose --env-file /tmp/tax-live-task.env -p emiecrm-tax-live-e2e \
  -f tests/tax-transfer-e2e/compose.yaml -f tests/tax-transfer-e2e/compose.live.yaml \
  up -d --wait domestic-crm overseas-crm
```

这仅创建两个真实 CRM 应用及两个专属临时 MySQL。数据库名称固定为 `emiecrm_domestic_tax_live_test`、`emiecrm_overseas_tax_live_test`，数据目录均为 `tmpfs`。两应用仍使用测试模式和测试账号密码登录；审批客户端的测试地址强制清空，因此海外审批请求发送到代码默认的官方飞书 API。国内飞书登录与审批关闭，App ID 固定为 `fixture-domestic-live-app`，密钥及销售审批模板均为空；国内测试账号仍能通过税单专用接口转交订单。OAuth 回调保持本测试站点的地址，不进行真实 OAuth 登录。飞书长连接关闭，预收款和收款模板清空；聚水潭网关地址及令牌清空、只读开启，不接入 ERP 或物流。应用不发布宿主端口。

网络使用独立项目的非 internal Docker 网络，以便访问官方飞书。两个应用的依赖已移除本地飞书替身；替身服务仅在显式 `fixture-only` profile 下可启动。真实平台的临时 runner 必须单独准备并显式执行：默认 runner 已改成直接报错，避免误运行本地替身的多场景脚本。真实 runner 也不应启动浏览器自动提交脚本。

仓库的 `live-runner.mjs` 实现此单笔检查，需要显式设置 `TAX_LIVE_TEST_ACK=one-zero-amount-approval`。仅把该脚本挂载到 `/work/live-runner.mjs`，把最小夹具挂载到 `/live/fixture-input.json`；不要挂载包含 SSH 密码、服务器配置或其他凭据的整个临时目录。`/work` 可使用 runner 镜像中现有的 Node/MySQL 依赖。

夹具保存在权限600的仓库外文件，包含稳定 `runId`、海外 `appId`、`approvalCode`，已核实的 `actor:{displayName,openId,feishuUserId}`，以及已有聚水潭目录的单件 `product` 快照。不要在夹具或报告中加入应用密钥。检查会复用同一日编号预留和来源请求；失败后须先核对原实例及清理结果，再决定是否继续，不能另外创建测试请求掩盖未知结果。脱敏结果保存在 `artifacts/live/live-report.json`，其中的 `cleanupStatus` 应为 `CANCELED` 或已核验的飞书终态。

runner 应先读取两应用 `/api/status`，确认 `testMode=true`，并对两个连接分别执行 `SELECT DATABASE()` 校验上述固定库名；仅在这两个库中写入夹具。账号使用测试密码登录，真实飞书用户映射和现有 SKU 使用已核实的最小快照。国内测试账号的身份映射使用固定的 `fixture-domestic-live-app`，其稳定用户 ID 与所选的真实海外账号一致，从而走实际的跨应用身份匹配。仅允许一笔勾选订单触发海外真实审批，必须为明确标记的零金额测试单、不含自动发货 `shipment`。请求保持原幂等标识；后续仅查询原实例或同步状态，不另建审批。确认海外 PENDING 后由原发起人使用同一海外应用身份撤回该实例；国内审批、ERP 和收款记录应始终为零。未勾选分流对照已由独立替身 API/UI 测试验证，本次不再创建其真实平台待办。保留脱敏的实例编号和结果，避免输出用户身份详情、应用密钥、同步密钥、租户令牌和完整审批表单。

检查结束仅清理这个专属项目，不传 `-v`；两个临时库随容器移除自然消失，现有本地或生产库和卷均不参与。

```sh
docker compose --env-file /tmp/tax-live-task.env -p emiecrm-tax-live-e2e \
  -f tests/tax-transfer-e2e/compose.yaml -f tests/tax-transfer-e2e/compose.live.yaml \
  down --remove-orphans
```
