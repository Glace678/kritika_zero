// 【模块职责】观战态只读写操作隔离闸门，拦截攻击/施法/拾取/开箱/移动/传送门/复活/结算等写报文。
// 【上游入口与下游输出】GameHandler 分派前置钩子调用；命中观战态写包时硬拒并上报 L002FairPlayBridge_PR997。
// 【线程模型与不变量】无锁 O(1) 位图查询（65536 槽位）；仅拦截处于观战态的会话，不影响正常玩家写路径。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增副本或战斗写操作码时同步加入 BLOCKED_WRITE_OPCODES 并复跑 L002WatchModeIsolationTest。

package org.jfzr.expansion.l002;

import org.jfzr.data.Database;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;

public final class L002SpectatorWriteGuard {
  private static final int OPCODE_SPACE = 1 << 16;

  // 1. Attack / hit / combat report opcodes
  public static final int OP_REQUEST_PROJECTILE_HIT = 42680;
  public static final int OP_COMBAT_REPORT_04B1 = 0x04B1;
  public static final int OP_COMBAT_REPORT_2F74 = 0x2F74;
  public static final int OP_COMBAT_REPORT_493E = 0x493E;
  public static final int OP_COMBAT_REPORT_8FBC = 0x8FBC;
  public static final int OP_COMBAT_PRESENTATION_BF6A = 0xBF6A;
  public static final int OP_SKILL_ACTION_SYNC = 16108;
  public static final int OP_START_STATUS_DELTA = 29041;
  public static final int OP_CHANGE_STATUS = 2522;

  // 2. Skill cast opcodes
  public static final int OP_USE_SKILL = 43422;
  public static final int OP_CHARACTER_SKILL_FEDA = 0xFEDA;
  public static final int OP_CHARACTER_SKILL_F8F0 = 0xF8F0;
  public static final int OP_CHARACTER_SKILL_F395 = 0xF395;

  // 3. Loot pickup opcode
  public static final int OP_INVENTORY_PICKUP = 0x825B;

  // 4. Open box / package / reward / consumable / inventory mutation opcodes
  public static final int OP_INVENTORY_PACKAGE = 0xB11E;
  public static final int OP_STAGE_REWARD = 0x1B1D;
  public static final int OP_CHARACTER_CONSUMABLE = 0xBBC1;
  public static final int OP_INVENTORY_MOVE = 0x0C66;
  public static final int OP_INVENTORY_CHANGE_C89D = 0xC89D;
  public static final int OP_INVENTORY_CHANGE_E4DA = 0xE4DA;

  // 5. Movement / AOI sync opcodes
  public static final int OP_AOI_POSITION_SYNC = 0x66DC;
  public static final int OP_AOI_ACTION_SYNC = 0xA8B2;
  public static final int OP_AOI_DIRECTION_SYNC = 0x1379;

  // 6. Warp gate / portal / sector / wave / enter opcodes
  public static final int OP_STAGE_WARP = 0x65D5;
  public static final int OP_STAGE_GATE = 0x75AA;
  public static final int OP_STAGE_SECTOR = 0xD753;
  public static final int OP_STAGE_WAVE = 0x59CB;
  public static final int OP_STAGE_DESTROY = 0x8C56;
  public static final int OP_STAGE_TOWER = 0x82C2;
  public static final int OP_STAGE_ENTER = 26606;
  public static final int OP_STAGE_ENTER_MID = 53775;

  // 7. Revive opcode
  public static final int OP_COMBAT_REVIVE = 0xBF61;

  // 8. Stage clear / settlement opcode
  public static final int OP_STAGE_CLEAR = 15295;

  private static final int[] BLOCKED_WRITE_OPCODES = {
    OP_REQUEST_PROJECTILE_HIT, OP_COMBAT_REPORT_04B1, OP_COMBAT_REPORT_2F74,
    OP_COMBAT_REPORT_493E, OP_COMBAT_REPORT_8FBC, OP_COMBAT_PRESENTATION_BF6A,
    OP_SKILL_ACTION_SYNC, OP_START_STATUS_DELTA, OP_CHANGE_STATUS,
    OP_USE_SKILL, OP_CHARACTER_SKILL_FEDA, OP_CHARACTER_SKILL_F8F0, OP_CHARACTER_SKILL_F395,
    OP_INVENTORY_PICKUP, OP_INVENTORY_PACKAGE, OP_STAGE_REWARD, OP_CHARACTER_CONSUMABLE,
    OP_INVENTORY_MOVE, OP_INVENTORY_CHANGE_C89D, OP_INVENTORY_CHANGE_E4DA,
    OP_AOI_POSITION_SYNC, OP_AOI_ACTION_SYNC, OP_AOI_DIRECTION_SYNC,
    OP_STAGE_WARP, OP_STAGE_GATE, OP_STAGE_SECTOR, OP_STAGE_WAVE,
    OP_STAGE_DESTROY, OP_STAGE_TOWER, OP_STAGE_ENTER, OP_STAGE_ENTER_MID,
    OP_COMBAT_REVIVE, OP_STAGE_CLEAR,
    2408, 26505, 55910, 46357, 55286, 13521, 23207, 47072, 63800, 56416,
    3165, 27871, 60248, 42293, 27432, 59922,
    1345, 5544, 30711, 61218, 64824, 48911, 4372, 32596
  };

  private static final boolean[] BLOCKED_TABLE = buildBlockedTable();

  private L002SpectatorWriteGuard() {}

  public static boolean isBlockedWriteOpcode(int opcode) {
    return opcode >= 0 && opcode < OPCODE_SPACE && BLOCKED_TABLE[opcode];
  }

  /**
   * Returns true if the session is in read-only watch mode and the opcode is a blocked write op.
   * When rejected, reports a FairPlay violation and enforces high-risk disconnect.
   */
  public static boolean rejectIfSpectating(Session session, int opcode, Database db) {
    return rejectIfSpectating(L002WatchModeRegistry.shared(), session, opcode, db, null);
  }

  public static boolean rejectIfSpectating(
      L002WatchModeRegistry registry, Session session, int opcode, Database db) {
    return rejectIfSpectating(registry, session, opcode, db, null);
  }

  public static boolean rejectIfSpectating(
      L002WatchModeRegistry registry,
      Session session,
      int opcode,
      Database db,
      SessionManager sessions) {
    if (registry == null || session == null || !isBlockedWriteOpcode(opcode)) {
      return false;
    }
    if (!registry.isSpectating(session)) {
      return false;
    }
    L002FairPlayBridge_PR997.recordSpectatorWriteViolation(db, sessions, registry, session, opcode);
    return true;
  }

  /**
   * Pre-dispatch hook for GameHandler: returns true if dispatch may continue, false if blocked.
   */
  public static boolean beforeDispatch(Session session, Packet packet, Database db) {
    return beforeDispatch(L002WatchModeRegistry.shared(), session, packet, db, null);
  }

  public static boolean beforeDispatch(
      L002WatchModeRegistry registry, Session session, Packet packet, Database db) {
    return beforeDispatch(registry, session, packet, db, null);
  }

  public static boolean beforeDispatch(
      L002WatchModeRegistry registry,
      Session session,
      Packet packet,
      Database db,
      SessionManager sessions) {
    if (packet == null) {
      return true;
    }
    return !rejectIfSpectating(registry, session, packet.opcode(), db, sessions);
  }

  private static boolean[] buildBlockedTable() {
    boolean[] table = new boolean[OPCODE_SPACE];
    for (int opcode : BLOCKED_WRITE_OPCODES) {
      if (opcode >= 0 && opcode < OPCODE_SPACE) {
        table[opcode] = true;
      }
    }
    return table;
  }
}
