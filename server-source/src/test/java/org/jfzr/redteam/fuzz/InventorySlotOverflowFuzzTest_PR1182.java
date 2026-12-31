/* 【模块职责】对 P12 背包系统 8 个未实现兜底操作码执行空包与畸形字节模糊回归，验证 L062 守卫零落库拦截。
 * 【上游入口与下游输出】独立 main 入口构建临时 SQLite 与 EmbeddedChannel，调用 L062_P12InventoryFallbackGuard 并核验 p12_progression_state。
 * 【线程模型与不变量】主线程同步执行并独占 /tmp 临时库，退出前关闭通道、数据库并清理 WAL/SHM 文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增未实现背包操作码时同步补充 UNIMPLEMENTED_INVENTORY_OPCODES 并复跑本测试。
 */

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.redteam.guards.L062_P12InventoryFallbackGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Fuzz and regression suite for L062 {@code P12InventoryTransformService#handleInventory}
 * unimplemented fallback guard.
 */
public final class InventorySlotOverflowFuzzTest_PR1182 {
  private static final int OP_ITEM_LOCK_STATE = 0x3213;
  private static final int[] UNIMPLEMENTED_INVENTORY_OPCODES = {
    0x2A78, 0x2ACF, OP_ITEM_LOCK_STATE, 0x4218, 0xA53E, 0xA970, 0xB185, 0xE040
  };
  private static int assertions;

  private InventorySlotOverflowFuzzTest_PR1182() {}

  public static void main(String[] args) throws Exception {
    Path dbPath = Files.createTempFile("l062-inventory-fallback-fuzz-", ".db");
    EmbeddedChannel onlineChannel = new EmbeddedChannel();
    try (Database database = new Database(dbPath.toString())) {
      P12WaveStateDao stateDao = new P12WaveStateDao(database);
      try (Connection connection = database.open()) {
        stateDao.ensureSchema(connection);
      }
      verifyUnimplementedFallbackFuzzBlocked(stateDao, onlineChannel);
      verifyOfflineScriptReplayRemainsAllowed(stateDao);
    } finally {
      onlineChannel.finishAndReleaseAll();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    }
    System.out.println("InventorySlotOverflowFuzzTest PASS (assertions=" + assertions + ")");
  }

  private static void verifyUnimplementedFallbackFuzzBlocked(
      P12WaveStateDao stateDao, EmbeddedChannel onlineChannel) {
    Session onlineSession = new Session("l062-online", onlineChannel, Stage.GAME);
    onlineSession.characterId(7001);
    Session offlineNoChar = new Session("l062-offline-nochar", null, Stage.GAME);
    offlineNoChar.characterId(0);

    byte[][] fuzzPayloads = buildFuzzPayloads();
    for (int opcode : UNIMPLEMENTED_INVENTORY_OPCODES) {
      P12BinaryWireCodec.RouteSchema route = P12BinaryWireCodec.route(opcode);
      check(route != null, "route schema must exist for 0x" + Integer.toHexString(opcode));
      for (byte[] payload : fuzzPayloads) {
        Packet packet = new Packet(opcode, payload);
        assertBlockedAndEncoded(stateDao, null, 0, packet, route);
        assertBlockedAndEncoded(stateDao, onlineSession, 7001, packet, route);
        assertBlockedAndEncoded(stateDao, offlineNoChar, 0, packet, route);
        assertBlockedAndEncoded(stateDao, offlineNoChar, -1, packet, route);
      }
    }
    int progressionRows = countProgressionRows(stateDao);
    check(progressionRows == 0, "p12_progression_state rows must be 0, got " + progressionRows);
  }

  private static void assertBlockedAndEncoded(
      P12WaveStateDao stateDao,
      Session session,
      int characterId,
      Packet packet,
      P12BinaryWireCodec.RouteSchema route) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    int opcode = packet.opcode();
    boolean blocked =
        L062_P12InventoryFallbackGuard.rejectUnimplementedOnlineFallback(
            session, characterId, opcode, overrides);
    if (!blocked) {
      stateDao.incrementProgressionLevel(
          characterId, "inventory_op_" + Integer.toHexString(opcode), "OK", 1);
    }
    check(blocked, "guard must block opcode 0x" + Integer.toHexString(opcode));
    check(
        Integer.valueOf(1).equals(overrides.get("Result")),
        "Result must be 1 for opcode 0x" + Integer.toHexString(opcode));

    boolean suppressed =
        Boolean.TRUE.equals(
            overrides.get(L062_P12InventoryFallbackGuard.SUPPRESS_UNRESOLVED_REPLY_KEY));
    if (opcode == OP_ITEM_LOCK_STATE) {
      check(suppressed, "0x3213 lacks Result field and must suppress unresolved reply");
      return;
    }
    check(!suppressed, "0x" + Integer.toHexString(opcode) + " has Result field and must emit reply");
    Packet reply = P12BinaryWireCodec.encodeReply(route, overrides);
    check(reply != null && reply.bodyLength() >= 4, "encoded reply must contain Result=1");
    int decodedResult = (int) new PacketReader(reply.body()).u32();
    check(decodedResult == 1, "wire Result must equal 1 for 0x" + Integer.toHexString(opcode));
  }

  private static void verifyOfflineScriptReplayRemainsAllowed(P12WaveStateDao stateDao) {
    Session offlineScript = new Session("l062-offline-replay", null, Stage.GAME);
    offlineScript.characterId(7001);
    Map<String, Object> overrides = new LinkedHashMap<>();
    int opcode = 0x2ACF;
    boolean blocked =
        L062_P12InventoryFallbackGuard.rejectUnimplementedOnlineFallback(
            offlineScript, 7001, opcode, overrides);
    check(!blocked, "offline script with characterId > 0 must remain allowed");
    check(overrides.isEmpty(), "offline script overrides must remain untouched");

    int level =
        stateDao.incrementProgressionLevel(
            7001, "inventory_op_" + Integer.toHexString(opcode), "OK", 1);
    check(level == 1, "offline replay progression level must increment to 1");
    int progressionRows = countProgressionRows(stateDao);
    check(progressionRows == 1, "offline replay must write exactly 1 progression row");
  }

  private static byte[][] buildFuzzPayloads() {
    byte[] allFf = new byte[64];
    for (int i = 0; i < allFf.length; i++) {
      allFf[i] = (byte) 0xFF;
    }
    byte[] overflowInts = {
      (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0x7F,
      0x00, 0x00, 0x00, (byte) 0x80,
      (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF
    };
    byte[] oversizedRandom = new byte[4096];
    new Random(0x4C303632L).nextBytes(oversizedRandom);
    return new byte[][] {
      null,
      new byte[0],
      new byte[] {0x00},
      new byte[] {0x01, 0x02, 0x03},
      allFf,
      overflowInts,
      oversizedRandom
    };
  }

  private static int countProgressionRows(P12WaveStateDao stateDao) {
    return stateDao.runRead(
        connection -> {
          try (PreparedStatement ps =
                  connection.prepareStatement("SELECT COUNT(*) FROM p12_progression_state");
              ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
          }
        });
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L062 fuzz test failed: " + message);
    }
  }
}
