# L045 跨模块安全审计发现（只读记录）

> 本文档记录在 `org/jfzr/crypto/` 独占边界审计期间发现的跨模块安全风险。依据并发文件锁边界，以下涉及文件（`GameContext.java`、`WhoAreYou.java`、`ConnectionHandler.java`、`Session.java`）均未在本次变更中修改，仅保留只读证据与协同修复建议。

---

## 发现一：上游握手固定下发常量加密种子 `0xF8F2F2F8`

### 只读代码证据
- `server-source/src/main/java/org/jfzr/protocol/WhoAreYou.java:L19-L20`
  - `DEFAULT_ENC_KEY = -118295816`（`0xF8F2F2F8`）
  - `DEFAULT_DEC_KEY = -118295816`（`0xF8F2F2F8`）
- `server-source/src/main/java/org/jfzr/game/GameContext.java:L342-L380`（`sendWhoAreYou`）
  - 每次握手均调用 `WhoAreYou.buildBody(serviceType, -118295816, -118295816, 4915326323185448665L)` 并以相同常量调用 `clientSession.enableCrypt(-118295816, -118295816)`。
- `server-source/tools/protocol_smoke.py:L53-L57`
  - 客户端线缆握手协议按小端 `u32` 动态读取 `WhoAreYou` 包体中的 `enc`/`dec` 种子并初始化本地流密码器，未要求服务端固定常量。

### 风险分析
1. **跨会话密钥流完全一致**：全服任意网关/游戏连接在握手后拥有完全相同的初始计数器 `0xF8F2F2F8` 与 S-box 行序列，导致不同玩家会话相同偏移处的密文存在可预测的明文相关性，放大已知明文分析与跨连接密文重放风险。
2. **与 `rowOf(int)` 线性选行叠加的会话内重放**：在种子 `0xF8F2F2F8` 下，`rowOf(k)` 仅前进 185 字节即出现连续 8 字节完全一致的置换行序列（`CHECK_6_SAME_ROW_REPLAY_DELTA=185`, `REPLAY_IDENTICAL=true`）。

### 跨模块协同建议
- 在不改变 `WhoAreYou` 24 字节线缆结构及 `SboxCryptor.rowOf(int)` 算法的前提下，由上游会话层使用 `SecureRandom` 为每条连接生成独立的 32 位 `encKey`/`decKey`（同时保留 `WhoAreYou.selfCheck()` 对默认向量的离线布局自检，将运行时随机种子生成与自检解耦）。

---

## 发现二：`Session.enableCrypt` 非原子切换与入站解密竞态

### 只读代码证据
- `server-source/src/main/java/org/jfzr/session/Session.java:L43,L66-L69,L459-L465`
  - `enableCrypt(int inputHandshakeEncKey, int inputHandshakeDecKey)` 依次写入 5 个独立的 `volatile` 字段：
    `handshakeEncKey` -> `handshakeDecKey` -> `dec` -> `enc` -> `cryptEnabled = true`。
- `server-source/src/main/java/org/jfzr/game/GameContext.java:L374-L380`
  - `sendWhoAreYou` 在发起 `channel().writeAndFlush(Unpooled.wrappedBuffer(assemble))` 后立即调用 `clientSession.enableCrypt(...)` 与 `clientSession.handshakeDone(true)`。
- `server-source/src/main/java/org/jfzr/net/ConnectionHandler.java:L211-L213`
  - `pump()` 读取 `if (this.session.cryptEnabled()) { this.session.dec().decodeInPlace(frameBytes, 4, frameLength - 4); }`，直接消费可变字段而未做不可变状态快照。

### 风险分析
1. **多字段非原子发布**：虽然当前调用路径尽量投递到 Netty EventLoop 执行，但 `Session` 暴露的 `enableCrypt()` 本身并非原子快照发布；若任意后台线程或重入回调在切换窗口读取 `enc()`/`dec()`/`cryptEnabled()`，可能观察到新旧密钥或 `IdentityCryptor` 与 `SboxCryptor` 混用的中间态，导致首帧错位或静默明文透传。
2. **上行重放窗口尚未在网络层接入**：`ConnectionHandler.pump()` 当前调用无重放审计的 `decodeInPlace`，尚未接入本次在 `SboxCryptor` 中提供的 `decodeFrameCheckedInPlace`（以及每连接 `ReplayWindow`）。

### 跨模块协同建议
- 将 `Session` 中的加密状态封装为不可变 record（例如 `record CryptState(boolean enabled, int encKey, int decKey, ICryptor enc, ICryptor dec)`），通过单一 `volatile` 引用或 `AtomicReference` 原子发布，并断言仅允许在 `channel.eventLoop().inEventLoop()` 内从明文向密文单向切换一次。
- 在 `ConnectionHandler.pump()` 判定非心跳上行帧（加密段长度 ≥ 4 字节）时，调用 `SboxCryptor.decodeFrameCheckedInPlace(...)` 并在捕获 `ReplayDetectedException` 时记录审计日志并关闭异常连接。
