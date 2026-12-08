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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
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
  private static final AtomicInteger NEXT_SCENE_ACTOR = new AtomicInteger(1);
  private static final Set<Integer> SCENE_ACTORS = ConcurrentHashMap.newKeySet();
  private final GameContext ctx;

  public RoleBusinessFrames(GameContext var1) {
    this.ctx = Objects.requireNonNull(var1);
  }

  public static boolean supports(int var0) {
    return Set.of(15240, 15724, 56648, 2862, 3064).contains(var0) || RolePartialNativeCodec.OPCODES.contains(var0);
  }

  private boolean sceneSerialInUse(int candidate) {
    return this.ctx.sessions().all().stream().anyMatch(session -> session.playerSerial() == candidate);
  }

  public RoleBusinessFrames.Scene scene(Session var1, float[] var2) {
    if (var1 != null && var1.characterId() > 0 && var2 != null && var2.length == 3) {
      int var3;
      synchronized (var1) {
        var3 = var1.playerSerial();
        if (var3 != 0) {
          SCENE_ACTORS.add(var3);
        } else {
          int var5;
          do {
            var5 = NEXT_SCENE_ACTOR.getAndIncrement();
            if (var5 < 1 || var5 >= 500000) {
              throw new IllegalStateException("Player scene serial namespace exhausted");
            }
          } while (this.sceneSerialInUse(var5) || !SCENE_ACTORS.add(var5));

          var3 = var5;
          var1.playerSerial(var5);
        }
      }

      HashMap var4 = new HashMap();

      try (
        Connection var6 = this.ctx.database().open();
        Statement var7 = var6.createStatement();
        ResultSet var8 = var7.executeQuery("SELECT key,value FROM role_protocol_scene_rule");
      ) {
        while (var8.next()) {
          var4.put(var8.getString(1), var8.getString(2));
        }
      } catch (SQLException var24) {
        throw new IllegalStateException("Read player scene rules failed", var24);
      }

      float[] var26 = new float[]{Float.parseFloat(rule(var4, "scale_x")), Float.parseFloat(rule(var4, "scale_y")), Float.parseFloat(rule(var4, "scale_z"))};

      try (
        Connection var27 = this.ctx.database().open();
        PreparedStatement var28 = var27.prepareStatement(
          "SELECT ci.Scale FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? ORDER BY ci.row_id LIMIT 1"
        );
      ) {
        var28.setLong(1, (long)var1.characterId());

        try (ResultSet var29 = var28.executeQuery()) {
          if (!var29.next()) {
            throw new IllegalArgumentException("Unknown scene character");
          }

          String var9 = var29.getString(1);
          if (var9 != null && !var9.isBlank()) {
            double[] var10 = SdbSectorReader.parseVec(var9);
            if (var10 == null || var10.length != 3) {
              throw new IllegalStateException("Invalid ClassInfo.Scale");
            }

            var26 = new float[]{(float)var10[0], (float)var10[1], (float)var10[2]};
          }
        }
      } catch (SQLException var20) {
        throw new IllegalStateException("Read class scene scale failed", var20);
      }

      return new RoleBusinessFrames.Scene(
        var3,
        Integer.parseUnsignedInt(rule(var4, "object_type")),
        Integer.parseUnsignedInt(rule(var4, "collision_group")),
        rule(var4, "team"),
        var2[0],
        var2[1],
        var2[2],
        Float.parseFloat(rule(var4, "direction_x")),
        Float.parseFloat(rule(var4, "direction_y")),
        Float.parseFloat(rule(var4, "direction_z")),
        var26[0],
        var26[1],
        var26[2],
        ThreadLocalRandom.current().nextInt(),
        true,
        var1.villageEntry()
      );
    } else {
      throw new IllegalArgumentException("Missing scene character/position");
    }
  }

  private static String rule(Map<String, String> var0, String var1) {
    String var2 = (String)var0.get(var1);
    if (var2 != null && !var2.isBlank()) {
      return var2;
    } else {
      throw new IllegalStateException("Missing player scene rule " + var1);
    }
  }

  public RoleBusinessFrames.Snapshot snapshot(String var1, CharacterDao.Character var2, boolean var3) {
    return this.snapshot(var1, var2, var3, true);
  }

  public RoleBusinessFrames.Snapshot listSnapshot(String var1, CharacterDao.Character var2, boolean var3) {
    return this.snapshot(var1, var2, var3, false);
  }

  private RoleBusinessFrames.Snapshot snapshot(String var1, CharacterDao.Character var2, boolean var3, boolean var4) {
    Objects.requireNonNull(var2);
    if (var1 != null && !var1.isBlank()) {
      String var5 = this.ctx.classCodeOf(var2.classId());
      EquipmentSnapshot var6 = this.ctx.equipment().snapshot(var2.id());
      Map var7 = this.ctx.playerStatuses().calculate(var5, var2.level(), var6).values();
      VipEffectsDao.Active var8 = new VipEffectsDao(this.ctx.database()).activeForCharacter(var2.id());

      try {
        RoleBusinessFrames.Snapshot var26;
        try (Connection var9 = this.ctx.database().open()) {
          long var10 = ensureIdentity(var9, var2.id());
          Map var12 = metadata(var9, var2.id());

          String var13;
          String var14;
          int var15;
          try (PreparedStatement var16 = var9.prepareStatement(
              "SELECT ActionListId,StageDefaultActionId,VillageDefaultActionId,DefaultCustomizing_SelectedSkinColorIndex FROM ClassInfo WHERE Id=? ORDER BY row_id LIMIT 1"
            )) {
            var16.setString(1, var5);

            try (ResultSet var17 = var16.executeQuery()) {
              if (!var17.next()) {
                throw new IllegalStateException("Missing class definition " + var5);
              }

              var13 = var17.getString(1);
              var14 = var17.getString(var3 ? 3 : 2);
              var15 = var17.getInt(4);
            }
          }

          Map var34 = this.customizing(var9, var2, var15);
          Map var35 = configured(var9, var2.id(), "Dynamic", RoleProtocolDefaults.dynamic());
          var35.put("GameLv", (long)var2.level());
          var35.put("GameXp", var2.exp());
          var35.put("Gold", var2.gold());
          var35.put("SlotIndex", (long)var2.slot());
          var35.putAll(GuildSync.dynamic(this.ctx, var2.id()));
          var35.put("ResurrectionStoneCount", var12.get("revive_stone"));
          var35.put("ResurrectionStoneCount_Daily", var12.get("revive_stone_daily"));
          var35.put("ResurrectionStoneCount_PcCafe", var12.get("revive_stone_pccafe"));
          var35.put("IsVip", var8.membership() ? 1L : 0L);
          var35.put("InventoryExpandLevel", (long)new InventoryCapacityDao(this.ctx.database()).state(var2.id()).wireLevel());
          SessionValuesDao.Fatigue var18 = new SessionValuesDao(this.ctx.database()).fatigue(var2.id(), var8);
          var35.put("Fatigue", (long)var18.base());
          var35.put("MembershipFatigue", (long)var18.membership());
          var35.put("SpentFatigue", (long)var18.spent());
          CharacterProgressDao.Progress var19 = this.ctx.progress().find(var2.id());
          if (var19 != null) {
            var35.put("RecentBaseVillageId", Objects.toString(var19.currentVillage(), ""));
          }

          var35.put("ResetDaily", date(var12.get("daily_time")));
          var35.put("LastUpdateTime", date(var12.get("updated_at")));
          CharacterProgressionDao.State var20 = this.ctx.progression().state(var2.id());
          var35.put("GameSps", List.of(m("Value", (long)var20.skillPoints()), m("Value", 0L)));
          long var21 = (long)new StageCombatPowerCalculator(this.ctx.database()).calculate(var5, var2.level(), var7);
          var35.put("VillageDps", var21);
          var35.put("MaxVillageDps", var21);
          Map var23 = m(
            "PlayerName",
            var2.name(),
            "PlayerSerial",
            var10,
            "PlayerGender",
            gender(((Number)var12.get("gender")).intValue()),
            "ClassType",
            var5,
            "CreatedDateTime",
            date(var12.get("created_at")),
            "DeletedDateTime",
            date(var12.get("delete_at")),
            "IsDeleted",
            var12.get("delete_at") == null ? 0L : 1L
          );
          Map var24 = configured(var9, var2.id(), "Etc", RoleProtocolDefaults.etc());
          var24.put("CustomizingData", var34);
          if (this.ctx.database().solo().enabled()) {
            var24.put("VisibleAvatar", org.jfzr.feature.WearPreferences.avatar(this.ctx.database(), var2.id()));
            var35.put("HiddenEquipments", org.jfzr.feature.WearPreferences.hidden(this.ctx.database(), var2.id()));
          }
          TreeSet var25 = new TreeSet<>(this.ctx.tutorials().state(var2.id()).markers());
          var25.addAll(this.ctx.features().db().suppressedTutorialNotices());
          var24.put("Tutorials", var25.stream().map(var0 -> m("Value", var0)).toList());
          var26 = new RoleBusinessFrames.Snapshot(
            var1,
            var2,
            var6,
            var5,
            var13,
            var14,
            var10,
            var23,
            var35,
            var34,
            var7,
            var4 ? this.skills(var2.id(), var5) : List.of(),
            this.groups(var9, var6),
            var24,
            var8
          );
        }

        return var26;
      } catch (SQLException var33) {
        throw new IllegalStateException("Read role business snapshot failed", var33);
      }
    } else {
      throw new IllegalArgumentException("Missing account");
    }
  }

  public List<Packet> listFive(RoleBusinessFrames.Snapshot var1) {
    return List.of(
      new Packet(15240, this.staticBytes(var1)),
      new Packet(15724, RoleDynamicNativeCodec.encode(identity(var1, "DynamicInfo", var1.dynamicInfo))),
      new Packet(56648, EquipmentBuilder.build(var1.account, var1.character.name(), var1.equipment)),
      new Packet(48117, RolePartialNativeCodec.encode(48117, identity(var1, "EquipItems", var1.equipmentGroups, "EquipmentSets", List.of()))),
      new Packet(16326, RolePartialNativeCodec.encode(16326, withIdentity(var1, var1.etc)))
    );
  }

  public Packet byOpcode(RoleBusinessFrames.Snapshot var1, int var2) {
    switch (var2) {
      case 15240:
        return new Packet(var2, this.staticBytes(var1));
      case 15724:
        return new Packet(var2, RoleDynamicNativeCodec.encode(identity(var1, "DynamicInfo", var1.dynamicInfo)));
      case 16326:
        return new Packet(var2, RolePartialNativeCodec.encode(var2, withIdentity(var1, var1.etc)));
      case 48117:
        return new Packet(var2, RolePartialNativeCodec.encode(var2, identity(var1, "EquipItems", var1.equipmentGroups, "EquipmentSets", List.of())));
      case 56648:
        return new Packet(var2, EquipmentBuilder.build(var1.account, var1.character.name(), var1.equipment));
      default:
        if (var2 == 2862) {
          return new Packet(var2, QuestBusinessPackets.login(var1.account, var1.character.name(), this.ctx.quests().snapshot(var1.character.id())));
        } else if (var2 == 3064) {
          return new Packet(var2, StageLicenseCodec.partial(var1.account, var1.character.name(), this.ctx.stageLicenses().refresh(var1.character.id())));
        } else {
          return new Packet(
            var2,
            RolePartialNativeCodec.encode(
              var2,
              withIdentity(
                var1,
                switch (var2) {
                  case 8002 -> m("SelectedTitles", this.selectedTitleValues(var1));
                  case 16947 -> m(
                  "DailyTodoAchievement", m("DayPoint", 0L, "WeekPoint", 0L, "WeekReward", 0L, "UserResetCount", 0L, "IsWeeklyRewardReceived", 0L)
                );
                  case 31904 -> m("Contracts", List.of(), "ItemEffectPeriods", List.of());
                  case 39371 -> m("TitleActiveCondition", List.of(), "CurrentPage", 0L, "TotalPage", 0L);
                  case 53848 -> m("Buffs", m("List", List.of(), "NextSerial", 0L));
                  case 53959 -> m("Skills", var1.skills);
                  case 58553 -> m("QuickSlots", this.quickSlots(var1), "AvatarQuickSlots", List.of(), "DamageFontInfo", List.of());
                  case 62307 -> m(
                  "Friends",
                  List.of(),
                  "MyRankInfo",
                  m("RankValue1", 0L, "RankValue2", 0L, "LastUpdateDate", RoleProtocolDefaults.micros(LocalDateTime.now())),
                  "SentRequests",
                  List.of(),
                  "ReceivedRequests",
                  List.of(),
                  "BlockingFriends",
                  List.of()
                );
                  default -> RolePartialNativeCodec.emptyValues(var2);
                }
              )
            )
          );
        }
    }
  }

  private byte[] staticBytes(RoleBusinessFrames.Snapshot var1) {
    Map var2 = var1.staticInfo;
    return RoleStaticCodec.encode(
      new RoleStaticCodec.Partial(
        var1.account,
        new RoleStaticCodec.StaticInfo(
          var1.character.name(),
          var1.playerSerial,
          (String)var2.get("PlayerGender"),
          var1.classCode,
          (Long)var2.get("CreatedDateTime"),
          (Long)var2.get("DeletedDateTime"),
          ((Number)var2.get("IsDeleted")).longValue() != 0L
        )
      )
    );
  }

  public Packet scenePlayer(RoleBusinessFrames.Snapshot var1, RoleBusinessFrames.Scene var2) {
    Map var3 = m(
      "Serial",
      Integer.toUnsignedLong(var2.actorSerial),
      "ActionListId",
      var1.actionList,
      "ActorId",
      var1.character.name(),
      "Position",
      vec(var2.x, var2.y, var2.z),
      "Direction",
      vec(var2.dx, var2.dy, var2.dz),
      "Scale",
      vec(var2.sx, var2.sy, var2.sz),
      "ObjectType",
      Integer.toUnsignedLong(var2.objectType),
      "Buffs",
      m("List", List.of(), "NextSerial", 0L),
      "DefaultActionId",
      var1.defaultAction,
      "RandomSeed",
      Integer.toUnsignedLong(var2.randomSeed),
      "Team",
      var2.team,
      "Level",
      (long)var1.character.level(),
      "CollisionGroup",
      Integer.toUnsignedLong(var2.collisionGroup),
      "IsControllable",
      1L,
      "Hp",
      maximum(var1, "MaxHp"),
      "MaxHp",
      maximum(var1, "MaxHp"),
      "IsDead",
      0L,
      "Mp",
      maximum(var1, "MaxMp"),
      "MaxMp",
      maximum(var1, "MaxMp"),
      "PlayerSerial",
      var1.playerSerial,
      "ClassType",
      var1.classCode,
      "CustomizingData",
      var1.customizing,
      "TierAttackPower",
      0L,
      "IsAwaken",
      0L,
      "AwakeningPoints",
      var1.dynamicInfo.get("AwakeningPoints"),
      "GameSps",
      var1.dynamicInfo.get("GameSps"),
      "GameOverClockSps",
      var1.dynamicInfo.get("GameOverClockSps"),
      "SelectedTitleIds",
      this.selectedTitleIds(var1),
      "PetSerials",
      List.of(),
      "VehicleHash",
      0L,
      "VehicleSerial",
      0L,
      "BaseStatusSkillLevel",
      this.mastery(var1.character.id()),
      "IsOvercome",
      0L,
      "CatalapisExModeUseCount",
      0L,
      "IsBaseStatusChangedByBuff",
      0L,
      "TransformNpcHash",
      0L
    );
    Map var4 = this.businessStatuses(var1);
    Map var5 = m(
      "Player",
      var3,
      "Status",
      var4,
      "Skills",
      var1.skills,
      "MinimumEquipRenderInfos",
      this.render(var1),
      "IsStageMaster",
      var2.stageMaster ? 1L : 0L,
      "BenefitType",
      0L,
      "SelectedSkillTabIndex",
      var1.dynamicInfo.get("SelectedSkillTabIndex"),
      "IsMembership",
      var1.vip.membership() ? 1L : 0L,
      "SubAvatarSlots",
      List.of(),
      "ImprintingSlots",
      List.of(),
      "ItemEffectPeriods",
      List.of(),
      "AvatarSetVisualEffectInfos",
      List.of(),
      "VipStep",
      RoleLifecycleValues.sceneVipStep(this.ctx.database(), var1.vip.step()),
      "GraduateMentorName",
      ""
    );
    return new Packet(7641, RoleScenePlayerNativeCodec.encode(var5));
  }

  public Packet otherPlayer(RoleBusinessFrames.Snapshot var1, RoleBusinessFrames.Scene var2) {
    Map var3 = m(
      "Serial",
      Integer.toUnsignedLong(var2.actorSerial),
      "ActorId",
      var1.character.name(),
      "Position",
      vec(var2.x, var2.y, var2.z),
      "Direction",
      m("X", var2.dx, "Z", var2.dz),
      "ObjectType",
      Integer.toUnsignedLong(var2.objectType),
      "Level",
      (long)var1.character.level(),
      "MaxHp",
      maximum(var1, "MaxHp"),
      "MaxMp",
      maximum(var1, "MaxMp"),
      "ClassType",
      var1.classCode,
      "OidPlayer",
      var1.playerSerial,
      "PetSerials",
      List.of(),
      "VehicleHash",
      0L,
      "VehicleSerial",
      0L,
      "CustomizingData",
      var1.customizing,
      "SelectedTitleIds",
      this.selectedTitleIds(var1),
      "IsOvercome",
      0L,
      "TransformNpcHash",
      0L
    );
    ArrayList var4 = new ArrayList();
    var1.statuses
      .forEach((var1x, var2x) -> var4.add(m("Value", m("Key", Integer.toUnsignedLong(StatusBundleCodec.statusKey(var1x)), "Value", Double.toString(var2x)))));
    Map var5 = m(
      "Player",
      var3,
      "Status",
      var4,
      "MinimumEquipRenderInfos",
      this.render(var1),
      "BenefitType",
      0L,
      "IsMembership",
      var1.vip.membership() ? 1L : 0L,
      "DisableWeaponInVillage",
      0L,
      "HiddenEquipments",
      var1.dynamicInfo.get("HiddenEquipments"),
      "SubAvatarSlots",
      List.of(),
      "NameDecoboard",
      0L,
      "SpeechBubble",
      0L,
      "AvatarSetVisualEffectInfos",
      List.of(),
      "VipStep",
      RoleLifecycleValues.sceneVipStep(this.ctx.database(), var1.vip.step()),
      "GraduateMentorName",
      ""
    );
    return new Packet(24299, RoleOtherPlayerNativeCodec.encode(var5));
  }

  public Packet created(RoleBusinessFrames.Snapshot var1) {
    QuestDao.Snapshot var2 = this.ctx.quests().snapshot(var1.character.id());
    if (var2.active().isEmpty() && var2.completed().isEmpty()) {
      Map var3 = m(
        "StaticInfo",
        var1.staticInfo,
        "DynamicInfo",
        var1.dynamicInfo,
        "Skills",
        var1.skills,
        "QuickSlots",
        this.quickSlots(var1),
        "Licenses",
        List.of(),
        "EquipItems",
        var1.equipmentGroups,
        "SubAvatarSlots",
        List.of(),
        "VisibleAvatars",
        var1.etc.get("VisibleAvatar"),
        "Inventories",
        RoleLifecycleValues.emptyInventories(this.ctx.database()),
        "PlayerBankItemLockInfos",
        List.of(),
        "AvatarBankItemLockInfos",
        List.of(),
        "StashItemLockInfos",
        List.of(),
        "Buffs",
        m("List", List.of(), "NextSerial", 0L),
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
        this.selectedTitleValues(var1),
        "Tutorials",
        var1.etc.get("Tutorials"),
        "CustomizingData",
        var1.customizing,
        "EquipmentSets",
        List.of(),
        "Friends",
        List.of(),
        "SentRequests",
        List.of(),
        "ReceivedRequests",
        List.of(),
        "MyRankInfo",
        m("RankValue1", 0L, "RankValue2", 0L, "LastUpdateDate", RoleProtocolDefaults.micros(LocalDateTime.now())),
        "BlockingFriends",
        List.of(),
        "StageLimits",
        List.of(),
        "VolatileEventInfo",
        var1.etc.get("VolatileEventInfo"),
        "RebuyItems",
        List.of(),
        "AcceptedPvpMissions",
        List.of(),
        "AcceptedDailyToDoList",
        List.of(),
        "CompletedDailyToDoList",
        List.of(),
        "DailyTodoAchievement",
        m("DayPoint", 0L, "WeekPoint", 0L, "WeekReward", 0L, "UserResetCount", 0L, "IsWeeklyRewardReceived", 0L),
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
        List.of(),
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
        List.of()
      );

      for (String var5 : List.of(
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
        "IsExistOldSkills"
      )) {
        var3.put(var5, var1.etc.get(var5));
      }

      return new Packet(1230, RolePlayerInfoNativeCodec.encode(m("Result", 0L, "BlockExpiration", 0L, "Player", var3)));
    } else {
      throw new IllegalArgumentException("CreatePlayer success requires a fresh character, not an existing role history");
    }
  }

  private static Map<String, Object> absentMentor() {
    long var0 = RoleProtocolDefaults.micros(LocalDateTime.of(1900, 1, 1, 0, 0));
    long var2 = RoleProtocolDefaults.micros(LocalDateTime.of(9999, 12, 31, 0, 0));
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
      var0,
      "GraduateDateTime",
      var2,
      "OpponentInfo",
      m("OidPlayer", 0L, "CharacterName", "", "ClassName", "", "VillageDps", 0L, "Level", 0L, "Viability", 0L, "Point", 0L, "OnLine", 0L, "IsOvercome", 0L),
      "Enrollment",
      m(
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
        var0
      ),
      "ApplyRequestInfos",
      List.of(),
      "BreakRequest",
      m("OidRequest", 0L, "OidPlayer", 0L, "ExpireDate", var2)
    );
  }

  private List<Map<String, Object>> skills(long var1, String var3) {
    ClassSkillDao.SkillState var4 = this.ctx.classSkills().stateOf(var1, var3);
    ArrayList var5 = new ArrayList();

    try (Connection var6 = this.ctx.database().open()) {
      for (int var7 = 0; var7 < var4.ids().size(); var7++) {
        String var8 = var4.ids().get(var7);
        var5.add(m("Value", SkillInstanceDao.value(var6, var1, var8, var4.levels().get(var7))));
      }
    } catch (Exception var11) {
      throw new IllegalStateException("Read stable skill instances failed", var11);
    }

    return RoleProtocolDefaults.skillSetKeys().stream().map(var1x -> m("Key", (long)var1x.intValue(), "Value", var1x == 0 ? var5 : List.of())).toList();
  }

  private List<Map<String, Object>> quickSlots(RoleBusinessFrames.Snapshot var1) {
    ArrayList var2 = new ArrayList();
    new QuickSlotDao(this.ctx.database())
      .entries(var1.character.id())
      .forEach((var1x, var2x) -> var2.add(m("Key", (long)var1x.intValue(), "Value", m("QuickSlotType", var2x.type(), "Command", var2x.command()))));
    return List.of(m("Value", var2), m("Value", List.of()));
  }

  private long mastery(long var1) {
    try {
      long var6;
      try (
        Connection var3 = this.ctx.database().open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT COALESCE(MAX(cs.level),0) FROM character_skill cs JOIN skill_level_growth_rule g ON g.skill_id=cs.skill_id WHERE cs.character_id=?"
        );
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? var5.getLong(1) : 0L;
        }
      }

      return var6;
    } catch (SQLException var14) {
      return 0L;
    }
  }

  private Map<String, Object> businessStatuses(RoleBusinessFrames.Snapshot var1) {
    LinkedHashMap var2 = new LinkedHashMap();

    try (
      Connection var3 = this.ctx.database().open();
      PreparedStatement var4 = var3.prepareStatement("SELECT status_type FROM role_protocol_status_type WHERE status_key=?");
    ) {
      try (
        Statement var5 = var3.createStatement();
        ResultSet var6 = var5.executeQuery("SELECT status_key,status_type,value FROM role_protocol_actor_status_default ORDER BY status_key");
      ) {
        while (var6.next()) {
          String var7 = var6.getString(1);
          String var8 = var6.getString(2);
          String var9 = var6.getString(3);
          EncryptedStatusNativeCodec.Kind var10 = kind(var8);
          Object var11;
          if (var10 == EncryptedStatusNativeCodec.Kind.STRING) {
            var11 = var9;
          } else if (var10 == EncryptedStatusNativeCodec.Kind.BOOL) {
            var11 = !var9.equals("0");
          } else if (var10 == EncryptedStatusNativeCodec.Kind.FLOAT) {
            var11 = Float.parseFloat(var9);
          } else {
            var11 = (long)Double.parseDouble(var9);
          }

          var2.put(var7, EncryptedStatusNativeCodec.StatusValue.named(var7, var10, var11));
        }
      }

      try (PreparedStatement var28 = var3.prepareStatement(
          "SELECT status_key,status_type,value FROM class_actor_status_default WHERE class_id=? ORDER BY status_key"
        )) {
        var28.setString(1, var1.classCode);

        try (ResultSet var30 = var28.executeQuery()) {
          while (var30.next()) {
            String var32 = var30.getString(1);
            String var34 = var30.getString(2);
            String var36 = var30.getString(3);
            EncryptedStatusNativeCodec.Kind var38 = kind(var34);
            Object var40;
            if (var38 == EncryptedStatusNativeCodec.Kind.VECTOR) {
              double[] var12 = SdbSectorReader.parseVec(var36);
              if (var12 == null || var12.length != 3) {
                throw new IllegalStateException("Invalid class vector status " + var32);
              }

              var40 = new EncryptedStatusNativeCodec.Vec3((float)var12[0], (float)var12[1], (float)var12[2]);
            } else if (var38 == EncryptedStatusNativeCodec.Kind.STRING) {
              var40 = var36;
            } else if (var38 == EncryptedStatusNativeCodec.Kind.BOOL) {
              var40 = var36.equalsIgnoreCase("true") || var36.equals("1");
            } else if (var38 == EncryptedStatusNativeCodec.Kind.FLOAT) {
              var40 = Float.parseFloat(var36);
            } else {
              var40 = (long)Double.parseDouble(var36);
            }

            var2.put(var32, EncryptedStatusNativeCodec.StatusValue.named(var32, var38, var40));
          }
        }
      }

      for (Entry var31 : var1.statuses.entrySet()) {
        var4.setString(1, (String)var31.getKey());

        try (ResultSet var33 = var4.executeQuery()) {
          if (!var33.next()) {
            throw new IllegalStateException("Missing numeric status metadata " + (String)var31.getKey());
          }

          String var35 = var33.getString(1);

          EncryptedStatusNativeCodec.Kind var37 = switch (var35) {
            case "Float" -> EncryptedStatusNativeCodec.Kind.FLOAT;
            case "Int64" -> EncryptedStatusNativeCodec.Kind.INT64;
            case "Int" -> EncryptedStatusNativeCodec.Kind.INT;
            default -> throw new IllegalArgumentException("Non-numeric calculated status " + var35);
          };
          Object var39;
          if (var37 == EncryptedStatusNativeCodec.Kind.FLOAT) {
            var39 = ((Double)var31.getValue()).floatValue();
          } else {
            var39 = ((Double)var31.getValue()).longValue();
          }

          var2.put((String)var31.getKey(), EncryptedStatusNativeCodec.StatusValue.named((String)var31.getKey(), var37, var39));
        }
      }
    } catch (SQLException var27) {
      throw new IllegalStateException("Read status metadata failed", var27);
    }

    return (Map<String, Object>)EncryptedStatusNativeCodec.business(var2.values()).get("Status");
  }

  private static EncryptedStatusNativeCodec.Kind kind(String var0) {
    return switch (var0) {
      case "String" -> EncryptedStatusNativeCodec.Kind.STRING;
      case "Bool" -> EncryptedStatusNativeCodec.Kind.BOOL;
      case "Float" -> EncryptedStatusNativeCodec.Kind.FLOAT;
      case "Int" -> EncryptedStatusNativeCodec.Kind.INT;
      case "Int64" -> EncryptedStatusNativeCodec.Kind.INT64;
      case "Vector" -> EncryptedStatusNativeCodec.Kind.VECTOR;
      default -> throw new IllegalArgumentException("Unsupported status initializer type " + var0);
    };
  }

  private List<Map<String, Object>> render(RoleBusinessFrames.Snapshot var1) {
    ArrayList var2 = new ArrayList();

    for (EquipmentSnapshot.Item var4 : var1.equipment.items()) {
      var2.add(
        m(
          "Key",
          m("Tab", 0L, "Slot", (long)var1.equipment.slotIndex(var4.slot())),
          "Value",
          m(
            "ItemId",
            var4.definitionId(),
            "OptionId",
            "",
            "EnhanceLevel",
            (long)var4.enhanceLevel(),
            "Durability",
            var4.durability(),
            "IsVisible",
            1L,
            "IsBroken",
            var4.durability() <= 0.0F ? 1L : 0L,
            "GradeId",
            var4.grade(),
            "GivenName",
            "",
            "ChannelColors",
            List.of(),
            "PetInfoId",
            "",
            "PetExp",
            0L
          )
        )
      );
    }

    return var2;
  }

  private List<Map<String, Object>> groups(Connection var1, EquipmentSnapshot var2) throws SQLException {
    ArrayList var3 = new ArrayList();

    try (
      Statement var4 = var1.createStatement();
      ResultSet var5 = var4.executeQuery("SELECT tab_index,slot_count FROM role_protocol_equipment_group ORDER BY tab_index");
    ) {
      while (var5.next()) {
        int var6 = var5.getInt(1);
        int var7 = var5.getInt(2);
        if (var6 != var3.size()) {
          throw new IllegalStateException("Non-contiguous equipment groups");
        }

        if (var6 >= RoleProtocolDefaults.equipmentGroupSlots().size() || var7 < RoleProtocolDefaults.equipmentGroupSlots().get(var6)) {
          throw new IllegalStateException("Equipment group lacks native client slots: " + var6 + " count=" + var7);
        }

        ArrayList var8 = new ArrayList();

        for (int var9 = 0; var9 < var7; var9++) {
          var8.add(m("Item", InventoryItemBusiness.empty()));
        }

        if (var6 == 0) {
          for (EquipmentSnapshot.Item var10 : var2.items()) {
            int var11 = var2.slotIndex(var10.slot());
            if (var11 >= var7) {
              throw new IllegalStateException("Equipment group lacks slot " + var11);
            }

            var8.set(var11, m("Item", InventoryItemBusiness.equipped(var10)));
          }
        }

        var3.add(m("Value", var8));
      }
    }

    if (var3.size() != RoleProtocolDefaults.equipmentGroupSlots().size()) {
      throw new IllegalStateException("Missing role equipment groups");
    } else {
      return var3;
    }
  }

  private Map<String, Object> customizing(Connection var1, CharacterDao.Character var2, int var3) throws SQLException {
    try (PreparedStatement var4 = var1.prepareStatement("SELECT skin_index FROM character_protocol_customizing_state WHERE character_id=?")) {
      var4.setLong(1, var2.id());

      try (ResultSet var5 = var4.executeQuery()) {
        if (var5.next()) {
          var3 = var5.getInt(1);
        }
      }
    }

    ArrayList var17 = new ArrayList();

    try (PreparedStatement var18 = var1.prepareStatement(
        "SELECT part_type,mesh_index,color1_index,color2_index FROM character_protocol_customizing WHERE character_id=? ORDER BY CASE part_type WHEN 'HEAD' THEN 0 WHEN 'UPPER' THEN 1 WHEN 'LOWER' THEN 2 WHEN 'HAND' THEN 3 WHEN 'FOOT' THEN 4 WHEN 'FACE' THEN 5 WHEN 'EYE' THEN 6 END"
      )) {
      var18.setLong(1, var2.id());

      try (ResultSet var6 = var18.executeQuery()) {
        while (var6.next()) {
          var17.add(
            m(
              "Value",
              m(
                "PartType",
                var6.getString(1),
                "SelectedMeshInfoIndex",
                (long)((byte)var6.getInt(2)),
                "SelectedPart1ColorIndex",
                (long)((byte)var6.getInt(3)),
                "SelectedPart2ColorIndex",
                (long)((byte)var6.getInt(4))
              )
            )
          );
        }
      }
    }

    return m("CustomizingPartDatas", var17, "SelectedSkinColorIndex", (long)var3);
  }

  public void saveCustomizing(long var1, List<Map<String, Object>> var3) {
    try {
      try (
        Connection var4 = this.ctx.database().open();
        PreparedStatement var5 = var4.prepareStatement(
          "INSERT INTO character_protocol_customizing VALUES(?,?,?,?,?,?) ON CONFLICT(character_id,part_type) DO UPDATE SET mesh_index=excluded.mesh_index,color1_index=excluded.color1_index,color2_index=excluded.color2_index,source=excluded.source"
        );
      ) {
        var4.setAutoCommit(false);

        for (Map var7 : var3) {
          var5.setLong(1, var1);
          var5.setString(2, (String)var7.get("PartType"));
          var5.setInt(3, ((Number)var7.get("SelectedMeshInfoIndex")).intValue());
          var5.setInt(4, ((Number)var7.get("SelectedPart1ColorIndex")).intValue());
          var5.setInt(5, ((Number)var7.get("SelectedPart2ColorIndex")).intValue());
          var5.setString(6, "verified create request customizing indices");
          var5.addBatch();
        }

        var5.executeBatch();
        var4.commit();
      }
    } catch (SQLException var12) {
      throw new IllegalStateException("Save role customizing failed", var12);
    }
  }

  public void saveCustomizing(long var1, PlayerManagement.Customizing var3) {
    this.saveCustomizing(var1, var3.parts());

    try {
      try (
        Connection var4 = this.ctx.database().open();
        PreparedStatement var5 = var4.prepareStatement(
          "INSERT INTO character_protocol_customizing_state VALUES(?,?,'verified create request') ON CONFLICT(character_id) DO UPDATE SET skin_index=excluded.skin_index,source=excluded.source"
        );
      ) {
        var5.setLong(1, var1);
        var5.setInt(2, var3.skinIndex());
        var5.executeUpdate();
      }
    } catch (SQLException var12) {
      throw new IllegalStateException("Save customizing skin index failed", var12);
    }
  }

  private static long ensureIdentity(Connection var0, long var1) throws SQLException {
    try (PreparedStatement var3 = var0.prepareStatement(
        "INSERT OR IGNORE INTO character_protocol_identity(character_id,player_serial,source) VALUES(?,?,'persistent character primary key, distinct from scene actor')"
      )) {
      var3.setLong(1, var1);
      var3.setLong(2, var1);
      var3.executeUpdate();
    }

    long var5;
    try (PreparedStatement var13 = var0.prepareStatement("SELECT player_serial FROM character_protocol_identity WHERE character_id=?")) {
      var13.setLong(1, var1);

      try (ResultSet var4 = var13.executeQuery()) {
        if (!var4.next()) {
          throw new IllegalStateException("Missing player identity");
        }

        var5 = var4.getLong(1);
      }
    }

    return var5;
  }

  private static Map<String, Object> metadata(Connection var0, long var1) throws SQLException {
    LinkedHashMap var13;
    try (PreparedStatement var3 = var0.prepareStatement(
        "SELECT gender,created_at,updated_at,delete_at,revive_stone,revive_stone_daily,revive_stone_pccafe,daily_time FROM game_character WHERE id=?"
      )) {
      var3.setLong(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        if (!var4.next()) {
          throw new IllegalArgumentException("Unknown character");
        }

        LinkedHashMap var5 = new LinkedHashMap();

        for (String var7 : List.of("created_at", "updated_at", "delete_at", "daily_time")) {
          var5.put(var7, var4.getString(var7));
        }

        for (String var14 : List.of("gender", "revive_stone", "revive_stone_daily", "revive_stone_pccafe")) {
          var5.put(var14, Long.valueOf(var4.getLong(var14)));
        }

        var13 = var5;
      }
    }

    return var13;
  }

  private static Map<String, Object> configured(Connection var0, long var1, String var3, Map<String, Object> var4) throws SQLException {
    for (String var6 : List.of(
      "SELECT field_path,value_type,value FROM role_protocol_default WHERE scope=? ORDER BY field_path",
      "SELECT field_path,value_type,value FROM character_protocol_value WHERE scope=? AND character_id=? ORDER BY field_path"
    )) {
      try (PreparedStatement var7 = var0.prepareStatement(var6)) {
        var7.setString(1, var3);
        if (var6.contains("character_id")) {
          var7.setLong(2, var1);
        }

        try (ResultSet var8 = var7.executeQuery()) {
          while (var8.next()) {
            String var10001 = var8.getString(1);
            String var9 = var8.getString(2);

            set(var4, var10001, switch (var9) {
              case "string" -> var8.getString(3);
              case "float" -> Float.parseFloat(var8.getString(3));
              case "integer" -> Long.parseLong(var8.getString(3));
              default -> throw new IllegalStateException("Unknown role scalar type");
            });
          }
        }
      }
    }

    return var4;
  }

  private static void set(Map<String, Object> var0xx, String var1, Object var2) {
    String[] var3 = var1.split("\\.");

    for (int var4 = 0; var4 < var3.length - 1; var4++) {
      if (!(var0xx.get(var3[var4]) instanceof Map child)) {
        throw new IllegalArgumentException("Unknown role scalar path " + var1);
      }
      var0xx = child;
    }

    if (!var0xx.containsKey(var3[var3.length - 1])) {
      throw new IllegalArgumentException("Unknown role scalar " + var1);
    } else {
      var0xx.put(var3[var3.length - 1], var2);
    }
  }

  private static Map<String, Object> identity(RoleBusinessFrames.Snapshot var0, Object... var1) {
    Map var2 = m("AccountId", var0.account, "PlayerId", var0.character.name());
    var2.putAll(m(var1));
    return var2;
  }

  private static Map<String, Object> withIdentity(RoleBusinessFrames.Snapshot var0, Map<String, Object> var1) {
    Map var2 = identity(var0);
    var2.putAll(var1);
    return var2;
  }

  private static Map<String, Object> vec(float var0, float var1, float var2) {
    return m("X", var0, "Y", var1, "Z", var2);
  }

  private static Map<String, Object> m(Object... var0) {
    return RoleProtocolDefaults.map(var0);
  }

  private static long maximum(RoleBusinessFrames.Snapshot var0, String var1) {
    Double var2 = var0.statuses.get(var1);
    if (var2 != null && Double.isFinite(var2) && !(var2 < 0.0)) {
      return var2.longValue();
    } else {
      throw new IllegalStateException("Missing final actor " + var1);
    }
  }

  private static String gender(int var0) {
    return switch (var0) {
      case 1 -> "MALE";
      case 2 -> "FEMALE";
      default -> "UNKNOWN";
    };
  }

  private static long date(Object var0) {
    return var0 != null && !var0.toString().isBlank() ? RoleProtocolDefaults.micros(LocalDateTime.parse(var0.toString().replace(' ', 'T'))) : 0L;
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
    boolean village
  ) {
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
      boolean village
    ) {
      if (actorSerial != 0 && team != null && !team.isBlank()) {
        for (float var20 : new float[]{x, y, z, dx, dy, dz, sx, sy, sz}) {
          if (!Float.isFinite(var20)) {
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
    for (var title : org.jfzr.feature.TitleSelection.selected(this.ctx.database(), role.character.id())) {
      data.set(title.slot(), m("Value", title.id()));
    }
    return data;
  }

  private List<Map<String, Object>> selectedTitleValues(Snapshot role) {
    var data = new ArrayList<>(RoleProtocolDefaults.emptySelectedTitles());
    for (var title : org.jfzr.feature.TitleSelection.selected(this.ctx.database(), role.character.id())) {
      var status = new java.util.TreeMap<>(title.status()).entrySet().stream()
          .map(e -> m("Key", e.getKey(), "Value", e.getValue())).toList();
      data.set(title.slot(), m("Value", m("TitleId", title.id(), "OidTitle", title.oid(), "Status", status,
          "EventOptions", List.of(), "PeriodOption", m("Status", List.of(), "EventOptions", List.of(), "ExpirationTime", 0L),
          "ExpirationTime", 271389657600000000L)));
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
    VipEffectsDao.Active vip
  ) {
  }
}
