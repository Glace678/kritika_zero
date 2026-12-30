// 【模块职责】维护场景身份帧序号校验、权威场景生命周期推导与全路由场景归属策略矩阵。
// 【上游入口与下游输出】RoleIdentityFrames 调用 matches 校验 0x1DD9；UnifiedOpcodeDispatcher 与网关裁决调用策略矩阵。
// 【线程模型与不变量】全静态只读不可变表，无共享可变状态；运行时 allows 采用位掩码零分配判断，未知路由默认 DENY_ALL。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改路由归属或身份帧布局后重跑 ZenithDispatchRegression、ZenithIdentityRegression 与 L047SceneSmugglingMatrixTest。
package org.jfzr.gateway;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.session.Session;

public final class SceneOwnership {
  private static final int OP_MAIL_LIST = 0xF150;
  private static final int OP_MAIL_READ = 0x9CCC;

  public enum ScenePhase {
    PRE_AUTH,
    LOBBY,
    TOWN,
    DUNGEON,
    LOADING;

    private final int bit = 1 << ordinal();

    int bit() {
      return bit;
    }
  }

  public enum ScenePolicy {
    DENY_ALL(0),
    PRE_AUTH_ONLY(ScenePhase.PRE_AUTH.bit()),
    LOBBY_OR_PRE_AUTH(ScenePhase.PRE_AUTH.bit() | ScenePhase.LOBBY.bit()),
    TOWN_ONLY(ScenePhase.TOWN.bit()),
    DUNGEON_ONLY(ScenePhase.DUNGEON.bit()),
    IN_GAME_ANY(ScenePhase.TOWN.bit() | ScenePhase.DUNGEON.bit()),
    LOADING_ALLOWED(
        ScenePhase.TOWN.bit() | ScenePhase.DUNGEON.bit() | ScenePhase.LOADING.bit()),
    ANY_AUTHENTICATED(
        ScenePhase.LOBBY.bit()
            | ScenePhase.TOWN.bit()
            | ScenePhase.DUNGEON.bit()
            | ScenePhase.LOADING.bit());

    private final int mask;

    ScenePolicy(int mask) {
      this.mask = mask;
    }

    public boolean allows(ScenePhase phase) {
      return phase != null && (mask & phase.bit()) != 0;
    }
  }

  public record Decision(boolean allowed, ScenePhase phase, ScenePolicy policy, String routeName) {}

  private static final Map<String, ScenePolicy> DOMAIN_POLICIES =
      Map.ofEntries(
          // 选角大厅 / 会话生命周期
          Map.entry("gateway.create", ScenePolicy.LOBBY_OR_PRE_AUTH),
          Map.entry("gateway.select", ScenePolicy.LOBBY_OR_PRE_AUTH),
          Map.entry("gateway.delete", ScenePolicy.LOBBY_OR_PRE_AUTH),
          Map.entry("gateway.restore", ScenePolicy.LOBBY_OR_PRE_AUTH),
          Map.entry("gateway.confirm", ScenePolicy.LOBBY_OR_PRE_AUTH),
          Map.entry("gateway.list", ScenePolicy.LOBBY_OR_PRE_AUTH),
          Map.entry("gateway.enter", ScenePolicy.ANY_AUTHENTICATED),
          Map.entry("gateway.switch", ScenePolicy.ANY_AUTHENTICATED),
          Map.entry("gateway.selection", ScenePolicy.ANY_AUTHENTICATED),
          Map.entry("gateway.clock", ScenePolicy.ANY_AUTHENTICATED),
          Map.entry("gateway.command", ScenePolicy.ANY_AUTHENTICATED),
          Map.entry("gateway.logoff", ScenePolicy.ANY_AUTHENTICATED),
          Map.entry("gateway.settings", ScenePolicy.IN_GAME_ANY),
          // 城镇独占业务（银行/邮寄写操作/强化/商店/染色/入本/城镇服务与市场）
          Map.entry("character.bank", ScenePolicy.TOWN_ONLY),
          Map.entry("character.mail", ScenePolicy.TOWN_ONLY),
          Map.entry("economy.order", ScenePolicy.TOWN_ONLY),
          Map.entry("economy.enhance", ScenePolicy.TOWN_ONLY),
          Map.entry("economy.shop", ScenePolicy.TOWN_ONLY),
          Map.entry("economy.dye", ScenePolicy.TOWN_ONLY),
          Map.entry("economy.catalog", ScenePolicy.TOWN_ONLY),
          Map.entry("town.travel", ScenePolicy.TOWN_ONLY),
          Map.entry("town.service", ScenePolicy.TOWN_ONLY),
          Map.entry("stage.enter", ScenePolicy.TOWN_ONLY),
          Map.entry("endgame.Market", ScenePolicy.TOWN_ONLY),
          Map.entry("endgame.Fishing", ScenePolicy.TOWN_ONLY),
          Map.entry("endgame.Plant", ScenePolicy.TOWN_ONLY),
          // 副本独占业务（战斗/结算/切区/拾取/波次/副本门）
          Map.entry("combat.cast", ScenePolicy.DUNGEON_ONLY),
          Map.entry("combat.contact", ScenePolicy.DUNGEON_ONLY),
          Map.entry("combat.presentation", ScenePolicy.DUNGEON_ONLY),
          Map.entry("combat.report", ScenePolicy.DUNGEON_ONLY),
          Map.entry("combat.revive", ScenePolicy.DUNGEON_ONLY),
          Map.entry("combat.statusBuffAction", ScenePolicy.DUNGEON_ONLY),
          Map.entry("stage.clear", ScenePolicy.DUNGEON_ONLY),
          Map.entry("stage.reward", ScenePolicy.DUNGEON_ONLY),
          Map.entry("stage.sector", ScenePolicy.DUNGEON_ONLY),
          Map.entry("stage.destroy", ScenePolicy.DUNGEON_ONLY),
          Map.entry("stage.gate", ScenePolicy.DUNGEON_ONLY),
          Map.entry("stage.tower", ScenePolicy.DUNGEON_ONLY),
          Map.entry("stage.warp", ScenePolicy.DUNGEON_ONLY),
          Map.entry("stage.wave", ScenePolicy.DUNGEON_ONLY),
          Map.entry("inventory.pickup", ScenePolicy.DUNGEON_ONLY),
          // 切图读条白名单路由
          Map.entry("stage.load", ScenePolicy.LOADING_ALLOWED),
          Map.entry("stage.loaded", ScenePolicy.LOADING_ALLOWED),
          Map.entry("stage.return", ScenePolicy.LOADING_ALLOWED),
          Map.entry("stage.restart", ScenePolicy.LOADING_ALLOWED),
          Map.entry("quest.progress", ScenePolicy.LOADING_ALLOWED),
          // 局内通用（城镇与副本均合法，禁止 PRE_AUTH / LOBBY / LOADING）
          Map.entry("aoi.movement", ScenePolicy.IN_GAME_ANY),
          Map.entry("character.visibility", ScenePolicy.IN_GAME_ANY),
          Map.entry("character.skill", ScenePolicy.IN_GAME_ANY),
          Map.entry("character.equipment", ScenePolicy.IN_GAME_ANY),
          Map.entry("character.consumable", ScenePolicy.IN_GAME_ANY),
          Map.entry("inventory.move", ScenePolicy.IN_GAME_ANY),
          Map.entry("inventory.package", ScenePolicy.IN_GAME_ANY),
          Map.entry("inventory.change", ScenePolicy.IN_GAME_ANY),
          Map.entry("progression.daily", ScenePolicy.IN_GAME_ANY),
          Map.entry("progression.title", ScenePolicy.IN_GAME_ANY),
          Map.entry("progression.pvpMissionHistory", ScenePolicy.IN_GAME_ANY),
          Map.entry("progression.gameplay", ScenePolicy.IN_GAME_ANY),
          Map.entry("social.queries", ScenePolicy.IN_GAME_ANY),
          Map.entry("social.guild", ScenePolicy.IN_GAME_ANY),
          Map.entry("social.party", ScenePolicy.IN_GAME_ANY),
          Map.entry("social.megaphone", ScenePolicy.IN_GAME_ANY),
          Map.entry("quest.abandon", ScenePolicy.IN_GAME_ANY),
          Map.entry("quest.accept", ScenePolicy.IN_GAME_ANY),
          Map.entry("quest.batch", ScenePolicy.IN_GAME_ANY),
          Map.entry("quest.complete", ScenePolicy.IN_GAME_ANY),
          Map.entry("quest.completed", ScenePolicy.IN_GAME_ANY),
          Map.entry("quest.guide", ScenePolicy.IN_GAME_ANY),
          Map.entry("quest.notice", ScenePolicy.IN_GAME_ANY),
          Map.entry("quest.npc", ScenePolicy.IN_GAME_ANY),
          Map.entry("quest.place", ScenePolicy.IN_GAME_ANY),
          Map.entry("quest.promotion", ScenePolicy.IN_GAME_ANY),
          Map.entry("stage.license", ScenePolicy.IN_GAME_ANY),
          Map.entry("feature.request", ScenePolicy.IN_GAME_ANY),
          Map.entry("feature.observe", ScenePolicy.IN_GAME_ANY),
          Map.entry("endgame.Collection", ScenePolicy.IN_GAME_ANY),
          Map.entry("endgame.Force", ScenePolicy.IN_GAME_ANY),
          Map.entry("endgame.Petition", ScenePolicy.IN_GAME_ANY),
          Map.entry("endgame.rift", ScenePolicy.IN_GAME_ANY),
          Map.entry("binary", ScenePolicy.IN_GAME_ANY));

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

  public static ScenePhase resolvePhase(Session session) {
    if (session == null || session.isRevoked() || isBlank(session.account())) {
      return ScenePhase.PRE_AUTH;
    }
    if (session.characterId() <= 0) {
      return ScenePhase.LOBBY;
    }
    LoadingGate gate = session.gate();
    if (gate != null && gate.isOpen()) {
      return ScenePhase.LOADING;
    }
    if (!isBlank(session.dungeonRunId())) {
      return ScenePhase.DUNGEON;
    }
    if (session.villageEntry()) {
      return ScenePhase.TOWN;
    }
    if (!isBlank(session.currentStage())) {
      return ScenePhase.DUNGEON;
    }
    return ScenePhase.LOBBY;
  }

  public static ScenePolicy defaultPolicyForDomain(
      String routeName, boolean requiresCharacter, boolean allowDuringLoading) {
    if (isBlank(routeName)) {
      return ScenePolicy.DENY_ALL;
    }
    ScenePolicy base = DOMAIN_POLICIES.get(routeName);
    if (base == null) {
      return ScenePolicy.DENY_ALL;
    }
    if (!requiresCharacter) {
      return resolvePreCharacterPolicy(routeName, base, allowDuringLoading);
    }
    if (allowDuringLoading && !base.allows(ScenePhase.LOADING)) {
      return ScenePolicy.LOADING_ALLOWED;
    }
    return base;
  }

  public static ScenePolicy defaultPolicyForOpcode(
      int opcode, String routeName, boolean requiresCharacter, boolean allowDuringLoading) {
    if ((opcode == OP_MAIL_LIST || opcode == OP_MAIL_READ) && "character.mail".equals(routeName)) {
      return ScenePolicy.IN_GAME_ANY;
    }
    return defaultPolicyForDomain(routeName, requiresCharacter, allowDuringLoading);
  }

  public static boolean allows(Session session, UnifiedOpcodeDispatcher.Target<?> target) {
    if (target == null) {
      return false;
    }
    return target.scenePolicy().allows(resolvePhase(session));
  }

  public static Decision evaluate(Session session, UnifiedOpcodeDispatcher.Target<?> target) {
    ScenePhase phase = resolvePhase(session);
    if (target == null) {
      return new Decision(false, phase, ScenePolicy.DENY_ALL, "null");
    }
    ScenePolicy policy = target.scenePolicy();
    return new Decision(policy.allows(phase), phase, policy, target.name());
  }

  private static ScenePolicy resolvePreCharacterPolicy(
      String routeName, ScenePolicy base, boolean allowDuringLoading) {
    if (allowDuringLoading) {
      return ScenePolicy.ANY_AUTHENTICATED;
    }
    if ("binary".equals(routeName)) {
      return ScenePolicy.LOBBY_OR_PRE_AUTH;
    }
    if ("gateway.settings".equals(routeName) || "economy.catalog".equals(routeName)) {
      return ScenePolicy.ANY_AUTHENTICATED;
    }
    return base;
  }

  private static boolean isBlank(String text) {
    return text == null || text.isBlank();
  }
}
