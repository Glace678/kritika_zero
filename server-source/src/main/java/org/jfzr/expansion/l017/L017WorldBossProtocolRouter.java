/* 【模块职责】统一承接世界 Boss 7 条权威协议路由（兼容 3 条历史旧码），收敛冻结排位快照、反划水门控与三通道幂等领奖账本，隔离 L004 0x1018/0x385F。
 * 【上游入口与下游输出】供次日 P12WaveRouter/P4ReadOnlyQueries 挂载；调用 L017WorldBossRankStore/L017IdempotentRewardLedger/L017CatalogGuard/L017WorldBossRankCodec。
 * 【线程模型与不变量】无共享可变状态；空库查询严格只读零建表；0xB3CB/0xE45A 领奖经 L017CatalogGuard 与反划水门控后走 5 秒忙等待三通道账本。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁拦截 0x1018/0x385F；支持 -Djfzr.l017.router=false 一键回滚；改动后运行 L017ProtocolRoutingTest。
 */

package org.jfzr.expansion.l017;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.expansion.l017.L017IdempotentRewardLedger.ClaimResult;
import org.jfzr.expansion.l017.L017IdempotentRewardLedger.RewardChannel;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.GuildRankPage;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.IndividualRankPage;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.jfzr.world.zenithboss.WorldBossService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L017WorldBossProtocolRouter {
  public static final String FLAG_KEY = "jfzr.l017.router";

  // 7 条权威 C2S 操作码（来源：opcodes.csv formula-verified）
  public static final int C2S_GET_INFO = 0xB804;
  public static final int C2S_INDIV_RANK = 0x0547;
  public static final int C2S_GUILD_RANK = 0x0806;
  public static final int C2S_INDIV_MY_RANK = 0x1032;
  public static final int C2S_DAMAGE_REWARD = 0xB3CB;
  public static final int C2S_GET_REWARD = 0xE45A;
  public static final int C2S_REFRESH = 0x1ABF;

  // 3 条历史兼容 C2S 操作码（平滑映射到同一权威处理器）
  public static final int LEGACY_C2S_GET_INFO = WorldBossQueries.INFO;
  public static final int LEGACY_C2S_GET_REWARD = WorldBossQueries.REWARD;
  public static final int LEGACY_C2S_DAMAGE_REWARD = WorldBossQueries.OP_WB_DMG_REWARD;

  // 对应权威 S2C 操作码
  public static final int S2C_GET_INFO = 0xD479;
  public static final int S2C_INDIV_RANK = L017WorldBossRankCodec.S2C_INDIV_RANK;
  public static final int S2C_GUILD_RANK = L017WorldBossRankCodec.S2C_GUILD_RANK;
  public static final int S2C_INDIV_MY_RANK = L017WorldBossRankCodec.S2C_INDIV_MY_RANK;
  public static final int S2C_DAMAGE_REWARD = 0x138C;
  public static final int S2C_GET_REWARD = 0x9ED3;

  // L004 专属操作码边界（本路由器严禁拦截）
  public static final int L004_GET_RESULT = 0x1018;
  public static final int L004_LIST_CONTRIBUTION = 0x385F;

  private static final Set<Integer> AUTHORITATIVE_C2S = Set.of(
      C2S_GET_INFO, C2S_INDIV_RANK, C2S_GUILD_RANK, C2S_INDIV_MY_RANK,
      C2S_DAMAGE_REWARD, C2S_GET_REWARD, C2S_REFRESH);

  private static final Set<Integer> READ_ONLY_QUERY_C2S = Set.of(
      C2S_GET_INFO, LEGACY_C2S_GET_INFO, C2S_GET_REWARD, LEGACY_C2S_GET_REWARD);

  private static final Set<Integer> P12_WAVE_C2S = Set.of(
      C2S_INDIV_RANK, C2S_GUILD_RANK, C2S_INDIV_MY_RANK,
      C2S_DAMAGE_REWARD, LEGACY_C2S_DAMAGE_REWARD, C2S_REFRESH);

  private static final int DEFAULT_PAGE_SIZE = 10;
  private static final int MAX_PAGE_SIZE = 100;
  private static final Logger log = LoggerFactory.getLogger(L017WorldBossProtocolRouter.class);

  public record RouteResult(boolean handled, int canonicalC2sOpcode, List<Packet> outboundPackets) {
    public RouteResult {
      outboundPackets = outboundPackets == null ? List.of() : List.copyOf(outboundPackets);
    }

    public static RouteResult unhandled() {
      return new RouteResult(false, 0, List.of());
    }

    public static RouteResult handled(int canonicalOpcode, Packet packet) {
      return new RouteResult(true, canonicalOpcode, List.of(packet));
    }

    public static RouteResult handled(int canonicalOpcode, List<Packet> packets) {
      return new RouteResult(true, canonicalOpcode, packets);
    }
  }

  private L017WorldBossProtocolRouter() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(FLAG_KEY, "true"));
  }

  /** 将历史兼容操作码归一为 7 条权威 C2S 码；非 L017 协议（含 L004 0x1018/0x385F）返回 -1。 */
  public static int canonicalizeOpcode(int opcode) {
    if (opcode == L004_GET_RESULT || opcode == L004_LIST_CONTRIBUTION) {
      return -1;
    }
    if (opcode == LEGACY_C2S_GET_INFO) {
      return C2S_GET_INFO;
    }
    if (opcode == LEGACY_C2S_GET_REWARD) {
      return C2S_GET_REWARD;
    }
    if (opcode == LEGACY_C2S_DAMAGE_REWARD) {
      return C2S_DAMAGE_REWARD;
    }
    return AUTHORITATIVE_C2S.contains(opcode) ? opcode : -1;
  }

  public static boolean supportsOpcode(int opcode) {
    return canonicalizeOpcode(opcode) >= 0;
  }

  public static boolean supportsReadOnlyQueryOpcode(int opcode) {
    return READ_ONLY_QUERY_C2S.contains(opcode);
  }

  public static boolean supportsP12WaveOpcode(int opcode) {
    return P12_WAVE_C2S.contains(opcode);
  }

  /** 面向 P4ReadOnlyQueries 的次日挂载入口（处理 0xB804/0xC356 与 0xE45A/0x4BB9）。 */
  public static boolean tryHandleReadOnlyQuery(
      GameContext context, Session session, Packet packet) {
    if (!isEnabled() || context == null || session == null || packet == null) {
      return false;
    }
    if (!supportsReadOnlyQueryOpcode(packet.opcode()) || !context.database().solo().enabled()) {
      return false;
    }
    WorldBossCatalog catalog = needsCatalogForReadOnly(packet)
        ? L017CatalogGuard.loadConfiguredCatalog().orElse(null)
        : null;
    RouteResult res = route(context.database(), session.characterId(), packet, catalog, Instant.now());
    return sendOutbound(context, session, res);
  }

  /** 面向 P12WaveRouter 的次日挂载入口（处理 0x0547/0x0806/0x1032/0xB3CB/0x7C2B/0x1ABF）。 */
  public static boolean tryHandleP12(GameContext context, Session session, Packet packet) {
    if (!isEnabled() || context == null || session == null || packet == null) {
      return false;
    }
    if (!supportsP12WaveOpcode(packet.opcode())) {
      return false;
    }
    WorldBossCatalog catalog = L017CatalogGuard.loadConfiguredCatalog().orElse(null);
    RouteResult res = route(
        context.database(), session.characterId(), packet, catalog, Instant.now());
    return sendOutbound(context, session, res);
  }

  /** 统一核心路由入口，供线上挂载与离线回归测试直接驱动。 */
  public static RouteResult route(
      Database db, int characterId, Packet packet, WorldBossCatalog catalog, Instant now) {
    if (!isEnabled() || db == null || packet == null) {
      return RouteResult.unhandled();
    }
    int canonical = canonicalizeOpcode(packet.opcode());
    if (canonical < 0) {
      return RouteResult.unhandled();
    }
    Instant clock = now == null ? Instant.now() : now;
    return switch (canonical) {
      case C2S_GET_INFO -> RouteResult.handled(
          C2S_GET_INFO, WorldBossQueries.infoPacket(db, Math.max(0L, characterId), clock));
      case C2S_GET_REWARD -> handleGetReward(db, characterId, packet, catalog, clock);
      case C2S_INDIV_RANK -> handleIndividualRank(db, packet, clock);
      case C2S_GUILD_RANK -> handleGuildRank(db, packet, clock);
      case C2S_INDIV_MY_RANK -> handleIndividualMyRank(db, characterId, packet, clock);
      case C2S_DAMAGE_REWARD -> handleDamageReward(db, characterId, catalog, clock);
      case C2S_REFRESH -> handleRefresh(db, characterId, clock);
      default -> RouteResult.unhandled();
    };
  }

  private static boolean sendOutbound(GameContext context, Session session, RouteResult res) {
    if (!res.handled()) {
      return false;
    }
    for (Packet out : res.outboundPackets()) {
      context.sendPacket(session, out);
    }
    return true;
  }

  private static RouteResult handleGetReward(
      Database db, int characterId, Packet packet, WorldBossCatalog catalog, Instant now) {
    byte[] body = packet.body();
    if (body != null && body.length > 0 && (body.length > 1 || (body[0] & 0xFF) > 1)) {
      throw new IllegalArgumentException("Invalid WorldBoss IsSync flag");
    }
    if (!isRankClaimRequest(body)) {
      return queryRewardStatus(db, characterId, now);
    }
    return handleRankSettlementClaim(db, characterId, catalog, now);
  }

  private static RouteResult queryRewardStatus(Database db, int characterId, Instant now) {
    try {
      Packet reply = L017WorldBossRankStore.buildRewardStatusPacket(db, Math.max(0L, characterId), now);
      return RouteResult.handled(C2S_GET_REWARD, reply);
    } catch (SQLException failure) {
      log.warn("L017 reward status query failed char={}", characterId, failure);
      return RouteResult.handled(C2S_GET_REWARD, Phase8EconomyCodec.worldBossRewardEmpty());
    }
  }

  private static RouteResult handleRankSettlementClaim(
      Database db, int characterId, WorldBossCatalog catalog, Instant now) {
    try {
      Optional<WorldBossService.BossInstance> opt = L017WorldBossRankStore
          .findTargetInstanceForClaimReadOnly(db, characterId, RewardChannel.RANK_SETTLEMENT, now);
      if (opt.isEmpty()) {
        return RouteResult.handled(C2S_GET_REWARD, Phase8EconomyCodec.worldBossRewardEmpty());
      }
      WorldBossService.BossInstance inst = opt.get();
      long hpEncoded = L017WorldBossRankStore.encodeBossHpU32(inst.currentHp(), inst.maxHp());
      int preErr = precheckClaimError(
          db, inst, characterId, RewardChannel.RANK_SETTLEMENT, catalog, now);
      if (preErr != WorldBossQueries.RESULT_OK) {
        boolean claimed = preErr == WorldBossQueries.ERR_ALREADY_CLAIMED;
        return rewardReply(preErr, hpEncoded, inst.bossLevel(), 0, false, claimed);
      }
      L017EffectiveContributionFilter_PR901 filter =
          L017WorldBossRankStore.buildAntiLeechFilter(inst, L017AntiLeechEligibilityGate.DEFAULT);
      ClaimResult res = L017IdempotentRewardLedger.claimReward(
          db, inst.instanceId(), characterId, RewardChannel.RANK_SETTLEMENT, catalog, filter, now);
      if (res.claimed()) {
        return rewardReply(
            WorldBossQueries.RESULT_OK, hpEncoded, inst.bossLevel(), res.rewardPoints(), false, true);
      }
      int code = res.alreadyClaimed()
          ? WorldBossQueries.ERR_ALREADY_CLAIMED
          : mapClaimErrorCode(res.reason());
      return rewardReply(code, hpEncoded, inst.bossLevel(), 0, false, res.alreadyClaimed());
    } catch (SQLException | IllegalArgumentException failure) {
      log.warn("L017 rank settlement claim failed char={}", characterId, failure);
      return rewardReply(WorldBossQueries.ERR_INTERNAL, 0L, 0, 0, false, false);
    }
  }

  private static RouteResult handleIndividualRank(Database db, Packet packet, Instant now) {
    int requestedPage = readOptionalU32(packet.body(), 0, 1);
    int pageSize = clampPageSize(readOptionalU32(packet.body(), 4, DEFAULT_PAGE_SIZE));
    try {
      Optional<WorldBossService.BossInstance> opt = L017WorldBossRankStore.findLatestReadOnly(db, now);
      if (opt.isEmpty()) {
        return emptyIndividualReply(C2S_INDIV_RANK, S2C_INDIV_RANK, WorldBossQueries.RESULT_OK);
      }
      IndividualRankPage wirePage = L017WorldBossRankStore.queryIndividualPageReadOnly(
          db, opt.get(), requestedPage, pageSize, now);
      return RouteResult.handled(
          C2S_INDIV_RANK, L017WorldBossRankCodec.encodeIndividualRankPacket(S2C_INDIV_RANK, wirePage));
    } catch (SQLException failure) {
      log.warn("L017 individual rank query failed", failure);
      return emptyIndividualReply(C2S_INDIV_RANK, S2C_INDIV_RANK, WorldBossQueries.ERR_INTERNAL);
    }
  }

  private static RouteResult handleGuildRank(Database db, Packet packet, Instant now) {
    int requestedPage = readOptionalU32(packet.body(), 0, 1);
    int pageSize = clampPageSize(readOptionalU32(packet.body(), 4, DEFAULT_PAGE_SIZE));
    try {
      Optional<WorldBossService.BossInstance> opt = L017WorldBossRankStore.findLatestReadOnly(db, now);
      if (opt.isEmpty()) {
        return emptyGuildReply(WorldBossQueries.RESULT_OK);
      }
      GuildRankPage wirePage = L017WorldBossRankStore.queryGuildPageReadOnly(
          db, opt.get(), requestedPage, pageSize, now);
      return RouteResult.handled(
          C2S_GUILD_RANK, L017WorldBossRankCodec.encodeGuildRankPacket(wirePage));
    } catch (SQLException failure) {
      log.warn("L017 guild rank query failed", failure);
      return emptyGuildReply(WorldBossQueries.ERR_INTERNAL);
    }
  }

  private static RouteResult handleIndividualMyRank(
      Database db, int characterId, Packet packet, Instant now) {
    int pageSize = clampPageSize(readOptionalU32(packet.body(), 0, DEFAULT_PAGE_SIZE));
    try {
      Optional<WorldBossService.BossInstance> opt = L017WorldBossRankStore.findLatestReadOnly(db, now);
      if (opt.isEmpty()) {
        return emptyIndividualReply(C2S_INDIV_MY_RANK, S2C_INDIV_MY_RANK, WorldBossQueries.RESULT_OK);
      }
      IndividualRankPage wirePage = L017WorldBossRankStore.queryIndividualMyRankReadOnly(
          db, opt.get(), characterId, pageSize, now);
      return RouteResult.handled(
          C2S_INDIV_MY_RANK,
          L017WorldBossRankCodec.encodeIndividualRankPacket(S2C_INDIV_MY_RANK, wirePage));
    } catch (SQLException failure) {
      log.warn("L017 individual my rank query failed char={}", characterId, failure);
      return emptyIndividualReply(C2S_INDIV_MY_RANK, S2C_INDIV_MY_RANK, WorldBossQueries.ERR_INTERNAL);
    }
  }

  private static RouteResult handleDamageReward(
      Database db, int characterId, WorldBossCatalog catalog, Instant now) {
    if (characterId <= 0) {
      return damageRewardReply(WorldBossQueries.ERR_INVALID_CHARACTER, 0L);
    }
    L017CatalogGuard.ValidationResult baseCheck = L017CatalogGuard.validateCatalog(catalog);
    if (!baseCheck.allowed()) {
      return damageRewardReply(baseCheck.errorCode(), 0L);
    }
    try {
      Optional<WorldBossService.BossInstance> opt = L017WorldBossRankStore
          .findTargetInstanceForClaimReadOnly(db, characterId, RewardChannel.DAMAGE_TIER, now);
      if (opt.isEmpty()) {
        return damageRewardReply(WorldBossQueries.ERR_NOT_FOUND, 0L);
      }
      WorldBossService.BossInstance inst = opt.get();
      long clampedHp = Math.min(inst.currentHp(), 0xFFFF_FFFFL);
      int preErr = precheckClaimError(
          db, inst, characterId, RewardChannel.DAMAGE_TIER, catalog, now);
      if (preErr != WorldBossQueries.RESULT_OK) {
        long replyHp = preErr == WorldBossQueries.ERR_NOT_FINISHED ? clampedHp : 0L;
        return damageRewardReply(preErr, replyHp);
      }
      L017EffectiveContributionFilter_PR901 filter =
          L017WorldBossRankStore.buildAntiLeechFilter(inst, L017AntiLeechEligibilityGate.DEFAULT);
      ClaimResult res = L017IdempotentRewardLedger.claimReward(
          db, inst.instanceId(), characterId, RewardChannel.DAMAGE_TIER, catalog, filter, now);
      if (res.claimed()) {
        return damageRewardReply(WorldBossQueries.RESULT_OK, clampedHp);
      }
      long replyHp = "not_finished".equals(res.reason()) ? clampedHp : 0L;
      return damageRewardReply(mapClaimErrorCode(res.reason()), replyHp);
    } catch (SQLException | IllegalArgumentException failure) {
      log.warn("L017 damage reward claim failed char={}", characterId, failure);
      return damageRewardReply(WorldBossQueries.ERR_INTERNAL, 0L);
    }
  }

  private static int precheckClaimError(
      Database db,
      WorldBossService.BossInstance inst,
      int characterId,
      RewardChannel channel,
      WorldBossCatalog catalog,
      Instant now)
      throws SQLException {
    if (characterId <= 0) {
      return WorldBossQueries.ERR_INVALID_CHARACTER;
    }
    if (!inst.claimableAt(now)) {
      return WorldBossQueries.ERR_NOT_FINISHED;
    }
    if (L017IdempotentRewardLedger.hasClaimed(db, inst.instanceId(), characterId, channel)) {
      return WorldBossQueries.ERR_ALREADY_CLAIMED;
    }
    L017CatalogGuard.ValidationResult tierCheck =
        L017CatalogGuard.validateForBossLevel(catalog, inst.bossLevel());
    if (!tierCheck.allowed()) {
      return tierCheck.errorCode();
    }
    if (L017WorldBossRankStore.isSupersededReadOnly(db, inst, now)) {
      return WorldBossQueries.ERR_WINDOW_SUPERSEDED;
    }
    if (!L017RankSnapshotStore.isFrozen(db, inst.instanceId())) {
      var decision = L017WorldBossRankStore.evaluateCharacterReadOnly(
          db, inst.instanceId(), characterId, L017AntiLeechEligibilityGate.DEFAULT);
      if (!decision.eligible()) {
        return mapClaimErrorCode(decision.reason());
      }
    }
    return WorldBossQueries.RESULT_OK;
  }

  private static RouteResult handleRefresh(Database db, int characterId, Instant now) {
    try {
      if (L017WorldBossRankStore.hasOverdueActiveReadOnly(db, now.getEpochSecond())) {
        WorldBossService.expireOverdue(db, now);
      }
    } catch (SQLException failure) {
      log.warn("L017 refresh lazy expire failed", failure);
    }
    long cid = Math.max(0L, characterId);
    Packet info = WorldBossQueries.infoPacket(db, cid, now);
    Packet reward = buildRefreshRewardPacket(db, cid, now);
    return RouteResult.handled(C2S_REFRESH, List.of(info, reward));
  }

  private static Packet buildRefreshRewardPacket(Database db, long characterId, Instant now) {
    try {
      return L017WorldBossRankStore.buildRewardStatusPacket(db, characterId, now);
    } catch (SQLException failure) {
      log.warn("L017 refresh reward status query failed char={}", characterId, failure);
      return Phase8EconomyCodec.worldBossRewardEmpty();
    }
  }

  private static boolean needsCatalogForReadOnly(Packet packet) {
    return canonicalizeOpcode(packet.opcode()) == C2S_GET_REWARD
        && isRankClaimRequest(packet.body());
  }

  private static boolean isRankClaimRequest(byte[] body) {
    return body != null && body.length == 1 && (body[0] & 0xFF) == 0;
  }

  private static RouteResult rewardReply(
      int result, long bossHpEncoded, int bossLevel, int points, boolean receivable, boolean claimed) {
    return RouteResult.handled(
        C2S_GET_REWARD,
        L017WorldBossRankStore.encodeRewardPacket(
            result, bossHpEncoded, bossLevel, points, receivable, claimed));
  }

  private static RouteResult emptyIndividualReply(int c2sOpcode, int s2cOpcode, int result) {
    IndividualRankPage empty = new IndividualRankPage(result, 0L, 0L, 0L, List.of());
    return RouteResult.handled(
        c2sOpcode, L017WorldBossRankCodec.encodeIndividualRankPacket(s2cOpcode, empty));
  }

  private static RouteResult emptyGuildReply(int result) {
    GuildRankPage empty = new GuildRankPage(result, 0L, 0L, 0L, List.of());
    return RouteResult.handled(C2S_GUILD_RANK, L017WorldBossRankCodec.encodeGuildRankPacket(empty));
  }

  private static RouteResult damageRewardReply(int result, long hp) {
    Packet pkt = new Packet(S2C_DAMAGE_REWARD, new PacketWriter().u32(result).u32(hp).toByteArray());
    return RouteResult.handled(C2S_DAMAGE_REWARD, pkt);
  }

  private static int mapClaimErrorCode(String reason) {
    if (reason == null) {
      return WorldBossQueries.ERR_INTERNAL;
    }
    return switch (reason) {
      case "invalid_character", "invalid_request" -> WorldBossQueries.ERR_INVALID_CHARACTER;
      case "not_found" -> WorldBossQueries.ERR_NOT_FOUND;
      case "not_finished" -> WorldBossQueries.ERR_NOT_FINISHED;
      case "no_contribution", "insufficient_contribution" -> WorldBossQueries.ERR_NO_CONTRIBUTION;
      case "already_claimed" -> WorldBossQueries.ERR_ALREADY_CLAIMED;
      case "inventory_full" -> WorldBossQueries.ERR_INVENTORY_FULL;
      case "window_superseded" -> WorldBossQueries.ERR_WINDOW_SUPERSEDED;
      case "catalog_unavailable", "tier_not_found" -> WorldBossQueries.ERR_CATALOG_UNAVAILABLE;
      default -> WorldBossQueries.ERR_INTERNAL;
    };
  }

  private static int readOptionalU32(byte[] body, int offset, int defaultValue) {
    if (body == null || body.length < offset + 4) {
      return defaultValue;
    }
    PacketReader reader = new PacketReader(body);
    if (offset > 0) {
      reader.bytes(offset);
    }
    long raw = reader.u32();
    if (raw <= 0L) {
      return defaultValue;
    }
    return raw > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) raw;
  }

  private static int clampPageSize(int pageSize) {
    return Math.max(1, Math.min(MAX_PAGE_SIZE, pageSize));
  }
}
