# 部署 Chirp V6

**请使用新站点和空目录。** V6 拒绝 V5 数据库，当前没有原地升级路径。保留原站点、镜像版本、配置和一致备份，勿删除旧数据卷。需要继续使用 Android、Windows 或其他 V5 客户端的用户应保留 V5 服务。V6 对应本分支的 iOS 和 macOS 客户端。

在 Linux x86_64 主机上使用 Docker Compose。准备指向本机的域名、HTTPS 入口和可达的公网 IPv4。开放 443/TCP 和 7882/UDP。LiveKit 信令经应用隧道传输，7880/TCP 仅在容器网络中使用。

## 选择一种部署方式

后续命令均在所选 `compose.yaml` 所在目录执行。两个文件默认使用同一个 Compose 项目名。若与旧站并行，请隔离项目名、目录、域名和端口，或使用另一台主机。

**使用仓库根目录的[成品镜像配置](../compose.yaml)**

先确认镜像支持 V6，建议在 `.env` 中用 `CHIRP_IMAGE` 固定到已发布的 V6 标签或摘要。尚无对应镜像时，请从源码构建。使用内置 HTTPS 时，按实际环境填写以下 `.env` 示例，并为 HTTP-01 验证开放 80/TCP。

```dotenv
CHIRP_DOMAIN=voice.example.org
CHIRP_ACME_EMAIL=admin@example.org
CHIRP_RTC_NODE_IP=203.0.113.10
COMPOSE_PROFILES=https
```

使用 DNS-01 时，按 SWAG 要求配置 `CHIRP_ACME_METHOD=dns`、`CHIRP_DNS_PLUGIN` 和 `secrets/swag` 中的凭据。已有 HTTPS 入口时省略 `COMPOSE_PROFILES`，参考 [Nginx 模板](nginx-upstreams.example.conf)。脚本默认以 `https://` 加 `CHIRP_DOMAIN` 为站点地址。使用其他公开端口或外部入口时，可在 `.env` 中显式设置 `CHIRP_PUBLIC_ORIGIN`。

**使用 [deploy 目录的源码配置](compose.yaml)**

复制 `.env.example` 为 `.env`，复制 `livekit.yaml.example` 为 `livekit.yaml`，填写实际 Origin 和媒体公网 IP。保证 UID 65532 可读配置文件。按 [Nginx 模板](nginx-upstreams.example.conf) 配置外部 HTTPS。

## 自动初始化并启动

在部署主机上用 root 执行。需要 Python 3、`flock` 和常规 Linux 工具。请先确认数据盘已挂载，公开 HTTPS 地址与客户端使用的地址完全一致，末尾不加斜杠。建站后该地址保存在数据库中。迁移已有 V6 站点时，请先恢复完整数据。

| 部署方式 | 工作目录 | 启动命令 |
| --- | --- | --- |
| 成品镜像 | 仓库根目录 | `sh deploy/start.sh` |
| 源码构建 | `deploy/` | `sh start.sh` |

如果只下载成品镜像的 `compose.yaml`，还要将同一版本的 [start.sh](start.sh) 和 [site.sh](site.sh) 放到旁边的 `deploy/` 子目录。直接执行 `docker compose up` 需要已初始化的站点。

脚本读取 Compose 实际配置，拉取缺少的镜像，源码方式还会构建 app。首次部署时，脚本在断网的临时容器内运行 `chirp init`，生成数据库、在线密钥和媒体凭据，随后启动服务。以后执行同一命令会复用原站点。更新成品镜像时先调整镜像标签或摘要，使用可变标签时先运行 `docker compose pull`。

如果数据不完整、上次初始化中断或空目录对应已有项目容器或卷，脚本会停止建站。请保留 `.initializing/`、`data/` 和 `root-backup/`，按[轮换与恢复](#轮换与恢复)核对。不要清空目录来绕过检查。

### 立即取回根备份

首次初始化在当前目录的 `root-backup/` 暂存两个文件。目录权限为 `0700`，文件权限为 `0600`，均归 root。即使后续服务启动失败，也请检查备份。只要该目录仍在，启动脚本就会提醒。

- `server-root.chirproot` 是加密根备份，请离线保存。
- `root-password.txt` 保存由 32 字节系统随机数生成的明文口令，请单独存入密码管理器。

**持有两份文件即可恢复站点根签发能力。** 请通过 SSH 等可信通道尽快取回并核对两份文件的 SHA-256，避免同时纳入快照或同步盘。确认分开保管且能取回后，在部署目录执行以下命令。另行备份数据库和在线材料。

```sh
rm root-backup/server-root.chirproot root-backup/root-password.txt && rmdir root-backup
```

完成后跳到[首次登录](#首次登录)。

## 手工初始化并直接写入离线介质

需要自行设置口令或直接写入离线介质时，在空站上使用以下流程。成品镜像先执行 `docker compose pull`，源码部署先执行 `docker compose build app`。

先核对 `docker compose config --images` 中的应用镜像。下面以有权限设置目录属主的终端为例。替换镜像名、公开地址和离线介质路径。地址必须与客户端实际访问的 HTTPS Origin 完全一致，无尾斜杠。初始化后站点绑定存入数据库。

```sh
set -eu
umask 077
image='替换为应用镜像名或摘要'
origin=https://voice.example.org
media=/mnt/chirp-offline
mountpoint -q "$media"
install -d -m 0700 -o 65532 -g 65532 data log "$media/site"
docker run --rm -it --network none --read-only --log-driver none \
  --cap-drop ALL --security-opt no-new-privileges \
  --mount "type=bind,src=$PWD/data,dst=/data" \
  --mount "type=bind,src=$media/site,dst=/offline" \
  "$image" init --origin "$origin" --root /offline/server-root.chirproot
test -s "$media/site/server-root.chirproot"
umount "$media"
```

按提示输入 16 至 1024 字节的强口令，单独保管。无论初始化是否成功，都要确认进程退出并移走介质。根备份只用于离线签发。请另行备份数据库、代次记录和所需密钥，勿将根备份放入仓库、常驻容器或在线数据目录。

手工初始化后执行 `docker compose up -d --wait --wait-timeout 600`。

## 首次登录

将下方地址改为本站实际公开地址。

```sh
origin=https://voice.example.org
curl -fsS "$origin/healthz"
curl -fsS "$origin/.well-known/chirp/v6" -o /dev/null
docker compose exec app /usr/local/bin/chirp invite
```

用可信渠道核对邀请中的站点和根指纹。首位管理员在 Apple 客户端注册并保存、回读账号备份后，在主机运行以下命令，按提示核对申请设备上显示的完整证书指纹。批准后回到客户端完成激活。

```sh
docker compose exec app /usr/local/bin/chirp admin bootstrap --request 申请编号
```

应用从 `data/chirp.db` 读取站点，常驻进程只读挂载 `data/keys`。LiveKit 只挂载其中的 `livekit.keys`。两种配置都关闭 LiveKit 容器日志留存。排障可先检查 `docker compose ps`、上游健康状态和 UDP 连通性。

## 轮换与恢复

在线证书到期前安排维护，记录当前代次和公开委托摘要。停止应用并核对备份与站点一致后，使用相同镜像和可写的 `data`，只读挂载离线根备份，运行 `rotate-online-key --root /offline/server-root.chirproot`。卸载介质后重启应用，核对代次恰好加一、发现清单与登录正常。轮换会清除活动登录。

若初始化或轮换中断，先停止服务并保留原始现场。核对 SQLite 一致性、`instance.generation`、对应的 `data/keys/<代次>/delegation.cose`、在线私钥和签发记录。目录已生成时数据库事务可能仍未提交。恢复旧库还可能回退撤销记录。历史有缺口时保持停服，勿手改代次、循环重签或覆盖原库。根备份无法重建账号、撤销记录或已发布的最高代次。
