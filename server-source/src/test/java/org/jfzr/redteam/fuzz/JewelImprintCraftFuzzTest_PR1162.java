/* 【模块职责】验证 L065_TownAliveGuard 在在线副本态、死亡态、城镇存活态与离线测试态下对 9 个宝石/星刻/印记入口的拦截与放行。
 * 【上游入口与下游输出】独立 main 入口驱动 Netty EmbeddedChannel 在线会话与离线会话夹具，输出断言统计并在异常时抛 AssertionError。
 * 【线程模型与不变量】单线程隔离执行，不在仓库或数据库写盘；所有 EmbeddedChannel 在 finally 块显式释放。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整守卫规则或受保护 opcode 列表后，使用 javac --release 21 编译并以 java -ea 运行本靶场。
 */

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.Random;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.redteam.guards.L065_TownAliveGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class JewelImprintCraftFuzzTest_PR1162 {
  private static final int[] PROTECTED_OPCODES = {
    P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
    P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
    P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
    P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
    P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
    L065_TownAliveGuard.OP_IMP_EQUIP_C2S,
    L065_TownAliveGuard.OP_IMP_UNEQUIP_C2S,
    L065_TownAliveGuard.OP_IMP_COMPOSE_C2S,
    L065_TownAliveGuard.OP_IMP_DISASM_C2S
  };

  private static final int OP_DEADLY_SKILL_MODE = 0x4DF6;
  private static final int OP_RIDE_VEHICLE = 0x1089;
  private static int assertions;

  private JewelImprintCraftFuzzTest_PR1162() {}

  public static void main(String[] args) {
    verifyProtectedOpcodeClassification();
    verifyOnlineDungeonStateBlocked();
    verifyOnlineDeadStateBlocked();
    verifyOnlineInvalidCharacterAndNullSessionBlocked();
    verifyOnlineTownAliveAllowed();
    verifyOfflineTestSessionCompatibility();
    verifyNonTargetOpcodesUntouched();
    verifyDeterministicFuzzMatrix();
    System.out.println("PASS JewelImprintCraftFuzzTest assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("JewelImprintCraftFuzzTest 断言失败: " + message);
    }
  }

  private static Session makeOnlineSession(
      EmbeddedChannel channel, int characterId, boolean inVillage, double hp) {
    Session session = new Session("l065-online-" + characterId, channel, Stage.GAME);
    session.characterId(characterId);
    session.villageEntry(inVillage);
    session.combatPlayerHp(hp);
    return session;
  }

  private static Session makeOfflineSession(int characterId, boolean inVillage, double hp) {
    Session session = new Session("l065-offline-" + characterId, null, null);
    session.characterId(characterId);
    session.villageEntry(inVillage);
    session.combatPlayerHp(hp);
    return session;
  }

  private static void verifyProtectedOpcodeClassification() {
    check(PROTECTED_OPCODES.length == 9, "受保护 opcode 总数必须为 9");
    for (int opcode : PROTECTED_OPCODES) {
      check(
          L065_TownAliveGuard.requiresTownAliveGuard(opcode),
          "opcode 0x" + Integer.toHexString(opcode) + " 必须纳入城镇存活守卫");
    }
    check(
        L065_TownAliveGuard.isP12TownTransformOpcode(0x0459)
            && L065_TownAliveGuard.isP12TownTransformOpcode(0x8CA4)
            && L065_TownAliveGuard.isP12TownTransformOpcode(0xF1D8)
            && L065_TownAliveGuard.isP12TownTransformOpcode(0x1BF1)
            && L065_TownAliveGuard.isP12TownTransformOpcode(0xD7DA),
        "5 个 P12 宝石/星刻入口分类正确");
    check(
        L065_TownAliveGuard.isPhase8ImprintingOpcode(0x2D1E)
            && L065_TownAliveGuard.isPhase8ImprintingOpcode(0xD823)
            && L065_TownAliveGuard.isPhase8ImprintingOpcode(0xDE4F)
            && L065_TownAliveGuard.isPhase8ImprintingOpcode(0x1C9A),
        "4 个 Phase 8 印记入口分类正确");
  }

  private static void verifyOnlineDungeonStateBlocked() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session dungeonAlive = makeOnlineSession(channel, 1001, false, 100.0);
      check(
          !L065_TownAliveGuard.isOnlineTownAliveOrOfflineTest(dungeonAlive),
          "在线副本态（villageEntry=false）必须被守卫拦截");
      for (int opcode : PROTECTED_OPCODES) {
        check(
            !L065_TownAliveGuard.allowProtectedOpcode(dungeonAlive, opcode),
            "在线副本态必须拦截 0x" + Integer.toHexString(opcode));
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyOnlineDeadStateBlocked() {
    double[] invalidHpValues = {0.0, -1.0, -0.01, Double.NaN, Double.POSITIVE_INFINITY};
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      for (double hp : invalidHpValues) {
        Session deadInTown = makeOnlineSession(channel, 1002, true, hp);
        check(
            !L065_TownAliveGuard.isOnlineTownAliveOrOfflineTest(deadInTown),
            "在线死亡/非法血量态（hp=" + hp + "）必须被守卫拦截");
        for (int opcode : PROTECTED_OPCODES) {
          check(
              !L065_TownAliveGuard.allowProtectedOpcode(deadInTown, opcode),
              "在线死亡态（hp=" + hp + "）必须拦截 0x" + Integer.toHexString(opcode));
        }
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyOnlineInvalidCharacterAndNullSessionBlocked() {
    check(!L065_TownAliveGuard.isOnlineTownAliveOrOfflineTest(null), "空会话必须 fail-closed");
    for (int opcode : PROTECTED_OPCODES) {
      check(
          !L065_TownAliveGuard.allowProtectedOpcode(null, opcode),
          "空会话必须拦截 0x" + Integer.toHexString(opcode));
    }

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      int[] invalidCharIds = {-1, 0};
      for (int charId : invalidCharIds) {
        Session unbound = makeOnlineSession(channel, charId, true, 100.0);
        check(
            !L065_TownAliveGuard.isOnlineTownAliveOrOfflineTest(unbound),
            "在线未绑定有效角色（characterId=" + charId + "）必须拦截");
        for (int opcode : PROTECTED_OPCODES) {
          check(
              !L065_TownAliveGuard.allowProtectedOpcode(unbound, opcode),
              "未选角在线会话必须拦截 0x" + Integer.toHexString(opcode));
        }
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyOnlineTownAliveAllowed() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      double[] aliveHpValues = {0.01, 1.0, 100.0, 99999.5};
      for (double hp : aliveHpValues) {
        Session townAlive = makeOnlineSession(channel, 2001, true, hp);
        check(
            L065_TownAliveGuard.isOnlineTownAliveOrOfflineTest(townAlive),
            "在线城镇存活态（hp=" + hp + "）必须放行");
        for (int opcode : PROTECTED_OPCODES) {
          check(
              L065_TownAliveGuard.allowProtectedOpcode(townAlive, opcode),
              "在线城镇存活态（hp=" + hp + "）必须放行 0x" + Integer.toHexString(opcode));
        }
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyOfflineTestSessionCompatibility() {
    Session offlineDungeonDead = makeOfflineSession(3001, false, 0.0);
    Session offlineDefaultHp = makeOfflineSession(3002, false, -1.0);
    Session offlineNoChar = makeOfflineSession(-1, false, -1.0);
    Session[] offlineFixtures = {offlineDungeonDead, offlineDefaultHp, offlineNoChar};
    for (Session fixture : offlineFixtures) {
      check(
          L065_TownAliveGuard.isOnlineTownAliveOrOfflineTest(fixture),
          "离线测试夹具（channel==null）必须保持兼容放行");
      for (int opcode : PROTECTED_OPCODES) {
        check(
            L065_TownAliveGuard.allowProtectedOpcode(fixture, opcode),
            "离线测试夹具必须放行 0x" + Integer.toHexString(opcode));
      }
    }
  }

  private static void verifyNonTargetOpcodesUntouched() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session dungeonDead = makeOnlineSession(channel, 4001, false, 0.0);
      check(
          !L065_TownAliveGuard.requiresTownAliveGuard(OP_DEADLY_SKILL_MODE),
          "战斗觉醒切换 0x4DF6 不属于城镇变换守卫集合");
      check(
          !L065_TownAliveGuard.requiresTownAliveGuard(OP_RIDE_VEHICLE),
          "坐骑切换 0x1089 不属于 L065 守卫集合");
      check(
          L065_TownAliveGuard.allowProtectedOpcode(dungeonDead, OP_DEADLY_SKILL_MODE),
          "非目标 opcode 0x4DF6 不应被 L065 守卫误拦截");
      check(
          L065_TownAliveGuard.allowProtectedOpcode(dungeonDead, OP_RIDE_VEHICLE),
          "非目标 opcode 0x1089 不应被 L065 守卫误拦截");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyDeterministicFuzzMatrix() {
    Random random = new Random(0x0065_0650L);
    double[] hpPool = {-100.0, -1.0, 0.0, Double.NaN, Double.POSITIVE_INFINITY, 0.5, 100.0};
    int[] charPool = {-1, 0, 1, 501, 9001};
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      for (int i = 0; i < 256; i++) {
        boolean online = random.nextBoolean();
        boolean inVillage = random.nextBoolean();
        int charId = charPool[random.nextInt(charPool.length)];
        double hp = hpPool[random.nextInt(hpPool.length)];
        int opcode = PROTECTED_OPCODES[random.nextInt(PROTECTED_OPCODES.length)];

        Session session =
            online
                ? makeOnlineSession(channel, charId, inVillage, hp)
                : makeOfflineSession(charId, inVillage, hp);
        boolean expected = !online || (inVillage && charId > 0 && Double.isFinite(hp) && hp > 0.0);
        boolean actual = L065_TownAliveGuard.allowProtectedOpcode(session, opcode);
        check(
            actual == expected,
            "模糊用例 #" + i + " op=0x" + Integer.toHexString(opcode) + " 预期=" + expected);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }
}
