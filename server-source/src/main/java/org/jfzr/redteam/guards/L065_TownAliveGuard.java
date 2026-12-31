/* 【模块职责】提供在线城镇存活状态守卫胶囊，统一拦截副本态与死亡态下的宝石、星刻及印记变换操作。
 * 【上游入口与下游输出】供 P12InventoryTransformService 与 Phase8GameplayRouter 单行接线调用；读取 Session 状态返回放行或拒绝。
 * 【线程模型与不变量】无状态纯函数式守卫，线程安全；空会话 fail-closed，离线测试会话（channel==null）保持兼容放行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更校验条件或受保护 opcode 集合后，运行 JewelImprintCraftFuzzTest 与既有宝石/星刻/印记回归。
 */

package org.jfzr.redteam.guards;

import org.jfzr.session.Session;

/**
 * 零冲突在线城镇存活状态守卫胶囊（L065）。
 *
 * <p>对齐 {@code P12InventoryTransformService.isOnlineTownAlive} 的安全语义：对真实在线会话（{@code
 * session.channel() != null}）强制要求角色已进入城镇（{@code villageEntry()}）、已绑定有效角色
 * （{@code characterId() > 0}）且处于存活状态（{@code combatPlayerHp() > 0.0}）；对 {@code channel == null}
 * 的离线回归夹具保持兼容放行。
 */
public final class L065_TownAliveGuard {
  public static final int OP_MAKE_JEWEL_SOCKET = 0x0459;
  public static final int OP_UPGRADE_JEWEL_SOCKET = 0x8CA4;
  public static final int OP_INSERT_JEWEL_ITEM = 0xF1D8;
  public static final int OP_STAR_ENGRAVE_PIECE = 0x1BF1;
  public static final int OP_STAR_ENGRAVE_LEVELUP = 0xD7DA;

  public static final int OP_IMP_EQUIP_C2S = 0x2D1E;
  public static final int OP_IMP_UNEQUIP_C2S = 0xD823;
  public static final int OP_IMP_COMPOSE_C2S = 0xDE4F;
  public static final int OP_IMP_DISASM_C2S = 0x1C9A;

  private L065_TownAliveGuard() {}

  /**
   * 校验会话是否满足在线城镇存活条件，或属于离线测试会话。
   *
   * @param session 当前请求关联的会话对象
   * @return 真实在线会话处于城镇存活态，或离线测试会话（{@code channel == null}）时返回 {@code true}；其余情况返回
   *     {@code false}
   */
  public static boolean isOnlineTownAliveOrOfflineTest(Session session) {
    if (session == null) {
      return false;
    }
    if (session.channel() == null) {
      return true;
    }
    double hp = session.combatPlayerHp();
    return session.villageEntry()
        && session.characterId() > 0
        && Double.isFinite(hp)
        && hp > 0.0;
  }

  /** 判断是否为 P12 宝石打孔/升孔/镶嵌与星刻碎片/升级的 5 个受保护入口。 */
  public static boolean isP12TownTransformOpcode(int opcode) {
    return opcode == OP_MAKE_JEWEL_SOCKET
        || opcode == OP_UPGRADE_JEWEL_SOCKET
        || opcode == OP_INSERT_JEWEL_ITEM
        || opcode == OP_STAR_ENGRAVE_PIECE
        || opcode == OP_STAR_ENGRAVE_LEVELUP;
  }

  /** 判断是否为 Phase 8 印记穿戴/卸下/合成/分解的 4 个受保护入口。 */
  public static boolean isPhase8ImprintingOpcode(int opcode) {
    return opcode == OP_IMP_EQUIP_C2S
        || opcode == OP_IMP_UNEQUIP_C2S
        || opcode == OP_IMP_COMPOSE_C2S
        || opcode == OP_IMP_DISASM_C2S;
  }

  /** 判断给定 opcode 是否属于 L065 守卫覆盖的 9 个城镇操作入口。 */
  public static boolean requiresTownAliveGuard(int opcode) {
    return isP12TownTransformOpcode(opcode) || isPhase8ImprintingOpcode(opcode);
  }

  /** 对受保护 opcode 执行统一城镇存活守卫；非目标 opcode 不受本守卫拦截。 */
  public static boolean allowProtectedOpcode(Session session, int opcode) {
    if (!requiresTownAliveGuard(opcode)) {
      return true;
    }
    return isOnlineTownAliveOrOfflineTest(session);
  }
}
