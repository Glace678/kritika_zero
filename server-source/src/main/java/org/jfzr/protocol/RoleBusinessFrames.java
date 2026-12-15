/*
 * 【模块职责】将所属角色和场景快照编码为业务协议，区分角色当前资源与面板上限。
 * 【上游入口与下游输出】角色选择、换区和回城调用；本人 0x1DD9 仅使用已绑定连接的 MP。
 * 【线程模型与不变量】实际余额由连接事件循环维护；编码只读，不回填战斗值或存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】复核 0、首次入场、换角色、换账号与重登；不得混用角色和场景序号。
 */
package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.Map.Entry;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.ClassSkillDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuickSlotDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.GuildSync;
import org.jfzr.game.StageCombatPowerCalculator;
import org.jfzr.session.Session;

public final class RoleBusinessFrames {
  private final GameContext ctx;

  public RoleBusinessFrames(GameContext gameContext) {
    this.ctx = Objects.requireNonNull(gameContext);
  }

  public static boolean supports(int supportsIndex) {
    return Set.of(15240, 15724, 56648, 2862, 3064).contains(supportsIndex)
        || RolePartialNativeCodec.OPCODES.contains(supportsIndex);
  }

  public RoleBusinessFrames.Scene scene(Session clientSession, float[] floatArray) {
    if (clientSession == null
        || clientSession.characterId() <= 0
        || floatArray == null
        || floatArray.length != 3) {
      throw new IllegalArgumentException("Missing scene character/position");
    }
    int sceneSerial = this.ctx.sessions().sceneSerial(clientSession);
    Map<String, String> lookup = sceneRules();
    float[] currentFloatArray =
        new float[] {
          Float.parseFloat(rule(lookup, "scale_x")),
          Float.parseFloat(rule(lookup, "scale_y")),
          Float.parseFloat(rule(lookup, "scale_z"))
        };

    currentFloatArray = sceneClassScale(clientSession, currentFloatArray);
    return new RoleBusinessFrames.Scene(
        sceneSerial,
        Integer.parseUnsignedInt(rule(lookup, "object_type")),
        Integer.parseUnsignedInt(rule(lookup, "collision_group")),
        rule(lookup, "team"),
        floatArray[0],
        floatArray[1],
        floatArray[2],
        Float.parseFloat(rule(lookup, "direction_x")),
        Float.parseFloat(rule(lookup, "direction_y")),
        Float.parseFloat(rule(lookup, "direction_z")),
        currentFloatArray[0],
        currentFloatArray[1],
        currentFloatArray[2],
        ThreadLocalRandom.current().nextInt(),
        true,
        clientSession.villageEntry());
  }

  private Map<String, String> sceneRules() {
    Map<String, String> lookup = new HashMap<>();

    try (Connection connection = this.ctx.database().open();
        Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery("SELECT key,value FROM role_protocol_scene_rule"); ) {
      while (rows.next()) {
        lookup.put(rows.getString(1), rows.getString(2));
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read player scene rules failed", sqlFailure);
    }

    return lookup;
  }

  private float[] sceneClassScale(Session clientSession, float[] currentFloatArray) {
    try (Connection currentConnection = this.ctx.database().open();
        PreparedStatement findGameCharacter =
            currentConnection.prepareStatement(
                "SELECT ci.Scale FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS"
                    + " INTEGER)=ch.class_id WHERE ch.id=? ORDER BY ci.row_id LIMIT 1"); ) {
      findGameCharacter.setLong(1, (long) clientSession.characterId());

      try (ResultSet currentRows = findGameCharacter.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("Unknown scene character");
        }

        String text = currentRows.getString(1);
        if (text != null && !text.isBlank()) {
          double[] amounts = SdbSectorReader.parseVec(text);
          if (amounts == null || amounts.length != 3) {
            throw new IllegalStateException("Invalid ClassInfo.Scale");
          }

          currentFloatArray =
              new float[] {(float) amounts[0], (float) amounts[1], (float) amounts[2]};
        }
      }
    } catch (SQLException currentSqlFailure) {
      throw new IllegalStateException("Read class scene scale failed", currentSqlFailure);
    }

    return currentFloatArray;
  }

  private static String rule(Map<String, String> lookup, String ruleKey) {
    String text = (String) lookup.get(ruleKey);
    if (text != null && !text.isBlank()) {
      return text;
    } else {
      throw new IllegalStateException("Missing player scene rule " + ruleKey);
    }
  }

  public RoleBusinessFrames.Snapshot snapshot(
      String snapshotKey, CharacterDao.Character inputCharacter, boolean enabled) {
    return this.snapshot(snapshotKey, inputCharacter, enabled, true);
  }

  public RoleBusinessFrames.Snapshot listSnapshot(
      String listSnapshotKey, CharacterDao.Character inputCharacter, boolean enabled) {
    return this.snapshot(listSnapshotKey, inputCharacter, enabled, false);
  }

  private RoleBusinessFrames.Snapshot snapshot(
      String snapshotKey,
      CharacterDao.Character inputCharacter,
      boolean enabled,
      boolean inputEnabled) {
    Objects.requireNonNull(inputCharacter);
    if (snapshotKey == null || snapshotKey.isBlank()) {
      throw new IllegalArgumentException("Missing account");
    }
    String classCodeOf = this.ctx.classCodeOf(inputCharacter.classId());
    EquipmentSnapshot equipmentSnapshot = this.ctx.equipment().snapshot(inputCharacter.id());
    Map lookup =
        this.ctx
            .playerStatuses()
            .calculate(classCodeOf, inputCharacter.level(), equipmentSnapshot)
            .values();
    VipEffectsDao.Active active =
        new VipEffectsDao(this.ctx.database()).activeForCharacter(inputCharacter.id());

    try (Connection connection = this.ctx.database().open()) {
      return readSnapshot(
          connection,
          snapshotKey,
          inputCharacter,
          enabled,
          inputEnabled,
          classCodeOf,
          equipmentSnapshot,
          lookup,
          active);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read role business snapshot failed", sqlFailure);
    }
  }

  private record ClassPresentation(String actionList, String defaultAction, int skinIndex) {}

  private RoleBusinessFrames.Snapshot readSnapshot(
      Connection connection,
      String snapshotKey,
      CharacterDao.Character inputCharacter,
      boolean enabled,
      boolean inputEnabled,
      String classCodeOf,
      EquipmentSnapshot equipmentSnapshot,
      Map<String, Double> lookup,
      VipEffectsDao.Active active)
      throws SQLException {
    long currentEnsureIdentity = ensureIdentity(connection, inputCharacter.id());
    Map<String, Object> currentLookup = metadata(connection, inputCharacter.id());
    ClassPresentation appearance = classPresentation(connection, classCodeOf, enabled);
    Map<String, Object> localLookup =
        this.customizing(connection, inputCharacter, appearance.skinIndex());
    Map<String, Object> lookup2 =
        dynamicValues(connection, inputCharacter, classCodeOf, lookup, currentLookup, active);
    Map<String, Object> lookup3 =
        staticValues(inputCharacter, classCodeOf, currentEnsureIdentity, currentLookup);
    Map<String, Object> lookup4 = extraValues(connection, inputCharacter, localLookup, lookup2);
    return new RoleBusinessFrames.Snapshot(
        snapshotKey,
        inputCharacter,
        equipmentSnapshot,
        classCodeOf,
        appearance.actionList(),
        appearance.defaultAction(),
        currentEnsureIdentity,
        lookup3,
        lookup2,
        localLookup,
        lookup,
        inputEnabled ? this.skills(inputCharacter.id(), classCodeOf) : List.of(),
        this.groups(connection, equipmentSnapshot),
        lookup4,
        active);
  }

  private static ClassPresentation classPresentation(
      Connection connection, String classCodeOf, boolean enabled) throws SQLException {
    try (PreparedStatement findClassInfo =
        connection.prepareStatement(
            "SELECT"
                + " ActionListId,StageDefaultActionId,VillageDefaultActionId,"
                + "DefaultCustomizing_SelectedSkinColorIndex"
                + " FROM ClassInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findClassInfo.setString(1, classCodeOf);

      try (ResultSet rows = findClassInfo.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing class definition " + classCodeOf);
        }

        return new ClassPresentation(
            rows.getString(1), rows.getString(enabled ? 3 : 2), rows.getInt(4));
      }
    }
  }

  private Map<String, Object> dynamicValues(
      Connection connection,
      CharacterDao.Character inputCharacter,
      String classCodeOf,
      Map<String, Double> lookup,
      Map<String, Object> currentLookup,
      VipEffectsDao.Active active)
      throws SQLException {
    Map<String, Object> lookup2 =
        configured(connection, inputCharacter.id(), "Dynamic", RoleProtocolDefaults.dynamic());
    lookup2.put("GameLv", (long) inputCharacter.level());
    lookup2.put("GameXp", inputCharacter.exp());
    lookup2.put("Gold", inputCharacter.gold());
    lookup2.put("SlotIndex", (long) inputCharacter.slot());
    lookup2.putAll(GuildSync.dynamic(this.ctx, inputCharacter.id()));
    lookup2.put("ResurrectionStoneCount", currentLookup.get("revive_stone"));
    lookup2.put("ResurrectionStoneCount_Daily", currentLookup.get("revive_stone_daily"));
    lookup2.put("ResurrectionStoneCount_PcCafe", currentLookup.get("revive_stone_pccafe"));
    lookup2.put("IsVip", active.membership() ? 1L : 0L);
    lookup2.put(
        "InventoryExpandLevel",
        (long)
            new InventoryCapacityDao(this.ctx.database()).state(inputCharacter.id()).wireLevel());
    SessionValuesDao.Fatigue fatigue =
        new SessionValuesDao(this.ctx.database()).fatigue(inputCharacter.id(), active);
    lookup2.put("Fatigue", (long) fatigue.base());
    lookup2.put("MembershipFatigue", (long) fatigue.membership());
    lookup2.put("SpentFatigue", (long) fatigue.spent());
    CharacterProgressDao.Progress progress = this.ctx.progress().find(inputCharacter.id());
    if (progress != null) {
      lookup2.put("RecentBaseVillageId", Objects.toString(progress.currentVillage(), ""));
    }

    lookup2.put("ResetDaily", date(currentLookup.get("daily_time")));
    lookup2.put("LastUpdateTime", date(currentLookup.get("updated_at")));
    CharacterProgressionDao.State state = this.ctx.progression().state(inputCharacter.id());
    lookup2.put("GameSps", List.of(m("Value", (long) state.skillPoints()), m("Value", 0L)));
    long identifier =
        (long)
            new StageCombatPowerCalculator(this.ctx.database())
                .calculate(classCodeOf, inputCharacter.level(), lookup);
    lookup2.put("VillageDps", identifier);
    lookup2.put("MaxVillageDps", identifier);
    return lookup2;
  }

  private static Map<String, Object> staticValues(
      CharacterDao.Character inputCharacter,
      String classCodeOf,
      long currentEnsureIdentity,
      Map<String, Object> currentLookup) {
    return m(
        "PlayerName",
        inputCharacter.name(),
        "PlayerSerial",
        currentEnsureIdentity,
        "PlayerGender",
        gender(((Number) currentLookup.get("gender")).intValue()),
        "ClassType",
        classCodeOf,
        "CreatedDateTime",
        date(currentLookup.get("created_at")),
        "DeletedDateTime",
        date(currentLookup.get("delete_at")),
        "IsDeleted",
        currentLookup.get("delete_at") == null ? 0L : 1L);
  }

  private Map<String, Object> extraValues(
      Connection connection,
      CharacterDao.Character inputCharacter,
      Map<String, Object> localLookup,
      Map<String, Object> lookup2)
      throws SQLException {
    Map<String, Object> lookup4 =
        configured(connection, inputCharacter.id(), "Etc", RoleProtocolDefaults.etc());
    lookup4.put("CustomizingData", localLookup);
    if (this.ctx.database().solo().enabled()) {
      lookup4.put(
          "VisibleAvatar",
          org.jfzr.feature.WearPreferences.avatar(this.ctx.database(), inputCharacter.id()));
      lookup2.put(
          "HiddenEquipments",
          org.jfzr.feature.WearPreferences.hidden(this.ctx.database(), inputCharacter.id()));
    }
    TreeSet sortedMembers =
        new TreeSet<>(this.ctx.tutorials().state(inputCharacter.id()).markers());
    sortedMembers.addAll(this.ctx.features().db().suppressedTutorialNotices());
    lookup4.put(
        "Tutorials", sortedMembers.stream().map(inputValue -> m("Value", inputValue)).toList());
    return lookup4;
  }

  public List<Packet> listFive(RoleBusinessFrames.Snapshot inputSnapshot) {
    return List.of(
        new Packet(15240, this.staticBytes(inputSnapshot)),
        new Packet(
            15724,
            RoleDynamicNativeCodec.encode(
                identity(inputSnapshot, "DynamicInfo", inputSnapshot.dynamicInfo))),
        new Packet(
            56648,
            EquipmentBuilder.build(
                inputSnapshot.account, inputSnapshot.character.name(), inputSnapshot.equipment)),
        new Packet(
            48117,
            RolePartialNativeCodec.encode(
                48117,
                identity(
                    inputSnapshot,
                    "EquipItems",
                    inputSnapshot.equipmentGroups,
                    "EquipmentSets",
                    List.of()))),
        new Packet(
            16326,
            RolePartialNativeCodec.encode(16326, withIdentity(inputSnapshot, inputSnapshot.etc))));
  }

  public Packet byOpcode(RoleBusinessFrames.Snapshot inputSnapshot, int byOpcodeIndex) {
    switch (byOpcodeIndex) {
      case 15240:
        return new Packet(byOpcodeIndex, this.staticBytes(inputSnapshot));
      case 15724:
        return new Packet(
            byOpcodeIndex,
            RoleDynamicNativeCodec.encode(
                identity(inputSnapshot, "DynamicInfo", inputSnapshot.dynamicInfo)));
      case 16326:
        return new Packet(
            byOpcodeIndex,
            RolePartialNativeCodec.encode(
                byOpcodeIndex, withIdentity(inputSnapshot, inputSnapshot.etc)));
      case 48117:
        return new Packet(
            byOpcodeIndex,
            RolePartialNativeCodec.encode(
                byOpcodeIndex,
                identity(
                    inputSnapshot,
                    "EquipItems",
                    inputSnapshot.equipmentGroups,
                    "EquipmentSets",
                    List.of())));
      case 56648:
        return new Packet(
            byOpcodeIndex,
            EquipmentBuilder.build(
                inputSnapshot.account, inputSnapshot.character.name(), inputSnapshot.equipment));
      default:
        if (byOpcodeIndex == 2862) {
          return new Packet(
              byOpcodeIndex,
              QuestBusinessPackets.login(
                  inputSnapshot.account,
                  inputSnapshot.character.name(),
                  this.ctx.quests().snapshot(inputSnapshot.character.id())));
        } else if (byOpcodeIndex == 3064) {
          return new Packet(
              byOpcodeIndex,
              StageLicenseCodec.partial(
                  inputSnapshot.account,
                  inputSnapshot.character.name(),
                  this.ctx.stageLicenses().refresh(inputSnapshot.character.id())));
        } else {
          return new Packet(
              byOpcodeIndex,
              RolePartialNativeCodec.encode(
                  byOpcodeIndex,
                  withIdentity(inputSnapshot, partialOpcodeFields(inputSnapshot, byOpcodeIndex))));
        }
    }
  }

  private Map<String, Object> partialOpcodeFields(
      RoleBusinessFrames.Snapshot inputSnapshot, int byOpcodeIndex) {
    return switch (byOpcodeIndex) {
      case 8002 -> m("SelectedTitles", this.selectedTitleValues(inputSnapshot));
      case 16947 ->
          m(
              "DailyTodoAchievement",
              m(
                  "DayPoint",
                  0L,
                  "WeekPoint",
                  0L,
                  "WeekReward",
                  0L,
                  "UserResetCount",
                  0L,
                  "IsWeeklyRewardReceived",
                  0L));
      case 31904 -> m("Contracts", List.of(), "ItemEffectPeriods", List.of());
      case 39371 -> m("TitleActiveCondition", List.of(), "CurrentPage", 0L, "TotalPage", 0L);
      case 53848 -> m("Buffs", m("List", List.of(), "NextSerial", 0L));
      case 53959 -> m("Skills", inputSnapshot.skills);
      case 58553 ->
          m(
              "QuickSlots",
              this.quickSlots(inputSnapshot),
              "AvatarQuickSlots",
              List.of(),
              "DamageFontInfo",
              List.of());
      case 62307 ->
          m(
              "Friends",
              List.of(),
              "MyRankInfo",
              m(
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

  private byte[] staticBytes(RoleBusinessFrames.Snapshot inputSnapshot) {
    Map lookup = inputSnapshot.staticInfo;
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
    return encodeScenePlayer(inputSnapshot, inputScene, maximum(inputSnapshot, "MaxMp"));
  }

  /** Only the owning connection can provide current MP; status MaxMp remains the panel cap. */
  public Packet scenePlayer(Snapshot snapshot, Scene scene, Session owner) {
    double current = owner.sceneMp(snapshot.account(), snapshot.character(), scene.actorSerial());
    return encodeScenePlayer(snapshot, scene, displayedMp(current, maximum(snapshot, "MaxMp")));
  }

  static long displayedMp(double current, long cap) {
    if (cap < 0 || cap > Integer.MAX_VALUE || !Double.isFinite(current)
        || (current < 0.0 && current != -1.0)) {
      throw new IllegalArgumentException("Invalid scene MP");
    }
    return current == -1.0 ? cap : (long) Math.min(current, cap);
  }

  private Packet encodeScenePlayer(Snapshot inputSnapshot, Scene inputScene, long currentMp) {
    Map<String, Object> lookup = new LinkedHashMap<>();
    putScenePose(lookup, inputSnapshot, inputScene, currentMp);
    putSceneProgression(lookup, inputSnapshot, inputScene);

    Map currentLookup = this.businessStatuses(inputSnapshot);
    Map localLookup =
        m(
            "Player",
            lookup,
            "Status",
            currentLookup,
            "Skills",
            inputSnapshot.skills,
            "MinimumEquipRenderInfos",
            this.render(inputSnapshot),
            "IsStageMaster",
            inputScene.stageMaster ? 1L : 0L,
            "BenefitType",
            0L,
            "SelectedSkillTabIndex",
            inputSnapshot.dynamicInfo.get("SelectedSkillTabIndex"),
            "IsMembership",
            inputSnapshot.vip.membership() ? 1L : 0L,
            "SubAvatarSlots",
            List.of(),
            "ImprintingSlots",
            List.of(),
            "ItemEffectPeriods",
            List.of(),
            "AvatarSetVisualEffectInfos",
            List.of(),
            "VipStep",
            RoleLifecycleValues.sceneVipStep(this.ctx.database(), inputSnapshot.vip.step()),
            "GraduateMentorName",
            "");
    return new Packet(7641, RoleScenePlayerNativeCodec.encode(localLookup));
  }

  private void putScenePose(
      Map<String, Object> lookup, Snapshot inputSnapshot, Scene inputScene, long currentMp) {
    lookup.putAll(
        m(
            "Serial",
            Integer.toUnsignedLong(inputScene.actorSerial),
            "ActionListId",
            inputSnapshot.actionList,
            "ActorId",
            inputSnapshot.character.name(),
            "Position",
            vec(inputScene.x, inputScene.y, inputScene.z),
            "Direction",
            vec(inputScene.dx, inputScene.dy, inputScene.dz),
            "Scale",
            vec(inputScene.sx, inputScene.sy, inputScene.sz),
            "ObjectType",
            Integer.toUnsignedLong(inputScene.objectType),
            "Buffs",
            m("List", List.of(), "NextSerial", 0L),
            "DefaultActionId",
            inputSnapshot.defaultAction,
            "RandomSeed",
            Integer.toUnsignedLong(inputScene.randomSeed),
            "Team",
            inputScene.team,
            "Level",
            (long) inputSnapshot.character.level(),
            "CollisionGroup",
            Integer.toUnsignedLong(inputScene.collisionGroup),
            "IsControllable",
            1L,
            "Hp",
            maximum(inputSnapshot, "MaxHp"),
            "MaxHp",
            maximum(inputSnapshot, "MaxHp"),
            "IsDead",
            0L,
            "Mp",
            currentMp,
            "MaxMp",
            maximum(inputSnapshot, "MaxMp")));
  }

  private void putSceneProgression(
      Map<String, Object> lookup, Snapshot inputSnapshot, Scene inputScene) {
    lookup.putAll(
        m(
            "PlayerSerial",
            inputSnapshot.playerSerial,
            "ClassType",
            inputSnapshot.classCode,
            "CustomizingData",
            inputSnapshot.customizing,
            "TierAttackPower",
            0L,
            "IsAwaken",
            0L,
            "AwakeningPoints",
            inputSnapshot.dynamicInfo.get("AwakeningPoints"),
            "GameSps",
            inputSnapshot.dynamicInfo.get("GameSps"),
            "GameOverClockSps",
            inputSnapshot.dynamicInfo.get("GameOverClockSps"),
            "SelectedTitleIds",
            this.selectedTitleIds(inputSnapshot),
            "PetSerials",
            List.of(),
            "VehicleHash",
            0L,
            "VehicleSerial",
            0L,
            "BaseStatusSkillLevel",
            this.mastery(inputSnapshot.character.id()),
            "IsOvercome",
            0L,
            "CatalapisExModeUseCount",
            0L,
            "IsBaseStatusChangedByBuff",
            0L,
            "TransformNpcHash",
            0L));
  }

  public Packet otherPlayer(
      RoleBusinessFrames.Snapshot inputSnapshot, RoleBusinessFrames.Scene inputScene) {
    Map<String, Object> lookup = new LinkedHashMap<>();
    putOtherPlayerPose(lookup, inputSnapshot, inputScene);

    ArrayList entries = new ArrayList();
    inputSnapshot.statuses.forEach(
        (otherPlayerKey, doubleValue) ->
            entries.add(
                m(
                    "Value",
                    m(
                        "Key",
                        Integer.toUnsignedLong(StatusBundleCodec.statusKey(otherPlayerKey)),
                        "Value",
                        Double.toString(doubleValue)))));
    Map currentLookup =
        m(
            "Player",
            lookup,
            "Status",
            entries,
            "MinimumEquipRenderInfos",
            this.render(inputSnapshot),
            "BenefitType",
            0L,
            "IsMembership",
            inputSnapshot.vip.membership() ? 1L : 0L,
            "DisableWeaponInVillage",
            0L,
            "HiddenEquipments",
            inputSnapshot.dynamicInfo.get("HiddenEquipments"),
            "SubAvatarSlots",
            List.of(),
            "NameDecoboard",
            0L,
            "SpeechBubble",
            0L,
            "AvatarSetVisualEffectInfos",
            List.of(),
            "VipStep",
            RoleLifecycleValues.sceneVipStep(this.ctx.database(), inputSnapshot.vip.step()),
            "GraduateMentorName",
            "");
    return new Packet(24299, RoleOtherPlayerNativeCodec.encode(currentLookup));
  }

  private void putOtherPlayerPose(
      Map<String, Object> lookup, Snapshot inputSnapshot, Scene inputScene) {
    lookup.putAll(
        m(
            "Serial",
            Integer.toUnsignedLong(inputScene.actorSerial),
            "ActorId",
            inputSnapshot.character.name(),
            "Position",
            vec(inputScene.x, inputScene.y, inputScene.z),
            "Direction",
            m("X", inputScene.dx, "Z", inputScene.dz),
            "ObjectType",
            Integer.toUnsignedLong(inputScene.objectType),
            "Level",
            (long) inputSnapshot.character.level(),
            "MaxHp",
            maximum(inputSnapshot, "MaxHp"),
            "MaxMp",
            maximum(inputSnapshot, "MaxMp"),
            "ClassType",
            inputSnapshot.classCode,
            "OidPlayer",
            inputSnapshot.playerSerial,
            "PetSerials",
            List.of(),
            "VehicleHash",
            0L,
            "VehicleSerial",
            0L,
            "CustomizingData",
            inputSnapshot.customizing,
            "SelectedTitleIds",
            this.selectedTitleIds(inputSnapshot),
            "IsOvercome",
            0L,
            "TransformNpcHash",
            0L));
  }

  public Packet created(RoleBusinessFrames.Snapshot inputSnapshot) {
    QuestDao.Snapshot currentSnapshot = this.ctx.quests().snapshot(inputSnapshot.character.id());
    if (currentSnapshot.active().isEmpty() && currentSnapshot.completed().isEmpty()) {
      Map<String, Object> lookup = new LinkedHashMap<>();
      putNewRoleInventory(lookup, inputSnapshot);
      putNewRoleQuestAndSocialFields(lookup, inputSnapshot);
      putNewRoleMissionAndUsageFields(lookup, inputSnapshot);
      putNewRoleLateGameFields(lookup, inputSnapshot);

      for (String text :
          List.of(
              "MarketAccountUsage",
              "MarketCharacterUsage",
              "CashExchangeAccountUsage",
              "CashExchangeCharacterUsage",
              "MailAccountUsage",
              "MailCharacterUsage",
              "GoldTradeAccountUsage",
              "GoldTradeCharacterUsage",
              "PersonalTradeUsage",
              "ItemLockCount",
              "IsExistOldSkills")) {
        lookup.put(text, inputSnapshot.etc.get(text));
      }

      return new Packet(
          1230,
          RolePlayerInfoNativeCodec.encode(
              m("Result", 0L, "BlockExpiration", 0L, "Player", lookup)));
    } else {
      throw new IllegalArgumentException(
          "CreatePlayer success requires a fresh character, not an existing role history");
    }
  }

  private void putNewRoleInventory(Map<String, Object> lookup, Snapshot inputSnapshot) {
    lookup.putAll(
        m(
            "StaticInfo",
            inputSnapshot.staticInfo,
            "DynamicInfo",
            inputSnapshot.dynamicInfo,
            "Skills",
            inputSnapshot.skills,
            "QuickSlots",
            this.quickSlots(inputSnapshot),
            "Licenses",
            List.of(),
            "EquipItems",
            inputSnapshot.equipmentGroups,
            "SubAvatarSlots",
            List.of(),
            "VisibleAvatars",
            inputSnapshot.etc.get("VisibleAvatar"),
            "Inventories",
            RoleLifecycleValues.emptyInventories(this.ctx.database()),
            "PlayerBankItemLockInfos",
            List.of(),
            "AvatarBankItemLockInfos",
            List.of(),
            "StashItemLockInfos",
            List.of(),
            "Buffs",
            m("List", List.of(), "NextSerial", 0L)));
  }

  private void putNewRoleQuestAndSocialFields(Map<String, Object> lookup, Snapshot inputSnapshot) {
    lookup.putAll(
        m(
            "AcceptedQuests",
            List.of(),
            "PartyAcceptedQuests",
            List.of(),
            "QuestsOnNoticeList",
            List.of(),
            "CraftsOnNoticeList",
            List.of(),
            "UpgradesOnNoticeList",
            List.of(),
            "CompletedQuests",
            List.of(),
            "TitleSubGroupRewardStatus",
            List.of(),
            "TitleSubGroupStepReward",
            List.of(),
            "TitleSubGroupStepRewardEventOption",
            List.of(),
            "ActiveTitles",
            List.of(),
            "SelectedTitles",
            this.selectedTitleValues(inputSnapshot),
            "Tutorials",
            inputSnapshot.etc.get("Tutorials"),
            "CustomizingData",
            inputSnapshot.customizing,
            "EquipmentSets",
            List.of(),
            "Friends",
            List.of(),
            "SentRequests",
            List.of(),
            "ReceivedRequests",
            List.of(),
            "MyRankInfo",
            m(
                "RankValue1",
                0L,
                "RankValue2",
                0L,
                "LastUpdateDate",
                RoleProtocolDefaults.micros(LocalDateTime.now())),
            "BlockingFriends",
            List.of(),
            "StageLimits",
            List.of(),
            "VolatileEventInfo",
            inputSnapshot.etc.get("VolatileEventInfo"),
            "RebuyItems",
            List.of()));
  }

  private void putNewRoleMissionAndUsageFields(Map<String, Object> lookup, Snapshot inputSnapshot) {
    lookup.putAll(
        m(
            "AcceptedPvpMissions",
            List.of(),
            "AcceptedDailyToDoList",
            List.of(),
            "CompletedDailyToDoList",
            List.of(),
            "DailyTodoAchievement",
            m(
                "DayPoint",
                0L,
                "WeekPoint",
                0L,
                "WeekReward",
                0L,
                "UserResetCount",
                0L,
                "IsWeeklyRewardReceived",
                0L),
            "EventMissions",
            List.of(),
            "Abilities",
            List.of(),
            "RecoveredFatigues",
            List.of(),
            "LimitedNpcShopItems",
            List.of(),
            "AccountLimitedNpcShopItems",
            List.of(),
            "TitleStepRewardItems",
            List.of(),
            "DailyItemUseCounts",
            List.of()));
  }

  private void putNewRoleLateGameFields(Map<String, Object> lookup, Snapshot inputSnapshot) {
    lookup.putAll(
        m(
            "Contracts",
            List.of(),
            "ItemEffectPeriods",
            List.of(),
            "Imprintings",
            List.of(),
            "ImprintingSlots",
            List.of(),
            "ActiveForces",
            List.of(),
            "PlantInfos",
            List.of(),
            "CrestInfos",
            List.of(),
            "CustomHudOffsets",
            List.of(),
            "EquipSouls",
            List.of(),
            "AffixBoard",
            List.of(),
            "AffixReward",
            List.of(),
            "Tolerances",
            List.of(),
            "ToleranceMaterials",
            List.of(),
            "MentorInfo",
            absentMentor(),
            "AvatarQuickSlots",
            List.of(),
            "DamageFontInfo",
            List.of(),
            "PetStorageInfos",
            List.of()));
  }

  private static Map<String, Object> absentMentor() {
    long micros = RoleProtocolDefaults.micros(LocalDateTime.of(1900, 1, 1, 0, 0));
    long currentMicros = RoleProtocolDefaults.micros(LocalDateTime.of(9999, 12, 31, 0, 0));
    return m(
        "Type",
        "NONE",
        "MentorPoint",
        0L,
        "MenteePoint",
        0L,
        "TodayPoint",
        0L,
        "ReservedPoint",
        0L,
        "GraduateCount",
        0L,
        "IsGraduated",
        0L,
        "GraduateMentorName",
        "",
        "PenaltyExpireDateTime",
        micros,
        "GraduateDateTime",
        currentMicros,
        "OpponentInfo",
        absentMentorOpponent(),
        "Enrollment",
        absentMentorEnrollment(micros),
        "ApplyRequestInfos",
        List.of(),
        "BreakRequest",
        m("OidRequest", 0L, "OidPlayer", 0L, "ExpireDate", currentMicros));
  }

  private static Map<String, Object> absentMentorOpponent() {
    return m(
        "OidPlayer",
        0L,
        "CharacterName",
        "",
        "ClassName",
        "",
        "VillageDps",
        0L,
        "Level",
        0L,
        "Viability",
        0L,
        "Point",
        0L,
        "OnLine",
        0L,
        "IsOvercome",
        0L);
  }

  private static Map<String, Object> absentMentorEnrollment(long micros) {
    return m(
        "OidRegist",
        0L,
        "OidPlayer",
        0L,
        "ClassType",
        "UNKNOWN",
        "CharacterName",
        "",
        "Title",
        "",
        "Message",
        "",
        "Level",
        0L,
        "TimeType",
        0L,
        "VillageDps",
        0L,
        "IsOverCome",
        0L,
        "ExpiredTime",
        micros);
  }

  private List<Map<String, Object>> skills(long skillsId, String skillsKey) {
    ClassSkillDao.SkillState skillState = this.ctx.classSkills().stateOf(skillsId, skillsKey);
    ArrayList entries = new ArrayList();

    try (Connection connection = this.ctx.database().open()) {
      for (int currentIndex = 0; currentIndex < skillState.ids().size(); currentIndex++) {
        String text = skillState.ids().get(currentIndex);
        entries.add(
            m(
                "Value",
                SkillInstanceDao.value(
                    connection, skillsId, text, skillState.levels().get(currentIndex))));
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Read stable skill instances failed", failure);
    }

    return RoleProtocolDefaults.skillSetKeys().stream()
        .map(
            number ->
                m("Key", (long) number.intValue(), "Value", number == 0 ? entries : List.of()))
        .toList();
  }

  private List<Map<String, Object>> quickSlots(RoleBusinessFrames.Snapshot inputSnapshot) {
    ArrayList entries = new ArrayList();
    new QuickSlotDao(this.ctx.database())
        .entries(inputSnapshot.character.id())
        .forEach(
            (number, entry) ->
                entries.add(
                    m(
                        "Key",
                        (long) number.intValue(),
                        "Value",
                        m("QuickSlotType", entry.type(), "Command", entry.command()))));
    return List.of(m("Value", entries), m("Value", List.of()));
  }

  private long mastery(long masteryId) {
    try {
      long identifier;
      try (Connection connection = this.ctx.database().open();
          PreparedStatement findCharacterSkill =
              connection.prepareStatement(
                  "SELECT COALESCE(MAX(cs.level),0) FROM character_skill cs JOIN"
                      + " skill_level_growth_rule g ON g.skill_id=cs.skill_id WHERE"
                      + " cs.character_id=?"); ) {
        findCharacterSkill.setLong(1, masteryId);

        try (ResultSet rows = findCharacterSkill.executeQuery()) {
          identifier = rows.next() ? rows.getLong(1) : 0L;
        }
      }

      return identifier;
    } catch (SQLException sqlFailure) {
      return 0L;
    }
  }

  private Map<String, Object> businessStatuses(RoleBusinessFrames.Snapshot inputSnapshot) {
    Map<String, EncryptedStatusNativeCodec.StatusValue> orderedLookup = new LinkedHashMap<>();

    try (Connection connection = this.ctx.database().open();
        PreparedStatement findRoleProtocolStatusType =
            connection.prepareStatement(
                "SELECT status_type FROM role_protocol_status_type WHERE status_key=?"); ) {
      readActorStatusDefaults(connection, orderedLookup);
      readClassStatusDefaults(connection, inputSnapshot, orderedLookup);
      readCalculatedStatuses(findRoleProtocolStatusType, inputSnapshot, orderedLookup);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read status metadata failed", sqlFailure);
    }

    return (Map<String, Object>)
        EncryptedStatusNativeCodec.business(orderedLookup.values()).get("Status");
  }

  private static void readActorStatusDefaults(
      Connection connection, Map<String, EncryptedStatusNativeCodec.StatusValue> orderedLookup)
      throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT status_key,status_type,value FROM role_protocol_actor_status_default"
                    + " ORDER BY status_key"); ) {
      while (rows.next()) {
        String text = rows.getString(1);
        String currentText = rows.getString(2);
        String localText = rows.getString(3);
        EncryptedStatusNativeCodec.Kind currentKind = kind(currentText);
        Object currentValue;
        if (currentKind == EncryptedStatusNativeCodec.Kind.STRING) {
          currentValue = localText;
        } else if (currentKind == EncryptedStatusNativeCodec.Kind.BOOL) {
          currentValue = !localText.equals("0");
        } else if (currentKind == EncryptedStatusNativeCodec.Kind.FLOAT) {
          currentValue = Float.parseFloat(localText);
        } else {
          currentValue = (long) Double.parseDouble(localText);
        }

        orderedLookup.put(
            text, EncryptedStatusNativeCodec.StatusValue.named(text, currentKind, currentValue));
      }
    }
  }

  private static void readClassStatusDefaults(
      Connection connection,
      Snapshot inputSnapshot,
      Map<String, EncryptedStatusNativeCodec.StatusValue> orderedLookup)
      throws SQLException {
    try (PreparedStatement findClassActorStatusDefault =
        connection.prepareStatement(
            "SELECT status_key,status_type,value FROM class_actor_status_default WHERE class_id=?"
                + " ORDER BY status_key")) {
      findClassActorStatusDefault.setString(1, inputSnapshot.classCode);

      try (ResultSet currentRows = findClassActorStatusDefault.executeQuery()) {
        while (currentRows.next()) {
          String text2 = currentRows.getString(1);
          String text3 = currentRows.getString(2);
          String text4 = currentRows.getString(3);
          EncryptedStatusNativeCodec.Kind localKind = kind(text3);
          Object localValue = parseClassStatusValue(text2, text4, localKind);
          orderedLookup.put(
              text2, EncryptedStatusNativeCodec.StatusValue.named(text2, localKind, localValue));
        }
      }
    }
  }

  private static Object parseClassStatusValue(
      String text2, String text4, EncryptedStatusNativeCodec.Kind localKind) {
    Object localValue;
    if (localKind == EncryptedStatusNativeCodec.Kind.VECTOR) {
      double[] amounts = SdbSectorReader.parseVec(text4);
      if (amounts == null || amounts.length != 3) {
        throw new IllegalStateException("Invalid class vector status " + text2);
      }

      localValue =
          new EncryptedStatusNativeCodec.Vec3(
              (float) amounts[0], (float) amounts[1], (float) amounts[2]);
    } else if (localKind == EncryptedStatusNativeCodec.Kind.STRING) {
      localValue = text4;
    } else if (localKind == EncryptedStatusNativeCodec.Kind.BOOL) {
      localValue = text4.equalsIgnoreCase("true") || text4.equals("1");
    } else if (localKind == EncryptedStatusNativeCodec.Kind.FLOAT) {
      localValue = Float.parseFloat(text4);
    } else {
      localValue = (long) Double.parseDouble(text4);
    }

    return localValue;
  }

  private static void readCalculatedStatuses(
      PreparedStatement findRoleProtocolStatusType,
      Snapshot inputSnapshot,
      Map<String, EncryptedStatusNativeCodec.StatusValue> orderedLookup)
      throws SQLException {
    for (Entry entry : inputSnapshot.statuses.entrySet()) {
      findRoleProtocolStatusType.setString(1, (String) entry.getKey());

      try (ResultSet localRows = findRoleProtocolStatusType.executeQuery()) {
        if (!localRows.next()) {
          throw new IllegalStateException(
              "Missing numeric status metadata " + (String) entry.getKey());
        }

        String text5 = localRows.getString(1);

        EncryptedStatusNativeCodec.Kind kind2 =
            switch (text5) {
              case "Float" -> EncryptedStatusNativeCodec.Kind.FLOAT;
              case "Int64" -> EncryptedStatusNativeCodec.Kind.INT64;
              case "Int" -> EncryptedStatusNativeCodec.Kind.INT;
              default ->
                  throw new IllegalArgumentException("Non-numeric calculated status " + text5);
            };
        Object value2;
        if (kind2 == EncryptedStatusNativeCodec.Kind.FLOAT) {
          value2 = ((Double) entry.getValue()).floatValue();
        } else {
          value2 = ((Double) entry.getValue()).longValue();
        }

        orderedLookup.put(
            (String) entry.getKey(),
            EncryptedStatusNativeCodec.StatusValue.named((String) entry.getKey(), kind2, value2));
      }
    }
  }

  private static EncryptedStatusNativeCodec.Kind kind(String kindKey) {
    return switch (kindKey) {
      case "String" -> EncryptedStatusNativeCodec.Kind.STRING;
      case "Bool" -> EncryptedStatusNativeCodec.Kind.BOOL;
      case "Float" -> EncryptedStatusNativeCodec.Kind.FLOAT;
      case "Int" -> EncryptedStatusNativeCodec.Kind.INT;
      case "Int64" -> EncryptedStatusNativeCodec.Kind.INT64;
      case "Vector" -> EncryptedStatusNativeCodec.Kind.VECTOR;
      default ->
          throw new IllegalArgumentException("Unsupported status initializer type " + kindKey);
    };
  }

  private List<Map<String, Object>> render(RoleBusinessFrames.Snapshot inputSnapshot) {
    ArrayList entries = new ArrayList();

    for (EquipmentSnapshot.Item item : inputSnapshot.equipment.items()) {
      entries.add(
          m(
              "Key",
              m("Tab", 0L, "Slot", (long) inputSnapshot.equipment.slotIndex(item.slot())),
              "Value",
              m(
                  "ItemId",
                  item.definitionId(),
                  "OptionId",
                  "",
                  "EnhanceLevel",
                  (long) item.enhanceLevel(),
                  "Durability",
                  item.durability(),
                  "IsVisible",
                  1L,
                  "IsBroken",
                  item.durability() <= 0.0F ? 1L : 0L,
                  "GradeId",
                  item.grade(),
                  "GivenName",
                  "",
                  "ChannelColors",
                  List.of(),
                  "PetInfoId",
                  "",
                  "PetExp",
                  0L)));
    }

    return entries;
  }

  private List<Map<String, Object>> groups(
      Connection connection, EquipmentSnapshot equipmentSnapshot) throws SQLException {
    ArrayList entries = new ArrayList();

    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT tab_index,slot_count FROM role_protocol_equipment_group ORDER BY"
                    + " tab_index"); ) {
      while (rows.next()) {
        int number = rows.getInt(1);
        int currentNumber = rows.getInt(2);
        if (number != entries.size()) {
          throw new IllegalStateException("Non-contiguous equipment groups");
        }

        if (number >= RoleProtocolDefaults.equipmentGroupSlots().size()
            || currentNumber < RoleProtocolDefaults.equipmentGroupSlots().get(number)) {
          throw new IllegalStateException(
              "Equipment group lacks native client slots: " + number + " count=" + currentNumber);
        }

        List<Map<String, Object>> currentEntries =
            equipmentGroupSlots(equipmentSnapshot, number, currentNumber);
        entries.add(m("Value", currentEntries));
      }
    }

    if (entries.size() != RoleProtocolDefaults.equipmentGroupSlots().size()) {
      throw new IllegalStateException("Missing role equipment groups");
    } else {
      return entries;
    }
  }

  private static List<Map<String, Object>> equipmentGroupSlots(
      EquipmentSnapshot equipmentSnapshot, int number, int currentNumber) {
    List<Map<String, Object>> currentEntries = new ArrayList<>();

    for (int currentIndex = 0; currentIndex < currentNumber; currentIndex++) {
      currentEntries.add(m("Item", InventoryItemBusiness.empty()));
    }

    if (number == 0) {
      for (EquipmentSnapshot.Item item : equipmentSnapshot.items()) {
        int slotIndex = equipmentSnapshot.slotIndex(item.slot());
        if (slotIndex >= currentNumber) {
          throw new IllegalStateException("Equipment group lacks slot " + slotIndex);
        }

        currentEntries.set(slotIndex, m("Item", InventoryItemBusiness.equipped(item)));
      }
    }

    return currentEntries;
  }

  private Map<String, Object> customizing(
      Connection connection, CharacterDao.Character inputCharacter, int customizingIndex)
      throws SQLException {
    try (PreparedStatement findCharacterProtocolCustomizingState =
        connection.prepareStatement(
            "SELECT skin_index FROM character_protocol_customizing_state WHERE character_id=?")) {
      findCharacterProtocolCustomizingState.setLong(1, inputCharacter.id());

      try (ResultSet rows = findCharacterProtocolCustomizingState.executeQuery()) {
        if (rows.next()) {
          customizingIndex = rows.getInt(1);
        }
      }
    }

    ArrayList entries = new ArrayList();

    try (PreparedStatement findCharacterProtocolCustomizing =
        connection.prepareStatement(
            "SELECT part_type,mesh_index,color1_index,color2_index FROM"
                + " character_protocol_customizing WHERE character_id=? ORDER BY CASE part_type"
                + " WHEN 'HEAD' THEN 0 WHEN 'UPPER' THEN 1 WHEN 'LOWER' THEN 2 WHEN 'HAND' THEN 3"
                + " WHEN 'FOOT' THEN 4 WHEN 'FACE' THEN 5 WHEN 'EYE' THEN 6 END")) {
      findCharacterProtocolCustomizing.setLong(1, inputCharacter.id());

      try (ResultSet currentRows = findCharacterProtocolCustomizing.executeQuery()) {
        while (currentRows.next()) {
          entries.add(
              m(
                  "Value",
                  m(
                      "PartType",
                      currentRows.getString(1),
                      "SelectedMeshInfoIndex",
                      (long) ((byte) currentRows.getInt(2)),
                      "SelectedPart1ColorIndex",
                      (long) ((byte) currentRows.getInt(3)),
                      "SelectedPart2ColorIndex",
                      (long) ((byte) currentRows.getInt(4)))));
        }
      }
    }

    return m("CustomizingPartDatas", entries, "SelectedSkinColorIndex", (long) customizingIndex);
  }

  public void saveCustomizing(long saveCustomizingId, List<Map<String, Object>> entries) {
    try {
      try (Connection connection = this.ctx.database().open();
          PreparedStatement insertCharacterProtocolCustomizing =
              connection.prepareStatement(
                  "INSERT INTO character_protocol_customizing VALUES(?,?,?,?,?,?) ON"
                      + " CONFLICT(character_id,part_type) DO UPDATE SET"
                      + " mesh_index=excluded.mesh_index,color1_index=excluded.color1_index,"
                      + "color2_index=excluded.color2_index,source=excluded.source"); ) {
        connection.setAutoCommit(false);

        for (Map lookup : entries) {
          insertCharacterProtocolCustomizing.setLong(1, saveCustomizingId);
          insertCharacterProtocolCustomizing.setString(2, (String) lookup.get("PartType"));
          insertCharacterProtocolCustomizing.setInt(
              3, ((Number) lookup.get("SelectedMeshInfoIndex")).intValue());
          insertCharacterProtocolCustomizing.setInt(
              4, ((Number) lookup.get("SelectedPart1ColorIndex")).intValue());
          insertCharacterProtocolCustomizing.setInt(
              5, ((Number) lookup.get("SelectedPart2ColorIndex")).intValue());
          insertCharacterProtocolCustomizing.setString(
              6, "verified create request customizing indices");
          insertCharacterProtocolCustomizing.addBatch();
        }

        insertCharacterProtocolCustomizing.executeBatch();
        connection.commit();
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Save role customizing failed", sqlFailure);
    }
  }

  public void saveCustomizing(
      long saveCustomizingId, PlayerManagement.Customizing inputCustomizing) {
    this.saveCustomizing(saveCustomizingId, inputCustomizing.parts());

    try {
      try (Connection connection = this.ctx.database().open();
          PreparedStatement insertCharacterProtocolCustomizingState =
              connection.prepareStatement(
                  "INSERT INTO character_protocol_customizing_state VALUES(?,?,'verified create"
                      + " request') ON CONFLICT(character_id) DO UPDATE SET"
                      + " skin_index=excluded.skin_index,source=excluded.source"); ) {
        insertCharacterProtocolCustomizingState.setLong(1, saveCustomizingId);
        insertCharacterProtocolCustomizingState.setInt(2, inputCustomizing.skinIndex());
        insertCharacterProtocolCustomizingState.executeUpdate();
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Save customizing skin index failed", sqlFailure);
    }
  }

  private static long ensureIdentity(Connection connection, long ensureIdentityId)
      throws SQLException {
    try (PreparedStatement insertCharacterProtocolIdentity =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO character_protocol_identity(character_id,player_serial,source)"
                + " VALUES(?,?,'persistent character primary key, distinct from scene actor')")) {
      insertCharacterProtocolIdentity.setLong(1, ensureIdentityId);
      insertCharacterProtocolIdentity.setLong(2, ensureIdentityId);
      insertCharacterProtocolIdentity.executeUpdate();
    }

    long identifier;
    try (PreparedStatement findCharacterProtocolIdentity =
        connection.prepareStatement(
            "SELECT player_serial FROM character_protocol_identity WHERE character_id=?")) {
      findCharacterProtocolIdentity.setLong(1, ensureIdentityId);

      try (ResultSet rows = findCharacterProtocolIdentity.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing player identity");
        }

        identifier = rows.getLong(1);
      }
    }

    return identifier;
  }

  private static Map<String, Object> metadata(Connection connection, long metadataId)
      throws SQLException {
    LinkedHashMap orderedLookup;
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement(
            "SELECT"
                + " gender,created_at,updated_at,delete_at,revive_stone,revive_stone_daily,"
                + "revive_stone_pccafe,daily_time"
                + " FROM game_character WHERE id=?")) {
      findGameCharacter.setLong(1, metadataId);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown character");
        }

        LinkedHashMap currentOrderedLookup = new LinkedHashMap();

        for (String text : List.of("created_at", "updated_at", "delete_at", "daily_time")) {
          currentOrderedLookup.put(text, rows.getString(text));
        }

        for (String currentText :
            List.of("gender", "revive_stone", "revive_stone_daily", "revive_stone_pccafe")) {
          currentOrderedLookup.put(currentText, Long.valueOf(rows.getLong(currentText)));
        }

        orderedLookup = currentOrderedLookup;
      }
    }

    return orderedLookup;
  }

  private static Map<String, Object> configured(
      Connection connection, long configuredId, String configuredKey, Map<String, Object> lookup)
      throws SQLException {
    for (String text :
        List.of(
            "SELECT field_path,value_type,value FROM role_protocol_default WHERE scope=? ORDER BY"
                + " field_path",
            "SELECT field_path,value_type,value FROM character_protocol_value WHERE scope=? AND"
                + " character_id=? ORDER BY field_path")) {
      applyRoleConfiguration(connection, configuredId, configuredKey, lookup, text);
    }

    return lookup;
  }

  private static void applyRoleConfiguration(
      Connection connection,
      long configuredId,
      String configuredKey,
      Map<String, Object> lookup,
      String text)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(text)) {
      statement.setString(1, configuredKey);
      if (text.contains("character_id")) {
        statement.setLong(2, configuredId);
      }

      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          String currentText = rows.getString(1);
          String localText = rows.getString(2);

          set(
              lookup,
              currentText,
              switch (localText) {
                case "string" -> rows.getString(3);
                case "float" -> Float.parseFloat(rows.getString(3));
                case "integer" -> Long.parseLong(rows.getString(3));
                default -> throw new IllegalStateException("Unknown role scalar type");
              });
        }
      }
    }
  }

  private static void set(Map<String, Object> lookup, String setKey, Object inputValue) {
    String[] split = setKey.split("\\.");

    for (int currentIndex = 0; currentIndex < split.length - 1; currentIndex++) {
      if (!(lookup.get(split[currentIndex]) instanceof Map child)) {
        throw new IllegalArgumentException("Unknown role scalar path " + setKey);
      }
      lookup = child;
    }

    if (!lookup.containsKey(split[split.length - 1])) {
      throw new IllegalArgumentException("Unknown role scalar " + setKey);
    } else {
      lookup.put(split[split.length - 1], inputValue);
    }
  }

  private static Map<String, Object> identity(
      RoleBusinessFrames.Snapshot inputSnapshot, Object... arguments) {
    Map lookup = m("AccountId", inputSnapshot.account, "PlayerId", inputSnapshot.character.name());
    lookup.putAll(m(arguments));
    return lookup;
  }

  private static Map<String, Object> withIdentity(
      RoleBusinessFrames.Snapshot inputSnapshot, Map<String, Object> lookup) {
    Map currentLookup = identity(inputSnapshot);
    currentLookup.putAll(lookup);
    return currentLookup;
  }

  private static Map<String, Object> vec(float amount, float inputAmount, float localAmount) {
    return m("X", amount, "Y", inputAmount, "Z", localAmount);
  }

  private static Map<String, Object> m(Object... arguments) {
    return RoleProtocolDefaults.map(arguments);
  }

  private static long maximum(RoleBusinessFrames.Snapshot inputSnapshot, String maximumKey) {
    Double doubleValue = inputSnapshot.statuses.get(maximumKey);
    if (doubleValue != null && Double.isFinite(doubleValue) && !(doubleValue < 0.0)) {
      return doubleValue.longValue();
    } else {
      throw new IllegalStateException("Missing final actor " + maximumKey);
    }
  }

  private static String gender(int genderIndex) {
    return switch (genderIndex) {
      case 1 -> "MALE";
      case 2 -> "FEMALE";
      default -> "UNKNOWN";
    };
  }

  private static long date(Object inputValue) {
    return inputValue != null && !inputValue.toString().isBlank()
        ? RoleProtocolDefaults.micros(LocalDateTime.parse(inputValue.toString().replace(' ', 'T')))
        : 0L;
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

  private List<Map<String, Object>> selectedTitleIds(Snapshot role) {
    var data = new ArrayList<>(RoleProtocolDefaults.emptySelectedTitleIds());
    for (var title :
        org.jfzr.feature.TitleSelection.selected(this.ctx.database(), role.character.id())) {
      data.set(title.slot(), m("Value", title.id()));
    }
    return data;
  }

  private List<Map<String, Object>> selectedTitleValues(Snapshot role) {
    var data = new ArrayList<>(RoleProtocolDefaults.emptySelectedTitles());
    for (var title :
        org.jfzr.feature.TitleSelection.selected(this.ctx.database(), role.character.id())) {
      var status =
          new java.util.TreeMap<>(title.status())
              .entrySet().stream()
                  .map(entry -> m("Key", entry.getKey(), "Value", entry.getValue()))
                  .toList();
      data.set(
          title.slot(),
          m(
              "Value",
              m(
                  "TitleId",
                  title.id(),
                  "OidTitle",
                  title.oid(),
                  "Status",
                  status,
                  "EventOptions",
                  List.of(),
                  "PeriodOption",
                  m("Status", List.of(), "EventOptions", List.of(), "ExpirationTime", 0L),
                  "ExpirationTime",
                  271389657600000000L)));
    }
    return data;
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
