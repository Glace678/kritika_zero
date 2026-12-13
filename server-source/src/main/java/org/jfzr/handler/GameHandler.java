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
  private static final long TUTORIAL_A_FALLBACK_MS = Long.getLong("jfzr.tutorialAFallbackMs", 30000L);
  @Deprecated
  private static final long TUTORIAL_A_DELAY_MS = 1500L;
  private static final long JOIN_VILLAGE_FALLBACK_MS = Long.getLong("jfzr.joinVillageFallbackMs", 45000L);
  private static final long JOIN_VILLAGE_DELAY_MS = Long.getLong("jfzr.joinVillageDelayMs", 6000L);
  private final GameContext ctx;
  private final FeatureHandler features;
  private final InventoryActions inventoryActions;
  private final EquipmentActions equipmentActions;
  private final QuestSync questSync;
  private final StageSettlementSync stageSettlement;
  private static final int CREATE_DEFAULT_LEVEL = 1;
  private static final boolean EXTRA_SWITCH_FRAMES = Boolean.parseBoolean(System.getProperty("jfzr.extraSwitchFrames", "true"));
  private static final boolean SWITCH_LOAD_END = Boolean.parseBoolean(System.getProperty("jfzr.switchLoadEnd", "true"));
  private static final boolean SECTOR_SWITCH_ENABLED = Boolean.parseBoolean(System.getProperty("jfzr.sectorSwitch", "true"));
  private static final boolean WARP_UPLINK_LOG = Boolean.parseBoolean(System.getProperty("jfzr.warpUplinkLog", "true"));
  private static final boolean OFFICIAL_ONLY = Boolean.parseBoolean(System.getProperty("jfzr.officialOnly", "false"));
  private static final boolean FCAA_PROBE = Boolean.parseBoolean(System.getProperty("jfzr.fcaaProbe", "false"));
  private static final long FCAA_PROBE_INTERVAL_MS = Long.getLong("jfzr.fcaaProbeIntervalMs", 5000L);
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

  private final org.jfzr.net.aoi.SpatialAoiGrid.Scenes aoi=Boolean.getBoolean("jfzr.p9.aoi")
      ?new org.jfzr.net.aoi.SpatialAoiGrid.Scenes():null;

  private final org.jfzr.admin.SqliteWriteBatchEngine endgameLane;
  public GameHandler(GameContext var1) {
    this(var1,null);
  }

  public GameHandler(GameContext var1,org.jfzr.admin.SqliteWriteBatchEngine lane) {
    this.endgameLane=lane;
    this.ctx = var1;
    this.features = var1.features();
    this.inventoryActions = new InventoryActions(var1);
    this.equipmentActions = new EquipmentActions(var1);
    this.questSync = new QuestSync(var1);
    this.stageSettlement = new StageSettlementSync(var1);
  }

  private void sendCapturedPacket(Session var1, Packet var2) {
    if (var2.opcode() != 54262) {
      if (!QuestCodec.ownsSnapshotOpcode(var2.opcode())) {
        if (var2.opcode() != 59898) {
          if (var2.opcode() == 61962 && var1.currentStage() != null) {
            var2 = new Packet(
              var2.opcode(), RoleListBuilder.replaceAllWStrings(var2.body(), this.ctx.stageInfos().setting("capture_stage"), var1.currentStage())
            );
          }

          this.ctx.sendPacket(var1, var2);
        }
      }
    }
  }

  @Override
  public Stage stage() {
    return Stage.GAME;
  }

  @Override
  public void onConnect(Session var1) {
    // The gateway handoff binds this connection; accepting a TCP socket is not authentication.
    this.ctx.sendWhoAreYou(var1, 2);
  }

  @Override
  public void onPacket(Session var1, Packet var2) {
    if (var1.account().isEmpty()) {
      if (var2.opcode() != 46725 || !this.ctx.loginFrames().claimSwitch(var1, var2.body())) {
        log.warn("[Game] Invalid or expired channel transfer");
        var1.channel().close();
        return;
      }
    } else if (var2.opcode() == 46725) {
      var1.channel().close();
      return;
    }
    try (GameBatch.Scope var3 = GameBatch.forSession(this.ctx, var1)) {
      this.handlePacket(var1, var2);
    }
  }

  private void handlePacket(Session var1, Packet var2) {
    if (org.jfzr.feature.Phase9GameplayRouter.handle(this.ctx, var1, var2, endgameLane)) return;
    if (org.jfzr.feature.P4FeatureRouter.handle(this.ctx, var1, var2)) return;
    if(!var1.villageEntry()&&org.jfzr.protocol.LootPositionCodec.supports(var2.opcode()))var1.stageRoom().combat().observeMotion(var1,var2);
    VillageReturnSync.notePosition(var1, var2);
    if(aoi!=null)aoi.update(var1);
    MonsterLootSync.notePosition(var1, var2);
    if (org.jfzr.game.EnhanceSync.handle(this.ctx,var1,var2)) return;
    if (org.jfzr.game.TownShopSync.handle(this.ctx,var1,var2)) return;
    if (org.jfzr.economy.EconomyPacketRouter.tryHandle(this.ctx, var1, var2)) return;
    if (!SessionSelectionSync.onPacket(this.ctx, var1, var2)) {
      if (!MailInboxSync.onPacket(this.ctx, var1, var2)) {
        if (!TownTravelSync.onPacket(this.ctx, var1, var2)) {
          if (!new GuildHandler(this.ctx).handle(var1, var2.opcode(), var2.body())) {
            if (var2.opcode() == 50784) {
              if (var2.bodyLength() == 0 || var2.bodyLength() == 3) {
                var tower=var1.stageRoom().combat().tower();if(tower==null)StageServiceNpcSync.publish(this.ctx,var1);else tower.publishService(this.ctx,var1);
              }
            } else if (!new SkillActions(this.ctx).onPacket(var1, var2)) {
              if (!this.equipmentActions.onPacket(var1, var2)) {
                if (!var1.keepAliveStarted()) {
                  var1.keepAliveStarted(true);
                  this.ctx.startKeepAlive(var1);
                }

                if (FCAA_PROBE && var2.opcode() == 4985) {
                  long var3 = System.currentTimeMillis();
                  if (var3 - var1.diagnosticProbeMillis() >= FCAA_PROBE_INTERVAL_MS) {
                    var1.diagnosticProbeMillis(var3);
                    byte[] var5 = FcaaProbe.build();
                    this.ctx.sendRaw(var1, var5);
                    log.info(
                      "[Game] \u2605FCAA \u63a2\u9488\u5df2\u4e0b\u53d1\uff08{}\uff09\u2014\u2014 \u8bf7\u5728 x64dbg \u65ad\u70b9 008FF5AA/0043A9B7 \u89c2\u6d4b",
                      FcaaProbe.describe(var5)
                    );
                  }
                }

                this.dumpUplink(var2.opcode(), var2.body());

                try {
                  switch (var2.opcode()) {
                    case 141:
                      this.questSync.giveUp(var1, var2.body());
                      break;
                    case 312:
                      this.questSync.complete(var1, var2.body());
                      StageLicenseSync.publish(this.ctx, var1);
                      break;
                    case 1202:
                      this.questSync.accept(var1, var2.body());
                      StageLicenseSync.publish(this.ctx, var1);
                      break;
                    case 2522:
                    case 29041:
                      this.onCombatRecordOnly(var1, var2);
                      break;
                    case 2828:
                      this.onSyncProgress(var1, var2);
                      break;
                    case 3174:
                      log.info("[move] \u2605C2S 0x0C66 Move len={} body={}", var2.bodyLength(), Hex.toHex(var2.body(), 0, var2.bodyLength()));
                      this.features.onMoveItem(var1, var2);
                      break;
                    case 4761:
                      this.onRequestSwitchChannel(var1, var2);
                      break;
                    case 5827:
                      if (!this.features.onUplink(var1, var2)) {
                        this.onCombatRecordOnly(var1, var2);
                      }
                      break;
                    case 6941:
                      this.onStageReward(var1, var2);
                      break;
                    case 13090:
                      this.questSync.completedList(var1);
                      break;
                    case 14686:
                      this.onDeletePlayer(var1, var2);
                      break;
                    case 15289:
                      PromotionTrialSync.createNpc(this.ctx, var1, var2.body());
                      break;
                    case 15295:
                      this.onStageClear(var1, var2);
                      break;
                    case 33474: // ToServer::StageSystem::GetChaosTowerRandomBuff; only an earned floor can issue a draw.
                      var1.stageRoom().combat().claimTowerBuff(var2.body());break;
                    case 43422:
                      if(var1.stageRoom().combat().useSkill(var1,var2.body()))
                        this.ctx.sendPacket(var1,new Packet(8730,org.jfzr.protocol.StatusBundleCodec.build(var1.playerSerial(),java.util.Map.of("Mp",var1.combatPlayerMp()))));
                      break;
                    case 49002: // Type, Count, DefenderSerial, AttackerSerial: presentation activity only.
                    case 16108:
                      this.onCombatRecordOnly(var1, var2);
                      break;
                    case 16273:
                    case 23526:
                    case 25353:
                    case 32119:
                    case 38279:
                    case 39909:
                    case 47580:
                    case 49569:
                    case 49933:
                    case 60853:
                      this.features.onUplink(var1,var2);
                      break;
                    case 48993:
                      org.jfzr.game.ReviveSync.handle(this.ctx,var1,var2.body());
                      break;
                    case 22987:
                      this.onRequestAdditionalNpcPop(var1, var2);
                      break;
                    case 26069:
                      this.onEnterPopStageWarpGate(var1, var2);
                      break;
                    case 26550:
                    case 43086:
                      StageLicenseSync.publish(this.ctx, var1);
                      break;
                    case 26606:
                      this.onStageEnter(var1, var2);
                      break;
                    case 27262:
                      this.onRestorePlayer(var1, var2);
                      break;
                    case 30099:
                      this.onCashProductList(var1, var2);
                      break;
                    case 30122:
                      this.onStepInWarpGate(var1, var2);
                      break;
                    case 33371:
                      MonsterLootSync.pickup(this.ctx, var1, var2.body());
                      break;
                    case 35926:
                      this.onDestroyActors(var1, var2);
                      break;
                    case 36015:
                      this.onSelectPlayer(var1, var2);
                      break;
                    case 36188:
                    case 36915:
                      this.onStageLoaded(var1, var2);
                      break;
                    case 37951:
                      this.onReturnVillage(var1, var2);
                      break;
                    case 38875:
                      this.ctx.loginFrames().clearInputCommandReset(var1, var2);
                      break;
                    case 42680:
                      this.onProjectileHit(var1, var2);
                      break;
                    case 43611:
                      this.onRequestServerTime(var1, var2);
                      break;
                    case 45342:
                      PackageUseService.open(this.ctx, var1, var2);
                      break;
                    case 46725:
                      this.onSwitchChannel(var1, var2);
                      break;
                    case 48017:
                      this.questSync.completedForNpc(var1, var2.body());
                      break;
                    case 48065:
                      this.features.onUseItem(var1, var2);
                      break;
                    case 48859:
                      this.onSecondPassword(var1, var2);
                      break;
                    case 51026:
                      this.questSync.completeBatch(var1, var2.body());
                      break;
                    case 51357:
                    case 58586:
                      this.inventoryActions.handle(var1, var2);
                      break;
                    case 52247:
                      this.onCreatePlayer(var1, var2);
                      break;
                    case 53327:
                      this.onGuideReport(var1, var2);
                      break;
                    case 53775:
                      this.onStageEnterMid(var1, var2);
                      break;
                    case 54906:
                      this.onLocationConditionAchieve(var1, var2);
                      break;
                    case 55123:
                      this.onChangeSector(var1, var2);
                      break;
                    case 57398:
                      DyePointService.purchase(this.ctx, var1, var2);
                      break;
                    case 58300:
                      this.onListPlayers(var1, var2);
                      break;
                    case 61406:
                      this.questSync.updateNotice(var1, var2.body());
                      break;
                    case 65175:
                      this.onStageLoadRequest(var1, var2);
                      break;
                    case 65242:
                      this.onSkillBarChange(var1, var2);
                      break;
                    default:
                      int var9 = var2.opcode();
                      if (ClientUplinkTable.known(var9)) {
                        int var10 = ClientUplinkTable.disposition(var9);
                        log.info(
                          "[Game] \u5df2\u767b\u8bb0\u4e0a\u884c op=0x{} [{}] \u5904\u7f6e={} len={} body={}",
                          new Object[]{
                            Integer.toHexString(var9).toUpperCase(),
                            ClientUplinkTable.name(var9),
                            var10 == 1 ? "\u9700\u5e94\u7b54" : "\u53ea\u8bb0\u5f55",
                            var2.bodyLength(),
                            Hex.toHex(var2.body(), 0, Math.min(var2.bodyLength(), 48))
                          }
                        );
                        log.debug("[Game]   \u5907\u6ce8: {}", ClientUplinkTable.note(var9));
                      } else {
                        this.ctx.recordUnhandledOpcode(var9);
                        this.dumpUplink(var9, var2.body());
                        log.info(
                          "[Game] \u672a\u5b9e\u73b0 op=0x{} len={} body={}",
                          new Object[]{Integer.toHexString(var9).toUpperCase(), var2.bodyLength(), Hex.toHex(var2.body(), 0, Math.min(var2.bodyLength(), 80))}
                        );
                      }
                  }
                } catch (Throwable var8) {
                  log.error(
                    "[Game] \u2605\u5904\u7406 op=0x{} \u629b\u5f02\u5e38\uff08\u5df2\u541e\u6389\uff0c\u4fdd\u6301\u8fde\u63a5\uff09: {}",
                    Integer.toHexString(var2.opcode()).toUpperCase(),
                    var8.toString()
                  );
                  log.error("[Game]   \u5b8c\u6574\u5e27 hex={}", Hex.toHex(var2.body(), 0, var2.bodyLength()));

                  for (StackTraceElement var7 : var8.getStackTrace()) {
                    log.error("[Game]     at {}", var7);
                  }
                }
              }
            }
          }
        }
      }
    }
  }

  private void onSwitchChannel(Session var1, Packet var2) {
    log.info("[Game] Accepted channel handoff");

    for (int var3 = 1; var3 <= 5; var3++) {
      GameBatch.Frame var4 = new ServerFrameCatalog(this.ctx).frame(var1, var3);
      if (var4 == null) {
        log.warn("[Game]   \u5f15\u5bfc\u5e27 #{} \u7f3a\u5931", var3);
      } else {
        this.sendCapturedPacket(var1, new Packet(var4.opcode(), var4.body()));
      }
    }

    log.info("[Game] \u5f15\u5bfc\u5e27\u5df2\u4e0b\u53d1\uff08\u542b 0xBF8A SwitchChannel \u786e\u8ba4\uff09");
    this.registerAvailableQuests(var1, false);
  }

  private void onRequestSwitchChannel(Session var1, Packet var2) {
    String var3 = PlayerManagement.readLeadingWString(var2.body());
    log.info(
      "[Game] \u2605RequestSwitchChannel(\u5f00\u59cb\u6e38\u620f) channelId='{}' body={} \u2192 \u56de 0xBF8A \u5207\u9891\u9053\u786e\u8ba4",
      var3,
      Hex.toHex(var2.body(), 0, Math.min(var2.bodyLength(), 60))
    );
    GameBatch.Frame var4 = new ServerFrameCatalog(this.ctx).frame(var1, 4);
    if (var4 == null) {
      log.warn("[Game]   \u5f15\u5bfc\u5e27 #4 (0xBF8A) \u7f3a\u5931\uff0c\u65e0\u6cd5\u5e94\u7b54");
    } else {
      this.sendCapturedPacket(var1, new Packet(var4.opcode(), var4.body()));
      log.info(
        "[Game]   \u5df2\u56de 0xBF8A SwitchChannel ({}B) \u2014\u2014 \u5ba2\u6237\u7aef\u5e94\u89e3\u9664 Lock \u5e76\u8fdb\u5165\u9891\u9053",
        var4.body().length
      );
      if (var1.enter151Pending()) {
        log.info("[Game]   \u2605\u68c0\u6d4b\u5230 SDB \u5c31\u7eea\uff080x1299\uff09\u21d2 \u653e\u884c\u6302\u8d26\u7684 #151 JoinVillage");
        this.sendEnter151IfPending(var1);
      }
    }
  }

  private void onSecondPassword(Session var1, Packet var2) {
    log.info("[Game] RequestSecondPasswordState \u2192 \u56de #6 0xEF98");
    GameBatch.Frame var3 = new ServerFrameCatalog(this.ctx).frame(var1, 6);
    if (var3 != null) {
      this.sendCapturedPacket(var1, new Packet(var3.opcode(), var3.body()));
    }
  }

  private void onCashProductList(Session var1, Packet var2) {
    log.info("[Game] RequestDirectPurchaseProductInfoList(0x7593) \u2192 \u56de 0xB775 \u5546\u54c1\u8868 + 0xAF3A \u8d26\u53f7\u53d8\u66f4");
    GameBatch.Frame var3 = new ServerFrameCatalog(this.ctx).frame(var1, 7);
    if (var3 == null) {
      log.warn("[Game]   \u5e27\u5e93 #7 (0xB775) \u7f3a\u5931\uff0c\u65e0\u6cd5\u5e94\u7b54");
    } else {
      this.ctx.sendPacket(var1, new Packet(var3.opcode(), var3.body()));
      log.info("[Game]   \u5df2\u56de 0xB775 ({}B)", var3.body().length);
      if (!var1.vipFrameSent()) {
        var1.vipFrameSent(true);
        GameBatch.Frame var4 = new ServerFrameCatalog(this.ctx).frame(var1, 156);
        if (var4 != null) {
          this.sendCapturedPacket(var1, new Packet(var4.opcode(), var4.body()));
          log.info("[Game]   \u5df2\u56de 0xAF3A OnAccountChangeInfos ({}B) \u2014\u2014 VIP/\u8d26\u53f7\u53d8\u66f4", var4.body().length);
        } else {
          log.warn("[Game]   \u5e27\u5e93 #156 (0xAF3A) \u7f3a\u5931");
        }
      }
    }
  }

  private void onListPlayers(Session var1, Packet var2) {
    var1.characterId(-1);
    var1.equipmentSnapshot(null);
    var1.equipmentPublishedRevision(null);
    var1.actorStatusPublishedRevision(null);
    var1.actorStatusValues(Map.of());
    var1.identityFrameSent(false);
    String var3 = var1.account();
    log.info(
      "[Game] \u2605ListPlayers \u6536\u5230 account='{}' body={} \u2192 \u672c\u5730\u6784\u9020\u89d2\u8272\u5217\u8868",
      var3,
      Hex.toHex(var2.body(), 0, Math.min(var2.bodyLength(), 40))
    );
    this.pushRoleList(var1, var3);
  }

  private void pushRoleList(Session var1, String var2) {
    var1.equipmentListRevisions().clear();
    List<CharacterDao.Character> var3 = var2.isEmpty() ? List.of() : this.ctx.characters().listByLogin(var2);
    List<CharacterDao.Character> var4 = var3.stream().filter(var2x -> !this.ctx.characters().isDeleteExpired(var2, var2x.name())).toList();
    log.info("[Game] \u5e93\u4e2d\u89d2\u8272 {} \u4e2a: {}", var4.size(), var4.stream().map(CharacterDao.Character::name).toList());
    int var5 = Integer.getInteger("jfzr.roleListMax", 0);
    if (var5 > 0 && var4.size() > var5) {
      log.info(
        "[Game]   \u2605\u89d2\u8272\u5217\u8868\u6309 jfzr.roleListMax={} \u622a\u65ad\uff1a{} \u2192 {}\uff08\u5176\u4f59\u89c6\u4e3a\u526f\u89d2\u8272\uff0c\u4e0d\u53d1\u7ed9\u5ba2\u6237\u7aef UI\uff09",
        new Object[]{var5, var4.size(), var5}
      );
      var4 = var4.stream().limit((long)var5).toList();
    }

    for (int var6 = 8; var6 <= 12; var6++) {
      GameBatch.Frame var7 = new ServerFrameCatalog(this.ctx).frame(var1, var6);
      if (var7 != null) {
        this.sendCapturedPacket(var1, new Packet(var7.opcode(), var7.body()));
      }
    }

    GameBatch.Frame var17 = new ServerFrameCatalog(this.ctx).frame(var1, 13);
    if (var17 != null) {
      byte[] var18 = RoleListBuilder.wstr(var2);
      this.sendCapturedPacket(var1, new Packet(var17.opcode(), var18));
    }

    RoleBusinessFrames var19 = new RoleBusinessFrames(this.ctx);

    for (CharacterDao.Character var9 : (java.lang.Iterable<CharacterDao.Character>)(java.lang.Iterable<?>)(var4)) {
      RoleBusinessFrames.Snapshot var10 = var19.listSnapshot(var2, var9, true);
      var1.equipmentSnapshot(var10.equipment());
      List<Packet> var11 = var19.listFive(var10);

      for (int var15 : new int[]{15240, 15724, 56648, 16326, 48117}) {
        Packet var16 = var11.stream().filter(var1x -> var1x.opcode() == var15).findFirst().orElseThrow();
        this.ctx.sendPacket(var1, var16);
      }

      var1.equipmentListRevisions().put(var9.id(), var10.equipment().revision());
    }

    for (int var20 = 29; var20 <= 30; var20++) {
      GameBatch.Frame var22 = new ServerFrameCatalog(this.ctx).frame(var1, var20);
      if (var22 != null) {
        this.sendCapturedPacket(var1, new Packet(var22.opcode(), var22.body()));
      }
    }

    log.info("[Game] \u89d2\u8272\u5217\u8868\u672c\u5730\u6784\u9020\u5b8c\u6210\uff08\u89d2\u8272 {} \u4e2a\uff09", var4.size());
    List var21 = LoginTailFrames.build(this.ctx, var1);

    for (LoginTailFrames.Item var25 : (java.lang.Iterable<LoginTailFrames.Item>)(java.lang.Iterable<?>)(var21)) {
      this.sendCapturedPacket(var1, new Packet(var25.opcode(), var25.body()));
    }

    log.info("[Game] business login tail sent: {}", var21.size());
    CharacterDao.Character var24 = this.charOf(var1);
    var1.equipmentSnapshot(var24 == null ? null : this.ctx.equipment().snapshot(var24.id()));
    this.startEquipmentWatch(var1);
  }

  private void onCreatePlayer(Session var1, Packet var2) {
    String var3 = var1.account();
    byte[] var4 = var2.body();
    String var5 = PlayerManagement.readLeadingWString(var4);
    int var6 = PlayerManagement.parseClassType(var4, var5);
    int var7 = PlayerManagement.parsePlayerGender(var4, var5);
    int[] var8 = PlayerManagement.parseAppearance(var4, var5);
    int[] var9 = PlayerManagement.parseAppearanceColors(var4, var5);
    PlayerManagement.Customizing var10 = PlayerManagement.parseCustomizing(var4, var5);
    if (var10 == null) {
      this.ctx.sendPacket(var1, new Packet(1230, CreateReplyBuilder.buildNg(6)));
    } else {
      String var11 = var6 > 0 ? this.ctx.classCodeOf(var6) : null;
      log.info(
        "[Game] \u2605CreatePlayer \u8d26\u53f7='{}' \u89d2\u8272\u540d='{}' ClassType={} ({}) \u6027\u522b={} bodyLen={} body={}",
        new Object[]{var3, var5, var6, var11, var7 == 1 ? "\u7537" : (var7 == 2 ? "\u5973" : "?"), var4.length, Hex.toHex(var4, 0, Math.min(var4.length, 96))}
      );
      if (var8 != null) {
        log.info("[Game]   \u5916\u89c2\u90e8\u4ef6 hash={}", Arrays.toString(var8));
      }

      if (var9 != null) {
        log.info("[Game]   \u914d\u8272(c1,c2)={}", Arrays.toString(var9));
      }

      if (var5 != null && !var5.isBlank()) {
        if (this.ctx.characters().nameExists(var3, var5)) {
          log.warn("[Game]   \u521b\u5efa\u88ab\u62d2\uff1a\u89d2\u8272\u540d '{}' \u5df2\u5b58\u5728", var5);
          this.ctx.sendPacket(var1, new Packet(1230, CreateReplyBuilder.buildNg(6)));
        } else {
          byte var12 = 8;
          if (var12 > 0 && this.ctx.characters().countVisible(var3) >= var12) {
            log.warn("[Game]   \u521b\u5efa\u88ab\u62d2\uff1a\u89d2\u8272\u6570\u5df2\u8fbe\u4e0a\u9650 {}", var12);
            this.ctx.sendPacket(var1, new Packet(1230, CreateReplyBuilder.buildNg(6)));
          } else if (var6 <= 0) {
            log.warn("[Game]   \u521b\u5efa\u88ab\u62d2\uff1aClassType \u89e3\u6790\u5931\u8d25");
            this.ctx.sendPacket(var1, new Packet(1230, CreateReplyBuilder.buildNg(6)));
          } else {
            int var13 = this.ctx.characters().nextFreeSlot(var3);
            if (var13 < 0) {
              log.warn("[Game]   \u521b\u5efa\u88ab\u62d2\uff1a\u65e0\u7a7a\u95f2\u69fd\u4f4d");
              this.ctx.sendPacket(var1, new Packet(1230, CreateReplyBuilder.buildNg(6)));
            } else {
              CharacterDao.Character var14 = this.ctx.characters().create(var3, var13, var5, var6, 1, var8, var9);
              if (var14 == null) {
                log.error("[Game]   \u521b\u5efa\u843d\u5e93\u5931\u8d25\uff1a\u8d26\u53f7='{}' \u89d2\u8272\u540d='{}'", var3, var5);
                this.ctx.sendPacket(var1, new Packet(1230, CreateReplyBuilder.buildNg(6)));
              } else {
                if (var7 > 0) {
                  this.ctx.characters().updateGender(var14.id(), var7);
                }

                this.ctx.equipment().ensureDefaults(var14.id(), var6);
                this.ctx.classSkills().ensureInitialSkills(var14.id(), var11);
                new RoleBusinessFrames(this.ctx).saveCustomizing(var14.id(), var10);
                byte[] var15 = CreateReplyBuilder.buildOk(this.ctx, var3, var14);
                if (var15 == null) {
                  log.error(
                    "[Game]   0x04CE \u6a21\u677f\u4e0d\u53ef\u7528\uff08{}\uff09\u2014\u2014 \u9000\u5316\u4e3a\u5931\u8d25\u77ed\u5e94\u7b54\uff0c\u907f\u514d\u5ba2\u6237\u7aef\u8bfb\u7a7f\u5d29\u6e83",
                    CreateReplyBuilder.source()
                  );
                  var15 = CreateReplyBuilder.buildNg(6);
                }

                this.ctx.sendPacket(var1, new Packet(1230, var15));
                log.info(
                  "[Game] \u2714 \u89d2\u8272\u5df2\u521b\u5efa slot={} id={} \u540d\u5b57='{}' ClassType={} \u7b49\u7ea7={} \u5e94\u7b54={}B",
                  new Object[]{var13, var14.id(), var5, var6, 1, var15.length}
                );
                this.pushRoleList(var1, var3);
              }
            }
          }
        }
      } else {
        log.warn("[Game]   \u521b\u5efa\u88ab\u62d2\uff1a\u8bf7\u6c42\u91cc\u89e3\u6790\u4e0d\u51fa\u89d2\u8272\u540d");
        this.ctx.sendPacket(var1, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      }
    }
  }

  private void onDeletePlayer(Session var1, Packet var2) {
    String var3 = var1.account();
    String var4 = PlayerManagement.readLeadingWString(var2.body());
    log.info(
      "[Game] \u2605DeletePlayer \u8d26\u53f7='{}' \u89d2\u8272\u540d='{}' body={}",
      new Object[]{var3, var4, Hex.toHex(var2.body(), 0, Math.min(var2.bodyLength(), 80))}
    );
    CharacterDao.Character var5 = var4 != null && !var4.isBlank() ? this.ctx.characters().findByName(var3, var4) : null;
    if (var5 == null) {
      log.warn("[Game]   \u5220\u9664\u5931\u8d25\uff1a\u89d2\u8272\u4e0d\u5b58\u5728\u6216\u89e3\u6790\u4e0d\u51fa\u540d\u5b57");
      this.replyDelete(var1, false, (CharacterDao.Character)null);
    } else {
      boolean var6 = this.ctx.characters().isDeletePending(var3, var4);
      boolean var7 = var6 || this.ctx.characters().markDeleted(var3, var4);
      log.info(
        "[Game] \u2714 \u89d2\u8272 '{}' {}",
        var4,
        var6
          ? "\u5df2\u5728\u5220\u9664\u51b7\u9759\u671f\u5185\uff08\u5e42\u7b49\uff0c\u4e0d\u5237\u65b0\u622a\u6b62\u65f6\u523b\uff09"
          : "\u8fdb\u5165\u5220\u9664\u51b7\u9759\u671f 72h"
      );
      this.replyDelete(var1, var7, var5);
      if (var7) {
        this.pushRoleList(var1, var3);
      }
    }
  }

  private void replyDelete(Session var1, boolean var2, CharacterDao.Character var3) {
    ByteArrayOutputStream var4 = new ByteArrayOutputStream(32);
    writeU32(var4, var2 ? 0 : 1);
    var4.writeBytes(new PacketWriter().fieldTag("BlockExpiration").fieldTag("Apple::DateTime").u64(0L).toByteArray());
    if (var2 && var3 != null && var3.name() != null) {
      var4.writeBytes(RoleListBuilder.wstr(var3.name()));
    }

    byte[] var5 = var4.toByteArray();
    this.ctx.sendPacket(var1, new Packet(43570, var5));
    log.info("[Game]   \u4e0b\u53d1 DeletePlayer \u5e94\u7b54 result={} op=0xAA32 bodyLen={}", var2 ? "OK" : "NG", var5.length);
  }

  private void onRestorePlayer(Session var1, Packet var2) {
    String var3 = var1.account();
    String var4 = PlayerManagement.readLeadingWString(var2.body());
    log.info("[Game] \u2605RestorePlayer(\u64a4\u9500\u5220\u9664) \u8d26\u53f7='{}' \u89d2\u8272\u540d='{}'", var3, var4);
    CharacterDao.Character var5 = var4 != null && !var4.isBlank() ? this.ctx.characters().findByName(var3, var4) : null;
    if (var5 == null) {
      log.warn("[Game]   \u64a4\u9500\u5931\u8d25\uff1a\u89d2\u8272\u4e0d\u5b58\u5728");
      this.replyRestore(var1, false, var4);
    } else {
      boolean var6 = this.ctx.characters().restore(var3, var4);
      log.info(
        "[Game] \u2714 \u64a4\u9500\u5220\u9664 '{}' {}",
        var4,
        var6 ? "\u6210\u529f\uff0c\u89d2\u8272\u6062\u590d\u6b63\u5e38" : "\uff08\u672c\u5c31\u4e0d\u5728\u51b7\u9759\u671f\uff0c\u5e42\u7b49 OK\uff09"
      );
      this.replyRestore(var1, true, var4);
      this.pushRoleList(var1, var3);
    }
  }

  private void replyRestore(Session var1, boolean var2, String var3) {
    ByteArrayOutputStream var4 = new ByteArrayOutputStream(32);
    writeU32(var4, var2 ? 0 : 1);
    var4.writeBytes(RoleListBuilder.wstr(var3 == null ? "" : var3));
    byte[] var5 = var4.toByteArray();
    this.ctx.sendPacket(var1, new Packet(11629, var5));
    log.info("[Game]   \u4e0b\u53d1 RestorePlayer \u5e94\u7b54 result={} op=0x2D6D bodyLen={}", var2 ? "OK" : "NG", var5.length);
  }

  private static void writeU32(ByteArrayOutputStream var0, int var1) {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
    var0.write(var1 >>> 16 & 0xFF);
    var0.write(var1 >>> 24 & 0xFF);
  }

  private void onStageEnterMid(Session var1, Packet var2) {
    StartStagePacket.Result var3 = StartStagePacket.parse(var2.body());
    StageLicenseDao.Stage var4 = DungeonEntry.authorize(this.ctx, var1, var3);
    if (var4 != null) {
      var combat=var1.stageRoom().combat();
      if(combat.tower()!=null && org.jfzr.combat.ChaosTower.ID.equals(var4.id()) && !var3.restart())return;
      org.jfzr.combat.ChaosTower route=org.jfzr.combat.ChaosTower.ID.equals(var4.id())
          ?org.jfzr.combat.ChaosTower.create(this.ctx.database(),java.nio.file.Path.of(this.ctx.config().effectiveResourceRoot()),var3.difficulty(),java.util.concurrent.ThreadLocalRandom.current()):null;
      this.sendEnter151IfPending(var1);
      boolean var5 = var3.firstEntry();
      boolean var6 = var1.tutorialASent();
      boolean var7 = var1.villageEntry();
      boolean var8 = !var3.gateName().isBlank();
      boolean var9 = var7 && "STAGE".equals(var4.type());
      String var10 = var1.currentStage();
      String var11 = var7 ? var10 : null;
      StageLicenseDao.ReturnPoint var12 = var9 ? VillageReturnSync.departure(var1) : null;
      if ("STAGE".equals(var4.type())) {
        var1.pendingVillageReturn(null);
      }

      var1.resetQuestActors();
      var1.loadRound(0);
      var1.identityFrameSent(false);
      var1.tutorialASent(false);
      var1.round1TailSent(false);
      var1.postEnterSent(false);
      var1.currentStage(var4.id());
      var1.villageEntry("VILLAGE".equals(var4.type()));
      if (var1.villageEntry()) {
        var1.villageASent(false);
        var1.villageCSent(false);
      }
      var1.dungeonDifficulty(var3.difficulty());
      var1.nextStageEntry(var6 && !var7 && !Objects.equals(var10, var4.id()));
      if (!var1.villageEntry() && (var9 || var5 || var3.restart() || !Objects.equals(var10, var4.id()))) {
        this.ctx.stageLicenses().recordEntry((long)var1.characterId(), var4.id(), this.ctx.stageLicenses().difficulty(var3.difficulty()), var11, var12);
      }

      log.info(
        "[dungeon-entry] selected stage={} difficulty={} first={} fromVillage={} gate={} previous={}",
        new Object[]{var4.id(), var3.difficulty(), var5, var7, var3.gateName(), var10}
      );
      boolean var13 = route!=null || var9 || var5 || var3.restart() || !var1.currentStage().equals(var1.sectorResetStage());
      if (var13) {
        if (!var1.villageEntry()) {
          var1.dungeonRunId(UUID.randomUUID().toString());
          var1.dungeonRunStartedAtMillis(System.currentTimeMillis());
        }

        var1.sectorResetStage(var1.currentStage());
        var1.stageRoom().combat().resetSectorClear();
        log.info(
          "[Game]   \u2605\u8fdb\u5165\u5173\u5361 {} \u21d2 \u5df2\u91cd\u7f6e\u6e05\u573a/\u602a\u7269 Serial \u72b6\u6001\uff08\u6bb5\u4e0b\u53d1\u524d\uff09",
          var1.currentStage()
        );
      }

      combat.tower(route);
      if(route!=null){var1.clearedSectors().clear();var1.clearWaveAckCounts();var1.monsterDeathOpenedDoor(false);var1.pendingSectorName(null);var1.pendingSectorTail(null);var1.pendingLoadEndBody(null);}
      combat.setCurrentSector(var1,route==null?this.ctx.stageInfos().startingSector(var1.currentStage()):route.source().sector());
      var1.combatBossSector(route==null?this.ctx.stageInfos().bossSector(var1.currentStage(),var1.combatSector()):route.last());
      if (var1.villageEntry()) {
        for (int var17 : this.ctx.stageInfos().sequence("village.data")) {
          this.sendBusinessReference(var1, var17);
        }
      } else {
        this.sendStageData(var1, var3);
      }

      log.info("[Game] stage data generated from current business state stage={} difficulty={}", var1.currentStage(), var1.dungeonDifficulty());
    }
  }

  private boolean sendTutorialASegment(Session var1, String var2) {
    if (var1.tutorialASent()) {
      return false;
    } else {
      var1.tutorialASent(true);
      CharacterDao.Character var3 = this.charOf(var1);
      this.sendIdentityFrame(var1, var3);
      StageBusinessFrames var4 = new StageBusinessFrames(this.ctx);
      var tower=var1.stageRoom().combat().tower();
      if(tower!=null){for(Packet npc:tower.spawn(var1,false))this.ctx.sendPacket(var1,npc);
        this.ctx.sendPacket(var1,var4.loadEnd(var1));this.sendSetEquipment(var1,var3,"tower equipment");return true;}
      boolean var5 = false;
      boolean var6 = false;
      boolean var7 = false;
      boolean var8 = false;
      int var9 = 0;

      for (int var13 : this.stageSegment(var1, "actor")) {
        int var14 = ServerFrameCatalog.opcodeAt(var13);
        if (var14 != 38903 && var14 != 56143 && var14 != 5389) {
          if (var14 == 27988) {
            if (!var6) {
              for (Packet var30 : var4.fixedNpcs(var1)) {
                this.ctx.sendPacket(var1, var30);
                var9++;
              }

              var6 = true;
            }
          } else if (var14 == 63236) {
            if (!var5) {
              for (Packet var29 : var4.baseNpcs(var1)) {
                this.ctx.sendPacket(var1, var29);
                var9++;
              }

              var5 = true;
            }
          } else if (var14 != 40805) {
            this.sendBusinessReference(var1, var13);
          } else {
            if (!var6) {
              for (Packet var27 : var4.fixedNpcs(var1)) {
                this.ctx.sendPacket(var1, var27);
                var9++;
              }

              var6 = true;
            }

            if (!var5) {
              for (Packet var28 : var4.baseNpcs(var1)) {
                this.ctx.sendPacket(var1, var28);
                var9++;
              }

              var5 = true;
            }

            this.ctx.sendPacket(var1, var4.loadEnd(var1));
            var8 = true;
          }
        } else {
          if (!var7 && !var1.combatBossSector()) {
            for (Packet var16 : var4.questTail(var1)) {
              this.ctx.sendPacket(var1, var16);
            }
          }

          var7 = true;
        }
      }

      if (!var7 && !var1.combatBossSector()) {
        for (Packet var20 : var4.questTail(var1)) {
          this.ctx.sendPacket(var1, var20);
        }
      }

      if (!var6) {
        for (Packet var21 : var4.fixedNpcs(var1)) {
          this.ctx.sendPacket(var1, var21);
          var9++;
        }
      }

      if (!var5) {
        for (Packet var22 : var4.baseNpcs(var1)) {
          this.ctx.sendPacket(var1, var22);
          var9++;
        }
      }

      if (!var8) {
        this.ctx.sendPacket(var1, var4.loadEnd(var1));
      }

      this.sendSetEquipment(var1, var3, "stage actor equipment");
      log.info("[Game] stage actor business packets: stage={} sector={} NPCs={}", new Object[]{var1.currentStage(), var1.combatSector(), var9});
      return true;
    }
  }

  private void sendEnter151IfPending(Session var1) {
    if (var1.enter151Pending()) {
      CharacterDao.Character var2 = var1.characterId() > 0 ? this.ctx.characters().findById((long)var1.characterId()) : null;
      GameHandler.EntryRoute var3 = this.resolveEntryRoute(var2);
      String var4 = var3.stage();
      String var5 = var3.sector();
      var1.villageEntry(var3.village());
      if (var2 != null && var3.village() && var4 != null && !var4.isBlank()) {
        try {
          this.ctx.progress().recordVillageEnter(var2.id(), var4);
          log.info("[Game]   \u767b\u5f55\u5df2\u786e\u8ba4\u6240\u5728\u57ce\u9547\uff1achar={} village={}", var2.id(), var4);
        } catch (RuntimeException var7) {
          log.warn("[Game]   \u767b\u5f55\u5199\u57ce\u9547\u5931\u8d25: {}", var7.getMessage());
        }
      }

      Packet var6 = new StageBusinessFrames(this.ctx).joinVillage(var1, var4, var5, !var3.village(), false, false);
      this.ctx.sendPacket(var1, var6);
      var1.enter151Pending(false);
      log.info("[Game] released business JoinVillage stage={} sector={} firstPlay={}", new Object[]{var4, var5, !var3.village()});
      this.restoreInventoryAfterEntry(var1);
    }
  }

  private boolean isOldCharacter(Session var1) {
    CharacterDao.Character var2 = var1.characterId() > 0 ? this.ctx.characters().findById((long)var1.characterId()) : null;
    if (var2 == null) {
      return false;
    } else {
      CharacterProgressDao.Progress var3 = this.ctx.progress().find(var2.id());
      return var3 != null && var3.tutorialDone();
    }
  }

  private boolean sendSetEquipment(Session var1, CharacterDao.Character var2, String var3) {
    if (var2 == null) {
      return false;
    } else {
      var1.equipmentSnapshot(this.ctx.equipment().snapshot(var2.id()));
      this.sendCapturedPacket(var1, new ServerFrameCatalog(this.ctx).equipment(var1, var2));
      return true;
    }
  }

  private void startEquipmentWatch(Session var1) {
    if (!var1.equipmentWatchStarted()) {
      var1.equipmentWatchStarted(true);
      ScheduledFuture var2 = var1.channel().eventLoop().scheduleWithFixedDelay(() -> {
        if (var1.channel().isActive() && !var1.gate().isOpen()) {
          try {
            if (var1.characterId() <= 0) {
              this.refreshListEquipment(var1);
              return;
            }

            CharacterDao.Character var2x = this.charOf(var1);
            if (var2x == null) {
              return;
            }

            EquipmentSnapshot var3 = this.ctx.equipment().snapshot(var2x.id());
            EquipmentSnapshot var4 = var1.equipmentSnapshot();
            if (var3.revision().equals(var1.equipmentPublishedRevision())) {
              if (var1.identityFrameSent()) {
                ActorEquipmentStatusSync.publish(this.ctx, var1);
              }

              return;
            }

            var1.equipmentSnapshot(var3);

            try {
              RoleBusinessFrames var5 = new RoleBusinessFrames(this.ctx);
              RoleBusinessFrames.Snapshot var6 = var5.snapshot(var1.account(), var2x, var1.villageEntry());
              this.ctx.sendPacket(var1, var5.byOpcode(var6, 48117));
              this.ctx.sendPacket(var1, var5.byOpcode(var6, 56648));
              if (var1.identityFrameSent() && var1.playerSerial() != 0) {
                this.ctx.sendPacket(var1, new ServerFrameCatalog(this.ctx).equipment(var1, var2x));
              }

              var1.equipmentPublishedRevision(var3.revision());
              log.info("[Equipment] refreshed character={} revision={}", var2x.id(), var3.revision());
            } catch (RuntimeException var7) {
              var1.equipmentSnapshot(var4);
              throw var7;
            }
          } catch (RuntimeException var8) {
            log.error("[Equipment] refresh failed for character {}: {}", var1.characterId(), var8.getMessage());
          }
        }
      }, 1L, Boolean.getBoolean("jfzr.p9.eco") ? 3L : 1L, TimeUnit.SECONDS);
      var1.channel().closeFuture().addListener(var1x -> var2.cancel(false));
    }
  }

  private void refreshListEquipment(Session var1) {
    for (CharacterDao.Character var3 : this.ctx.characters().listByLogin(var1.account())) {
      String var4 = var1.equipmentListRevisions().get(var3.id());
      if (var4 != null) {
        EquipmentSnapshot var5 = this.ctx.equipment().snapshot(var3.id());
        if (!var4.equals(var5.revision())) {
          var1.equipmentSnapshot(var5);

          try {
            RoleBusinessFrames var6 = new RoleBusinessFrames(this.ctx);
            RoleBusinessFrames.Snapshot var7 = var6.snapshot(var1.account(), var3, true);
            this.ctx.sendPacket(var1, var6.byOpcode(var7, 48117));
            this.ctx.sendPacket(var1, var6.byOpcode(var7, 56648));
            var1.equipmentListRevisions().put(var3.id(), var5.revision());
            log.info("[Equipment] list refreshed character={} revision={}", var3.id(), var5.revision());
          } finally {
            var1.equipmentSnapshot(null);
          }
        }
      }
    }
  }

  private void onSkillBarChange(Session var1, Packet var2) {
    SkillBarChangePacket.Result var3 = SkillBarChangePacket.parse(var2.body());
    if (var3 == null) {
      log.warn("[Game] !0xFEDA \u6280\u80fd\u680f\u4f4d\u5305\u7ed3\u6784\u4e0d\u5408\u6cd5 ({}B)", new Object[]{var2.bodyLength()});
    } else {
      int var4 = var1.characterId();
      if (var4 <= 0) {
        log.warn("[Game] !0xFEDA \u65e0\u5f53\u524d\u89d2\u8272\uff0c\u5ffd\u7565 slot={}", new Object[]{var3.slot()});
      } else if (var3.empty()) {
        String var7 = this.ctx.classSkills().clearSlotAt((long)var4, var3.slot());
        byte[] var6 = QuickSlotBuilder.build(var3.slot(), "SKILL", null);
        if (var6 != null) {
          this.ctx.sendPacket(var1, new Packet(6267, var6));
          log.info(
            "[Game]   \u26050x187B \u7f6e\u7a7a\u5e94\u7b54 slot={} (\u539f\u6280\u80fd={}) ({}B)",
            new Object[]{var3.slot(), var7 == null ? "(\u7a7a)" : var7, var6.length}
          );
        } else {
          log.warn("[Game] !0x187B \u7f6e\u7a7a\u5e94\u7b54\u6784\u5efa\u5931\u8d25 slot={}", var3.slot());
        }
      } else {
        this.ctx.classSkills().setSlotOrder((long)var4, var3.name(), var3.slot());
        log.info(
          "[Game]   \u26050xFEDA \u6280\u80fd\u680f\u4f4d {} <- {} (\u89d2\u8272 {})",
          new Object[]{var3.outsideBar() ? "\u680f\u5916" : var3.slot(), var3.name(), var4}
        );
        if (var3.outsideBar()) {
          log.info("[Game]   \u26050xFEDA {} \u5df2\u79fb\u51fa\u6280\u80fd\u680f", var3.name());
        } else {
          byte[] var5 = QuickSlotBuilder.build(var3.slot(), "SKILL", var3.name());
          if (var5 == null) {
            log.warn("[Game] !0x187B \u5e94\u7b54\u6784\u5efa\u5931\u8d25 slot={} skill={}", new Object[]{var3.slot(), var3.name()});
          } else {
            this.ctx.sendPacket(var1, new Packet(6267, var5));
            log.info("[Game]   \u26050x187B \u5feb\u6377\u680f\u5e94\u7b54 slot={} skill={} ({}B)", new Object[]{var3.slot(), var3.name(), var5.length});
          }
        }
      }
    }
  }

  private void sendSkillSlotFrame(Session var1, long var2) {
    CharacterDao.Character var4 = this.ctx.characters().findById(var2);
    if (var4 != null) {
      RoleBusinessFrames var5 = new RoleBusinessFrames(this.ctx);
      this.ctx.sendPacket(var1, var5.byOpcode(var5.snapshot(var1.account(), var4, var1.villageEntry()), 58553));
    }
  }

  private void onGuideReport(Session var1, Packet var2) {
    TutorialProgressSync.Report report = TutorialProgressSync.parseReport(var2.body());
    if (report == null) {
      log.warn("[tutorial-state] rejected malformed 0xD04F report len={}", var2.bodyLength());
      return;
    }
    String var3 = report.playerId();
    String var5 = report.tutorialId();
    log.info("[Game] \u2605GuideReport(0xD04F) \u89d2\u8272='{}' \u5f15\u5bfc\u952e='{}'", var3, var5);
    CharacterDao.Character var6 = this.charOf(var1);
    if (var6 != null && var6.name().equals(var3) && !var5.isBlank() && var5.length() <= 1023) {
      this.ctx.tutorials().report(var6.id(), var5);
      if ("TutorialStage".equals(var5)) {
        if (var1.villageEntry()) {
          for (Packet var8 : new StageBusinessFrames(this.ctx).questTail(var1)) {
            this.ctx.sendPacket(var1, var8);
          }

          log.info("[Game] TutorialStage village route restored persisted quest state");
          return;
        }

        if (var1.characterId() > 0) {
          this.ctx.characters().findById((long)var1.characterId());
        } else {
          Object var7 = null;
        }

        log.info("[Game]   TutorialStage \u2192 \u8eab\u4efd\u5e27+A \u6bb5\u6539\u4e3a\u7b49 0xFE97(\u8f6e1) \u4e0b\u53d1\uff08\u65e0\u515c\u5e95\uff09");
      } else {
        this.ctx.sendPacket(var1, new Packet(62966, TutorialProgressSync.reportBody(var3, var5)));
        log.info("[tutorial-state] char={} old={} reported marker={} persisted and acknowledged", new Object[]{var6.id(), this.isOldCharacter(var1), var5});
      }
    } else {
      log.warn("[tutorial-state] rejected report for unmatched character or invalid marker");
    }
  }

  private static String firstWStringFrom(byte[] var0, int var1) {
    if (var0 != null && var1 + 2 <= var0.length) {
      try {
        int var2 = var0[var1] & 255 | (var0[var1 + 1] & 255) << 8;
        return var2 > 0 && var1 + 2 + var2 * 2 <= var0.length ? new String(var0, var1 + 2, var2 * 2, StandardCharsets.UTF_16LE).replace("\u0000", "") : "";
      } catch (RuntimeException var3) {
        return "";
      }
    } else {
      return "";
    }
  }

  private void onLocationConditionAchieve(Session var1, Packet var2) {
    log.info(
      "[Game] LocationConditionAchieve(0xD67A) \u4f4d\u7f6e\u6761\u4ef6\u8fbe\u6210\u4e0a\u62a5 len={}\uff08\u65e0\u9700\u5e94\u7b54\uff0c\u4ec5\u8bb0\u5f55\uff09",
      var2.bodyLength()
    );
  }

  private void onRequestServerTime(Session var1, Packet var2) {
    this.ctx.sendPacket(var1, new StageBusinessFrames(this.ctx).clock());
  }

  private void onStageLoadRequest(Session var1, Packet var2) {
    log.info("[Game] \u2605StageLoadRequest(0xFE97) \u6536\u5230 \u2192 \u56de\u8fdb\u56fe\u52a0\u8f7d\u6bb5");
    var1.gate().close(var1, (var1x, var2x, var3x) -> this.ctx.sendRaw(var1x, new Packet(var2x, var3x)), "0xFE97 LoadEnd");
    boolean var3 = false;
    int[] var4 = var1.pendingSectorTail();
    if (var4 != null && var4.length >= 6) {
      var1.pendingSectorTail((int[])null);
      int var5 = 0;
      if (var4[4] == 1) {
        var5 += this.sendSynthesizedSpawns(var1);
      }

      StageBusinessFrames var6 = new StageBusinessFrames(this.ctx);

      for (Packet var8 : var1.stageRoom().combat().tower()==null?var6.fixedNpcs(var1):java.util.List.<Packet>of()) {
        this.ctx.sendPacket(var1, var8);
        var5++;
      }

      if (var1.stageRoom().combat().tower()==null&&!var1.combatBossSector()) {
        for (Packet var17 : var6.questTail(var1)) {
          this.ctx.sendPacket(var1, var17);
          var5++;
        }
      }

      log.info(
        "[Game]   \u2605\u6362\u533a\u5c3e\u5e27 #{}-#{} + #{}-#{} \u5df2\u53d1 {} \u5e27\uff08\u5b98\u65b9\u5728 0xFE97 \u540e 35ms \u53d1\uff09",
        new Object[]{var4[0], var4[1], var4[2], var4[3], var5}
      );
      var3 = true;
      String var15 = var1.pendingReopenGate();
      if (var15 != null && !var15.isBlank() && var15.equals(var1.combatSector())) {
        var1.pendingReopenGate(null);
        this.sendWarpGateOpen(var1, "\u8fd4\u56de\u5df2\u6e05\u6247\u533a " + var15);
      }
    }

    byte[] var11 = var1.pendingLoadEndBody();
    if (var11 != null) {
      var1.pendingLoadEndBody((byte[])null);
      long var12 = Long.getLong("jfzr.changeSectorLoadEndDelayMs", 35L);
      var1.channel()
        .eventLoop()
        .schedule(
          () -> {
            if (var1.channel().isActive()) {
              this.ctx.sendPacket(var1, new Packet(31622, var11));
              log.info(
                "[Game]   \u2605\u5df2\u4e0b\u53d1 0x7B86 ChangeSectorLoadEnd\uff08\u5ef6\u8fdf {}ms\uff0c\u5b98\u65b9=0xFE97 \u540e 35ms\uff0c\u4ec5 1 \u6b21\uff09len={}",
                var12,
                var11.length
              );
              var1.changeSectorLoadEndSent(true);
            }
          },
          var12,
          TimeUnit.MILLISECONDS
        );
    }

    CharacterDao.Character var13 = var1.characterId() > 0 ? this.ctx.characters().findById((long)var1.characterId()) : null;
    String var16 = this.currentName(var1);
    if (var1.villageEntry()) {
      if (!var1.villageASent()) {
        var1.villageASent(true);
        StageBusinessFrames var18 = new StageBusinessFrames(this.ctx);
        this.ctx.sendPacket(var1, var18.clock());

        for (Packet var10 : var18.questTail(var1)) {
          this.ctx.sendPacket(var1, var10);
        }

        this.sendIdentityFrame(var1, var13);
        this.sendSetEquipment(var1, var13, "village actor equipment");
        if (var13 != null) {
          var1.equipmentSnapshot(this.ctx.equipment().snapshot(var13.id()));
          this.ctx.sendPacket(var1, new Packet(56648, EquipmentBuilder.build(var1.account(), var13.name(), var1.equipmentSnapshot())));
        }

        this.sendActualOtherPlayers(var1);
        log.info("[Game] village actor business state created");
      }
    } else {
      int var19 = var1.nextLoadRound();
      if (var19 == 1) {
        boolean var20 = this.sendTutorialASegment(var1, var16);
        log.info("[Game]   \u2605\u8f6e1\uff08\u9996\u4e2a 0xFE97=92%\uff09\u21d2 \u6559\u7a0b\u5173\u8fdb\u56fe\u6bb5\u4e0b\u53d1={}", var20);
      } else if (var19 == 2) {
        if (var3) {
          log.info(
            "[Game]   \u2605\u8f6e{}\uff08ChangeSector \u91cd\u722c\uff09\u21d2 \u5c3e\u5e27 #219-233 \u5df2\u7531 pendingSectorTail \u53d1\u8fc7\uff0c\u8df3\u8fc7\uff08\u9632\u91cd\u590d\uff09",
            var19
          );
        } else {
          log.info("[Game] repeated LoadEnd without a pending target does not resurrect an earlier sector (round={})", var19);
        }
      } else {
        log.warn(
          "[Game]   \u2605\u8f6e{}\uff1a\u5ba2\u6237\u7aef\u91cd\u590d 0xFE97\uff08\u5f02\u5e38\u91cd\u722c\uff09\uff0c\u672c\u7aef\u4e0d\u518d\u4e0b\u53d1\u4efb\u4f55\u6bb5",
          var19
        );
      }
    }
  }

  private void resetDungeonStateOnReturnVillage(Session var1) {
    String var2 = var1 == null ? null : var1.currentStage();
    var1.leaveStageRoom();
    var1.clearWaveAckCounts();
    var1.pendingSectorTail(null);
    var1.pendingSectorName(null);
    var1.changeSectorLoadEndSent(false);
    var1.combatBossSector(false);
    var1.sectorResetStage(null);
    var1.clearedSectors().clear();
    log.info(
      "[Game]   \u2605\u8fd4\u56de\u57ce\u9547 \u21d2 \u5df2\u91cd\u7f6e\u526f\u672c\u72b6\u6001\uff08\u539f stage={}\uff1b\u5f53\u524d\u6309\u3010\u5168\u90e8\u526f\u672c\u3011\u5904\u7406\uff0c\u7279\u5b9a\u526f\u672c\u8c41\u514d\u5f85\u8865\u5145\uff09",
      var2
    );
  }

  private void onReturnVillage(Session var1, Packet var2) {
    log.info("[Game] \u2605ReturnVillage(0x943F) \u6536\u5230 body={}", Hex.toHex(var2.body(), 0, Math.min(var2.bodyLength(), 40)));
    MonsterExperienceSync.drain(this.ctx, var1);
    this.resetDungeonStateOnReturnVillage(var1);
    CharacterDao.Character var3 = var1.characterId() > 0 ? this.ctx.characters().findById((long)var1.characterId()) : null;
    String var4 = null;
    if (var3 != null) {
      try {
        var4 = this.ctx.stageLicenses().latestOriginVillage(var3.id());
      } catch (RuntimeException var10) {
        log.warn("[Game]   \u8bfb\u53d6\u56de\u57ce\u6765\u6e90\u57ce\u9547\u5931\u8d25: {}", var10.getMessage());
      }

      if (var4 == null || var4.isBlank()) {
        try {
          CharacterProgressDao.Progress var5 = this.ctx.progress().find(var3.id());
          if (var5 != null && var5.currentVillage() != null && !var5.currentVillage().isBlank()) {
            var4 = var5.currentVillage();
          }
        } catch (RuntimeException var9) {
          log.warn("[Game]   \u8bfb\u53d6\u6700\u540e\u6240\u5728\u57ce\u9547\u5931\u8d25: {}", var9.getMessage());
        }
      }
    }

    if (var4 == null || var4.isBlank()) {
      var4 = this.ctx.stageInfos().setting("default_village");
    }

    StageLicenseDao.ReturnPoint var11 = var3 == null ? null : this.ctx.stageLicenses().latestOriginPoint(var3.id(), var4);
    String var6 = var11 == null ? this.ctx.stageInfos().startingSector(var4) : var11.sector();
    var1.pendingVillageReturn(var11);
    log.info(
      "[dungeon-return] \u56de\u57ce\u76ee\u7684\u5730={} \uff08\u6765\u6e90={}\uff09",
      var4,
      var3 == null ? "\u914d\u7f6e\u9ed8\u8ba4" : "origin_village/current_village \u94fe"
    );
    if (var3 != null) {
      try {
        boolean var7 = this.ctx.tutorials().state(var3.id()).tutorialDone();
        this.ctx.progress().recordVillageEnter(var3.id(), var4);
        if (!var7) {
          TutorialProgressSync.publishCompletion(this.ctx, var1, var3.name());
        }
      } catch (RuntimeException var8) {
        log.warn("[Game]   \u8bb0\u5f55\u56de\u6751\u5931\u8d25: {}", var8.getMessage());
      }
    }

    var1.dungeonRunId(null);
    var1.dungeonRunStartedAtMillis(0L);
    var1.villageEntry(true);
    var1.resetQuestActors();
    var1.villageASent(false);
    var1.villageCSent(false);
    var1.identityFrameSent(false);
    var1.currentStage(var4);
    var1.combatSector(var6);
    byte[] var12 = VillageReturnCodec.success(var4, var6, System.currentTimeMillis());
    this.ctx.sendPacket(var1, new Packet(11111, var12));
    log.info("[dungeon-return] 0x2B67 ReturnVillage village={} sector={} bytes={} acknowledges=0x943F", new Object[]{var4, var6, var12.length});
  }

  private void onStageReward(Session var1, Packet var2) {
    var tower=var1.stageRoom().combat().tower();if(tower!=null)tower.reserveServiceSlot(var1);
    this.stageSettlement.claim(var1,var2.body());
    if(tower!=null)tower.publishService(this.ctx,var1);
  }

  private void onStageClear(Session var1, Packet var2) {
    log.info("[Game] \u2605StageClear(0x3BBF) \u6536\u5230 len={} body={}", var2.bodyLength(), Hex.toHex(var2.body(), 0, Math.min(var2.bodyLength(), 60)));
    CharacterDao.Character var3 = var1.characterId() > 0 ? this.ctx.characters().findById((long)var1.characterId()) : null;
    if (var3 != null) {
      CharacterProgressDao.Progress var4 = this.ctx.progress().find(var3.id());

      try {
        log.info(
          "[Game]   \u2605\u901a\u5173\uff1a\u6559\u7a0b\u5173\u7ed3\u675f\u65f6\u673a\u5df2\u6539\u4e3a\u300c\u89d2\u8272\u7b2c\u4e00\u6b21\u8fdb\u5165\u6751\u5e84\u300d\uff08\u6b64\u5904\u4e0d\u518d\u6807\u8bb0 tutorial_done\uff09"
        );
      } catch (RuntimeException var6) {
        log.warn("[Game]   \u901a\u5173\u8bb0\u5f55\u5931\u8d25: {}", var6.getMessage());
      }
    }

    byte[] var7 = var2.body();
    this.ctx.sendPacket(var1, new Packet(8773, var7 == null ? new byte[0] : var7));
    log.info("[Game]   StageClear \u2192 \u5df2\u56de 0x2245 \u5e94\u7b54 ({}B)", var7 == null ? 0 : var7.length);
  }

  private static byte[] buildAllLoadEndBody() {
    byte[] var0 = new byte[14];
    int var1 = (int)(System.currentTimeMillis() & 4294967295L);
    var0[0] = (byte)(var1 & 0xFF);
    var0[1] = (byte)(var1 >>> 8 & 0xFF);
    var0[2] = (byte)(var1 >>> 16 & 0xFF);
    var0[3] = (byte)(var1 >>> 24 & 0xFF);
    return var0;
  }

  private static byte[] joinVillageBody(String var0, String var1) {
    ByteArrayOutputStream var2 = new ByteArrayOutputStream(64);
    var2.writeBytes(RoleListBuilder.wstr(var0));
    var2.writeBytes(RoleListBuilder.wstr(var1));
    return var2.toByteArray();
  }

  private void onStageLoaded(Session var1, Packet var2) {
    if (var1.combatSector() == null) {
      var1.stageRoom().combat().setCurrentSector(var1, this.ctx.stageInfos().startingSector(var1.currentStage()));
    }

    log.info("[Game] \u2605StageLoaded(0x{}) \u6536\u5230 \u2192 \u56de\u540e\u7eed\u6bb5", Integer.toHexString(var2.opcode()).toUpperCase());
    if (!var1.availableAllScanned()) {
      var1.availableAllScanned(true);
      this.registerAvailableQuests(var1, true);
      this.acceptFirstMainQuestIfNeeded(var1);
    } else {
      this.registerAvailableQuests(var1, false);
    }

    var1.gate().close(var1, (var1x, var2x, var3x) -> this.ctx.sendRaw(var1x, new Packet(var2x, var3x)), "0x9033 ActorsLoaded");
    boolean var3 = var1.pendingSectorName() != null;
    if (var3) {
      this.sendSectorFrames(var1, "post");
      var1.pendingSectorName(null);
    }

    byte[] var4 = var1.pendingLoadEndBody();
    if (var4 != null) {
      var1.pendingLoadEndBody((byte[])null);
      if (var1.changeSectorLoadEndSent()) {
        log.info("[Game]   \uff080x7B86 \u5df2\u7531 0xFE97 \u8def\u5f84\u4e0b\u53d1\uff0c\u515c\u5e95\u8def\u5f84\u8df3\u8fc7\uff0c\u9632\u91cd\u590d\uff09");
      } else {
        long var5 = Long.getLong("jfzr.changeSectorLoadEndDelayMs", 35L);
        var1.channel()
          .eventLoop()
          .schedule(
            () -> {
              if (var1.channel().isActive()) {
                this.ctx.sendPacket(var1, new Packet(31622, var4));
                var1.changeSectorLoadEndSent(true);
                log.info(
                  "[Game]   \u2605\u5df2\u4e0b\u53d1 0x7B86\uff08\u515c\u5e95\u8def\u5f84\uff0c\u5ef6\u8fdf {}ms\uff0c\u4ec5 1 \u6b21\uff09len={}",
                  var5,
                  var4.length
                );
              }
            },
            var5,
            TimeUnit.MILLISECONDS
          );
      }
    }

    if (var1.villageEntry()) {
      if (var1.villageCSent()) {
        log.info("[Game]   \u6751\u5e84 C \u6bb5\u5df2\u53d1\u8fc7\uff0c\u8df3\u8fc7");
      } else {
        var1.villageCSent(true);
        String var9 = this.currentName(var1);
        int var6 = 0;

        try (var batch = this.ctx.writeBatch(var1)) {
          for (Packet var8 : new StageBusinessFrames(this.ctx).fixedNpcs(var1)) {
            this.ctx.sendPacket(var1, var8);
            var6++;
          }

          // Dedicated VillageLoadEnd (0x305A / 12378) sender matching schedule #702 (suppressed in TRACK4_OMIT).
          this.ctx.sendPacket(var1, new Packet(F_VILLAGE_LOAD_END, new byte[0]));
          log.info("[Game]   \u2605\u5df2\u4e0b\u53d1 0x305A VillageLoadEnd (0B) \u2014\u2014 \u901a\u77e5\u5ba2\u6237\u7aef\u5173\u95ed\u57ce\u9547\u52a0\u8f7d\u9875");

          ServerFrameCatalog villageCatalog = new ServerFrameCatalog(this.ctx);
          for (int var13 = 653; var13 <= 738; var13++) {
            int var14 = ServerFrameCatalog.opcodeAt(var13);
            if (var14 != 27988 && var14 != 24299 && var14 != 3872) {
              GameBatch.Frame refFrame = villageCatalog.frame(var1, var13);
              if (refFrame != null) {
                this.sendCapturedPacket(var1, new Packet(refFrame.opcode(), refFrame.body()));
              }
            }
          }
        }

        log.info("[Game]   \u5df2\u56de\u3010\u6751\u5e84 C \u6bb5\u3011{} \u5e27\uff08#653-738\uff1aCreateNpc\u00d749 + \u6751\u5e84\u7cfb\u7edf\uff09", var6);
      }
    } else {
      if (!var1.round1TailSent() && !var3) {
        var1.round1TailSent(true);
        this.questSync.recordEntry(var1);
        byte var10 = 0;
        this.sendStageFrames(var1, "entry_post");
        log.info(
          "[Game]   \u2605\u8f6e1 \u5c3e\u6bb5 #188-218 \u5df2\u4e0b\u53d1 {} \u5e27\uff08\u542b #217 0x9A08 ChangeSector\u2192Sector02\uff09",
          Integer.valueOf(var10)
        );
      } else {
        log.info("[Game]   \u8f6e1 \u5c3e\u6bb5\u5df2\u53d1\u8fc7\uff0c\u8df3\u8fc7");
      }

      var1.channel()
        .eventLoop()
        .schedule(
          () -> {
            if (var1.channel().isActive()) {
              byte[] var2x = buildAllLoadEndBody();
              this.ctx.sendPacket(var1, new Packet(5623, var2x));
              MonsterLootSync.restore(this.ctx, var1);
              log.info(
                "[Game]   \u2605\u5df2\u56de 0x15F7 AllLoadEnd ({}B) \u2014\u2014 \u5ba2\u6237\u7aef\u5e94\u5199 100 \u5e76\u5207\u9875\u8fdb\u56fe",
                var2x.length
              );
            }
          },
          50L,
          TimeUnit.MILLISECONDS
        );
      log.info("[Game]   0x9033 ActorsLoaded \u5df2\u6536 \u21d2 \u6392\u7a0b 0x15F7 AllLoadEnd\uff08+{}ms\uff09", 50L);
      if (var1.postEnterSent()) {
        log.info("[Game]   \u8fdb\u56fe\u540e\u73a9\u6cd5\u5e27\u5df2\u8865\u53d1\u8fc7\uff0c\u8df3\u8fc7");
      } else {
        var1.postEnterSent(true);
        String var11 = var1.currentStage();
        String var12 = var1.combatSector();
        var1.channel()
          .eventLoop()
          .schedule(
            () -> {
              if (var1.channel().isActive() && Objects.equals(var11, var1.currentStage()) && Objects.equals(var12, var1.combatSector())) {
                boolean var5x = false;
                boolean var6x = false;
                this.sendStageFrames(var1, "entry_delayed");
                log.info(
                  "[Game]   \u2605\u8fdb\u56fe\u540e\u73a9\u6cd5\u5e27 #234-279 \u5df2\u8865\u53d1 {} \u5e27\uff08ChangeSector \u5df2\u6539\u5199\u6247\u533a\uff09",
                  var2
                );
              }
            },
            2000L,
            TimeUnit.MILLISECONDS
          );
      }
    }

    this.questSync.restore(var1);
  }

  private void onRequestAdditionalNpcPop(Session var1, Packet var2) {
    if(!var1.villageEntry()&&var1.stageRoom().combat().tower()!=null)return; // queued tower waves are driven by authoritative clears
    byte[] var3 = var2.body();
    int var4 = var3 != null && var3.length >= 4 ? CombatHandler.readU32Static(var3, 0) : -1;
    int var5 = var3 != null && var3.length >= 8 ? CombatHandler.readU32Static(var3, 4) : -1;
    log.info("[Game] \u2605RequestAdditionalNpcPop(0x59CB) \u7ec4={} InfoIndex={} len={}", new Object[]{var4, var5, var2.bodyLength()});
    String var6 = var1.currentStage();
    if (var6 == null || var6.isBlank()) {
      CharacterDao.Character var7 = this.charOf(var1);
      var6 = var7 == null ? null : this.ctx.defaultStageOf(var7.classId());
    }

    if (var6 != null && !var6.isBlank()) {
      String var18 = var1.combatSector();
      if (var18 == null || var18.isBlank()) {
        var18 = this.ctx.stageInfos().startingSector(var6);
      }

      WaveSpawner.WaveGroup var8 = this.ctx.stageInfos().waveGroup(var6, var18, var4);
      if (var8 == null) {
        log.warn("[Game]   \u6ce2\u6b21\u7ec4{} \u5728 {} / {} \u7684 XML \u4e2d\u4e0d\u5b58\u5728\uff0c\u4ec5\u56de\u6267", new Object[]{var4, var6, var18});
      } else {
        List var9;
        if (!var8.hasWeights()) {
          var9 = var8.pools.get(0);
          log.info("[Game]   \u7ec4{} \u5355\u6c60\u5168\u5237 {} \u6761", var4, var9.size());
        } else {
          double var10 = ThreadLocalRandom.current().nextDouble();
          double var12 = 0.0;
          int var14 = var8.pools.size() - 1;

          for (int var15 = 0; var15 < var8.pools.size(); var15++) {
            double var16 = var8.pools.get(var15).get(0).rate;
            var12 += var16;
            if (var10 < var12) {
              var14 = var15;
              break;
            }
          }

          var9 = var8.pools.get(var14);
          log.info(
            "[Game]   \u7ec4{} \u52a0\u6743\u62bd\u7b7e r={} \u2192 \u6c60{} ({} \u6761)", new Object[]{var4, String.format("%.3f", var10), var14, var9.size()}
          );
        }

        int var20 = var1.stageRoom().combat().nextWaveSerial();
        int var11 = 0;

        for (WaveSpawner.WaveNpc var13 : (java.lang.Iterable<WaveSpawner.WaveNpc>)(java.lang.Iterable<?>)(var9)) {
          byte[] var24 = WaveSpawner.buildCreateNpc(var13, var20, var1.stageRoom().combat().playerSerial());
          this.ctx.sendPacket(var1, new Packet(27988, var24));
          var1.stageRoom().combat().onNativeBossReplacement(var20, var8.destroyedNpcId);
          var1.stageRoom().combat().noteWaveSerial(var20);
          log.info(
            "[Game]     \u26050x6D54 CreateNpc {} action={} serial={} pos=({},{}) dir=({},{},{}) Hp={} Scale=({},{},{})",
            new Object[]{var13.npcId, var13.action, var20, var13.x, var13.z, var13.dx, var13.dy, var13.dz, var13.hp, var13.sx, var13.sy, var13.sz}
          );
          var20 = var1.stageRoom().combat().nextWaveSerial();
          var11++;
        }

        log.info(
          "[Game]   \u7ec4{} \u5df2\u4e0b\u53d1 {} \u4e2a 0x6D54 CreateNpc\uff08\u975e 0xF704 \u2014\u2014 \u9644\u52a0\u6761\u76ee\u4e0d\u5728\u57fa\u7840\u6ce8\u518c\u8868\uff09",
          var4,
          var11
        );
      }

      boolean var19 = true;
      if (var8 != null && var8.repeatCount > 1) {
        int var21 = var1.waveAckCount(var4) + 1;
        var1.waveAckCount(var4, var21);
        if (var21 < var8.repeatCount) {
          var19 = false;
        }
      }

      PacketWriter var22 = new PacketWriter();
      var22.u32((long)var4 & 4294967295L);
      var22.u32(var19 ? 1L : 0L);
      this.ctx.sendPacket(var1, new Packet(63724, var22.toByteArray()));
      log.info(
        "[Game]   \u2605\u5df2\u56de 0xF8EC [{}][{}] \u2014\u2014 {}{}",
        new Object[]{
          var4,
          var19 ? 1 : 0,
          var19 ? "\u2605\u672b\u8f6e\uff08\u8be5\u7ec4\u5b8c\u6210\uff09" : "\u975e\u672b\u8f6e",
          var8 == null ? "" : "  (Count=" + var8.repeatCount + " \u5df2\u56de " + var1.waveAckCount(var4) + " \u6b21)"
        }
      );
    } else {
      throw new IllegalStateException("Missing current stage");
    }
  }

  private CharacterDao.Character charOf(Session var1) {
    try {
      return var1.characterId() > 0 ? this.ctx.characters().findById((long)var1.characterId()) : null;
    } catch (RuntimeException var3) {
      return null;
    }
  }

  private void onEnterPopStageWarpGate(Session var1, Packet var2) {
    CharacterDao.Character var3 = this.charOf(var1);
    String var4 = readGateName(var2.body());
    log.info(
      "[Game] \u2605EnterPopStageWarpGate(0x65D5) \u8e0f\u5165\u526f\u672c\u9009\u62e9\u4f20\u9001\u95e8 \u95e8\u540d='{}' \u89d2\u8272={} len={} body={}",
      new Object[]{var4, var3 == null ? "?" : var3.name(), var2.bodyLength(), Hex.toHex(var2.body(), 0, Math.min(var2.bodyLength(), 40))}
    );
    if (var3 != null) {
      if (!var4.isBlank()) {
        VillageReturnSync.enterGate(var1);
        log.info("[dungeon-return] stage-list gate={} pre-gate report={}", var4, var1.gateReturnPoint());
      }

      StageLicenseSync.publish(this.ctx, var1);
    }
  }

  private static String readGateName(byte[] var0) {
    if (var0 != null && var0.length >= 4) {
      for (int var1 = 0; var1 + 2 <= var0.length; var1++) {
        int var2 = var0[var1] & 255 | (var0[var1 + 1] & 255) << 8;
        int var3 = var1 + 2 + var2;
        if (var2 > 1 && var3 <= var0.length) {
          String var4 = new String(var0, var1 + 2, var2, StandardCharsets.US_ASCII);
          if (var4.startsWith("StageStartWarpGate") || var4.startsWith("Warp")) {
            return var4.replace("\u0000", "");
          }
        }

        int var6 = var1 + 2 + var2 * 2;
        if (var2 > 1 && var6 <= var0.length) {
          String var5 = new String(var0, var1 + 2, var2 * 2 - 2, StandardCharsets.UTF_16LE);
          if (var5.startsWith("StageStartWarpGate") || var5.startsWith("Warp")) {
            return var5;
          }
        }
      }

      return "";
    } else {
      return "";
    }
  }

  private void onStepInWarpGate(Session var1, Packet var2) {
    byte[] var3 = var2.body();
    String var4 = "";
    if (var3 != null) {
      byte var5 = 15;
      if (var3.length >= var5 + 2) {
        int var6 = var3[var5] & 255 | (var3[var5 + 1] & 255) << 8;
        if (var6 > 0 && var5 + 2 + var6 * 2 <= var3.length) {
          var4 = new String(var3, var5 + 2, var6 * 2, StandardCharsets.UTF_16LE).replace("\u0000", "");
        }
      }
    }

    if (WARP_UPLINK_LOG) {
      log.info(
        "[Game] \u2605StepInWarpGate(0x75AA) \u8e0f\u5165\u4f20\u9001\u95e8 \u95e8\u540d='{}' len={} body={}",
        new Object[]{var4, var2.bodyLength(), Hex.toHex(var3, 0, Math.min(var2.bodyLength(), 48))}
      );
      log.info(
        "[Game]   \uff08\u6b63\u5f0f\u7aef\u4e0d\u5355\u72ec\u5e94\u7b54 0x75AA\uff1b\u6362\u533a\u5e94\u7b54\u4e3a\u968f\u540e\u7684 0x9A08\u3002\u672c\u7aef\u5207\u56fe\u5f00\u5173={}\uff09",
        SECTOR_SWITCH_ENABLED
      );
    }
  }

  private void onChangeSector(Session var1, Packet var2) {
    if (SECTOR_SWITCH_ENABLED) {
      String var3 = var1.currentStage();
      String var4 = var1.combatSector();
      String var5 = firstWString(var2.body());
      if (var3 != null && var4 != null) {
        var room=var1.stageRoom().combat();var tower=room.tower();
        if(tower!=null){
          if(!room.towerMayAdvance()||!tower.advance(var5))return;
          room.resetSectorClear();room.setCurrentSector(var1,tower.source().sector());room.resetWaveSerials();var1.clearWaveAckCounts();
          var1.combatBossSector(tower.last());var1.monsterDeathOpenedDoor(false);var1.changeSectorLoadEndSent(false);
          float[] pos=tower.center();var1.scenePosition(pos);var1.gate().open("Tower floor transition");
          this.ctx.sendPacket(var1,tower.geometry(var1));
          this.ctx.sendPacket(var1,new StageBusinessFrames(this.ctx).clock());
          var1.pendingSectorName(tower.source().sector());var1.pendingSectorTail(new int[]{1,0,1,0,1,-1});
          var1.pendingLoadEndBody(CombatHandler.buildChangeSectorLoadEnd(var1.playerSerial(),pos[0],pos[1],pos[2],0,0,1));return;
        }
        StageInfoDao.Destination var6 = this.ctx.stageInfos().destination(var3, var4, var5);
        if (var6 != null && var3.equals(var6.stageId())) {
          StageSegmentSynthesizer.TransferPlan var7;
          try (Connection var8 = this.ctx.database().open()) {
            var7 = StageSegmentSynthesizer.sectorTransfer(var8, this.ctx.stageInfos(), var3, var6.sectorId());
          } catch (SQLException var13) {
            throw new IllegalStateException("Read sector business content failed", var13);
          }

          if (var7 != null) {
            float[] var14 = this.ctx.stageInfos().spawn(var6);
            boolean var9 = var1.clearedSectors().contains(var3 + "/" + var6.sectorId());
            if (var9) {
              var1.pendingReopenGate(var6.sectorId());
            }

            this.questSync.drainDeaths(var1);
            MonsterExperienceSync.drain(this.ctx, var1);
            var1.stageRoom().combat().resetSectorClear();
            var1.stageRoom().combat().setCurrentSector(var1, var6.sectorId());
            var1.combatBossSector(var7.boss());
            var1.baseNpcIds(this.ctx.stageInfos().baseNpcs(var3, var6.sectorId()));
            var1.stageRoom().combat().resetWaveSerials();
            var1.clearWaveAckCounts();
            this.sendSectorFrames(var1, "pre");
            var1.changeSectorLoadEndSent(false);
            var1.gate().open("ChangeSector(0xD753)");
            if (EXTRA_SWITCH_FRAMES) {
              this.sendIdentityFrameAt(var1, this.charOf(var1), var14[0], var14[1], var14[2]);
            }

            var1.scenePosition(new float[]{var14[0], var14[1], var14[2]});
            var1.sceneDirection(new float[]{var14[3], 0.0F, var14[4]});
            this.sendSetEquipment(var1, this.charOf(var1), "sector equipment");
            StageBusinessFrames var10 = new StageBusinessFrames(this.ctx);
            this.ctx.sendPacket(var1, var10.changeSector(var1, var6));
            this.ctx.sendPacket(var1, var10.clock());
            var1.pendingSectorName(var6.sectorId());
            var1.pendingSectorTail(var7.pendingTail(var9));
            var1.pendingLoadEndBody(CombatHandler.buildChangeSectorLoadEnd(var1.playerSerial(), var14[0], var14[1], var14[2], var14[3], 0.0F, var14[4]));
            log.info("[Game] business portal {}/{}/{} -> {}/{} cleared={}", new Object[]{var3, var4, var5, var3, var6.sectorId(), var9});
          }
        } else {
          log.warn("[Game] No same-stage portal link: {}/{}/{}", new Object[]{var3, var4, var5});
        }
      }
    }
  }

  private void sendStageFrames(Session var1, String var2) {
    if ("data".equals(var2)) {
      this.sendStageData(var1, null);
    } else {
      StageInfoDao.Segment var3 = this.ctx.stageInfos().frameSegment(var1.currentStage(), var2);
      if (var3 != null) {
        this.sendConfiguredFrames(var1, var3);
      }
    }
  }

  private void sendStageData(Session var1, StartStagePacket.Result var2) {
    StageBusinessFrames var3 = new StageBusinessFrames(this.ctx);
    var tower=var1.stageRoom().combat().tower();
    if(tower!=null){
      var ch=this.charOf(var1);var1.stageRoom().combat().bindCombat(this.ctx.database(),java.nio.file.Path.of(this.ctx.config().effectiveResourceRoot()),
          var1,tower.level(),ch.level(),this.ctx.stageLicenses().difficulty(var1.dungeonDifficulty()));
      this.ctx.sendPacket(var1,tower.start(var1,var2));this.ctx.sendPacket(var1,tower.geometry(var1));this.ctx.sendPacket(var1,var3.miscs(var1));this.ctx.sendPacket(var1,var3.clock());return;
    }
    StageInfoDao.Segment var4 = this.ctx.stageInfos().frameSegment(var1.currentStage(), "data");
    if (var4 != null) {
      for (int var8 = var4.lo(); var8 <= var4.hi(); var8++) {
        int var9 = ServerFrameCatalog.opcodeAt(var8);
        if (var9 == 36249) {
          this.ctx.sendPacket(var1, var2 == null ? var3.start(var1) : var3.start(var1, var2));
        } else if (var9 == 7263) {
          this.ctx.sendPacket(var1, var3.miscs(var1));
        } else if (var9 == 60229) {
          this.ctx.sendPacket(var1, var3.clock());
        } else if (var9 != 38903 && var9 != 56143 && var9 != 5389) {
          this.sendBusinessReference(var1, var8);
        }
      }
    } else {
      for (Packet var7 : var2 == null ? var3.entryData(var1) : var3.entryData(var1, var2)) {
        this.ctx.sendPacket(var1, var7);
      }
    }
  }

  private void sendSectorFrames(Session var1, String var2) {
    if ("clock".equals(var2)) {
      this.ctx.sendPacket(var1, new StageBusinessFrames(this.ctx).clock());
    } else {
      StageInfoDao.Segment var3 = this.ctx.stageInfos().sectorSegment(var1.currentStage(), var1.combatSector(), var2);
      if (var3 != null) {
        this.sendConfiguredFrames(var1, var3);
      }
    }
  }

  private void sendConfiguredFrames(Session var1, StageInfoDao.Segment var2) {
    for (int var3 = var2.lo(); var3 <= var2.hi(); var3++) {
      this.sendBusinessReference(var1, var3);
    }
  }

  private void sendBusinessReference(Session var1, int var2) {
    GameBatch.Frame var3 = new ServerFrameCatalog(this.ctx).frame(var1, var2);
    if (var3 != null) {
      this.sendCapturedPacket(var1, new Packet(var3.opcode(), var3.body()));
    }
  }

  private void sendActualOtherPlayers(Session var1) {
    RoleBusinessFrames var2 = new RoleBusinessFrames(this.ctx);
    ArrayList var3 = new ArrayList();

    for (Session var5 : aoi==null ? this.ctx.sessions().byStage(Stage.GAME)
        : aoi.candidates(var1,this.ctx.sessions())) {
      if (var5 != var1
        && var5.channel().isActive()
        && var5.identityFrameSent()
        && var5.characterId() > 0
        && (var5.stageRoom()==var1.stageRoom() || var5.villageEntry() && var1.villageEntry())
        && Objects.equals(var5.currentStage(), var1.currentStage())
        && Objects.equals(var5.combatSector(), var1.combatSector())) {
        RoleBusinessFrames.Scene var6 = var5.sceneIdentity();
        float[] var7 = var5.scenePosition();
        float[] var8 = var5.sceneDirection();
        if (var6 != null && var7 != null && var8 != null && var6.actorSerial() == var5.playerSerial()) {
          CharacterDao.Character var9 = this.ctx.characters().findById((long)var5.characterId());
          if (var9 != null) {
            RoleBusinessFrames.Scene var10 = new RoleBusinessFrames.Scene(
              var6.actorSerial(),
              var6.objectType(),
              var6.collisionGroup(),
              var6.team(),
              var7[0],
              var7[1],
              var7[2],
              var8[0],
              var8[1],
              var8[2],
              var6.sx(),
              var6.sy(),
              var6.sz(),
              var6.randomSeed(),
              var6.stageMaster(),
              var6.village()
            );
            this.ctx.sendPacket(var1, var2.otherPlayer(var2.snapshot(var5.account(), var9, var5.villageEntry()), var10));
            var3.add(
              Map.of(
                "Value",
                Map.of(
                  "Serial",
                  Integer.toUnsignedLong(var5.playerSerial()),
                  "Direction",
                  Map.<String, Float>of("X", var8[0], "Z", var8[2]),
                  "Position",
                  Map.<String, Float>of("X", var7[0], "Y", var7[1], "Z", var7[2])
                )
              )
            );
          }
        }
      }
    }

    if (!var3.isEmpty()) {
      this.ctx.sendPacket(var1, new Packet(3872, StageLifecycleNativeCodec.encode(3872, Map.of("Positions", var3))));
    }
  }

  private void sendConfiguredStageAuxiliary(Session var1, String var2) {
    StageInfoDao.Segment var3 = this.ctx.stageInfos().frameSegment(var1.currentStage(), var2);
    if (var3 != null) {
      for (int var4 = var3.lo(); var4 <= var3.hi(); var4++) {
        int var5 = ServerFrameCatalog.opcodeAt(var4);
        if (!Set.of(36249, 60229, 7263, 38903, 56143, 5389, 19427, 63236, 27988, 40805).contains(var5)) {
          this.sendBusinessReference(var1, var4);
        }
      }
    }
  }

  private void onDestroyActors(Session var1, Packet var2) {
    int[] var3 = var1.stageRoom().combat().isBossSector(var1) && var1.stageRoom().combat().settlementDone() ? var1.stageRoom().combat().aliveSerials() : new int[0];
    byte[] var4 = CombatHandler.buildDestroyActorsReply(var2.body(), var3);
    if (var3.length > 0) {
      var1.stageRoom().combat().markDestroyed(var3);
      log.info(
        "[Game]   \u2605\u9886\u4e3b\u533a\u5269\u4f59\u5c0f\u602a {} \u53ea\u5df2\u5e76\u5165 BOSS \u9500\u6bc1\u5e94\u7b54\uff1a{}",
        var3.length,
        Arrays.toString(var3)
      );
    }

    if (OFFICIAL_ONLY) {
      if (var4 != null) {
        log.info("[combat] \uff08Phase 1\uff1a\u8df3\u8fc7\u81ea\u52a0\u5e27 0xF7C0 DestroyActors \u5e94\u7b54 {}B\uff09", var4.length);
      }
    } else if (var4 != null) {
      this.ctx.sendPacket(var1, new Packet(63424, var4));
    }

    boolean var5 = false;
    byte[] var6 = var2.body();
    int var7 = var6 != null && var6.length >= 12 ? CombatHandler.readU32Static(var6, 4) : 0;
    int var8 = var6 != null ? Math.max(0, (var6.length - 8 - 8 - 3) / 4) : 0;

    for (int var9 = 0; var9 < Math.min(var7, var8); var9++) {
      if (var1.stageRoom().combat().onActorDestroyed(var1, CombatHandler.readU32Static(var6, 8 + var9 * 4))) {
        var5 = true;
      }
    }

    this.questSync.drainDeaths(var1);
    MonsterLootSync.drain(this.ctx, var1);
    MonsterExperienceSync.drain(this.ctx, var1);
    if (var1.monsterDeathOpenedDoor()) {
      var1.monsterDeathOpenedDoor(false);
      var5 = true;
    }

    if (var5) {
      if (var1.stageRoom().combat().isBossSector(var1)) {
        log.info("[combat] \u2605\u9886\u4e3b\u533a\u6e05\u573a \u21d2 \u4e0d\u53d1\u9001\u56de\u9000\u95e8\uff1b\u4e0b\u53d1\u7ed3\u7b97\uff080xBA2A\uff09");
      } else if (OFFICIAL_ONLY) {
        log.info("[combat] \uff08Phase 1\uff1a\u8df3\u8fc7\u81ea\u52a0\u5e27 0x3D5E SectorClear + 0x43D1 EnableWarpGate\uff09");
      } else {
        this.sendWarpGateOpen(var1, "0x8C56");
      }
    }

    this.sendStageClearSettlement(var1);
  }

  private void onProjectileHit(Session var1, Packet var2) {
    org.jfzr.combat.CombatFeedbackSync.start(this.ctx,var1);
    int var3 = var1.stageRoom().combat().onHitReport(var1, var2.body(), (var2x, var3x) -> this.ctx.sendPacket(var1, new Packet(var2x, var3x)));
    org.jfzr.combat.CombatFeedbackSync.flush(this.ctx,var1);
    this.questSync.drainDeaths(var1);
    MonsterLootSync.drain(this.ctx, var1);
    MonsterExperienceSync.drain(this.ctx, var1);
    var1.combatHits(var1.combatHits() + var3);
    log.info(
      "[combat] 0xA6B8 \u547d\u4e2d\u4e0a\u62a5 len={} \u2192 \u4e0b\u53d1 0xE776 {} \u6b21\uff08\u7d2f\u8ba1 {}\uff09",
      new Object[]{var2.bodyLength(), var3, var1.combatHits()}
    );
    if (var1.monsterDeathOpenedDoor()) {
      var1.monsterDeathOpenedDoor(false);
      this.sendWarpGateOpen(var1, "0xE776 HP\u5f52\u96f6");
    }

    if(var1.stageRoom().combat().towerWaveDue()){
      for(Packet mob:var1.stageRoom().combat().tower().spawn(var1,true))this.ctx.sendPacket(var1,mob);
    }
    this.sendStageClearSettlement(var1);
  }

  private void sendStageClearSettlement(Session var1) {
    var state = var1.stageRoom().combat();
    long claim = state.reserveSettlement();
    if (claim < 0) return;
    var tower = state.tower();
    if (tower != null) {
      try { tower.prepareSettlement(this.ctx, var1); }
      catch (RuntimeException ex) {
        state.retrySettlement(claim);
        log.warn("[tower] reward preparation deferred; current settlement remains pending", ex);
        return;
      }
    }
    this.questSync.stageEvent(var1, true);
    this.stageSettlement.open(var1);
  }

  private void sendWarpGateOpen(Session var1, String var2) {
    if (OFFICIAL_ONLY) {
      log.info("[Game] \uff08Phase 1\uff1a\u8df3\u8fc7\u81ea\u52a0\u5e27 0x3D5E/0x43D1\uff0c\u89e6\u53d1={}\uff09", var2);
    } else {
      this.ctx.sendPacket(var1, new Packet(15710, CombatHandler.buildSectorClear(0, "", false)));
      this.ctx.sendPacket(var1, new Packet(17361, CombatHandler.buildEnableWarpGate(CombatHandler.WARP_GATE_RESULT)));
      String var3 = var1.currentStage();
      if (var3 != null
        && !this.ctx.stageInfos().sectors(var3).isEmpty()
        && this.ctx.stageInfos().sectors(var3).stream().allMatch(var2x -> var1.clearedSectors().contains(var3 + "/" + var2x))) {
        this.questSync.stageEvent(var1, true);
      }

      log.info("[Game] \u2605\u2605\u2605\u5df2\u4e0b\u53d1 0x3D5E SectorClear + 0x43D1 EnableWarpGate\uff08\u5f00\u95e8\uff0c\u89e6\u53d1={}\uff09", var2);
    }
  }

  private void onCombatRecordOnly(Session var1, Packet var2) {
    log.info("[combat] 0x{} \u4e0a\u62a5 len={}\uff08\u4ec5\u8bb0\u5f55\uff09", Integer.toHexString(var2.opcode()).toUpperCase(), var2.bodyLength());
  }

  private void onPlayerStatusDelta(Session var1, Packet var2) {
    var1.stageRoom().combat().onPlayerStatusDelta(
      var1, "0x" + Integer.toHexString(var2.opcode()).toUpperCase(), (var2x, var3) -> this.ctx.sendPacket(var1, new Packet(var2x, var3))
    );
  }

  private void onSyncProgress(Session var1, Packet var2) {
    byte[] var3 = var2.body();
    int var4 = var3 != null && var3.length >= 4 ? readU32(var3, 0) : 0;
    int var5 = var4 >= 92 ? 100 : var4;
    String var6 = this.currentName(var1);
    if (var6 == null || var6.isEmpty()) {
      var6 = var1.account();
    }

    byte[] var7 = RoleListBuilder.buildSyncProgress(var6, var5);
    this.ctx.sendPacket(var1, new Packet(4456, var7));
    log.info("[Game] \u2605SyncProgress(0x0B0C) \u4e0a\u62a5={} \u2192 \u56de 0x1168 value={} PlayerId='{}'", new Object[]{var4, var5, var6});
  }

  private float[] stageStartPosition(CharacterDao.Character var1, Session var2) {
    if(var2!=null&&!var2.villageEntry()&&var2.stageRoom().combat().tower()!=null)return var2.stageRoom().combat().tower().center();
    try {
      if (var1 != null && var2 != null) {
        float[] var3 = VillageReturnSync.destination(var2, var1.id());
        if (var3 != null) {
          return var3;
        }
      }

      String var5 = var2 != null && var2.currentStage() != null && !var2.currentStage().isBlank() ? var2.currentStage() : this.resolveEntryRoute(var1).stage();
      return var5 != null && !var5.isEmpty() ? this.ctx.stageInfos().startingPosition(var5) : null;
    } catch (Exception var4) {
      log.warn("[Game]   \u8bfb\u53d6\u9636\u6bb5\u8d77\u59cb\u5750\u6807\u5931\u8d25: {}", var4.getMessage());
      return null;
    }
  }

  private byte[] buildIdentityBody(Session var1, CharacterDao.Character var2, float[] var3) {
    if (var2 == null) {
      return null;
    } else {
      RoleBusinessFrames var4 = new RoleBusinessFrames(this.ctx);
      RoleBusinessFrames.Scene var5 = var4.scene(var1, var3);
      var1.sceneIdentity(var5);
      var1.scenePosition(new float[]{var5.x(), var5.y(), var5.z()});
      var1.sceneDirection(new float[]{var5.dx(), var5.dy(), var5.dz()});
      return var4.scenePlayer(var4.snapshot(var1.account(), var2, var1.villageEntry()), var5).body();
    }
  }

  private void sendIdentityFrameAt(Session var1, CharacterDao.Character var2, float var3, float var4, float var5) {
    byte[] var6 = this.buildIdentityBody(var1, var2, new float[]{var3, var4, var5});
    if (var6 != null) {
      int var7 = var6.length >= 8 ? readU32(var6, 4) : 494673;
      var1.playerSerial(var7);
      this.ctx.sendPacket(var1, new Packet(7641, var6));
      log.info(
        "[Game]   \u2605\u5207\u56fe\u91cd\u5efa\u8eab\u4efd\u5e27 0x1DD9 ({}B) PlayerSerial={} pos=({},{},{})",
        new Object[]{var6.length, var7, var3, var4, var5}
      );
    }
  }

  private void sendIdentityFrame(Session var1, CharacterDao.Character var2) {
    if (var1.identityFrameSent()) {
      log.info("[Game]   \u8eab\u4efd\u5e27(0x1DD9)\u5df2\u53d1\u8fc7\uff0c\u8df3\u8fc7");
    } else {
      var1.identityFrameSent(true);
      float[] var3 = this.stageStartPosition(var2, var1);
      byte[] var4 = this.buildIdentityBody(var1, var2, var3);
      if (var4 != null) {
        int var5 = var4.length >= 8 ? readU32(var4, 4) : 494673;
        var1.playerSerial(var5);
        if (FeatureConfig.GOLD_EARLY && var1.characterId() > 0) {
          long var6 = this.features.db().gold((long)var1.characterId());
          GoldSender.send(this.ctx, var1, var6);
          log.info("[gold] \u2605\u63d0\u524d\u4e0b\u53d1\uff08\u8eab\u4efd\u5e27\u4e4b\u524d\uff09gold={}", var6);
        }

        this.ctx.sendPacket(var1, new Packet(7641, var4));
        if (var1.villageEntry()) {
          var1.pendingVillageReturn(null);
        }

        if (var3 != null) {
          log.info("[Game]   \u8eab\u4efd\u5e27\u5750\u6807\u6539\u5199 \u2192 X={} Y={} Z={}", new Object[]{var3[0], var3[1], var3[2]});
        }

        log.info("[Game]   \u2605\u8eab\u4efd\u5e27 0x1DD9 CreatePlayer \u5df2\u524d\u7f6e\u4e0b\u53d1 ({}B) PlayerSerial={}", new Object[]{var4.length, var5});


        if (FeatureConfig.PIC_SCAN) {
          for (int var14 = 5; var14 <= 9; var14++) {
            try {
              Thread.sleep(300L);
            } catch (InterruptedException var12) {
            }

            GoldSender.sendField(this.ctx, var1, var14, (long)var14 * 1000L + 5L);
            log.info("[pic] \u2605\u626b\u63cf\u7c7b\u578b {}", var14);
          }
        }

        if (FeatureConfig.PIC_TYPE >= 0) {
          GoldSender.sendField(this.ctx, var1, FeatureConfig.PIC_TYPE, FeatureConfig.PIC_VALUE);
        }

        if (FeatureConfig.PIC_TRUNC > 0) {
          CharacterDao.Character var15 = this.ctx.characters().findById((long)var1.characterId());
          Packet var7 = var15 == null
            ? null
            : NativeScalarCodec.encode(
              9317, Map.of("PlayerId", var15.name(), "Type", 3, "Value", Long.toString(var15.gold()), "OldValue", Long.toString(var15.gold()), "CauseEnum", 0)
            );
          if (var7 != null) {
            byte[] var8 = Arrays.copyOf(var7.body(), Math.min(FeatureConfig.PIC_TRUNC, var7.body().length));
            this.ctx.sendPacket(var1, new Packet(var7.opcode(), var8));
            log.info("[pic] \u2605\u622a\u65ad\u63a2\u9488 0x2465 {}B", var8.length);
          }
        }

        if (FeatureConfig.GOLD_PROBE >= 0) {
          GoldSender.send(this.ctx, var1, (long)FeatureConfig.GOLD_PROBE);
        } else if (FeatureConfig.GOLD_PROBE == -2) {
          GoldSender.sendVerbatim(this.ctx, var1);
        } else if (FeatureConfig.REVIVE_SCAN) {
          for (int var16 = 0; var16 < 10; var16++) {
            GoldSender.sendField(this.ctx, var1, var16, (long)(1000 + var16));
          }
        } else if (FeatureConfig.REVIVE_DB && var1.characterId() > 0) {
          long var18 = DailyGrants.onLogin(this.ctx, var1, this.features.service(), this.features.db(), var1.accountId(), (long)var1.characterId());
          long var19 = this.features.db().reviveStone((long)var1.characterId());
          GoldSender.sendField(this.ctx, var1, 7, var19);
          GoldSender.sendField(this.ctx, var1, 6, var18);
          log.info("[revive] \u2605\u5df2\u4e0b\u53d1 \u666e\u901a={} \u6bcf\u65e5={}", var19, var18);
          long var10 = this.features.db().gold((long)var1.characterId());
          if (FeatureConfig.GOLD_SEND) {
            GoldSender.send(this.ctx, var1, var10);
          }
        } else if (FeatureConfig.GOLD_DB && var1.characterId() > 0) {
          long var17 = this.features.db().gold((long)var1.characterId());
          if (FeatureConfig.GOLD_SEND) {
            GoldSender.send(this.ctx, var1, var17);
          }
        }

        if (FeatureConfig.INV_F5D7_INGAME) {
          log.info("[inventory] Legacy captured reward probe disabled; settlement emits only committed run rewards");
        }
      }
    }
  }

  private static int readU16(byte[] var0, int var1) {
    return var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8;
  }

  private void markTutorialDone(Session var1) {
    CharacterDao.Character var2 = this.charOf(var1);
    if (var2 != null) {
      try {
        CharacterProgressDao.Progress var3 = this.ctx.progress().find(var2.id());
        log.info(
          "[Game]   \u2605\u6559\u7a0b\u94fe\u7ed3\u675f\uff08\u89d2\u8272 {}\uff09\uff1a\u7ed3\u675f\u65f6\u673a\u5df2\u6539\u4e3a\u300c\u7b2c\u4e00\u6b21\u8fdb\u5165\u6751\u5e84\u300d\uff0c\u6b64\u5904\u4e0d\u518d\u6807\u8bb0",
          var2.name()
        );
      } catch (RuntimeException var4) {
        log.warn("[Game]   \u6559\u7a0b\u5b8c\u6210\u6807\u8bb0\u5931\u8d25: {}", var4.getMessage());
      }
    }
  }

  private int sendSynthesizedSpawns(Session var1) {
    int var2 = 0;

    var route=var1.stageRoom().combat().tower();
    for (Packet var4 : route!=null?route.spawn(var1,false):new StageBusinessFrames(this.ctx).baseNpcs(var1)) {
      this.ctx.sendPacket(var1, var4);
      var2++;
    }

    return var2;
  }

  private int[] stageSegment(Session var1, String var2) {
    String var3 = var1 != null && var1.currentStage() != null && !var1.currentStage().isBlank()
      ? var1.currentStage()
      : this.ctx.stageInfos().setting("capture_stage");

    try {
      StageInfoDao.Segment var4 = this.ctx.stageInfos().frameSegment(var3, var2);
      if (var4 != null) {
        log.info("[Game]   \u2605\u5e27\u6bb5\u53d6\u81ea\u5e93: {} / {} = #{}-#{}", new Object[]{var3, var2, var4.lo(), var4.hi()});
        return seqRange(var4.lo(), var4.hi());
      }
    } catch (RuntimeException var5) {
      log.warn("[Game]   \u5e27\u6bb5\u5e93\u67e5\u8be2\u5931\u8d25: {}", var5.getMessage());
    }

    int[] var6 = this.synthesizedSegment(var1, var3, var2);
    if (var6 != null) {
      log.info(
        "[Game]   \u2605\u5e27\u6bb5\u5408\u6210: {} / {} = {} \u5e27\uff08\u516c\u5171\u5e27 + \u672c\u5173\u5361 PopInfo \u5185\u5bb9\uff09",
        new Object[]{var3, var2, var6.length}
      );
      return var6;
    } else {
      throw new IllegalStateException("No verified database frame binding: " + var3 + "/" + var2);
    }
  }

  private int[] synthesizedSegment(Session var1, String var2, String var3) {
    if (var2 != null && !var2.isBlank()) {
      if (!StageSegmentSynthesizer.requiresCapturedScene(var2)) {
        if ("data".equals(var3)) {
          return StageSegmentSynthesizer.dataFrames();
        }

        if ("actor".equals(var3)) {
          return StageSegmentSynthesizer.actorFrames();
        }
      }

      return null;
    } else {
      return null;
    }
  }

  private StageInfoDao.Segment stageSeg(Session var1, String var2) {
    String var3 = var1 != null && var1.currentStage() != null && !var1.currentStage().isBlank()
      ? var1.currentStage()
      : this.ctx.stageInfos().setting("capture_stage");
    return this.ctx.stageInfos().frameSegment(var3, var2);
  }

  private int[] stageSegmentOrNull(Session var1, String var2) {
    StageInfoDao.Segment var3 = this.stageSeg(var1, var2);
    return var3 == null ? null : seqRange(var3.lo(), var3.hi());
  }

  private static int[] seqRange(int var0, int var1) {
    int[] var2 = new int[Math.max(0, var1 - var0 + 1)];

    for (int var3 = 0; var3 < var2.length; var3++) {
      var2[var3] = var0 + var3;
    }

    return var2;
  }

  private static int readU32(byte[] var0, int var1) {
    return var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8 | (var0[var1 + 2] & 0xFF) << 16 | (var0[var1 + 3] & 0xFF) << 24;
  }

  private String currentName(Session var1) {
    CharacterDao.Character var2 = var1.characterId() > 0 ? this.ctx.characters().findById((long)var1.characterId()) : null;
    return var2 != null ? var2.name() : null;
  }

  private GameHandler.EntryRoute resolveEntryRoute(CharacterDao.Character var1) {
    String var2 = this.ctx.stageInfos().setting("default_village");
    CharacterProgressDao.Progress var3 = null;
    if (var1 != null) {
      var3 = this.ctx.progress().find(var1.id());
      if (var3 != null && var3.currentVillage() != null && !var3.currentVillage().isBlank()) {
        var2 = var3.currentVillage();
      }
    }

    String var4 = System.getProperty("jfzr.entryRoute", "tutorial");
    if ("village".equalsIgnoreCase(var4)) {
      log.info("[Game]   \u8fdb\u573a\u8def\u7ebf=village\uff08\u5f3a\u5236\uff09\u2192 {}", var2);
      return new GameHandler.EntryRoute(var2, this.ctx.stageInfos().startingSector(var2), true);
    } else {
      String var5 = var3 != null && var3.tutorialStage() != null && !var3.tutorialStage().isBlank()
        ? var3.tutorialStage()
        : (var1 != null ? this.ctx.defaultStageOf(var1.classId()) : null);
      if (!"stage".equalsIgnoreCase(var4) && var3 != null && var3.tutorialDone() || var5 != null && !var5.isBlank()) {
        if ("stage".equalsIgnoreCase(var4)) {
          log.info("[Game]   \u8fdb\u573a\u8def\u7ebf=stage\uff08\u5f3a\u5236\uff09\u2192 {}", var5);
          return new GameHandler.EntryRoute(var5, this.ctx.stageInfos().startingSector(var5), false);
        } else {
          boolean var6 = var3 != null && var3.tutorialDone();
          if (!var6) {
            log.info(
              "[Game]   \u8fdb\u573a\u8def\u7ebf=tutorial\uff08\u6559\u7a0b\u672a\u5b8c\u6210\uff09\u2192 \u5173\u5361 {}\uff08\u89d2\u8272 '{}' classId={} tutorial_stage={}\uff09",
              new Object[]{var5, var1 == null ? "?" : var1.name(), var1 == null ? -1 : var1.classId(), var3 == null ? "NULL" : var3.tutorialStage()}
            );
            return new GameHandler.EntryRoute(var5, this.ctx.stageInfos().startingSector(var5), false);
          } else {
            log.info(
              "[Game]   \u8fdb\u573a\u8def\u7ebf=tutorial\uff08\u6559\u7a0b\u5df2\u5b8c\u6210\uff09\u2192 \u57ce\u9547 {}\uff08\u89d2\u8272 '{}'\uff09",
              var2,
              var1 == null ? "?" : var1.name()
            );
            return new GameHandler.EntryRoute(var2, this.ctx.stageInfos().startingSector(var2), true);
          }
        }
      } else {
        throw new IllegalStateException("ClassInfo has no valid default stage");
      }
    }
  }

  private void registerAvailableQuests(Session var1, boolean var2) {
    this.questSync.registerStageAvailable(var1, var2);
  }

  private void acceptFirstMainQuestIfNeeded(Session session) {
    if (org.jfzr.game.StarterQuestSync.eligibleTransition(this.ctx,session)) this.questSync.restore(session);
  }

  private void onStageEnter(Session var1, Packet var2) {
    log.info(
      "[Game] \u2605StageEnter(\u8fdb\u5173) \u6536\u5230 body={} \u2192 \u56de 0xA425 JoinVillage", Hex.toHex(var2.body(), 0, Math.min(var2.bodyLength(), 40))
    );
    CharacterDao.Character var3 = var1.characterId() > 0 ? this.ctx.characters().findById((long)var1.characterId()) : null;
    if (var3 == null) {
      log.warn("[Game]   \u8fdb\u5173\u5931\u8d25\uff1asession \u65e0\u6709\u6548\u89d2\u8272\uff08characterId={}\uff09", var1.characterId());
    }

    GameHandler.EntryRoute var4 = this.resolveEntryRoute(var3);
    String var5 = var4.stage();
    String var6 = var4.sector();
    if (var4.village() && var3 != null) {
      try {
        boolean var7 = this.ctx.tutorials().state(var3.id()).tutorialDone();
        this.ctx.progress().recordVillageEnter(var3.id(), var5);
        if (!var7) {
          TutorialProgressSync.publishCompletion(this.ctx, var1, var3.name());
        }
      } catch (RuntimeException var8) {
        log.warn("[Game]   \u8bb0\u5f55\u8fdb\u6751\u5931\u8d25: {}", var8.getMessage());
      }
    }

    var1.villageEntry(var4.village());
    var1.currentStage(var5);
    log.info(
      "[Game]   \u8fdb\u573a\u8def\u7ebf = {}\uff08stage={} sector={}\uff09",
      new Object[]{var4.village() ? "\u8001\u89d2\u8272\u8fdb\u6751" : "\u6559\u7a0b\u5173", var5, var6}
    );
    var1.entrySector(var6);
    var1.enter151Pending(true);
    log.info(
      "[Game]   #151 0xA425 \u7acb\u5373\u653e\u884c\uff08\u5b98\u65b9\u65f6\u5e8f\uff1aJoinVillage\u2192124ms\u2192StartStage\uff09stage={} sector={}",
      var5,
      var6
    );
    this.sendEnter151IfPending(var1);
  }

  private void onSelectPlayer(Session var1, Packet var2) {
    String var3 = firstWString(var2.body());
    log.info(
      "[Game] \u2605SelectPlayer \u6536\u5230 len={} \u89d2\u8272\u540d='{}' body={}",
      new Object[]{var2.bodyLength(), var3, Hex.toHex(var2.body(), 0, Math.min(var2.bodyLength(), 80))}
    );
    if (var3.isEmpty() || var1.account().isEmpty()) return;
    {
      CharacterDao.Character var4 = this.ctx.characters().findByLoginAndName(var1.account(), var3);
      if (var4 != null) {
        var1.characterId((int)var4.id());
        this.ctx.classSkills().ensureInitialSkills(var4.id(), this.ctx.classCodeOf(var4.classId()));
        var1.equipmentSnapshot(this.ctx.equipment().snapshot(var4.id()));
        var1.equipmentPublishedRevision(null);
        var1.actorStatusPublishedRevision(null);
        var1.actorStatusValues(Map.of());
        this.startEquipmentWatch(var1);
        log.info(
          "[Game] \u2713 \u8eab\u4efd\u95ed\u73af\uff1a\u5e93\u4e2d\u89d2\u8272 id={} name='{}' classId={} level={}",
          new Object[]{var4.id(), var4.name(), var4.classId(), var4.level()}
        );
      } else {
        log.warn(
          "[Game] \u26a0 \u8eab\u4efd\u672a\u95ed\u73af\uff1a\u5e93\u4e2d\u6ca1\u6709\u89d2\u8272 name='{}'\uff08\u8d26\u53f7={}\uff09 \u2014\u2014 \u5ba2\u6237\u7aef\u53ef\u80fd\u56e0\u8eab\u4efd\u4e0d\u4e00\u81f4\u800c\u91cd\u7f6e\u8fde\u63a5\u3002\u53ef\u7528 --seed-characters \u8865\u89d2\u8272\u3002",
          var3,
          var1.account()
        );
        return;
      }
    }

    if (var1.characterId() > 0) {
      ServerFrameCatalog var9 = new ServerFrameCatalog(this.ctx).readOnlyBurst(var1);

      for (int var5 = 59; var5 <= 147; var5++) {
        if (var5 != 146) {
          if (var5 == 62) {
            CharacterDao.Character var6 = this.ctx.characters().findById((long)var1.characterId());

            try(var connection=this.ctx.database().open()) {
              for (int var7=0;var7<13;var7++) {
                int capacity=InventoryCapacityDao.capacity(connection,var6.id(),var7);
                this.ctx.sendPacket(var1,new Packet(63012,InventoryBuilder.build(var1.account(),var6.name(),var7,List.of(),capacity)));
              }
            } catch(Exception e) {throw new IllegalStateException("Unable to snapshot inventory capacities",e);}
          }

          GameBatch.Frame var10 = var9.frame(var1, var5);
          if (var10 != null) {
            this.sendCapturedPacket(var1, new Packet(var10.opcode(), var10.body()));
          }
        }
      }

      var1.pendingInventoryRestore(var1.characterId());
      if (var1.equipmentSnapshot() != null) {
        var1.equipmentPublishedRevision(var1.equipmentSnapshot().revision());
      }
    }
  }

  private void restoreInventoryAfterEntry(Session var1) {
    int var2 = var1.pendingInventoryRestore();
    if (var2 > 0) {
      var1.pendingInventoryRestore(0);
      if (var2 == var1.characterId()) {
        InventoryTemplateSender.sendAll(this.ctx, this.features.db(), var1, (long)var2);
        if (FeatureConfig.INV_TABLE_LOGIN) {
          this.features.pushInventory(var1);
        }

        BackpackSender.sendAll(this.ctx, this.features.db(), var1, (long)var2);
      }
    }
  }

  private static String firstWString(byte[] var0) {
    if (var0 != null && var0.length >= 4) {
      try {
        int var1 = var0[0] & 255 | (var0[1] & 255) << 8;
        return var1 > 0 && 2 + var1 * 2 <= var0.length ? new String(var0, 2, var1 * 2, StandardCharsets.UTF_16LE).replace("\u0000", "") : "";
      } catch (RuntimeException var2) {
        return "";
      }
    } else {
      return "";
    }
  }

  @Override
  public void onDisconnect(Session var1) {
    if(aoi!=null && var1!=null)aoi.forget(var1);
    if (var1 != null) var1.leaveStageRoom();
    log.info("[Game] \u65ad\u5f00 {}", var1);
    if (var1 != null && var1.characterId() > 0) {
      try {
        this.ctx.progress().touchVillageOnExit((long)var1.characterId(), var1.currentStage(), var1.villageEntry());
        log.info(
          "[Game]   \u9000\u51fa\u5df2\u56fa\u5316\u57ce\u9547\uff1achar={} \u5f53\u524d={} inVillage={}",
          new Object[]{var1.characterId(), var1.currentStage(), var1.villageEntry()}
        );
      } catch (RuntimeException var3) {
        log.warn("[Game]   \u9000\u51fa\u5199\u57ce\u9547\u5931\u8d25: {}", var3.getMessage());
      }
    }
  }

  private void dumpUplink(int var1, byte[] var2) {
    if (!Boolean.getBoolean("jfzr.diagnostics.frames") || org.jfzr.protocol.FramePrivacy.sensitive(var1)) return;
    try {
      Path var3 = Paths.get("docs", "uplink_dump");
      Files.createDirectories(var3);
      Path var4 = var3.resolve("uplink.jsonl");
      StringBuilder var5 = new StringBuilder(64 + var2.length * 2);
      var5.append("{\"op\":\"0x").append(Integer.toHexString(var1).toUpperCase()).append("\",\"len\":").append(var2.length).append(",\"hex\":\"");

      for (byte var9 : var2) {
        var5.append(String.format("%02x", var9 & 255));
      }

      var5.append("\"}\n");
      Files.write(var4, var5.toString().getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (Throwable var10) {
    }
  }

  private void sendTransferSkillLevels(Session var1, CharacterDao.Character var2, String var3) {
    if (var2 != null && var3 != null) {
      List var4 = this.ctx.classSkills().transferSkillIds(var2.id(), var3);
      if (var4.isEmpty()) {
        log.info("[Game]   0x1AA5 \u65e0\u8f6c\u804c\u6280\u80fd\u9700\u8981\u901a\u77e5\uff08class={}\uff09", var3);
      } else {
        int var5 = 0;

        for (String var7 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var4)) {
          byte[] var8 = ActorInventoryNativeCodec.skillLevel(var7, 1, var1.playerSerial(), 0, false);
          this.sendCapturedPacket(var1, new Packet(6821, var8));
          var5++;
        }

        log.info(
          "[Game]   \u26050x1AA5 \u8f6c\u804c\u6280\u80fd\u7b49\u7ea7\u901a\u77e5 {} \u6761\uff08class={}\uff09\uff1a{}",
          new Object[]{var5, var3, String.join("/", var4)}
        );
      }
    }
  }

  private static record EntryRoute(String stage, String sector, boolean village) {
  }
}
