// 【模块职责】从自有角色表读取与账号对应的展示快照。
// 【上游入口与下游输出】角色列表查询传入连接和选择范围，返回同一角色数据。
// 【线程模型与不变量】只读既有事务和数据源，不根据客户端显示反写记录。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对角色所有者、缺省字段和装备引用。
// Read one persisted role snapshot from the owned account and character tables.
package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l025.L025ParallelMazeStore;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.game.GameContext;
import org.jfzr.game.GuildSync;
import org.jfzr.game.StageCombatPowerCalculator;
import org.jfzr.progression.social.AbilityLedger;

final class RoleSaveProjection {
  private final GameContext ctx;
  private final RoleAppearanceValues appearance;
  private final RolePanelValues panels;

  RoleSaveProjection(GameContext ctx, RoleAppearanceValues appearance, RolePanelValues panels) {
    this.ctx = ctx;
    this.appearance = appearance;
    this.panels = panels;
  }

  private record ClassPresentation(String actionList, String defaultAction, int skinIndex) {}

  RoleBusinessFrames.Snapshot snapshot(
      String snapshotKey, CharacterDao.Character inputCharacter, boolean enabled) {
    return this.snapshot(snapshotKey, inputCharacter, enabled, true);
  }

  RoleBusinessFrames.Snapshot listSnapshot(
      String listSnapshotKey, CharacterDao.Character inputCharacter, boolean enabled) {
    return this.snapshot(listSnapshotKey, inputCharacter, enabled, false);
  }

  RoleBusinessFrames.Snapshot snapshot(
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
    long currentEnsureIdentity = RoleAppearanceValues.ensureIdentity(connection, inputCharacter.id());
    Map<String, Object> currentLookup = RoleAppearanceValues.metadata(connection, inputCharacter.id());
    ClassPresentation appearance = classPresentation(connection, classCodeOf, enabled);
    Map<String, Object> localLookup =
        this.appearance.customizing(connection, inputCharacter, appearance.skinIndex());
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
        inputEnabled ? this.panels.skills(inputCharacter.id(), classCodeOf) : List.of(),
        this.panels.groups(connection, equipmentSnapshot),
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
        RoleAppearanceValues.configured(
            connection, inputCharacter.id(), "Dynamic", RoleProtocolDefaults.dynamic());
    lookup2.put(
        "IsAllowDisplayPlayerInfo",
        RoleProtocolDefaults.allowDisplayPlayerInfo(
            new org.jfzr.data.dao.P12WaveStateDao(
                this.ctx.database(),
                org.jfzr.feature.P12WaveRouter.batchEngineFor(this.ctx.database())),
            (int) inputCharacter.id()));
    lookup2.put(
        "AvatarQuickSlotPremiumCount",
        RoleProtocolDefaults.avatarQuickSlotPremiumCount(
            this.ctx.database(), inputCharacter.id()));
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

    lookup2.put("ResetDaily", RoleAppearanceValues.date(currentLookup.get("daily_time")));
    lookup2.put("LastUpdateTime", RoleAppearanceValues.date(currentLookup.get("updated_at")));
    CharacterProgressionDao.State state = this.ctx.progression().state(inputCharacter.id());
    P12ProgressionMiscService.SkillTabState skillTab =
        P12ProgressionMiscService.loadSkillTabState(connection, (int) inputCharacter.id());
    lookup2.put("SelectedSkillTabIndex", (long) skillTab.selectedTabIndex());
    lookup2.put("IsExtendSkillTab", skillTab.extendSkillTab() ? 1L : 0L);
    lookup2.put("GameSps", List.of(
        RoleAppearanceValues.m("Value", (long) state.skillPoints()), RoleAppearanceValues.m("Value", 0L)));
    long tierAttackPower =
        AwakeningProgressionDao.readTierAttackPower(connection, inputCharacter.id());
    AwakeningProgressionDao.State awakening =
        AwakeningProgressionDao.read(connection, inputCharacter.id());
    lookup2.put("TierAttackPower", tierAttackPower);
    lookup2.put("IsAwaken", awakening.awakened() ? 1L : 0L);
    lookup2.put("IsOvercome", awakening.overcome() ? 1L : 0L);
    lookup2.put(
        "AwakeningPoints",
        List.of(
            RoleAppearanceValues.m("Value", (long) awakening.awakeningPoints()),
            RoleAppearanceValues.m("Value", 0L)));
    long identifier =
        (long)
            new StageCombatPowerCalculator(this.ctx.database())
                .calculate(classCodeOf, inputCharacter.level(), lookup);
    lookup2.put("VillageDps", identifier);
    lookup2.put("MaxVillageDps", identifier);
    applyAbilityAndMazeDynamicOverrides(connection, (int) inputCharacter.id(), lookup2);
    return lookup2;
  }

  private static void applyAbilityAndMazeDynamicOverrides(
      Connection connection, int characterId, Map<String, Object> dynamic) throws SQLException {
    dynamic.put("EquipAbilities", AbilityLedger.loadEquippedDynamicEntries(connection, characterId));
    if (characterId > 0
        && (TradeModels.tableExists(connection, "l025_parallel_maze_progress")
            || TradeModels.tableExists(connection, "l025_nightmare_progress"))) {
      dynamic.putAll(L025ParallelMazeStore.buildRoleDynamicOverrides(connection, characterId));
    }
  }

  private static Map<String, Object> staticValues(
      CharacterDao.Character inputCharacter,
      String classCodeOf,
      long currentEnsureIdentity,
      Map<String, Object> currentLookup) {
    return RoleAppearanceValues.m(
        "PlayerName",
        inputCharacter.name(),
        "PlayerSerial",
        currentEnsureIdentity,
        "PlayerGender",
        RoleAppearanceValues.gender(((Number) currentLookup.get("gender")).intValue()),
        "ClassType",
        classCodeOf,
        "CreatedDateTime",
        RoleAppearanceValues.date(currentLookup.get("created_at")),
        "DeletedDateTime",
        RoleAppearanceValues.date(currentLookup.get("delete_at")),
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
        RoleAppearanceValues.configured(connection, inputCharacter.id(), "Etc", RoleProtocolDefaults.etc());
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
        "Tutorials", sortedMembers.stream()
            .map(inputValue -> RoleAppearanceValues.m("Value", inputValue)).toList());
    return lookup4;
  }
}
