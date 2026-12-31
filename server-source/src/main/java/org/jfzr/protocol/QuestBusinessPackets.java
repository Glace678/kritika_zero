/* 【模块职责】把任务运行状态编成活跃项、可交付项和登录快照。
 * 【上游入口与下游输出】QuestCodec 与 RoleBusinessFrames 输入 QuestDao.Active/Snapshot；DailyMissionWire 复用条件布局。
 * 【线程模型与不变量】不接受客户端完成宣告；按已保存的任务快照编码，不写进度或奖励。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改条件或标签后跑 QuestGuideWire、QuestEmptyRewardRegression。
 */

package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.QuestDao;

public final class QuestBusinessPackets {
  private QuestBusinessPackets() {}

  public static Map<String, Object> condition(QuestDao.Active inputActive) {
    LinkedHashMap<String, Object> orderedLookup = new LinkedHashMap<>();

    for (String text :
        List.of(
            "RemainUseItems",
            "RemainPvpConditions",
            "RemainStageIds",
            "RemainEnhance",
            "RemainEquips",
            "RemainStatus",
            "RemainBuffs",
            "RemainGeneralConditions",
            "RemainGuildSiegeConditions",
            "RemainRaidConditions",
            "RemainStageConditions",
            "RemainAutoBattleConditions")) {
      orderedLookup.put(text, List.of());
    }

    orderedLookup.put("RemainKillNpcInfos", remainingKillObjectives(inputActive));
    addStageConditions(orderedLookup, inputActive);
    LinkedHashMap<String, Object> localOrderedLookup = new LinkedHashMap<>();

    for (String text2 :
        List.of(
            "InheritEnhanceCount",
            "OverrideItemBaseStatusCount",
            "ItemBaseStatusChangeCount",
            "UseRuneCount",
            "UseDestroyPreventItemCount",
            "AttemptEnhanceCount")) {
      localOrderedLookup.put(text2, Long.valueOf(0L));
    }

    orderedLookup.put("RemainItemTransform", localOrderedLookup);
    return Map.of(
        "Id",
        inputActive.questId(),
        "Conditions",
        inputActive.objectives().isEmpty() ? 0L : 512L,
        "Completable",
        "COMPLETABLE".equals(inputActive.state()) ? 1L : 0L,
        "IsImmediateCompletable",
        0L,
        "RemainCondition",
        orderedLookup,
        "OidActiveCondition",
        0L);
  }

  private static List<Map<String, Object>> remainingKillObjectives(QuestDao.Active inputActive) {
    List<Map<String, Object>> entries = new ArrayList<>();

    for (QuestDao.Objective objective : inputActive.objectives()) {
      if (objective.remaining() < 0 || objective.required() < objective.remaining()) {
        throw new IllegalArgumentException("Invalid persisted quest count");
      }

      LinkedHashMap<String, Object> currentOrderedLookup = new LinkedHashMap<>();
      currentOrderedLookup.put("Type", objective.type());
      currentOrderedLookup.put("Key", objective.key());
      currentOrderedLookup.put("Value", Long.valueOf((long) objective.remaining()));

      for (String currentText :
          List.of(
              "BackAttackCount",
              "SpecialAttackUseCount",
              "DeadlySkillUseCount",
              "SummonNpcHuntingCount")) {
        currentOrderedLookup.put(currentText, Long.valueOf(0L));
      }

      currentOrderedLookup.put("SkillUsageCounts", List.of());
      currentOrderedLookup.put("NpcKillBySkill", List.of());
      currentOrderedLookup.put("Stages", approvedStageEntries(objective.approvedStages()));
      entries.add(Map.of("Value", currentOrderedLookup));
    }

    return entries;
  }

  private static List<Map<String, String>> approvedStageEntries(String stages) {
    var entries = new ArrayList<Map<String, String>>();
    if (stages == null || stages.isBlank()) {
      return entries;
    }
    for (String stage : stages.split("\\|", -1)) {
      if (stage.isBlank() || stage.indexOf(0) >= 0) {
        throw new IllegalArgumentException("Invalid persisted quest stage");
      }
      entries.add(Map.of("Value", stage));
    }
    return entries;
  }

  private static void addStageConditions(
      Map<String, Object> orderedLookup, QuestDao.Active inputActive) {
    orderedLookup.put(
        "RemainStageConditions",
        inputActive.stages().stream()
            .map(
                stageObjective ->
                    Map.of(
                        "Key",
                        stageObjective.stage(),
                        "Value",
                        Map.<String, Object>of(
                            "StageId",
                            stageObjective.stage(),
                            "ClearCount",
                            (long) stageObjective.clear(),
                            "EnterCount",
                            (long) stageObjective.enter())))
            .toList());
  }

  public static byte[] active(String activeKey, QuestDao.Active inputActive, boolean enabled) {
    LinkedHashMap<String, Object> orderedLookup = new LinkedHashMap<>();
    orderedLookup.put("QuestId", inputActive.questId());
    orderedLookup.put("State", Long.valueOf(enabled ? 1L : 3L));
    orderedLookup.put("ConditionType", Long.valueOf(0L));
    orderedLookup.put("AcceptState", condition(inputActive));
    if (!enabled) {
      orderedLookup.put("Changes", List.of());
    }

    return QuestStateNativeCodec.encode(
        59898,
        Map.of(
            "PlayerId",
            activeKey,
            "ChangedQuests",
            List.of(Map.of("Value", orderedLookup)),
            "IsDirectClear",
            0L));
  }

  public static byte[] ready(String readyKey, QuestDao.Active inputActive) {
    QuestDao.Active currentActive =
        new QuestDao.Active(inputActive.questId(), inputActive.state(), List.of());
    LinkedHashMap<String, Object> orderedLookup = new LinkedHashMap<>(condition(currentActive));
    orderedLookup.put("Conditions", Long.valueOf(inputActive.objectives().isEmpty() ? 0L : 512L));
    return QuestStateNativeCodec.encode(
        59898,
        Map.of(
            "PlayerId",
            readyKey,
            "ChangedQuests",
            List.of(
                Map.of(
                    "Value",
                    Map.of(
                        "QuestId",
                        inputActive.questId(),
                        "State",
                        1L,
                        "ConditionType",
                        0L,
                        "AcceptState",
                        orderedLookup))),
            "IsDirectClear",
            0L));
  }

  public static byte[] login(String loginKey, String inputLoginKey, QuestDao.Snapshot snapshot) {
    LinkedHashMap<String, Object> orderedLookup = new LinkedHashMap<>();
    orderedLookup.put("AccountId", loginKey);
    orderedLookup.put("PlayerId", inputLoginKey);
    List<Map<String, Object>> entries = new ArrayList<>();

    for (QuestDao.Active currentActive : snapshot.active()) {
      entries.add(Map.of("Key", currentActive.questId(), "Value", condition(currentActive)));
    }

    orderedLookup.put("AcceptedQuests", entries);
    orderedLookup.put(
        "QuestsOnNoticeList",
        snapshot.notices().stream().map(localLoginKey -> Map.of("Value", localLoginKey)).toList());

    for (String text :
        List.of("CraftsOnNoticeList", "UpgradesOnNoticeList", "AcceptedPvpMissions")) {
      orderedLookup.put(text, List.of());
    }

    return encodeLogin(orderedLookup);
  }

  public static byte[] encodeLogin(Map<String, Object> lookup) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(null, lookup);
    wire.string("AccountId");
    wire.string("PlayerId");
    wire.list(
        "AcceptedQuests",
        52878,
        inputWire -> {
          inputWire.string("Key");
          inputWire.object(
              "Value",
              "item_second_" + inputWire.index,
              OpcodeHash.hash16("Apple::ActiveCondition"),
              QuestStateNativeCodec::activeCondition);
        });

    for (String text :
        List.of(
            "QuestsOnNoticeList",
            "CraftsOnNoticeList",
            "UpgradesOnNoticeList",
            "AcceptedPvpMissions")) {
      wire.strings(text);
    }

    wire.finish();
    return wire.out.toByteArray();
  }
}
