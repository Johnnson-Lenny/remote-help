# remote-help · 远程帮帮

**面向老年人的 Android 远程协助系统**（受 [RustDesk](https://github.com/rustdesk/rustdesk) 启发）：子女远程查看并操控父母的手机屏幕，**同时**进行视频/语音通话，像坐在父母身边一样手把手教。

> 给爸妈装上这个 App，当他们在手机上遇到不会操作的页面时——点一下「发起求助」，把屏幕上的 6 位数字电话里念给你，你输入这串数字和家里的安全码，就能看到他们的手机屏幕、替他们点按操作，一边视频一边讲解。

---

## ⚠️ 防诈骗声明（请务必告诉父母）

- 本 App 的**安全码只属于家人**，永远不要告诉任何电话里自称客服/银行/公安的人。
- 任何要求"下载远程协助软件并打开屏幕共享"的陌生来电，都是诈骗。
- 每次远程协助都会在父母手机上**常驻显示横幅和通知**，并有一键红色按钮随时断开。看不到横幅的"远程协助"才值得警惕。

## 🔐 安全模型：双码验证

连接必须同时满足两个条件，缺一不可（详见 [docs/SECURITY.md](docs/SECURITY.md)）：

| 码 | 作用 | 如何传递 | 生命周期 |
|---|---|---|---|
| **连接码** | 6 位数字，标识一次求助 | 父母屏幕显示，电话/口头告知子女 | 10 分钟过期、一次性 |
| **安全码** | 4–8 位数字，家庭共享秘密 | 配对时（扫码/当面）设定，仅存于两台手机 | 长期有效，家人自行更换 |

- 信令服务器是**零知识**的：安全码从不离开手机，服务器无法冒充、无法篡改、无法解密任何会话内容。
- 音视频与控制数据全部走 WebRTC 的 **DTLS-SRTP 端到端加密**，直接在两台手机之间传输（P2P）。
- 服务端仅做带签名的信令转发 + 限速 + 房间过期清理，**没有账号、没有数据库、没有日志**（默认）。

## 📱 功能

- 🖥️ **远程屏幕**：实时查看父母手机屏幕（MediaProjection）
- 👆 **远程操控**：替父母点按、滑动、长按、返回/主页/多任务、输入文字（AccessibilityService，无需 root）
- 🗣️ **边控边聊**：语音通话默认开启，双方可开视频，讲解与操作同步进行
- 👵 **适老设计**：超大按钮、语音播报连接码（TTS）、固定浅色大字主题
- 🛡️ **反滥用**：会话常驻横幅 + 通知栏提示 + 一键断开；无任何无人值守/后台常驻远程能力
- 🏠 **数据自主**：家庭自建信令服务器（Go 单二进制 + Docker 一键部署），App 不内置任何第三方服务器和统计 SDK

## 🚀 快速开始

### 1. 部署信令服务器（任选其一）

**Docker 一键部署（推荐）**——需要一台有公网 IP 的 VPS 和一个解析到它的域名：

```bash
git clone https://github.com/<你的用户名>/remote-help.git
cd remote-help/signaling-server
cp .env.example .env      # 填入域名、公网 IP、TURN 密码
docker compose up -d
```

详细步骤与防火墙端口见 [docs/DEPLOY.md](docs/DEPLOY.md)。

**手动运行**（Go 1.22+，零第三方依赖）：

```bash
cd signaling-server
go build
RH_LISTEN=:8080 ./signaling-server
```

### 2. 构建安卓 App

用 Android Studio 打开仓库根目录，等待 Gradle 同步完成，`Run ▶` 即可；
或使用命令行：

```bash
./gradlew :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

要求：Android Studio Koala+ / JDK 17+。推送到 GitHub 后，仓库自带的
Actions（`.github/workflows/android.yml`）会在云端自动编译并产出 APK。

### 3. 家庭首次配对（3 分钟）

1. **子女手机**：打开 App → 「我来帮忙」→ 设置里填 `https://你的服务器`，
   设一个 4–8 位**安全码**，填自己的称呼 → 保存
2. **子女手机**：点「出示家庭配对码」→ 屏幕出现二维码
3. **父母手机**：打开 App → 「我需要帮助」→「扫描家人的配对码」扫码
4. **父母手机**：按引导开启「悬浮窗权限」和「无障碍触控协助」（一次性设置）

### 4. 日常使用

- 父母点「发起求助」→ 屏幕出现 6 位连接码（同时语音播报）→ 打电话念给你
- 你在「我来帮忙」输入这串数字 → 「连接并开始帮助」
- 看到父母手机屏幕，**点哪操作哪**；底部可开视频、静音、按返回键
- 任何一方随时可一键结束；连接码 10 分钟不连自动过期

## 🗂️ 项目结构

```
remote-help/
├── app/                      # Android 客户端（Kotlin，双角色单 App）
│   └── src/main/kotlin/com/remotehelp/app/
│       ├── crypto/           #   双码密码学（PBKDF2 + HMAC，含跨语言测试向量）
│       ├── protocol/         #   信令与控制通道协议
│       ├── net/              #   信令客户端（OkHttp + SSE）
│       ├── rtc/              #   WebRTC 引擎（屏幕采集/音视频/PeerConnection）
│       ├── session/          #   会话：老人端前台服务、无障碍注入、子女端控制器
│       └── ui/               #   适老化界面（超大按钮、TTS 语音）
├── signaling-server/         # Go 信令服务器（纯标准库，零依赖，内存态）
│   └── docker-compose.yml    #   + coturn(TURN) + Caddy(自动HTTPS)
├── tools/crypto_check.py     # 密码学规范的独立实现（交叉验证向量）
└── docs/                     # SECURITY / PRIVACY / ARCHITECTURE / DEPLOY
```

## 🔭 与 RustDesk 的异同

remote-help 的双码模型对应 RustDesk 的「ID + 一次性密码」；最大差异在传输层：
RustDesk 使用自研协议（ rendezvous + relay ），本项目选用 **WebRTC**——
因为本项目的核心场景是"边控制屏幕边视频/语音通话"，WebRTC 在一条 P2P
加密连接里原生复用屏幕流、双向音视频与数据通道，且自带 DTLS-SRTP 端到端
加密。感谢 RustDesk 开源社区带来的启发。

## ⚠️ 已知限制（诚实清单）

- Android 侧**控制**依赖无障碍服务，系统限制：密码框、安全键盘、部分银行/支付页面**无法**被远程操控（这本身是安全特性）；极少数应用的拖拽体验不如本机操作。
- 老人端手机锁屏后，子女看到的是锁屏画面（无 root 无法唤醒）。
- iOS 端不支持被控（系统限制），如需 iOS 仅可做到屏幕共享，v1 未实现。
- 本仓库代码已通过 Go 服务端完整测试（`go test`，13 个用例 + race 检测）与
  密码学跨语言向量验证；**Android 端需在真机上完成端到端联调**（本仓库的
  CI 会先验证编译与单元测试通过）。

## 🗺️ Roadmap

- [ ] 桌面/Web 协助端（子女用电脑帮父母）
- [ ] 老人端一键求救快捷方式（桌面小组件/快捷磁贴）
- [ ] TURN 自动配置（服务端下发 ICE 配置）
- [ ] 会话端到端元数据加密强化（Insertable Streams 全 E2EE）
- [ ] 多家庭多成员管理

## 🤝 参与

欢迎 issue / PR。安全问题请优先私下联系维护者（SECURITY.md 附联系方式占位），
请勿在公开 issue 中提交可被利用的细节。

## 📄 许可证

[AGPL-3.0](LICENSE)（与 RustDesk 一致）。使用、修改、分发请遵循许可证条款。

---

### English summary

**remote-help** is an Android remote-assistance app for elderly parents, inspired
by RustDesk: children can view and operate their parents' phone screen while
talking over voice/video. A session requires **both** a one-time 6-digit
connection code (read over the phone) and the family's shared security code.
The signaling server is zero-knowledge (Go, stdlib-only, self-hosted, no
accounts/DB/logs); all media and control traffic is end-to-end encrypted via
WebRTC DTLS-SRTP. See [docs/SECURITY.md](docs/SECURITY.md) for the threat model.
Licensed under AGPL-3.0.
