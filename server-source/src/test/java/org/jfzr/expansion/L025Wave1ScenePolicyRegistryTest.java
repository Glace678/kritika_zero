/* 【模块职责】验证 L025Wave1ScenePolicyRegistry 的城镇/副本场景放行边界、未知操作码 Fail-Closed 及 TSV 一致性。
 * 【上游入口与下游输出】独立运行确定性单元测试，调用 org.jfzr.expansion.l025.L025Wave1ScenePolicyRegistry 与 P12BinaryWireCodec 输出断言结果。
 * 【线程模型与不变量】纯内存单线程测试；验证 17 个城镇/大厅协议、22 个纯副本协议、0x3BCE 防护以及 p12_wire_schemas.tsv 全量对齐。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L025Wave1ScenePolicyRegistry 或 p12_wire_schemas.tsv Wave 1 路由后同步执行本测试。
 */

package org.jfzr.expansion;

import java.util.HashSet;
import java.util.Set;
import org.jfzr.expansion.l025.L025Wave1ScenePolicyRegistry;
import org.jfzr.expansion.l025.L025Wave1ScenePolicyRegistry.ScenePolicy;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.RouteSchema;

public final class L025Wave1ScenePolicyRegistryTest {
  private static final Set<Integer> EXPECTED_TOWN_ALLOWED =
      Set.of(
          0x2438, // SelectChaosTowerDifficulty
          0x140C, // ChangeVillageDps
          0x1825, // RequestAvailableStartStage
          0x282D, // RequestArenaInfo
          0x8212, // RequestArenaClearCount
          0x7408, // RequestGradedReward
          0x17F1, // SearchPlayerFromArenaRank
          0xF27F, // RequestArenaRankList
          0xC215, // RequestMonsterWaveRankList
          0xE252, // SearchPlayerFromMonsterWaveRank
          0xD9DC, // ListAccountStageLimit
          0x81A0, // StartEventStage
          0xB88A, // WatchStage
          0x4D2F, // RequestRoleCombatStageSelect
          0x6516, // RequestRoleCombatStageCancel
          0x1B9D, // RequestRoleChangeReady
          0x749E // RequestRoleSelect
          );

  private static final Set<Integer> EXPECTED_DUNGEON_ONLY =
      Set.of(
          0x2765, 0x4214, 0x5847, 0x834B, 0x961B, 0xCFF3, 0xE0FB,
          0xABEE, 0xBB4E,
          0x23BE, 0x2997, 0x2A96, 0x3B4C, 0x584E, 0x87C3, 0xACDF, 0xBDD4, 0xD509, 0xDBCD, 0xEB76,
          0x92D2, 0xEE0B);

  private L025Wave1ScenePolicyRegistryTest() {}

  public static void main(String[] args) {
    verifyTownAllowedWhitelist();
    verifyDungeonOnlyList();
    verifyCheatFrameBlocked();
    verifyUnknownOpcodesFailClosed();
    verifySelectWave1PolicyNullChecks();
    verifyConsistencyWithWireSchemasTsv();
    System.out.println("l025_wave1_scene_policy_registry: all checks passed");
  }

  private static void verifyTownAllowedWhitelist() {
    assertEquals(
        EXPECTED_TOWN_ALLOWED,
        L025Wave1ScenePolicyRegistry.anySceneOpcodes(),
        "ANY whitelist must match exact 17 town/lobby opcodes");
    for (int op : EXPECTED_TOWN_ALLOWED) {
      String hex = hex(op);
      assertEquals(
          ScenePolicy.ANY,
          L025Wave1ScenePolicyRegistry.policyForWave1Opcode(op),
          hex + " policy");
      assertTrue(
          L025Wave1ScenePolicyRegistry.isWave1SceneAllowed(op, true),
          hex + " must be allowed in town");
      assertTrue(
          L025Wave1ScenePolicyRegistry.isWave1SceneAllowed(op, false),
          hex + " must be allowed in dungeon");
      assertTrue(
          L025Wave1ScenePolicyRegistry.isWave1TownAllowed(op),
          hex + " must report town-allowed");
      assertEquals(
          "ANY",
          L025Wave1ScenePolicyRegistry.selectWave1Policy(op, "ANY", "DUNGEON_ONLY"),
          hex + " selectWave1Policy");
    }
  }

  private static void verifyDungeonOnlyList() {
    assertEquals(
        EXPECTED_DUNGEON_ONLY,
        L025Wave1ScenePolicyRegistry.dungeonOnlyOpcodes(),
        "DUNGEON_ONLY list must match exact 22 dungeon-only Wave 1 opcodes");
    for (int op : EXPECTED_DUNGEON_ONLY) {
      String hex = hex(op);
      assertEquals(
          ScenePolicy.DUNGEON_ONLY,
          L025Wave1ScenePolicyRegistry.policyForWave1Opcode(op),
          hex + " policy");
      assertFalse(
          L025Wave1ScenePolicyRegistry.isWave1SceneAllowed(op, true),
          hex + " must be blocked in town");
      assertTrue(
          L025Wave1ScenePolicyRegistry.isWave1SceneAllowed(op, false),
          hex + " must be allowed in dungeon");
      assertFalse(
          L025Wave1ScenePolicyRegistry.isWave1TownAllowed(op),
          hex + " must not report town-allowed");
      assertEquals(
          "DUNGEON_ONLY",
          L025Wave1ScenePolicyRegistry.selectWave1Policy(op, "ANY", "DUNGEON_ONLY"),
          hex + " selectWave1Policy");
    }
  }

  private static void verifyCheatFrameBlocked() {
    int cheatOp = 0x3BCE;
    assertFalse(
        L025Wave1ScenePolicyRegistry.anySceneOpcodes().contains(cheatOp),
        "0x3BCE must never appear in ANY whitelist");
    assertFalse(
        L025Wave1ScenePolicyRegistry.dungeonOnlyOpcodes().contains(cheatOp),
        "0x3BCE must never appear in DUNGEON_ONLY list");
    assertEquals(
        ScenePolicy.DUNGEON_ONLY,
        L025Wave1ScenePolicyRegistry.policyForWave1Opcode(cheatOp),
        "0x3BCE must fail closed to DUNGEON_ONLY");
    assertFalse(
        L025Wave1ScenePolicyRegistry.isWave1SceneAllowed(cheatOp, true),
        "0x3BCE must be rejected in town");
    assertFalse(
        L025Wave1ScenePolicyRegistry.isWave1TownAllowed(cheatOp),
        "0x3BCE must not be town-allowed");
  }

  private static void verifyUnknownOpcodesFailClosed() {
    int[] unknownOpcodes = {0x0000, 0x0001, 0x9999, 0xFFFF, -1, Integer.MIN_VALUE, Integer.MAX_VALUE};
    for (int op : unknownOpcodes) {
      String label = "unknown op " + hex(op);
      assertEquals(
          ScenePolicy.DUNGEON_ONLY,
          L025Wave1ScenePolicyRegistry.policyForWave1Opcode(op),
          label + " policy");
      assertFalse(
          L025Wave1ScenePolicyRegistry.isWave1SceneAllowed(op, true),
          label + " must be rejected in town");
      assertTrue(
          L025Wave1ScenePolicyRegistry.isWave1SceneAllowed(op, false),
          label + " allowed in dungeon under DUNGEON_ONLY");
      assertEquals(
          "DUNGEON_ONLY",
          L025Wave1ScenePolicyRegistry.selectWave1Policy(op, "ANY", "DUNGEON_ONLY"),
          label + " selectWave1Policy");
    }
  }

  private static void verifySelectWave1PolicyNullChecks() {
    expectNullPointer(
        "null anyPolicy",
        () -> L025Wave1ScenePolicyRegistry.selectWave1Policy(0x2438, null, "DUNGEON_ONLY"));
    expectNullPointer(
        "null dungeonOnlyPolicy",
        () -> L025Wave1ScenePolicyRegistry.selectWave1Policy(0x2438, "ANY", null));
  }

  private static void verifyConsistencyWithWireSchemasTsv() {
    Set<Integer> tsvWave1Opcodes = new HashSet<>();
    for (RouteSchema schema : P12BinaryWireCodec.allRoutes().values()) {
      if (schema.wave() == 1) {
        tsvWave1Opcodes.add(schema.c2sOpcode());
      }
    }
    assertTrue(!tsvWave1Opcodes.isEmpty(), "p12_wire_schemas.tsv must contain wave=1 routes");

    Set<Integer> union = new HashSet<>(L025Wave1ScenePolicyRegistry.anySceneOpcodes());
    for (int op : L025Wave1ScenePolicyRegistry.dungeonOnlyOpcodes()) {
      assertTrue(
          union.add(op),
          "ANY and DUNGEON_ONLY sets must be disjoint at " + hex(op));
    }

    assertEquals(
        tsvWave1Opcodes,
        union,
        "Registry ANY U DUNGEON_ONLY must match 100% of wave=1 opcodes in p12_wire_schemas.tsv");

    RouteSchema chaosSelect = P12BinaryWireCodec.route(0x2438);
    assertTrue(chaosSelect != null, "0x2438 must exist in p12_wire_schemas.tsv");
    assertEquals(1, chaosSelect.wave(), "0x2438 wave");
    assertEquals("StageSystem", chaosSelect.systemName(), "0x2438 systemName");
    assertEquals("SelectChaosTowerDifficulty", chaosSelect.c2sMessage(), "0x2438 c2sMessage");
  }

  private static void expectNullPointer(String label, Runnable action) {
    try {
      action.run();
    } catch (NullPointerException expected) {
      return;
    }
    throw new AssertionError(label + " did not throw NullPointerException");
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertFalse(boolean condition, String message) {
    if (condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (expected == null ? actual != null : !expected.equals(actual)) {
      throw new AssertionError(message + ": expected " + expected + ", got " + actual);
    }
  }

  private static String hex(int op) {
    return "0x" + Integer.toHexString(op).toUpperCase();
  }
}
