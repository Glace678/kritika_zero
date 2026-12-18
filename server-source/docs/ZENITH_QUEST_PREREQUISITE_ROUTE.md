# 普通主线任务前置回归

仅接受独立冷导出的空玩家 `reviewed-catalog.db`（151,207,936 B，
SHA-256 `8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e`）。
新目录必须为空且与来源完全分离。SQLite 只读复核应用于验证过两次字节摘要的本地副本，
不会查询命令行任意指定的数据库。用同轮编译 JAR、原始只读 Resource，绝不指向正式存档。

```sh
# All variables name absolute paths; place WORK_ROOT away from both input directories.
classes=$(mktemp -d "$WORK_ROOT/quest-proof-classes-XXXXXXXX")
proof=$(mktemp -d "$WORK_ROOT/quest-normal-proof-XXXXXXXX")
tmp=$(mktemp -d "$WORK_ROOT/quest-proof-tmp-XXXXXXXX")
javac -J-Xms256m -J-Xmx768m --release 21 -encoding UTF-8 -cp "$SERVER_JAR:$SERVER_LIBS/*" -d "$classes" \
  server-source/src/test/java/org/jfzr/world/quest/QuestNormalPrerequisiteRegression.java
(cd "$proof"; java -Xms256m -Xmx768m -XX:ActiveProcessorCount=2 "-Djava.io.tmpdir=$tmp" \
  -cp "$classes:$SERVER_JAR:$SERVER_LIBS/*" \
  org.jfzr.world.quest.QuestNormalPrerequisiteRegression "$EMPTY_STATIC_SEED" "$RESOURCE")
```

实验只使用 F_WARRIOR Lv.4 与原始规则：
- 没有历史时，通过正常 0x04B2 请求 008，收到 OR 前置拒绝；
  请求同职业 009_F_WARRIOR，收到必做前置拒绝。
- 预置唯一第二项 Ep01Stage01_001_F_WARRIOR 已完成后，正常接取 Ep01Stage03_008。
  检查 SQLite 为 ACCEPTED，并解出生产 0x1083 下行对应值。
- 关闭并重开数据库，新建嵌入通道，经原 QuestSync.restore 再读 0x1083。
  不发任务提交，不应凭空增加金币、经验、库存物品或完成奖励收据。

本地目录对账仍缺 7 个原版 CN 掉落规则：`DropRules_CN.xml`、`DropRules_BlueSpring_CN.xml`、
`DropRules_Doomdesert_CN.xml`、`DropRules_MaxLevel_CN.xml`、`DropRules_Stage_CN.xml`、
`DropRules_Stage_BlueSpring_CN.xml`、`DropRules_Stage_Doomdesert_CN.xml`。
仅当完整启动确实停在首个已知缺件 DropRules_Doomdesert_CN.xml 时，回归复用真实已提交的任务迁移及所需生产构造，不修改结算表、不生成启动完成标记。
这个隔离途径只验证正常任务分发、数据库和恢复帧，不等同于全启动、真实登录、
加密 TCP、Win11 客户端或结算/领奖，也不覆盖一个原始规则同时含 AND 和 OR 的情况。
