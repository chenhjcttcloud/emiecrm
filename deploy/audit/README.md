# 国内 CRM 实例运维

目标服务器 `47.119.179.230`，项目目录 `/opt/emiecrm-audit`，正式访问入口 `http://47.119.179.230/crm/`。该实例显示普通 CRM 名称，使用独立管理员账号密码登录。IP 的 80 端口已有 healthbutler 站点；只向其现有 Nginx `server` 块增加本目录的 location 片段，保留原站点配置与入口。现有部署目录、Compose 项目、数据库、容器、网络、卷及构建开关中的内部名称继续沿用，入口和显示名称变更不迁移或重建数据库。

应用只发布到服务器 `127.0.0.1:18088`，Nginx 去除 `/crm/` 前缀后转发。MySQL 使用独立容器、数据库 `emiecrm_audit`、账号 `emiecrm_audit_app`、卷 `emiecrm-audit-mysql-data`，不发布数据库端口，并且只加入设置了 `internal: true` 的 `emiecrm-audit-network`。应用同时加入该数据库内部网络和额外的 `emiecrm-audit-web` 桥接网络，使 Docker 可以发布环回端口；仅连接内部网络时实际未生成端口映射。应用的桥接网络可提供外网路由，不能将整个环境视为没有外网。飞书、聚水潭和海外同步均未配置，不复制任何现有环境的业务数据、账号或密钥。MySQL 镜像复用 `mysql:8.4.10`，不连接已有 MySQL 实例。

## 构建独立镜像

在项目根目录构建。该实例镜像使用 `/crm/` 静态资源前缀和账号密码登录入口；下面仅在临时 Dockerfile 中替换前端构建语句，不修改通用 Dockerfile。`VITE_AUDIT_PASSWORD_LOGIN` 是沿用的内部构建开关：

```sh
audit_build_dir=$(mktemp -d /tmp/emiecrm-audit-build.XXXXXX)
python3 - "$audit_build_dir/Dockerfile" <<'PY'
from pathlib import Path
import sys

source = Path('Dockerfile').read_text()
old = 'RUN npm run build\n'
new = 'RUN VITE_AUDIT_PASSWORD_LOGIN=1 npm run build -- --base=/crm/\n'
if source.count(old) != 1:
    raise SystemExit('Dockerfile build step changed; inspect before building')
Path(sys.argv[1]).write_text(source.replace(old, new))
PY
docker buildx build --platform linux/amd64 --file "$audit_build_dir/Dockerfile" --tag emiecrm:standard-20261203 --load .
```

镜像构建包括前端打包、Maven 测试和 Java 21 可执行 JAR。部署时使用同一明确版本标签。服务器资源有限，应在构建机完成后通过 `docker save` / `docker load` 传入，而非占用服务器构建内存。不要上传构建机 `.env`、备份或数据库目录。

已有实例更新入口和显示名称时，保留现有 `.env` 的两项数据库密码，仅把 `CRM_AUDIT_IMAGE` 更新为已导入的 `emiecrm:standard-20261203`，然后在 `/opt/emiecrm-audit` 执行 `docker compose config --quiet`、`docker compose up -d --no-build --no-deps crm`。更新本目录的 Nginx 片段并按下文校验重载；不重新初始化管理员，不改 Compose 项目、数据库或数据卷。

## 创建独立配置并启动

将 `deploy/compose.audit.yaml` 复制为服务器 `/opt/emiecrm-audit/compose.yaml`。在该目录独立新建 `.env`，其中只包含本次镜像标签和两项新随机密码，不使用任何其他项目的 `.env`，Compose 服务也不通过 `env_file` 导入其他配置。已完成部署的目录保留现有独立 `.env`，不要重复生成：

```sh
cd /opt/emiecrm-audit
python3 - <<'PY'
from pathlib import Path
import os
import secrets

path = Path('.env')
fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
with os.fdopen(fd, 'w') as output:
    output.write('CRM_AUDIT_IMAGE=emiecrm:standard-20261203\n')
    output.write('CRM_DB_PASSWORD=' + secrets.token_hex(32) + '\n')
    output.write('CRM_MYSQL_ROOT_PASSWORD=' + secrets.token_hex(32) + '\n')
PY
docker compose config --quiet
docker compose up -d --no-build
docker compose ps
curl --fail --silent --show-error http://127.0.0.1:18088/api/status
```

配置生成使用排他创建，已有文件时会停止，防止重写已初始化数据库的密码。首次启动前确认该项目的同名容器、网络、卷不存在；若已存在，先确认归属和数据，不能把已有卷视为空卷。所有后续 Compose 操作继续使用同一目录、配置文件、环境文件与镜像标签。

应用内存上限 384 MiB，JVM 堆 160 MiB、元空间 128 MiB、代码缓存 48 MiB；MySQL 上限 288 MiB、缓冲池 64 MiB，关闭 Performance Schema、MySQL X 和二进制日志。这是低并发实例配置；启动后检查容器健康、重启次数、OOM 状态和主机剩余内存。

## 先初始化管理员，再开放访问

先保持 Nginx 未接入此路径。通过服务器环回地址调用 `POST /api/setup`，请求 JSON 为 `{ "name": "独立管理员名", "password": "独立密码" }`；不要复用 SSH、数据库或现有 CRM 凭据。下面从终端隐藏输入密码，不在命令行参数和输出中显示值：

```sh
python3 - <<'PY'
import getpass
import json
import urllib.request

with open('/dev/tty', 'r') as terminal:
    print('CRM 管理员账号: ', end='', flush=True)
    name = terminal.readline().strip()
password = getpass.getpass('独立管理员密码（至少8位）: ')
if not name or len(password) < 8:
    raise SystemExit('账号不能为空，密码至少8位')
body = json.dumps({'name': name, 'password': password}).encode()
request = urllib.request.Request(
    'http://127.0.0.1:18088/api/setup', data=body,
    headers={'Content-Type': 'application/json'}, method='POST')
with urllib.request.urlopen(request, timeout=30) as response:
    result = json.load(response)
if result.get('ok') is not True:
    raise SystemExit('管理员初始化结果异常')
print('独立管理员初始化成功')
PY
```

确认 `/api/status` 返回 `loginRequired: true`、`setup: true`、`database: mysql`、`backend: java`、`testMode: false`，再接入 Nginx。服务器实际使用 host 网络的 OpenResty 容器 `1Panel-openresty-tKrV`，宿主机 `/opt/1panel/www/sites` 映射到容器内 `/www/sites`。将片段放到宿主机 `/opt/1panel/www/sites/emiecrm-audit/nginx-location.conf`，备份现有 `/opt/1panel/www/conf.d/healthbutler.conf`，在其对应 IP 的 `server` 块内增加容器可见路径：

```nginx
include /www/sites/emiecrm-audit/nginx-location.conf;
```

在运行容器内校验，成功后再重载：

```sh
docker exec 1Panel-openresty-tKrV nginx -t
docker exec 1Panel-openresty-tKrV nginx -s reload
```

校验失败时停止重载并恢复本次 Nginx 配置变更。不要覆盖整个 `server` 块或修改原站点根目录。片段精确拒绝公网 `/crm/api/setup` 和 `/crm-audit/api/setup`。旧入口 `/crm-audit`、`/crm-audit/` 返回 302 到 `/crm/`，旧前缀下的 API 和静态资源暂时保留代理，兼容尚未关闭的旧页面；新页面及其 Cookie 路径使用 `/crm/`。

## 验证

- 检查 `http://47.119.179.230/` 原站点仍正常。
- 检查 `/crm/` 首页及其引用的 `/crm/assets/` JS/CSS 返回 200，资源 MIME 正确；缺失静态资源返回 404。
- 公网 `/crm/api/setup` 与旧 `/crm-audit/api/setup` 返回 404；未登录访问 `/crm/api/state`、收款和系统管理接口返回 401。
- 旧 `/crm-audit`、`/crm-audit/` 返回 302 到 `/crm/`；旧页面的 API 仍可按原前缀代理。
- 使用独立管理员从 CRM 网页登录，确认系统显示普通 CRM 名称，以及角色、权限、刷新后的会话恢复与退出；旧令牌退出后不再可用。
- 登录后客户、产品、订单、收款均为零；数据库中的管理员、四个内置角色、四种收款方式和会话是预期初始化数据。首次具备写权限的网页读取会创建空业务快照，不生成示例客户或订单。
- 飞书、聚水潭、海外集成未配置；聚水潭商品、仓库查询返回 503 并提示未配置属于预期结果，不会因此生成业务数据。
- 检查该实例两个容器健康且没有 OOM，原有站点与数据库容器状态正常；数据库无宿主机端口，应用仅监听 `127.0.0.1:18088`。

该实例不导入其他 CRM 数据，不配置外部业务集成。备份、更新和恢复只针对本实例；保留 `emiecrm-audit-mysql-data` 及其他项目所有数据卷。不得执行 `down -v`、全局清理或用其他环境数据库覆盖此库。停用访问时仅移除此 Nginx include 并校验重载，需要停止应用时使用该项目的 `docker compose ... stop`，保留数据库卷。
