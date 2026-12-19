# 宝石商三段支线：本机 TCP 回归

这项回归验证一条范围明确的原版支线。它以真实 127.0.0.1 TCP 运行第一方 Launcher、世界状态、Gateway 和 Game 监听，使用既有 QA 客户端按正常入口访问。它不是标准 Bootstrap、原客户端、真实玩家库、Win11 或完整 GV-71 的验收。

## 复跑

在候选服务端仓根目录执行，所有路径均须是绝对路径：

```sh
python3 -B server-source/tools/zenith_jem_transport_e2e.py \
  --server-jar "$SERVER_JAR" --server-sha256 "$SERVER_SHA256" \
  --frozen "$FROZEN_SERVER" --java "$JDK21" --asset-root "$ORIGINAL_RESOURCE" \
  --catalog "$APPROVED_EMPTY_PLAYER_CATALOG" \
  --output "$PRIVATE_PARENT/owned-transport-qa"
```

- 冷编译服务端 JAR 和 SHA 必须匹配；冻结树需要同轮的 `app/lib/`、正常 `config.properties` 与现有 `server-source/tools/` QA 客户端。JDK 21，堆内存 256–768MiB。
- `--catalog` 只接受已审定、没有玩家记录的 151,207,936 字节静态 SQLite（SHA-256 `8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e`）。已验证的小型投影从该库只读重建：H96 原始任务图与村庄演员，加 `ChannelPropertyInfo.xml` 的唯一 `Type1`。最终投影 SHA-256 `07c75e86cd446d5a4bec749db63c6d0fc9768a023f4bd88c53969e94f0872b76`。
- `--asset-root` 是原版 Resource；只读使用 Quest_CN、QuestSetting、QuestRewardByLevel、登录迁移的 EventInfo、PeriodEventInfo、EventNoticeInfo、PopStageInfo、NpcRenderInfo，以及 InputCommand 与已有角色/村庄初始化所需原件。完整掉落结算的 `Item/CategoryDropInfo_CN.xml` 不在这条作用域内，不替换、不放宽，不启动标准 Bootstrap。输入原件或必要第一方迁移缺失仍失败。
- `--output` 必须是全新隔离目录，前缀 `owned-transport-`，父目录至少剩 470MiB。创建四个互异的本机端口；发生端口争用直接失败。服务结束后移除生成的控制凭据，成功后只保留本地可追溯诊断、最后的数据库摘要与可重建静态证明；不要分发隔离玩家库、原版资源、临时账号、口令、会话或票据。

## 正常玩家乐观路径

1. 正式 Launcher API 注册合成账号，密码登录后签发该账号的一次性普通本机启动凭据。既有正向 QA 驱动经 Gateway 正常进入 Game 并创建/选择自己的角色；不修改认证、消息加密或角色归属。
2. 仅在隔离存档配置已完成教程、身处第二村和 Lv13 的起点；不假装从 Lv1 升级。正常进村顺序触发真实 `Gem_Vending` 演员注册。提前接取第 2、3 步按原前置拒绝。
3. 按 `Jem_Guide_001 → 002 → 003` 接取并交付。只在第 2 步获得一个 `Box_Jewel_StageReward_Lv1`，落在角色消耗品栏；钱包和经验保持原始 Level=1 奖励曲线的零变化。
4. 重复交付被拒；同进程正常重登，再完全退出 JVM 并校验封闭数据库，换一 JVM 启动并使用新签发票据重登，持久化仍恰好三条完成和一个箱子。

代码中不会加入原版 XML、派生库或捕获数据，不覆盖现有分支。此回归只证明一条有限 TCP 正常玩家业务路径。
