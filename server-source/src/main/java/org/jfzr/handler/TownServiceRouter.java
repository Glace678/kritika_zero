// 【模块职责】城镇移动、入村、购物与物品分派。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】跨地图前后按原有 AOI 可见性和会话归属发布。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.feature.DyePointService;
import org.jfzr.feature.PackageUseService;
import org.jfzr.game.EnhanceSync;
import org.jfzr.game.MonsterExperienceSync;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.TownShopSync;
import org.jfzr.game.TutorialProgressSync;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.DyePointCodec;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.MiscProtocolCodec;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.protocol.ShopBusinessFrames;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.protocol.VillageReturnCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.Hex;
import static org.jfzr.handler.GameHandler.log;
import static org.jfzr.handler.OpcodeCatalog.*;

final class TownServiceRouter {
  static void bindInventory(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.positioned("character.skill", (h, s, p) -> h.skills.onPacket(s, p), OP_CHARACTER_SKILL_FEDA,
        OP_CHARACTER_SKILL_F8F0, OP_CHARACTER_SKILL_F395);
    index.positioned("character.equipment", (h, s, p) -> h.equipmentActions.onPacket(s, p),
        OP_CHARACTER_EQUIPMENT_B566, OP_CHARACTER_EQUIPMENT_C43A, OP_CHARACTER_EQUIPMENT_AA2E);
    index.positioned("character.consumable", TownServiceRouter::consumeOrReset, OP_CHARACTER_CONSUMABLE);
    index.positioned("economy.enhance", (h, s, p) -> EnhanceSync.handle(h.ctx, s, p), OP_ECONOMY_ENHANCE);
    index.positioned("economy.shop", (h, s, p) -> TownShopSync.handle(h.ctx, s, p), OP_ECONOMY_SHOP_2878,
        OP_ECONOMY_SHOP_BE87);
    index.game("inventory.move", TownServiceRouter::moveInventoryItem, OP_INVENTORY_MOVE);
    index.game("inventory.pickup", (h, s, p) -> MonsterLootSync.pickup(h.ctx, h.questSync, s, p.body()),
        OP_INVENTORY_PICKUP);
    index.game("inventory.package", (h, s, p) -> PackageUseService.open(h.ctx, s, p), OP_INVENTORY_PACKAGE);
    index.game("inventory.change", (h, s, p) -> h.inventoryActions.handle(s, p),
        OP_INVENTORY_CHANGE_C89D, OP_INVENTORY_CHANGE_E4DA);
    index.game("economy.catalog", TownServiceRouter::onCashProductList, OP_CASH_PRODUCT_LIST);
    index.game("economy.dye", (h, s, p) -> DyePointService.purchase(h.ctx, s, p), OP_ECONOMY_DYE);
  }

  static void notePosition(GameHandler game, Session clientSession, Packet packet) {
    boolean positionSupported = org.jfzr.protocol.LootPositionCodec.supports(packet.opcode());
    if (!clientSession.villageEntry() && positionSupported) {
      var accepted = clientSession.stageRoom().combat().observeMotion(clientSession, packet);
      if (accepted != null) {
        clientSession.stageRoom().waves().onValidatedPosition(
            game.ctx, clientSession, accepted.x(), accepted.z());
      }
    }
    VillageReturnSync.notePosition(clientSession, packet);
    if (game.villagePositions != null && positionSupported) {
      game.villagePositions.changed(clientSession);
    }
    if (game.aoi != null) {
      game.aoi.update(clientSession);
    }
    MonsterLootSync.notePosition(clientSession, packet);
  }

  static void consumeOrReset(GameHandler game, Session session, Packet packet) throws Exception {
    if (!game.skills.onPacket(session, packet)) {
      SessionPreparation.prepareSession(game, session, packet);
      game.features.onUseItem(session, packet);
    }
  }

  static void moveInventoryItem(GameHandler game, Session clientSession, Packet packet) throws Exception {
    log.info(
        "[move] \u2605C2S 0x0C66 Move len={} body={}",
        packet.bodyLength(),
        Hex.toHex(packet.body(), 0, packet.bodyLength()));
    game.features.onMoveItem(clientSession, packet);
  }

  static void onCashProductList(GameHandler game, Session clientSession, Packet packet) {
    log.info("[Game] RequestDirectPurchaseProductInfoList(0x7593) -> 0xB775 + 0xAF3A");
    if (!StagePresentationFrames.legacyReplayFallback()) {
      sendDynamicCashCatalog(game, clientSession);
      return;
    }
    GameBatch.Frame currentFrame = new ServerFrameCatalog(game.ctx).frame(clientSession, 7);
    if (currentFrame == null) {
      log.warn("[Game] legacy frame #7 (0xB775) missing");
      return;
    }
    game.ctx.sendPacket(clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
    if (!clientSession.vipFrameSent()) {
      clientSession.vipFrameSent(true);
      GameBatch.Frame localFrame = new ServerFrameCatalog(game.ctx).frame(clientSession, 156);
      if (localFrame != null) {
        StagePresentationFrames.sendCapturedPacket(
            game, clientSession, new Packet(localFrame.opcode(), localFrame.body()));
      }
    }
  }

  private static void sendDynamicCashCatalog(GameHandler game, Session clientSession) {
    try {
      game.ctx.sendPacket(clientSession, new ShopBusinessFrames(game.ctx).directProducts());
    } catch (RuntimeException ex) {
      log.warn("[Game] dynamic direct-purchase catalog failed", ex);
      game.ctx.sendPacket(
          clientSession, new Packet(3695, RoleListBuilder.wstr("直购商城目录暂时不可用，请稍后重试。")));
      return;
    }
    if (clientSession.vipFrameSent()) {
      return;
    }
    clientSession.vipFrameSent(true);
    long accountId = StagePresentationFrames.resolveDbAccountId(game, clientSession);
    if (accountId <= 0L) {
      return;
    }
    int dyePoints = new SessionValuesDao(game.ctx.database()).dyePoints(accountId);
    game.ctx.sendPacket(clientSession, DyePointCodec.changed(clientSession.account(), dyePoints, null));
  }

  static void resetDungeonStateOnReturnVillage(GameHandler game, Session clientSession) {
    String previousStage = clientSession.currentStage();
    if (clientSession.gate() != null) {
      clientSession.gate().discard("return village");
    }
    clientSession.leaveStageRoom();
    clientSession.combatPlayerHp(-1.0);
    clientSession.combatPlayerMp(-1.0);
    clientSession.combatHits(0);
    clientSession.clearWaveAckCounts();
    clientSession.entrySector(null);
    clientSession.pendingSectorTail(null);
    clientSession.pendingSectorName(null);
    clientSession.pendingLoadEndBody(null);
    clientSession.pendingReopenGate(null);
    clientSession.changeSectorLoadEndSent(false);
    clientSession.combatBossSector(false);
    clientSession.sectorResetStage(null);
    clientSession.clearedSectors().clear();
    log.info("[Game]   ★返回城镇 ⇒ 已重置副本状态（原 stage={}；当前按【全部副本】处理，特定副本豁免待补充）", previousStage);
  }

  static boolean onReturnVillage(GameHandler game, Session clientSession, Packet packet) {
    log.info(
        "[Game] \u2605ReturnVillage(0x943F) \u6536\u5230 body={}",
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 40)));
    CharacterDao.Character currentCharacter =
        clientSession.characterId() > 0
            ? game.ctx.characters().findById((long) clientSession.characterId())
            : null;
    if (currentCharacter == null) {
      log.warn("[Game]   回城失败：session 无有效角色（characterId={}）", clientSession.characterId());
      return false;
    }
    if (clientSession.villageEntry() && clientSession.dungeonRunId() == null) {
      log.warn(
          "[dungeon-return] rejected 0x943F ReturnVillage char={} stage={} reason=already_in_village",
          currentCharacter.id(),
          clientSession.currentStage());
      game.ctx.sendPacket(
          clientSession, new Packet(3695, RoleListBuilder.wstr("当前已在城镇中")));
      return false;
    }
    if (clientSession.gate() != null && clientSession.gate().isOpen()) {
      log.warn(
          "[dungeon-return] rejected 0x943F ReturnVillage char={} stage={} reason=loading_gate_open",
          currentCharacter.id(),
          clientSession.currentStage());
      game.ctx.sendPacket(
          clientSession, new Packet(3695, RoleListBuilder.wstr("场景正在切换，请稍后再试")));
      return false;
    }
    TutorialProgressSync.ReturnGate gate =
        TutorialProgressSync.evaluateReturnVillage(game.ctx, clientSession, currentCharacter);
    if (!gate.allowed()) {
      log.warn(
          "[dungeon-return] rejected 0x943F ReturnVillage char={} stage={} reason={}",
          currentCharacter.id(),
          clientSession.currentStage(),
          gate.reason());
      game.ctx.sendPacket(
          clientSession, new Packet(3695, RoleListBuilder.wstr("请先完成新手教程关卡后再返回城镇")));
      return false;
    }
    MonsterExperienceSync.drain(game.ctx, clientSession);
    resetDungeonStateOnReturnVillage(game, clientSession);
    String text = returnVillageFor(game, currentCharacter);

    StageLicenseDao.ReturnPoint returnPoint =
        currentCharacter == null
            ? null
            : game.ctx.stageLicenses().latestOriginPoint(currentCharacter.id(), text);
    String currentText =
        returnPoint == null ? game.ctx.stageInfos().startingSector(text) : returnPoint.sector();
    clientSession.pendingVillageReturn(returnPoint);
    log.info(
        "[dungeon-return] \u56de\u57ce\u76ee\u7684\u5730={} \uff08\u6765\u6e90={}\uff09",
        text,
        currentCharacter == null
            ? "\u914d\u7f6e\u9ed8\u8ba4"
            : "origin_village/current_village \u94fe");
    recordReturnVillageProgress(game, clientSession, currentCharacter, text, gate.completeTutorial());

    String previousRunId = clientSession.dungeonRunId();
    long previousCharacterId = clientSession.characterId();
    clientSession.dungeonRunId(null);
    MonsterLootSync.purgeRunIfChanged(game.ctx, previousCharacterId, previousRunId, null);
    clientSession.dungeonRunStartedAtMillis(0L);
    clientSession.villageEntry(true);
    clientSession.resetQuestActors();
    clientSession.villageASent(false);
    clientSession.villageCSent(false);
    clientSession.identityFrameSent(false);
    clientSession.currentStage(text);
    clientSession.combatSector(currentText);
    if (clientSession.gate() != null) {
      clientSession.gate().open("ReturnVillage(0x943F)");
    }
    byte[] success =
        VillageReturnCodec.success(
            text, currentText, System.currentTimeMillis() & VillageReturnCodec.MAX_TIMESTAMP_U32);
    game.ctx.sendPacket(clientSession, new Packet(11111, success));
    log.info(
        "[dungeon-return] 0x2B67 ReturnVillage village={} sector={} bytes={} acknowledges=0x943F",
        new Object[] {text, currentText, success.length});
    return true;
  }

  private static void recordReturnVillageProgress(
      GameHandler game,
      Session clientSession,
      CharacterDao.Character currentCharacter,
      String village,
      boolean completeTutorial) {
    if (currentCharacter == null) {
      return;
    }
    try {
      boolean currentState = game.ctx.tutorials().state(currentCharacter.id()).tutorialDone();
      game.ctx.progress().recordVillageEnter(currentCharacter.id(), village, completeTutorial);
      if (!currentState && completeTutorial) {
        TutorialProgressSync.publishCompletion(game.ctx, clientSession, currentCharacter.name());
      }
    } catch (RuntimeException localRuntimeException) {
      log.warn(
          "[Game]   \u8bb0\u5f55\u56de\u6751\u5931\u8d25: {}",
          localRuntimeException.getMessage());
    }
  }

  static String returnVillageFor(GameHandler game, CharacterDao.Character currentCharacter) {
    String village = null;
    if (currentCharacter != null) {
      try {
        village = game.ctx.stageLicenses().latestOriginVillage(currentCharacter.id());
      } catch (RuntimeException runtimeException) {
        log.warn(
            "[Game]   \u8bfb\u53d6\u56de\u57ce\u6765\u6e90\u57ce\u9547\u5931\u8d25: {}",
            runtimeException.getMessage());
      }

      if (village == null || village.isBlank()) {
        try {
          CharacterProgressDao.Progress progress = game.ctx.progress().find(currentCharacter.id());
          if (progress != null
              && progress.currentVillage() != null
              && !progress.currentVillage().isBlank()) {
            village = progress.currentVillage();
          }
        } catch (RuntimeException currentRuntimeException) {
          log.warn(
              "[Game]   \u8bfb\u53d6\u6700\u540e\u6240\u5728\u57ce\u9547\u5931\u8d25: {}",
              currentRuntimeException.getMessage());
        }
      }
    }

    if (village == null || village.isBlank()) {
      village = game.ctx.stageInfos().setting("default_village");
    }
    return village;
  }

  static byte[] joinVillageBody(String firstField, String secondField) {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(64);
    payloadStream.writeBytes(RoleListBuilder.wstr(firstField));
    payloadStream.writeBytes(RoleListBuilder.wstr(secondField));
    return payloadStream.toByteArray();
  }

  static void publishVillageTail(GameHandler game, Session clientSession) {
    if (clientSession.villageCSent()) {
      log.info("[Game]   \u6751\u5e84 C \u6bb5\u5df2\u53d1\u8fc7\uff0c\u8df3\u8fc7");
      return;
    }
    clientSession.villageCSent(true);
    String currentCurrentName = RoleSelection.currentName(game, clientSession);
    int number = 0;

    try (var batch = game.ctx.writeBatch(clientSession)) {
      for (Packet currentPacket : new StageBusinessFrames(game.ctx).fixedNpcs(clientSession)) {
        game.ctx.sendPacket(clientSession, currentPacket);
        number++;
      }

      // Dedicated VillageLoadEnd (0x305A / 12378) sender matching schedule #702 (suppressed in
      // TRACK4_OMIT).
      game.ctx.sendPacket(clientSession, new Packet(F_VILLAGE_LOAD_END, new byte[0]));
      log.info("[Game]   ★已下发 0x305A VillageLoadEnd (0B) —— 通知客户端关闭城镇加载页");

      sendVillageReferences(game, clientSession);
    }

    log.info("[Game]   已回【村庄 C 段】{} 帧（#653-738：CreateNpc×49 + 村庄系统）", number);
  }

  static void sendVillageReferences(GameHandler game, Session clientSession) {
    if (!StagePresentationFrames.legacyReplayFallback()) {
      sendDynamicVillageTail(game, clientSession);
      return;
    }
    ServerFrameCatalog villageCatalog = new ServerFrameCatalog(game.ctx);
    for (int index = 653; index <= 738; index++) {
      int opcodeAt = ServerFrameCatalog.opcodeAt(index);
      if (opcodeAt != 27988 && opcodeAt != 24299 && opcodeAt != 3872) {
        GameBatch.Frame refFrame = villageCatalog.frame(clientSession, index);
        if (refFrame != null) {
          StagePresentationFrames.sendCapturedPacket(game, clientSession, new Packet(refFrame.opcode(),
              refFrame.body()));
        }
      }
    }
  }

  private static void sendDynamicVillageTail(GameHandler game, Session clientSession) {
    game.ctx.sendPacket(
        clientSession,
        new Packet(55654, NativeStructuredCodec.encode(55654, NativeStructuredCodec.absentState(55654))));
    game.ctx.sendPacket(
        clientSession,
        new Packet(
            27309,
            StageLifecycleNativeCodec.encode(
                27309,
                Map.of(
                    "ActorSerial", Integer.toUnsignedLong(clientSession.playerSerial()),
                    "StatusBundle", List.of(),
                    "IsRevive", 0L))));
    game.ctx.sendPacket(
        clientSession,
        new Packet(8730, StatusBundleCodec.build(clientSession.playerSerial(), Map.of())));
    game.ctx.sendPacket(
        clientSession,
        new Packet(32185, MiscProtocolCodec.encode(32185, Map.of("PlayerList", List.of()))));
  }

  private static boolean isVisibleOtherPlayer(Session viewer, Session other) {
    return other != null
        && other != viewer
        && other.channel() != null
        && other.channel().isActive()
        && other.identityFrameSent()
        && other.characterId() > 0
        && (other.stageRoom() == viewer.stageRoom()
            || other.villageEntry() && viewer.villageEntry())
        && Objects.equals(other.currentStage(), viewer.currentStage())
        && Objects.equals(other.combatSector(), viewer.combatSector());
  }

  static void sendActualOtherPlayers(GameHandler game, Session clientSession) {
    RoleBusinessFrames roleBusinessFrames = new RoleBusinessFrames(game.ctx);
    List<Map<String, Object>> entries = new ArrayList<>();
    for (Session currentClientSession :
        game.aoi == null
            ? game.ctx.sessions().byStage(Stage.GAME)
            : game.aoi.candidates(clientSession, game.ctx.sessions())) {
      if (!isVisibleOtherPlayer(clientSession, currentClientSession)) {
        continue;
      }
      try {
        RoleBusinessFrames.Scene scene = currentClientSession.sceneIdentity();
        float[] floatArray = currentClientSession.scenePosition();
        float[] currentFloatArray = currentClientSession.sceneDirection();
        if (scene == null
            || floatArray == null
            || currentFloatArray == null
            || scene.actorSerial() != currentClientSession.playerSerial()) {
          continue;
        }
        CharacterDao.Character currentCharacter =
            game.ctx.characters().findById((long) currentClientSession.characterId());
        if (currentCharacter == null) {
          continue;
        }
        RoleBusinessFrames.Scene currentScene = sceneAt(scene, floatArray, currentFloatArray);
        game.ctx.sendPacket(
            clientSession,
            roleBusinessFrames.otherPlayer(
                roleBusinessFrames.snapshot(
                    currentClientSession.account(), currentCharacter, currentClientSession.villageEntry()),
                currentScene));
        entries.add(VillagePositionStream.entry(scene.actorSerial(), floatArray, currentFloatArray));
        subscribePosition(game, clientSession, currentClientSession, scene, floatArray, currentFloatArray);
      } catch (RuntimeException failure) {
        log.warn(
            "[Game] failed to sync other player viewer={} peer={} characterId={}: {}",
            clientSession.id(), currentClientSession.id(), currentClientSession.characterId(),
            failure.getMessage(), failure);
      }
    }
    if (!entries.isEmpty()) {
      game.ctx.sendPacket(
          clientSession,
          new Packet(3872, StageLifecycleNativeCodec.encode(3872, Map.of("Positions", entries))));
    }
  }

  static void subscribePosition(GameHandler game,
      Session viewer, Session actor, RoleBusinessFrames.Scene scene, float[] position, float[] direction) {
    if (game.villagePositions != null) {
      game.villagePositions.introduced(viewer, actor, scene, position, direction);
    }
  }

  static RoleBusinessFrames.Scene sceneAt(
      RoleBusinessFrames.Scene scene, float[] position, float[] direction) {
    return new RoleBusinessFrames.Scene(
        scene.actorSerial(),
        scene.objectType(),
        scene.collisionGroup(),
        scene.team(),
        position[0],
        position[1],
        position[2],
        direction[0],
        direction[1],
        direction[2],
        scene.sx(),
        scene.sy(),
        scene.sz(),
        scene.randomSeed(),
        scene.stageMaster(),
        scene.village());
  }
}
