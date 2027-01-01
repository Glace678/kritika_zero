// 【模块职责】注册原有角色设置、每日任务、称号及只读查询。
// 【上游入口与下游输出】游戏分派表 → 选定操作；handle 仅供原测试与旧调用点兼容。
// 【线程模型与不变量】注册阶段绑定一次，事件阶段同一编号只执行一个处理器。
// 【安全修改指南（供人类与轻量 AI 阅读）】更改编号先校验原始线格式，运行 ZenithDispatchRegression 与 Phase8PlayabilityRegression。
package org.jfzr.feature;

import org.jfzr.expansion.l010.L010ExpansionRouter;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.RequestGroup;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Scope;
import org.jfzr.protocol.EquipmentVisibilityUplink;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Routes only established local-player actions. No shared network or batching policy changes. */
public final class P4FeatureRouter {
  private static final Logger LOG = LoggerFactory.getLogger(P4FeatureRouter.class);

  private static final int OP_GET_ACCOUNT_OPTION = 0x80ea;

  private P4FeatureRouter() {}

  private static final class Local {
    private static final RequestGroup.Compatibility INDEX = new RequestGroup.Compatibility();

    static {
      register(INDEX);
    }
  }

  public static boolean handle(GameContext context, Session session, Packet packet) {
    if (packet == null || !isAuthorizedSession(context, session, packet.opcode())) {
      return false;
    }
    return Local.INDEX.run(context, session, packet);
  }

  public static void register(RequestGroup.Registrar target) {
    target.bind("gateway.settings", Scope.ALL, guarded(P4FeatureRouter::settings), 0xf969, 0x80ea);
    target.bind("character.visibility", Scope.ALL, guarded(P4FeatureRouter::visibility), 0x78a0);
    target.bind("progression.daily", Scope.SOLO, guarded(DailyMissionSync::tryHandle),
        0xff4c, 0xd3da, 0x1537, 0x27e2);
    target.bind("progression.daily", Scope.SOLO, guarded(L010ExpansionRouter::tryHandle),
        L010ExpansionRouter.p4Opcodes());
    target.bind("progression.title", Scope.SOLO, guarded(TitleSelectionSync::handle), 0x746b, 0x0641);
    target.bind("progression.pvpMissionHistory", Scope.SOLO, guarded(P4FeatureRouter::pvpHistory), 0xff24);
    target.bind("progression.gameplay", Scope.SOLO, guarded(Phase8GameplayRouter::handle),
        0x1089, 0x4df6, 0x1f72, 0x60ed, 0x31ba, 0x2d1e, 0xd823, 0xde4f, 0x1c9a);
    target.bind("social.queries", Scope.SOLO, guarded(P4ReadOnlyQueries::handle),
        P4ReadOnlyQueries.verifiedOpcodes());
  }

  private static boolean isAuthorizedSession(GameContext context, Session session, int opcode) {
    if (context == null
        || session == null
        || session.isRevoked()
        || !context.sessions().isActiveAccountOwner(session)) {
      return false;
    }
    if (session.gate() != null && session.gate().isOpen()) {
      return false;
    }
    return opcode == OP_GET_ACCOUNT_OPTION || session.characterId() > 0;
  }

  private static RequestGroup.Request guarded(RequestGroup.Request request) {
    return (context, session, packet) -> {
      if (packet == null || !isAuthorizedSession(context, session, packet.opcode())) {
        return false;
      }
      try {
        return request.handle(context, session, packet);
      } catch (IllegalArgumentException | IndexOutOfBoundsException denied) {
        LOG.debug("Rejected local request opcode={} length={}", packet.opcode(), packet.bodyLength());
        return true;
      }
    };
  }

  private static boolean settings(GameContext context, Session session, Packet packet) {
    if (packet.opcode() == 0xf969) {
      context.loginFrames().updateAccountOption(session, packet);
    } else {
      context.sendPacket(session, context.loginFrames().requestedAccountOption(session, packet));
    }
    return true;
  }

  private static boolean pvpHistory(GameContext context, Session session, Packet packet) {
    org.jfzr.protocol.NativeRequestEnvelope.payload(packet, 0, 0);
    if (!WearSync.selected(context, session)) {
      return true;
    }
    try (var connection = context.database().open()) {
      var history = org.jfzr.data.dao.CompletedQuestHistory.pvpMissions(connection, session.characterId());
      context.sendPacket(session, org.jfzr.protocol.CompletedQuestFrames.packet(0xae64, history));
    } catch (java.sql.SQLException failure) {
      LOG.warn("Cannot read the selected character's PvP mission history", failure);
    }
    return true;
  }

  private static boolean visibility(GameContext context, Session session, Packet packet) {
    if (WearSync.selected(context, session)) {
      WearPreferences.setHidden(
          context.database(), session.characterId(), EquipmentVisibilityUplink.decode(packet));
      var player = context.characters().findById(session.characterId());
      var frames = new org.jfzr.protocol.RoleBusinessFrames(context);
      var snapshot = frames.snapshot(session.account(), player, session.villageEntry());
      context.sendPacket(session, frames.byOpcode(snapshot, 15724));
      WearSync.publish(context, session);
    }
    return true;
  }
}
