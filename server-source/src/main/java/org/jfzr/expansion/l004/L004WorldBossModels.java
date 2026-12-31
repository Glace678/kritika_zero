/* 【模块职责】定义 L004 世界 Boss 权威历史快照读模型与线协议编解码共享的不可变数据载体。
 * 【上游入口与下游输出】供 L004WorldBossSnapshotStore、L004WorldBossSnapshotReader 与 L004WireCodec 读写传递。
 * 【线程模型与不变量】全部为不可变 Java record，列表在构造期防御拷贝，名次与伤害均为非负确定值。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更字段顺序或类型后同步更新 L004WireCodec 并运行 L004WorldBossSnapshotTest。
 */

package org.jfzr.expansion.l004;

import java.util.List;
import org.jfzr.expansion.l004.L004PageGuard.PageWindow;

public final class L004WorldBossModels {
  private L004WorldBossModels() {}

  public record GuildSnapshotEntry(
      int rank,
      long guildId,
      String guildName,
      int guildLevel,
      long totalDamage,
      int memberCount,
      long firstAchievedAt) {
    public GuildSnapshotEntry {
      guildName = guildName == null ? "" : guildName;
    }
  }

  public record IndividualRankEntry(
      int rank,
      long characterId,
      String playerName,
      int classType,
      long totalDamage,
      long guildId) {
    public IndividualRankEntry {
      playerName = playerName == null ? "" : playerName;
    }
  }

  public record WorldBossResultView(
      long instanceId,
      int bossIndex,
      int bossLevel,
      long hpPercent,
      String finishPlayerName,
      int finishClassType,
      boolean overcome,
      long updateTimeTicks,
      int individualRank,
      long individualTotal,
      long individualDamage,
      int guildRank,
      long guildTotal,
      long guildDamage) {
    public WorldBossResultView {
      finishPlayerName = finishPlayerName == null ? "" : finishPlayerName;
    }

    public static WorldBossResultView empty() {
      return new WorldBossResultView(0L, 0, 0, 0L, "", 0, false, 0L, 0, 0L, 0L, 0, 0L, 0L);
    }
  }

  public record ContributionResponseView(
      int type,
      List<IndividualRankEntry> playerRanks,
      List<GuildSnapshotEntry> guildRanks) {
    public ContributionResponseView {
      playerRanks = playerRanks == null ? List.of() : List.copyOf(playerRanks);
      guildRanks = guildRanks == null ? List.of() : List.copyOf(guildRanks);
    }

    public static ContributionResponseView empty(int type) {
      return new ContributionResponseView(type, List.of(), List.of());
    }
  }

  public record GuildSnapshotPage(
      List<GuildSnapshotEntry> entries,
      PageWindow window,
      long totalCount,
      long totalPages) {
    public GuildSnapshotPage {
      entries = entries == null ? List.of() : List.copyOf(entries);
    }

    public static GuildSnapshotPage empty(int pageSize) {
      return new GuildSnapshotPage(List.of(), L004PageGuard.clampWindow(1, pageSize, 0L), 0L, 0L);
    }
  }

  public record ContributionPageView(
      int type,
      List<IndividualRankEntry> playerRanks,
      PageWindow playerWindow,
      long playerTotalCount,
      long playerTotalPages,
      List<GuildSnapshotEntry> guildRanks,
      PageWindow guildWindow,
      long guildTotalCount,
      long guildTotalPages) {
    public ContributionPageView {
      playerRanks = playerRanks == null ? List.of() : List.copyOf(playerRanks);
      guildRanks = guildRanks == null ? List.of() : List.copyOf(guildRanks);
    }

    public static ContributionPageView empty(int type, int pageSize) {
      PageWindow emptyWindow = L004PageGuard.clampWindow(1, pageSize, 0L);
      return new ContributionPageView(
          type, List.of(), emptyWindow, 0L, 0L, List.of(), emptyWindow, 0L, 0L);
    }

    public ContributionResponseView toResponseView() {
      return new ContributionResponseView(type, playerRanks, guildRanks);
    }
  }
}
