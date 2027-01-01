// 【模块职责】L094 攻城战断线清理与在线对手推包实弹测试，在真实 SQLite 中复现泄漏并验证防线胶囊与异常隔离。
// 【上游入口与下游输出】可独立 main 执行或由 ChaosNetworkPartitionDropTest 调用；驱动真实 SQLite、PvpMatchService 与 TradeTransactionService。
// 【线程模型与不变量】使用隔离临时 SQLite 数据库与短生命周期异步执行器，测试结束后恢复静态 Pusher 并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】次日接线 PvpMatchService 与 P12SocialService 后，同步更新基线泄漏复现断言。

package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.redteam.guards.L094_SiegeAndPeerNotifyDisconnectGuard;
import org.jfzr.redteam.guards.L094_SiegeAndPeerNotifyDisconnectGuard.SiegeCleanupResult;

public final class L094_SiegeAndPeerNotifyDisconnectTest {
  private static final int OP_S2C_TRADE_CANCEL_NOTIFY = 0x5A01;

  private L094_SiegeAndPeerNotifyDisconnectTest() {}

  public static void main(String[] args) throws Exception {
    runAll();
  }

  public static void runAll() throws Exception {
    Path dir = Files.createTempDirectory("l094-siege-peer-notify-");
    Path dbPath = dir.resolve("l094_siege_peer.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      testLegacySiegeLeakAndGuardCleanup(dao);
      testSiegeWatchingAndHostTransferOnDisconnect(dao);
      testTradeDisconnectPeerNotifyAndExceptionIsolation(db);
      testPvpForfeitDisconnectPeerNotifyPostCommit(dao);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: L094_SiegeAndPeerNotifyDisconnectTest (all 4 suites passed)");
  }

  private static void testLegacySiegeLeakAndGuardCleanup(P12WaveStateDao dao) throws Exception {
    int charId = 94501;
    int zoneIndex = 3;
    long guildId = 7001L;
    int roomSerial = seedSiegeRoomAndEntry(dao, zoneIndex, guildId, charId, "SiegeHero", "JOINED", 0);

    PvpMatchService.onDisconnect(dao, charId);

    String stateAfterLegacy =
        queryStr(
            dao,
            "SELECT state FROM pvp_guild_siege_entry WHERE zone_index="
                + zoneIndex
                + " AND character_id="
                + charId);
    check(
        "JOINED".equals(stateAfterLegacy),
        "legacy baseline reproduces siegeEntryLeaked=true (still JOINED), got: "
            + stateAfterLegacy);

    long now = System.currentTimeMillis();
    SiegeCleanupResult cleaned =
        dao.runAtomic(
            true,
            conn ->
                L094_SiegeAndPeerNotifyDisconnectGuard.cleanupSiegeEntryOnDisconnect(
                    conn, charId, now));
    check(cleaned.cleaned(), "guard cleanup should report cleaned=true");
    check(cleaned.updatedEntries() == 1, "expected 1 updated siege entry, got: " + cleaned);
    check(
        cleaned.releasedRoomSerials().contains(roomSerial),
        "released rooms should contain siege room " + roomSerial + ", got: " + cleaned);

    String siegeStateAfterGuard =
        queryStr(
            dao,
            "SELECT state FROM pvp_guild_siege_entry WHERE zone_index="
                + zoneIndex
                + " AND character_id="
                + charId);
    check(
        "LEFT".equals(siegeStateAfterGuard),
        "siegeStateAfterGuard must be LEFT, got: " + siegeStateAfterGuard);
    check(
        queryInt(dao, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=" + roomSerial) == 0,
        "siege room member seat must be released");
    check(
        "SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + roomSerial)),
        "empty siege room must transition to SETTLED");

    SiegeCleanupResult secondCall =
        dao.runAtomic(
            true,
            conn ->
                L094_SiegeAndPeerNotifyDisconnectGuard.cleanupSiegeEntryOnDisconnect(
                    conn, charId, now + 1000L));
    check(!secondCall.cleaned() && secondCall.updatedEntries() == 0,
        "second cleanup call must be idempotent noop");
  }

  private static void testSiegeWatchingAndHostTransferOnDisconnect(P12WaveStateDao dao)
      throws Exception {
    int hostId = 94601;
    int teammateId = 94602;
    int watcherId = 94603;
    int zoneIndex = 5;
    long guildId = 7002L;
    int roomSerial =
        seedSiegeRoomAndEntry(dao, zoneIndex, guildId, hostId, "SiegeHost", "JOINED", 0);
    addSiegeMemberAndWatcher(dao, zoneIndex, guildId, roomSerial, teammateId, watcherId);

    long now = System.currentTimeMillis();
    SiegeCleanupResult hostCleanup =
        dao.runAtomic(
            true,
            conn ->
                L094_SiegeAndPeerNotifyDisconnectGuard.cleanupSiegeEntryOnDisconnect(
                    conn, hostId, now));
    check(hostCleanup.cleaned() && hostCleanup.updatedEntries() == 1, "host siege entry cleaned");
    check(
        "LEFT".equals(queryStr(dao,
            "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=" + zoneIndex
                + " AND character_id=" + hostId)),
        "host state must be LEFT");
    check(
        queryInt(dao, "SELECT host_id FROM pvp_room WHERE room_serial=" + roomSerial) == teammateId,
        "host_id must transfer to remaining guild teammate");
    check(
        "WAITING".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + roomSerial)),
        "room with remaining teammate must not settle prematurely");

    SiegeCleanupResult watcherCleanup =
        dao.runAtomic(
            true,
            conn ->
                L094_SiegeAndPeerNotifyDisconnectGuard.cleanupSiegeEntryOnDisconnect(
                    conn, watcherId, now + 10L));
    check(watcherCleanup.cleaned(), "watcher siege entry cleaned");
    check(
        "LEFT".equals(queryStr(dao,
            "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=" + zoneIndex
                + " AND character_id=" + watcherId)),
        "watcher state must transition from WATCHING to LEFT");
    check(
        queryInt(dao, "SELECT COUNT(*) FROM pvp_room_watcher WHERE room_serial=" + roomSerial
            + " AND character_id=" + watcherId) == 0,
        "watcher row must be removed from pvp_room_watcher");
  }

  private static void testTradeDisconnectPeerNotifyAndExceptionIsolation(Database db)
      throws Exception {
    long charA = 94701L;
    long charB = 94702L;
    TradeTransactionService.installSchema(db);
    try (Connection conn = db.open()) {
      try (PreparedStatement accPs =
          conn.prepareStatement("INSERT OR REPLACE INTO account(id,login) VALUES(?,?)")) {
        accPs.setLong(1, charA);
        accPs.setString(2, "l094_acc_a");
        accPs.executeUpdate();
        accPs.setLong(1, charB);
        accPs.setString(2, "l094_acc_b");
        accPs.executeUpdate();
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,gold,dia,level) "
                  + "VALUES(?,?,0,?,5000,100,60)")) {
        ps.setLong(1, charA);
        ps.setLong(2, charA);
        ps.setString(3, "PeerA");
        ps.executeUpdate();
        ps.setLong(1, charB);
        ps.setLong(2, charB);
        ps.setString(3, "PeerB");
        ps.executeUpdate();
      }
    }
    TradeTransactionService tradeService = new TradeTransactionService(db);

    AtomicInteger pushCount = new AtomicInteger();
    AtomicLong lastPushedPeer = new AtomicLong();
    P12SocialService.SocialPacketPusher previousPusher = P12SocialService.socialPacketPusher();
    try {
      P12SocialService.setSocialPacketPusher(
          new P12SocialService.SocialPacketPusher() {
            @Override
            public void pushToCharacter(int characterId, int opcode, byte[] payload) {
              pushCount.incrementAndGet();
              lastPushedPeer.set(characterId);
            }

            @Override
            public void pushToAccount(long accountId, int opcode, byte[] payload) {}
          });

      TradeSession legacyTrade = tradeService.beginOpenTrade(charA, charB, "PeerB");
      tradeService.firstConfirm(charA, legacyTrade.tradeId(), legacyTrade.version());
      P12SocialService.onCharacterDisconnect(db, charA);
      check(
          pushCount.get() == 0,
          "legacy P12SocialService.onCharacterDisconnect sends 0 peer pushes, got: "
              + pushCount.get());

      TradeSession guardedTrade = tradeService.beginOpenTrade(charA, charB, "PeerB");
      tradeService.firstConfirm(charA, guardedTrade.tradeId(), guardedTrade.version());
      TradeSession rolledBack = tradeService.cancelActiveTradeForCharacter(charA);
      check(
          rolledBack != null && "ROLLED_BACK".equals(rolledBack.status()),
          "trade must be ROLLED_BACK in SQLite before peer push");

      boolean notified =
          L094_SiegeAndPeerNotifyDisconnectGuard.notifyTradePeerOnDisconnect(
              charA,
              rolledBack.initiatorId(),
              rolledBack.partnerId(),
              rolledBack.tradeId(),
              (peerId, numericTradeId) ->
                  P12SocialService.socialPacketPusher()
                      .pushToCharacter(
                          (int) peerId, OP_S2C_TRADE_CANCEL_NOTIFY, new byte[] {1}));
      check(notified, "guarded post-commit trade peer notify must return true");
      check(
          pushCount.get() == 1 && lastPushedPeer.get() == charB,
          "online trade peer push count must rise from 0 to 1 for charB, got count="
              + pushCount.get()
              + " peer="
              + lastPushedPeer.get());

      AtomicInteger afterFailureMarker = new AtomicInteger();
      boolean failedPushResult =
          L094_SiegeAndPeerNotifyDisconnectGuard.notifyOnlinePeerSafely(
              charB,
              () -> {
                throw new IllegalStateException("simulated peer channel closed");
              });
      afterFailureMarker.incrementAndGet();
      check(!failedPushResult, "throwing push action must be isolated and return false");
      check(
          afterFailureMarker.get() == 1,
          "main disconnect cleanup must continue after isolated push exception");
      check(
          !L094_SiegeAndPeerNotifyDisconnectGuard.notifyOnlinePeerSafely(0L, () -> {}),
          "non-positive peerCharId must return false");
      check(
          !L094_SiegeAndPeerNotifyDisconnectGuard.notifyOnlinePeerSafely(charB, null),
          "null pushAction must return false");
    } finally {
      P12SocialService.setSocialPacketPusher(previousPusher);
    }
  }

  private static void testPvpForfeitDisconnectPeerNotifyPostCommit(P12WaveStateDao dao)
      throws Exception {
    int red = 94801;
    int blue = 94802;
    int roomSerial = startRanked1v1Match(dao, red, blue);

    PvpMatchService.onDisconnect(dao, red);

    check(
        "SETTLED".equals(queryStr(dao, "SELECT state FROM pvp_room WHERE room_serial=" + roomSerial)),
        "1v1 ranked disconnect must settle room");
    check(
        queryInt(dao, "SELECT winner_id FROM pvp_match_history WHERE room_serial=" + roomSerial)
            == blue,
        "online opponent blue must be recorded as forfeit winner");

    AtomicInteger syncDelivered = new AtomicInteger();
    int deliveredCount =
        L094_SiegeAndPeerNotifyDisconnectGuard.notifyOnlinePeersSafely(
            List.of(blue, red, blue),
            red,
            peerId -> {
              if (peerId == blue) {
                syncDelivered.incrementAndGet();
              }
            });
    check(
        deliveredCount == 1 && syncDelivered.get() == 1,
        "deduplicated post-commit PVP forfeit notify must fire once for blue");

    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      CountDownLatch latch = new CountDownLatch(1);
      AtomicInteger asyncDelivered = new AtomicInteger();
      boolean submitted =
          L094_SiegeAndPeerNotifyDisconnectGuard.notifyOnlinePeerAsync(
              blue,
              executor,
              () -> {
                asyncDelivered.incrementAndGet();
                latch.countDown();
              });
      check(submitted, "async post-commit PVP forfeit notify must be accepted");
      check(latch.await(3, TimeUnit.SECONDS), "async PVP forfeit notify must execute");
      check(asyncDelivered.get() == 1, "async PVP forfeit notify count must be 1");
    } finally {
      executor.shutdownNow();
    }
  }

  private static int seedSiegeRoomAndEntry(
      P12WaveStateDao dao,
      int zoneIndex,
      long guildId,
      int charId,
      String playerName,
      String state,
      int isWatch) {
    int roomSerial =
        PvpMatchService.createRoom(
            dao, charId, playerName, "SiegeZone" + zoneIndex, "GUILD_SIEGE", "SiegeMap", 8, 1, false);
    long now = System.currentTimeMillis();
    dao.runAtomic(
        true,
        conn -> {
          PvpMatchService.ensureSchema(conn);
          String sql =
              "INSERT OR REPLACE INTO pvp_guild_siege_entry("
                  + "zone_index,guild_id,character_id,player_name,state,room_serial,is_watch,updated_at) "
                  + "VALUES(?,?,?,?,?,?,?,?)";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, zoneIndex);
            ps.setLong(2, guildId);
            ps.setInt(3, charId);
            ps.setString(4, playerName);
            ps.setString(5, state);
            ps.setInt(6, roomSerial);
            ps.setInt(7, isWatch);
            ps.setLong(8, now);
            ps.executeUpdate();
          }
          return null;
        });
    return roomSerial;
  }

  private static void addSiegeMemberAndWatcher(
      P12WaveStateDao dao,
      int zoneIndex,
      long guildId,
      int roomSerial,
      int teammateId,
      int watcherId) {
    check(
        PvpMatchService.joinRoom(dao, roomSerial, teammateId, "SiegeMate", 1),
        "teammate joined siege room");
    long now = System.currentTimeMillis();
    dao.runAtomic(
        true,
        conn -> {
          String entrySql =
              "INSERT OR REPLACE INTO pvp_guild_siege_entry("
                  + "zone_index,guild_id,character_id,player_name,state,room_serial,is_watch,updated_at) "
                  + "VALUES(?,?,?,?,?,?,?,?)";
          try (PreparedStatement ps = conn.prepareStatement(entrySql)) {
            ps.setInt(1, zoneIndex);
            ps.setLong(2, guildId);
            ps.setInt(3, teammateId);
            ps.setString(4, "SiegeMate");
            ps.setString(5, "JOINED");
            ps.setInt(6, roomSerial);
            ps.setInt(7, 0);
            ps.setLong(8, now);
            ps.executeUpdate();

            ps.setInt(3, watcherId);
            ps.setString(4, "SiegeWatch");
            ps.setString(5, "WATCHING");
            ps.setInt(7, 1);
            ps.executeUpdate();
          }
          String watcherSql =
              "INSERT OR REPLACE INTO pvp_room_watcher(room_serial,character_id,player_name,joined_at) "
                  + "VALUES(?,?,?,?)";
          try (PreparedStatement ps = conn.prepareStatement(watcherSql)) {
            ps.setInt(1, roomSerial);
            ps.setInt(2, watcherId);
            ps.setString(3, "SiegeWatch");
            ps.setLong(4, now);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private static int startRanked1v1Match(P12WaveStateDao dao, int red, int blue) {
    int roomSerial =
        PvpMatchService.createRoom(dao, red, "Red" + red, "Duel1v1", "RANKED_1V1", "Arena01", 2, 1, true);
    check(PvpMatchService.joinRoom(dao, roomSerial, blue, "Blue" + blue, 2), "blue joined 1v1");
    dao.runAtomic(
        true,
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "UPDATE pvp_room SET is_playing=1, state='PLAYING', updated_at=? WHERE room_serial=?")) {
            ps.setLong(1, System.currentTimeMillis());
            ps.setInt(2, roomSerial);
            ps.executeUpdate();
          }
          return null;
        });
    return roomSerial;
  }

  private static String queryStr(P12WaveStateDao dao, String sql) {
    return dao.runAtomic(
        false,
        conn -> {
          try (PreparedStatement ps = conn.prepareStatement(sql);
              ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
          }
        });
  }

  private static int queryInt(P12WaveStateDao dao, String sql) {
    return dao.runAtomic(
        false,
        conn -> {
          try (PreparedStatement ps = conn.prepareStatement(sql);
              ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
          }
        });
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("ASSERTION FAILED: " + message);
    }
  }
}
