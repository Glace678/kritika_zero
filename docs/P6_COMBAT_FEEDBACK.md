# P6：本地单机战斗反馈

基线 `c70093f44c2f696547b593a8533222ebeab098e6`。反馈不改变协议的长度或顺序，不从新客户端字段读取伤害，不更改参考 app/server.jar 或数据库。

- 逐房间快照从 `SingleplayerBalanceProfile` 得到时间、系数和批周期。原版、总开关关闭、phase4 关闭或房间不启用单机策略时均不启动 P6 反馈。兼容原运维开关 `jfzr.toughness.enabled=false`。热加载先验证全部字段，拒绝无效配置；已经存在的房间沿用进入时的一致快照。
- Native TG 的 `TG_Off_ResetTime`/`TG_UnhitableTime`、各等级/难度的原始属性优先；下列后备值不是对原版隐藏常数的声明。
- 房间内按服务器已接纳的一次施法、段数和目标记账。普通攻击和已接受技能各有独立的身份流；接触窗口达到上限时淘汰已退休身份，不重新计算旧接触。普通状态帧通过原来的通道和 Netty 批量刷出，帧体未更改。
- 原表中被击杀 Boss 是新 Boss 的显式波次条件时给后继一次阶段恢复及保护；不猜测同序号 AI 动画阶段和 HP 百分比。单机位置观察同时消耗已有移动预算的水平与垂直分量，但不是导航网格、地面碰撞或可穿墙性证明。
- 资源 `p6-verified-skill-tags.tsv` 可用客户端配套生成器重建：32 个职业动作表、原版 Skill 文件及只读 Projectile/技能说明表。仅 42 个无歧义 CRASH 与 57 个明确 EX 进入服务器；普通/未证实抓取沿用原有计算。自定义数值是单机设计而非原版证据。

单机反馈属性别名前缀 `singleplayer.rebalance.p6.feedback.`：`enabled=true`、`reset-ms=1500`、`immunity-ms=1000`、`publish-ms=50`、`normal-share=.45`、`named-share=.30`、`boss-share=.20`、`crash=2`、`grab=1.4`、`ex=2.5`。可作为 JVM system properties 或通过已有 phase4 profile 文件加载。

执行 `python server-source/test.py --require-probes --resource-root <Resource> --build-dir <临时目录>`，然后 `python server-source/tools/p6_combat_feel_e2e.py --jar <生成的server.jar> --db <只读初始库> --resource-root <Resource> --work-dir <新空目录>`。新测试走加密 loopback 建角、普通通关、主动观察破韧后的计时恢复、结算、回城及重登；不会连入外部游戏服务。原 gameplay_e2e、concurrency_e2e、frame_inventory 另跑。Windows 客户端呈现不是这些检查的结论。

## 二轮核验
- 所有 99 个包内技能 ID 必须能精确读取，42 CRASH、57 EX。真实接受的分类在单机后备量表中使用 FeedbackTuning；原版原生 TG 表已定义的量表仍优先使用原倍率。Java 及 Lua 各自检验两条路径，未更改 Lua 原算法。
- 波次替换使用当前房间权威 NPC ID，不使用 monsterSerials() 的 frame# 诊断串。原 Ep05Stage05/Sector06 XML 的 ZealotLeaderBoss → ZealotDevil 测试使用生产波次解析、真实 SQLite NPC 资料及正常 spawn/death/replacement 方法。前一实体仍活、错误触发和重复调度不重置状态。测试不是在 Windows 实机游玩整个第五章。
