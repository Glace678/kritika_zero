// 【模块职责】技能输入、命中、战斗掉落与关卡结算。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】按实际命中和原有前摇结算，不能读玩家按键预测。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.util.Arrays;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.game.MonsterExperienceSync;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.ReviveSync;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import static org.jfzr.handler.GameHandler.log;
import static org.jfzr.handler.OpcodeCatalog.*;

final class CombatActionRouter {
  static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.game("combat.report", (h, s, p) -> P12CombatReports.handle(h.ctx, s, p),
        OP_COMBAT_REPORT_04B1, OP_COMBAT_REPORT_2F74, OP_COMBAT_REPORT_493E, OP_COMBAT_REPORT_8FBC);
    index.game("combat.presentation", CombatActionRouter::onCombatRecordOnly, OP_CHANGE_STATUS, OP_START_STATUS_DELTA, OP_COMBAT_PRESENTATION_BF6A, OP_SKILL_ACTION_SYNC);
    index.game("combat.cast", CombatActionRouter::applySkillAndPublishMana, OP_USE_SKILL);
    index.game("combat.revive", (h, s, p) -> ReviveSync.handle(h.ctx, s, p.body()), OP_COMBAT_REVIVE);
    index.game("combat.contact", CombatActionRouter::onProjectileHit, OP_REQUEST_PROJECTILE_HIT);
  }

  static void applySkillAndPublishMana(GameHandler game, Session clientSession, Packet packet) throws Exception {
    final byte[] payload;
    try {
      payload = org.jfzr.protocol.NativeRequestEnvelope.payload(packet, 18, 2048);
    } catch (IllegalArgumentException malformedFrame) {
      return;
    }
    if (clientSession.stageRoom().combat().useSkill(
        clientSession, payload, game.ctx.nativeLaunches(), game.ctx.skillBlessings(),
        change -> game.ctx.sendPacket(clientSession, change))) {
      game.ctx.sendPacket(
          clientSession,
          new Packet(
              8730,
              org.jfzr.protocol.StatusBundleCodec.build(
                  clientSession.playerSerial(),
                  java.util.Map.of("Mp", clientSession.combatPlayerMp()))));
      if (game.ctx.authoredPractice() != null) {
        clientSession.stageRoom().scheduleAuthoredPractice(game.ctx.authoredPractice());
      }
    }
  }

  static void onStageReward(GameHandler game, Session clientSession, Packet packet) {
    var tower = clientSession.stageRoom().combat().tower();
    if (tower != null) {
      tower.reserveServiceSlot(clientSession);
    }

    game.stageSettlement.claim(clientSession, packet.body());
    if (tower != null) {
      tower.publishService(game.ctx, clientSession);
    }
  }

  static void onStageClear(GameHandler game, Session clientSession, Packet packet) {
    log.info(
        "[Game] \u2605StageClear(0x3BBF) \u6536\u5230 len={} body={}",
        packet.bodyLength(),
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 60)));
    CharacterDao.Character currentCharacter =
        clientSession.characterId() > 0
            ? game.ctx.characters().findById((long) clientSession.characterId())
            : null;
    if (currentCharacter != null) {
      CharacterProgressDao.Progress progress = game.ctx.progress().find(currentCharacter.id());

      try {
        log.info("[Game]   ★通关：教程关结束时机已改为「角色第一次进入村庄」（此处不再标记 tutorial_done）");
      } catch (RuntimeException runtimeException) {
        log.warn(
            "[Game]   \u901a\u5173\u8bb0\u5f55\u5931\u8d25: {}", runtimeException.getMessage());
      }
    }

    byte[] currentBody = packet.body();
    game.ctx.sendPacket(
        clientSession, new Packet(8773, currentBody == null ? new byte[0] : currentBody));
    log.info(
        "[Game]   StageClear \u2192 \u5df2\u56de 0x2245 \u5e94\u7b54 ({}B)",
        currentBody == null ? 0 : currentBody.length);
  }

  static void onRequestAdditionalNpcPop(GameHandler game, Session clientSession, Packet packet) {
    clientSession.stageRoom().waves().handle(game.ctx, clientSession, packet);
  }

  static CharacterDao.Character charOf(GameHandler game, Session clientSession) {
    try {
      return clientSession.characterId() > 0
          ? game.ctx.characters().findById((long) clientSession.characterId())
          : null;
    } catch (RuntimeException runtimeException) {
      return null;
    }
  }

  static void onDestroyActors(GameHandler game, Session clientSession, Packet packet) {
    int[] numbers =
        clientSession.stageRoom().combat().isBossSector(clientSession)
                && clientSession.stageRoom().combat().settlementDone()
            ? clientSession.stageRoom().combat().aliveSerials()
            : new int[0];
    byte[] destroyActorsReply = CombatHandler.buildDestroyActorsReply(packet.body(), numbers);
    if (numbers.length > 0) {
      clientSession.stageRoom().combat().markDestroyed(numbers);
      log.info("[Game]   ★领主区剩余小怪 {} 只已并入 BOSS 销毁应答：{}", numbers.length, Arrays.toString(numbers));
    }

    if (GameHandler.OFFICIAL_ONLY) {
      if (destroyActorsReply != null) {
        log.info("[combat] （Phase 1：跳过自加帧 0xF7C0 DestroyActors 应答 {}B）", destroyActorsReply.length);
      }
    } else if (destroyActorsReply != null) {
      game.ctx.sendPacket(clientSession, new Packet(63424, destroyActorsReply));
    }

    boolean enabled = false;
    byte[] currentBody = packet.body();
    int index =
        currentBody != null && currentBody.length >= 12
            ? CombatHandler.readU32Static(currentBody, 4)
            : 0;
    int currentIndex = currentBody != null ? Math.max(0, (currentBody.length - 8 - 8 - 3) / 4) : 0;

    for (int localIndex = 0; localIndex < Math.min(index, currentIndex); localIndex++) {
      if (clientSession
          .stageRoom()
          .combat()
          .onActorDestroyed(
              clientSession, CombatHandler.readU32Static(currentBody, 8 + localIndex * 4))) {
        enabled = true;
      }
    }

    game.questSync.drainDeaths(clientSession);
    MonsterLootSync.drain(game.ctx, clientSession);
    MonsterExperienceSync.drain(game.ctx, clientSession);
    if (clientSession.monsterDeathOpenedDoor()) {
      clientSession.monsterDeathOpenedDoor(false);
      enabled = true;
    }

    if (enabled) {
      if (clientSession.stageRoom().combat().isBossSector(clientSession)) {
        log.info("[combat] ★领主区清场 ⇒ 不发送回退门；下发结算（0xBA2A）");
      } else if (GameHandler.OFFICIAL_ONLY) {
        log.info("[combat] （Phase 1：跳过自加帧 0x3D5E SectorClear + 0x43D1 EnableWarpGate）");
      } else {
        sendWarpGateOpen(game, clientSession, "0x8C56");
      }
    }

    sendStageClearSettlement(game, clientSession);
  }

  static void onProjectileHit(GameHandler game, Session clientSession, Packet packet) {
    org.jfzr.combat.CombatFeedbackSync.start(game.ctx, clientSession);
    int onHitReport =
        clientSession
            .stageRoom()
            .combat()
            .onHitReport(
                clientSession,
                packet.body(),
                (number, payload) ->
                    game.ctx.sendPacket(clientSession, new Packet(number, payload)));
    org.jfzr.combat.CombatFeedbackSync.flush(game.ctx, clientSession);
    game.questSync.drainDeaths(clientSession);
    MonsterLootSync.drain(game.ctx, clientSession);
    MonsterExperienceSync.drain(game.ctx, clientSession);
    clientSession.combatHits(clientSession.combatHits() + onHitReport);
    log.info(
        "[combat] 0xA6B8 命中上报 len={} → 下发 0xE776 {} 次（累计 {}）",
        new Object[] {packet.bodyLength(), onHitReport, clientSession.combatHits()});
    if (clientSession.monsterDeathOpenedDoor()) {
      clientSession.monsterDeathOpenedDoor(false);
      sendWarpGateOpen(game, clientSession, "0xE776 HP\u5f52\u96f6");
    }

    if (clientSession.stageRoom().combat().towerWaveDue()) {
      for (Packet mob : clientSession.stageRoom().combat().tower().spawn(clientSession, true)) {
        game.ctx.sendPacket(clientSession, mob);
      }
    }
    sendStageClearSettlement(game, clientSession);
  }

  static void sendStageClearSettlement(GameHandler game, Session clientSession) {
    var room = clientSession.stageRoom();
    var combat = room.combat();
    long epoch = combat.settlementEpoch();
    room.runOnOwner(() -> settleOnOwner(game, clientSession, combat, epoch));
  }

  static void settleOnOwner(GameHandler game, Session clientSession, org.jfzr.protocol.StageCombatState state, long epoch) {
    long claim = state.reserveSettlement(epoch);
    if (claim < 0) {
      return;
    }

    var tower = state.tower();
    if (tower != null) {
      try {
        tower.prepareSettlement(game.ctx, clientSession);
      } catch (RuntimeException ex) {
        state.retrySettlement(claim);
        log.warn("[tower] reward preparation deferred; current settlement remains pending", ex);
        return;
      }
    }
    game.questSync.stageEvent(clientSession, true);
    game.stageSettlement.open(clientSession);
  }

  static void sendWarpGateOpen(GameHandler game, Session clientSession, String trigger) {
    if (GameHandler.OFFICIAL_ONLY) {
      log.info(
          "[Game] \uff08Phase 1\uff1a\u8df3\u8fc7\u81ea\u52a0\u5e27"
              + " 0x3D5E/0x43D1\uff0c\u89e6\u53d1={}\uff09",
          trigger);
    } else {
      game.ctx.sendPacket(
          clientSession, new Packet(15710, CombatHandler.buildSectorClear(0, "", false)));
      game.ctx.sendPacket(
          clientSession,
          new Packet(17361, CombatHandler.buildEnableWarpGate(CombatHandler.WARP_GATE_RESULT)));
      String currentStage = clientSession.currentStage();
      if (currentStage != null
          && !game.ctx.stageInfos().sectors(currentStage).isEmpty()
          && game.ctx.stageInfos().sectors(currentStage).stream()
              .allMatch(
                  sectorId ->
                      clientSession
                          .clearedSectors()
                          .contains(currentStage + "/" + sectorId))) {
        game.questSync.stageEvent(clientSession, true);
      }

      log.info(
          "[Game] ★★★已下发 0x3D5E SectorClear + 0x43D1 EnableWarpGate（开门，触发={}）",
          trigger);
    }
  }

  static void onCombatRecordOnly(GameHandler game, Session clientSession, Packet packet) {
    log.info(
        "[combat] 0x{} \u4e0a\u62a5 len={}\uff08\u4ec5\u8bb0\u5f55\uff09",
        Integer.toHexString(packet.opcode()).toUpperCase(),
        packet.bodyLength());
  }

  static void onPlayerStatusDelta(GameHandler game, Session clientSession, Packet packet) {
    clientSession
        .stageRoom()
        .combat()
        .onPlayerStatusDelta(
            clientSession,
            "0x" + Integer.toHexString(packet.opcode()).toUpperCase(),
            (number, payload) -> game.ctx.sendPacket(clientSession, new Packet(number, payload)));
  }
}
