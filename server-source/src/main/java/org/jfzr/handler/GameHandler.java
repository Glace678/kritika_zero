package org.jfzr.handler;

import io.netty.util.concurrent.ScheduledFuture;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.DyePointService;
import org.jfzr.feature.EquipmentActions;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.feature.GoldSender;
import org.jfzr.feature.InventoryActions;
import org.jfzr.feature.InventoryTemplateSender;
import org.jfzr.feature.PackageUseService;
import org.jfzr.feature.SkillActions;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.GameContext;
import org.jfzr.game.GuildHandler;
import org.jfzr.game.MailInboxSync;
import org.jfzr.game.MonsterExperienceSync;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.QuestSync;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.StageLicenseSync;
import org.jfzr.game.StageSegmentSynthesizer;
import org.jfzr.game.StageServiceNpcSync;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.game.TownTravelSync;
import org.jfzr.game.TutorialProgressSync;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.ClientUplinkTable;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.EquipmentBuilder;
import org.jfzr.protocol.FcaaProbe;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.InventoryBuilder;
import org.jfzr.protocol.LoginTailFrames;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.PlayerManagement;
import org.jfzr.protocol.PromotionTrialSync;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.QuickSlotBuilder;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.protocol.SkillBarChangePacket;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.protocol.TutorialStages;
import org.jfzr.protocol.VillageReturnCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GameHandler implements StageHandler {
  private static final int INITIAL_SKILL_LEVEL = 1;
  private static final int FIRST_SKILL_SLOT = 1;
  private static final Logger log = LoggerFactory.getLogger(GameHandler.class);
  private static final int OP_SWITCH_CHANNEL = 46725;
  private static final int OP_REQUEST_SWITCH_CHANNEL = 4761;
  private static final int OP_SECOND_PASSWORD = 48859;
  private static final int OP_CASH_PRODUCT_LIST = 30099;
  private static final int F_CASH_PRODUCT_LIST = 46965;
  private static final int OP_LIST_PLAYERS = 58300;
  private static final int OP_STAGE_ENTER = 26606;
  private static final int OP_STAGE_ENTER_MID = 53775;
  private static final int OP_GUIDE_REPORT = 53327;
  private static final int OP_QUEST_COMPLETED = 13090;
  private static final int OP_REQUEST_SERVER_TIME = 43611;
  private static final int F_SET_TUTORIAL = 62966;
  private static final int F_REMOVE_TUTORIAL = 9147;
  private static final int OP_STAGE_LOAD_REQUEST = 65175;
  private static final int F_CREATE_PLAYER_ACTOR = 7641;
  private static final int OP_STAGE_LOAD_REPORT = 36188;
  private static final int OP_ACTORS_LOADED = 36915;
  private static final int OP_SYNC_PROGRESS = 2828;
  private static final int F_SYNC_PROGRESS = 4456;
  private static final int F_JOIN_VILLAGE = 42021;
  private static final int OP_CREATE_PLAYER = 52247;
  private static final int OP_DELETE_PLAYER = 14686;
  private static final int OP_RESTORE_PLAYER = 27262;
  private static final int F_CREATE_PLAYER = 1230;
  private static final int F_DELETE_PLAYER = 43570;
  private static final int F_RESTORE_PLAYER = 11629;
  private static final int OP_SELECT_PLAYER = 36015;
  private static final int OP_RETURN_VILLAGE = 37951;
  private static final int F_RETURN_VILLAGE = 41973;
  private static final int OP_STAGE_CLEAR = 15295;
  private static final int F_STAGE_CLEAR = 8773;
  private static final int F_ALL_LOAD_END = 5623;
  private static final int F_VILLAGE_LOAD_END = 12378;
  private static final int OP_REQUEST_PROJECTILE_HIT = 42680;
  private static final int OP_USE_SKILL = 43422;
  private static final int OP_SKILL_ACTION_SYNC = 16108;
  private static final int OP_START_STATUS_DELTA = 29041;
  private static final int OP_CHANGE_STATUS = 2522;
  private static final int F_CHANGE_HP_RESULT = 59254;
  private static final long ALL_LOAD_END_DELAY_MS = 50L;
  private static final long TUTORIAL_A_FALLBACK_MS =
      Long.getLong("jfzr.tutorialAFallbackMs", 30000L);
  @Deprecated private static final long TUTORIAL_A_DELAY_MS = 1500L;
  private static final long JOIN_VILLAGE_FALLBACK_MS =
      Long.getLong("jfzr.joinVillageFallbackMs", 45000L);
  private static final long JOIN_VILLAGE_DELAY_MS = Long.getLong("jfzr.joinVillageDelayMs", 6000L);
  private final GameContext ctx;
  private final FeatureHandler features;
  private final InventoryActions inventoryActions;
  private final EquipmentActions equipmentActions;
  private final QuestSync questSync;
  private final StageSettlementSync stageSettlement;
  private static final int CREATE_DEFAULT_LEVEL = 1;
  private static final boolean EXTRA_SWITCH_FRAMES =
      Boolean.parseBoolean(System.getProperty("jfzr.extraSwitchFrames", "true"));
  private static final boolean SWITCH_LOAD_END =
      Boolean.parseBoolean(System.getProperty("jfzr.switchLoadEnd", "true"));
  private static final boolean SECTOR_SWITCH_ENABLED =
      Boolean.parseBoolean(System.getProperty("jfzr.sectorSwitch", "true"));
  private static final boolean WARP_UPLINK_LOG =
      Boolean.parseBoolean(System.getProperty("jfzr.warpUplinkLog", "true"));
  private static final boolean OFFICIAL_ONLY =
      Boolean.parseBoolean(System.getProperty("jfzr.officialOnly", "false"));
  private static final boolean FCAA_PROBE =
      Boolean.parseBoolean(System.getProperty("jfzr.fcaaProbe", "false"));
  private static final long FCAA_PROBE_INTERVAL_MS =
      Long.getLong("jfzr.fcaaProbeIntervalMs", 5000L);
  private static final int OP_CREATE_NPC = 27988;
  private static final int OP_QUEST_ACCEPT = 1202;
  private static final int OP_LOCATION_CONDITION = 54906;
  private static final int OP_LOCATION_CONDITION_RESULT = 31693;
  private static final int OP_DESTROY_ACTORS_S2C = 19648;
  private static final int OP_UPDATE_LAST_MAIN_QUEST = 38903;
  private static final int OP_SET_QUEST_STATES = 4227;
  private static final int OP_QUEST_UPDATE_NOTICE_C2S = 61406;
  private static final int NOTICE_LIST_TAG = 960289610;
  private static final int QUEST_STATE_FIELD_TAG = 57287;
  private static final int QUEST_STATE_CONTAINER_TAG = 52878;
  private static final int NPC_FRAME_SERIAL_OFF = 58;

  private final org.jfzr.net.aoi.SpatialAoiGrid.Scenes aoi =
      Boolean.getBoolean("jfzr.p9.aoi") ? new org.jfzr.net.aoi.SpatialAoiGrid.Scenes() : null;

  private final org.jfzr.admin.SqliteWriteBatchEngine endgameLane;

  public GameHandler(GameContext inputCtx) {
    this(inputCtx, null);
  }

  public GameHandler(GameContext inputCtx, org.jfzr.admin.SqliteWriteBatchEngine lane) {
    this.endgameLane = lane;
    this.ctx = inputCtx;
    this.features = inputCtx.features();
    this.inventoryActions = new InventoryActions(inputCtx);
    this.equipmentActions = new EquipmentActions(inputCtx);
    this.questSync = new QuestSync(inputCtx);
    this.stageSettlement = new StageSettlementSync(inputCtx);
  }

  private void sendCapturedPacket(Session clientSession, Packet packet) {
    if (packet.opcode() != 54262) {
      if (!QuestCodec.ownsSnapshotOpcode(packet.opcode())) {
        if (packet.opcode() != 59898) {
          if (packet.opcode() == 61962 && clientSession.currentStage() != null) {
            packet =
                new Packet(
                    packet.opcode(),
                    RoleListBuilder.replaceAllWStrings(
                        packet.body(),
                        this.ctx.stageInfos().setting("capture_stage"),
                        clientSession.currentStage()));
          }

          this.ctx.sendPacket(clientSession, packet);
        }
      }
    }
  }

  @Override
  public Stage stage() {
    return Stage.GAME;
  }

  @Override
  public void onConnect(Session clientSession) {
    // The gateway handoff binds this connection; accepting a TCP socket is not authentication.
    this.ctx.sendWhoAreYou(clientSession, 2);
  }

  @Override
  public void onPacket(Session clientSession, Packet packet) {
    if (clientSession.account().isEmpty()) {
      if (packet.opcode() != 46725
          || !this.ctx.loginFrames().claimSwitch(clientSession, packet.body())) {
        log.warn("[Game] Invalid or expired channel transfer");
        clientSession.channel().close();
        return;
      }
    } else if (packet.opcode() == 46725) {
      clientSession.channel().close();
      return;
    }
    try (GameBatch.Scope scope = GameBatch.forSession(this.ctx, clientSession)) {
      this.handlePacket(clientSession, packet);
    }
  }

  private void handlePacket(Session clientSession, Packet packet) {
    if (org.jfzr.feature.Phase9GameplayRouter.handle(
        this.ctx, clientSession, packet, endgameLane)) {
      return;
    }

    if (org.jfzr.feature.P4FeatureRouter.handle(this.ctx, clientSession, packet)) {
      return;
    }

    if (!clientSession.villageEntry()
        && org.jfzr.protocol.LootPositionCodec.supports(packet.opcode())) {
      clientSession.stageRoom().combat().observeMotion(clientSession, packet);
    }

    VillageReturnSync.notePosition(clientSession, packet);
    if (aoi != null) {
      aoi.update(clientSession);
    }

    MonsterLootSync.notePosition(clientSession, packet);
    if (org.jfzr.game.EnhanceSync.handle(this.ctx, clientSession, packet)) {
      return;
    }

    if (org.jfzr.game.TownShopSync.handle(this.ctx, clientSession, packet)) {
      return;
    }

    if (org.jfzr.economy.EconomyPacketRouter.tryHandle(this.ctx, clientSession, packet)) {
      return;
    }

    if (SessionSelectionSync.onPacket(this.ctx, clientSession, packet)) {
      return;
    }
    if (MailInboxSync.onPacket(this.ctx, clientSession, packet)) {
      return;
    }
    if (TownTravelSync.onPacket(this.ctx, clientSession, packet)) {
      return;
    }
    if (new GuildHandler(this.ctx).handle(clientSession, packet.opcode(), packet.body())) {
      return;
    }
    if (packet.opcode() == 50784) {
      if (packet.bodyLength() == 0 || packet.bodyLength() == 3) {
        var tower = clientSession.stageRoom().combat().tower();
        if (tower == null) {
          StageServiceNpcSync.publish(this.ctx, clientSession);
        } else {
          tower.publishService(this.ctx, clientSession);
        }
      }
      return;
    }
    if (new SkillActions(this.ctx).onPacket(clientSession, packet)) {
      return;
    }
    if (this.equipmentActions.onPacket(clientSession, packet)) {
      return;
    }
    if (!clientSession.keepAliveStarted()) {
      clientSession.keepAliveStarted(true);
      this.ctx.startKeepAlive(clientSession);
    }

    if (FCAA_PROBE && packet.opcode() == 4985) {
      long currentTimeMillis = System.currentTimeMillis();
      if (currentTimeMillis - clientSession.diagnosticProbeMillis() >= FCAA_PROBE_INTERVAL_MS) {
        clientSession.diagnosticProbeMillis(currentTimeMillis);
        byte[] build = FcaaProbe.build();
        this.ctx.sendRaw(clientSession, build);
        log.info(
            "[Game] ★FCAA 探针已下发（{}）—— 请在 x64dbg 断点 008FF5AA/0043A9B7 观测",
            FcaaProbe.describe(build));
      }
    }

    this.dumpUplink(packet.opcode(), packet.body());

    dispatchRegisteredUplink(clientSession, packet);
  }

  private void dispatchRegisteredUplink(Session clientSession, Packet packet) {
    try {
      routeKnownGameUplink(clientSession, packet);
    } catch (Throwable failure) {
      log.error(
          "[Game] ★处理 op=0x{} 抛异常（已吞掉，保持连接）: {}",
          Integer.toHexString(packet.opcode()).toUpperCase(),
          failure.toString());
      log.error(
          "[Game]   \u5b8c\u6574\u5e27 hex={}", Hex.toHex(packet.body(), 0, packet.bodyLength()));

      for (StackTraceElement stackTraceElement : failure.getStackTrace()) {
        log.error("[Game]     at {}", stackTraceElement);
      }
    }
  }

  private void routeKnownGameUplink(Session clientSession, Packet packet) throws Exception {
    switch (packet.opcode()) {
      case 141 -> this.questSync.giveUp(clientSession, packet.body());
      case 312 -> completeAndPublishLicenses(clientSession, packet);
      case 1202 -> acceptAndPublishLicenses(clientSession, packet);
      case 2522, 29041 -> this.onCombatRecordOnly(clientSession, packet);
      case 2828 -> this.onSyncProgress(clientSession, packet);
      case 3174 -> moveInventoryItem(clientSession, packet);
      case 4761 -> this.onRequestSwitchChannel(clientSession, packet);
      case 5827 -> recordIfUnhandled(clientSession, packet);
      case 6941 -> this.onStageReward(clientSession, packet);
      case 13090 -> this.questSync.completedList(clientSession);
      case 14686 -> this.onDeletePlayer(clientSession, packet);
      case 15289 -> PromotionTrialSync.createNpc(this.ctx, clientSession, packet.body());
      case 15295 -> this.onStageClear(clientSession, packet);
      // Only an earned floor can issue a draw.
      case 33474 -> clientSession.stageRoom().combat().claimTowerBuff(packet.body());
      case 43422 -> applySkillAndPublishMana(clientSession, packet);
      // Presentation activity only.
      case 49002, 16108 -> this.onCombatRecordOnly(clientSession, packet);
      case 16273, 23526, 25353, 32119, 38279, 39909, 47580, 49569, 49933, 60853 ->
          this.features.onUplink(clientSession, packet);
      case 48993 -> org.jfzr.game.ReviveSync.handle(this.ctx, clientSession, packet.body());
      case 22987 -> this.onRequestAdditionalNpcPop(clientSession, packet);
      case 26069 -> this.onEnterPopStageWarpGate(clientSession, packet);
      case 26550, 43086 -> StageLicenseSync.publish(this.ctx, clientSession);
      case 26606 -> this.onStageEnter(clientSession, packet);
      case 27262 -> this.onRestorePlayer(clientSession, packet);
      case 30099 -> this.onCashProductList(clientSession, packet);
      case 30122 -> this.onStepInWarpGate(clientSession, packet);
      case 33371 -> MonsterLootSync.pickup(this.ctx, clientSession, packet.body());
      case 35926 -> this.onDestroyActors(clientSession, packet);
      case 36015 -> this.onSelectPlayer(clientSession, packet);
      case 36188, 36915 -> this.onStageLoaded(clientSession, packet);
      case 37951 -> this.onReturnVillage(clientSession, packet);
      case 38875 -> this.ctx.loginFrames().clearInputCommandReset(clientSession, packet);
      case 42680 -> this.onProjectileHit(clientSession, packet);
      case 43611 -> this.onRequestServerTime(clientSession, packet);
      case 45342 -> PackageUseService.open(this.ctx, clientSession, packet);
      case 46725 -> this.onSwitchChannel(clientSession, packet);
      case 48017 -> this.questSync.completedForNpc(clientSession, packet.body());
      case 48065 -> this.features.onUseItem(clientSession, packet);
      case 48859 -> this.onSecondPassword(clientSession, packet);
      case 51026 -> this.questSync.completeBatch(clientSession, packet.body());
      case 51357, 58586 -> this.inventoryActions.handle(clientSession, packet);
      case 52247 -> this.onCreatePlayer(clientSession, packet);
      case 53327 -> this.onGuideReport(clientSession, packet);
      case 53775 -> this.onStageEnterMid(clientSession, packet);
      case 54906 -> this.onLocationConditionAchieve(clientSession, packet);
      case 55123 -> this.onChangeSector(clientSession, packet);
      case 57398 -> DyePointService.purchase(this.ctx, clientSession, packet);
      case 58300 -> this.onListPlayers(clientSession, packet);
      case 61406 -> this.questSync.updateNotice(clientSession, packet.body());
      case 65175 -> this.onStageLoadRequest(clientSession, packet);
      case 65242 -> this.onSkillBarChange(clientSession, packet);
      // P12: structured combat report decode; record semantics, no reply frames.
      case 1201, 12148, 18750, 36796 ->
          org.jfzr.feature.P12CombatReports.handle(this.ctx, clientSession, packet);
      default -> {
        if (!org.jfzr.feature.P12WaveRouter.tryHandle(this.ctx, clientSession, packet)) {
          noteUnroutedInput(packet);
        }
      }
    }
  }

  private void completeAndPublishLicenses(Session clientSession, Packet packet) throws Exception {
    this.questSync.complete(clientSession, packet.body());
    StageLicenseSync.publish(this.ctx, clientSession);
  }

  private void acceptAndPublishLicenses(Session clientSession, Packet packet) throws Exception {
    this.questSync.accept(clientSession, packet.body());
    StageLicenseSync.publish(this.ctx, clientSession);
  }

  private void moveInventoryItem(Session clientSession, Packet packet) throws Exception {
    log.info(
        "[move] \u2605C2S 0x0C66 Move len={} body={}",
        packet.bodyLength(),
        Hex.toHex(packet.body(), 0, packet.bodyLength()));
    this.features.onMoveItem(clientSession, packet);
  }

  private void recordIfUnhandled(Session clientSession, Packet packet) throws Exception {
    if (!this.features.onUplink(clientSession, packet)) {
      this.onCombatRecordOnly(clientSession, packet);
    }
  }

  private void applySkillAndPublishMana(Session clientSession, Packet packet) throws Exception {
    if (clientSession.stageRoom().combat().useSkill(clientSession, packet.body())) {
      this.ctx.sendPacket(
          clientSession,
          new Packet(
              8730,
              org.jfzr.protocol.StatusBundleCodec.build(
                  clientSession.playerSerial(),
                  java.util.Map.of("Mp", clientSession.combatPlayerMp()))));
    }
  }

  private void noteUnroutedInput(Packet packet) throws Exception {

    int opcode = packet.opcode();
    if (ClientUplinkTable.known(opcode)) {
      int disposition = ClientUplinkTable.disposition(opcode);
      log.info(
          "[Game] \u5df2\u767b\u8bb0\u4e0a\u884c op=0x{} [{}] \u5904\u7f6e={} len={} body={}",
          new Object[] {
            Integer.toHexString(opcode).toUpperCase(),
            ClientUplinkTable.name(opcode),
            disposition == 1 ? "\u9700\u5e94\u7b54" : "\u53ea\u8bb0\u5f55",
            packet.bodyLength(),
            Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 48))
          });
      log.debug("[Game]   \u5907\u6ce8: {}", ClientUplinkTable.note(opcode));
    } else {
      this.ctx.recordUnhandledOpcode(opcode);
      this.dumpUplink(opcode, packet.body());
      log.info(
          "[Game] \u672a\u5b9e\u73b0 op=0x{} len={} body={}",
          new Object[] {
            Integer.toHexString(opcode).toUpperCase(),
            packet.bodyLength(),
            Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 80))
          });
    }
  }

  private void onSwitchChannel(Session clientSession, Packet packet) {
    log.info("[Game] Accepted channel handoff");

    for (int index = 1; index <= 5; index++) {
      GameBatch.Frame currentFrame = new ServerFrameCatalog(this.ctx).frame(clientSession, index);
      if (currentFrame == null) {
        log.warn("[Game]   \u5f15\u5bfc\u5e27 #{} \u7f3a\u5931", index);
      } else {
        this.sendCapturedPacket(
            clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
      }
    }

    log.info(
        "[Game] \u5f15\u5bfc\u5e27\u5df2\u4e0b\u53d1\uff08\u542b 0xBF8A SwitchChannel"
            + " \u786e\u8ba4\uff09");
    this.registerAvailableQuests(clientSession, false);
  }

  private void onRequestSwitchChannel(Session clientSession, Packet packet) {
    String leadingWString = PlayerManagement.readLeadingWString(packet.body());
    log.info(
        "[Game] ★RequestSwitchChannel(开始游戏) channelId='{}' body={} → 回 0xBF8A 切频道确认",
        leadingWString,
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 60)));
    GameBatch.Frame currentFrame = new ServerFrameCatalog(this.ctx).frame(clientSession, 4);
    if (currentFrame == null) {
      log.warn(
          "[Game]   \u5f15\u5bfc\u5e27 #4 (0xBF8A) \u7f3a\u5931\uff0c\u65e0\u6cd5\u5e94\u7b54");
    } else {
      this.sendCapturedPacket(
          clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
      log.info(
          "[Game]   已回 0xBF8A SwitchChannel ({}B) —— 客户端应解除 Lock 并进入频道",
          currentFrame.body().length);
      if (clientSession.enter151Pending()) {
        log.info("[Game]   ★检测到 SDB 就绪（0x1299）⇒ 放行挂账的 #151 JoinVillage");
        this.sendEnter151IfPending(clientSession);
      }
    }
  }

  private void onSecondPassword(Session clientSession, Packet packet) {
    log.info("[Game] RequestSecondPasswordState \u2192 \u56de #6 0xEF98");
    GameBatch.Frame currentFrame = new ServerFrameCatalog(this.ctx).frame(clientSession, 6);
    if (currentFrame != null) {
      this.sendCapturedPacket(
          clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
    }
  }

  private void onCashProductList(Session clientSession, Packet packet) {
    log.info("[Game] RequestDirectPurchaseProductInfoList(0x7593) → 回 0xB775 商品表 + 0xAF3A 账号变更");
    GameBatch.Frame currentFrame = new ServerFrameCatalog(this.ctx).frame(clientSession, 7);
    if (currentFrame == null) {
      log.warn("[Game]   \u5e27\u5e93 #7 (0xB775) \u7f3a\u5931\uff0c\u65e0\u6cd5\u5e94\u7b54");
    } else {
      this.ctx.sendPacket(clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
      log.info("[Game]   \u5df2\u56de 0xB775 ({}B)", currentFrame.body().length);
      if (!clientSession.vipFrameSent()) {
        clientSession.vipFrameSent(true);
        GameBatch.Frame localFrame = new ServerFrameCatalog(this.ctx).frame(clientSession, 156);
        if (localFrame != null) {
          this.sendCapturedPacket(
              clientSession, new Packet(localFrame.opcode(), localFrame.body()));
          log.info(
              "[Game]   \u5df2\u56de 0xAF3A OnAccountChangeInfos ({}B) \u2014\u2014"
                  + " VIP/\u8d26\u53f7\u53d8\u66f4",
              localFrame.body().length);
        } else {
          log.warn("[Game]   \u5e27\u5e93 #156 (0xAF3A) \u7f3a\u5931");
        }
      }
    }
  }

  private void onListPlayers(Session clientSession, Packet packet) {
    clientSession.characterId(-1);
    clientSession.equipmentSnapshot(null);
    clientSession.equipmentPublishedRevision(null);
    clientSession.actorStatusPublishedRevision(null);
    clientSession.actorStatusValues(Map.of());
    clientSession.identityFrameSent(false);
    String currentAccount = clientSession.account();
    log.info(
        "[Game] ★ListPlayers 收到 account='{}' body={} → 本地构造角色列表",
        currentAccount,
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 40)));
    this.pushRoleList(clientSession, currentAccount);
  }

  private void pushRoleList(Session clientSession, String loginId) {
    clientSession.equipmentListRevisions().clear();
    List<CharacterDao.Character> characterList =
        loginId.isEmpty() ? List.of() : this.ctx.characters().listByLogin(loginId);
    List<CharacterDao.Character> visibleCharacters =
        characterList.stream()
            .filter(
                inputCharacter ->
                    !this.ctx.characters().isDeleteExpired(loginId, inputCharacter.name()))
            .toList();
    log.info(
        "[Game] \u5e93\u4e2d\u89d2\u8272 {} \u4e2a: {}",
        visibleCharacters.size(),
        visibleCharacters.stream().map(CharacterDao.Character::name).toList());
    int roleListLimit = Integer.getInteger("jfzr.roleListMax", 0);
    if (roleListLimit > 0 && visibleCharacters.size() > roleListLimit) {
      log.info(
          "[Game]   ★角色列表按 jfzr.roleListMax={} 截断：{} → {}（其余视为副角色，不发给客户端 UI）",
          new Object[] {roleListLimit, visibleCharacters.size(), roleListLimit});
      visibleCharacters = visibleCharacters.stream().limit((long) roleListLimit).toList();
    }

    for (int index = 8; index <= 12; index++) {
      GameBatch.Frame currentFrame = new ServerFrameCatalog(this.ctx).frame(clientSession, index);
      if (currentFrame != null) {
        this.sendCapturedPacket(
            clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
      }
    }

    GameBatch.Frame loginFrame = new ServerFrameCatalog(this.ctx).frame(clientSession, 13);
    if (loginFrame != null) {
      byte[] loginPayload = RoleListBuilder.wstr(loginId);
      this.sendCapturedPacket(clientSession, new Packet(loginFrame.opcode(), loginPayload));
    }

    RoleBusinessFrames roleBusinessFrames = new RoleBusinessFrames(this.ctx);

    for (CharacterDao.Character currentCharacter :
        (java.lang.Iterable<CharacterDao.Character>)
            (java.lang.Iterable<?>) (visibleCharacters)) {
      RoleBusinessFrames.Snapshot currentSnapshot =
          roleBusinessFrames.listSnapshot(loginId, currentCharacter, true);
      clientSession.equipmentSnapshot(currentSnapshot.equipment());
      List<Packet> packetList = roleBusinessFrames.listFive(currentSnapshot);

      for (int opcode : new int[] {15240, 15724, 56648, 16326, 48117}) {
        Packet packet =
            packetList.stream()
                .filter(inputPacket -> inputPacket.opcode() == opcode)
                .findFirst()
                .orElseThrow();
        this.ctx.sendPacket(clientSession, packet);
      }

      clientSession
          .equipmentListRevisions()
          .put(currentCharacter.id(), currentSnapshot.equipment().revision());
    }

    for (int currentIndex = 29; currentIndex <= 30; currentIndex++) {
      GameBatch.Frame frame2 = new ServerFrameCatalog(this.ctx).frame(clientSession, currentIndex);
      if (frame2 != null) {
        this.sendCapturedPacket(clientSession, new Packet(frame2.opcode(), frame2.body()));
      }
    }

    log.info(
        "[Game] \u89d2\u8272\u5217\u8868\u672c\u5730\u6784\u9020\u5b8c\u6210\uff08\u89d2\u8272 {}"
            + " \u4e2a\uff09",
        visibleCharacters.size());
    finishRoleList(clientSession);
  }

  private void finishRoleList(Session clientSession) {
    var entries = LoginTailFrames.build(this.ctx, clientSession);

    for (LoginTailFrames.Item item : entries) {
      this.sendCapturedPacket(clientSession, new Packet(item.opcode(), item.body()));
    }

    log.info("[Game] business login tail sent: {}", entries.size());
    CharacterDao.Character localCharacter = this.charOf(clientSession);
    clientSession.equipmentSnapshot(
        localCharacter == null ? null : this.ctx.equipment().snapshot(localCharacter.id()));
    this.startEquipmentWatch(clientSession);
  }

  private void onCreatePlayer(Session clientSession, Packet packet) {
    String loginName = clientSession.account();
    byte[] creationBytes = packet.body();
    String requestedName = PlayerManagement.readLeadingWString(creationBytes);
    int classType = PlayerManagement.parseClassType(creationBytes, requestedName);
    int playerGender = PlayerManagement.parsePlayerGender(creationBytes, requestedName);
    int[] appearance = PlayerManagement.parseAppearance(creationBytes, requestedName);
    int[] appearanceColors = PlayerManagement.parseAppearanceColors(creationBytes, requestedName);
    PlayerManagement.Customizing customizing =
        PlayerManagement.parseCustomizing(creationBytes, requestedName);
    if (customizing == null) {
      this.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return;
    }
    String classCode = classType > 0 ? this.ctx.classCodeOf(classType) : null;
    logCreationRequest(
        loginName,
        requestedName,
        classType,
        classCode,
        playerGender,
        creationBytes,
        appearance,
        appearanceColors);
    int nextFreeSlot = availableCreationSlot(clientSession, loginName, requestedName, classType);
    if (nextFreeSlot < 0) {
      return;
    }
    createAtFreeSlot(
        clientSession,
        loginName,
        nextFreeSlot,
        requestedName,
        classType,
        playerGender,
        classCode,
        appearance,
        appearanceColors,
        customizing);
  }

  private static void logCreationRequest(
      String loginName,
      String requestedName,
      int classType,
      String classCode,
      int playerGender,
      byte[] creationBytes,
      int[] appearance,
      int[] appearanceColors) {
    String genderLabel;
    if (playerGender == 1) {
      genderLabel = "\u7537";
    } else {
      if (playerGender == 2) {
        genderLabel = "\u5973";
      } else {
        genderLabel = "?";
      }
    }
    log.info(
        "[Game] ★CreatePlayer 账号='{}' 角色名='{}' ClassType={} ({}) 性别={} bodyLen={} body={}",
        new Object[] {
          loginName,
          requestedName,
          classType,
          classCode,
          genderLabel,
          creationBytes.length,
          Hex.toHex(creationBytes, 0, Math.min(creationBytes.length, 96))
        });
    if (appearance != null) {
      log.info("[Game]   \u5916\u89c2\u90e8\u4ef6 hash={}", Arrays.toString(appearance));
    }

    if (appearanceColors != null) {
      log.info("[Game]   \u914d\u8272(c1,c2)={}", Arrays.toString(appearanceColors));
    }
  }

  private void createAtFreeSlot(
      Session clientSession,
      String loginName,
      int nextFreeSlot,
      String requestedName,
      int classType,
      int playerGender,
      String classCode,
      int[] appearance,
      int[] appearanceColors,
      PlayerManagement.Customizing customizing) {
    CharacterDao.Character currentCharacter =
        this.ctx
            .characters()
            .create(
                loginName, nextFreeSlot, requestedName, classType, 1, appearance, appearanceColors);
    if (currentCharacter == null) {
      log.error(
          "[Game]   \u521b\u5efa\u843d\u5e93\u5931\u8d25\uff1a\u8d26\u53f7='{}'"
              + " \u89d2\u8272\u540d='{}'",
          loginName,
          requestedName);
      this.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return;
    }
    if (playerGender > 0) {
      this.ctx.characters().updateGender(currentCharacter.id(), playerGender);
    }

    this.ctx.equipment().ensureDefaults(currentCharacter.id(), classType);
    this.ctx.classSkills().ensureInitialSkills(currentCharacter.id(), classCode);
    new RoleBusinessFrames(this.ctx).saveCustomizing(currentCharacter.id(), customizing);
    byte[] payload = CreateReplyBuilder.buildOk(this.ctx, loginName, currentCharacter);
    if (payload == null) {
      log.error("[Game]   0x04CE 模板不可用（{}）—— 退化为失败短应答，避免客户端读穿崩溃", CreateReplyBuilder.source());
      payload = CreateReplyBuilder.buildNg(6);
    }

    this.ctx.sendPacket(clientSession, new Packet(1230, payload));
    log.info(
        "[Game] ✔ 角色已创建 slot={} id={} 名字='{}' ClassType={} 等级={} 应答={}B",
        new Object[] {
          nextFreeSlot, currentCharacter.id(), requestedName, classType, 1, payload.length
        });
    this.pushRoleList(clientSession, loginName);
  }

  private int availableCreationSlot(
      Session clientSession, String loginName, String requestedName, int classType) {
    if (requestedName == null || requestedName.isBlank()) {
      log.warn(
          "[Game]  "
              + " \u521b\u5efa\u88ab\u62d2\uff1a\u8bf7\u6c42\u91cc\u89e3\u6790\u4e0d\u51fa\u89d2\u8272\u540d");
      this.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return -1;
    }
    if (this.ctx.characters().nameExists(loginName, requestedName)) {
      log.warn(
          "[Game]   \u521b\u5efa\u88ab\u62d2\uff1a\u89d2\u8272\u540d '{}' \u5df2\u5b58\u5728",
          requestedName);
      this.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return -1;
    }
    byte maxCharacters = 8;
    if (maxCharacters > 0 && this.ctx.characters().countVisible(loginName) >= maxCharacters) {
      log.warn(
          "[Game]   \u521b\u5efa\u88ab\u62d2\uff1a\u89d2\u8272\u6570\u5df2\u8fbe\u4e0a\u9650"
              + " {}",
          maxCharacters);
      this.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return -1;
    }
    if (classType <= 0) {
      log.warn("[Game]   \u521b\u5efa\u88ab\u62d2\uff1aClassType \u89e3\u6790\u5931\u8d25");
      this.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return -1;
    }
    int nextFreeSlot = this.ctx.characters().nextFreeSlot(loginName);
    if (nextFreeSlot < 0) {
      log.warn("[Game]   \u521b\u5efa\u88ab\u62d2\uff1a\u65e0\u7a7a\u95f2\u69fd\u4f4d");
      this.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return -1;
    }
    return nextFreeSlot;
  }

  private void onDeletePlayer(Session clientSession, Packet packet) {
    String currentAccount = clientSession.account();
    String leadingWString = PlayerManagement.readLeadingWString(packet.body());
    log.info(
        "[Game] \u2605DeletePlayer \u8d26\u53f7='{}' \u89d2\u8272\u540d='{}' body={}",
        new Object[] {
          currentAccount,
          leadingWString,
          Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 80))
        });
    CharacterDao.Character currentCharacter =
        leadingWString != null && !leadingWString.isBlank()
            ? this.ctx.characters().findByName(currentAccount, leadingWString)
            : null;
    if (currentCharacter == null) {
      log.warn("[Game]   删除失败：角色不存在或解析不出名字");
      this.replyDelete(clientSession, false, (CharacterDao.Character) null);
    } else {
      boolean isDeletePending =
          this.ctx.characters().isDeletePending(currentAccount, leadingWString);
      boolean enabled =
          isDeletePending || this.ctx.characters().markDeleted(currentAccount, leadingWString);
      log.info(
          "[Game] \u2714 \u89d2\u8272 '{}' {}",
          leadingWString,
          isDeletePending
              ? "已在删除冷静期内（幂等，不刷新截止时刻）"
              : "\u8fdb\u5165\u5220\u9664\u51b7\u9759\u671f 72h");
      this.replyDelete(clientSession, enabled, currentCharacter);
      if (enabled) {
        this.pushRoleList(clientSession, currentAccount);
      }
    }
  }

  private void replyDelete(
      Session clientSession, boolean enabled, CharacterDao.Character inputCharacter) {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(32);
    writeU32(payloadStream, enabled ? 0 : 1);
    payloadStream.writeBytes(
        new PacketWriter()
            .fieldTag("BlockExpiration")
            .fieldTag("Apple::DateTime")
            .u64(0L)
            .toByteArray());
    if (enabled && inputCharacter != null && inputCharacter.name() != null) {
      payloadStream.writeBytes(RoleListBuilder.wstr(inputCharacter.name()));
    }

    byte[] toByteArray = payloadStream.toByteArray();
    this.ctx.sendPacket(clientSession, new Packet(43570, toByteArray));
    log.info(
        "[Game]   \u4e0b\u53d1 DeletePlayer \u5e94\u7b54 result={} op=0xAA32 bodyLen={}",
        enabled ? "OK" : "NG",
        toByteArray.length);
  }

  private void onRestorePlayer(Session clientSession, Packet packet) {
    String currentAccount = clientSession.account();
    String leadingWString = PlayerManagement.readLeadingWString(packet.body());
    log.info(
        "[Game] \u2605RestorePlayer(\u64a4\u9500\u5220\u9664) \u8d26\u53f7='{}'"
            + " \u89d2\u8272\u540d='{}'",
        currentAccount,
        leadingWString);
    CharacterDao.Character currentCharacter =
        leadingWString != null && !leadingWString.isBlank()
            ? this.ctx.characters().findByName(currentAccount, leadingWString)
            : null;
    if (currentCharacter == null) {
      log.warn("[Game]   \u64a4\u9500\u5931\u8d25\uff1a\u89d2\u8272\u4e0d\u5b58\u5728");
      this.replyRestore(clientSession, false, leadingWString);
    } else {
      boolean restore = this.ctx.characters().restore(currentAccount, leadingWString);
      log.info(
          "[Game] \u2714 \u64a4\u9500\u5220\u9664 '{}' {}",
          leadingWString,
          restore
              ? "\u6210\u529f\uff0c\u89d2\u8272\u6062\u590d\u6b63\u5e38"
              : "\uff08\u672c\u5c31\u4e0d\u5728\u51b7\u9759\u671f\uff0c\u5e42\u7b49 OK\uff09");
      this.replyRestore(clientSession, true, leadingWString);
      this.pushRoleList(clientSession, currentAccount);
    }
  }

  private void replyRestore(Session clientSession, boolean enabled, String characterName) {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(32);
    writeU32(payloadStream, enabled ? 0 : 1);
    payloadStream.writeBytes(RoleListBuilder.wstr(characterName == null ? "" : characterName));
    byte[] toByteArray = payloadStream.toByteArray();
    this.ctx.sendPacket(clientSession, new Packet(11629, toByteArray));
    log.info(
        "[Game]   \u4e0b\u53d1 RestorePlayer \u5e94\u7b54 result={} op=0x2D6D bodyLen={}",
        enabled ? "OK" : "NG",
        toByteArray.length);
  }

  private static void writeU32(ByteArrayOutputStream payloadStream, int offset) {
    payloadStream.write(offset & 0xFF);
    payloadStream.write(offset >>> 8 & 0xFF);
    payloadStream.write(offset >>> 16 & 0xFF);
    payloadStream.write(offset >>> 24 & 0xFF);
  }

  private void onStageEnterMid(Session clientSession, Packet packet) {
    StartStagePacket.Result request = StartStagePacket.parse(packet.body());
    StageLicenseDao.Stage currentStage = DungeonEntry.authorize(this.ctx, clientSession, request);
    if (currentStage != null) {
      var combat = clientSession.stageRoom().combat();
      if (combat.tower() != null
          && org.jfzr.combat.ChaosTower.ID.equals(currentStage.id())
          && !request.restart()) {
        return;
      }

      org.jfzr.combat.ChaosTower route =
          org.jfzr.combat.ChaosTower.ID.equals(currentStage.id())
              ? org.jfzr.combat.ChaosTower.create(
                  this.ctx.database(),
                  java.nio.file.Path.of(this.ctx.config().effectiveResourceRoot()),
                  request.difficulty(),
                  java.util.concurrent.ThreadLocalRandom.current())
              : null;
      this.sendEnter151IfPending(clientSession);
      boolean reset = prepareStageEntry(clientSession, currentStage, request, route);
      if (reset) {
        if (!clientSession.villageEntry()) {
          clientSession.dungeonRunId(UUID.randomUUID().toString());
          clientSession.dungeonRunStartedAtMillis(System.currentTimeMillis());
        }

        clientSession.sectorResetStage(clientSession.currentStage());
        clientSession.stageRoom().combat().resetSectorClear();
        log.info("[Game]   ★进入关卡 {} ⇒ 已重置清场/怪物 Serial 状态（段下发前）", clientSession.currentStage());
      }
      configureStageSector(clientSession, combat, route);
      if (clientSession.villageEntry()) {
        for (int number : this.ctx.stageInfos().sequence("village.data")) {
          this.sendBusinessReference(clientSession, number);
        }
      } else {
        this.sendStageData(clientSession, request);
      }

      log.info(
          "[Game] stage data generated from current business state stage={} difficulty={}",
          clientSession.currentStage(),
          clientSession.dungeonDifficulty());
    }
  }

  private boolean prepareStageEntry(
      Session clientSession,
      StageLicenseDao.Stage currentStage,
      StartStagePacket.Result request,
      org.jfzr.combat.ChaosTower route) {
    boolean firstEntry = request.firstEntry();
    boolean tutorialASent = clientSession.tutorialASent();
    boolean villageEntry = clientSession.villageEntry();
    boolean usesGate = !request.gateName().isBlank();
    boolean leavingVillage = villageEntry && "STAGE".equals(currentStage.type());
    String previousStage = clientSession.currentStage();
    String departureStage = villageEntry ? previousStage : null;
    StageLicenseDao.ReturnPoint returnPoint =
        leavingVillage ? VillageReturnSync.departure(clientSession) : null;
    if ("STAGE".equals(currentStage.type())) {
      clientSession.pendingVillageReturn(null);
    }

    clientSession.resetQuestActors();
    clientSession.loadRound(0);
    clientSession.identityFrameSent(false);
    clientSession.tutorialASent(false);
    clientSession.round1TailSent(false);
    clientSession.postEnterSent(false);
    clientSession.currentStage(currentStage.id());
    clientSession.villageEntry("VILLAGE".equals(currentStage.type()));
    if (clientSession.villageEntry()) {
      clientSession.villageASent(false);
      clientSession.villageCSent(false);
    }
    clientSession.dungeonDifficulty(request.difficulty());
    clientSession.nextStageEntry(
        tutorialASent && !villageEntry && !Objects.equals(previousStage, currentStage.id()));
    if (!clientSession.villageEntry()
        && (leavingVillage
            || firstEntry
            || request.restart()
            || !Objects.equals(previousStage, currentStage.id()))) {
      this.ctx
          .stageLicenses()
          .recordEntry(
              (long) clientSession.characterId(),
              currentStage.id(),
              this.ctx.stageLicenses().difficulty(request.difficulty()),
              departureStage,
              returnPoint);
    }

    log.info(
        "[dungeon-entry] selected stage={} difficulty={} first={} fromVillage={} gate={}"
            + " previous={}",
        new Object[] {
          currentStage.id(),
          request.difficulty(),
          firstEntry,
          villageEntry,
          request.gateName(),
          previousStage
        });
    return route != null
        || leavingVillage
        || firstEntry
        || request.restart()
        || !clientSession.currentStage().equals(clientSession.sectorResetStage());
  }

  private void configureStageSector(
      Session clientSession,
      org.jfzr.protocol.StageCombatState combat,
      org.jfzr.combat.ChaosTower route) {
    combat.tower(route);
    if (route != null) {
      clientSession.clearedSectors().clear();
      clientSession.clearWaveAckCounts();
      clientSession.monsterDeathOpenedDoor(false);
      clientSession.pendingSectorName(null);
      clientSession.pendingSectorTail(null);
      clientSession.pendingLoadEndBody(null);
    }
    combat.setCurrentSector(
        clientSession,
        route == null
            ? this.ctx.stageInfos().startingSector(clientSession.currentStage())
            : route.source().sector());
    clientSession.combatBossSector(
        route == null
            ? this.ctx
                .stageInfos()
                .bossSector(clientSession.currentStage(), clientSession.combatSector())
            : route.last());
  }

  private boolean sendTutorialASegment(Session clientSession, String unusedActorName) {
    if (clientSession.tutorialASent()) {
      return false;
    }
    clientSession.tutorialASent(true);
    CharacterDao.Character currentCharacter = this.charOf(clientSession);
    this.sendIdentityFrame(clientSession, currentCharacter);
    StageBusinessFrames stageBusinessFrames = new StageBusinessFrames(this.ctx);
    var tower = clientSession.stageRoom().combat().tower();
    if (tower != null) {
      for (Packet npc : tower.spawn(clientSession, false)) {
        this.ctx.sendPacket(clientSession, npc);
      }

      this.ctx.sendPacket(clientSession, stageBusinessFrames.loadEnd(clientSession));
      this.sendSetEquipment(clientSession, currentCharacter, "tower equipment");
      return true;
    }
    int npcCount = sendStandardActors(clientSession, stageBusinessFrames);
    this.sendSetEquipment(clientSession, currentCharacter, "stage actor equipment");
    log.info(
        "[Game] stage actor business packets: stage={} sector={} NPCs={}",
        new Object[] {clientSession.currentStage(), clientSession.combatSector(), npcCount});
    return true;
  }

  private int sendStandardActors(Session clientSession, StageBusinessFrames frames) {
    boolean fixedSent = false;
    boolean baseSent = false;
    boolean questSent = false;
    boolean loadSent = false;
    int count = 0;
    for (int index : stageSegment(clientSession, "actor")) {
      int opcode = ServerFrameCatalog.opcodeAt(index);
      if (opcode == 38903 || opcode == 56143 || opcode == 5389) {
        if (!questSent && !clientSession.combatBossSector()) {
          publishActors(clientSession, frames.questTail(clientSession));
        }
        questSent = true;
        continue;
      }

      // A load-end must never overtake a missing actor group, even on sparse schedules.
      if ((opcode == 27988 || opcode == 40805) && !fixedSent) {
        count += publishActors(clientSession, frames.fixedNpcs(clientSession));
        fixedSent = true;
      }
      if ((opcode == 63236 || opcode == 40805) && !baseSent) {
        count += publishActors(clientSession, frames.baseNpcs(clientSession));
        baseSent = true;
      }
      if (opcode == 40805) {
        this.ctx.sendPacket(clientSession, frames.loadEnd(clientSession));
        loadSent = true;
      } else if (opcode != 27988 && opcode != 63236) {
        this.sendBusinessReference(clientSession, index);
      }
    }

    if (!questSent && !clientSession.combatBossSector()) {
      publishActors(clientSession, frames.questTail(clientSession));
    }
    if (!fixedSent) {
      count += publishActors(clientSession, frames.fixedNpcs(clientSession));
    }
    if (!baseSent) {
      count += publishActors(clientSession, frames.baseNpcs(clientSession));
    }
    if (!loadSent) {
      this.ctx.sendPacket(clientSession, frames.loadEnd(clientSession));
    }
    return count;
  }

  private int publishActors(Session clientSession, List<Packet> packets) {
    int count = 0;
    for (Packet actorPacket : packets) {
      this.ctx.sendPacket(clientSession, actorPacket);
      count++;
    }
    return count;
  }

  private void sendEnter151IfPending(Session clientSession) {
    if (clientSession.enter151Pending()) {
      CharacterDao.Character currentCharacter =
          clientSession.characterId() > 0
              ? this.ctx.characters().findById((long) clientSession.characterId())
              : null;
      GameHandler.EntryRoute entryRoute = this.resolveEntryRoute(currentCharacter);
      String currentStage = entryRoute.stage();
      String currentSector = entryRoute.sector();
      clientSession.villageEntry(entryRoute.village());
      if (currentCharacter != null
          && entryRoute.village()
          && currentStage != null
          && !currentStage.isBlank()) {
        try {
          this.ctx.progress().recordVillageEnter(currentCharacter.id(), currentStage);
          log.info(
              "[Game]   \u767b\u5f55\u5df2\u786e\u8ba4\u6240\u5728\u57ce\u9547\uff1achar={}"
                  + " village={}",
              currentCharacter.id(),
              currentStage);
        } catch (RuntimeException runtimeException) {
          log.warn(
              "[Game]   \u767b\u5f55\u5199\u57ce\u9547\u5931\u8d25: {}",
              runtimeException.getMessage());
        }
      }

      Packet packet =
          new StageBusinessFrames(this.ctx)
              .joinVillage(
                  clientSession, currentStage, currentSector, !entryRoute.village(), false, false);
      this.ctx.sendPacket(clientSession, packet);
      clientSession.enter151Pending(false);
      log.info(
          "[Game] released business JoinVillage stage={} sector={} firstPlay={}",
          new Object[] {currentStage, currentSector, !entryRoute.village()});
      this.restoreInventoryAfterEntry(clientSession);
    }
  }

  private boolean isOldCharacter(Session clientSession) {
    CharacterDao.Character currentCharacter =
        clientSession.characterId() > 0
            ? this.ctx.characters().findById((long) clientSession.characterId())
            : null;
    if (currentCharacter == null) {
      return false;
    } else {
      CharacterProgressDao.Progress progress = this.ctx.progress().find(currentCharacter.id());
      return progress != null && progress.tutorialDone();
    }
  }

  private boolean sendSetEquipment(
      Session clientSession, CharacterDao.Character character, String unusedReason) {
    if (character == null) {
      return false;
    } else {
      clientSession.equipmentSnapshot(this.ctx.equipment().snapshot(character.id()));
      this.sendCapturedPacket(
          clientSession, new ServerFrameCatalog(this.ctx).equipment(clientSession, character));
      return true;
    }
  }

  private void startEquipmentWatch(Session clientSession) {
    if (!clientSession.equipmentWatchStarted()) {
      clientSession.equipmentWatchStarted(true);
      ScheduledFuture scheduledFuture =
          clientSession
              .channel()
              .eventLoop()
              .scheduleWithFixedDelay(
                  () -> checkEquipment(clientSession),
                  1L,
                  Boolean.getBoolean("jfzr.p9.eco") ? 3L : 1L,
                  TimeUnit.SECONDS);
      clientSession.channel().closeFuture().addListener(future -> scheduledFuture.cancel(false));
    }
  }

  private void checkEquipment(Session clientSession) {
    if (clientSession.channel().isActive() && !clientSession.gate().isOpen()) {
      try {
        refreshCharacterEquipment(clientSession);
      } catch (RuntimeException currentRuntimeException) {
        log.error(
            "[Equipment] refresh failed for character {}: {}",
            clientSession.characterId(),
            currentRuntimeException.getMessage());
      }
    }
  }

  private void refreshCharacterEquipment(Session clientSession) {
    if (clientSession.characterId() <= 0) {
      this.refreshListEquipment(clientSession);
      return;
    }

    CharacterDao.Character currentCharacter = this.charOf(clientSession);
    if (currentCharacter == null) {
      return;
    }

    EquipmentSnapshot equipmentSnapshot = this.ctx.equipment().snapshot(currentCharacter.id());
    EquipmentSnapshot currentEquipmentSnapshot = clientSession.equipmentSnapshot();
    if (equipmentSnapshot.revision().equals(clientSession.equipmentPublishedRevision())) {
      if (clientSession.identityFrameSent()) {
        ActorEquipmentStatusSync.publish(this.ctx, clientSession);
      }

      return;
    }

    clientSession.equipmentSnapshot(equipmentSnapshot);

    try {
      RoleBusinessFrames roleBusinessFrames = new RoleBusinessFrames(this.ctx);
      RoleBusinessFrames.Snapshot currentSnapshot =
          roleBusinessFrames.snapshot(
              clientSession.account(), currentCharacter, clientSession.villageEntry());
      this.ctx.sendPacket(clientSession, roleBusinessFrames.byOpcode(currentSnapshot, 48117));
      this.ctx.sendPacket(clientSession, roleBusinessFrames.byOpcode(currentSnapshot, 56648));
      if (clientSession.identityFrameSent() && clientSession.playerSerial() != 0) {
        this.ctx.sendPacket(
            clientSession,
            new ServerFrameCatalog(this.ctx).equipment(clientSession, currentCharacter));
      }

      clientSession.equipmentPublishedRevision(equipmentSnapshot.revision());
      log.info(
          "[Equipment] refreshed character={} revision={}",
          currentCharacter.id(),
          equipmentSnapshot.revision());
    } catch (RuntimeException runtimeException) {
      clientSession.equipmentSnapshot(currentEquipmentSnapshot);
      throw runtimeException;
    }
  }

  private void refreshListEquipment(Session clientSession) {
    for (CharacterDao.Character currentCharacter :
        this.ctx.characters().listByLogin(clientSession.account())) {
      refreshVisibleRole(clientSession, currentCharacter);
    }
  }

  private void refreshVisibleRole(Session clientSession, CharacterDao.Character currentCharacter) {
    String knownRevision = clientSession.equipmentListRevisions().get(currentCharacter.id());
    if (knownRevision != null) {
      EquipmentSnapshot equipmentSnapshot = this.ctx.equipment().snapshot(currentCharacter.id());
      if (!knownRevision.equals(equipmentSnapshot.revision())) {
        clientSession.equipmentSnapshot(equipmentSnapshot);

        try {
          RoleBusinessFrames roleBusinessFrames = new RoleBusinessFrames(this.ctx);
          RoleBusinessFrames.Snapshot currentSnapshot =
              roleBusinessFrames.snapshot(clientSession.account(), currentCharacter, true);
          this.ctx.sendPacket(clientSession, roleBusinessFrames.byOpcode(currentSnapshot, 48117));
          this.ctx.sendPacket(clientSession, roleBusinessFrames.byOpcode(currentSnapshot, 56648));
          clientSession
              .equipmentListRevisions()
              .put(currentCharacter.id(), equipmentSnapshot.revision());
          log.info(
              "[Equipment] list refreshed character={} revision={}",
              currentCharacter.id(),
              equipmentSnapshot.revision());
        } finally {
          clientSession.equipmentSnapshot(null);
        }
      }
    }
  }

  private void onSkillBarChange(Session clientSession, Packet packet) {
    SkillBarChangePacket.Result currentResult = SkillBarChangePacket.parse(packet.body());
    if (currentResult == null) {
      log.warn(
          "[Game] !0xFEDA \u6280\u80fd\u680f\u4f4d\u5305\u7ed3\u6784\u4e0d\u5408\u6cd5 ({}B)",
          new Object[] {packet.bodyLength()});
    } else {
      int characterId = clientSession.characterId();
      if (characterId <= 0) {
        log.warn(
            "[Game] !0xFEDA \u65e0\u5f53\u524d\u89d2\u8272\uff0c\u5ffd\u7565 slot={}",
            new Object[] {currentResult.slot()});
      } else if (currentResult.empty()) {
        String clearSlotAt =
            this.ctx.classSkills().clearSlotAt((long) characterId, currentResult.slot());
        byte[] build = QuickSlotBuilder.build(currentResult.slot(), "SKILL", null);
        if (build != null) {
          this.ctx.sendPacket(clientSession, new Packet(6267, build));
          log.info(
              "[Game]   \u26050x187B \u7f6e\u7a7a\u5e94\u7b54 slot={} (\u539f\u6280\u80fd={})"
                  + " ({}B)",
              new Object[] {
                currentResult.slot(), clearSlotAt == null ? "(\u7a7a)" : clearSlotAt, build.length
              });
        } else {
          log.warn(
              "[Game] !0x187B \u7f6e\u7a7a\u5e94\u7b54\u6784\u5efa\u5931\u8d25 slot={}",
              currentResult.slot());
        }
      } else {
        this.ctx
            .classSkills()
            .setSlotOrder((long) characterId, currentResult.name(), currentResult.slot());
        log.info(
            "[Game]   \u26050xFEDA \u6280\u80fd\u680f\u4f4d {} <- {} (\u89d2\u8272 {})",
            new Object[] {
              currentResult.outsideBar() ? "\u680f\u5916" : currentResult.slot(),
              currentResult.name(),
              characterId
            });
        if (currentResult.outsideBar()) {
          log.info(
              "[Game]   \u26050xFEDA {} \u5df2\u79fb\u51fa\u6280\u80fd\u680f",
              currentResult.name());
        } else {
          byte[] currentBuild =
              QuickSlotBuilder.build(currentResult.slot(), "SKILL", currentResult.name());
          if (currentBuild == null) {
            log.warn(
                "[Game] !0x187B \u5e94\u7b54\u6784\u5efa\u5931\u8d25 slot={} skill={}",
                new Object[] {currentResult.slot(), currentResult.name()});
          } else {
            this.ctx.sendPacket(clientSession, new Packet(6267, currentBuild));
            log.info(
                "[Game]   \u26050x187B \u5feb\u6377\u680f\u5e94\u7b54 slot={} skill={} ({}B)",
                new Object[] {currentResult.slot(), currentResult.name(), currentBuild.length});
          }
        }
      }
    }
  }

  private void sendSkillSlotFrame(Session clientSession, long sendSkillSlotFrameId) {
    CharacterDao.Character currentCharacter = this.ctx.characters().findById(sendSkillSlotFrameId);
    if (currentCharacter != null) {
      RoleBusinessFrames roleBusinessFrames = new RoleBusinessFrames(this.ctx);
      this.ctx.sendPacket(
          clientSession,
          roleBusinessFrames.byOpcode(
              roleBusinessFrames.snapshot(
                  clientSession.account(), currentCharacter, clientSession.villageEntry()),
              58553));
    }
  }

  private void onGuideReport(Session clientSession, Packet packet) {
    TutorialProgressSync.Report report = TutorialProgressSync.parseReport(packet.body());
    if (report == null) {
      log.warn("[tutorial-state] rejected malformed 0xD04F report len={}", packet.bodyLength());
      return;
    }
    String playerId = report.playerId();
    String tutorialId = report.tutorialId();
    log.info(
        "[Game] \u2605GuideReport(0xD04F) \u89d2\u8272='{}' \u5f15\u5bfc\u952e='{}'",
        playerId,
        tutorialId);
    CharacterDao.Character currentCharacter = this.charOf(clientSession);
    if (currentCharacter != null
        && currentCharacter.name().equals(playerId)
        && !tutorialId.isBlank()
        && tutorialId.length() <= 1023) {
      this.ctx.tutorials().report(currentCharacter.id(), tutorialId);
      if ("TutorialStage".equals(tutorialId)) {
        if (clientSession.villageEntry()) {
          for (Packet currentPacket : new StageBusinessFrames(this.ctx).questTail(clientSession)) {
            this.ctx.sendPacket(clientSession, currentPacket);
          }

          log.info("[Game] TutorialStage village route restored persisted quest state");
          return;
        }

        if (clientSession.characterId() > 0) {
          this.ctx.characters().findById((long) clientSession.characterId());
        } else {
          Object currentValue = null;
        }

        log.info("[Game]   TutorialStage → 身份帧+A 段改为等 0xFE97(轮1) 下发（无兜底）");
      } else {
        this.ctx.sendPacket(
            clientSession,
            new Packet(62966, TutorialProgressSync.reportBody(playerId, tutorialId)));
        log.info(
            "[tutorial-state] char={} old={} reported marker={} persisted and acknowledged",
            new Object[] {currentCharacter.id(), this.isOldCharacter(clientSession), tutorialId});
      }
    } else {
      log.warn("[tutorial-state] rejected report for unmatched character or invalid marker");
    }
  }

  private static String firstWStringFrom(byte[] payload, int firstWStringFromIndex) {
    if (payload != null && firstWStringFromIndex + 2 <= payload.length) {
      try {
        int number =
            payload[firstWStringFromIndex] & 255 | (payload[firstWStringFromIndex + 1] & 255) << 8;
        return number > 0 && firstWStringFromIndex + 2 + number * 2 <= payload.length
            ? new String(payload, firstWStringFromIndex + 2, number * 2, StandardCharsets.UTF_16LE)
                .replace("\u0000", "")
            : "";
      } catch (RuntimeException runtimeException) {
        return "";
      }
    } else {
      return "";
    }
  }

  private void onLocationConditionAchieve(Session clientSession, Packet packet) {
    log.info(
        "[Game] LocationConditionAchieve(0xD67A) 位置条件达成上报 len={}（无需应答，仅记录）", packet.bodyLength());
  }

  private void onRequestServerTime(Session clientSession, Packet packet) {
    this.ctx.sendPacket(clientSession, new StageBusinessFrames(this.ctx).clock());
  }

  private void onStageLoadRequest(Session clientSession, Packet packet) {
    log.info(
        "[Game] \u2605StageLoadRequest(0xFE97) \u6536\u5230 \u2192"
            + " \u56de\u8fdb\u56fe\u52a0\u8f7d\u6bb5");
    clientSession
        .gate()
        .close(
            clientSession,
            (targetSession, opcode, payload) ->
                this.ctx.sendRaw(targetSession, new Packet(opcode, payload)),
            "0xFE97 LoadEnd");
    boolean sentTail = flushPendingSector(clientSession);
    schedulePendingLoadEnd(clientSession);
    CharacterDao.Character currentCharacter =
        clientSession.characterId() > 0
            ? this.ctx.characters().findById((long) clientSession.characterId())
            : null;
    String actorName = this.currentName(clientSession);
    if (clientSession.villageEntry()) {
      if (!clientSession.villageASent()) {
        clientSession.villageASent(true);
        StageBusinessFrames currentStageBusinessFrames = new StageBusinessFrames(this.ctx);
        this.ctx.sendPacket(clientSession, currentStageBusinessFrames.clock());

        for (Packet packet2 : currentStageBusinessFrames.questTail(clientSession)) {
          this.ctx.sendPacket(clientSession, packet2);
        }

        this.sendIdentityFrame(clientSession, currentCharacter);
        this.sendSetEquipment(clientSession, currentCharacter, "village actor equipment");
        if (currentCharacter != null) {
          clientSession.equipmentSnapshot(this.ctx.equipment().snapshot(currentCharacter.id()));
          this.ctx.sendPacket(
              clientSession,
              new Packet(
                  56648,
                  EquipmentBuilder.build(
                      clientSession.account(),
                      currentCharacter.name(),
                      clientSession.equipmentSnapshot())));
        }

        this.sendActualOtherPlayers(clientSession);
        log.info("[Game] village actor business state created");
      }
    } else {
      int nextLoadRound = clientSession.nextLoadRound();
      if (nextLoadRound == 1) {
        boolean currentSendTutorialASegment = this.sendTutorialASegment(clientSession, actorName);
        log.info("[Game]   ★轮1（首个 0xFE97=92%）⇒ 教程关进图段下发={}", currentSendTutorialASegment);
      } else if (nextLoadRound == 2) {
        if (sentTail) {
          log.info(
              "[Game]   ★轮{}（ChangeSector 重爬）⇒ 尾帧 #219-233 已由 pendingSectorTail 发过，跳过（防重复）",
              nextLoadRound);
        } else {
          log.info(
              "[Game] repeated LoadEnd without a pending target does not resurrect an earlier"
                  + " sector (round={})",
              nextLoadRound);
        }
      } else {
        log.warn("[Game]   ★轮{}：客户端重复 0xFE97（异常重爬），本端不再下发任何段", nextLoadRound);
      }
    }
  }

  private boolean flushPendingSector(Session clientSession) {
    boolean sentTail = false;
    int[] sectorTail = clientSession.pendingSectorTail();
    if (sectorTail != null && sectorTail.length >= 6) {
      clientSession.pendingSectorTail((int[]) null);
      int number = 0;
      if (sectorTail[4] == 1) {
        number += this.sendSynthesizedSpawns(clientSession);
      }

      StageBusinessFrames stageBusinessFrames = new StageBusinessFrames(this.ctx);

      for (Packet currentPacket :
          clientSession.stageRoom().combat().tower() == null
              ? stageBusinessFrames.fixedNpcs(clientSession)
              : java.util.List.<Packet>of()) {
        this.ctx.sendPacket(clientSession, currentPacket);
        number++;
      }

      if (clientSession.stageRoom().combat().tower() == null && !clientSession.combatBossSector()) {
        for (Packet localPacket : stageBusinessFrames.questTail(clientSession)) {
          this.ctx.sendPacket(clientSession, localPacket);
          number++;
        }
      }

      log.info(
          "[Game]   ★换区尾帧 #{}-#{} + #{}-#{} 已发 {} 帧（官方在 0xFE97 后 35ms 发）",
          new Object[] {sectorTail[0], sectorTail[1], sectorTail[2], sectorTail[3], number});
      sentTail = true;
      String pendingReopenGate = clientSession.pendingReopenGate();
      if (pendingReopenGate != null
          && !pendingReopenGate.isBlank()
          && pendingReopenGate.equals(clientSession.combatSector())) {
        clientSession.pendingReopenGate(null);
        this.sendWarpGateOpen(
            clientSession, "\u8fd4\u56de\u5df2\u6e05\u6247\u533a " + pendingReopenGate);
      }
    }
    return sentTail;
  }

  private void schedulePendingLoadEnd(Session clientSession) {
    byte[] pendingLoadEndBody = clientSession.pendingLoadEndBody();
    if (pendingLoadEndBody != null) {
      clientSession.pendingLoadEndBody((byte[]) null);
      long delayMillis = Long.getLong("jfzr.changeSectorLoadEndDelayMs", 35L);
      clientSession
          .channel()
          .eventLoop()
          .schedule(
              () -> {
                if (clientSession.channel().isActive()) {
                  this.ctx.sendPacket(clientSession, new Packet(31622, pendingLoadEndBody));
                  log.info(
                      "[Game]   ★已下发 0x7B86 ChangeSectorLoadEnd（延迟 {}ms，官方=0xFE97 后 35ms，仅 1"
                          + " 次）len={}",
                      delayMillis,
                      pendingLoadEndBody.length);
                  clientSession.changeSectorLoadEndSent(true);
                }
              },
              delayMillis,
              TimeUnit.MILLISECONDS);
    }
  }

  private void resetDungeonStateOnReturnVillage(Session clientSession) {
    String text = clientSession == null ? null : clientSession.currentStage();
    clientSession.leaveStageRoom();
    clientSession.clearWaveAckCounts();
    clientSession.pendingSectorTail(null);
    clientSession.pendingSectorName(null);
    clientSession.changeSectorLoadEndSent(false);
    clientSession.combatBossSector(false);
    clientSession.sectorResetStage(null);
    clientSession.clearedSectors().clear();
    log.info("[Game]   ★返回城镇 ⇒ 已重置副本状态（原 stage={}；当前按【全部副本】处理，特定副本豁免待补充）", text);
  }

  private void onReturnVillage(Session clientSession, Packet packet) {
    log.info(
        "[Game] \u2605ReturnVillage(0x943F) \u6536\u5230 body={}",
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 40)));
    MonsterExperienceSync.drain(this.ctx, clientSession);
    this.resetDungeonStateOnReturnVillage(clientSession);
    CharacterDao.Character currentCharacter =
        clientSession.characterId() > 0
            ? this.ctx.characters().findById((long) clientSession.characterId())
            : null;
    String text = returnVillageFor(currentCharacter);

    StageLicenseDao.ReturnPoint returnPoint =
        currentCharacter == null
            ? null
            : this.ctx.stageLicenses().latestOriginPoint(currentCharacter.id(), text);
    String currentText =
        returnPoint == null ? this.ctx.stageInfos().startingSector(text) : returnPoint.sector();
    clientSession.pendingVillageReturn(returnPoint);
    log.info(
        "[dungeon-return] \u56de\u57ce\u76ee\u7684\u5730={} \uff08\u6765\u6e90={}\uff09",
        text,
        currentCharacter == null
            ? "\u914d\u7f6e\u9ed8\u8ba4"
            : "origin_village/current_village \u94fe");
    if (currentCharacter != null) {
      try {
        boolean currentState = this.ctx.tutorials().state(currentCharacter.id()).tutorialDone();
        this.ctx.progress().recordVillageEnter(currentCharacter.id(), text);
        if (!currentState) {
          TutorialProgressSync.publishCompletion(this.ctx, clientSession, currentCharacter.name());
        }
      } catch (RuntimeException localRuntimeException) {
        log.warn(
            "[Game]   \u8bb0\u5f55\u56de\u6751\u5931\u8d25: {}",
            localRuntimeException.getMessage());
      }
    }

    clientSession.dungeonRunId(null);
    clientSession.dungeonRunStartedAtMillis(0L);
    clientSession.villageEntry(true);
    clientSession.resetQuestActors();
    clientSession.villageASent(false);
    clientSession.villageCSent(false);
    clientSession.identityFrameSent(false);
    clientSession.currentStage(text);
    clientSession.combatSector(currentText);
    byte[] success = VillageReturnCodec.success(text, currentText, System.currentTimeMillis());
    this.ctx.sendPacket(clientSession, new Packet(11111, success));
    log.info(
        "[dungeon-return] 0x2B67 ReturnVillage village={} sector={} bytes={} acknowledges=0x943F",
        new Object[] {text, currentText, success.length});
  }

  private String returnVillageFor(CharacterDao.Character currentCharacter) {
    String village = null;
    if (currentCharacter != null) {
      try {
        village = this.ctx.stageLicenses().latestOriginVillage(currentCharacter.id());
      } catch (RuntimeException runtimeException) {
        log.warn(
            "[Game]   \u8bfb\u53d6\u56de\u57ce\u6765\u6e90\u57ce\u9547\u5931\u8d25: {}",
            runtimeException.getMessage());
      }

      if (village == null || village.isBlank()) {
        try {
          CharacterProgressDao.Progress progress = this.ctx.progress().find(currentCharacter.id());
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
      village = this.ctx.stageInfos().setting("default_village");
    }
    return village;
  }

  private void onStageReward(Session clientSession, Packet packet) {
    var tower = clientSession.stageRoom().combat().tower();
    if (tower != null) {
      tower.reserveServiceSlot(clientSession);
    }

    this.stageSettlement.claim(clientSession, packet.body());
    if (tower != null) {
      tower.publishService(this.ctx, clientSession);
    }
  }

  private void onStageClear(Session clientSession, Packet packet) {
    log.info(
        "[Game] \u2605StageClear(0x3BBF) \u6536\u5230 len={} body={}",
        packet.bodyLength(),
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 60)));
    CharacterDao.Character currentCharacter =
        clientSession.characterId() > 0
            ? this.ctx.characters().findById((long) clientSession.characterId())
            : null;
    if (currentCharacter != null) {
      CharacterProgressDao.Progress progress = this.ctx.progress().find(currentCharacter.id());

      try {
        log.info("[Game]   ★通关：教程关结束时机已改为「角色第一次进入村庄」（此处不再标记 tutorial_done）");
      } catch (RuntimeException runtimeException) {
        log.warn(
            "[Game]   \u901a\u5173\u8bb0\u5f55\u5931\u8d25: {}", runtimeException.getMessage());
      }
    }

    byte[] currentBody = packet.body();
    this.ctx.sendPacket(
        clientSession, new Packet(8773, currentBody == null ? new byte[0] : currentBody));
    log.info(
        "[Game]   StageClear \u2192 \u5df2\u56de 0x2245 \u5e94\u7b54 ({}B)",
        currentBody == null ? 0 : currentBody.length);
  }

  private static byte[] buildAllLoadEndBody() {
    byte[] buffer = new byte[14];
    int number = (int) (System.currentTimeMillis() & 4294967295L);
    buffer[0] = (byte) (number & 0xFF);
    buffer[1] = (byte) (number >>> 8 & 0xFF);
    buffer[2] = (byte) (number >>> 16 & 0xFF);
    buffer[3] = (byte) (number >>> 24 & 0xFF);
    return buffer;
  }

  private static byte[] joinVillageBody(String firstField, String secondField) {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(64);
    payloadStream.writeBytes(RoleListBuilder.wstr(firstField));
    payloadStream.writeBytes(RoleListBuilder.wstr(secondField));
    return payloadStream.toByteArray();
  }

  private void onStageLoaded(Session clientSession, Packet packet) {
    if (clientSession.combatSector() == null) {
      clientSession
          .stageRoom()
          .combat()
          .setCurrentSector(
              clientSession, this.ctx.stageInfos().startingSector(clientSession.currentStage()));
    }

    log.info(
        "[Game] \u2605StageLoaded(0x{}) \u6536\u5230 \u2192 \u56de\u540e\u7eed\u6bb5",
        Integer.toHexString(packet.opcode()).toUpperCase());
    if (!clientSession.availableAllScanned()) {
      clientSession.availableAllScanned(true);
      this.registerAvailableQuests(clientSession, true);
      this.acceptFirstMainQuestIfNeeded(clientSession);
    } else {
      this.registerAvailableQuests(clientSession, false);
    }

    clientSession
        .gate()
        .close(
            clientSession,
            (inputClientSession, onStageLoadedIndex, payload) ->
                this.ctx.sendRaw(inputClientSession, new Packet(onStageLoadedIndex, payload)),
            "0x9033 ActorsLoaded");
    boolean changedSector = clientSession.pendingSectorName() != null;
    if (changedSector) {
      this.sendSectorFrames(clientSession, "post");
      clientSession.pendingSectorName(null);
    }
    flushDeferredSectorLoad(clientSession);
    if (clientSession.villageEntry()) {
      publishVillageTail(clientSession);
    } else {
      completeDungeonLoad(clientSession, packet, changedSector);
    }
    this.questSync.restore(clientSession);
  }

  private void flushDeferredSectorLoad(Session clientSession) {
    byte[] pendingLoadEndBody = clientSession.pendingLoadEndBody();
    if (pendingLoadEndBody != null) {
      clientSession.pendingLoadEndBody((byte[]) null);
      if (clientSession.changeSectorLoadEndSent()) {
        log.info("[Game]   （0x7B86 已由 0xFE97 路径下发，兜底路径跳过，防重复）");
      } else {
        long delayMillis = Long.getLong("jfzr.changeSectorLoadEndDelayMs", 35L);
        clientSession
            .channel()
            .eventLoop()
            .schedule(
                () -> {
                  if (clientSession.channel().isActive()) {
                    this.ctx.sendPacket(clientSession, new Packet(31622, pendingLoadEndBody));
                    clientSession.changeSectorLoadEndSent(true);
                    log.info(
                        "[Game]   ★已下发 0x7B86（兜底路径，延迟 {}ms，仅 1 次）len={}",
                        delayMillis,
                        pendingLoadEndBody.length);
                  }
                },
                delayMillis,
                TimeUnit.MILLISECONDS);
      }
    }
  }

  private void publishVillageTail(Session clientSession) {
    if (clientSession.villageCSent()) {
      log.info("[Game]   \u6751\u5e84 C \u6bb5\u5df2\u53d1\u8fc7\uff0c\u8df3\u8fc7");
      return;
    }
    clientSession.villageCSent(true);
    String currentCurrentName = this.currentName(clientSession);
    int number = 0;

    try (var batch = this.ctx.writeBatch(clientSession)) {
      for (Packet currentPacket : new StageBusinessFrames(this.ctx).fixedNpcs(clientSession)) {
        this.ctx.sendPacket(clientSession, currentPacket);
        number++;
      }

      // Dedicated VillageLoadEnd (0x305A / 12378) sender matching schedule #702 (suppressed in
      // TRACK4_OMIT).
      this.ctx.sendPacket(clientSession, new Packet(F_VILLAGE_LOAD_END, new byte[0]));
      log.info("[Game]   ★已下发 0x305A VillageLoadEnd (0B) —— 通知客户端关闭城镇加载页");

      sendVillageReferences(clientSession);
    }

    log.info("[Game]   已回【村庄 C 段】{} 帧（#653-738：CreateNpc×49 + 村庄系统）", number);
  }

  private void sendVillageReferences(Session clientSession) {
    ServerFrameCatalog villageCatalog = new ServerFrameCatalog(this.ctx);
    for (int index = 653; index <= 738; index++) {
      int opcodeAt = ServerFrameCatalog.opcodeAt(index);
      if (opcodeAt != 27988 && opcodeAt != 24299 && opcodeAt != 3872) {
        GameBatch.Frame refFrame = villageCatalog.frame(clientSession, index);
        if (refFrame != null) {
          this.sendCapturedPacket(clientSession, new Packet(refFrame.opcode(), refFrame.body()));
        }
      }
    }
  }

  private void completeDungeonLoad(Session clientSession, Packet packet, boolean changedSector) {
    if (!clientSession.round1TailSent() && !changedSector) {
      clientSession.round1TailSent(true);
      this.questSync.recordEntry(clientSession);
      byte flag = 0;
      this.sendStageFrames(clientSession, "entry_post");
      log.info(
          "[Game]   ★轮1 尾段 #188-218 已下发 {} 帧（含 #217 0x9A08 ChangeSector→Sector02）",
          Integer.valueOf(flag));
    } else {
      log.info("[Game]   \u8f6e1 \u5c3e\u6bb5\u5df2\u53d1\u8fc7\uff0c\u8df3\u8fc7");
    }

    clientSession
        .channel()
        .eventLoop()
        .schedule(
            () -> {
              if (clientSession.channel().isActive()) {
                byte[] allLoadEndBody = buildAllLoadEndBody();
                this.ctx.sendPacket(clientSession, new Packet(5623, allLoadEndBody));
                MonsterLootSync.restore(this.ctx, clientSession);
                log.info(
                    "[Game]   ★已回 0x15F7 AllLoadEnd ({}B) —— 客户端应写 100 并切页进图",
                    allLoadEndBody.length);
              }
            },
            50L,
            TimeUnit.MILLISECONDS);
    log.info(
        "[Game]   0x9033 ActorsLoaded \u5df2\u6536 \u21d2 \u6392\u7a0b 0x15F7"
            + " AllLoadEnd\uff08+{}ms\uff09",
        50L);
    if (clientSession.postEnterSent()) {
      log.info(
          "[Game]  "
              + " \u8fdb\u56fe\u540e\u73a9\u6cd5\u5e27\u5df2\u8865\u53d1\u8fc7\uff0c\u8df3\u8fc7");
    } else {
      clientSession.postEnterSent(true);
      String currentStage = clientSession.currentStage();
      String combatSector = clientSession.combatSector();
      clientSession
          .channel()
          .eventLoop()
          .schedule(
              () -> {
                if (clientSession.channel().isActive()
                    && Objects.equals(currentStage, clientSession.currentStage())
                    && Objects.equals(combatSector, clientSession.combatSector())) {
                  boolean currentEnabled = false;
                  boolean localEnabled = false;
                  this.sendStageFrames(clientSession, "entry_delayed");
                  log.info("[Game]   ★进图后玩法帧 #234-279 已补发 {} 帧（ChangeSector 已改写扇区）", packet);
                }
              },
              2000L,
              TimeUnit.MILLISECONDS);
    }
  }

  private void onRequestAdditionalNpcPop(Session clientSession, Packet packet) {
    if (!clientSession.villageEntry() && clientSession.stageRoom().combat().tower() != null) {
      return;
    }
    // queued tower waves are driven by authoritative clears
    byte[] currentBody = packet.body();
    int groupIndex =
        currentBody != null && currentBody.length >= 4
            ? CombatHandler.readU32Static(currentBody, 0)
            : -1;
    int infoIndex =
        currentBody != null && currentBody.length >= 8
            ? CombatHandler.readU32Static(currentBody, 4)
            : -1;
    log.info(
        "[Game] \u2605RequestAdditionalNpcPop(0x59CB) \u7ec4={} InfoIndex={} len={}",
        new Object[] {groupIndex, infoIndex, packet.bodyLength()});
    String currentStage = clientSession.currentStage();
    if (currentStage == null || currentStage.isBlank()) {
      CharacterDao.Character currentCharacter = this.charOf(clientSession);
      currentStage =
          currentCharacter == null ? null : this.ctx.defaultStageOf(currentCharacter.classId());
    }

    if (currentStage != null && !currentStage.isBlank()) {
      String combatSector = clientSession.combatSector();
      if (combatSector == null || combatSector.isBlank()) {
        combatSector = this.ctx.stageInfos().startingSector(currentStage);
      }

      WaveSpawner.WaveGroup waveGroup =
          this.ctx.stageInfos().waveGroup(currentStage, combatSector, groupIndex);
      if (waveGroup == null) {
        log.warn(
            "[Game]   波次组{} 在 {} / {} 的 XML 中不存在，仅回执",
            new Object[] {groupIndex, currentStage, combatSector});
      } else {
        emitAdditionalWave(clientSession, waveGroup, groupIndex);
      }
      acknowledgeWave(clientSession, groupIndex, waveGroup);
    } else {
      throw new IllegalStateException("Missing current stage");
    }
  }

  private List<WaveSpawner.WaveNpc> selectPool(WaveSpawner.WaveGroup waveGroup, int groupIndex) {
    List<WaveSpawner.WaveNpc> entries;
    if (!waveGroup.hasWeights()) {
      entries = waveGroup.pools.get(0);
      log.info("[Game]   \u7ec4{} \u5355\u6c60\u5168\u5237 {} \u6761", groupIndex, entries.size());
    } else {
      double draw = ThreadLocalRandom.current().nextDouble();
      double cumulativeRate = 0.0;
      int poolIndex = waveGroup.pools.size() - 1;

      for (int index = 0; index < waveGroup.pools.size(); index++) {
        double rate = waveGroup.pools.get(index).get(0).rate;
        cumulativeRate += rate;
        if (draw < cumulativeRate) {
          poolIndex = index;
          break;
        }
      }

      entries = waveGroup.pools.get(poolIndex);
      log.info(
          "[Game]   \u7ec4{} \u52a0\u6743\u62bd\u7b7e r={} \u2192 \u6c60{} ({} \u6761)",
          new Object[] {groupIndex, String.format("%.3f", draw), poolIndex, entries.size()});
    }
    return entries;
  }

  private void emitAdditionalWave(
      Session clientSession, WaveSpawner.WaveGroup waveGroup, int groupIndex) {
    var entries = selectPool(waveGroup, groupIndex);
    int nextWaveSerial = clientSession.stageRoom().combat().nextWaveSerial();
    int spawnCount = 0;

    for (WaveSpawner.WaveNpc waveNpc : entries) {
      byte[] createNpc =
          WaveSpawner.buildCreateNpc(
              waveNpc, nextWaveSerial, clientSession.stageRoom().combat().playerSerial());
      this.ctx.sendPacket(clientSession, new Packet(27988, createNpc));
      clientSession
          .stageRoom()
          .combat()
          .onNativeBossReplacement(nextWaveSerial, waveGroup.destroyedNpcId);
      clientSession.stageRoom().combat().noteWaveSerial(nextWaveSerial);
      log.info(
          "[Game]     ★0x6D54 CreateNpc {} action={} serial={} pos=({},{}) dir=({},{},{}) Hp={}"
              + " Scale=({},{},{})",
          new Object[] {
            waveNpc.npcId,
            waveNpc.action,
            nextWaveSerial,
            waveNpc.x,
            waveNpc.z,
            waveNpc.dx,
            waveNpc.dy,
            waveNpc.dz,
            waveNpc.hp,
            waveNpc.sx,
            waveNpc.sy,
            waveNpc.sz
          });
      nextWaveSerial = clientSession.stageRoom().combat().nextWaveSerial();
      spawnCount++;
    }

    log.info(
        "[Game]   组{} 已下发 {} 个 0x6D54 CreateNpc（非 0xF704 —— 附加条目不在基础注册表）", groupIndex, spawnCount);
  }

  private void acknowledgeWave(
      Session clientSession, int groupIndex, WaveSpawner.WaveGroup waveGroup) {
    boolean finished = true;
    if (waveGroup != null && waveGroup.repeatCount > 1) {
      int ackCount = clientSession.waveAckCount(groupIndex) + 1;
      clientSession.waveAckCount(groupIndex, ackCount);
      if (ackCount < waveGroup.repeatCount) {
        finished = false;
      }
    }

    PacketWriter packetWriter = new PacketWriter();
    packetWriter.u32((long) groupIndex & 4294967295L);
    packetWriter.u32(finished ? 1L : 0L);
    this.ctx.sendPacket(clientSession, new Packet(63724, packetWriter.toByteArray()));
    log.info(
        "[Game]   \u2605\u5df2\u56de 0xF8EC [{}][{}] \u2014\u2014 {}{}",
        new Object[] {
          groupIndex,
          finished ? 1 : 0,
          finished
              ? "\u2605\u672b\u8f6e\uff08\u8be5\u7ec4\u5b8c\u6210\uff09"
              : "\u975e\u672b\u8f6e",
          waveGroup == null
              ? ""
              : "  (Count="
                  + waveGroup.repeatCount
                  + " \u5df2\u56de "
                  + clientSession.waveAckCount(groupIndex)
                  + " \u6b21)"
        });
  }

  private CharacterDao.Character charOf(Session clientSession) {
    try {
      return clientSession.characterId() > 0
          ? this.ctx.characters().findById((long) clientSession.characterId())
          : null;
    } catch (RuntimeException runtimeException) {
      return null;
    }
  }

  private void onEnterPopStageWarpGate(Session clientSession, Packet packet) {
    CharacterDao.Character currentCharacter = this.charOf(clientSession);
    String gateName = readGateName(packet.body());
    log.info(
        "[Game] ★EnterPopStageWarpGate(0x65D5) 踏入副本选择传送门 门名='{}' 角色={} len={} body={}",
        new Object[] {
          gateName,
          currentCharacter == null ? "?" : currentCharacter.name(),
          packet.bodyLength(),
          Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 40))
        });
    if (currentCharacter != null) {
      if (!gateName.isBlank()) {
        VillageReturnSync.enterGate(clientSession);
        log.info(
            "[dungeon-return] stage-list gate={} pre-gate report={}",
            gateName,
            clientSession.gateReturnPoint());
      }

      StageLicenseSync.publish(this.ctx, clientSession);
    }
  }

  private static String readGateName(byte[] payload) {
    if (payload != null && payload.length >= 4) {
      for (int index = 0; index + 2 <= payload.length; index++) {
        int number = payload[index] & 255 | (payload[index + 1] & 255) << 8;
        int currentNumber = index + 2 + number;
        if (number > 1 && currentNumber <= payload.length) {
          String text = new String(payload, index + 2, number, StandardCharsets.US_ASCII);
          if (text.startsWith("StageStartWarpGate") || text.startsWith("Warp")) {
            return text.replace("\u0000", "");
          }
        }

        int localNumber = index + 2 + number * 2;
        if (number > 1 && localNumber <= payload.length) {
          String currentText =
              new String(payload, index + 2, number * 2 - 2, StandardCharsets.UTF_16LE);
          if (currentText.startsWith("StageStartWarpGate") || currentText.startsWith("Warp")) {
            return currentText;
          }
        }
      }

      return "";
    } else {
      return "";
    }
  }

  private void onStepInWarpGate(Session clientSession, Packet packet) {
    byte[] currentBody = packet.body();
    String text = "";
    if (currentBody != null) {
      byte flag = 15;
      if (currentBody.length >= flag + 2) {
        int number = currentBody[flag] & 255 | (currentBody[flag + 1] & 255) << 8;
        if (number > 0 && flag + 2 + number * 2 <= currentBody.length) {
          text =
              new String(currentBody, flag + 2, number * 2, StandardCharsets.UTF_16LE)
                  .replace("\u0000", "");
        }
      }
    }

    if (WARP_UPLINK_LOG) {
      log.info(
          "[Game] \u2605StepInWarpGate(0x75AA) \u8e0f\u5165\u4f20\u9001\u95e8 \u95e8\u540d='{}'"
              + " len={} body={}",
          new Object[] {
            text, packet.bodyLength(), Hex.toHex(currentBody, 0, Math.min(packet.bodyLength(), 48))
          });
      log.info("[Game]   （正式端不单独应答 0x75AA；换区应答为随后的 0x9A08。本端切图开关={}）", SECTOR_SWITCH_ENABLED);
    }
  }

  private void onChangeSector(Session clientSession, Packet packet) {
    if (SECTOR_SWITCH_ENABLED) {
      String currentStage = clientSession.currentStage();
      String combatSector = clientSession.combatSector();
      String gateName = firstWString(packet.body());
      if (currentStage != null && combatSector != null) {
        var room = clientSession.stageRoom().combat();
        var tower = room.tower();
        if (tower != null) {
          if (!room.towerMayAdvance() || !tower.advance(gateName)) {
            return;
          }

          room.resetSectorClear();
          room.setCurrentSector(clientSession, tower.source().sector());
          room.resetWaveSerials();
          clientSession.clearWaveAckCounts();
          clientSession.combatBossSector(tower.last());
          clientSession.monsterDeathOpenedDoor(false);
          clientSession.changeSectorLoadEndSent(false);
          float[] pos = tower.center();
          clientSession.scenePosition(pos);
          clientSession.gate().open("Tower floor transition");
          this.ctx.sendPacket(clientSession, tower.geometry(clientSession));
          this.ctx.sendPacket(clientSession, new StageBusinessFrames(this.ctx).clock());
          clientSession.pendingSectorName(tower.source().sector());
          clientSession.pendingSectorTail(new int[] {1, 0, 1, 0, 1, -1});
          clientSession.pendingLoadEndBody(
              CombatHandler.buildChangeSectorLoadEnd(
                  clientSession.playerSerial(), pos[0], pos[1], pos[2], 0, 0, 1));
          return;
        }
        StageInfoDao.Destination destination =
            this.ctx.stageInfos().destination(currentStage, combatSector, gateName);
        if (destination != null && currentStage.equals(destination.stageId())) {
          useSectorLink(clientSession, currentStage, combatSector, gateName, destination);
        } else {
          log.warn(
              "[Game] No same-stage portal link: {}/{}/{}",
              new Object[] {currentStage, combatSector, gateName});
        }
      }
    }
  }

  private void useSectorLink(
      Session clientSession,
      String currentStage,
      String combatSector,
      String gateName,
      StageInfoDao.Destination destination) {
    StageSegmentSynthesizer.TransferPlan transferPlan;
    try (Connection currentConnection = this.ctx.database().open()) {
      transferPlan =
          StageSegmentSynthesizer.sectorTransfer(
              currentConnection, this.ctx.stageInfos(), currentStage, destination.sectorId());
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read sector business content failed", sqlFailure);
    }

    if (transferPlan != null) {
      enterLinkedSector(
          clientSession, currentStage, combatSector, gateName, destination, transferPlan);
    }
  }

  private void enterLinkedSector(
      Session clientSession,
      String currentStage,
      String combatSector,
      String gateName,
      StageInfoDao.Destination destination,
      StageSegmentSynthesizer.TransferPlan transferPlan) {
    float[] spawn = this.ctx.stageInfos().spawn(destination);
    boolean wasCleared =
        clientSession.clearedSectors().contains(currentStage + "/" + destination.sectorId());
    if (wasCleared) {
      clientSession.pendingReopenGate(destination.sectorId());
    }

    this.questSync.drainDeaths(clientSession);
    MonsterExperienceSync.drain(this.ctx, clientSession);
    clientSession.stageRoom().combat().resetSectorClear();
    clientSession.stageRoom().combat().setCurrentSector(clientSession, destination.sectorId());
    clientSession.combatBossSector(transferPlan.boss());
    clientSession.baseNpcIds(this.ctx.stageInfos().baseNpcs(currentStage, destination.sectorId()));
    clientSession.stageRoom().combat().resetWaveSerials();
    clientSession.clearWaveAckCounts();
    this.sendSectorFrames(clientSession, "pre");
    clientSession.changeSectorLoadEndSent(false);
    clientSession.gate().open("ChangeSector(0xD753)");
    if (EXTRA_SWITCH_FRAMES) {
      this.sendIdentityFrameAt(
          clientSession, this.charOf(clientSession), spawn[0], spawn[1], spawn[2]);
    }

    clientSession.scenePosition(new float[] {spawn[0], spawn[1], spawn[2]});
    clientSession.sceneDirection(new float[] {spawn[3], 0.0F, spawn[4]});
    this.sendSetEquipment(clientSession, this.charOf(clientSession), "sector equipment");
    StageBusinessFrames stageBusinessFrames = new StageBusinessFrames(this.ctx);
    this.ctx.sendPacket(
        clientSession, stageBusinessFrames.changeSector(clientSession, destination));
    this.ctx.sendPacket(clientSession, stageBusinessFrames.clock());
    clientSession.pendingSectorName(destination.sectorId());
    clientSession.pendingSectorTail(transferPlan.pendingTail(wasCleared));
    clientSession.pendingLoadEndBody(
        CombatHandler.buildChangeSectorLoadEnd(
            clientSession.playerSerial(), spawn[0], spawn[1], spawn[2], spawn[3], 0.0F, spawn[4]));
    logTransfer(currentStage, combatSector, gateName, destination, wasCleared);
  }

  private static void logTransfer(
      String currentStage,
      String combatSector,
      String gateName,
      StageInfoDao.Destination destination,
      boolean wasCleared) {
    log.info(
        "[Game] business portal {}/{}/{} -> {}/{} cleared={}",
        new Object[] {
          currentStage, combatSector, gateName, currentStage, destination.sectorId(), wasCleared
        });
  }

  private void sendStageFrames(Session clientSession, String segmentKind) {
    if ("data".equals(segmentKind)) {
      this.sendStageData(clientSession, null);
    } else {
      StageInfoDao.Segment segment =
          this.ctx.stageInfos().frameSegment(clientSession.currentStage(), segmentKind);
      if (segment != null) {
        this.sendConfiguredFrames(clientSession, segment);
      }
    }
  }

  private void sendStageData(Session clientSession, StartStagePacket.Result inputResult) {
    StageBusinessFrames stageBusinessFrames = new StageBusinessFrames(this.ctx);
    var tower = clientSession.stageRoom().combat().tower();
    if (tower != null) {
      var ch = this.charOf(clientSession);
      clientSession
          .stageRoom()
          .combat()
          .bindCombat(
              this.ctx.database(),
              java.nio.file.Path.of(this.ctx.config().effectiveResourceRoot()),
              clientSession,
              tower.level(),
              ch.level(),
              this.ctx.stageLicenses().difficulty(clientSession.dungeonDifficulty()));
      this.ctx.sendPacket(clientSession, tower.start(clientSession, inputResult));
      this.ctx.sendPacket(clientSession, tower.geometry(clientSession));
      this.ctx.sendPacket(clientSession, stageBusinessFrames.miscs(clientSession));
      this.ctx.sendPacket(clientSession, stageBusinessFrames.clock());
      return;
    }
    StageInfoDao.Segment segment =
        this.ctx.stageInfos().frameSegment(clientSession.currentStage(), "data");
    if (segment != null) {
      for (int index = segment.lo(); index <= segment.hi(); index++) {
        int opcodeAt = ServerFrameCatalog.opcodeAt(index);
        if (opcodeAt == 36249) {
          this.ctx.sendPacket(
              clientSession,
              inputResult == null
                  ? stageBusinessFrames.start(clientSession)
                  : stageBusinessFrames.start(clientSession, inputResult));
        } else if (opcodeAt == 7263) {
          this.ctx.sendPacket(clientSession, stageBusinessFrames.miscs(clientSession));
        } else if (opcodeAt == 60229) {
          this.ctx.sendPacket(clientSession, stageBusinessFrames.clock());
        } else if (opcodeAt != 38903 && opcodeAt != 56143 && opcodeAt != 5389) {
          this.sendBusinessReference(clientSession, index);
        }
      }
    } else {
      for (Packet packet :
          inputResult == null
              ? stageBusinessFrames.entryData(clientSession)
              : stageBusinessFrames.entryData(clientSession, inputResult)) {
        this.ctx.sendPacket(clientSession, packet);
      }
    }
  }

  private void sendSectorFrames(Session clientSession, String segmentKind) {
    if ("clock".equals(segmentKind)) {
      this.ctx.sendPacket(clientSession, new StageBusinessFrames(this.ctx).clock());
    } else {
      StageInfoDao.Segment segment =
          this.ctx
              .stageInfos()
              .sectorSegment(
                  clientSession.currentStage(), clientSession.combatSector(), segmentKind);
      if (segment != null) {
        this.sendConfiguredFrames(clientSession, segment);
      }
    }
  }

  private void sendConfiguredFrames(Session clientSession, StageInfoDao.Segment segment) {
    for (int index = segment.lo(); index <= segment.hi(); index++) {
      this.sendBusinessReference(clientSession, index);
    }
  }

  private void sendBusinessReference(Session clientSession, int sendBusinessReferenceIndex) {
    GameBatch.Frame currentFrame =
        new ServerFrameCatalog(this.ctx).frame(clientSession, sendBusinessReferenceIndex);
    if (currentFrame != null) {
      this.sendCapturedPacket(
          clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
    }
  }

  private void sendActualOtherPlayers(Session clientSession) {
    RoleBusinessFrames roleBusinessFrames = new RoleBusinessFrames(this.ctx);
    ArrayList entries = new ArrayList();

    for (Session currentClientSession :
        aoi == null
            ? this.ctx.sessions().byStage(Stage.GAME)
            : aoi.candidates(clientSession, this.ctx.sessions())) {
      if (currentClientSession != clientSession
          && currentClientSession.channel().isActive()
          && currentClientSession.identityFrameSent()
          && currentClientSession.characterId() > 0
          && (currentClientSession.stageRoom() == clientSession.stageRoom()
              || currentClientSession.villageEntry() && clientSession.villageEntry())
          && Objects.equals(currentClientSession.currentStage(), clientSession.currentStage())
          && Objects.equals(currentClientSession.combatSector(), clientSession.combatSector())) {
        RoleBusinessFrames.Scene scene = currentClientSession.sceneIdentity();
        float[] floatArray = currentClientSession.scenePosition();
        float[] currentFloatArray = currentClientSession.sceneDirection();
        if (scene != null
            && floatArray != null
            && currentFloatArray != null
            && scene.actorSerial() == currentClientSession.playerSerial()) {
          CharacterDao.Character currentCharacter =
              this.ctx.characters().findById((long) currentClientSession.characterId());
          if (currentCharacter != null) {
            RoleBusinessFrames.Scene currentScene = sceneAt(scene, floatArray, currentFloatArray);
            this.ctx.sendPacket(
                clientSession,
                roleBusinessFrames.otherPlayer(
                    roleBusinessFrames.snapshot(
                        currentClientSession.account(),
                        currentCharacter,
                        currentClientSession.villageEntry()),
                    currentScene));
            entries.add(
                Map.of(
                    "Value",
                    Map.of(
                        "Serial",
                        Integer.toUnsignedLong(currentClientSession.playerSerial()),
                        "Direction",
                        Map.<String, Float>of("X", currentFloatArray[0], "Z", currentFloatArray[2]),
                        "Position",
                        Map.<String, Float>of(
                            "X", floatArray[0], "Y", floatArray[1], "Z", floatArray[2]))));
          }
        }
      }
    }

    if (!entries.isEmpty()) {
      this.ctx.sendPacket(
          clientSession,
          new Packet(3872, StageLifecycleNativeCodec.encode(3872, Map.of("Positions", entries))));
    }
  }

  private static RoleBusinessFrames.Scene sceneAt(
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

  private void sendConfiguredStageAuxiliary(Session clientSession, String text) {
    StageInfoDao.Segment segment =
        this.ctx.stageInfos().frameSegment(clientSession.currentStage(), text);
    if (segment != null) {
      for (int index = segment.lo(); index <= segment.hi(); index++) {
        int opcodeAt = ServerFrameCatalog.opcodeAt(index);
        if (!Set.of(36249, 60229, 7263, 38903, 56143, 5389, 19427, 63236, 27988, 40805)
            .contains(opcodeAt)) {
          this.sendBusinessReference(clientSession, index);
        }
      }
    }
  }

  private void onDestroyActors(Session clientSession, Packet packet) {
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

    if (OFFICIAL_ONLY) {
      if (destroyActorsReply != null) {
        log.info("[combat] （Phase 1：跳过自加帧 0xF7C0 DestroyActors 应答 {}B）", destroyActorsReply.length);
      }
    } else if (destroyActorsReply != null) {
      this.ctx.sendPacket(clientSession, new Packet(63424, destroyActorsReply));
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

    this.questSync.drainDeaths(clientSession);
    MonsterLootSync.drain(this.ctx, clientSession);
    MonsterExperienceSync.drain(this.ctx, clientSession);
    if (clientSession.monsterDeathOpenedDoor()) {
      clientSession.monsterDeathOpenedDoor(false);
      enabled = true;
    }

    if (enabled) {
      if (clientSession.stageRoom().combat().isBossSector(clientSession)) {
        log.info("[combat] ★领主区清场 ⇒ 不发送回退门；下发结算（0xBA2A）");
      } else if (OFFICIAL_ONLY) {
        log.info("[combat] （Phase 1：跳过自加帧 0x3D5E SectorClear + 0x43D1 EnableWarpGate）");
      } else {
        this.sendWarpGateOpen(clientSession, "0x8C56");
      }
    }

    this.sendStageClearSettlement(clientSession);
  }

  private void onProjectileHit(Session clientSession, Packet packet) {
    org.jfzr.combat.CombatFeedbackSync.start(this.ctx, clientSession);
    int onHitReport =
        clientSession
            .stageRoom()
            .combat()
            .onHitReport(
                clientSession,
                packet.body(),
                (number, payload) ->
                    this.ctx.sendPacket(clientSession, new Packet(number, payload)));
    org.jfzr.combat.CombatFeedbackSync.flush(this.ctx, clientSession);
    this.questSync.drainDeaths(clientSession);
    MonsterLootSync.drain(this.ctx, clientSession);
    MonsterExperienceSync.drain(this.ctx, clientSession);
    clientSession.combatHits(clientSession.combatHits() + onHitReport);
    log.info(
        "[combat] 0xA6B8 命中上报 len={} → 下发 0xE776 {} 次（累计 {}）",
        new Object[] {packet.bodyLength(), onHitReport, clientSession.combatHits()});
    if (clientSession.monsterDeathOpenedDoor()) {
      clientSession.monsterDeathOpenedDoor(false);
      this.sendWarpGateOpen(clientSession, "0xE776 HP\u5f52\u96f6");
    }

    if (clientSession.stageRoom().combat().towerWaveDue()) {
      for (Packet mob : clientSession.stageRoom().combat().tower().spawn(clientSession, true)) {
        this.ctx.sendPacket(clientSession, mob);
      }
    }
    this.sendStageClearSettlement(clientSession);
  }

  private void sendStageClearSettlement(Session clientSession) {
    var state = clientSession.stageRoom().combat();
    long claim = state.reserveSettlement();
    if (claim < 0) {
      return;
    }

    var tower = state.tower();
    if (tower != null) {
      try {
        tower.prepareSettlement(this.ctx, clientSession);
      } catch (RuntimeException ex) {
        state.retrySettlement(claim);
        log.warn("[tower] reward preparation deferred; current settlement remains pending", ex);
        return;
      }
    }
    this.questSync.stageEvent(clientSession, true);
    this.stageSettlement.open(clientSession);
  }

  private void sendWarpGateOpen(Session clientSession, String trigger) {
    if (OFFICIAL_ONLY) {
      log.info(
          "[Game] \uff08Phase 1\uff1a\u8df3\u8fc7\u81ea\u52a0\u5e27"
              + " 0x3D5E/0x43D1\uff0c\u89e6\u53d1={}\uff09",
          trigger);
    } else {
      this.ctx.sendPacket(
          clientSession, new Packet(15710, CombatHandler.buildSectorClear(0, "", false)));
      this.ctx.sendPacket(
          clientSession,
          new Packet(17361, CombatHandler.buildEnableWarpGate(CombatHandler.WARP_GATE_RESULT)));
      String currentStage = clientSession.currentStage();
      if (currentStage != null
          && !this.ctx.stageInfos().sectors(currentStage).isEmpty()
          && this.ctx.stageInfos().sectors(currentStage).stream()
              .allMatch(
                  sectorId ->
                      clientSession
                          .clearedSectors()
                          .contains(currentStage + "/" + sectorId))) {
        this.questSync.stageEvent(clientSession, true);
      }

      log.info(
          "[Game] ★★★已下发 0x3D5E SectorClear + 0x43D1 EnableWarpGate（开门，触发={}）",
          trigger);
    }
  }

  private void onCombatRecordOnly(Session clientSession, Packet packet) {
    log.info(
        "[combat] 0x{} \u4e0a\u62a5 len={}\uff08\u4ec5\u8bb0\u5f55\uff09",
        Integer.toHexString(packet.opcode()).toUpperCase(),
        packet.bodyLength());
  }

  private void onPlayerStatusDelta(Session clientSession, Packet packet) {
    clientSession
        .stageRoom()
        .combat()
        .onPlayerStatusDelta(
            clientSession,
            "0x" + Integer.toHexString(packet.opcode()).toUpperCase(),
            (number, payload) -> this.ctx.sendPacket(clientSession, new Packet(number, payload)));
  }

  private void onSyncProgress(Session clientSession, Packet packet) {
    byte[] currentBody = packet.body();
    int number = currentBody != null && currentBody.length >= 4 ? readU32(currentBody, 0) : 0;
    int currentNumber = number >= 92 ? 100 : number;
    String currentCurrentName = this.currentName(clientSession);
    if (currentCurrentName == null || currentCurrentName.isEmpty()) {
      currentCurrentName = clientSession.account();
    }

    byte[] syncProgress = RoleListBuilder.buildSyncProgress(currentCurrentName, currentNumber);
    this.ctx.sendPacket(clientSession, new Packet(4456, syncProgress));
    log.info(
        "[Game] \u2605SyncProgress(0x0B0C) \u4e0a\u62a5={} \u2192 \u56de 0x1168 value={}"
            + " PlayerId='{}'",
        new Object[] {number, currentNumber, currentCurrentName});
  }

  private float[] stageStartPosition(CharacterDao.Character inputCharacter, Session clientSession) {
    if (clientSession != null
        && !clientSession.villageEntry()
        && clientSession.stageRoom().combat().tower() != null) {
      return clientSession.stageRoom().combat().tower().center();
    }

    try {
      if (inputCharacter != null && clientSession != null) {
        float[] floatArray = VillageReturnSync.destination(clientSession, inputCharacter.id());
        if (floatArray != null) {
          return floatArray;
        }
      }

      String text =
          clientSession != null
                  && clientSession.currentStage() != null
                  && !clientSession.currentStage().isBlank()
              ? clientSession.currentStage()
              : this.resolveEntryRoute(inputCharacter).stage();
      return text != null && !text.isEmpty() ? this.ctx.stageInfos().startingPosition(text) : null;
    } catch (Exception failure) {
      log.warn(
          "[Game]   \u8bfb\u53d6\u9636\u6bb5\u8d77\u59cb\u5750\u6807\u5931\u8d25: {}",
          failure.getMessage());
      return null;
    }
  }

  private byte[] buildIdentityBody(
      Session clientSession, CharacterDao.Character inputCharacter, float[] floatArray) {
    if (inputCharacter == null) {
      return null;
    } else {
      RoleBusinessFrames roleBusinessFrames = new RoleBusinessFrames(this.ctx);
      RoleBusinessFrames.Scene scene = roleBusinessFrames.scene(clientSession, floatArray);
      clientSession.sceneIdentity(scene);
      clientSession.scenePosition(new float[] {scene.x(), scene.y(), scene.z()});
      clientSession.sceneDirection(new float[] {scene.dx(), scene.dy(), scene.dz()});
      return roleBusinessFrames
          .scenePlayer(
              roleBusinessFrames.snapshot(
                  clientSession.account(), inputCharacter, clientSession.villageEntry()),
              scene)
          .body();
    }
  }

  private void sendIdentityFrameAt(
      Session clientSession,
      CharacterDao.Character inputCharacter,
      float amount,
      float inputAmount,
      float localAmount) {
    byte[] identityBody =
        this.buildIdentityBody(
            clientSession, inputCharacter, new float[] {amount, inputAmount, localAmount});
    if (identityBody != null) {
      int number = identityBody.length >= 8 ? readU32(identityBody, 4) : 494673;
      clientSession.playerSerial(number);
      this.ctx.sendPacket(clientSession, new Packet(7641, identityBody));
      log.info(
          "[Game]   \u2605\u5207\u56fe\u91cd\u5efa\u8eab\u4efd\u5e27 0x1DD9 ({}B) PlayerSerial={}"
              + " pos=({},{},{})",
          new Object[] {identityBody.length, number, amount, inputAmount, localAmount});
    }
  }

  private boolean publishFirstIdentity(
      Session clientSession, CharacterDao.Character inputCharacter) {
    if (clientSession.identityFrameSent()) {
      log.info("[Game]   \u8eab\u4efd\u5e27(0x1DD9)\u5df2\u53d1\u8fc7\uff0c\u8df3\u8fc7");
      return false;
    }
    clientSession.identityFrameSent(true);
    float[] stagePosition = this.stageStartPosition(inputCharacter, clientSession);
    byte[] identityBody = this.buildIdentityBody(clientSession, inputCharacter, stagePosition);
    if (identityBody == null) {
      return false;
    }
    publishIdentity(clientSession, identityBody, stagePosition);
    return true;
  }

  private void sendIdentityFrame(Session clientSession, CharacterDao.Character inputCharacter) {
    if (!publishFirstIdentity(clientSession, inputCharacter)) {
      return;
    }
    if (FeatureConfig.PIC_SCAN) {
      for (int index = 5; index <= 9; index++) {
        try {
          Thread.sleep(300L);
        } catch (InterruptedException interruptedException) {
        }

        GoldSender.sendField(this.ctx, clientSession, index, (long) index * 1000L + 5L);
        log.info("[pic] \u2605\u626b\u63cf\u7c7b\u578b {}", index);
      }
    }

    if (FeatureConfig.PIC_TYPE >= 0) {
      GoldSender.sendField(
          this.ctx, clientSession, FeatureConfig.PIC_TYPE, FeatureConfig.PIC_VALUE);
    }

    if (FeatureConfig.PIC_TRUNC > 0) {
      CharacterDao.Character currentCharacter =
          this.ctx.characters().findById((long) clientSession.characterId());
      Packet packet =
          currentCharacter == null
              ? null
              : NativeScalarCodec.encode(
                  9317,
                  Map.of(
                      "PlayerId",
                      currentCharacter.name(),
                      "Type",
                      3,
                      "Value",
                      Long.toString(currentCharacter.gold()),
                      "OldValue",
                      Long.toString(currentCharacter.gold()),
                      "CauseEnum",
                      0));
      if (packet != null) {
        byte[] payload =
            Arrays.copyOf(packet.body(), Math.min(FeatureConfig.PIC_TRUNC, packet.body().length));
        this.ctx.sendPacket(clientSession, new Packet(packet.opcode(), payload));
        log.info("[pic] \u2605\u622a\u65ad\u63a2\u9488 0x2465 {}B", payload.length);
      }
    }

    if (FeatureConfig.GOLD_PROBE >= 0) {
      GoldSender.send(this.ctx, clientSession, (long) FeatureConfig.GOLD_PROBE);
    } else if (FeatureConfig.GOLD_PROBE == -2) {
      GoldSender.sendVerbatim(this.ctx, clientSession);
    } else if (FeatureConfig.REVIVE_SCAN) {
      for (int currentIndex = 0; currentIndex < 10; currentIndex++) {
        GoldSender.sendField(this.ctx, clientSession, currentIndex, (long) (1000 + currentIndex));
      }
    } else if (FeatureConfig.REVIVE_DB && clientSession.characterId() > 0) {
      sendLoginBenefits(clientSession);
    } else if (FeatureConfig.GOLD_DB && clientSession.characterId() > 0) {
      long gold2 = this.features.db().gold((long) clientSession.characterId());
      if (FeatureConfig.GOLD_SEND) {
        GoldSender.send(this.ctx, clientSession, gold2);
      }
    }

    if (FeatureConfig.INV_F5D7_INGAME) {
      log.info(
          "[inventory] Legacy captured reward probe disabled; settlement emits only committed"
              + " run rewards");
    }
  }

  private void publishIdentity(Session clientSession, byte[] identityBody, float[] floatArray) {
    int number = identityBody.length >= 8 ? readU32(identityBody, 4) : 494673;
    clientSession.playerSerial(number);
    if (FeatureConfig.GOLD_EARLY && clientSession.characterId() > 0) {
      long currentGold = this.features.db().gold((long) clientSession.characterId());
      GoldSender.send(this.ctx, clientSession, currentGold);
      log.info(
          "[gold]"
              + " \u2605\u63d0\u524d\u4e0b\u53d1\uff08\u8eab\u4efd\u5e27\u4e4b\u524d\uff09gold={}",
          currentGold);
    }

    this.ctx.sendPacket(clientSession, new Packet(7641, identityBody));
    if (clientSession.villageEntry()) {
      clientSession.pendingVillageReturn(null);
    }

    if (floatArray != null) {
      log.info(
          "[Game]   \u8eab\u4efd\u5e27\u5750\u6807\u6539\u5199 \u2192 X={} Y={} Z={}",
          new Object[] {floatArray[0], floatArray[1], floatArray[2]});
    }

    log.info(
        "[Game]   ★身份帧 0x1DD9 CreatePlayer 已前置下发 ({}B) PlayerSerial={}",
        new Object[] {identityBody.length, number});
  }

  private void sendLoginBenefits(Session clientSession) {
    long onLogin =
        DailyGrants.onLogin(
            this.ctx,
            clientSession,
            this.features.service(),
            this.features.db(),
            clientSession.accountId(),
            (long) clientSession.characterId());
    long reviveStone = this.features.db().reviveStone((long) clientSession.characterId());
    GoldSender.sendField(this.ctx, clientSession, 7, reviveStone);
    GoldSender.sendField(this.ctx, clientSession, 6, onLogin);
    log.info(
        "[revive] \u2605\u5df2\u4e0b\u53d1 \u666e\u901a={} \u6bcf\u65e5={}", reviveStone, onLogin);
    long localGold = this.features.db().gold((long) clientSession.characterId());
    if (FeatureConfig.GOLD_SEND) {
      GoldSender.send(this.ctx, clientSession, localGold);
    }
  }

  private static int readU16(byte[] payload, int offset) {
    return payload[offset] & 0xFF | (payload[offset + 1] & 0xFF) << 8;
  }

  private void markTutorialDone(Session clientSession) {
    CharacterDao.Character currentCharacter = this.charOf(clientSession);
    if (currentCharacter != null) {
      try {
        CharacterProgressDao.Progress progress = this.ctx.progress().find(currentCharacter.id());
        log.info("[Game]   ★教程链结束（角色 {}）：结束时机已改为「第一次进入村庄」，此处不再标记", currentCharacter.name());
      } catch (RuntimeException runtimeException) {
        log.warn(
            "[Game]   \u6559\u7a0b\u5b8c\u6210\u6807\u8bb0\u5931\u8d25: {}",
            runtimeException.getMessage());
      }
    }
  }

  private int sendSynthesizedSpawns(Session clientSession) {
    int number = 0;

    var route = clientSession.stageRoom().combat().tower();
    for (Packet packet :
        route != null
            ? route.spawn(clientSession, false)
            : new StageBusinessFrames(this.ctx).baseNpcs(clientSession)) {
      this.ctx.sendPacket(clientSession, packet);
      number++;
    }

    return number;
  }

  private int[] stageSegment(Session clientSession, String segmentKind) {
    String stageId =
        clientSession != null
                && clientSession.currentStage() != null
                && !clientSession.currentStage().isBlank()
            ? clientSession.currentStage()
            : this.ctx.stageInfos().setting("capture_stage");

    try {
      StageInfoDao.Segment segment = this.ctx.stageInfos().frameSegment(stageId, segmentKind);
      if (segment != null) {
        log.info(
            "[Game]   \u2605\u5e27\u6bb5\u53d6\u81ea\u5e93: {} / {} = #{}-#{}",
            new Object[] {stageId, segmentKind, segment.lo(), segment.hi()});
        return seqRange(segment.lo(), segment.hi());
      }
    } catch (RuntimeException runtimeException) {
      log.warn(
          "[Game]   \u5e27\u6bb5\u5e93\u67e5\u8be2\u5931\u8d25: {}", runtimeException.getMessage());
    }

    int[] synthesizedFrames = this.synthesizedSegment(clientSession, stageId, segmentKind);
    if (synthesizedFrames != null) {
      log.info(
          "[Game]   ★帧段合成: {} / {} = {} 帧（公共帧 + 本关卡 PopInfo 内容）",
          new Object[] {stageId, segmentKind, synthesizedFrames.length});
      return synthesizedFrames;
    } else {
      throw new IllegalStateException(
          "No verified database frame binding: " + stageId + "/" + segmentKind);
    }
  }

  private int[] synthesizedSegment(
      Session clientSession, String stageId, String segmentKind) {
    if (stageId != null && !stageId.isBlank()) {
      if (!StageSegmentSynthesizer.requiresCapturedScene(stageId)) {
        if ("data".equals(segmentKind)) {
          return StageSegmentSynthesizer.dataFrames();
        }

        if ("actor".equals(segmentKind)) {
          return StageSegmentSynthesizer.actorFrames();
        }
      }

      return null;
    } else {
      return null;
    }
  }

  private StageInfoDao.Segment stageSeg(Session clientSession, String segmentKind) {
    String stageId =
        clientSession != null
                && clientSession.currentStage() != null
                && !clientSession.currentStage().isBlank()
            ? clientSession.currentStage()
            : this.ctx.stageInfos().setting("capture_stage");
    return this.ctx.stageInfos().frameSegment(stageId, segmentKind);
  }

  private int[] stageSegmentOrNull(Session clientSession, String segmentKind) {
    StageInfoDao.Segment segment = this.stageSeg(clientSession, segmentKind);
    return segment == null ? null : seqRange(segment.lo(), segment.hi());
  }

  private static int[] seqRange(int first, int last) {
    int[] frameIndices = new int[Math.max(0, last - first + 1)];

    for (int offset = 0; offset < frameIndices.length; offset++) {
      frameIndices[offset] = first + offset;
    }

    return frameIndices;
  }

  private static int readU32(byte[] payload, int offset) {
    return payload[offset] & 0xFF
        | (payload[offset + 1] & 0xFF) << 8
        | (payload[offset + 2] & 0xFF) << 16
        | (payload[offset + 3] & 0xFF) << 24;
  }

  private String currentName(Session clientSession) {
    CharacterDao.Character currentCharacter =
        clientSession.characterId() > 0
            ? this.ctx.characters().findById((long) clientSession.characterId())
            : null;
    return currentCharacter != null ? currentCharacter.name() : null;
  }

  private GameHandler.EntryRoute resolveEntryRoute(CharacterDao.Character inputCharacter) {
    String setting = this.ctx.stageInfos().setting("default_village");
    CharacterProgressDao.Progress progress = null;
    if (inputCharacter != null) {
      progress = this.ctx.progress().find(inputCharacter.id());
      if (progress != null
          && progress.currentVillage() != null
          && !progress.currentVillage().isBlank()) {
        setting = progress.currentVillage();
      }
    }

    String property = System.getProperty("jfzr.entryRoute", "tutorial");
    if ("village".equalsIgnoreCase(property)) {
      log.info(
          "[Game]   \u8fdb\u573a\u8def\u7ebf=village\uff08\u5f3a\u5236\uff09\u2192 {}", setting);
      return new GameHandler.EntryRoute(
          setting, this.ctx.stageInfos().startingSector(setting), true);
    } else {
      String text;
      if (progress != null
          && progress.tutorialStage() != null
          && !progress.tutorialStage().isBlank()) {
        text = progress.tutorialStage();
      } else {
        if (inputCharacter != null) {
          text = this.ctx.defaultStageOf(inputCharacter.classId());
        } else {
          text = null;
        }
      }

      if (!"stage".equalsIgnoreCase(property) && progress != null && progress.tutorialDone()
          || text != null && !text.isBlank()) {
        if ("stage".equalsIgnoreCase(property)) {
          log.info(
              "[Game]   \u8fdb\u573a\u8def\u7ebf=stage\uff08\u5f3a\u5236\uff09\u2192 {}", text);
          return new GameHandler.EntryRoute(
              text, this.ctx.stageInfos().startingSector(text), false);
        } else {
          boolean enabled = progress != null && progress.tutorialDone();
          if (!enabled) {
            log.info(
                "[Game]   进场路线=tutorial（教程未完成）→ 关卡 {}（角色 '{}' classId={} tutorial_stage={}）",
                new Object[] {
                  text,
                  inputCharacter == null ? "?" : inputCharacter.name(),
                  inputCharacter == null ? -1 : inputCharacter.classId(),
                  progress == null ? "NULL" : progress.tutorialStage()
                });
            return new GameHandler.EntryRoute(
                text, this.ctx.stageInfos().startingSector(text), false);
          } else {
            log.info(
                "[Game]   进场路线=tutorial（教程已完成）→ 城镇 {}（角色 '{}'）",
                setting,
                inputCharacter == null ? "?" : inputCharacter.name());
            return new GameHandler.EntryRoute(
                setting, this.ctx.stageInfos().startingSector(setting), true);
          }
        }
      } else {
        throw new IllegalStateException("ClassInfo has no valid default stage");
      }
    }
  }

  private void registerAvailableQuests(Session clientSession, boolean enabled) {
    this.questSync.registerStageAvailable(clientSession, enabled);
  }

  private void acceptFirstMainQuestIfNeeded(Session session) {
    if (org.jfzr.game.StarterQuestSync.eligibleTransition(this.ctx, session)) {
      this.questSync.restore(session);
    }
  }

  private void onStageEnter(Session clientSession, Packet packet) {
    log.info(
        "[Game] \u2605StageEnter(\u8fdb\u5173) \u6536\u5230 body={} \u2192 \u56de 0xA425"
            + " JoinVillage",
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 40)));
    CharacterDao.Character currentCharacter =
        clientSession.characterId() > 0
            ? this.ctx.characters().findById((long) clientSession.characterId())
            : null;
    if (currentCharacter == null) {
      log.warn("[Game]   进关失败：session 无有效角色（characterId={}）", clientSession.characterId());
    }

    GameHandler.EntryRoute entryRoute = this.resolveEntryRoute(currentCharacter);
    String currentStage = entryRoute.stage();
    String currentSector = entryRoute.sector();
    if (entryRoute.village() && currentCharacter != null) {
      try {
        boolean currentState = this.ctx.tutorials().state(currentCharacter.id()).tutorialDone();
        this.ctx.progress().recordVillageEnter(currentCharacter.id(), currentStage);
        if (!currentState) {
          TutorialProgressSync.publishCompletion(this.ctx, clientSession, currentCharacter.name());
        }
      } catch (RuntimeException runtimeException) {
        log.warn(
            "[Game]   \u8bb0\u5f55\u8fdb\u6751\u5931\u8d25: {}", runtimeException.getMessage());
      }
    }

    clientSession.villageEntry(entryRoute.village());
    clientSession.currentStage(currentStage);
    log.info(
        "[Game]   \u8fdb\u573a\u8def\u7ebf = {}\uff08stage={} sector={}\uff09",
        new Object[] {
          entryRoute.village() ? "\u8001\u89d2\u8272\u8fdb\u6751" : "\u6559\u7a0b\u5173",
          currentStage,
          currentSector
        });
    clientSession.entrySector(currentSector);
    clientSession.enter151Pending(true);
    log.info(
        "[Game]   #151 0xA425 立即放行（官方时序：JoinVillage→124ms→StartStage）stage={} sector={}",
        currentStage,
        currentSector);
    this.sendEnter151IfPending(clientSession);
  }

  private void onSelectPlayer(Session clientSession, Packet packet) {
    String currentFirstWString = firstWString(packet.body());
    log.info(
        "[Game] \u2605SelectPlayer \u6536\u5230 len={} \u89d2\u8272\u540d='{}' body={}",
        new Object[] {
          packet.bodyLength(),
          currentFirstWString,
          Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 80))
        });
    if (currentFirstWString.isEmpty() || clientSession.account().isEmpty()) {
      return;
    }

    {
      CharacterDao.Character currentCharacter =
          this.ctx.characters().findByLoginAndName(clientSession.account(), currentFirstWString);
      if (currentCharacter != null) {
        clientSession.characterId((int) currentCharacter.id());
        this.ctx
            .classSkills()
            .ensureInitialSkills(
                currentCharacter.id(), this.ctx.classCodeOf(currentCharacter.classId()));
        clientSession.equipmentSnapshot(this.ctx.equipment().snapshot(currentCharacter.id()));
        clientSession.equipmentPublishedRevision(null);
        clientSession.actorStatusPublishedRevision(null);
        clientSession.actorStatusValues(Map.of());
        this.startEquipmentWatch(clientSession);
        log.info(
            "[Game] ✓ 身份闭环：库中角色 id={} name='{}' classId={} level={}",
            new Object[] {
              currentCharacter.id(),
              currentCharacter.name(),
              currentCharacter.classId(),
              currentCharacter.level()
            });
      } else {
        log.warn(
            "[Game] ⚠ 身份未闭环：库中没有角色 name='{}'（账号={}） —— 客户端可能因身份不一致而重置连接。可用 --seed-characters 补角色。",
            currentFirstWString,
            clientSession.account());
        return;
      }
    }

    if (clientSession.characterId() > 0) {
      ServerFrameCatalog serverFrameCatalog =
          new ServerFrameCatalog(this.ctx).readOnlyBurst(clientSession);

      for (int index = 59; index <= 147; index++) {
        if (index != 146) {
          if (index == 62) {
            sendInventoryCapacities(clientSession);
          }

          GameBatch.Frame currentFrame = serverFrameCatalog.frame(clientSession, index);
          if (currentFrame != null) {
            this.sendCapturedPacket(
                clientSession, new Packet(currentFrame.opcode(), currentFrame.body()));
          }
        }
      }

      clientSession.pendingInventoryRestore(clientSession.characterId());
      if (clientSession.equipmentSnapshot() != null) {
        clientSession.equipmentPublishedRevision(clientSession.equipmentSnapshot().revision());
      }
    }
  }

  private void sendInventoryCapacities(Session clientSession) {
    CharacterDao.Character localCharacter =
        this.ctx.characters().findById((long) clientSession.characterId());

    try (var connection = this.ctx.database().open()) {
      for (int currentIndex = 0; currentIndex < 13; currentIndex++) {
        int capacity = InventoryCapacityDao.capacity(connection, localCharacter.id(), currentIndex);
        this.ctx.sendPacket(
            clientSession,
            new Packet(
                63012,
                InventoryBuilder.build(
                    clientSession.account(),
                    localCharacter.name(),
                    currentIndex,
                    List.of(),
                    capacity)));
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Unable to snapshot inventory capacities", failure);
    }
  }

  private void restoreInventoryAfterEntry(Session clientSession) {
    int pendingInventoryRestore = clientSession.pendingInventoryRestore();
    if (pendingInventoryRestore > 0) {
      clientSession.pendingInventoryRestore(0);
      if (pendingInventoryRestore == clientSession.characterId()) {
        InventoryTemplateSender.sendAll(
            this.ctx, this.features.db(), clientSession, (long) pendingInventoryRestore);
        if (FeatureConfig.INV_TABLE_LOGIN) {
          this.features.pushInventory(clientSession);
        }

        BackpackSender.sendAll(
            this.ctx, this.features.db(), clientSession, (long) pendingInventoryRestore);
      }
    }
  }

  private static String firstWString(byte[] payload) {
    if (payload != null && payload.length >= 4) {
      try {
        int number = payload[0] & 255 | (payload[1] & 255) << 8;
        return number > 0 && 2 + number * 2 <= payload.length
            ? new String(payload, 2, number * 2, StandardCharsets.UTF_16LE).replace("\u0000", "")
            : "";
      } catch (RuntimeException runtimeException) {
        return "";
      }
    } else {
      return "";
    }
  }

  @Override
  public void onDisconnect(Session clientSession) {
    if (aoi != null && clientSession != null) {
      aoi.forget(clientSession);
    }

    if (clientSession != null) {
      clientSession.leaveStageRoom();
    }

    log.info("[Game] \u65ad\u5f00 {}", clientSession);
    if (clientSession != null && clientSession.characterId() > 0) {
      try {
        this.ctx
            .progress()
            .touchVillageOnExit(
                (long) clientSession.characterId(),
                clientSession.currentStage(),
                clientSession.villageEntry());
        log.info(
            "[Game]   \u9000\u51fa\u5df2\u56fa\u5316\u57ce\u9547\uff1achar={} \u5f53\u524d={}"
                + " inVillage={}",
            new Object[] {
              clientSession.characterId(),
              clientSession.currentStage(),
              clientSession.villageEntry()
            });
      } catch (RuntimeException runtimeException) {
        log.warn(
            "[Game]   \u9000\u51fa\u5199\u57ce\u9547\u5931\u8d25: {}",
            runtimeException.getMessage());
      }
    }
  }

  private void dumpUplink(int dumpUplinkIndex, byte[] payload) {
    if (!Boolean.getBoolean("jfzr.diagnostics.frames")
        || org.jfzr.protocol.FramePrivacy.sensitive(dumpUplinkIndex)) {
      return;
    }

    try {
      Path path = Paths.get("docs", "uplink_dump");
      Files.createDirectories(path);
      Path currentPath = path.resolve("uplink.jsonl");
      StringBuilder textBuilder = new StringBuilder(64 + payload.length * 2);
      textBuilder
          .append("{\"op\":\"0x")
          .append(Integer.toHexString(dumpUplinkIndex).toUpperCase())
          .append("\",\"len\":")
          .append(payload.length)
          .append(",\"hex\":\"");

      for (byte flag : payload) {
        textBuilder.append(String.format("%02x", flag & 255));
      }

      textBuilder.append("\"}\n");
      Files.write(
          currentPath,
          textBuilder.toString().getBytes(StandardCharsets.UTF_8),
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (Throwable failure) {
    }
  }

  private void sendTransferSkillLevels(
      Session clientSession,
      CharacterDao.Character character,
      String classCode) {
    if (character != null && classCode != null) {
      List skillIds =
          this.ctx.classSkills().transferSkillIds(character.id(), classCode);
      if (skillIds.isEmpty()) {
        log.info(
            "[Game]   0x1AA5"
                + " \u65e0\u8f6c\u804c\u6280\u80fd\u9700\u8981\u901a\u77e5\uff08class={}\uff09",
            classCode);
      } else {
        int sentCount = 0;

        for (String skillId : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (skillIds)) {
          byte[] skillLevel =
              ActorInventoryNativeCodec.skillLevel(skillId, 1, clientSession.playerSerial(), 0, false);
          this.sendCapturedPacket(clientSession, new Packet(6821, skillLevel));
          sentCount++;
        }

        log.info(
            "[Game]   ★0x1AA5 转职技能等级通知 {} 条（class={}）：{}",
            new Object[] {sentCount, classCode, String.join("/", skillIds)});
      }
    }
  }

  private static record EntryRoute(String stage, String sector, boolean village) {}
}
