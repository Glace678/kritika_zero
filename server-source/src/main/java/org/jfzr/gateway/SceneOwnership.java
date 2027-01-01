// 【模块职责】验证 0x1DD9 身份帧序号并维护全阶段场景归属策略矩阵与跨场景走私防火墙。
// 【上游入口与下游输出】RoleIdentityFrames 校验身份帧；UnifiedOpcodeDispatcher 与网关入口按阶段裁决路由策略。
// 【线程模型与不变量】无共享可变状态；resolvePhase 与 allows 零堆分配，未登记域默认 DENY_ALL。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改策略映射后重跑 ZenithDispatchRegression、ZenithIdentityRegression 与 L047SceneSmugglingMatrixTest。
package org.jfzr.gateway;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SceneOwnership {
  private static final Logger log = LoggerFactory.getLogger(SceneOwnership.class);

  public enum ScenePhase {
    PRE_AUTH(1 << 0),
    LOBBY(1 << 1),
    TOWN(1 << 2),
    DUNGEON(1 << 3),
    LOADING(1 << 4);

    private final int bit;

    ScenePhase(int bit) {
      this.bit = bit;
    }

    public int bit() {
      return this.bit;
    }
  }

  public enum ScenePolicy {
    DENY_ALL(0),
    PRE_AUTH_ONLY(ScenePhase.PRE_AUTH.bit()),
    LOBBY_ONLY(ScenePhase.LOBBY.bit()),
    LOBBY_OR_PRE_AUTH(ScenePhase.PRE_AUTH.bit() | ScenePhase.LOBBY.bit()),
    TOWN_ONLY(ScenePhase.TOWN.bit()),
    DUNGEON_ONLY(ScenePhase.DUNGEON.bit()),
    IN_GAME_ANY(ScenePhase.TOWN.bit() | ScenePhase.DUNGEON.bit()),
    LOADING_ALLOWED(
        ScenePhase.LOBBY.bit()
            | ScenePhase.TOWN.bit()
            | ScenePhase.DUNGEON.bit()
            | ScenePhase.LOADING.bit()),
    ANY_AUTHENTICATED(
        ScenePhase.LOBBY.bit() | ScenePhase.TOWN.bit() | ScenePhase.DUNGEON.bit());

    private final int allowedMask;

    ScenePolicy(int allowedMask) {
      this.allowedMask = allowedMask;
    }

    public int allowedMask() {
      return this.allowedMask;
    }

    public boolean allows(ScenePhase phase) {
      return phase != null && (this.allowedMask & phase.bit()) != 0;
    }
  }

  public record Decision(boolean allowed, ScenePhase phase, ScenePolicy policy, String reason) {}

  private SceneOwnership() {
    throw new AssertionError("No instances");
  }

  public static boolean matches(int expectedSerial, byte[] body) {
    if (expectedSerial == 0 || body == null || body.length < 8) {
      return false;
    }
    int actual = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt(4);
    return expectedSerial == actual;
  }

  public static SceneTransitionGate.TransitionDecision verifyWithEpoch(
      SceneTransitionGate gate,
      Session session,
      int expectedSerial,
      byte[] body,
      long packetEpoch,
      SceneTransitionGate.ScenePolicy policy) {
    SceneTransitionGate activeGate = gate != null ? gate : SceneTransitionGate.DEFAULT;
    SceneTransitionGate.TransitionDecision epochDecision =
        activeGate.validateInFlight(session, packetEpoch, policy);
    if (!epochDecision.allowed()) {
      return epochDecision;
    }
    if (!matches(expectedSerial, body)) {
      return SceneTransitionGate.TransitionDecision.deny(
          SceneTransitionGate.DenyReason.OWNERSHIP_MISMATCH,
          epochDecision.currentEpoch(),
          packetEpoch,
          epochDecision.phase(),
          epochDecision.transitioning());
    }
    return epochDecision;
  }

  public static boolean matchesSessionEpoch(
      SceneTransitionGate gate,
      Session session,
      int expectedSerial,
      byte[] body,
      long packetEpoch,
      SceneTransitionGate.ScenePolicy policy) {
    return verifyWithEpoch(gate, session, expectedSerial, body, packetEpoch, policy).allowed();
  }

  public static ScenePhase resolvePhase(Session session) {
    if (session == null || session.isRevoked()) {
      return ScenePhase.PRE_AUTH;
    }
    String account = session.account();
    if (account == null || account.isBlank()) {
      return ScenePhase.PRE_AUTH;
    }
    LoadingGate gate = session.gate();
    if (gate != null && gate.isOpen()) {
      return ScenePhase.LOADING;
    }
    if (session.characterId() <= 0) {
      return ScenePhase.LOBBY;
    }
    String runId = session.dungeonRunId();
    if (runId != null && !runId.isBlank()) {
      return ScenePhase.DUNGEON;
    }
    if (session.villageEntry()) {
      return ScenePhase.TOWN;
    }
    String stage = session.currentStage();
    if (stage != null && !stage.isBlank()) {
      return ScenePhase.DUNGEON;
    }
    return ScenePhase.LOBBY;
  }

  public static ScenePolicy defaultPolicyForDomain(
      String routeName, boolean requiresCharacter, boolean allowDuringLoading) {
    if (routeName == null || routeName.isBlank()) {
      return ScenePolicy.DENY_ALL;
    }
    if ("town.service".equals(routeName)) {
      return ScenePolicy.IN_GAME_ANY;
    }
    if (routeName.startsWith("town.")) {
      return ScenePolicy.TOWN_ONLY;
    }
    if (routeName.startsWith("combat.")) {
      return ScenePolicy.DUNGEON_ONLY;
    }
    if (routeName.startsWith("gateway.")) {
      return gatewayPolicy(routeName, requiresCharacter, allowDuringLoading);
    }
    if (routeName.startsWith("stage.")) {
      return stagePolicy(routeName, allowDuringLoading);
    }
    return domainPolicy(routeName, requiresCharacter, allowDuringLoading);
  }

  public static ScenePolicy defaultPolicyForOpcode(
      int opcode, String routeName, boolean requiresCharacter, boolean allowDuringLoading) {
    if ("progression.gameplay".equals(routeName)) {
      return progressionGameplayPolicy(opcode);
    }
    if ("binary".equals(routeName)) {
      return binaryOpcodePolicy(opcode, requiresCharacter);
    }
    return defaultPolicyForDomain(routeName, requiresCharacter, allowDuringLoading);
  }

  private static ScenePolicy progressionGameplayPolicy(int opcode) {
    return switch (opcode) {
      case 0x4DF6 -> ScenePolicy.DUNGEON_ONLY;
      case 0x1089, 0x2D1E, 0xD823, 0xDE4F, 0x1C9A -> ScenePolicy.TOWN_ONLY;
      default -> ScenePolicy.IN_GAME_ANY;
    };
  }

  private static ScenePolicy binaryOpcodePolicy(int opcode, boolean requiresCharacter) {
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    if (schema != null) {
      if (schema.wave() == 1) {
        return ScenePolicy.DUNGEON_ONLY;
      }
      if (schema.wave() == 2 && isTownOnlyP12Wave2System(schema.systemName())) {
        return ScenePolicy.TOWN_ONLY;
      }
    }
    return requiresCharacter ? ScenePolicy.IN_GAME_ANY : ScenePolicy.ANY_AUTHENTICATED;
  }

  private static boolean isTownOnlyP12Wave2System(String systemName) {
    if (systemName == null) {
      return false;
    }
    return switch (systemName) {
      case "BankSystem",
          "BettingSystem",
          "CashExchangeSystem",
          "CashShopSystem",
          "ItemTransformSystem",
          "LuckyNumbersSystem",
          "ShopSystem" -> true;
      default -> false;
    };
  }

  private static ScenePolicy gatewayPolicy(
      String routeName, boolean requiresCharacter, boolean allowDuringLoading) {
    return switch (routeName) {
      case "gateway.enter" ->
          allowDuringLoading ? ScenePolicy.LOADING_ALLOWED : ScenePolicy.LOBBY_OR_PRE_AUTH;
      case "gateway.list",
          "gateway.create",
          "gateway.select",
          "gateway.delete",
          "gateway.restore" ->
          ScenePolicy.LOBBY_ONLY;
      case "gateway.switch",
          "gateway.selection",
          "gateway.clock",
          "gateway.command",
          "gateway.logoff" ->
          allowDuringLoading ? ScenePolicy.LOADING_ALLOWED : ScenePolicy.ANY_AUTHENTICATED;
      case "gateway.confirm" -> ScenePolicy.ANY_AUTHENTICATED;
      case "gateway.settings" ->
          requiresCharacter ? ScenePolicy.IN_GAME_ANY : ScenePolicy.ANY_AUTHENTICATED;
      default -> ScenePolicy.DENY_ALL;
    };
  }

  private static ScenePolicy stagePolicy(String routeName, boolean allowDuringLoading) {
    return switch (routeName) {
      case "stage.clear",
          "stage.reward",
          "stage.sector",
          "stage.tower",
          "stage.wave",
          "stage.warp",
          "stage.gate",
          "stage.destroy" ->
          ScenePolicy.DUNGEON_ONLY;
      case "stage.load", "stage.loaded", "stage.return", "stage.restart" ->
          allowDuringLoading ? ScenePolicy.LOADING_ALLOWED : ScenePolicy.IN_GAME_ANY;
      case "stage.enter" -> ScenePolicy.ANY_AUTHENTICATED;
      case "stage.license" -> ScenePolicy.IN_GAME_ANY;
      default -> ScenePolicy.DENY_ALL;
    };
  }

  private static ScenePolicy domainPolicy(
      String routeName, boolean requiresCharacter, boolean allowDuringLoading) {
    return switch (routeName) {
      case "character.bank",
          "character.mail",
          "economy.order",
          "economy.enhance",
          "economy.shop",
          "economy.dye",
          "endgame.Collection",
          "endgame.Fishing",
          "endgame.Force",
          "endgame.Market",
          "endgame.Petition",
          "endgame.Plant" ->
          ScenePolicy.TOWN_ONLY;
      case "inventory.pickup", "quest.place" -> ScenePolicy.DUNGEON_ONLY;
      case "economy.catalog" ->
          requiresCharacter ? ScenePolicy.IN_GAME_ANY : ScenePolicy.ANY_AUTHENTICATED;
      case "quest.progress" ->
          allowDuringLoading ? ScenePolicy.LOADING_ALLOWED : ScenePolicy.IN_GAME_ANY;
      case "binary" ->
          requiresCharacter ? ScenePolicy.IN_GAME_ANY : ScenePolicy.ANY_AUTHENTICATED;
      default -> inGameSharedPolicy(routeName);
    };
  }

  private static ScenePolicy inGameSharedPolicy(String routeName) {
    return switch (routeName) {
      case "character.visibility",
          "character.skill",
          "character.equipment",
          "character.consumable",
          "inventory.move",
          "inventory.package",
          "inventory.change",
          "progression.daily",
          "progression.title",
          "progression.pvpMissionHistory",
          "progression.gameplay",
          "social.queries",
          "social.guild",
          "social.party",
          "social.megaphone",
          "quest.abandon",
          "quest.complete",
          "quest.accept",
          "quest.completed",
          "quest.npc",
          "quest.batch",
          "quest.notice",
          "quest.guide",
          "quest.promotion",
          "feature.request",
          "feature.observe",
          "endgame.rift",
          "aoi.movement" ->
          ScenePolicy.IN_GAME_ANY;
      default -> ScenePolicy.DENY_ALL;
    };
  }

  public static boolean allows(Session session, UnifiedOpcodeDispatcher.Target<?> target) {
    if (session == null || target == null || session.isRevoked()) {
      return false;
    }
    if (isBlockedPreparation(target.preparation())) {
      return false;
    }
    ScenePhase phase = resolvePhase(session);
    if (target.requiresCharacter() && session.characterId() <= 0) {
      return false;
    }
    if (phase == ScenePhase.LOADING && !target.allowDuringLoading()) {
      return false;
    }
    return target.scenePolicy().allows(phase);
  }

  public static Decision evaluate(Session session, UnifiedOpcodeDispatcher.Target<?> target) {
    ScenePhase phase = resolvePhase(session);
    if (target == null) {
      return denyAudit(session, null, phase, ScenePolicy.DENY_ALL, "target_null");
    }
    ScenePolicy policy = target.scenePolicy();
    if (session == null || session.isRevoked()) {
      return denyAudit(session, target, phase, policy, "session_invalid_or_revoked");
    }
    if (isBlockedPreparation(target.preparation())) {
      return denyAudit(session, target, phase, policy, "target_blocked_preparation");
    }
    if (target.requiresCharacter() && session.characterId() <= 0) {
      return denyAudit(session, target, phase, policy, "character_required");
    }
    if (phase == ScenePhase.LOADING && !target.allowDuringLoading()) {
      return denyAudit(session, target, phase, policy, "loading_gate_blocked");
    }
    if (!policy.allows(phase)) {
      return denyAudit(session, target, phase, policy, "scene_policy_conflict");
    }
    return new Decision(true, phase, policy, "allowed");
  }

  private static boolean isBlockedPreparation(UnifiedOpcodeDispatcher.Preparation preparation) {
    return preparation == UnifiedOpcodeDispatcher.Preparation.ISOLATED
        || preparation == UnifiedOpcodeDispatcher.Preparation.UNREGISTERED;
  }

  private static Decision denyAudit(
      Session session,
      UnifiedOpcodeDispatcher.Target<?> target,
      ScenePhase phase,
      ScenePolicy policy,
      String reason) {
    log.warn(
        "[SceneFirewall] denied route={} phase={} policy={} reason={} session={} charId={}",
        target == null ? "<null>" : target.name(),
        phase,
        policy,
        reason,
        session == null ? "<null>" : session.id(),
        session == null ? -1 : session.characterId());
    return new Decision(false, phase, policy, reason);
  }
}
