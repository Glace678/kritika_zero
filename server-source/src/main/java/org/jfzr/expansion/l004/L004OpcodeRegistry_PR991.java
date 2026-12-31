// 【模块职责】登记 L004 范围 6 条 RankSystem 双哈希 C2S/S2C 与 0x08EA 推送的权威元数据并执行启动期哈希自检。
// 【上游入口与下游输出】供 L004WireCodec_PR991、L004RankRouter_PR991 与 L004KirenosKnightsPush_PR991 只读查表，复用 OpcodeHash 校验。
// 【线程模型与不变量】静态初始化完成后全表只读不可变；0xE727 显式标注与 OpenItemPackageResult 的上下文隔离规则。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更协议号或全名后运行 L004ProtocolWireTest_PR991 核验启动期哈希自检与分流表。

package org.jfzr.expansion.l004;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.protocol.OpcodeHash;

/**
 * Authoritative dual-hash opcode registry for L004 (6 RankSystem C2S/S2C pairs + 0x08EA S2C push).
 *
 * <p>Maps both authoritative {@code opcodes.csv} hashes and legacy offline test aliases without
 * mutating any existing router or schema table.
 */
public final class L004OpcodeRegistry_PR991 {
  // 6 authoritative C2S opcodes from opcodes.csv (hash16(md5(fullname)))
  public static final int C2S_RECEIVE_KIRENOS_REWARD = 0x2359;
  public static final int C2S_GET_WORLD_BOSS_RESULT = 0x1018;
  public static final int C2S_REQUEST_MENTOR_RANK_LIST = 0x1E48;
  public static final int C2S_LIST_WORLD_BOSS_CONTRIBUTION = 0x385F;
  public static final int C2S_REQUEST_GUILD_BOSS_RANK_LIST = 0x6CDA;
  public static final int C2S_REQUEST_GUILD_COMPETITION_RANK_LIST = 0x73E9;

  // 6 legacy alias C2S opcodes from p12_wire_schemas.tsv / RankingPersistenceService
  public static final int LEGACY_C2S_RECEIVE_KIRENOS_REWARD = 0x9914;
  public static final int LEGACY_C2S_GET_WORLD_BOSS_RESULT = 0xB010;
  public static final int LEGACY_C2S_REQUEST_MENTOR_RANK_LIST = 0x7FA3;
  public static final int LEGACY_C2S_LIST_WORLD_BOSS_CONTRIBUTION = 0x8C25;
  public static final int LEGACY_C2S_REQUEST_GUILD_BOSS_RANK_LIST = 0xBFF5;
  public static final int LEGACY_C2S_REQUEST_GUILD_COMPETITION_RANK_LIST = 0x5D80;

  // 6 authoritative S2C opcodes + legacy 0xCF54 + 0x08EA push
  public static final int S2C_RECEIVE_KIRENOS_REWARD = 0xBEA6;
  public static final int S2C_GET_WORLD_BOSS_RESULT = 0xA1D7;
  public static final int S2C_MENTOR_RANK_LIST_RESULT = 0x2152;
  public static final int S2C_LIST_WORLD_BOSS_CONTRIBUTION = 0xE727;
  public static final int LEGACY_S2C_LIST_WORLD_BOSS_CONTRIBUTION = 0xCF54;
  public static final int S2C_GUILD_BOSS_RANK_LIST_RESULT = 0xD532;
  public static final int S2C_GUILD_COMPETITION_RANK_LIST_RESULT = 0xEAA6;
  public static final int S2C_SYNC_KIRENOS_KNIGHTS_INFO = 0x08EA;

  public static final String COLLISION_PARTNER_OPEN_ITEM_PACKAGE_RESULT =
      "Apple::Protocol::FromServer::InventorySystem::OpenItemPackageResult";
  public static final String ISOLATION_RULE_0XE727 =
      "RankSystem::ListWorldBossContribution (0xE727) shares its 16-bit hash with "
          + "InventorySystem::OpenItemPackageResult (0xE727); only emit 0xE727 as a direct "
          + "reply to C2S 0x385F inside RankSystem context, keep legacy C2S 0x8C25 on 0xCF54, "
          + "and never route 0xE727 through InventorySystem package-opening dispatch.";

  public enum ProtocolId {
    RECEIVE_KIRENOS_REWARD,
    GET_WORLD_BOSS_RESULT,
    REQUEST_MENTOR_RANK_LIST,
    LIST_WORLD_BOSS_CONTRIBUTION,
    REQUEST_GUILD_BOSS_RANK_LIST,
    REQUEST_GUILD_COMPETITION_RANK_LIST
  }

  public enum OpcodeSource {
    AUTHORITATIVE,
    LEGACY_ALIAS
  }

  public record ProtocolEntry(
      ProtocolId id,
      String systemName,
      String c2sFullname,
      String s2cFullname,
      int authoritativeC2s,
      int legacyAliasC2s,
      int authoritativeS2c,
      int legacyAliasS2c,
      String s2cCollisionPartner,
      String s2cIsolationRule) {
    public boolean hasS2cCollision() {
      return s2cCollisionPartner != null && !s2cCollisionPartner.isEmpty();
    }

    public int targetS2cFor(OpcodeSource source) {
      return source == OpcodeSource.LEGACY_ALIAS ? legacyAliasS2c : authoritativeS2c;
    }
  }

  public record PushEntry(
      String systemName,
      String s2cFullname,
      int s2cOpcode,
      String fieldSpec) {}

  public record Resolution(
      ProtocolEntry entry,
      OpcodeSource source,
      int incomingC2s,
      int targetS2c) {}

  private static final List<ProtocolEntry> PROTOCOLS = buildProtocols();
  private static final PushEntry KIRENOS_KNIGHTS_PUSH = new PushEntry(
      "ActorSystem",
      "Apple::Protocol::FromServer::ActorSystem::SyncKirenosKnightsInfo",
      S2C_SYNC_KIRENOS_KNIGHTS_INFO,
      "KirenosKnightsLevel|u32|0|0");
  private static final Map<Integer, Resolution> C2S_INDEX = buildC2sIndex(PROTOCOLS);
  private static final Map<ProtocolId, ProtocolEntry> BY_ID = buildById(PROTOCOLS);

  static {
    verifyOpcodeHashes();
  }

  private L004OpcodeRegistry_PR991() {}

  private static List<ProtocolEntry> buildProtocols() {
    return List.of(
        new ProtocolEntry(
            ProtocolId.RECEIVE_KIRENOS_REWARD,
            "RankSystem",
            "Apple::Protocol::ToServer::RankSystem::ReceiveKirenosReward",
            "Apple::Protocol::FromServer::RankSystem::ReceiveKirenosReward",
            C2S_RECEIVE_KIRENOS_REWARD,
            LEGACY_C2S_RECEIVE_KIRENOS_REWARD,
            S2C_RECEIVE_KIRENOS_REWARD,
            S2C_RECEIVE_KIRENOS_REWARD,
            "",
            ""),
        new ProtocolEntry(
            ProtocolId.GET_WORLD_BOSS_RESULT,
            "RankSystem",
            "Apple::Protocol::ToServer::RankSystem::GetWorldBossResult",
            "Apple::Protocol::FromServer::RankSystem::GetWorldBossResult",
            C2S_GET_WORLD_BOSS_RESULT,
            LEGACY_C2S_GET_WORLD_BOSS_RESULT,
            S2C_GET_WORLD_BOSS_RESULT,
            S2C_GET_WORLD_BOSS_RESULT,
            "",
            ""),
        new ProtocolEntry(
            ProtocolId.REQUEST_MENTOR_RANK_LIST,
            "RankSystem",
            "Apple::Protocol::ToServer::RankSystem::RequestMentorRankList",
            "Apple::Protocol::FromServer::RankSystem::MentorRankListResult",
            C2S_REQUEST_MENTOR_RANK_LIST,
            LEGACY_C2S_REQUEST_MENTOR_RANK_LIST,
            S2C_MENTOR_RANK_LIST_RESULT,
            S2C_MENTOR_RANK_LIST_RESULT,
            "",
            ""),
        new ProtocolEntry(
            ProtocolId.LIST_WORLD_BOSS_CONTRIBUTION,
            "RankSystem",
            "Apple::Protocol::ToServer::RankSystem::ListWorldBossContribution",
            "Apple::Protocol::FromServer::RankSystem::ListWorldBossContribution",
            C2S_LIST_WORLD_BOSS_CONTRIBUTION,
            LEGACY_C2S_LIST_WORLD_BOSS_CONTRIBUTION,
            S2C_LIST_WORLD_BOSS_CONTRIBUTION,
            LEGACY_S2C_LIST_WORLD_BOSS_CONTRIBUTION,
            COLLISION_PARTNER_OPEN_ITEM_PACKAGE_RESULT,
            ISOLATION_RULE_0XE727),
        new ProtocolEntry(
            ProtocolId.REQUEST_GUILD_BOSS_RANK_LIST,
            "RankSystem",
            "Apple::Protocol::ToServer::RankSystem::RequestGuildBossRankList",
            "Apple::Protocol::FromServer::RankSystem::GuildBossRankListResult",
            C2S_REQUEST_GUILD_BOSS_RANK_LIST,
            LEGACY_C2S_REQUEST_GUILD_BOSS_RANK_LIST,
            S2C_GUILD_BOSS_RANK_LIST_RESULT,
            S2C_GUILD_BOSS_RANK_LIST_RESULT,
            "",
            ""),
        new ProtocolEntry(
            ProtocolId.REQUEST_GUILD_COMPETITION_RANK_LIST,
            "RankSystem",
            "Apple::Protocol::ToServer::RankSystem::RequestGuildCompetitionRankList",
            "Apple::Protocol::FromServer::RankSystem::GuildCompetitionRankListResult",
            C2S_REQUEST_GUILD_COMPETITION_RANK_LIST,
            LEGACY_C2S_REQUEST_GUILD_COMPETITION_RANK_LIST,
            S2C_GUILD_COMPETITION_RANK_LIST_RESULT,
            S2C_GUILD_COMPETITION_RANK_LIST_RESULT,
            "",
            ""));
  }

  private static Map<Integer, Resolution> buildC2sIndex(List<ProtocolEntry> entries) {
    Map<Integer, Resolution> index = new LinkedHashMap<>();
    for (ProtocolEntry entry : entries) {
      registerUnique(
          index,
          entry.authoritativeC2s(),
          new Resolution(entry, OpcodeSource.AUTHORITATIVE, entry.authoritativeC2s(), entry.authoritativeS2c()));
      registerUnique(
          index,
          entry.legacyAliasC2s(),
          new Resolution(entry, OpcodeSource.LEGACY_ALIAS, entry.legacyAliasC2s(), entry.legacyAliasS2c()));
    }
    return Collections.unmodifiableMap(index);
  }

  private static void registerUnique(
      Map<Integer, Resolution> index, int opcode, Resolution resolution) {
    Resolution previous = index.put(opcode, resolution);
    if (previous != null) {
      throw new IllegalStateException(
          String.format("Duplicate L004 C2S opcode registration: 0x%04X", opcode));
    }
  }

  private static Map<ProtocolId, ProtocolEntry> buildById(List<ProtocolEntry> entries) {
    Map<ProtocolId, ProtocolEntry> map = new LinkedHashMap<>();
    for (ProtocolEntry entry : entries) {
      map.put(entry.id(), entry);
    }
    return Collections.unmodifiableMap(map);
  }

  /**
   * Startup self-check verifying every authoritative C2S/S2C opcode, 0x08EA push, and the 0xE727
   * collision partner against {@link OpcodeHash#of(String)}.
   */
  public static void verifyOpcodeHashes() {
    for (ProtocolEntry entry : PROTOCOLS) {
      assertHashMatches(entry.c2sFullname(), entry.authoritativeC2s());
      assertHashMatches(entry.s2cFullname(), entry.authoritativeS2c());
    }
    assertHashMatches(KIRENOS_KNIGHTS_PUSH.s2cFullname(), KIRENOS_KNIGHTS_PUSH.s2cOpcode());
    assertHashMatches(COLLISION_PARTNER_OPEN_ITEM_PACKAGE_RESULT, S2C_LIST_WORLD_BOSS_CONTRIBUTION);
  }

  private static void assertHashMatches(String fullname, int expectedOpcode) {
    int actual = OpcodeHash.of(fullname);
    if (actual != expectedOpcode) {
      throw new IllegalStateException(
          String.format(
              "OpcodeHash mismatch for %s: expected 0x%04X, computed 0x%04X",
              fullname, expectedOpcode, actual));
    }
  }

  public static boolean supportsC2s(int c2sOpcode) {
    return C2S_INDEX.containsKey(c2sOpcode);
  }

  public static Optional<Resolution> resolveC2s(int c2sOpcode) {
    return Optional.ofNullable(C2S_INDEX.get(c2sOpcode));
  }

  public static ProtocolEntry protocol(ProtocolId id) {
    ProtocolEntry entry = BY_ID.get(id);
    if (entry == null) {
      throw new IllegalArgumentException("Unknown L004 protocol id: " + id);
    }
    return entry;
  }

  public static int resolveS2cOpcode(ProtocolId id, OpcodeSource source) {
    return protocol(id).targetS2cFor(source);
  }

  public static List<ProtocolEntry> allProtocols() {
    return PROTOCOLS;
  }

  public static PushEntry kirenosKnightsSyncPush() {
    return KIRENOS_KNIGHTS_PUSH;
  }
}
