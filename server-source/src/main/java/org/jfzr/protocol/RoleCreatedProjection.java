// 【模块职责】组织新角色初始背包、进度与任务视图。
// 【上游入口与下游输出】创角展示帧输入已保存角色，输出已有创建响应字段。
// 【线程模型与不变量】不在组帧时发奖或修改角色任务。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对创建回包及唯一依法变化的实时时间字段。
// Initial inventory, progression and mission fields of a new role.
package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.RoleBusinessFrames.Snapshot;

public final class RoleCreatedProjection {
  private final GameContext ctx;
  private final RolePanelValues panels;

  RoleCreatedProjection(GameContext ctx, RolePanelValues panels) {
    this.ctx = ctx;
    this.panels = panels;
  }

  Packet created(RoleBusinessFrames.Snapshot inputSnapshot) {
    QuestDao.Snapshot currentSnapshot = this.ctx.quests().snapshot(inputSnapshot.character().id());
    if (currentSnapshot.active().isEmpty() && currentSnapshot.completed().isEmpty()) {
      Map<String, Object> lookup = new LinkedHashMap<>();
      putNewRoleInventory(lookup, inputSnapshot);
      putNewRoleQuestAndSocialFields(lookup, inputSnapshot, currentSnapshot);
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
        lookup.put(text, inputSnapshot.etc().get(text));
      }

      return new Packet(
          1230,
          RolePlayerInfoNativeCodec.encode(
              RoleAppearanceValues.m("Result", 0L, "BlockExpiration", 0L, "Player", lookup)));
    } else {
      throw new IllegalArgumentException(
          "CreatePlayer success requires a fresh character, not an existing role history");
    }
  }

  private void putNewRoleInventory(Map<String, Object> lookup, Snapshot inputSnapshot) {
    lookup.putAll(
        RoleAppearanceValues.m(
            "StaticInfo",
            inputSnapshot.staticInfo(),
            "DynamicInfo",
            RoleSnapshotProjector.enrichDynamicInfo(this.ctx, inputSnapshot),
            "Skills",
            inputSnapshot.skills(),
            "QuickSlots",
            this.panels.quickSlots(inputSnapshot),
            "Licenses",
            RoleSnapshotProjector.stageLicenses(this.ctx, inputSnapshot.character().id()),
            "EquipItems",
            inputSnapshot.equipmentGroups(),
            "SubAvatarSlots",
            List.of(),
            "VisibleAvatars",
            inputSnapshot.etc().get("VisibleAvatar"),
            "Inventories",
            RoleLifecycleValues.emptyInventories(this.ctx.database()),
            "PlayerBankItemLockInfos",
            List.of(),
            "AvatarBankItemLockInfos",
            List.of(),
            "StashItemLockInfos",
            List.of(),
            "Buffs",
            RoleAppearanceValues.m("List", List.of(), "NextSerial", 0L)));
  }

  private void putNewRoleQuestAndSocialFields(
      Map<String, Object> lookup, Snapshot inputSnapshot, QuestDao.Snapshot questSnapshot) {
    lookup.putAll(
        RoleAppearanceValues.m(
            "AcceptedQuests",
            List.of(),
            "PartyAcceptedQuests",
            List.of(),
            "QuestsOnNoticeList",
            questSnapshot.notices(),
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
            // RolePlayerInfoNativeCodec enforces an empty list for ActiveTitles; active titles
            // are projected via TitleSelectionSync (0x0641 -> 0x23b5) and RoleSnapshotProjector.
            "ActiveTitles",
            List.of(),
            "SelectedTitles",
            RoleSnapshotProjector.selectedTitleValues(
                this.ctx.database(), inputSnapshot.character().id()),
            "Tutorials",
            inputSnapshot.etc().get("Tutorials"),
            "CustomizingData",
            inputSnapshot.customizing(),
            "EquipmentSets",
            List.of(),
            "Friends",
            List.of(),
            "SentRequests",
            List.of(),
            "ReceivedRequests",
            List.of(),
            "MyRankInfo",
            RoleAppearanceValues.m(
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
            inputSnapshot.etc().get("VolatileEventInfo"),
            "RebuyItems",
            List.of()));
  }

  private void putNewRoleMissionAndUsageFields(Map<String, Object> lookup, Snapshot inputSnapshot) {
    lookup.putAll(
        RoleAppearanceValues.m(
            "AcceptedPvpMissions",
            List.of(),
            "AcceptedDailyToDoList",
            List.of(),
            "CompletedDailyToDoList",
            List.of(),
            "DailyTodoAchievement",
            RoleSnapshotProjector.dailyTodoAchievement(
                this.ctx.database(), inputSnapshot.character().id()),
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
        RoleAppearanceValues.m(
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
            customHudOffsets(this.ctx.database(), inputSnapshot.character().id()),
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
            avatarQuickSlots(this.ctx.database(), inputSnapshot.character().id()),
            "DamageFontInfo",
            List.of(),
            "PetStorageInfos",
            List.of()));
  }

  private static Map<String, Object> absentMentor() {
    long micros = RoleProtocolDefaults.micros(LocalDateTime.of(1900, 1, 1, 0, 0));
    long currentMicros = RoleProtocolDefaults.micros(LocalDateTime.of(9999, 12, 31, 0, 0));
    return RoleAppearanceValues.m(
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
        RoleAppearanceValues.m("OidRequest", 0L, "OidPlayer", 0L, "ExpireDate", currentMicros));
  }

  private static Map<String, Object> absentMentorOpponent() {
    return RoleAppearanceValues.m(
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
    return RoleAppearanceValues.m(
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

  public static List<Map<String, Object>> avatarQuickSlots(Database db, long characterId) {
    Map<Integer, Map<Integer, Long>> persisted =
        P12TownConvenienceService.loadAvatarQuickSlots(db, characterId);
    if (persisted.isEmpty()) {
      return List.of();
    }
    List<Map<String, Object>> outer = new ArrayList<>(persisted.size());
    for (Map.Entry<Integer, Map<Integer, Long>> slotEntry : persisted.entrySet()) {
      if (slotEntry.getValue().isEmpty()) {
        continue;
      }
      List<Map<String, Object>> inner = new ArrayList<>(slotEntry.getValue().size());
      for (Map.Entry<Integer, Long> partEntry : slotEntry.getValue().entrySet()) {
        inner.add(
            RoleAppearanceValues.m(
                "Key", partEntry.getKey().longValue(), "Value", partEntry.getValue()));
      }
      outer.add(
          RoleAppearanceValues.m(
              "Key", slotEntry.getKey().longValue(), "Value", List.copyOf(inner)));
    }
    return List.copyOf(outer);
  }

  static List<Map<String, Object>> customHudOffsets(Database db, long characterId) {
    if (db == null || characterId <= 0L) {
      return List.of();
    }
    P12WaveStateDao stateDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    return decodeCustomHudOffsets(
        P12EventSessionService.loadCustomHudOffset(stateDao, (int) characterId));
  }

  public static List<Map<String, Object>> decodeCustomHudOffsets(byte[] rawPayload) {
    if (rawPayload == null || rawPayload.length < 10) {
      return List.of();
    }
    int offset = 0;
    int mapTag = NativeWireCodec.hash("CustomHudOffsets");
    if (readU16(rawPayload, 0) == mapTag && readU16(rawPayload, 2) == 52878) {
      long count = readU32(rawPayload, 4);
      if (count != 1L) {
        return List.of();
      }
      offset = 8;
    }
    return decodeSingleHudOffsetEntry(rawPayload, offset);
  }

  private static List<Map<String, Object>> decodeSingleHudOffsetEntry(byte[] raw, int offset) {
    if (offset + 6 > raw.length) {
      return List.of();
    }
    int codeUnits = readU16(raw, offset);
    int keyEnd = offset + 2 + codeUnits * 2;
    if (codeUnits < 1 || keyEnd + 5 > raw.length) {
      return List.of();
    }
    if (raw[keyEnd - 2] != 0 || raw[keyEnd - 1] != 0) {
      return List.of();
    }
    String key = new String(raw, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
    if (key.indexOf(0) >= 0) {
      return List.of();
    }
    int expectedItemTag = NativeWireCodec.hash("item_second_0");
    int expectedValueType = NativeWireCodec.hash("Apple::CustomHudOffset");
    if (readU16(raw, keyEnd) != expectedItemTag || readU16(raw, keyEnd + 2) != expectedValueType) {
      return List.of();
    }
    byte[] valueBytes = Arrays.copyOfRange(raw, keyEnd + 4, raw.length);
    return List.of(RoleAppearanceValues.m("Key", key, "RawValue", valueBytes));
  }

  private static int readU16(byte[] buf, int off) {
    return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8);
  }

  private static long readU32(byte[] buf, int off) {
    return (buf[off] & 0xFFL)
        | ((buf[off + 1] & 0xFFL) << 8)
        | ((buf[off + 2] & 0xFFL) << 16)
        | ((buf[off + 3] & 0xFFL) << 24);
  }
}
