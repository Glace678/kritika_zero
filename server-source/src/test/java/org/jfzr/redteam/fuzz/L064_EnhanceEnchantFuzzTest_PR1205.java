/* 【模块职责】复现 L064 V6A 未实现背包操作码 fail-open 漏洞并验证 L064_P12EntryGateGuard 全部正反用例。
 * 【上游入口与下游输出】独立临时 SQLite 库驱动 P12InventoryTransformService 与 L064_P12EntryGateGuard，输出 JSON 断言统计。
 * 【线程模型与不变量】每次运行使用独立临时目录并在 finally 彻底清理，不修改或污染任何存量代码与数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改门禁逻辑后以 java -ea org.jfzr.redteam.fuzz.L064_EnhanceEnchantFuzzTest 执行回归。
 */

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L064_P12EntryGateGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L064_EnhanceEnchantFuzzTest_PR1205 {
  private static final int OP_UNSEAL_UNIMPLEMENTED = 0x2ACF;
  private static final int OP_BIND_TYPE_CHANGE_UNIMPLEMENTED = 0x2A78;
  private static final int OP_REQUEST_ENCHANT_UNIMPLEMENTED = 0x9F50;
  private static final int OP_EXTRACT_UNIMPLEMENTED = 0xE040;
  private static final int TEST_CHAR_ID = 6401;

  private static int assertions;

  private L064_EnhanceEnchantFuzzTest_PR1205() {}

  public static void main(String[] args) throws Exception {
    verifyV6AUnimplementedInventoryProbeAndGuard();
    verifyImplementedWhitelistAndOfflineCompat();
    verifyRequireTownAndAliveGuard();
    verifyMaterialExpirationGuard();
    verifyInventorySyncAttachment();
    System.out.println("{\"l064Assertions\":" + assertions + ",\"status\":\"PASS\"}");
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L064_EnhanceEnchantFuzzTest failed: " + label);
    }
  }

  private static void verifyV6AUnimplementedInventoryProbeAndGuard() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l064-v6a-");
    Path dbPath = tempDir.resolve("v6a-probe.db");
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      Session online = makeOnlineSession(TEST_CHAR_ID, channel, true, 100.0);
      Packet probePacket = new Packet(OP_UNSEAL_UNIMPLEMENTED, new byte[0]);

      // V6A live reproduction: unpatched handleInventory returns default Result=0 and writes DB.
      Map<String, Object> rawOverrides = new LinkedHashMap<>();
      boolean handled =
          P12InventoryTransformService.handle(
              stateDao, TEST_CHAR_ID, online, "InventorySystem", probePacket, rawOverrides);
      check(handled, "V6A probe dispatched by P12InventoryTransformService");
      int baselineResult = ((Number) rawOverrides.getOrDefault("Result", 0)).intValue();
      check(baselineResult == 0, "V6A baseline reproduces fail-open Result=0 on 0x2ACF");
      int baselineLevel = queryProgressionLevel(db, TEST_CHAR_ID, "inventory_op_2acf");
      check(baselineLevel == 1, "V6A baseline writes inventory_op_2acf into p12_progression_state");

      // Guard capsule verification: 1-line gate intercepts 0x2ACF with Result=1 and zero DB writes.
      Map<String, Object> guardedOverrides = new LinkedHashMap<>();
      boolean rejected =
          L064_P12EntryGateGuard.rejectUnimplementedOnlineInventoryOp(
              online, OP_UNSEAL_UNIMPLEMENTED, guardedOverrides);
      check(rejected, "guard rejects online unimplemented 0x2ACF");
      check(
          Integer.valueOf(1).equals(guardedOverrides.get("Result")),
          "guard forces Result=1 on online 0x2ACF");
      int levelAfterGuard = queryProgressionLevel(db, TEST_CHAR_ID, "inventory_op_2acf");
      check(
          levelAfterGuard == baselineLevel,
          "guard prevents additional p12_progression_state writes");

      // Verify other unimplemented InventorySystem opcodes are also 100% rejected.
      int[] otherUnimplemented = {
        OP_BIND_TYPE_CHANGE_UNIMPLEMENTED,
        OP_REQUEST_ENCHANT_UNIMPLEMENTED,
        OP_EXTRACT_UNIMPLEMENTED,
        0xFFFF
      };
      for (int op : otherUnimplemented) {
        Map<String, Object> ov = new LinkedHashMap<>();
        check(
            L064_P12EntryGateGuard.rejectUnimplementedOnlineInventoryOp(online, op, ov),
            "guard rejects online unimplemented op 0x" + Integer.toHexString(op));
        check(
            Integer.valueOf(1).equals(ov.get("Result")),
            "guard writes Result=1 for op 0x" + Integer.toHexString(op));
      }
    } finally {
      channel.finishAndReleaseAll();
      deleteRecursively(tempDir);
    }
  }

  private static void verifyImplementedWhitelistAndOfflineCompat() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session online = makeOnlineSession(TEST_CHAR_ID, channel, true, 100.0);
      int[] implementedOps = {
        P12InventoryTransformService.OP_AVATAR_QUICKSLOT_LIST,
        P12InventoryTransformService.OP_SUMMON_NPC_PREPARE,
        P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
        P12InventoryTransformService.OP_INCREASE_BASE_STATUS,
        P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
        P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM,
        P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT,
        P12InventoryTransformService.OP_PLAY_MINI_SLOT_GAME,
        P12InventoryTransformService.OP_ANSWER_QUIZ,
        P12InventoryTransformService.OP_REQUEST_RENAME,
        P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT,
        P12InventoryTransformService.OP_OPEN_QUIZ_BOX,
        P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
        P12InventoryTransformService.OP_SET_AUTO_PET_FOOD,
        P12InventoryTransformService.OP_OTHER_PLAYER_DETAIL,
        P12InventoryTransformService.OP_SEND_PARCEL_BOX,
        P12InventoryTransformService.OP_EXP_SUPPORT_ITEM,
        P12InventoryTransformService.OP_CHANGE_BASE_STATUS,
        P12InventoryTransformService.OP_CHANGE_EQUIP_NAME
      };
      for (int op : implementedOps) {
        Map<String, Object> ov = new LinkedHashMap<>();
        check(
            !L064_P12EntryGateGuard.rejectUnimplementedOnlineInventoryOp(online, op, ov),
            "implemented op 0x" + Integer.toHexString(op) + " is whitelisted");
        check(ov.isEmpty(), "whitelisted op 0x" + Integer.toHexString(op) + " leaves overrides untouched");
      }

      // Stage.GAME without channel and channel without Stage.GAME both count as online.
      Session stageOnlyOnline = new Session("stage-only", null, Stage.GAME);
      Map<String, Object> stageOv = new LinkedHashMap<>();
      check(
          L064_P12EntryGateGuard.rejectUnimplementedOnlineInventoryOp(
              stageOnlyOnline, OP_UNSEAL_UNIMPLEMENTED, stageOv)
              && Integer.valueOf(1).equals(stageOv.get("Result")),
          "Stage.GAME session without channel is rejected on 0x2ACF");

      Session channelOnlyOnline = new Session("channel-only", channel, null);
      Map<String, Object> chanOv = new LinkedHashMap<>();
      check(
          L064_P12EntryGateGuard.rejectUnimplementedOnlineInventoryOp(
              channelOnlyOnline, OP_UNSEAL_UNIMPLEMENTED, chanOv)
              && Integer.valueOf(1).equals(chanOv.get("Result")),
          "Channel session without Stage.GAME is rejected on 0x2ACF");

      // Null session fails closed.
      Map<String, Object> nullOv = new LinkedHashMap<>();
      check(
          L064_P12EntryGateGuard.rejectUnimplementedOnlineInventoryOp(
              null, OP_UNSEAL_UNIMPLEMENTED, nullOv)
              && Integer.valueOf(1).equals(nullOv.get("Result")),
          "null session fails closed on unimplemented 0x2ACF");

      // Offline regression session (null channel, null stage) is NOT blocked.
      Session offline = makeOfflineSession(TEST_CHAR_ID);
      Map<String, Object> offlineOv = new LinkedHashMap<>();
      check(
          !L064_P12EntryGateGuard.rejectUnimplementedOnlineInventoryOp(
              offline, OP_UNSEAL_UNIMPLEMENTED, offlineOv),
          "offline session is not blocked on unimplemented op");
      check(offlineOv.isEmpty(), "offline session overrides remain untouched");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyRequireTownAndAliveGuard() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      // Positive: online town + alive.
      Session townAlive = makeOnlineSession(TEST_CHAR_ID, channel, true, 120.5);
      check(L064_P12EntryGateGuard.requireTownAndAlive(townAlive), "online town+alive allowed");

      // Negative: in dungeon (villageEntry == false) while alive.
      Session dungeonAlive = makeOnlineSession(TEST_CHAR_ID, channel, false, 120.5);
      check(!L064_P12EntryGateGuard.requireTownAndAlive(dungeonAlive), "dungeon session rejected");

      // Negative: in town but dead (hp == 0.0 / negative / NaN / Infinity).
      Session townDeadZero = makeOnlineSession(TEST_CHAR_ID, channel, true, 0.0);
      check(!L064_P12EntryGateGuard.requireTownAndAlive(townDeadZero), "hp=0 rejected");

      Session townDeadNeg = makeOnlineSession(TEST_CHAR_ID, channel, true, -1.0);
      check(!L064_P12EntryGateGuard.requireTownAndAlive(townDeadNeg), "hp=-1 rejected");

      Session townNan = makeOnlineSession(TEST_CHAR_ID, channel, true, Double.NaN);
      check(!L064_P12EntryGateGuard.requireTownAndAlive(townNan), "hp=NaN rejected");

      Session townInf = makeOnlineSession(TEST_CHAR_ID, channel, true, Double.POSITIVE_INFINITY);
      check(!L064_P12EntryGateGuard.requireTownAndAlive(townInf), "hp=+Inf rejected");

      // Negative: dead in dungeon.
      Session dungeonDead = makeOnlineSession(TEST_CHAR_ID, channel, false, 0.0);
      check(!L064_P12EntryGateGuard.requireTownAndAlive(dungeonDead), "dungeon+dead rejected");

      // Negative: Stage.GAME without channel still enforces town+alive.
      Session stageOnlyDungeon = new Session("stage-dungeon", null, Stage.GAME);
      stageOnlyDungeon.characterId(TEST_CHAR_ID);
      stageOnlyDungeon.villageEntry(false);
      stageOnlyDungeon.combatPlayerHp(50.0);
      check(
          !L064_P12EntryGateGuard.requireTownAndAlive(stageOnlyDungeon),
          "Stage.GAME dungeon session without channel rejected");

      // Negative: null session rejected.
      check(!L064_P12EntryGateGuard.requireTownAndAlive(null), "null session rejected");

      // Positive: offline regression session (null channel, null stage, default village=false, hp=-1).
      Session offline = makeOfflineSession(TEST_CHAR_ID);
      check(
          L064_P12EntryGateGuard.requireTownAndAlive(offline),
          "offline regression session allowed without false positive");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyMaterialExpirationGuard() {
    Instant now = Instant.parse("2026-12-30T12:00:00Z");

    // Permanent (null / empty / whitespace) -> not expired.
    check(!L064_P12EntryGateGuard.isMaterialExpired(null, now), "null expire_time is permanent");
    check(!L064_P12EntryGateGuard.isMaterialExpired("", now), "empty expire_time is permanent");
    check(!L064_P12EntryGateGuard.isMaterialExpired("   ", now), "blank expire_time is permanent");

    // Future timestamps -> not expired.
    check(
        !L064_P12EntryGateGuard.isMaterialExpired("2026-12-30T12:00:01Z", now),
        "future ISO instant not expired");
    check(
        !L064_P12EntryGateGuard.isMaterialExpired("2026-12-30 12:05:00", now),
        "future SQLite datetime not expired");
    check(
        !L064_P12EntryGateGuard.isMaterialExpired("2026-12-30T20:05:00+08:00", now),
        "future offset datetime not expired");
    check(
        !L064_P12EntryGateGuard.isMaterialExpired("2026-12-31", now),
        "future date not expired");

    // Past & exact boundary timestamps -> expired.
    check(
        L064_P12EntryGateGuard.isMaterialExpired("2026-12-30T11:59:59Z", now),
        "past ISO instant expired");
    check(
        L064_P12EntryGateGuard.isMaterialExpired("2026-12-30 11:59:59", now),
        "past SQLite datetime expired");
    check(
        L064_P12EntryGateGuard.isMaterialExpired("2026-12-30T12:00:00Z", now),
        "exact boundary expire_time == now treated as expired");
    check(
        L064_P12EntryGateGuard.isMaterialExpired("2026-12-30 12:00:00.000", now),
        "exact SQLite boundary treated as expired");

    // Malformed non-blank timestamp -> fail-closed expired.
    check(
        L064_P12EntryGateGuard.isMaterialExpired("not-a-timestamp", now),
        "malformed expire_time fails closed as expired");
    check(
        L064_P12EntryGateGuard.isMaterialExpired("2026-99-99 99:99:99", now),
        "invalid calendar date fails closed as expired");
  }

  private static void verifyInventorySyncAttachment() {
    Map<String, Object> overrides = new LinkedHashMap<>();
    L064_P12EntryGateGuard.attachInventorySyncIfPresent(overrides, List.of());
    check(
        !overrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "empty slot list does not set STOCK_INVENTORY_SYNC_KEY");

    P12StockSaveBridge.InventorySlotSync slot1 = new P12StockSaveBridge.InventorySlotSync(1, 3, 0);
    P12StockSaveBridge.InventorySlotSync slot2 = new P12StockSaveBridge.InventorySlotSync(1, 4, 0);
    L064_P12EntryGateGuard.attachInventorySyncIfPresent(overrides, List.of(slot1));
    L064_P12EntryGateGuard.attachInventorySyncIfPresent(overrides, List.of(slot2));
    Object synced = overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
    check(
        synced instanceof List<?> list && list.equals(List.of(slot1, slot2)),
        "attachInventorySyncIfPresent merges slot updates cleanly");
  }

  private static Session makeOnlineSession(
      int charId, EmbeddedChannel channel, boolean inTown, double hp) {
    Session session = new Session("l064-online-" + charId, channel, Stage.GAME);
    session.characterId(charId);
    session.account("L064Probe");
    session.villageEntry(inTown);
    session.combatPlayerHp(hp);
    return session;
  }

  private static Session makeOfflineSession(int charId) {
    Session session = new Session("l064-offline-" + charId, null, null);
    session.characterId(charId);
    session.account("L064Offline");
    return session;
  }

  private static int queryProgressionLevel(Database db, int charId, String key) throws Exception {
    String sql =
        "SELECT level_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void deleteRecursively(Path dir) throws IOException {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  path.toFile().deleteOnExit();
                }
              });
    }
  }
}
