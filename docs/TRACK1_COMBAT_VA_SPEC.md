# Track 1：普通 PvE、难度与重开核验

**审核边界。** 基线 `Glace678/kritika_zero@d078b9ae43367afcfa4d98c9926284869150b008`。本地服务器、独立测试库、合成角色、回环连接；没有连接线上游戏，没有改动或分发客户端、资源包、数据库。以下结论针对这个客户端/资源版本，不是全版本协议声明。下文记录二期基线的普通 PvE 与章节验证；三期新增范围和边界见[技能与塔说明](PHASE3_SKILL_AND_TOWER.md)。

## 一、原生客户端证据

对照 32 位 PE，映像基址 `0x00400000`，`JFZR.exe` SHA-256：
`89c09408c06ae749b5a3cfa353d476869e3c870f6c71744cdabab2e5ad5b2cd9`。
从协议的 MSVC RTTI type descriptor、complete-object locator / vtable，交叉核对编码、解码函数对同一对象成员的访问。这是静态证据，并非 Windows GUI 验收。

**StartStage（0xD20F）。** 类型描述符 VA `0x02E3825C`，虚表 `0x025DC814`，写入器 `0x01649C90`，读取器 `0x0164C9B0`。表中偏移是 C++ 对象内偏移，不是网络包偏移。成员名与本地协议定义、实际成功入图的正常消息比对：

| 成员 | 对象偏移 | 写入器 VA | 运行时含义 |
|---|---:|---:|---|
| stage handle | +0x04 | 0x01649CAE | 当前授权的副本定义 |
| difficulty | +0x08 | 0x01649CC0 | 按该角色已持有的难度许可检查 |
| first entry | +0x0C | 0x01649CD2 | 初次剧情进入，与重开不同 |
| gateName | +0x10 | 0x01649CEA | 原生宽字符串对象；读端证据 0x0164CA0A–0x0164CA15 |
| restart | +0x2C | 0x01649CF7 | 非整数难度别名；读端 0x0164CA1F，正常回环会话实测同场重开 |

**RequestProjectileHit（0xA6B8）。** RTTI `ToServer::ActionSystem::RequestProjectileHit` 的类型描述符 VA 为 `0x02D786E0`。原服务端把上行接触报告当作数值依据的做法不适合作为原生字段命名证据。此实现只用房间内的已知敌我身份作为接触候选，伤害、随机暴击、生命和死亡均由服务端结算；不解释客户端伤害/暴击/背击位。这里不发布可用来伪造数值的 109 字节布局，也不把未证实的技能哈希、动作段号写成确定规约。

## 二、已实现及适用范围

- 普通物理 PvE 取当前角色的服务器面板，按 `GetDamage` 的护甲函数、命中数值浮动、敌我品阶加减伤、`VerifyCriticalRating`、`GetCriticalDamageRate` 与 `GetBackAttackDamageRate` 求解。暴击和背击的**额外部分相加**。加武器攻击力确实改变普通伤害；不是沿用客户端填的伤害值。NPC 攻击玩家使用其真实攻击属性、角色护甲和减伤。
- `NpcCombatStatsResolver` 读 `Npc/NamedNpc`、`NpcStatus.lua`、种族/固定生命覆盖及原 XML 难度配置；扁平 SQL 列只保留部分 map 首项，所以完整种族与个体的攻击/护甲倍率从已由 SQL 选中的原 XML 条目读取。按照原生等级、职业、普通/精英/具名/Boss 品阶解算。已知目标的首个出生包和下发剩余生命使用同一上限；重发不会回满。找不到定义的布景不变成“100 HP 敌人”。旧无表探针的隔离途径不用于实服普通结算。
- 一个副本/扇区独立维护敌人；转换/重开清空上次存活、波次及门状态。相同出生点的重复派发稳定，不同扇区/重开不复用本房间上一批基础怪序号。只有服务端将 HP 扣至零时才给击杀/门/结算；表现层销毁回执不能代替击杀。
- 第 1 章配置的是 `Ep01Stage01/02/03/0A/0B`。前三关只有 `NORMAL`；修复原 WarpGateTable/WaveSpawner 只识别纯数字、排除后缀字母的配置路径；同时修复原读取器遇向量逗号后有空格就漏取/跨门借用朝向的问题。按实际 XML 元素解析整图，不用固定长度的文本窗口。0A/0B 是 43/44 级另两张图，不是 04/05 的别名。没有擅自创建原版不存在的 StageId、许可证、门或 Boss。`ChaosTower_Rank` 有两个 StageInfo 记录，均没有直接关联的 Sector。塔并非没有数据：独立的 `ChaosTowerInfo_CN.xml` 有 21 个候选地图/扇区，全部能匹配到实际配置和种群；三个档位各 20 层，均有首层战斗与奖励配置。
- 对标准 `EpNNStage*` 静态逐图检查：39 张图共 261 个扇区；从每张图的配置起点走其自身双向 WarpGateLink 可抵达全部扇区和标注的 Boss。每个扇区有初始或波次种群条目。独立 Java/Python 逐项比对这 261 个扇区的门位置/方向/半径（452 扇门）及 15 组波次的重复数、池数；教程另验证真实收到波次确认。这是**配置图与读取器审查**，不等于 39 张实际通关。
- 实走范围：原脚本第 1、2 关；专用测试连续走第一章第三关 `Sector01→02→03→04`。多难度选真正开放难度的 `Ep02Stage01`：合法普通许可开始，普通结算授予 `CHALLENGE`，困难通关授予 `MASTER`。两次皆由本次服务端扣血开门、Boss 结算、领取。普通和困难首个同种怪 HP 分别 184、294。同一角色在战斗中及结算后均能原地重开；未实测原生 Windows 客户端 UI 按钮。第一章前三关原配置 `IsRestartable=false`，不要把可处理正常重开报文等同于前端一定显示按钮。

| 原版难度 | 攻击倍率 | HP 倍率 |
|---|---:|---:|
| NORMAL | 0.50 | 0.60 |
| CHALLENGE | 0.80 | 0.96 |
| MASTER | 1.12 | 1.344 |
| HELL | 1.568 | 1.8816 |

## 三、独立对照与复验

需要本地自身持有的运行文件，不从网络下载源码/资产。公式对照在独立 Lua 5.3/5.4 中直接执行原脚本，Java 对照取测试 jar 中实现。固定随机抽样 36 个玩家物理伤害（装备攻击、暴击、背击及叠加）、54 个普通/具名/Boss 敌人攻击玩家的护甲/减伤样本、45 个等级/品阶 NPC 曲线点；另与独立 XML 解析器交叉验证 8 个种族及个体覆写（如 WildHuman 攻 1.15 / 甲 0.9）。原生脚本中由游戏宿主注入但资源未带齐的全局值在测试适配器中明确设为中性；命中脚本只验证已实现的普通暴击分支，不代表模拟了整套碰撞、Buff 或 PvP 系统。

```sh
# 以下变量均指向自有的独立磁盘：WORK、原 SQLite 路径 DB、Resource 根目录 RES。
export TMPDIR="$WORK/tmp"
export PYTHONDONTWRITEBYTECODE=1
export _JAVA_OPTIONS="-Xms256m -Xmx768m -Djava.io.tmpdir=$TMPDIR"
# JDK 21+；只有 JRE 时设置 ECJ_JAR。原始探针 class 版本 69，需 JFZR_PROBE_JAVA 指向 Java 25。
cd server-source
python3 test.py --require-probes --build-dir "$WORK/build" --resource-root "$RES"
for suite in gameplay_e2e concurrency_e2e track1_combat_e2e; do
    python3 "tools/$suite.py" --jar "$WORK/build/server.jar" --db "$DB" \
        --resource-root "$RES" --work-dir "$WORK/$suite-fresh"
done
```

`test.py` 的黄金探针另需要本地测试数据库，按原项目恢复说明准备；不要把正式库放进版本库。原脚本的 `TA` 在原版和修改版均以 1 退出，比较器本身应以 0 退出，18/18 结果相等。所有 E2E 应以 0 退出，并检查 `zero_server_errors`。新套件拒绝复用输出目录、只连接回环。强化验证仅使用实际获得的钱和道具。

## 四、二期基线未完成项（历史记录）

三期已新增按角色验证的施法窗口、位置/朝向与楼层投影，不能把下列二期说明当作当前状态。以[三期实测及未覆盖边界](PHASE3_SKILL_AND_TOWER.md)为准。

1. 实战可信的施法、动作段、坐标与面向；真实技能倍数、现场背击、完整 VerifyHit 碰撞/姿态、元素、特殊状态、Buff、PvP 与全部 GetDamage 分支。`GameHandler` 的 `UseSkill` 现在只有记录，没有权威施法生命周期；当前房间接口也没有已校验的逐目标面向。因此普通适配器不采信客户端标记，不在这些路径发额外伤害。应由这些文件的所有者提供服务端验证后的施法/方位契约再接入。
2. 当前数据不含 `Ep01Stage04..08`。0A/0B 和其余已配表章节仅作完整门图审查，未声称实机逐关通关。塔的独立候选池、三档首层与素材均已核对；`DungeonEntry.authorize` 在进入本路代码之前要求 StageId 自有非空 Sector，当前没有动态路线投影和专用入口，不能把有配置写成已打通。需由入口/会话所有者接入按楼层保存的路线，再验证真实角色闯塔。
3. 现有结算按难度选奖励表并真实下发，额外的 `StageClearBonus` 经验/金币乘数与逐项钱包对账并未实现/核准。应由结算与持久化模块所有者接入同一事务；不能在战斗回调中另发一份奖励。
4. 尚未发布完整命中记录字段表，也没有 Windows 实机的操作、动作或视觉验收。不将局部 Lua 等价、合法服务器报文或图可达性夸大为全原生还原。
