// 【模块职责】验证 0x38E8（NPC 召唤图鉴领奖）账号级幂等约束、存量 p9_traits 回填兼容及同账号并发防双领。
// 【上下游】调用 Phase9GameplayRouter、Phase9Endgame、Phase9Wire 与 SQLite 隔离库；校验 p9_collection_milestone_claim 与 p9_goods。
// 【不变量】仅使用临时目录与隔离 SQLite 库，不修改生产数据或共享配置。
// 【修改指南】变更 0x38E8 领奖幂等逻辑后运行本测试及 Phase9RoundTwoRegression。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.protocol.QuestCodec;

public final class NpcSummonClaimIdempotencyRegression {
  private static final int OP_CLAIM_NPC_SUMMON = 0x38E8;
  private static final int OP_CLAIM_NPC_SUMMON_REPLY = 0xCBDD;
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.ofEpochSecond(1_730_000_123L), ZoneOffset.UTC);

  private record ClaimReply(String collectionId, long status) {}

  private static int assertions;

  private NpcSummonClaimIdempotencyRegression() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("0x38E8 idempotency assertion failed: " + label);
    }
    assertions++;
  }

  private static Packet envelope(int op, byte[] payload) {
    byte[] framed = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + framed.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte b : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (b & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    framed[framed.length - 2] = (byte) (crc >>> 8);
    framed[framed.length - 1] = (byte) crc;
    return new Packet(op, framed);
  }

  private static ClaimReply sendClaim(Phase9Endgame game, String collectionId) throws Exception {
    var desc =
        Phase9Wire.shapes().stream()
            .filter(shape -> shape.opcode() == OP_CLAIM_NPC_SUMMON)
            .findFirst()
            .orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(desc, List.of(0, collectionId)));
    Packet reply =
        Phase9GameplayRouter.dispatch(game, envelope(OP_CLAIM_NPC_SUMMON, payload), null, 1, 100L);
    check(reply != null && reply.opcode() == OP_CLAIM_NPC_SUMMON_REPLY, "reply opcode");
    PacketReader reader = new PacketReader(reply.body());
    String returnedId = QuestCodec.readString(reader);
    long status = reader.u32();
    check(reader.remaining() == 0, "reply exact length");
    return new ClaimReply(returnedId, status);
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "scalar row exists: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void exec(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static Database openTestDb(Path dir) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dir.resolve("npc_claim.db").toString(), SoloBalance.from(props));
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT,"
              + " level INTEGER DEFAULT 70, gold INTEGER DEFAULT 1000)");
      st.execute(
          "CREATE TABLE p4_account_collection("
              + "account_id INTEGER NOT NULL, category TEXT NOT NULL, collection_id TEXT NOT NULL,"
              + " PRIMARY KEY(account_id, category, collection_id))");
    }
    Phase9Endgame.install(db);
    return db;
  }

  private static void testSameAccountDualCharacterAndRecreate(Database db, Path dir)
      throws Exception {
    exec(db, "INSERT INTO game_character(id, account_id, name) VALUES(101, 10, 'CharA')");
    exec(db, "INSERT INTO game_character(id, account_id, name) VALUES(102, 10, 'CharB')");
    exec(
        db,
        "INSERT INTO p4_account_collection(account_id, category, collection_id)"
            + " VALUES(10, 'NPC_SUMMON', 'Summon_Alpha')");

    Phase9Endgame charA = new Phase9Endgame(db, 101, dir.toString(), FIXED_CLOCK);
    Phase9Endgame charB = new Phase9Endgame(db, 102, dir.toString(), FIXED_CLOCK);

    ClaimReply first = sendClaim(charA, "Summon_Alpha");
    check(first.status() == 0 && "Summon_Alpha".equals(first.collectionId()), "charA first claim");
    check(charA.count("P9_Essence") == 1, "charA essence +1");
    check(
        scalar(
                db,
                "SELECT count(*) FROM p9_collection_milestone_claim"
                    + " WHERE account_id=10 AND category='NPC_SUMMON'"
                    + " AND milestone_key='npc:Summon_Alpha'"
                    + " AND threshold_percent=100 AND reward_item='P9_Essence'"
                    + " AND reward_count=1 AND claimed_at=?",
                FIXED_CLOCK.instant().getEpochSecond())
            == 1,
        "account milestone claim row written with valid columns");

    ClaimReply repeatA = sendClaim(charA, "Summon_Alpha");
    check(repeatA.status() != 0, "charA repeat rejected");
    check(charA.count("P9_Essence") == 1, "charA essence unchanged on repeat");

    ClaimReply secondB = sendClaim(charB, "Summon_Alpha");
    check(secondB.status() != 0, "charB same account rejected");
    check(charB.count("P9_Essence") == 0, "charB essence delta 0");

    // 模拟删号重建：删除原领奖角色 CharA，再同账号新建 CharC
    exec(db, "DELETE FROM game_character WHERE id=101");
    exec(db, "INSERT INTO game_character(id, account_id, name) VALUES(103, 10, 'CharC')");
    Phase9Endgame charC = new Phase9Endgame(db, 103, dir.toString(), FIXED_CLOCK);
    ClaimReply recreated = sendClaim(charC, "Summon_Alpha");
    check(recreated.status() != 0, "recreated charC same account rejected");
    check(charC.count("P9_Essence") == 0, "charC essence delta 0");
  }

  private static void testLegacyTraitsBackfillCompatibility(Database db, Path dir)
      throws Exception {
    exec(db, "INSERT INTO game_character(id, account_id, name) VALUES(201, 20, 'LegacyA')");
    exec(db, "INSERT INTO game_character(id, account_id, name) VALUES(202, 20, 'LegacyB')");
    exec(
        db,
        "INSERT INTO p4_account_collection(account_id, category, collection_id)"
            + " VALUES(20, 'NPC_SUMMON', 'Summon_Legacy')");
    // 模拟旧版本角色级领奖记录仅存于 p9_traits
    exec(db, "INSERT INTO p9_traits(owner, k, v) VALUES(201, 'claim:npc:Summon_Legacy', 1)");

    Phase9Endgame legacyB = new Phase9Endgame(db, 202, dir.toString(), FIXED_CLOCK);
    ClaimReply denied = sendClaim(legacyB, "Summon_Legacy");
    check(denied.status() != 0, "legacy claim blocks charB");
    check(legacyB.count("P9_Essence") == 0, "legacy charB essence delta 0");
    check(
        scalar(
                db,
                "SELECT count(*) FROM p9_collection_milestone_claim"
                    + " WHERE account_id=20 AND category='NPC_SUMMON'"
                    + " AND milestone_key='npc:Summon_Legacy'")
            == 1,
        "legacy claim backfilled into account table");

    // 删除旧角色 LegacyA 后，回填的账号级幂等记录仍持续生效
    exec(db, "DELETE FROM game_character WHERE id=201");
    ClaimReply deniedAfterDelete = sendClaim(legacyB, "Summon_Legacy");
    check(deniedAfterDelete.status() != 0, "backfilled record persists after legacy char deleted");
    check(legacyB.count("P9_Essence") == 0, "essence still 0 after legacy char deleted");
  }

  private static void testConcurrentSameAccountDualClaim(Database db, Path dir) throws Exception {
    exec(db, "INSERT INTO game_character(id, account_id, name) VALUES(301, 30, 'ConcA')");
    exec(db, "INSERT INTO game_character(id, account_id, name) VALUES(302, 30, 'ConcB')");
    exec(
        db,
        "INSERT INTO p4_account_collection(account_id, category, collection_id)"
            + " VALUES(30, 'NPC_SUMMON', 'Summon_Race')");

    Phase9Endgame concA = new Phase9Endgame(db, 301, dir.toString(), FIXED_CLOCK);
    Phase9Endgame concB = new Phase9Endgame(db, 302, dir.toString(), FIXED_CLOCK);

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch go = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<ClaimReply> f1 =
          pool.submit(
              () -> {
                ready.countDown();
                go.await();
                return sendClaim(concA, "Summon_Race");
              });
      Future<ClaimReply> f2 =
          pool.submit(
              () -> {
                ready.countDown();
                go.await();
                return sendClaim(concB, "Summon_Race");
              });
      ready.await();
      go.countDown();

      ClaimReply r1 = f1.get();
      ClaimReply r2 = f2.get();
      int successCount = 0;
      int rejectedCount = 0;
      for (ClaimReply reply : List.of(r1, r2)) {
        if (reply.status() == 0) {
          successCount++;
        } else {
          rejectedCount++;
        }
      }
      check(successCount == 1 && rejectedCount == 1, "exactly one concurrent claim succeeds");
      check(
          concA.count("P9_Essence") + concB.count("P9_Essence") == 1,
          "total concurrent essence granted is 1");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p9_collection_milestone_claim"
                      + " WHERE account_id=30 AND category='NPC_SUMMON'"
                      + " AND milestone_key='npc:Summon_Race'")
              == 1,
          "single account claim row after race");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testAccountIsolationAndOnDemandSchema(Database db, Path dir)
      throws Exception {
    exec(db, "INSERT INTO game_character(id, account_id, name) VALUES(401, 40, 'OtherAcct')");
    exec(
        db,
        "INSERT INTO p4_account_collection(account_id, category, collection_id)"
            + " VALUES(40, 'NPC_SUMMON', 'Summon_Alpha')");

    // 模拟历史库尚未建表时按需建表
    exec(db, "DROP TABLE IF EXISTS p9_collection_milestone_claim");
    Phase9Endgame other = new Phase9Endgame(db, 401, dir.toString(), FIXED_CLOCK);

    ClaimReply missing = sendClaim(other, "Summon_Missing");
    check(missing.status() != 0, "unqualified collection rejected");
    check(other.count("P9_Essence") == 0, "unqualified essence delta 0");

    ClaimReply allowed = sendClaim(other, "Summon_Alpha");
    check(allowed.status() == 0, "different account can claim same collection id");
    check(other.count("P9_Essence") == 1, "different account essence +1");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("npc-summon-idempotency-");
    try {
      Database db = openTestDb(dir);
      testSameAccountDualCharacterAndRecreate(db, dir);
      testLegacyTraitsBackfillCompatibility(db, dir);
      testConcurrentSameAccountDualClaim(db, dir);
      testAccountIsolationAndOnDemandSchema(db, dir);
      System.out.println("NPC_SUMMON_CLAIM_IDEMPOTENCY_REGRESSION OK: " + assertions + " checks");
    } finally {
      try (var stream = Files.walk(dir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
