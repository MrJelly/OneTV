# OneTV 自托管诊断

每条记录提供厂商、机型、Android API、One 版本、构建号和安装包类型。随机 UUID 只标识单条事件，用来去重。数据库的机型统计按事件计数。

| 事件 | 排查入口 |
| --- | --- |
| 未捕获 Java / Kotlin 异常 | 异常类型、应用版本和调用栈。用该 APK 对应的 R8 mapping 还原方法名 |
| 桌面接管与还原 | 交接异常、到期仍未绑定、还原失败，以及无障碍总开关、名单、绑定和写入权限 |
| 配置的开机启动项拉起失败 | 只记录重试耗尽，区分 One 内置模块和第三方应用 |
| WebView 主页面加载与证书失败 | WebView 网络错误码或 SSL 主错误码 |
| 播放和浏览器进程故障 | 直播线路、网页视频和 DLNA 最终失败时记录组件错误码和失败阶段，网页进程恢复记录区分 WebView 和 Gecko |

采集端仅在构建时配置目标 HTTPS 地址及接收 token 后启用。崩溃记录在下一次启动或返回前台时尝试发送。联网失败保留最多 8 条记录，优先保存崩溃。相同故障指纹在同一进程内每 15 分钟最多记录一次。覆盖主应用进程的 Java / Kotlin 异常和能够回调主应用的浏览器内容进程故障。原生崩溃、ANR 及整个 Gecko 插件进程直接退出仍不在覆盖内。

上线时在 OneTV 的隐私说明里列明自动诊断内容和保留期。上传不包含稳定安装标识、MAC、IMEI、应用清单、网址、片源、异常消息或日志原文。SQLite 不保存原始请求 IP。限流用每分钟变化的 HMAC 桶，网站的访问日志由 1Panel / OpenResty 另行配置。

## 1Panel 部署

使用 Node.js 22.13 或更新版本，自带 SQLite，无需运行 `npm install`。部署目录为整个 `server/diagnostics`。

1. 复制 `.env.example` 为 `.env`，填写 `ADMIN_USER` 和至少 12 字符的 `ADMIN_PASSWORD`。分别生成至少 32 字符的 `INGEST_TOKEN` 和 `RATE_KEY`，可运行两次 `openssl rand -hex 32`。限制 `.env` 的读取权限。
2. 在 1Panel 用 `compose.yaml` 创建 Compose 编排。先创建 `data/` 并授予容器内 `node` 用户（UID/GID 1000）写权限，例如 `sudo install -d -m 700 -o 1000 -g 1000 data`。命令行等效操作为 `docker compose up -d`。
3. 创建 HTTPS 反向代理站点。OpenResty 使用主机网络时，目标填 `http://127.0.0.1:3019`。如果 OpenResty 使用独立容器网络，把两者加入同一私有网络，移除 Compose 的 `ports` 映射，用容器服务名和端口 3000 作为反代目标。 [1Panel 网站创建文档](https://1panel.pro/docs/v2/user_manual/websites/website_create/)
4. 若 1Panel 的 Node 环境已提供 22.13+，也可直接运行 `node --env-file=.env server.mjs`，默认监听本机端口 3000。老版 1Panel 的 Node 版本不足时使用 Compose。 [Node SQLite 文档](https://nodejs.org/download/release/v22.23.0/docs/api/sqlite.html)
5. 上报用 `POST /report`，旧路径 `/report.php` 也可用。GET 上报路径返回 405，POST 缺少 token 返回 401，成功和重复事件返回 204。后台路径 `/` 使用 HTTP Basic 认证。服务默认按连接来源限流，经过同一反代的流量可能共用每分钟 40 条的限额。仅当服务只能由受信反代访问，且反代用真实客户端地址覆盖 `X-Real-IP` 时，才设置 `TRUST_PROXY=1`。

看板显示最近 10 天，收到新事件时每天清理一次过期记录。反向代理的访问日志按站点配置独立维护。

## 启用 Android 构建

在构建环境配置 `ONE_DIAGNOSTICS_URL`（例如 `https://diagnostics.example.com/report`）与 `ONE_DIAGNOSTICS_TOKEN`，再执行 OneTV 原有打包流程。token 会进入 APK，可被提取，只用于接收接口的初筛，不具备管理权限。

发布工作流按源码版本归档三种变体的 `mapping.txt`，保留 90 天。使用 R8 Retrace 在本地还原堆栈，SQLite 和看板不需要持有 mapping。

生产前在实际 Android 4.4 设备验证目标域名证书链、TLS 1.2 能力和 HTTPS 上报。保留默认的证书、主机名验证。
