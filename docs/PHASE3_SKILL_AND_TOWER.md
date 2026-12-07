# 三期 Track 1：技能、公式与混沌之塔

基线是 `3f2a92796166dda5b103bc8a07f8c73a019f7ccb`。本改动只使用指定的 combat、协议接点、文档与两份测试脚本。SQLite、客户端、资源包、JAR、日志、测试副本均不入库。不改变 `gateway.auto.advance=false`。

## 技能何时生效

1. 已进入副本的存活角色发送 `UseSkill (0xA99E)`。本地 x86 客户端的 RTTI/vtable、写入器和读取器相互印证：`SkillHash, Param, SelectedSkillTabIndex, MaxDt`（VA `0x025EE9BC / 0x014A3E80 / 0x014A4CA0`）。只接受已证实的空关联数组、默认页签和完整长度（可带常规传输尾）；不使用客户端时间或技能伤害值。非空参数/其他页签不猜测含义。
2. 哈希在主动技能 XML 中必须唯一；按当前角色读取 `character_skill.level`。最高等级、段数、耗蓝、冷却及每级成长来自 `SkillDetailInfo`。角色有效 MaxMp 是等级/装备计算的服务端属性；当前 MP 未初始化时只按服务端上限建立初始池，之后保留扣费结果。冷却用单调时钟。接受后发布 `0x221A` 的实际 Mp。未学习、冷却未到、MP 不足、字段不确定不能建立新施法窗口。
3. 每次有效接触消耗一个有时限的段。每段技能系数为 `(AttackPowerRate + (level-1)*AttackPowerRatePerLevel)/100`；投射物数量与配置段数吻合时，再乘对应投射物的 `AttackPowerRate/100`。可读 `Projectile/**` XML；随附运行包只有项目索引，具体项目用同源 SQLite 的 `Projectile` 行按源文件/声明顺序映射。变体数量不唯一时不叠加不确定的投射物倍率。转区时关闭窗口；重开清空施法/冷却与上一局增益。
4. `ActorSystem::Activity (0xBF6A)` 的实际成员是 `Type, Count, DefenderSerial, AttackerSerial`（虚表 `0x02651DC8`，写/读 `0x017FFB40 / 0x017FFBB0`）。它不是位置帧，也不证明技能成功。位置同步只接受当前角色的可解析有限坐标、有界移动距离和新鲜时间。仅在目标有已知配置朝向、玩家处于其后方且朝向目标时给予背击；没有可靠输入（例如未知刷新朝向）则不给加成。普通动作没有被当作可任意覆盖服务器状态的 NPC 朝向接口。

## 公式与边界

`DamageFormulaEngine` 将普通/技能威力接入同一 PvE 计算：物理属性、火/冰/电/暗（含配置中的毒）、相应抗性、品阶增减伤、暴击/背击、霸体和破招修正、受击保护及限时状态叠加。权威基础属性 + 当前房间增益构成当次快照。倍率和随机抽样不取自命中上报。原版暴击与背击加成相加，不把两个完整倍率相乘。

CN 的 `VerifyHitRating` 确实计算命中与回避曲线，但随后以随机数拒绝接触的语句是**注释**。这里保留有效接触通过的原行为，不虚构“随机闪避”。`VerifyHitType` 的不可命中状态/站姿等检查与此分开。动作未还原的霸体/破招时机不根据客户端宣称启用。不是 PvP、所有动画脚本、反伤/流血/固定伤害宿主或全职业所有特殊投射物的完整客户端模拟。

Python 后端从同版本资源解析函数的有限 Lua 语法（算式、条件、循环、局部变量、表/方法调用），独立执行相关原版公式，而不是读取 Java 的输出。宿主适配器固定随机数、PvE 模式和属性。默认优先尝试 Lua 5.4/5.3；Linux 有库时，逐向量先断言 Python 与 C 的结果完全相等，再用绝对容差 `1e-7` 检查 Java。环境变量 `JFZR_FORCE_PYTHON_ORACLE=1` 可演练无动态库路径。解释器有意不通用，遇不认识的执行语法不会默默成功。

## 塔、闸门与发奖

- 同一个逻辑关卡 `ChaosTower_Rank`，许可、最低资格与成功通关记录仍由原入口 DAO 管理。仅支持 `ChaosTowerInfo_CN.xml` 声明的 4、109、1009 三档，各 20 层，NPC 配表等级 75。每局从 21 个候选源扇区读取坐标、对象和门，按会话建立路线；无前往下一层的门的模板不能出现在中途。源舞台只是几何/种群来源，不替换被许可和结算的塔 ID。首层和每次转层均另发原生 ChangeSector 的 `SectorId`、`Position`、`StageHashByParallelMaze` 组成实际模板坐标；不同地图上同名的 Sector02 不再混淆。
- 使用楼层配置的生命、攻击、减伤和真实模板的 PopInfo/波次/权重。先刷当前批；服务端确认整批死亡才刷下一批，无剩余时才开放真实门。不采信客户端销毁、跳层或传入血量作为清层。终层从 `FloorInfos/RewardId → RewardTable` 取实际物品。按 character_id + run_id 用 `BEGIN IMMEDIATE` 一次性准备奖卡与原单机评分记录，异常回滚；章关通用掉落规则不会代替塔奖励。其后继承既有领取、许可证和发包流程：只可选一张卡，重复领取重放同一收据，不再给物品。结算后的快捷服务 NPC 使用投影源扇区的几何。
- 5、10、15、19 层清层后可请求一次配置内随机增益。可以解释的 `Buff_SetStatusDelta` 与 `StatusDeltaInfo/BUFF_LEVEL_ADD` 修改房间的临时属性；未实现宿主的脚本型效果（如定时 HP 回复）不伪造数值。没有另造逐层领取协议。终层原表给出的物品：4 档精华 40，109 档精华 80，1009 档精华 400 加 `Title_ChaosTower_Clear_20` 一件；测试在最后一次选择前后逐项核对真实背包增量。
- 已覆盖的是离线服务端与本地加密原生报文。没有 Windows 图形客户端逐关录像，不宣称原生塔 UI、赛季排行、特殊 UI 选择、所有动作/脚本或三档逐层人工验收。章节回归与配置图核验不等于人工通玩所有 Ep01–Ep06。

## 复验

先对用户提供的三个压缩包执行 `sha256sum -c JFZR_LOCAL_SHA256SUMS.txt`，只在临时目录解压/克隆。采用 Java 25 做原始 class 69 探针；服务端编译目标 Java 21。`JAR` 是新构建的服务端，`DB` 为只读种子，`RES` 为解包后的 Resource；`QA` 是临时目录，每套使用新子目录。

```sh
export JFZR_PROBE_JAVA=/path/to/jdk25/bin/java JFZR_RESOURCE_ROOT="$RES"
python3 server-source/test.py --require-probes
for name in gameplay_e2e concurrency_e2e track1_combat_e2e p3_skill_and_tower_e2e; do
  python3 "server-source/tools/$name.py" --jar "$JAR" --db "$DB" --resource-root "$RES" --work-dir "$QA/$name" || break
done
```

新测试通过两个互不相同的角色走回环加密 TCP：普通接触、学会及升级 `F_HundredKick`、三段/冷却、两笔 MP 扣费、拒绝未清门、跨会话重开、依次合法解锁三个难度、每档逐层打到第 20 层（共 60 层）、每档一次清关/重复领奖收据及背包增量。角色等级/SP 及另一名角色的高攻击测试装备只写在隔离数据库，测试写入用 `BEGIN IMMEDIATE` 并异常回滚；原版楼层有数千万倍 HP，因此测试角色使用该装备压缩耗时，而非修改关卡 HP、跳层、直接设置死亡或直接发奖。测试不代表普通装备玩家的实际耗时。
