# 原版村庄引导任务交付回归

用同轮编译的 JDK 21 服务端 JAR；与前置测试共用已批准并独立重建的
`reviewed-catalog.db` 静态空库和种子身份校验。仅原始 Resource 只读输入。
以下变量都是绝对路径，工作根应在种子和 Resource 之外。

```sh
classes=$(mktemp -d "$WORK_ROOT/quest-proof-classes-XXXXXXXX")
proof=$(mktemp -d "$WORK_ROOT/quest-normal-proof-XXXXXXXX")
tmp=$(mktemp -d "$WORK_ROOT/quest-proof-tmp-XXXXXXXX")
tests=server-source/src/test/java/org/jfzr/world/quest
javac -J-Xms256m -J-Xmx768m --release 21 -encoding UTF-8 -cp "$SERVER_JAR:$SERVER_LIBS/*" \
  -d "$classes" "$tests/QuestNormalPrerequisiteRegression.java" "$tests/QuestVillageHandoffRegression.java"
(cd "$proof"; java -Xms256m -Xmx768m -XX:ActiveProcessorCount=2 "-Djava.io.tmpdir=$tmp" \
  -cp "$classes:$SERVER_JAR:$SERVER_LIBS/*" \
  org.jfzr.world.quest.QuestVillageHandoffRegression "$EMPTY_STATIC_SEED" "$RESOURCE")
```

- 采用 `Information_023_Uh`：5 级、Yaboka 发布、Cliff 交付。
  两名 NPC 由 `Ep02Village01/Sector01` 的真实 FixedNpc 目录下发；回归不手工注册 NPC。
  该原版引导任务没有杀怪、清图、道具、前置任务或职业门槛，不预置任务历史、不模拟目标完成。
- 先正常提交两次：NPC 未加载时返回 20，已加载但任务未接时返回 3。
  正常经 `0x04B2` 接取，再向此村庄的任务 NPC 提交 `0x0138`。
- 查原始等级奖励与实际档位。在该样本上是 840×3 XP、163 金币，无物品。
  核对角色余额、一条 XP 日志及一笔交付收据。重复提交拒绝、奖励不增加。
  关闭并重开隔离数据库，再从正常任务恢复入口读到 `0x150D` 历史帧。
- 真实整机启动仍因原版 CN 结算文件缺失阻塞。仅在前置回归已记录的同一隔离边界内
  复用真实任务迁移、会话与启动器经验迁移，未修改任何结算表或伪造启动完成标记。
  不声称走通完整登录 TCP、真实客户端 UI、实际过图或 Ep01Stage03_008 的战斗要求。
