package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.QuestDao;

public final class QuestBusinessPackets {
  private QuestBusinessPackets() {
  }

  public static Map<String, Object> condition(QuestDao.Active var0) {
    LinkedHashMap var1 = new LinkedHashMap();

    for (String var3 : List.of(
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
      "RemainAutoBattleConditions"
    )) {
      var1.put(var3, List.of());
    }

    ArrayList var11 = new ArrayList();

    for (QuestDao.Objective var4 : var0.objectives()) {
      if (var4.remaining() < 0 || var4.required() < var4.remaining()) {
        throw new IllegalArgumentException("Invalid persisted quest count");
      }

      LinkedHashMap var5 = new LinkedHashMap();
      var5.put("Type", var4.type());
      var5.put("Key", var4.key());
      var5.put("Value", Long.valueOf((long)var4.remaining()));

      for (String var7 : List.of("BackAttackCount", "SpecialAttackUseCount", "DeadlySkillUseCount", "SummonNpcHuntingCount")) {
        var5.put(var7, Long.valueOf(0L));
      }

      var5.put("SkillUsageCounts", List.of());
      var5.put("NpcKillBySkill", List.of());
      ArrayList var16 = new ArrayList();
      if (var4.approvedStages() != null && !var4.approvedStages().isBlank()) {
        for (String var10 : var4.approvedStages().split("\\|", -1)) {
          if (var10.isBlank() || var10.indexOf(0) >= 0) {
            throw new IllegalArgumentException("Invalid persisted quest stage");
          }

          var16.add(Map.of("Value", var10));
        }
      }

      var5.put("Stages", var16);
      var11.add(Map.of("Value", var5));
    }

    var1.put("RemainKillNpcInfos", var11);
    var1.put(
      "RemainStageConditions",
      var0.stages()
        .stream()
        .map(
          var0x -> Map.of(
              "Key",
              var0x.stage(),
              "Value",
              Map.<String, Object>of("StageId", var0x.stage(), "ClearCount", (long)var0x.clear(), "EnterCount", (long)var0x.enter())
            )
        )
        .toList()
    );
    LinkedHashMap var13 = new LinkedHashMap();

    for (String var15 : List.of(
      "InheritEnhanceCount", "OverrideItemBaseStatusCount", "ItemBaseStatusChangeCount", "UseRuneCount", "UseDestroyPreventItemCount", "AttemptEnhanceCount"
    )) {
      var13.put(var15, Long.valueOf(0L));
    }

    var1.put("RemainItemTransform", var13);
    return Map.of(
      "Id",
      var0.questId(),
      "Conditions",
      var0.objectives().isEmpty() ? 0L : 512L,
      "Completable",
      "COMPLETABLE".equals(var0.state()) ? 1L : 0L,
      "IsImmediateCompletable",
      0L,
      "RemainCondition",
      var1,
      "OidActiveCondition",
      0L
    );
  }

  public static byte[] active(String var0, QuestDao.Active var1, boolean var2) {
    LinkedHashMap var3 = new LinkedHashMap();
    var3.put("QuestId", var1.questId());
    var3.put("State", Long.valueOf(var2 ? 1L : 3L));
    var3.put("ConditionType", Long.valueOf(0L));
    var3.put("AcceptState", condition(var1));
    if (!var2) {
      var3.put("Changes", List.of());
    }

    return QuestStateNativeCodec.encode(59898, Map.of("PlayerId", var0, "ChangedQuests", List.of(Map.of("Value", var3)), "IsDirectClear", 0L));
  }

  public static byte[] ready(String var0, QuestDao.Active var1) {
    QuestDao.Active var2 = new QuestDao.Active(var1.questId(), var1.state(), List.of());
    LinkedHashMap var3 = new LinkedHashMap<>(condition(var2));
    var3.put("Conditions", Long.valueOf(var1.objectives().isEmpty() ? 0L : 512L));
    return QuestStateNativeCodec.encode(
      59898,
      Map.of(
        "PlayerId",
        var0,
        "ChangedQuests",
        List.of(Map.of("Value", Map.of("QuestId", var1.questId(), "State", 1L, "ConditionType", 0L, "AcceptState", var3))),
        "IsDirectClear",
        0L
      )
    );
  }

  public static byte[] login(String var0, String var1, QuestDao.Snapshot var2) {
    LinkedHashMap var3 = new LinkedHashMap();
    var3.put("AccountId", var0);
    var3.put("PlayerId", var1);
    ArrayList var4 = new ArrayList();

    for (QuestDao.Active var6 : var2.active()) {
      var4.add(Map.of("Key", var6.questId(), "Value", condition(var6)));
    }

    var3.put("AcceptedQuests", var4);
    var3.put("QuestsOnNoticeList", var2.notices().stream().map(var0x -> Map.of("Value", var0x)).toList());

    for (String var8 : List.of("CraftsOnNoticeList", "UpgradesOnNoticeList", "AcceptedPvpMissions")) {
      var3.put(var8, List.of());
    }

    return encodeLogin(var3);
  }

  public static byte[] encodeLogin(Map<String, Object> var0) {
    NativeWireCodec.Wire var1 = new NativeWireCodec.Wire(null, var0);
    var1.string("AccountId");
    var1.string("PlayerId");
    var1.list("AcceptedQuests", 52878, var0x -> {
      var0x.string("Key");
      var0x.object("Value", "item_second_" + var0x.index, OpcodeHash.hash16("Apple::ActiveCondition"), QuestStateNativeCodec::activeCondition);
    });

    for (String var3 : List.of("QuestsOnNoticeList", "CraftsOnNoticeList", "UpgradesOnNoticeList", "AcceptedPvpMissions")) {
      var1.strings(var3);
    }

    var1.finish();
    return var1.out.toByteArray();
  }
}
