# L004 统一分页钳制器与 5 榜 SQL LIMIT/OFFSET 下推接驳说明

## 1. 模块清单（独占目录）

- `server-source/src/main/java/org/jfzr/expansion/l004/L004PageGuard.java`
  - 不可变 `L004PageRequest(requestedPageIndex, requestedPageSize)` 与 `PageWindow(pageIndex, pageSize, offset, rankStart)`。
  - 常量边界：`DEFAULT_PAGE_SIZE = 10`、`MAX_PAGE_SIZE = 50`、`MAX_ALLOWED_PAGE = 200`。
  - 全程采用 `long` 运算与 `Math.clamp` / `Math.toIntExact`，彻底消除 `Integer.MIN_VALUE`、`-1`、`0`、`Integer.MAX_VALUE` 与 `pageCount = 1_000_000` 引发的慢查询及 `(int) offset + 1` 整数溢出。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004WorldBossRankQuery.java`
  - `0x1018`（世界 Boss 个人榜）：`COUNT(*)` + `L004PageGuard` + `LIMIT ? OFFSET ?` 下推。
  - `0x385F`（世界 Boss 贡献榜 / 公会榜）：`COUNT(DISTINCT guild)` + `L004PageGuard` + 玩家榜与公会榜双路 `LIMIT ? OFFSET ?` 下推，消除全表加载。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004GuildRankQuery.java`
  - `0x6CDA`（公会 Boss 榜）：解析分页体，公会列表 `LIMIT ? OFFSET ?` 下推，本公会成员榜受 `MAX_PAGE_SIZE(50)` 限制。
  - `0x73E9`（公会争霸榜）：解析分页体，公会列表 `LIMIT ? OFFSET ?` 下推；附属战积分查询 `queryScopedGuildWarPoints` 仅以 `WHERE gm.guild_id IN (?, ...)` 批量查询当前页（最多 50 个）与本公会 ID，彻底消除全服 `HashMap` 堆爆破。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004MentorRankQuery.java`
  - `0x1E48`（师徒榜）：完整解析分页体 `(pageIndex, pageCount)`，`COUNT(DISTINCT mentor_id)` + `LIMIT ? OFFSET ?` 下推返回分页列表与本人排名，不再退化为仅返回本人单行。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004RankingRouter.java`
  - 统一分发入口 `L004RankingRouter.supports(opcode)` / `L004RankingRouter.handlePacket(dao, characterId, packet, overrides)`。

## 2. 路由映射与接驳点

在后续合流阶段（非本独立分支修改范围），可在 `RankingPersistenceService.handlePacket(...)` 顶部或对应分支接入 `L004RankingRouter` / 对应查询器：

| L004 路由 | 榜单名称 | 存量对应方法 / 操作码 | 查询器入口 |
| :--- | :--- | :--- | :--- |
| `0x1018` | 世界 Boss 个人榜 | `fillWorldBossIndividualRank` (`0x0547` / `0x1032`) | `L004WorldBossRankQuery.fillIndividualOverrides` |
| `0x385F` | 世界 Boss 贡献/公会榜 | `fillWorldBossContribution` / `fillWorldBossGuildRank` (`0x8C25` / `0x0806`) | `L004WorldBossRankQuery.fillContributionOverrides` |
| `0x6CDA` | 公会 Boss 榜 | `fillGuildBossOverrides` (`0xBFF5`) | `L004GuildRankQuery.fillGuildBossOverrides` |
| `0x73E9` | 公会争霸榜 | `fillGuildCompetitionOverrides` (`0x5D80`) | `L004GuildRankQuery.fillGuildCompetitionOverrides` |
| `0x1E48` | 师徒榜 | `fillMentorRankOverrides` (`0x7FA3` / `0x2671`) | `L004MentorRankQuery.fillMentorRankOverrides` |

示例接驳代码（仅供合流阶段参考，本分支不修改 `RankingPersistenceService.java`）：

```java
if (L004RankingRouter.supports(op)) {
  L004RankingRouter.handlePacket(dao, characterId, packet, overrides);
  return;
}
```

## 3. 内存与复杂度契约

- 所有 5 条榜单单次 SQL 查询返回行数严格满足 `<= MAX_PAGE_SIZE (50)`，最大有效偏移 `<= (200 - 1) * 50 = 9950`，堆分配严格为 `O(pageSize)`。
- 公会争霸榜战积分查询 `warPoints` 集合大小严格 `<= MAX_PAGE_SIZE + 1 (51)`。

## 4. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -cp "server-source/build/classes:app/lib/*" \
  -d /tmp/l004-test-classes server-source/src/test/java/L004PaginationDosDefenseTest.java
java -Xmx512m -cp "/tmp/l004-test-classes:server-source/build/classes:app/lib/*" \
  L004PaginationDosDefenseTest
```
