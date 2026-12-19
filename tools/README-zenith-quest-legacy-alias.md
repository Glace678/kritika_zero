# GV-86：刺客觉醒任务旧目标类型的有限恢复

原始 Quest_CN.xml 与审定空玩家静态库在 Overcome_004_ASSASSIN_Ca 的目标上一致：
Ep04Stage0C 的一号敌人为普通 ID，Ep04Stage0D 的二号敌人使用旧式 Id 拼写。
两者是 HELL 场景的任务专属 NPC，分别由原定义的 Sector07、Sector08 创建。

已知缺陷：过去存档保留 Id 行时，原加载器会把它视为不可信旧记录；
即使记录尚未计入任何击杀、位置和次数与当前国服真值一致，也不能靠重新登录修复。
改动只在正常登录恢复的同一事务内，把对应的未推进 ID 元数据移到标准拼写。
必须来自同一份精确原版任务规则、当前仍 ACCEPTED、要求与余量同为 1、关卡精确匹配，
并且没有重复标准行、完成历史或完成流水。不重写进度，不补发任务信物或其他奖励。

正式 QuestSync.restore 和 QuestSync.drainDeaths 的局部合成会话验证：未修版红，
候选 3 个独立 JVM 绿。低难度、错误关卡的击杀不计数；正确的两个 HELL 基础目标均计数。
同一隔离库重登仍保存修复后的目标信息，其他四类旧记录原样保留。
不启动公共监听，不以嵌入测试代替登录协议或真正客户端流程。
这是一种可证的历史残损形状，不等于 GV-86 的 50 种覆盖、2ms 指标、觉醒领奖或整个圣柱 XV。

复跑：只用核准的零玩家静态库，运行 tools/quest_legacy_alias_sources.py，
参数依次为 Resource/Common/Database、审定种子与全新输出目录。
用 JDK 21 对冻结服务端 JAR 和 app/lib 编译 QuestLegacyAliasRepairRegression；
执行类 org.jfzr.data.QuestLegacyAliasRepairRegression 的三个参数为输出的 owned-static.db、
第二个全新隔离空目录、仓内 resource-minimal。仅接受已复验的 148KiB 投影摘要。
