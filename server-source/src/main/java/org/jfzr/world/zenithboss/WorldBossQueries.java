/* 【模块职责】把世界领主已验查询接到每服资源真值，并保留没有权威活动时的原生空回执。
 * 【上游入口与下游输出】P4 先校验角色所有权及请求形状；这里仅给已关闭的活动视图编码。
 * 【线程模型与不变量】每服资源只读弱缓存，单次后台初始化不阻塞场景频道；无余额、排行或参赛状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不可将静态时间到点视为开赛；不可猜 32 位 BossHp 缩放或发奖结果。
 */

package org.jfzr.world.zenithboss;

import io.netty.channel.Channel;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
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
  public static final int OP_WB_INDIV_RANK = 0x0547;
  public static final int OP_WB_GUILD_RANK = 0x0806;
  public static final int OP_WB_INDIV_MY = 0x1032;
  public static final int OP_WB_DMG_REWARD = 0x7C2B;
  public static final int OP_WB_CONTRIB = 0x8C25;
  public static final int OP_WB_RESULT = 0xB010;
  public static final Set<Integer> RANK_SYSTEM_OPCODES = Set.of(
      OP_WB_INDIV_RANK, OP_WB_GUILD_RANK, OP_WB_INDIV_MY,
      OP_WB_DMG_REWARD, OP_WB_CONTRIB, OP_WB_RESULT);
  public static final int RESULT_OK = 0;
  public static final int ERR_INVALID_CHARACTER = 1;
  public static final int ERR_NOT_FOUND = 2;
  public static final int ERR_NOT_FINISHED = 3;
  public static final int ERR_NO_CONTRIBUTION = 4;
  public static final int ERR_ALREADY_CLAIMED = 5;
  public static final int ERR_INVENTORY_FULL = 6;
  public static final int ERR_WINDOW_SUPERSEDED = 7;
  public static final int ERR_CATALOG_UNAVAILABLE = 8;
  public static final int ERR_INTERNAL = 9;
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
      Optional<WorldBossService.BossInstance> opt =
          WorldBossService.latestUnclaimedRewardInstance(conn, characterId, now);
      if (opt.isEmpty()) {
        opt = WorldBossService.latestInstance(conn, now);
      }
      if (opt.isEmpty()) {
        return Phase8EconomyCodec.worldBossRewardEmpty();
      }
      WorldBossService.BossInstance inst = opt.get();
      int rank = WorldBossRewards.contributionRank(conn, inst.instanceId(), characterId);
      boolean claimed = WorldBossService.hasClaimed(conn, inst.instanceId(), characterId);
      boolean receivable =
          inst.claimableAt(now)
              && !WorldBossRewards.isSuperseded(conn, inst, now)
              && rank > 0
              && !claimed;
      boolean isFinisher = characterId > 0L && inst.finishCharacterId() == characterId;
      int points = WorldBossRewards.computePoints(rank, isFinisher);
      long bossHpEncoded = encodeBossHpU32(inst.currentHp(), inst.maxHp());
      return new Packet(
          0x9ED3,
          new PacketWriter()
              .u32(0).u32(bossHpEncoded).u32(inst.bossLevel()).u32(points)
              .u8(receivable ? 1 : 0).u8(claimed ? 1 : 0)
              .toByteArray());
    } catch (SQLException failure) {
      LoggerFactory.getLogger(WorldBossQueries.class).warn("WorldBoss reward query failed", failure);
      return Phase8EconomyCodec.worldBossRewardEmpty();
    }
  }

  static long encodeBossHpU32(long currentHp, long maxHp) {
    if (currentHp <= 0L || maxHp <= 0L) {
      return 0L;
    }
    if (currentHp >= maxHp) {
      return 10_000L;
    }
    long scaled = (long) (((double) currentHp * 10_000.0) / maxHp);
    return Math.max(1L, Math.min(9_999L, scaled));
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

  /**
   * Handles {@code RaidSystem::RefreshWorldBoss (0x1ABF)}: lazily expires overdue active instances
   * without touching empty databases, populates refresh snapshot overrides, and pushes {@code 0xD479}
   * and {@code 0x9ED3} frames onto active Netty sessions.
   */
  public static void refreshWorldBoss(
      P12WaveStateDao dao, int characterId, Session session,
      Map<String, Object> overrides, Instant now) {
    if (dao == null || overrides == null) {
      return;
    }
    Instant clock = now == null ? Instant.now() : now;
    Database db = dao.database();
    Optional<WorldBossService.BossInstance> opt = loadLatestWithLazyExpire(db, clock);
    if (opt.isEmpty()) {
      overrides.put("Result", RESULT_OK);
      overrides.put("BossIndex", 0);
      overrides.put("BossLevel", 0);
      overrides.put("Hp", 0L);
      overrides.put("RemainingSeconds", 0L);
      overrides.put("WindowStatus", "INACTIVE");
    } else {
      WorldBossService.BossInstance inst = opt.get();
      String effective = inst.effectiveStatus(clock);
      long remaining = "ACTIVE".equals(effective)
          ? Math.max(0L, inst.windowEndEpoch() - clock.getEpochSecond())
          : 0L;
      overrides.put("Result", RESULT_OK);
      overrides.put("BossIndex", inst.bossIndex());
      overrides.put("BossLevel", inst.bossLevel());
      overrides.put("Hp", inst.currentHp());
      overrides.put("RemainingSeconds", remaining);
      overrides.put("WindowStatus", effective);
    }
    Packet infoPkt = infoPacket(db, characterId, clock);
    Packet rewardPkt = rewardPacket(db, characterId, clock);
    pushRefreshFrames(session, infoPkt, rewardPkt);
  }

  public static void handleRefreshWorldBoss(
      P12WaveStateDao dao, int characterId, Session session, Map<String, Object> overrides) {
    WorldBossRankRoutes.handleRefreshWorldBoss(dao, characterId, session, overrides);
  }

  public static boolean supportsRankSystemOpcode(int opcode) {
    return RANK_SYSTEM_OPCODES.contains(opcode);
  }

  public static void handleRankSystemPacket(
      P12WaveStateDao dao, int characterId, Session session,
      Packet packet, Map<String, Object> overrides) {
    WorldBossRankRoutes.handleRankSystemPacket(dao, characterId, session, packet, overrides);
  }

  public static void handleRankSystemPacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides, WorldBossCatalog catalog, Instant now) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    Instant clock = now == null ? Instant.now() : now;
    int op = packet.opcode();
    if (op == OP_WB_INDIV_RANK) {
      WorldBossRankAssembly.fillIndividualRankPage(dao.database(), packet, overrides, clock);
    } else if (op == OP_WB_GUILD_RANK) {
      WorldBossRankAssembly.fillGuildRankPage(dao.database(), packet, overrides, clock);
    } else if (op == OP_WB_INDIV_MY) {
      WorldBossRankAssembly.fillIndividualMyRank(dao.database(), characterId, overrides, clock);
    } else if (op == OP_WB_DMG_REWARD) {
      WorldBossRankAssembly.fillDamageRewardClaim(
          dao.database(), characterId, overrides, catalog, clock);
    } else if (op == OP_WB_CONTRIB) {
      WorldBossRankAssembly.fillContributionList(packet, overrides);
    } else if (op == OP_WB_RESULT) {
      WorldBossRankAssembly.fillWorldBossResult(dao.database(), characterId, overrides, clock);
    }
  }

  private static Optional<WorldBossService.BossInstance> loadLatestWithLazyExpire(
      Database db, Instant now) {
    try {
      boolean needsExpire;
      try (Connection conn = db.open()) {
        if (!WorldBossService.hasSchema(conn)) {
          return Optional.empty();
        }
        needsExpire = WorldBossService.hasOverdueActive(conn, now.getEpochSecond());
      }
      if (needsExpire) {
        WorldBossService.expireOverdue(db, now);
      }
      try (Connection conn = db.open()) {
        return WorldBossService.latestInstance(conn, now);
      }
    } catch (SQLException failure) {
      LoggerFactory.getLogger(WorldBossQueries.class).warn("WorldBoss refresh failed", failure);
      return Optional.empty();
    }
  }

  private static void pushRefreshFrames(Session session, Packet infoPkt, Packet rewardPkt) {
    if (session == null || session.channel() == null || !session.channel().isActive()) {
      return;
    }
    Channel channel = session.channel();
    Runnable task = () -> {
      if (!channel.isActive()) {
        return;
      }
      writeFrameOnLoop(session, channel, infoPkt);
      writeFrameOnLoop(session, channel, rewardPkt);
    };
    if (channel.eventLoop().inEventLoop()) {
      task.run();
    } else {
      channel.eventLoop().execute(task);
    }
  }

  private static void writeFrameOnLoop(Session session, Channel channel, Packet pkt) {
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, pkt.opcode(), pkt.body());
    if (session.cryptEnabled()) {
      session.enc().encodeInPlace(
          frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
    }
    session.countTx(frame.length);
    session.countTxFrame();
    WriteBatchScope.write(channel, frame);
  }

  private static WorldBossCatalog loadDefaultCatalog() {
    Path root = Path.of(System.getProperty("jfzr.resourceRoot", "resource-minimal"))
        .toAbsolutePath().normalize();
    return read(root).orElse(null);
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
