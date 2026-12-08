# 自建部署指南（Deploy）

目标：家庭/个人在一台 VPS 上自建 remote-help 的信令服务器 + TURN 中继 + HTTPS。
全部组件都在 `signaling-server/docker-compose.yml` 中，约 15 分钟完成。

## 0. 准备

- 一台有**公网 IPv4** 的 VPS（1 核 1G 足够，无 GPU/大磁盘需求）
- 一个域名（如 `help.example.com`），把 **A 记录**解析到 VPS 公网 IP
- 已安装 Docker 与 Docker Compose v2

```bash
curl -fsSL https://get.docker.com | sh    # Ubuntu/Debian
```

## 1. 配置并启动

```bash
git clone https://github.com/<你的用户名>/remote-help.git
cd remote-help/signaling-server
cp .env.example .env
vim .env
```

`.env` 需要改的三项：

| 变量 | 说明 |
|---|---|
| `RH_DOMAIN` | 你的域名（Caddy 用它自动申请/续期 Let's Encrypt 证书，**必须**已解析） |
| `RH_PUBLIC_IP` | VPS 的公网 IP（coturn 通告用） |
| `RH_TURN_PASS` | **改成 32 位以上随机串**：`openssl rand -hex 24` |

启动：

```bash
docker compose up -d
docker compose logs -f caddy    # 看到证书签发成功即可 Ctrl+C
```

验证：

```bash
curl https://你的域名/healthz
# 期望输出： ok
```

## 2. 防火墙/安全组放行

| 端口 | 协议 | 用途 |
|---|---|---|
| 80, 443 | TCP | Caddy（HTTPS 信令入口；80 仅用于证书验证跳转） |
| 3478 | TCP+UDP | coturn TURN |
| 5349 | TCP | coturn TURN over TLS（可选） |
| 49160–49260 | UDP | coturn 中继端口范围 |

## 3. App 端配置

**子女端**：设置 →
- 服务器地址：`https://你的域名`
- 安全码：自定义 4–8 位（同时也是给父母配对码里的安全码）
- TURN 服务器：`turn:你的域名:3478`（用户名/密码 = `.env` 里 RH_TURN_USER/RH_TURN_PASS）

**老人端**：扫子女端出示的配对码即可（二维码里已含服务器地址与安全码）。

## 3.1 纯内网（不用公网）可行吗？

可以，但仅限同一局域网：服务器地址填 `http://内网IP:8080` 部署方式改为
`go build && ./signaling-server`（无 Caddy，无 HTTPS）。App 明确要求公网
部署用 https，内网调试可临时用 http（代码允许 http 前缀，仅自担风险；
正式使用务必上公网 HTTPS，防止信令被网络中间人替换）。

## 4. 运维

```bash
docker compose ps                # 三个容器都应为 Up
docker compose logs signaling    # 默认 RH_LOG=0 无业务日志；排障时改环境变量 RH_LOG=1
docker compose pull && docker compose up -d   # 升级
```

- 服务器是**内存态**：重启清空所有房间，用户只需重新发起求助，无需通知任何人。
- 数据备份：无需。服务器没有可备份的数据。
- 监控：接入 uptime 类服务对 `https://域名/healthz` 做存活探测即可。

## 5. 安全强化建议

1. VPS 只保留上表端口；SSH 改密钥登录。
2. `RH_TURN_PASS` 足够长，且不要与其他服务共用。
3. 若不需要中文以外地区访问，可在云防火墙做地理限制（可选）。
4. 保持系统与镜像更新；本项目 Go 服务器零依赖，攻击面极小。
5. com.apple 平台（iOS）目前无客户端，无需相关端口。

## 6. 容量参考

- 单房间内存 < 64KB，1000 并发房间 ≈ 几十 MB——1G 内存 VPS 轻松支撑数百家庭。
- 媒体**不经过**信令服务器（P2P 直连或经你的 TURN）：TURN 中继带宽需求
  取决于多少家庭恰好处在严格 NAT。屏幕共享 1–2 Mbps 级别，1Gbps 出口
  大约可支撑几十路同时中继。
