/* 【模块职责】将所属角色和场景快照编码为业务协议，区分角色当前资源与面板上限。
 * 【上游入口与下游输出】角色选择、换区和回城调用；本人 0x1DD9 仅使用已绑定连接的 MP。
 * 【线程模型与不变量】实际余额由连接事件循环维护；编码只读，不回填战斗值或存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】复核 0、首次入场、换角色、换账号与重登；不得混用角色和场景序号。
 */

package org.jfzr.protocol;

import java.time.Instant;
import java.time.LocalDateTime;
import java.sql.SQLException;
import org.jfzr.feature.DailyMissionService;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class RoleBusinessFrames {
  private final GameContext ctx;
  private final RoleAppearanceValues appearance;
  private final RolePanelValues panels;
  private final RoleSaveProjection saves;
  private final RoleSceneProjection scenes;
  private final RoleCreatedProjection createdView;

  public RoleBusinessFrames(GameContext gameContext) {
    this.ctx = Objects.requireNonNull(gameContext);
    this.appearance = new RoleAppearanceValues(this.ctx);
    this.panels = new RolePanelValues(this.ctx);
    this.saves = new RoleSaveProjection(this.ctx, this.appearance, this.panels);
    this.scenes = new RoleSceneProjection(this.ctx, this.panels);
    this.createdView = new RoleCreatedProjection(this.ctx, this.panels);
  }

  public static boolean supports(int supportsIndex) {
    return Set.of(15240, 15724, 56648, 2862, 3064).contains(supportsIndex)
        || RolePartialNativeCodec.OPCODES.contains(supportsIndex);
  }

  public RoleBusinessFrames.Scene scene(Session clientSession, float[] floatArray) {
    return scenes.scene(clientSession, floatArray);
  }

  public RoleBusinessFrames.Snapshot snapshot(
      String snapshotKey, CharacterDao.Character inputCharacter, boolean enabled) {
    return saves.snapshot(snapshotKey, inputCharacter, enabled);
  }

  public RoleBusinessFrames.Snapshot listSnapshot(
      String listSnapshotKey, CharacterDao.Character inputCharacter, boolean enabled) {
    return saves.listSnapshot(listSnapshotKey, inputCharacter, enabled);
  }

  public List<Packet> listFive(RoleBusinessFrames.Snapshot inputSnapshot) {
    return List.of(
        new Packet(15240, this.staticBytes(inputSnapshot)),
        new Packet(
            15724,
            RoleDynamicNativeCodec.encode(
                RoleAppearanceValues.identity(inputSnapshot, "DynamicInfo", inputSnapshot.dynamicInfo))),
        new Packet(
            56648,
            EquipmentBuilder.build(
                inputSnapshot.account, inputSnapshot.character.name(), inputSnapshot.equipment)),
        new Packet(
            48117,
            RolePartialNativeCodec.encode(
                48117,
                RoleAppearanceValues.identity(
                    inputSnapshot,
                    "EquipItems",
                    inputSnapshot.equipmentGroups,
                    "EquipmentSets",
                    List.of()))),
        new Packet(
            16326,
            RolePartialNativeCodec.encode(16326,
                RoleAppearanceValues.withIdentity(inputSnapshot, inputSnapshot.etc))));
  }

  public Packet byOpcode(RoleBusinessFrames.Snapshot inputSnapshot, int byOpcodeIndex) {
    return switch (byOpcodeIndex) {
      case 15240 -> new Packet(byOpcodeIndex, this.staticBytes(inputSnapshot));
      case 15724 -> new Packet(
          byOpcodeIndex,
          RoleDynamicNativeCodec.encode(
              RoleAppearanceValues.identity(inputSnapshot, "DynamicInfo", inputSnapshot.dynamicInfo)));
      case 16326 -> new Packet(
          byOpcodeIndex,
          RolePartialNativeCodec.encode(
              byOpcodeIndex, RoleAppearanceValues.withIdentity(inputSnapshot, inputSnapshot.etc)));
      case 48117 -> new Packet(
          byOpcodeIndex,
          RolePartialNativeCodec.encode(
              byOpcodeIndex,
              RoleAppearanceValues.identity(inputSnapshot, "EquipItems", inputSnapshot.equipmentGroups,
                  "EquipmentSets", List.of())));
      case 56648 -> new Packet(
          byOpcodeIndex,
          EquipmentBuilder.build(inputSnapshot.account, inputSnapshot.character.name(), inputSnapshot.equipment));
      case 2862 -> new Packet(
          byOpcodeIndex,
          QuestBusinessPackets.login(inputSnapshot.account, inputSnapshot.character.name(),
              this.ctx.quests().snapshot(inputSnapshot.character.id())));
      case 3064 -> new Packet(
          byOpcodeIndex,
          StageLicenseCodec.partial(inputSnapshot.account, inputSnapshot.character.name(),
              this.ctx.stageLicenses().refresh(inputSnapshot.character.id())));
      default -> new Packet(
          byOpcodeIndex,
          RolePartialNativeCodec.encode(byOpcodeIndex, RoleAppearanceValues.withIdentity(inputSnapshot,
              partialOpcodeFields(inputSnapshot, byOpcodeIndex))));
    };
  }

  private Map<String, Object> partialOpcodeFields(
      RoleBusinessFrames.Snapshot inputSnapshot, int byOpcodeIndex) {
    return switch (byOpcodeIndex) {
      case 8002 -> RoleAppearanceValues.m("SelectedTitles", this.panels.selectedTitleValues(inputSnapshot));
      case 8568 ->
          RoleAppearanceValues.m(
              "CustomHudOffsets",
              RoleCreatedProjection.customHudOffsets(
                  this.ctx.database(), inputSnapshot.character().id()),
              "Tolerances",
              List.of(),
              "ToleranceMaterials",
              List.of());
      case 16947 -> RoleAppearanceValues.m("DailyTodoAchievement", dailyAchievement(inputSnapshot));
      case 31904 -> RoleAppearanceValues.m("Contracts", List.of(), "ItemEffectPeriods", List.of());
      case 39371 -> RoleAppearanceValues.m("TitleActiveCondition", List.of(),
          "CurrentPage", 0L, "TotalPage", 0L);
      case 53848 -> RoleAppearanceValues.m("Buffs",
          RoleAppearanceValues.m("List", List.of(), "NextSerial", 0L));
      case 53959 -> RoleAppearanceValues.m("Skills", inputSnapshot.skills);
      case 58553 ->
          RoleAppearanceValues.m(
              "QuickSlots",
              this.panels.quickSlots(inputSnapshot),
              "AvatarQuickSlots",
              RoleCreatedProjection.avatarQuickSlots(
                  this.ctx.database(), inputSnapshot.character().id()),
              "DamageFontInfo",
              List.of());
      case 62307 ->
          RoleAppearanceValues.m(
              "Friends",
              List.of(),
              "MyRankInfo",
              RoleAppearanceValues.m(
                  "RankValue1",
                  0L,
                  "RankValue2",
                  0L,
                  "LastUpdateDate",
                  RoleProtocolDefaults.micros(LocalDateTime.now())),
              "SentRequests",
              List.of(),
              "ReceivedRequests",
              List.of(),
              "BlockingFriends",
              List.of());
      default -> RolePartialNativeCodec.emptyValues(byOpcodeIndex);
    };
  }

  private Map<String, Object> dailyAchievement(Snapshot snapshot) {
    Map<String, Integer> points = Map.of("DayPoint", 0, "WeekPoint", 0);
    if (ctx.database().solo().enabled()) {
      try {
        points = DailyMissionService.pointsAt(ctx.database(), snapshot.character.id(), Instant.now());
      } catch (SQLException failure) {
        throw new IllegalStateException("Could not read role daily achievement", failure);
      }
    }
    return RoleAppearanceValues.m(
        "DayPoint", points.get("DayPoint").longValue(),
        "WeekPoint", points.get("WeekPoint").longValue(),
        "WeekReward", 0L,
        "UserResetCount", 0L,
        "IsWeeklyRewardReceived", 0L);
  }

  private byte[] staticBytes(RoleBusinessFrames.Snapshot inputSnapshot) {
    Map<String, Object> lookup = inputSnapshot.staticInfo;
    return RoleStaticCodec.encode(
        new RoleStaticCodec.Partial(
            inputSnapshot.account,
            new RoleStaticCodec.StaticInfo(
                inputSnapshot.character.name(),
                inputSnapshot.playerSerial,
                (String) lookup.get("PlayerGender"),
                inputSnapshot.classCode,
                (Long) lookup.get("CreatedDateTime"),
                (Long) lookup.get("DeletedDateTime"),
                ((Number) lookup.get("IsDeleted")).longValue() != 0L)));
  }

  public Packet scenePlayer(
      RoleBusinessFrames.Snapshot inputSnapshot, RoleBusinessFrames.Scene inputScene) {
    return scenes.scenePlayer(inputSnapshot, inputScene);
  }

  /** Only the owning connection can provide current MP; status MaxMp remains the panel cap. */
  public Packet scenePlayer(Snapshot snapshot, Scene scene, Session owner) {
    return scenes.scenePlayer(snapshot, scene, owner);
  }

  static long displayedMp(double current, long cap) {
    return RoleSceneProjection.displayedMp(current, cap);
  }

  public Packet otherPlayer(
      RoleBusinessFrames.Snapshot inputSnapshot, RoleBusinessFrames.Scene inputScene) {
    return scenes.otherPlayer(inputSnapshot, inputScene);
  }

  public Packet created(RoleBusinessFrames.Snapshot inputSnapshot) {
    return createdView.created(inputSnapshot);
  }

  public void saveCustomizing(long saveCustomizingId, List<Map<String, Object>> entries) {
    appearance.saveCustomizing(saveCustomizingId, entries);
  }

  public void saveCustomizing(
      long saveCustomizingId, PlayerManagement.Customizing inputCustomizing) {
    appearance.saveCustomizing(saveCustomizingId, inputCustomizing);
  }

  public static record Scene(
      int actorSerial,
      int objectType,
      int collisionGroup,
      String team,
      float x,
      float y,
      float z,
      float dx,
      float dy,
      float dz,
      float sx,
      float sy,
      float sz,
      int randomSeed,
      boolean stageMaster,
      boolean village) {
    public Scene(
        int actorSerial,
        int objectType,
        int collisionGroup,
        String team,
        float x,
        float y,
        float z,
        float dx,
        float dy,
        float dz,
        float sx,
        float sy,
        float sz,
        int randomSeed,
        boolean stageMaster,
        boolean village) {
      if (actorSerial != 0 && team != null && !team.isBlank()) {
        for (float amount : new float[] {x, y, z, dx, dy, dz, sx, sy, sz}) {
          if (!Float.isFinite(amount)) {
            throw new IllegalArgumentException("Invalid scene vector");
          }
        }

        this.actorSerial = actorSerial;
        this.objectType = objectType;
        this.collisionGroup = collisionGroup;
        this.team = team;
        this.x = x;
        this.y = y;
        this.z = z;
        this.dx = dx;
        this.dy = dy;
        this.dz = dz;
        this.sx = sx;
        this.sy = sy;
        this.sz = sz;
        this.randomSeed = randomSeed;
        this.stageMaster = stageMaster;
        this.village = village;
      } else {
        throw new IllegalArgumentException("Missing authoritative scene identity");
      }
    }
  }

  public static record Snapshot(
      String account,
      CharacterDao.Character character,
      EquipmentSnapshot equipment,
      String classCode,
      String actionList,
      String defaultAction,
      long playerSerial,
      Map<String, Object> staticInfo,
      Map<String, Object> dynamicInfo,
      Map<String, Object> customizing,
      Map<String, Double> statuses,
      List<Map<String, Object>> skills,
      List<Map<String, Object>> equipmentGroups,
      Map<String, Object> etc,
      VipEffectsDao.Active vip) {}
}
