# 宝石商任务历史：本机 TCP 恢复回归

本回归只验证 `Jem_Guide_001`：已正常完成且两条持久收据俱在，但历史投影缺失时，恢复原完成记录而不新增奖励。
它使用同一第一方 Launcher、Gateway、Game 和既有正向 QA 客户端，仅运行在 127.0.0.1，使用全新的合成账号与隔离库。
每轮先通过普通游戏入口完成任务并退出首个 JVM。再在刚生成且已关闭的自有测试库中移除一条历史投影；不编辑真实玩家库。
重新启动不同的 JVM，以正常登录和自有角色验证历史、收据与钱包不变，再检查下一条原版任务是否允许接取。

## 输入与命令

在含本回归脚本的候选仓库运行；四种模式都需要独立、未创建的输出路径，目录名以 `owned-transport-` 开头。
冷编译 JAR 必须和 SHA-256、同轮冻结源码及其 `app/lib/` 对应。使用 JDK 21；输出目录父文件系统至少剩 470 MiB。
只使用已授权的原版 Resource 和审核过的 151,207,936 字节零玩家静态种子，SHA-256
`8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e`。
原件只读；具体迁移输入和受限监听组成见 [正常宝石商回归](ZENITH_JEM_TRANSPORT.md)。

```sh
python3 -B server-source/tools/zenith_quest_history_tcp_e2e.py \
  --server-jar "$SERVER_JAR" --server-sha256 "$SERVER_SHA256" \
  --frozen "$FROZEN_SERVER" --java "$JDK21" --asset-root "$ORIGINAL_RESOURCE" \
  --catalog "$APPROVED_EMPTY_PLAYER_CATALOG" \
  --output "$PRIVATE_PARENT/owned-transport-$MODE" --mode "$MODE"
```

- **先跑 `baseline`**：选未应用恢复补丁的冻结树及其 JAR，验证收据存在但后续任务仍拒绝。
- **再跑 `repair`**：选已冷编译的候选树及其 JAR，验证历史与真实收据时间一致，无额外奖励；后续两步正常交付才合法获得一个原版箱子。
- **然后分别跑 `missing-accept` 和 `missing-complete`**：仍用候选树，各自额外移除隔离库的一条已知收据，验证均不恢复、不发奖。
- 正式复验不传 `--candidate-classes`；它只为本地开发叠加编译类。证物不记录成功账号、密码或控制文件。

这是单一恢复机制的私有正反回归；50 项设计不是已执行结果，GV-86 未签收。不是标准 Bootstrap、原客户端、Windows 或完整结算验收。
