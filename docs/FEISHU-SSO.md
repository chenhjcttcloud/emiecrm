# CRM 飞书 SSO

参考 emieproduct 的官方 Java SDK 登录流程，使用独立飞书应用，不复用产品系统的 App ID、Secret 或用户绑定。

## 本地配置

在未纳入版本管理的 `.env` 中配置：

```dotenv
CRM_REQUIRE_LOGIN=1
CRM_FEISHU_ENABLED=1
CRM_FEISHU_APP_ID=填写CRM应用的AppID
CRM_FEISHU_APP_SECRET=填写CRM应用的AppSecret
CRM_FEISHU_REDIRECT_URI=http://127.0.0.1:8088/api/auth/feishu/callback
```

在飞书开放平台创建企业自建应用，启用网页应用，配置可用人员范围和登录所需用户信息权限，并发布版本。安全设置中的重定向 URL 必须与 `CRM_FEISHU_REDIRECT_URI` 完全一致，包括协议、端口及路径。本地测试地址和正式域名回调可分别加入允许列表。

正式环境若使用 9002 入口，回调为 `https://crm.emie.cn:9002/api/auth/feishu/callback`；若改用标准 443 则为 `https://crm.emie.cn/api/auth/feishu/callback`。必须以实际可访问的 HTTPS 入口为准，不能混用。

配置后执行 `docker compose up -d --build crm`。系统仅提供飞书登录，账号密码登录和公开初始化接口默认关闭。已有管理员应先由运维核对并绑定飞书身份，再切换正式环境。首次飞书登录创建“待授权”账号；管理员在系统设置 → 用户管理中给该账号分配销售、财务或其他角色。不得通过姓名或邮箱自动关联管理员。账号与飞书身份按 App ID + Open ID 唯一绑定，飞书 User ID 仅作辅助身份字段。停用账号立即阻止后续请求。

登录会话固定保留30天，数据库 `auth_sessions` 仅保存随机凭据的SHA-256、账号、凭据版本和期限，不保存原始令牌。首次登录后设置 HttpOnly 持久 Cookie；关闭标签页或浏览器后重新打开，会通过专用恢复端点重新取得标签页令牌。数据库中的会话在服务重启后仍可恢复。主动退出、管理员撤销登录（包括重置密码）、账号停用或到期后失效；角色和权限仍实时读取。账号变更与会话撤销在同一事务中提交或回滚。

生产 HTTPS Cookie 使用 `__Host-EMIECRM_LOGIN`、Secure、SameSite=Lax、Path=/，不设置Domain；开发HTTP使用 `EMIECRM_LOGIN`。安全属性同时参考配置的飞书回调HTTPS源，避免反向代理的HTTP内部连接导致遗漏Secure。Cookie只用于恢复和退出，业务接口仍只接受 `Authorization: Bearer`，令牌仍只保存在标签页 `sessionStorage`，不放入 `localStorage`。`POST /api/auth/session/restore` 使用 JSON 和 `X-CRM-Session: 1`，校验同源意图；跨站恢复被拒绝，响应不缓存。跨标签页只广播不含凭据的退出通知。无效SSO票据不会在当前打开流程里退回旧账号，退出后迟到的恢复响应不能重新写入令牌。退出请求失败时提示重试，原标签页凭据仅在内存中保留供撤销重试；服务器确认标签页与Cookie会话均撤销后才清除持久Cookie，不把未完成的撤销报告为成功。

OAuth state仍为5分钟单次有效；回调不在URL传递访问令牌，通过绑定同一浏览器会话的一次性票据（60秒）兑换，原10分钟临时浏览器会话只承担这段SSO流程。首次升级前的纯内存登录记录无法补迁，升级后需重新登录一次，之后使用30天恢复机制。业务JSON备份不导出登录凭据；完整数据库灾备恢复后应重新撤销会话，避免复活备份中的旧授权。Secret只在后端环境中使用，SDK请求调试日志关闭。

## 本地开发的人员视角

在私有 `.env` 中用 `CRM_VIEW_AS_OPEN_ID` 指定当前 CRM 飞书应用下一个开发账号的 Open ID。默认留空关闭，仅在启用飞书且关闭密码登录时生效。应用每次按 `CRM_FEISHU_APP_ID`、Open ID 和已登录账号的绑定校验。管理员角色、显示姓名和邮箱都不授予切换权限。变更后执行 `docker compose up -d --build crm`。

在右上角点「切换视角」，可以按姓名、部门或角色搜索其他已启用且已授权的人员。切换会重新加载工作区，请先保存未提交内容。预览时顶栏显示「只读」和人员姓名，点「返回本人」即可退出。当前标签页刷新保留视角，退出、登录失效或重新登录时清除。切换不创建目标人员的会话，也不更改登录 Cookie。

仅授权开发账号可以通过 `GET /api/auth/view-users` 获取候选人员。预览请求用本人 Bearer 和 `X-CRM-View-As` 请求头传递目标账号（按 `encodeURIComponent` 编码）。`/api/me` 和业务接口按目标账号实时读取角色、部门、店铺和退税权限。保留目标实际可见的操作入口，前后端拦截业务写入，仅放行读取及库存、结算、导入预览等查询。停用或撤销授权后禁止继续预览。

## 上线

当前服务器已迁移至 1Panel MySQL，生产根目录编排文件与本地 deploy 旧模板不同。部署时只更新应用镜像和新增认证环境变量，保留服务器现有数据库连接、1panel-network 及备份任务，不能用旧模板整体覆盖。生产发布另行授权。

切换前确认至少有一个启用且已绑定飞书身份的管理员。不得按姓名或邮箱自动授予管理员权限。启用飞书登录会同时强制所有业务接口鉴权，不能通过 `CRM_REQUIRE_LOGIN=0` 绕过。

## 验证

Docker 镜像构建运行 Java 单元测试，覆盖 state、浏览器绑定票据、重复兑换、停用账号与首次授权。HTTP 回归使用独立 `_test` 数据库；不能向业务库注入测试身份。真实飞书跳转和回调必须在配置独立应用凭据及允许列表后，由有应用使用权限的用户完成。

## SDK 长连接

飞书后台“事件与回调 → 使用长连接接收回调”的连接校验需要运行中的 SDK WebSocket 客户端，和 SSO 登录回调是两个独立通道。将 `CRM_FEISHU_LONG_CONNECTION=1` 写入 `.env` 后重建应用。连接由后台任务建立，断线自动重连，不阻塞 CRM HTTP 启动。通过 `/api/auth/feishu/config` 的 `longConnection` 字段可查看 `connected` / `reconnecting` / `retrying` 等状态。连接成功后可在飞书后台点击“重新验证”。

目前未订阅卡片交互、消息接收等业务处理器；建立长连接不会自动增加飞书权限。订单审批通过审批 API 发起及定时查询结果，不依赖长连接，配置见 [飞书审批](FEISHU-APPROVAL.md)。SSO 重定向仍在飞书“安全设置”单独配置，不能以长连接代替。独立回归测试环境默认关闭长连接，避免与真实应用竞争事件。

## 仅飞书登录

登录页不再提供账号密码或公开初始化入口。`/api/login`、`/api/setup` 默认返回403。正式编排固定 `CRM_PASSWORD_LOGIN_ENABLED=0`；独立回归测试环境可设为1以运行原账户与权限合约测试，此测试开关不影响网页仅展示飞书入口。已有用户与密码摘要保留，禁用密码登录不会删除账号或业务数据。切换前需要核对飞书管理员身份绑定。

## 首次登录与超时排查

- 登录按钮使用配置回调 URL 的 origin 发起 `/api/auth/feishu/start`。从 `localhost`、IP 或其他入口打开页面时，先在回调域名建立浏览器会话，避免 state 对应的 Cookie 留在另一个域名。
- 前端对一次页面初始化只兑换一次票据，取得新令牌后才读取当前用户。普通打开页面发现旧令牌已过期时正常回到登录页；迟到的旧请求 401 不会清除新令牌。无效 SSO 票据不会回退到旧账号。
- 错误或过时的 state / ticket 只拒绝该请求，不销毁当前仍有效的凭据；正确 state 和 ticket 仍为单次使用，原有效期和浏览器绑定校验保持不变。
- 服务日志使用 `Feishu login rejected/failed at` 和 `Feishu ticket exchange rejected` 标记阶段：`browser-session` / `browser-session-missing`（没有原浏览器会话）、`state-expired`（超过五分钟）、`state-mismatch`、`exchange-code`（飞书授权或用户信息接口）、`resolve-user`（本地用户绑定）、`ticket-expired-or-consumed`、`ticket-mismatch`。日志不包含授权码、state 值、票据或访问令牌。排查时按失败时间查询这些标记，不应仅凭“第二次成功”推断具体原因。

打开「切换人员视角」会获取最新名单。弹窗在前台时每 10 秒更新一次，回到页面时也会刷新。支持 BroadcastChannel 的同源标签页保存用户、角色或部门后会通知打开的弹窗重新查询，通知中不含人员资料。也可点击「刷新名单」，刷新时保留搜索内容。可切换人数不包含本人、当前预览账号、停用或待授权账号。
