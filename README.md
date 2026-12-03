# 亿觅 CRM

Java 21 / Spring Boot 3.5.16 + React + MySQL 8.4。本地使用 OrbStack Docker，服务器使用 Docker Compose。订单、待回款、预收款、客户、产品、系统管理均由 Java API 提供业务能力，仅支持飞书 SSO 登录。

生产访问地址由部署环境配置；不要将服务器凭据或业务数据提交仓库。

## 运行

复制 `.env.example` 为 `.env`，设置 MYSQL_PASSWORD、MYSQL_ROOT_PASSWORD、CRM_LAN_IP 后执行：

```sh
docker compose up -d --build
docker compose ps
```

浏览器访问 localhost:8088 或所配置内网 IP:8088。MySQL 仅在容器网络开放，数据保存在 mysql-data 卷。不要执行 `down -v`，这会删除数据库卷。

前端开发：`npm ci && npm run dev`，Vite 将 API 转发至本机 5174，需自行启动 Java 后端并配置数据库。完整前后端推荐通过 Docker 启动。

## 项目结构

- `backend/`：标准 Maven Java 后端，含 controller/service/repository/security/resources/test。
- `src/`：React 页面和样式。
- `tests/`、`compose.java-test.yaml`：独立数据库接口回归。
- `deploy/`：服务器编排、备份脚本和运维说明。
- `docs/`：部署与迁移记录。

生产 JRE 镜像不包含 Node 后端；Node 只用于构建前端和运行测试。原 Node 源码与镜像已保留在迁移备份中用于回滚。

详细说明见 backend/README.md、deploy/README.md、docs/JAVA-MIGRATION-2026-10-14.md。

经营看板为独立功能模块，提供销售统计、每日趋势、明细；「业绩目标」统一入口包含「公司汇总 / 人员目标」视图，支持人员月目标和部门参与范围设置。管理员可在角色权限中分别授予「查看经营看板」「管理业绩目标」。统计口径和接口说明见 [经营看板模块](docs/DASHBOARD.md)。

业务管理下提供独立的「订单管理」与「收款管理」入口。订单管理内通过「订单列表 / 产品明细」切换，集中查看订单及跨订单商品汇总；收款页面统一登记、审批、流水查询、统计和导出。入口和统计口径见 [订单管理与业务明细](docs/SALES.md)。

飞书 SSO 使用独立应用与官方 Java SDK。认证配置、回调地址和首次管理员绑定流程见 docs/FEISHU-SSO.md。本地默认要求飞书登录；未配置时提示联系管理员。

## 聚水潭对接

- [客户批量导入与编号关联](docs/CUSTOMER-IMPORT.md)
- [旧系统客户及期初预收款迁移](docs/LEGACY-CUSTOMER-MIGRATION.md)
- [使用及部署说明](docs/JUSHUITAN.md)
- [正式环境接口开通与验收清单](docs/JUSHUITAN-PRODUCTION-API-CHECKLIST.md)（6项必需、2项辅助，正式权限尚待核对）

## 海外退税订单转交海外审批

新建普通销售订单可勾选「海外退税订单」。保存草稿不转交；正式提交后，将订单、客户快照、商品SKU及附件交给海外CRM，自动发起海外飞书审批，不发起国内审批或ERP推单。未勾选订单继续使用原国内流程。已提交源单只读，列表和详情显示同步及海外审批状态；失败可重试原单，不会重复创建海外订单。

在国内私密 `.env` 设置 `CRM_OVERSEAS_TAX_URL`（海外HTTPS站点地址，本机容器可用 `http://host.docker.internal:18088`）与至少32字符的随机 `CRM_TAX_SYNC_KEY`；海外设置相同的 `OVERSEAS_TAX_SYNC_KEY`。海外须配置自己的飞书应用及销售审批模板，并先同步对应环境的聚水潭商品目录。商品按环境和SKU唯一匹配，客户使用独立来源映射，不覆盖同名海外客户或复制国内余额。

海外默认按国内提交人的稳定飞书User ID匹配本应用内已绑定、启用且具备业务权限的账号；也可在海外明确设置 `OVERSEAS_TAX_SYNC_SUBMITTER` 为固定的海外登录用户名。不能复用国内Open ID、审批实例或用户登录令牌。缺少账号、商品或飞书配置时保留待同步记录，修复配置后重试。

升级后分别重建两套CRM。本地服务端口默认国内8088、海外18088；生产发布另行安排。完整MySQL备份包含同步待办和来源映射；业务JSON恢复不能抹掉已转交源单或已有海外来源关系，也不能代替跨实例迁移。
