// 【职责】验证 L064_ReidentifyAllInOneSyncGuard 四个纯函数契约及全部边界条件。
// 【上下游】直接测试 org.jfzr.redteam.guards.L064_ReidentifyAllInOneSyncGuard，零外部 I/O 与数据库依赖。
// 【线程/不变量】单进程独立执行；覆盖 0xD73C 无修饰符/仅锁石/带保护石、0xDAFF、0xCA0C 与非法输入边界。
// 【验证入口】javac --release 21 编译后通过 java -ea 运行 main，断言全部通过并返回退出码 0。
package org.jfzr.redteam.fuzz;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.redteam.guards.L064_ReidentifyAllInOneSyncGuard;

public final class L064_ReidentifyAllInOneSyncGuardTest {
  private static int assertions;

  private L064_ReidentifyAllInOneSyncGuardTest() {}

  public static void main(String[] args) {
    testResolveReplyOpcode();
    testResolveJournalOpcode();
    testRequiresBagEquipmentSync();
    testMergePreviewStatusesPreservesBaseAndReplacesIdentified();
    testMergePreviewStatusesNullAndMalformedInputs();
    testMergePreviewStatusesRejectsNonFiniteAndInvalidValues();
    System.out.println("L064_ReidentifyAllInOneSyncGuardTest PASS: assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
    assertions++;
  }

  private static void checkThrowsIllegalArg(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException 但未抛出: " + message);
  }

  private static void testResolveReplyOpcode() {
    check(
        L064_ReidentifyAllInOneSyncGuard.resolveReplyOpcode(0xD73C) == 0xE45E,
        "0xD73C 一体化重鉴定必须返回 0xE45E");
    check(
        L064_ReidentifyAllInOneSyncGuard.resolveReplyOpcode(0xDAFF) == 0x3234,
        "0xDAFF 传统重鉴定必须返回 0x3234");
    checkThrowsIllegalArg(
        () -> L064_ReidentifyAllInOneSyncGuard.resolveReplyOpcode(0xCA0C),
        "0xCA0C 不应作为重鉴定回包路由入口");
    checkThrowsIllegalArg(
        () -> L064_ReidentifyAllInOneSyncGuard.resolveReplyOpcode(0x0000),
        "0x0000 非法协议号必须抛出 IllegalArgumentException");
    checkThrowsIllegalArg(
        () -> L064_ReidentifyAllInOneSyncGuard.resolveReplyOpcode(-1),
        "负协议号必须抛出 IllegalArgumentException");
  }

  private static void testResolveJournalOpcode() {
    check(
        L064_ReidentifyAllInOneSyncGuard.resolveJournalOpcode(0xD73C, false) == 0xD73C,
        "0xD73C 无修饰符/直接重鉴定账本 reason_opcode 必须保留 0xD73C");
    check(
        L064_ReidentifyAllInOneSyncGuard.resolveJournalOpcode(0xDAFF, false) == 0xDAFF,
        "0xDAFF 传统重鉴定账本 reason_opcode 必须为 0xDAFF");
    check(
        L064_ReidentifyAllInOneSyncGuard.resolveJournalOpcode(0xCA0C, true) == 0xCA0C,
        "0xCA0C 重置词条路径账本 reason_opcode 必须为 0xCA0C");
    check(
        L064_ReidentifyAllInOneSyncGuard.resolveJournalOpcode(0xD73C, true) == 0xCA0C,
        "reassign=true 时账本 reason_opcode 优先归类为 0xCA0C");
    check(
        L064_ReidentifyAllInOneSyncGuard.resolveJournalOpcode(0x1234, false) == 0xDAFF,
        "其余重鉴定入口默认归类为 0xDAFF");
  }

  private static void testRequiresBagEquipmentSync() {
    check(
        L064_ReidentifyAllInOneSyncGuard.requiresBagEquipmentSync(true),
        "无修饰符直接落库或仅锁石 !staged.pending() 路径必须推送 60812 装备刷新包");
    check(
        !L064_ReidentifyAllInOneSyncGuard.requiresBagEquipmentSync(false),
        "带保护石 staged.pending()==true 挂起确认路径无需提前推送 60812");
  }

  private static void testMergePreviewStatusesPreservesBaseAndReplacesIdentified() {
    List<Map<String, Object>> existing =
        List.of(
            Map.of("Key", "MONSTER_BASE_ATK", "Value", 420.5f),
            Map.of("Key", "MONSTER_BASE_HP", "Value", 1200.0f),
            Map.of("Key", "OldCritRate", "Value", 3.5f),
            Map.of("Key", "LockedCritDmg", "Value", 25.0f));
    Map<String, Double> candidates = new LinkedHashMap<>();
    candidates.put("LockedCritDmg", 25.0);
    candidates.put("NewBossDamage", 12.25);
    candidates.put("MONSTER_BASE_HP", 1500.0);
    Set<String> identifiedKeys = Set.of("OldCritRate", "LockedCritDmg");

    List<Map<String, Object>> merged =
        L064_ReidentifyAllInOneSyncGuard.mergePreviewStatuses(existing, candidates, identifiedKeys);

    check(merged.size() == 4, "应保留未冲突基础属性并追加 3 条候选属性，共 4 条");
    check("MONSTER_BASE_ATK".equals(merged.get(0).get("Key")), "非鉴定基础属性 MONSTER_BASE_ATK 应保留在首位");
    check(Float.valueOf(420.5f).equals(merged.get(0).get("Value")), "MONSTER_BASE_ATK 数值应保持 420.5f");
    check("LockedCritDmg".equals(merged.get(1).get("Key")), "锁定词条应按候选顺序写入");
    check("NewBossDamage".equals(merged.get(2).get("Key")), "新鉴定词条应写入");
    check("MONSTER_BASE_HP".equals(merged.get(3).get("Key")), "同名冲突基础属性应被候选值覆盖且不重复");
    check(Float.valueOf(1500.0f).equals(merged.get(3).get("Value")), "冲突键应使用候选新值 1500.0f");

    boolean listImmutable = false;
    try {
      merged.add(Map.of("Key", "Mutated", "Value", 1.0f));
    } catch (UnsupportedOperationException expected) {
      listImmutable = true;
    }
    check(listImmutable, "返回的 Status 列表必须不可变");

    boolean entryImmutable = false;
    try {
      merged.get(0).put("Value", 999.0f);
    } catch (UnsupportedOperationException expected) {
      entryImmutable = true;
    }
    check(entryImmutable, "返回的 Status 条目 Map 必须不可变");
  }

  private static void testMergePreviewStatusesNullAndMalformedInputs() {
    List<Map<String, Object>> allNull =
        L064_ReidentifyAllInOneSyncGuard.mergePreviewStatuses(null, null, null);
    check(allNull.isEmpty(), "全 null 输入应返回空不可变列表");

    List<Map<String, Object>> malformedExisting = new ArrayList<>();
    malformedExisting.add(null);
    Map<String, Object> missingKey = new HashMap<>();
    missingKey.put("Value", 10.0f);
    malformedExisting.add(missingKey);
    Map<String, Object> blankKey = new HashMap<>();
    blankKey.put("Key", "   ");
    blankKey.put("Value", 10.0f);
    malformedExisting.add(blankKey);
    malformedExisting.add(Map.of("Key", "TemplateSpeed", "Value", 8.5));

    Map<String, Double> candidates = Map.of("ElementalDmg", 14.0);
    List<Map<String, Object>> merged =
        L064_ReidentifyAllInOneSyncGuard.mergePreviewStatuses(malformedExisting, candidates, Set.of());

    check(merged.size() == 2, "应跳过 null/非法键条目并保留有效基础属性与候选词条");
    check("TemplateSpeed".equals(merged.get(0).get("Key")), "有效基础属性 TemplateSpeed 应保留");
    check(Float.valueOf(8.5f).equals(merged.get(0).get("Value")), "基础属性数值应归一化为 float");
    check("ElementalDmg".equals(merged.get(1).get("Key")), "候选词条 ElementalDmg 应追加");
  }

  private static void testMergePreviewStatusesRejectsNonFiniteAndInvalidValues() {
    checkThrowsIllegalArg(
        () ->
            L064_ReidentifyAllInOneSyncGuard.mergePreviewStatuses(
                List.of(), Map.of("Crit", Double.NaN), Set.of()),
        "候选词条 NaN 必须拒绝");
    checkThrowsIllegalArg(
        () ->
            L064_ReidentifyAllInOneSyncGuard.mergePreviewStatuses(
                List.of(), Map.of("Crit", Double.POSITIVE_INFINITY), Set.of()),
        "候选词条 +Infinity 必须拒绝");
    checkThrowsIllegalArg(
        () ->
            L064_ReidentifyAllInOneSyncGuard.mergePreviewStatuses(
                List.of(), Map.of("Crit", Double.NEGATIVE_INFINITY), Set.of()),
        "候选词条 -Infinity 必须拒绝");
    checkThrowsIllegalArg(
        () ->
            L064_ReidentifyAllInOneSyncGuard.mergePreviewStatuses(
                List.of(), Map.of("Crit", Double.MAX_VALUE), Set.of()),
        "转 float 溢出为 Infinity 的候选词条必须拒绝");

    Map<String, Double> nullValCandidate = new HashMap<>();
    nullValCandidate.put("Crit", null);
    checkThrowsIllegalArg(
        () ->
            L064_ReidentifyAllInOneSyncGuard.mergePreviewStatuses(
                List.of(), nullValCandidate, Set.of()),
        "候选词条 null 数值必须拒绝");

    Map<String, Double> blankKeyCandidate = new HashMap<>();
    blankKeyCandidate.put(" ", 10.0);
    checkThrowsIllegalArg(
        () ->
            L064_ReidentifyAllInOneSyncGuard.mergePreviewStatuses(
                List.of(), blankKeyCandidate, Set.of()),
        "候选词条空白键必须拒绝");

    List<Map<String, Object>> nanExisting =
        List.of(Map.of("Key", "MONSTER_BASE_ATK", "Value", Float.NaN));
    checkThrowsIllegalArg(
        () ->
            L064_ReidentifyAllInOneSyncGuard.mergePreviewStatuses(
                nanExisting, Map.of("Crit", 5.0), Set.of()),
        "保留的既有基础属性包含 NaN 必须拒绝");

    List<Map<String, Object>> nonNumberExisting =
        List.of(Map.of("Key", "MONSTER_BASE_ATK", "Value", "invalid"));
    checkThrowsIllegalArg(
        () ->
            L064_ReidentifyAllInOneSyncGuard.mergePreviewStatuses(
                nonNumberExisting, Map.of("Crit", 5.0), Set.of()),
        "保留的既有基础属性包含非数值必须拒绝");
  }
}
