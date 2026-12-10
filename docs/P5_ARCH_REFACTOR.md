# 《疾风之刃》（Kritika Zero）五期全栈重构报告：核心巨石类模块化拆解与反编译清洗（S01）

- **子代理编号与角色**：`S01`（Arch-Surgeon，架构外科医生）
- **交付日期**：`2026-12-09`
- **基线提交**：`f472934`（`stage 0 verified baseline`）
- **核心目标**：在 **100% 保持全部 public/package 方法签名、嵌套记录类型、SQLite 事务隔离与既有网络帧行为零退化** 的前提下，将三大超千行反编译巨石类（`GameHandler`、`FeatureDb`、`StageCombatState`）及全部拆解子模块严格收敛至 **`<= 420` 行**（最大单文件仅 `382` 行），彻底清零管辖域内 `3,003` 处反编译残留标识符，并为阶段 2 的 `S03`（`P5ProtocolRouter`）与 `S07`（韧性深化引擎）预留无侵入扩展钩子。

## 1. 拆解前后行数对比与全量 26 类明细

### 1.1 三大核心巨石门面压缩对比

| 核心门面类 | 重构前行数 | 重构后行数 | 压缩幅度 | Stage 2 门禁（`<= 420` 行） | 反编译标识符匹配数（前 → 后） |
| :--- | ---: | ---: | ---: | :---: | :---: |
| `org.jfzr.handler.GameHandler` | 1,200 | **174** | -85.5% | 达标（余量 246 行） | `820` → **`0`** |
| `org.jfzr.feature.FeatureDb` | 1,523 | **285** | -81.3% | 达标（余量 135 行） | `1,192` → **`0`** |
| `org.jfzr.protocol.StageCombatState` | 1,166 | **293** | -74.9% | 达标（余量 127 行） | `991` → **`0`** |
| **三大门面合计** | **3,889** | **752** | **-80.7%** | **全部达标** | **`3,003` → `0`** |

### 1.2 S01 独占管辖全量 26 个 Java 源码文件清单（全员 `<= 382` 行）

| 所属子系统 | 仓库相对路径 | 行数 | 反编译残留数 | 核心工程职责 |
| :--- | :--- | ---: | ---: | :--- |
| 网络分发门面 | `server-source/src/main/java/org/jfzr/handler/GameHandler.java` | 174 | 0 | `Stage.GAME` 连接握手、46725 切线票据鉴权、`GameBatch` 批处理封装、`createStageActorPacket(7641)` 静态契约工厂 |
| 声明式路由器 | `server-source/src/main/java/org/jfzr/handler/OpcodeDispatcher.java` | 256 | 0 | 65536 槽位 O(1) 路由表 + 不可变 `Map<Integer, OpcodeRoute>` + 前置/领域拦截链 + `registerExtensionRouter` 扩展钩子 |
| 协议域辅助 | `server-source/src/main/java/org/jfzr/handler/domain/DomainPacketSupport.java` | 71 | 0 | 选定角色反查、`ServerFrameCatalog` 参考帧下发、宽字符串安全读取与新手完成状态推进 |
| 角色生命周期域 | `server-source/src/main/java/org/jfzr/handler/domain/RoleLifecycleDomainHandler.java` | 252 | 0 | 频道切换握手、角色列表/创建/删除/恢复、选角 59..147 突发帧序列、教程上报（`0xD04F`）与加载进度 |
| 城镇与社交域 | `server-source/src/main/java/org/jfzr/handler/domain/TownSocialDomainHandler.java` | 124 | 0 | 铁匠强化、城镇商店、经济系统路由、邮件、城镇移动、公会、聊天广播、任务生命周期与商城上行 |
| 背包与技能域 | `server-source/src/main/java/org/jfzr/handler/domain/InventorySkillDomainHandler.java` | 68 | 0 | 技能学习/重置/快捷栏、装备穿脱与染色、背包删除/整理、礼包开启、消耗品使用、槽位交换、技能施放回蓝同步 |
| 关卡准入加载域 | `server-source/src/main/java/org/jfzr/handler/domain/StageDungeonDomainHandler.java` | 364 | 0 | 首进关卡/城镇路由判定、副本与混沌之塔准入、`StageLoadRequest` 与 `StageLoaded` 加载握手 |
| 场景身份下发器 | `server-source/src/main/java/org/jfzr/handler/domain/StageSceneIdentityPublisher.java` | 183 | 0 | 开局关卡数据下发、角色起始坐标计算、本机 7641 身份帧/装备帧、同屏其他玩家与初始刷怪帧同步 |
| 切图返城结算域 | `server-source/src/main/java/org/jfzr/handler/domain/StageSectorReturnHandler.java` | 226 | 0 | 扇区传送切图（55123）、返城状态清理（37951）、传送门开启与通关翻牌奖励结算（6941/15295） |
| 副本实时战斗域 | `server-source/src/main/java/org/jfzr/handler/domain/DungeonCombatDomainHandler.java` | 211 | 0 | 服务 NPC、祭坛增益、投射物受击结算（`0xA6B8`）、Actor 销毁（`0x8C56`）、动态波次增援、掉落拾取、转职试炼与复活 |
| 特性数据门面 | `server-source/src/main/java/org/jfzr/feature/FeatureDb.java` | 285 | 0 | 保留全部 7 个公开 `record` 与 40+ 历史方法签名的轻量委托门面，并暴露 7 个强类型领域 Store 访问器 |
| 外观染色 Store | `server-source/src/main/java/org/jfzr/feature/store/AppearanceDyeStore.java` | 62 | 0 | 时装实例 `option_choice` 首次锁定、装备隐藏部位偏好、时装可见性与多通道染色事务持久化 |
| 每日活动 Store | `server-source/src/main/java/org/jfzr/feature/store/DailyActivityStore.java` | 201 | 0 | 06:00 营业日时间戳读写、每日免费复活石幂等刷新、复活石优先级扣减与教程弹窗静默名单 |
| 称号收藏 Store | `server-source/src/main/java/org/jfzr/feature/store/TitleCollectionStore.java` | 55 | 0 | 角色 5 槽位称号切换与被动属性汇总、账号级四类收藏图鉴幂等解锁与属性加成聚合 |
| 商城目录 Store | `server-source/src/main/java/org/jfzr/feature/store/CashShopCatalogStore.java` | 310 | 0 | 商城主/子分类检索、推荐与新品分页查询、分类统计与商品 38 列元数据映射 |
| 账号钱包 Store | `server-source/src/main/java/org/jfzr/feature/store/AccountWalletCheckoutStore.java` | 254 | 0 | 点券/绑定点券/金币查询与原子扣减、购买审计日志及单机 `BEGIN IMMEDIATE` 原子点券结账入箱 |
| 消耗品背包 Store | `server-source/src/main/java/org/jfzr/feature/store/ConsumableInventoryStore.java` | 337 | 0 | 消耗品堆叠扣减、背包槽位原子交换、`ItemInfo` 分页缓存与堆叠优先自动入包 |
| 礼包与 VIP Store | `server-source/src/main/java/org/jfzr/feature/store/PackageVipStorageStore.java` | 382 | 0 | 现金保存箱入箱/状态变更/满包回滚提取入包、贵族加速券、VIP 积分段位与角色段位奖励登记 |
| 房间战斗门面 | `server-source/src/main/java/org/jfzr/protocol/StageCombatState.java` | 293 | 0 | 房间级 `synchronized` 线程安全门面，100% 兼容 `CombatHandler` 与 `StageRoom` 契约并暴露 `ToughnessHook` |
| 战斗帧编解码 | `server-source/src/main/java/org/jfzr/protocol/combatstate/CombatWireCodec.java` | 288 | 0 | 小端数值解码、`ChangeHpResult`、`DestroyActors`、`SectorClear`、`EnableWarpGate`、`CreatePopInfoNpc` 帧构造 |
| 刷怪存活推进器 | `server-source/src/main/java/org/jfzr/protocol/combatstate/WaveSpawnAdvanceTracker.java` | 355 | 0 | 怪物序列号与单调 `baseSerial` 分配、7641/27988/63236 刷怪帧采集与敌友分类回填 |
| 波次增援规划器 | `server-source/src/main/java/org/jfzr/protocol/combatstate/WavePopPlanner.java` | 230 | 0 | `0x59CB` 动态波次 SDB 加权随机抽签、内置回退表规划、动态序列号生成与 `0xF8EC` 回执缓存 |
| 受击伤害追踪器 | `server-source/src/main/java/org/jfzr/protocol/combatstate/HitDamageScoreTracker.java` | 311 | 0 | 公式与单机平衡曲线绑定、背击空间几何、技能施放窗口、连击/总伤追踪及 `ToughnessHook` 联动 |
| 出生与扣血结算 | `server-source/src/main/java/org/jfzr/protocol/combatstate/CombatSpawnDamageApplier.java` | 152 | 0 | 刷怪帧原地权威血量/等级回写、混沌之塔楼层倍率注入、韧性注册回调与玩家/怪物权威扣血结算 |
| 通关结算快照器 | `server-source/src/main/java/org/jfzr/protocol/combatstate/StageClearSettlementSnapshot.java` | 258 | 0 | 扇区切换、清场剩余门槛判定、混沌之塔楼层推进、领主死亡追踪与单次通关结算防重快照 |
| 韧性扩展钩子 | `server-source/src/main/java/org/jfzr/protocol/combatstate/ToughnessHook.java` | 49 | 0 | 面向阶段 2 `S07` 的怪物注册、破韧易伤倍率修正、命中削韧通知、领主转阶段与扇区重置钩子接口 |

## 2. 类职责拓扑图（Mermaid）

```mermaid
flowchart TB
  subgraph NetLayer["网络入口与声明式分发层 (org.jfzr.handler)"]
    GH["GameHandler (174L)"] --> OD["OpcodeDispatcher (256L)"]
    OD --> PreChain["前置拦截链 (帧诊断 + P4FeatureRouter + 位移采样)"]
    OD --> ExtHook["ExtensionRouter 扩展钩子 (供阶段 2 S03 P5ProtocolRouter 挂载)"]
    OD --> RLD["domain.RoleLifecycleDomainHandler (252L)"]
    OD --> TSD["domain.TownSocialDomainHandler (124L)"]
    OD --> ISD["domain.InventorySkillDomainHandler (68L)"]
    OD --> SDD["domain.StageDungeonDomainHandler (364L)"]
    OD --> DCD["domain.DungeonCombatDomainHandler (211L)"]
    SDD --> SSIP["domain.StageSceneIdentityPublisher (183L)"]
    SDD --> SSRH["domain.StageSectorReturnHandler (226L)"]
    RLD --> DPS["domain.DomainPacketSupport (71L)"]
    TSD --> DPS
    SDD --> DPS
    SSRH --> DPS
    DCD --> SDD
    SSIP -.->|"调用 createStageActorPacket (7641)"| GH
  end

  subgraph FeatureLayer["特性持久化门面与领域 Store 层 (org.jfzr.feature)"]
    FDB["FeatureDb Facade (285L)"] --> ADS["store.AppearanceDyeStore (62L)"]
    FDB --> DAS["store.DailyActivityStore (201L)"]
    FDB --> TCS["store.TitleCollectionStore (55L)"]
    FDB --> CSCS["store.CashShopCatalogStore (310L)"]
    CSCS --> AWCS["store.AccountWalletCheckoutStore (254L)"]
    FDB --> CIS["store.ConsumableInventoryStore (337L)"]
    FDB --> PVSS["store.PackageVipStorageStore (382L)"]
    PVSS --> CIS
    AWCS --> PVSS
  end

  subgraph CombatLayer["房间战斗状态门面与子模块层 (org.jfzr.protocol)"]
    SCS["StageCombatState Facade (293L)"] --> WSAT["combatstate.WaveSpawnAdvanceTracker (355L)"]
    WSAT --> WPP["combatstate.WavePopPlanner (230L)"]
    SCS --> HDST["combatstate.HitDamageScoreTracker (311L)"]
    HDST --> CSDA["combatstate.CombatSpawnDamageApplier (152L)"]
    SCS --> SCSS["combatstate.StageClearSettlementSnapshot (258L)"]
    SCS --> CWC["combatstate.CombatWireCodec (288L)"]
    HDST --> TH["combatstate.ToughnessHook (49L, 供阶段 2 S07 对接)"]
    CSDA --> TH
    WSAT --> CWC
    WPP --> CWC
    HDST --> CWC
  end
```

## 3. 核心架构设计细节与跨阶段扩展契约

### 3.1 `OpcodeDispatcher` 声明式路由与 `S03` 扩展钩子设计
1. **双层无装箱路由结构**：
   - `OpcodeRoute[] fastRoutes = new OpcodeRoute[65536]` 提供 16 位无符号操作码 O(1) 数组直达寻址，热路径零 `Integer` 装箱开销。
   - `Map<Integer, OpcodeRoute> routeMap` 同步保留构建期按注册顺序生成的不可变映射视图（通过 `dispatcher.routes()` 暴露），当前领域处理器共精确注册 **69 个无冲突操作码**；`OpcodeDispatcher.Builder.route(...)` 在构建期强制校验重复注册，一旦出现操作码冲突立即抛出 `IllegalStateException`。
2. **五段式确定性分发流水线**：
   - **Stage 1 — `preInterceptors`（前置拦截链）**：依次执行 `dumpUplink`、`P4FeatureRouter.handle(...)` 短路拦截，以及非短路型玩家位移采样（`observeMotion`、`VillageReturnSync.notePosition`、`MonsterLootSync.notePosition`）。
   - **Stage 2 — `extensionRouters`（阶段 2 动态扩展钩子）**：基于线程安全 `CopyOnWriteArrayList<ExtensionRouter>`，在 `GameHandler` 与 `OpcodeDispatcher` 上同时提供三参数 `registerExtensionRouter(ExtensionRouter)` 与双参数 `registerExtensionRouter(BiPredicate<Session, Packet>)` 重载，供阶段 2 的 `S03` 直接挂载 `P5ProtocolRouter`。
   - **Stage 3 — `domainInterceptors`（既有组合状态机拦截链）**：严格按原顺序执行城镇经济链与技能/装备动作链。
   - **Stage 4 — `fastRoutes[opcode]`（O(1) 精确路由表）**：直达各业务域处理器方法。
   - **Stage 5 — `fallbackRoute`（未命中兜底）**：尝试 `FeatureHandler.onUplink`，未消费且不在 `ClientUplinkTable.known(opcode)` 名单内则登记 `GameContext.recordUnhandledOpcode`。
3. **静态扫描兼容契约保护（`new Packet(7641,`）**：
   - `GameHandler` 保留 `public static Packet createStageActorPacket(byte[] body) { return new Packet(7641, body); }`，并由 `StageSceneIdentityPublisher.sendIdentityFrame` 调用，确保 `frame_inventory.py` 100% 原样识别 `0x1DD9 StageSystem::CreatePlayer`。

### 3.2 `StageCombatState` 模块化与 `S07` 韧性钩子设计
- **房间级锁一致性**：`StageCombatState` 保持原有 `synchronized` 门面监视器锁，其内部持有的 `WaveSpawnAdvanceTracker`（内聚 `WavePopPlanner`）、`HitDamageScoreTracker`（配合 `CombatSpawnDamageApplier`）、`StageClearSettlementSnapshot` 与 `StageRoom` 1:1 绑定。
- **`ToughnessHook` 扩展点**：在 `org.jfzr.protocol.combatstate.ToughnessHook` 定义了 5 个默认空实现钩子方法（`onNpcRegistered`、`adjustToughnessMultiplier`、`onHitAccepted`、`onBossPhaseTransition`、`onSectorReset`），在 `CombatSpawnDamageApplier.bindSpawn` 与 `HitDamageScoreTracker.onHitReport` / `triggerBossPhase` / `resetForNewSector` 中完整闭环联动，供阶段 2 的 `S07` 无侵入挂载。

## 4. 反编译残留标识符清零与实机回归验证摘要

- **反编译标识符 100% 清零**：三大模块在 `HEAD` 基线中共存在 `3,003` 处反编译局部/参数变量（`GameHandler` 820 处、`FeatureDb` 1,192 处、`StageCombatState` 991 处）；重构并二次收口后的全部 **26 个 `.java` 文件**无论是全文正则扫描还是剥离注释/字符串后的代码体扫描，匹配数均为 **`0`**，且单文件最大行数为 **`382` 行**（严格满足 `<= 420` 行门禁）。
- **实机编译与四大回归实测结果**：
  1. `build.py`：全量源码 `javac --release 21` 编译 0 错误通过并打包 `server.jar`。
  2. `RecoveryRegression`：+15 强化保底与回滚、19 个 Lua 公式注释扫描、Sbox 加解密、并发 `StageRoom` / `StageCombatState` 隔离与 `0xD04F` 教程向量全部 `PASS`。
  3. `Phase4LocalChecks`：`account-option`（`len=84`）、`calc`（`MaxHp=250.0`）、`clock`（`06:00 rollover verified`）、`system-mail`（`idempotent system mail`）四模式全部 `PASS`。
  4. `ToughnessRegression` + Lua 5.1 对拍：`toughness_checks=10420` 通过，`VerifyHit.lua` 240 组向量对拍一致（SHA-256 `f78fbe3caff156184cd01e2aed3ccafcf7c6fa71c31f59ef0918a148abc61ae6`）。
  5. `frame_inventory.py`：`scheduled_rows=744`、`unique_scheduled_opcodes=140`、`route_counts`（含 `"dedicated actor-appearance sender outside the catalog": 1`）及全部 Track 4 指标与 `docs/local-catalog-audit/summary.json` 100% 一致。
