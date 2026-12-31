# L042 跨模块安全审计归档：联机位移校验职责澄清与强制回拉独立实施契约

- **审计批次**：L042（200 路并发零冲突文件锁窗口）
- **核实基线提交**：`7762519cf4b71769a47675f59cc31976ddbb3a4b`
- **交付性质**：文档归档与跨模块任务拆分（不修改任何运行时行为、不触碰锁外 Java 源码与 Astra 禁区文件）
- **后续实施窗口**：非并发窗口独立跨模块 PR

---

## 1. 背景与并发合规边界

在 L042 200 路并发安全审计中，原初排查线索曾将 `CoopCorrectionPreview.java` 怀疑为副本联机位移拉回器。经对提交 `7762519cf4b71769a47675f59cc31976ddbb3a4b` 源码逐行核实：

1. `CoopCorrectionPreview.java` 实为只读离线属性对照预览工具，不包含任何联机房间会话或位移校正逻辑。
2. 真正执行副本联机位移合法性校验与消费的链路位于共享核心模块 `EncounterGeometry.java`、`StageCombatCoordinator.java` 及 `TownServiceRouter.java`，其中 `EncounterGeometry.advancePose` 与 `StageCombatCoordinator.recordMotion` 存在「超步仅静默丢弃、无违例累积统计、无权威位置回拉闭环」的反作弊缺口。
3. 上述共享核心类均位于 L042 并发硬文件锁边界之外。为避免越界改文件引发全仓合并冲突，本 PR 严格遵循并发守则，仅归档本审计报告并明确独立 PR 的协议核查前置条件、实施契约与回归验证矩阵。

---

## 2. 模块真实职责边界澄清（基线 `7762519c`）

### 2.1 `CoopCorrectionPreview.java`：离线属性对照预览工具（非联机位移拉回器）

- **源码坐标**：
  - `server-source/src/main/java/org/jfzr/world/stage/CoopCorrectionPreview.java:L1-L4`（四行模块声明）
  - `server-source/src/main/java/org/jfzr/world/stage/CoopCorrectionPreview.java:L24-L49`（`run` 入口与参数校验）
  - `server-source/src/main/java/org/jfzr/ServerEntry.java:L27-L30`（命令行分流 `--preview-coop-correction`）
  - 关联说明文档：`docs/ZENITH_COOP_CORRECTION_PREVIEW.md`
- **真实职责**：
  - 仅在 `ServerEntry.main` 检测到 `--preview-coop-correction` 参数时以同步离线模式运行并直接 `return`，完全绕过 `Bootstrap.main`（不启动网络监听、不打开数据库、不建立玩家会话或房间实例）。
  - 校验固定 SHA-256 摘要的 `DBList.xml`、`StageCorrectSettingInfo.xml`（15–75 级静态表）与非 PvP Abyss 关卡 XML，打印 13 项属性原始系数与 `AttackPower`/`Armor`/`MaxHp` 的算术比值。
- **审计结论**：该类与联机位移校验、瞬移检测或位置回拉无关，后续反作弊加固不得将其作为改造入口。

### 2.2 副本联机位移校验真实链路

| 层级 | 源码坐标（`7762519c`） | 实际职责 |
| :--- | :--- | :--- |
| 协议解码层 | `server-source/src/main/java/org/jfzr/protocol/LootPositionCodec.java:L21-L48` | 解码 7 个位移相关 opcode（`26332`、`63650`、`16108`、`43186`/`OP_POSITION_SYNC`、`4985`、`2408`/`OP_REBIRTH_POS`、`7810`/`0x1E82`），仅产出无权威的坐标观测 `Position(serial, x, y, z)`。 |
| 路由入口层 | `server-source/src/main/java/org/jfzr/handler/TownServiceRouter.java:L65-L73` | 非村庄状态下，对 `LootPositionCodec.supports(opcode)` 的报文调用 `clientSession.stageRoom().combat().observeMotion(clientSession, packet)`；仅当返回非空 `accepted` 坐标时推进波次 `waves().onValidatedPosition(...)`。 |
| 房间协调层 | `server-source/src/main/java/org/jfzr/protocol/StageCombatCoordinator.java:L326-L363` | `observeMotion` 校验线程/房间归属后调用 `recordMotion`：依次执行 `room.geometry.observe(...)`、NPC 姿态更新，再取 `room.geometry.acceptedPosition(now)` 喂给 `room.physics.observe(...)`。 |
| 几何权威层 | `server-source/src/main/java/org/jfzr/combat/EncounterGeometry.java:L81-L143` | 维护房间内已接受的玩家权威位姿 `player`、`playerHeight`、时间戳 `tick`/`accepted` 及移动信用桶 `credit`，供背击判定（`behind`）、物理碰撞（`acceptedPosition`）与观测导出使用。 |
| 既有风控桥接（旁路参考） | `server-source/src/main/java/org/jfzr/fairplay/FairPlayReportBridge.java:L156-L200` | 已具备 `recordGeometryViolation`、`recordWarp`、`checkPosition` 等会话级风控与 `FairPlayEnforcementEngine` 计分/灰度开关（`jfzr.p9.enforceReports`），但尚未与 `EncounterGeometry` / `StageCombatCoordinator.recordMotion` 形成拒绝回拉联动。 |

---

## 3. 现有防线与缺口根因分析

### 3.1 `EncounterGeometry.java:L81-L143` 已有防线

1. **前置入口过滤（`observe`, `L81-L88`）**：
   - 跳过村庄入口（`clientSession.villageEntry()`）、未完成身份帧下发（`!clientSession.identityFrameSent()`）、`playerSerial == 0`、`OP_REBIRTH_POS`（`0x0968` / `2408`）及 `LootPositionCodec.supports` 未覆盖的 opcode。
2. **非有限坐标与归属过滤（`observe`, `L91-L97`）**：
   - 仅处理 `pt.serial() == clientSession.playerSerial()` 的样本；
   - 显式拦截 `!Double.isFinite(pt.x()) || !Double.isFinite(pt.y()) || !Double.isFinite(pt.z())`（同时 `LootPositionCodec.finite` 在解码层亦对 `NaN`/`Infinity` 抛出 `IllegalArgumentException`）。
3. **初始位姿锚定（`anchorInitialPose`, `L109-L120`）**：
   - 首帧 `player == null` 时不直接信任上报坐标，而是从 `clientSession.scenePosition()` / `sceneDirection()` 锚定初始 `Pose` 与 `playerHeight`，初始化 `credit = 100`、`tick = now`。
4. **单步令牌桶信用上限校验（`advancePose`, `L122-L143`）**：
   - 信用桶公式：`credit = Math.min(600, credit + Math.max(0, now - tick) * 1e-9 * 1200)`（最大蓄能 `600` 场景单位，补充速率 `1200` 单位/秒）；
   - 计算位移量 `spent`：默认取水平位移 `Math.hypot(dx, dz)`，当 `useVerticalTravel == true` 时调用 `HitFeedbackValidator.travel(dx, pt.y() - playerHeight, dz)` 纳入纵向位移；
   - 当 `!Double.isFinite(spent) || spent > credit`（`L130-L132`）或新位姿 `!next.valid()`（`L136-L138`）时拒绝更新 `player`、`playerHeight` 与 `accepted`。
5. **上游隐式拦截效果（`StageCombatCoordinator.recordMotion`, `L352-L362`）**：
   - 因未更新 `accepted = now`，`room.geometry.acceptedPosition(now)` 返回 `null`，本次越界坐标不会被送入 `room.physics.observe(...)`，也不会触发 `waves().onValidatedPosition(...)`。

### 3.2 缺失防线与缺口根因

1. **超步静默 `return`，无违例累积与状态暴露（`EncounterGeometry.java:L122-L143`）**：
   - 在 `L130-L132` 中，当 `!Double.isFinite(spent) || spent > credit` 时仅静默 `return`，且 `observe`/`advancePose` 均为 `void` 返回值：
     - **无连续/滑动时间窗违例计数器**：无法区分偶发网络抖动（单帧超步）与持续加速挂、瞬移挂或贴阈值微步越界探测（micro-step probing）。
     - **信用桶持续回充**：`L123` 在每帧先执行 `credit = Math.min(600, ...)` 并推进 `tick = now`，即便本帧超步被拒绝，信用桶也会在后续时间自然回满，攻击者可零成本反复试探步长上限。
     - **未返回拒绝语义与权威锚点**：调用方无法得知本帧是「无玩家位移样本」、「首次锚定」、「非有限输入」还是「超步被拒」，也无法直接取得本次拒绝对应的 `spent`、`credit` 与最后一次权威坐标。
2. **无权威位置回拉（Rubber-Band）发包闭环（`StageCombatCoordinator.java:L347-L363`）**：
   - `recordMotion` 仅将 `acceptedPosition(now)` 交给物理校验器并返回给 `TownServiceRouter.notePosition`。
   - 当玩家位移被拒绝或出现高频/大距离越界时，服务端既**不向客户端下发权威位置修正包**，也**未向 `FairPlayReportBridge` 上报位移异常信号**。
   - **安全影响**：外挂客户端本地坐标与服务端权威 `EncounterGeometry.player` 长期脱节，客户端侧可持续瞬移/穿墙渲染、绕过本地碰撞体验，或利用脱节位置反复触发周边交互探针而不被拉回。

---

## 4. 非并发窗口独立 PR 前置条件：原版协议核查清单（严禁魔改协议）

> **铁律**：严禁发明自定义 opcode 或修改原版报文结构/字段顺序。任何权威位置回拉下发必须基于已实证的原版 S2C 协议布局；若协议尚未实证，必须仅启用观测/计分而不发送未验证帧。

实施独立 PR 前，必须逐项完成并留存以下核查证据：

- [ ] **P1. 原版 S2C 权威位置修正包定位**：对照 `protocol_wire_v2_closed.json`、原版客户端二进制及抓包样本，确认客户端真实消费的 S2C 位置强制同步/拉回 opcode（例如是否复用 `0x1E82`/`7810` `SyncList`、`OP_POSITION_SYNC`/`43186`、或专用 `SetPosition`/`CorrectPosition`/`Warp` S2C 帧）。
- [ ] **P2. Wire 字段与字节布局实证**：核实目标 S2C 包的完整字段定义，包括但不限于 `actorSerial (u32)`、`x/y/z (f32)`、朝向/四元数/旋转角、`syncFlag/teleportFlag`、时间戳、列表包装头（如 `OpcodeHash.hash16("SyncList")`）以及尾部字节约束。
- [ ] **P3. 特殊合法位移豁免核对**：核实以下合法场景与回拉包的时序关系，确保不误拉正常玩家：
  - 复活位置重置：`OP_REBIRTH_POS`（`0x0968` / `2408`，当前已在 `EncounterGeometry.java:L85` 跳过）；
  - 切区/传送门迁移：`WarpGate` 切换与 `FairPlayReportBridge.recordWarp`；
  - 浮空/击退/位移技能：`OP_START_AIR`（`26505`）、`OP_RESERVE_AIR`（`55910`）、`OP_CANCEL_AIR`（`46357`）及高机动突进技能；
  - 切场重置：`EncounterGeometry.reset()`。
- [ ] **P4. 客户端实机/回放验证**：在回放或受控测试客户端上验证发送该 S2C 回拉帧后，客户端角色坐标能立即收敛至服务端权威坐标且不触发断线、卡死或动作状态机死锁。
- [ ] **P5. 灰度与回滚开关**：对齐 `FairPlayReportBridge`（`jfzr.p9.enforceReports`）惯例，为强制回拉下发提供独立可观测系统属性开关（默认先灰度观测或按配置开启），确保线上可一键回退到仅拒绝+计分模式。

---

## 5. 非并发窗口独立 PR 实施契约

锁释放后，独立 PR 建议限定在战斗几何与房间协调边界内实施，并严格遵守 `AGENTS.md`（单文件 ≤ 450 行、单函数 ≤ 50 行、控制嵌套 ≤ 3 层、四行中文模块头注释）：

### 5.1 `EncounterGeometry.java` 契约扩展

1. **引入结构化观测结果（零空壳抽象）**：
   - 定义轻量不可变记录（如 `public record MotionOutcome(Status status, org.jfzr.physics.Vec authoritativePosition, double spent, double credit, int consecutiveViolations, int windowViolations)`），`Status` 区分 `IGNORED`、`ANCHORED`、`ACCEPTED`、`REJECTED_NON_FINITE`、`REJECTED_EXCEEDS_CREDIT`、`REJECTED_INVALID_POSE`。
   - 保留现有 `observe(Session, Packet, long)` 语义兼容或提供 `observeWithOutcome(...)` 供 `StageCombatCoordinator` 消费。
2. **房间级违例计数器与滑动窗口**：
   - 维护 `consecutiveViolations`（合法接受帧后归零或按策略衰减）与固定时间窗（建议 `5_000_000_000L` ns = 5 秒）内的违例计数 `windowViolations` 及窗口起点 `violationWindowStartNanos`。
   - 在 `reset()`（`L36-L44`）中同步清零所有违例计数与回拉节流时间戳，防止跨场残留。
   - **避免越界帧白嫖信用回充**：当本帧因 `spent > credit` 被拒时，需审慎处理 `tick`/`credit`（例如保留未消费前的 `credit` 或拒绝时禁止因超步帧重置判定基准），防止高频发包绕过连续检测。

### 5.2 `StageCombatCoordinator.java` 与回拉/风控联动契约

1. **分级响应阈值（初版建议，须经回归与压测校准）**：
   - **L1 轻度偶发抖动**：单次超步且 `spent - credit <= 150`、连续违例 `< 3` 且 5 秒窗口违例 `< 5` → 仅拒绝该帧更新并累加窗口计数，不下发回拉，避免高延迟正常玩家抖动。
   - **L2 持续越界 / 瞬移回拉**：满足任一条件即触发权威回拉：
     - 单帧大距离瞬移：`spent > credit + 600`（单步超过满信用桶两倍以上）；
     - 连续越界：`consecutiveViolations >= 3`；
     - 微步越界探测：`windowViolations >= 5`（5 秒窗口内反复超步）。
     - **回拉节流**：同一会话两次权威回拉包最小间隔 `>= 250ms`（可配置），防止客户端恶意高频发包放大服务端下行带宽（回拉风暴）。
     - **风控信号联动**：同步向 `FairPlayReportBridge` 记入 `Signal.Kind.DISCONTINUITY` 或 `Signal.Kind.GEOMETRY`（遵循 `jfzr.p9.enforceReports` 灰度门控）。
   - **L3 极端异常升级**：越出 `SAFE_BOUNDS` 或在连续多次权威回拉后仍拒不收敛，交由 `FairPlayEnforcementEngine` 既有策略升级处置（高风险标记/验证码/断开）。
2. **发包与线程安全**：
   - `StageCombatCoordinator.recordMotion`（`L347-L363`）在 `detached` 模式下持有 `synchronized (room)` 锁；S2C 回拉帧编码与发送应复用既有会话写队列，不得在房间监视器内执行阻塞 I/O 或破坏 `requireLiveRoomOwner` 不变量。
3. **合法锚点同步**：
   - 发生合法复活（`OP_REBIRTH_POS`）、传送门切区（`recordWarp`）或切场 `reset()` 时，同步重置违例窗口并更新权威锚点，避免合法瞬移被误判。

---

## 6. 回归测试矩阵与验收指标

### 6.1 瞬移 / 微步越界回归测试矩阵（独立 PR 必跑）

| 用例编号 | 场景分类 | 构造输入与前置条件 | 预期行为与断言 |
| :--- | :--- | :--- | :--- |
| `M-01` | 正常合法移动 | 锚定 `(0, 0, 0)`，以 `<= 1200` 单位/秒（如 50ms 步进 50 单位）连续上报 20 帧 | 全部返回 `ACCEPTED`；`consecutiveViolations == 0`；零回拉包；`physics.observe` 与 `waves().onValidatedPosition` 正常推进。 |
| `M-02` | 合法短时冲刺（信用桶蓄能内） | 静止蓄满 `credit = 600` 后单帧位移 `550` 单位，随后恢复常规速度 | 返回 `ACCEPTED`；信用扣减至 `50`；零误判、零回拉。 |
| `M-03` | 非有限坐标注入 | 上报 `x = NaN`、`y = +Infinity`、`z = -Infinity` | 在解码或 `observe` 阶段拦截；`player` 保持原权威位姿不变；记录 `REJECTED_NON_FINITE` 违例；不抛出未捕获异常。 |
| `M-04` | 单帧大距离瞬移（Teleport） | `credit = 100`，10ms 后上报位移 `2000` 单位（`spent >> credit + 600`） | 返回 `REJECTED_EXCEEDS_CREDIT`；服务端位姿保持原锚点；立即触发 1 次权威位置回拉包（携带最后权威坐标）并记录 `FairPlayReportBridge` 信号。 |
| `M-05` | 贴阈值微步越界（Micro-Step Speedhack） | 每 50ms 持续上报位移 `80` 单位（折合 `1600` 单位/秒，略高于 `1200` 单位/秒），连续 15 帧 | 前几帧消耗初始信用后开始持续超步；达到 `consecutiveViolations >= 3` 或 5s 窗口 `>= 5` 后触发权威回拉并记入违例，客户端无法借信用回充持续白嫖位移。 |
| `M-06` | 回拉节流与抗放大 | 攻击者在 100ms 内连续发送 50 个瞬移包 | 全部瞬移包被拒绝且位姿不变；50 次请求内至多下发 1 次权威回拉包（满足 `>= 250ms` 节流冷却）。 |
| `M-07` | 纵向三维越界（`useVerticalTravel=true`） | 开启 `useVerticalTravel(true)`，水平位移 `0` 但单帧纵向飞天 `dy = 1500` | `HitFeedbackValidator.travel` 计入纵向距离并触发 `REJECTED_EXCEEDS_CREDIT` 与回拉。 |
| `M-08` | 切场 / 复活 / 传送豁免 | 触发 `OP_REBIRTH_POS`（`0x0968`）、合法 `recordWarp` 或 `EncounterGeometry.reset()` 后在新坐标正常移动 | 违例计数器清零，不误发回拉包，新锚点正常生效。 |
| `M-09` | 并发 / 离房锁安全 | 在 `detached` 房间并发调用 `StageCombatCoordinator.observeMotion` 与 `reset()` | 满足 `Thread.holdsLock(room)` 约束，无竞态崩溃或脏坐标泄漏。 |

### 6.2 验收指标

1. **L042 本次归档 PR 验收指标**：
   - `docs/redteam_audit/L042_cross_findings.md` 存在且完整覆盖基线 `7762519cf4b71769a47675f59cc31976ddbb3a4b` 的源码坐标、职责澄清、缺口根因、原版协议核对清单与回归测试矩阵。
   - `git status` 与 PR diff 核验**零修改** `EncounterGeometry.java`、`StageCombatCoordinator.java` 或任何其他 Java 源文件。
   - `python3 server-source/build.py` 退出码为 `0`。
2. **后续非并发独立 PR 验收指标**：
   - 协议核查清单 `P1–P5` 全部勾选并附抓包/wire 实证链接；
   - 新增独立位移回拉回归测试类全量覆盖 `M-01` 至 `M-09` 并全部通过；
   - 既有回归套件 `FairPlayValidatorRegression`、`WaterLayerMotionRegression`、`P12CombatReportRegression` 及 `python3 server-source/build.py` 全部通过（退出码 `0`）；
   - 通过 `AGENTS.md` 行数与复杂度门禁（单文件 ≤ 450 行、单函数 ≤ 50 行、嵌套 ≤ 3 层）。

---

## 7. 核实源码证据索引（提交 `7762519cf4b71769a47675f59cc31976ddbb3a4b`）

- `server-source/src/main/java/org/jfzr/world/stage/CoopCorrectionPreview.java:L1-L4, L24-L49`：同步离线跨等级属性预览工具，无联机房间与位移校正逻辑。
- `server-source/src/main/java/org/jfzr/ServerEntry.java:L27-L30`：`--preview-coop-correction` 直接路由至 `CoopCorrectionPreview.run` 并退出。
- `server-source/src/main/java/org/jfzr/combat/EncounterGeometry.java:L81-L143`：`observe` 已过滤 `OP_REBIRTH_POS` 与非有限坐标，`advancePose` 在 `!Double.isFinite(spent) || spent > credit` 时仅静默 `return`，无违例累积与回拉反馈。
- `server-source/src/main/java/org/jfzr/protocol/StageCombatCoordinator.java:L326-L363`：`recordMotion` 仅将 `acceptedPosition(now)` 传给 `room.physics.observe`，位移被拒时无权威位置回拉发包与风控联动。
- `server-source/src/main/java/org/jfzr/handler/TownServiceRouter.java:L65-L73`：联机移动包经 `observeMotion` 校验后推进波次位置。
- `server-source/src/main/java/org/jfzr/protocol/LootPositionCodec.java:L21-L48`：7 个位移相关 opcode 的无权威观测解码器。
