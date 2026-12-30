/* 【模块职责】把世界领主已验查询接到每服资源真值，并保留没有权威活动时的原生空回执。
 * 【上游入口与下游输出】P4 先校验角色所有权及请求形状；这里仅给已关闭的活动视图编码。
 * 【线程模型与不变量】每服资源只读弱缓存，单次后台初始化不阻塞场景频道；无余额、排行或参赛状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不可将静态时间到点视为开赛；不可猜 32 位 BossHp 缩放或发奖结果。
 */

package org.jfzr.world.zenithboss;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.slf4j.LoggerFactory;

public final class WorldBossQueries {
  public static final int INFO = 0xc356;
  public static final int REWARD = 0x4bb9;
  public static final String PUSH_PACKETS_KEY = "zenith.pushPackets";
  private static final long DOTNET_EPOCH_OFFSET_SECONDS = 62_135_596_800L;
  private static final ZoneOffset SERVER_CALENDAR = ZoneOffset.ofHours(8);
  private static final WeakHashMap<GameContext, Source> SOURCES = new WeakHashMap<>();

  private record Source(Path path, FutureTask<Optional<WorldBossCatalog>> read) {}

  public enum Disposition { LOADING, NO_CATALOG, DISABLED, UNSCHEDULED, SCHEDULED_NOT_AUTHORIZED }

  public record ReadView(
      Disposition disposition, Optional<WorldBossCatalog.Window> schedule) {}

  private WorldBossQueries() {}

  public static Packet info(GameContext context) {
    return info(context, 0L);
  }

  public static Packet info(GameContext context, long characterId) {
    if (context == null || context.database() == null) {
      return Phase8EconomyCodec.worldBossInfoEmpty();
    }
    return infoPacket(context.database(), characterId, Instant.now());
  }

  public static Packet reward(GameContext context) {
    return reward(context, 0L);
  }

  public static Packet reward(GameContext context, long characterId) {
    if (context == null || context.database() == null) {
      return Phase8EconomyCodec.worldBossRewardEmpty();
    }
    return rewardPacket(context.database(), characterId, Instant.now());
  }

  public static Packet infoPacket(Database db, long characterId, Instant now) {
    try (Connection conn = db.open()) {
      Optional<WorldBossService.BossInstance> opt = WorldBossService.latestInstance(conn, now);
      if (opt.isEmpty()) {
        return Phase8EconomyCodec.worldBossInfoEmpty();
      }
      WorldBossService.BossInstance inst = opt.get();
      long dealt = WorldBossService.playerDamage(conn, inst.instanceId(), characterId);
      int overcome = "KILLED".equals(inst.status()) ? 1 : 0;
      long startTicks = toDotNetTicks(inst.windowStartEpoch());
      long endTicks = toDotNetTicks(inst.windowEndEpoch());
      return new Packet(
          0xD479,
          new PacketWriter()
              .u32(inst.bossIndex()).u32(inst.bossLevel()).u32(0).u32(0)
              .u64(inst.currentHp()).u64(dealt)
              .fieldTag("FinishPlayer").fieldTag("Apple::WorldBossPlayerData")
              .bytes(RoleListBuilder.wstr(inst.finishPlayerName()))
              .u64(inst.finishGuildId()).u32(inst.finishClassType()).u8(overcome)
              .fieldTag("StartTime").u16(Phase8EconomyCodec.DATETIME_TAG).u64(startTicks)
              .fieldTag("EndTime").u16(Phase8EconomyCodec.DATETIME_TAG).u64(endTicks)
              .toByteArray());
    } catch (SQLException failure) {
      LoggerFactory.getLogger(WorldBossQueries.class).warn("WorldBoss info query failed", failure);
      return Phase8EconomyCodec.worldBossInfoEmpty();
    }
  }

  public static Packet rewardPacket(Database db, long characterId, Instant now) {
    try (Connection conn = db.open()) {
      Optional<WorldBossService.BossInstance> opt = WorldBossService.latestInstance(conn, now);
      if (opt.isEmpty()) {
        return Phase8EconomyCodec.worldBossRewardEmpty();
      }
      WorldBossService.BossInstance inst = opt.get();
      int rank = WorldBossRewards.contributionRank(conn, inst.instanceId(), characterId);
      boolean claimed = WorldBossService.hasClaimed(conn, inst.instanceId(), characterId);
      boolean receivable = inst.claimableAt(now) && rank > 0 && !claimed;
      boolean isFinisher = characterId > 0L && inst.finishCharacterId() == characterId;
      int points = WorldBossRewards.computePoints(rank, isFinisher);
      long bossHpClamped = Math.min(inst.currentHp(), 0xFFFF_FFFFL);
      return new Packet(
          0x9ED3,
          new PacketWriter()
              .u32(0).u32(bossHpClamped).u32(inst.bossLevel()).u32(points)
              .u8(receivable ? 1 : 0).u8(claimed ? 1 : 0)
              .toByteArray());
    } catch (SQLException failure) {
      LoggerFactory.getLogger(WorldBossQueries.class).warn("WorldBoss reward query failed", failure);
      return Phase8EconomyCodec.worldBossRewardEmpty();
    }
  }

  public static WorldBossService.DamageResult recordDamage(
      Database db, long instanceId, long characterId, String name, long guildId, int classType,
      long damage, Instant now) throws SQLException {
    return WorldBossService.recordDamage(db, instanceId, characterId, name, guildId, classType, damage, now);
  }

  public static List<WorldBossService.DamageEntry> leaderboard(Database db, long instanceId, int limit)
      throws SQLException {
    return WorldBossService.leaderboard(db, instanceId, limit);
  }

  public static WorldBossService.RewardClaimResult claimReward(
      Database db, long instanceId, long characterId, WorldBossCatalog catalog, Instant now)
      throws SQLException {
    return WorldBossService.claimReward(db, instanceId, characterId, catalog, now);
  }

  public static Optional<WorldBossService.BossInstance> spawnForWindow(
      Database db, WorldBossCatalog catalog, Instant now, int bossIndex, int bossLevel)
      throws SQLException {
    return WorldBossService.spawnForWindow(db, catalog, now, bossIndex, bossLevel);
  }

  public static boolean supportsRankSystemOpcode(int opcode) {
    return WorldBossRankRoutes.supportsRankSystemOpcode(opcode);
  }

  public static void handleRankSystemPacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    WorldBossRankRoutes.handleRankSystemPacket(dao, characterId, session, packet, overrides);
  }

  public static void handleRefreshWorldBoss(
      P12WaveStateDao dao, int characterId, Session session, Map<String, Object> overrides) {
    WorldBossRankRoutes.handleRefreshWorldBoss(dao, characterId, session, overrides);
  }

  static long toDotNetTicks(long epochSeconds) {
    return (epochSeconds + DOTNET_EPOCH_OFFSET_SECONDS) * 10_000_000L;
  }

  public static ReadView readView(GameContext context, Instant now) {
    var load = find(context);
    if (!load.isDone()) {
      return new ReadView(Disposition.LOADING, Optional.empty());
    }
    if (load.isCancelled()) {
      return new ReadView(Disposition.NO_CATALOG, Optional.empty());
    }
    try {
      return readView(load.get(), now);
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      return new ReadView(Disposition.NO_CATALOG, Optional.empty());
    } catch (ExecutionException failure) {
      throw new IllegalStateException("World boss catalog initialization failed", failure.getCause());
    }
  }

  static ReadView readView(Optional<WorldBossCatalog> source, Instant now) {
    if (source.isEmpty()) {
      return new ReadView(Disposition.NO_CATALOG, Optional.empty());
    }
    if (!source.get().enabled()) {
      return new ReadView(Disposition.DISABLED, Optional.empty());
    }
    var window = source.get().scheduledWindow(now, SERVER_CALENDAR);
    if (window.isEmpty() || !window.get().contains(now)) {
      return new ReadView(Disposition.UNSCHEDULED, window);
    }
    return new ReadView(Disposition.SCHEDULED_NOT_AUTHORIZED, window);
  }

  private static FutureTask<Optional<WorldBossCatalog>> find(GameContext owner) {
    Path path = Path.of(owner.config().effectiveResourceRoot()).toAbsolutePath().normalize();
    synchronized (SOURCES) {
      Source cached = SOURCES.get(owner);
      if (cached == null || !cached.path().equals(path)) {
        cached = new Source(path, new FutureTask<>(() -> read(path)));
        Thread.ofVirtual().name("world-boss-catalog").start(cached.read());
        SOURCES.put(owner, cached);
      }
      return cached.read();
    }
  }

  private static Optional<WorldBossCatalog> read(Path resources) {
    try {
      return WorldBossCatalog.load(resources);
    } catch (IllegalArgumentException invalid) {
      LoggerFactory.getLogger(WorldBossQueries.class)
          .warn("World boss catalog unavailable; preserving native inactive responses: {}", invalid.getMessage());
      return Optional.empty();
    }
  }
}
