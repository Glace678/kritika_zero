/* 【模块职责】登记 L004 6 条冷门 RankSystem 双哈希协议与 0x08EA 推送元数据，并执行启动期 OpcodeHash 自检。
 * 【上游入口与下游输出】L004RankRouter_PR984 与 L004WireCodec_PR984 查表解析 C2S/S2C 路由与 0xE727 冲突隔离规则。
 * 【线程模型与不变量】静态初始化期完成全部 6+1 协议哈希校验并构建只读 O(1) 查找表，运行期无可变状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止改写 OpcodeHash 算法或既有 opcodes.csv 映射；修改后运行 L004ProtocolWireTest。
 */

package org.jfzr.expansion.l004;

import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.protocol.OpcodeHash;

public final class L004OpcodeRegistry {
  public static final int C2S_RECEIVE_KIRENOS_REWARD = 0x2359;
  public static final int C2S_GET_WORLD_BOSS_RESULT = 0x1018;
  public static final int C2S_REQUEST_MENTOR_RANK_LIST = 0x1E48;
  public static final int C2S_LIST_WORLD_BOSS_CONTRIBUTION = 0x385F;
  public static final int C2S_REQUEST_GUILD_BOSS_RANK_LIST = 0x6CDA;
  public static final int C2S_REQUEST_GUILD_COMPETITION_RANK_LIST = 0x73E9;

  public static final int LEGACY_C2S_RECEIVE_KIRENOS_REWARD = 0x9914;
  public static final int LEGACY_C2S_GET_WORLD_BOSS_RESULT = 0xB010;
  public static final int LEGACY_C2S_REQUEST_MENTOR_RANK_LIST = 0x7FA3;
  public static final int LEGACY_C2S_LIST_WORLD_BOSS_CONTRIBUTION = 0x8C25;
  public static final int LEGACY_C2S_REQUEST_GUILD_BOSS_RANK_LIST = 0xBFF5;
  public static final int LEGACY_C2S_REQUEST_GUILD_COMPETITION_RANK_LIST = 0x5D80;

  public static final int S2C_RECEIVE_KIRENOS_REWARD = 0xBEA6;
  public static final int S2C_GET_WORLD_BOSS_RESULT = 0xA1D7;
  public static final int S2C_MENTOR_RANK_LIST_RESULT = 0x2152;
  public static final int S2C_LIST_WORLD_BOSS_CONTRIBUTION_CANONICAL = 0xE727;
  public static final int S2C_LIST_WORLD_BOSS_CONTRIBUTION_LEGACY = 0xCF54;
  public static final int S2C_GUILD_BOSS_RANK_LIST_RESULT = 0xD532;
  public static final int S2C_GUILD_COMPETITION_RANK_LIST_RESULT = 0xEAA6;
  public static final int S2C_SYNC_KIRENOS_KNIGHTS_INFO = 0x08EA;

  public static final String FULL_S2C_OPEN_ITEM_PACKAGE_RESULT =
      "Apple::Protocol::FromServer::InventorySystem::OpenItemPackageResult";
  public static final String FULL_S2C_SYNC_KIRENOS_KNIGHTS_INFO =
      "Apple::Protocol::FromServer::ActorSystem::SyncKirenosKnightsInfo";

  public enum RouteId {
    RECEIVE_KIRENOS_REWARD,
    GET_WORLD_BOSS_RESULT,
    REQUEST_MENTOR_RANK_LIST,
    LIST_WORLD_BOSS_CONTRIBUTION,
    REQUEST_GUILD_BOSS_RANK_LIST,
    REQUEST_GUILD_COMPETITION_RANK_LIST
  }

  public record CollisionIsolationRule(
      int sharedS2cOpcode,
      String ownerFullName,
      String conflictingFullName,
      int allowedCanonicalC2sOpcode,
      int legacyFallbackS2cOpcode,
      String isolationPolicy) {}

  public record RouteMetadata(
      RouteId routeId,
      int canonicalC2sOpcode,
      int legacyC2sOpcode,
      String c2sFullName,
      int canonicalS2cOpcode,
      int legacyS2cOpcode,
      String s2cFullName,
      CollisionIsolationRule collisionIsolation) {
    public boolean matchesC2s(int opcode) {
      return opcode == this.canonicalC2sOpcode || opcode == this.legacyC2sOpcode;
    }

    public int resolveReplyS2cOpcode(int incomingC2sOpcode) {
      if (incomingC2sOpcode == this.canonicalC2sOpcode) {
        return this.canonicalS2cOpcode;
      }
      if (incomingC2sOpcode == this.legacyC2sOpcode) {
        return this.legacyS2cOpcode;
      }
      throw new IllegalArgumentException(
          "Opcode 0x" + Integer.toHexString(incomingC2sOpcode) + " does not belong to " + routeId);
    }
  }

  public record S2cPushMetadata(
      int s2cOpcode, String fullName, String triggerContext, String fieldSpec) {}

  public static final CollisionIsolationRule E727_ISOLATION_RULE =
      new CollisionIsolationRule(
          S2C_LIST_WORLD_BOSS_CONTRIBUTION_CANONICAL,
          "Apple::Protocol::FromServer::RankSystem::ListWorldBossContribution",
          FULL_S2C_OPEN_ITEM_PACKAGE_RESULT,
          C2S_LIST_WORLD_BOSS_CONTRIBUTION,
          S2C_LIST_WORLD_BOSS_CONTRIBUTION_LEGACY,
          "仅允许在响应 C2S 0x385F (RankSystem::ListWorldBossContribution) 时经 L004 独立发包路径输出 0xE727；"
              + "历史别名 0x8C25 保留 0xCF54；严禁与 InventorySystem::OpenItemPackageResult 共用发包或编解码通道。");

  public static final S2cPushMetadata SYNC_KIRENOS_KNIGHTS_PUSH =
      new S2cPushMetadata(
          S2C_SYNC_KIRENOS_KNIGHTS_INFO,
          FULL_S2C_SYNC_KIRENOS_KNIGHTS_INFO,
          "ReceiveKirenosReward (0x2359/0x9914) Result==0 后置推送",
          "KirenosKnightsLevel|u32|0|0");

  private static final List<RouteMetadata> ALL_ROUTES = buildRoutes();
  private static final Map<RouteId, RouteMetadata> BY_ID = buildById(ALL_ROUTES);
  private static final Map<Integer, RouteMetadata> BY_C2S = buildByC2s(ALL_ROUTES);

  static {
    verifyStartupHashes();
  }

  private L004OpcodeRegistry() {}

  public static List<RouteMetadata> allRoutes() {
    return ALL_ROUTES;
  }

  public static RouteMetadata byId(RouteId routeId) {
    return routeId == null ? null : BY_ID.get(routeId);
  }

  public static RouteMetadata resolveC2s(int c2sOpcode) {
    return BY_C2S.get(c2sOpcode);
  }

  public static boolean supportsC2s(int c2sOpcode) {
    return BY_C2S.containsKey(c2sOpcode);
  }

  public static boolean isCanonicalC2s(int c2sOpcode) {
    RouteMetadata meta = BY_C2S.get(c2sOpcode);
    return meta != null && meta.canonicalC2sOpcode() == c2sOpcode;
  }

  public static boolean isLegacyAliasC2s(int c2sOpcode) {
    RouteMetadata meta = BY_C2S.get(c2sOpcode);
    return meta != null && meta.legacyC2sOpcode() == c2sOpcode;
  }

  public static int resolveReplyS2cOpcode(int incomingC2sOpcode) {
    RouteMetadata meta = BY_C2S.get(incomingC2sOpcode);
    if (meta == null) {
      throw new IllegalArgumentException(
          "Unsupported L004 C2S opcode: 0x" + Integer.toHexString(incomingC2sOpcode));
    }
    return meta.resolveReplyS2cOpcode(incomingC2sOpcode);
  }

  public static void verifyStartupHashes() {
    for (RouteMetadata route : ALL_ROUTES) {
      assertOpcodeHash(route.c2sFullName(), route.canonicalC2sOpcode());
      assertOpcodeHash(route.s2cFullName(), route.canonicalS2cOpcode());
    }
    assertOpcodeHash(
        SYNC_KIRENOS_KNIGHTS_PUSH.fullName(), SYNC_KIRENOS_KNIGHTS_PUSH.s2cOpcode());
    assertOpcodeHash(
        FULL_S2C_OPEN_ITEM_PACKAGE_RESULT, S2C_LIST_WORLD_BOSS_CONTRIBUTION_CANONICAL);
  }

  private static void assertOpcodeHash(String fullName, int expectedOpcode) {
    int computed = OpcodeHash.of(fullName);
    if (computed != expectedOpcode) {
      throw new IllegalStateException(
          String.format(
              "L004 OpcodeHash self-check mismatch for %s: expected=0x%04X computed=0x%04X",
              fullName, expectedOpcode, computed));
    }
  }

  private static List<RouteMetadata> buildRoutes() {
    return List.of(
        new RouteMetadata(
            RouteId.RECEIVE_KIRENOS_REWARD,
            C2S_RECEIVE_KIRENOS_REWARD,
            LEGACY_C2S_RECEIVE_KIRENOS_REWARD,
            "Apple::Protocol::ToServer::RankSystem::ReceiveKirenosReward",
            S2C_RECEIVE_KIRENOS_REWARD,
            S2C_RECEIVE_KIRENOS_REWARD,
            "Apple::Protocol::FromServer::RankSystem::ReceiveKirenosReward",
            null),
        new RouteMetadata(
            RouteId.GET_WORLD_BOSS_RESULT,
            C2S_GET_WORLD_BOSS_RESULT,
            LEGACY_C2S_GET_WORLD_BOSS_RESULT,
            "Apple::Protocol::ToServer::RankSystem::GetWorldBossResult",
            S2C_GET_WORLD_BOSS_RESULT,
            S2C_GET_WORLD_BOSS_RESULT,
            "Apple::Protocol::FromServer::RankSystem::GetWorldBossResult",
            null),
        new RouteMetadata(
            RouteId.REQUEST_MENTOR_RANK_LIST,
            C2S_REQUEST_MENTOR_RANK_LIST,
            LEGACY_C2S_REQUEST_MENTOR_RANK_LIST,
            "Apple::Protocol::ToServer::RankSystem::RequestMentorRankList",
            S2C_MENTOR_RANK_LIST_RESULT,
            S2C_MENTOR_RANK_LIST_RESULT,
            "Apple::Protocol::FromServer::RankSystem::MentorRankListResult",
            null),
        new RouteMetadata(
            RouteId.LIST_WORLD_BOSS_CONTRIBUTION,
            C2S_LIST_WORLD_BOSS_CONTRIBUTION,
            LEGACY_C2S_LIST_WORLD_BOSS_CONTRIBUTION,
            "Apple::Protocol::ToServer::RankSystem::ListWorldBossContribution",
            S2C_LIST_WORLD_BOSS_CONTRIBUTION_CANONICAL,
            S2C_LIST_WORLD_BOSS_CONTRIBUTION_LEGACY,
            "Apple::Protocol::FromServer::RankSystem::ListWorldBossContribution",
            E727_ISOLATION_RULE),
        new RouteMetadata(
            RouteId.REQUEST_GUILD_BOSS_RANK_LIST,
            C2S_REQUEST_GUILD_BOSS_RANK_LIST,
            LEGACY_C2S_REQUEST_GUILD_BOSS_RANK_LIST,
            "Apple::Protocol::ToServer::RankSystem::RequestGuildBossRankList",
            S2C_GUILD_BOSS_RANK_LIST_RESULT,
            S2C_GUILD_BOSS_RANK_LIST_RESULT,
            "Apple::Protocol::FromServer::RankSystem::GuildBossRankListResult",
            null),
        new RouteMetadata(
            RouteId.REQUEST_GUILD_COMPETITION_RANK_LIST,
            C2S_REQUEST_GUILD_COMPETITION_RANK_LIST,
            LEGACY_C2S_REQUEST_GUILD_COMPETITION_RANK_LIST,
            "Apple::Protocol::ToServer::RankSystem::RequestGuildCompetitionRankList",
            S2C_GUILD_COMPETITION_RANK_LIST_RESULT,
            S2C_GUILD_COMPETITION_RANK_LIST_RESULT,
            "Apple::Protocol::FromServer::RankSystem::GuildCompetitionRankListResult",
            null));
  }

  private static Map<RouteId, RouteMetadata> buildById(List<RouteMetadata> routes) {
    EnumMap<RouteId, RouteMetadata> map = new EnumMap<>(RouteId.class);
    for (RouteMetadata route : routes) {
      map.put(route.routeId(), route);
    }
    return Collections.unmodifiableMap(map);
  }

  private static Map<Integer, RouteMetadata> buildByC2s(List<RouteMetadata> routes) {
    LinkedHashMap<Integer, RouteMetadata> map = new LinkedHashMap<>(routes.size() * 2);
    for (RouteMetadata route : routes) {
      map.put(route.canonicalC2sOpcode(), route);
      map.put(route.legacyC2sOpcode(), route);
    }
    return Collections.unmodifiableMap(map);
  }
}
