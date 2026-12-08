# 系统架构（Architecture）

## 1. 总览

```
┌─────────────── 子女端 App ───────────────┐
│ HelperMainActivity ──► HelperSessionActivity
│      输入连接码+安全码          渲染远端屏幕 / 触控回传 / 通话控制
│      HelperSessionController（WebRTC offer 方）
└───────┬──────────────────────────────────┘
        │ ① 信令（HTTPS: SSE 下行 + POST 上行，全部带 HMAC 签名）
        ▼
┌─────────────── 信令服务器（Go）────────────┐
│ 零知识转发 · 限速 · 房间TTL · 失败计数销毁   │
│ （无账号/无数据库/无日志）                   │
└───────┬──────────────────────────────────┘
        │ ② 信令
        ▼
┌─────────────── 父母端 App ───────────────┐
│ ElderMainActivity ──► ElderCodeActivity ──► ElderSessionActivity
│  发起求助(生成码/建房间)   大字显示码+倒计时+TTS   显示子女视频+结束按钮
│ ElderSessionService（前台服务，被控核心）          │
│   MediaProjection屏幕采集 ──► VideoTrack ─┐       │
│   麦克风/可选摄像头 ──────► Track ───────┤ WebRTC P2P
│   DataChannel ◄── 触控/文本/按键 ◄────────┤ (DTLS-SRTP)
│        │                                  │       │
│        ▼                                  │  ③ 媒体与控制全部端到端
│ ElderAccessibilityService（手势注入）      │
└───────────────────────────────────────────┘
```

## 2. 会话时序

```
老人端                                  服务器                         子女端
  │ POST /rooms {code} ────────────────►  │                             │
  │ GET /events?role=elder&token (SSE) ►  │                             │
  │      （大字展示连接码，电话口述）        │                             │
  │                                       │ ◄──────────── POST /join ── │
  │                                       │   {offer, ts, auth(HMAC)}    │
  │ ◄─ SSE "join" ────────────────────────│                             │
  │ 校验 HMAC（=对方知道安全码?）           │                             │
  │   失败 → POST /reject（房间失败计数）   │ ────► SSE "reject ─────────►│  显示"安全码不正确"
  │   成功 → WebRTC setRemote(offer)      │                             │
  │          addTrack(mic/screen/cam)    │                             │
  │          createAnswer + 收集ICE        │                             │
  │ POST /answer {answer, ts, auth} ────► │ ──► SSE "answer" ─────────► │ setRemote(answer)
  │                                       │                             │ P2P 建立成功
  │        ◄═══════ DataChannel: hello(w,h) / 触控流 / bye ════════════► │
  │        ◄═══════ 媒体：屏幕视频 + 双向语音（±双向摄像头）══════════════► │
```

## 3. 关键设计决策

### 3.1 为什么用 WebRTC 而不是 RustDesk 式自研协议
核心需求是**屏幕操控与音视频通话并行**。WebRTC 一条 PeerConnection 上
同时承载多轨媒体 + 数据通道，免开发就获得：DTLS-SRTP 端到端加密、
NAT 穿透（ICE/STUN/TURN）、带宽自适应、回声消除（JavaAudioDeviceModule）。
代价是引入较大的原生库（~20MB）与部分 API 面的版本演进风险。

### 3.2 零知识信令
信令消息的完整性不依赖服务器：`auth = HMAC(PBKDF2(安全码, 连接码), 规范化载荷)`，
服务器仅核对时间戳窗口（±120s）并转发，**对端设备**校验签名。SDP 里的 DTLS
指纹因此被签名保护 → 服务器无法 MITM 媒体。密码学规范与测试向量：
`tools/crypto_check.py` + `app/src/test/.../SignalCryptoTest.kt`。

### 3.3 轨道路由（避免 SDP m-line 猜谜）
两端的流标识（SDP msid）固定：老人端 `screen`/`cam`/`voice`，子女端
`helper-cam`/`helper-voice`。`onTrack` 按 `receiver.streams()` 的 id 路由，
不依赖 m-line 顺序。老人端按对方 offer 中 `m=video` 行数决定是否挂摄像头
轨，**绝不新增 m-line**（answer 不得超越 offer）。

### 3.4 非 trickle ICE
为简化信令面：offer/answer 在 ICE 收集完成后整体发送（`localDescription`
含全部候选，收集超时 4s 容忍降级）。代价：连接建立多 1~3 秒。

### 3.5 触控注入（无 root 的业界通行做法）
子女端把触控归一化为 `0..1` 坐标流（down/move/up，move 节流 30ms）；
老人端无障碍服务以"撤销并全路径重派"（80ms 节流）还原手势，覆盖点按/
滑动/长按/拖拽。文本走 `ACTION_SET_TEXT`，系统键走 `performGlobalAction`。
已知限制见 SECURITY.md §3.3。

### 3.6 全局单会话
`ElderSessionRuntime` / `ControlBus` 为进程级单例：同时最多一个会话。
这简化了"服务-无障碍-UI"三方通信；对目标场景（一位老人）足够。

## 4. 模块清单（Android）

| 模块 | 职责 |
|---|---|
| `crypto/SignalCrypto` | PBKDF2 派生 + canonical + HMAC 签名/常量时间校验 |
| `protocol/Protocol` | 信令信封/载荷/SSE 事件 DTO（与 Go 服务器 wire 对应） |
| `protocol/Control` | DataChannel 消息（判别字段 "t"） |
| `net/SignalingClient` | OkHttp：POST + okhttp-sse 订阅；错误→友好文案 |
| `rtc/RtcEngine` | 连接工厂/音频模块/屏幕与前摄采集/PC 创建/SDP+ICE 协程封装 |
| `session/ElderSessionService` | 被控核心：前台服务、投屏、answer 流程、横幅、TTS |
| `session/ElderAccessibilityService` | 触控/文本/按键注入 |
| `session/HelperSessionController` | 主控核心：offer/加入/answer 校验/控制发送 |
| `ui/*` | 适老界面（超大按钮、双语言、TTS 播报） |

## 5. 服务端（Go）模块

| 文件 | 职责 |
|---|---|
| `hub.go` | 房间注册表：token、事件重放日志、失败计数、TTL |
| `api.go` | HTTP 接口 + SSE 推送 + 时间戳窗口校验 |
| `ratelimit.go` | per-IP 令牌桶 |
| `config.go` | 环境变量配置 |
| `server_test.go` | 13 个 httptest 用例（全流程/重放/限速/TTL/token） |

## 6. 端到端联调清单（真机）

1. 两台 Android 8.0+ 手机，安装同版本 App，指向同一服务器
2. 子女端生成配对码 → 老人端扫码 → 各自开启权限（悬浮窗、无障碍）
3. 老人端发起求助 → 确认：连接码大字显示、TTS 播报、通知出现
4. 子女端输入连接码+安全码 → 连接 → 确认：屏幕画面、双向语音、触控可用
5. 故意输错安全码 → 确认子女端收到"安全码不正确"，老人端语音提示
6. 会话中锁定子女端/老人端网络切换 → 断开提示出现，房间可重建
7. 老人按红键/子女按结束/任一方杀进程 → 双方均回到初始态
8. `curl https://服务器/healthz` 与服务器内存占用抽查
