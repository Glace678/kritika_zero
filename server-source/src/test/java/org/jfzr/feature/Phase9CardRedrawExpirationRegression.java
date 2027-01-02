// 【模块职责】回归验证 Phase9WireCardCollection 0xB5E2 重抽与 0x9077/0x1CDC 确认的时钟感知过期时间校验。
// 【上下游】在独立临时 SQLite 库中经 Phase9GameplayRouter 派发 0xB5E2、0x9077、0x1CDC 并校验点数、待确认表与已持有卡表。
// 【线程模型与不变量】所有验证均使用独立临时库与固定时钟；未来/NULL/空白过期时间正常放行，已过期/非法格式必拒且无副作用，混合批次仅确认未过期记录。
// 【修改后的验证入口】执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 后编译并运行 org.jfzr.feature.Phase9CardRedrawExpirationRegression。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.LoginProtocolMigration;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class Phase9CardRedrawExpirationRegression {
  private static final long BASE_EPOCH_SEC = 1_750_000_000L;
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.ofEpochSecond(BASE_EPOCH_SEC), ZoneOffset.UTC);
  private static int assertions;

  private Phase9CardRedrawExpirationRegression() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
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

  private static Packet wirePacket(int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + body.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(opcode, body);
  }

  private static long status(Packet reply) {
    return new PacketReader(reply.body()).u32();
  }

  private static Database openCardDb(Path dbPath) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    LoginProtocolMigration.apply(db, "local-game");
    Phase9Endgame.install(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES (10,'tester','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES (1,10,0,'CardTester',1,70,10000)");
      st.execute("CREATE TABLE IF NOT EXISTS RandomCardInfo (Id TEXT PRIMARY KEY, Grade TEXT)");
      st.execute(
          "INSERT INTO RandomCardInfo(Id,Grade) VALUES "
              + "('Card_Low_01','LOW'),"
              + "('Card_Rare_01','RARE'),"
              + "('Card_Rare_02','RARE'),"
              + "('Card_Myth_01','MYTH')");
      st.execute("INSERT INTO p9_traits(owner,k,v) VALUES (1,'points',20)");
    }
    return db;
  }

  private static void insertPending(
      Database db, long oidCard, String cardId, String expirationTime, int redrawCount)
      throws Exception {
    exec(
        db,
        "INSERT INTO account_login_redraw_card(account_id,oid_card,card_hash,expiration_time,"
            + "redraw_count) VALUES (10,?,?,?,?)",
        oidCard,
        OpcodeHash.hash(cardId),
        expirationTime,
        redrawCount);
  }

  private static void verifyFutureTimestampsAccepted(Path dir) throws Exception {
    String futureIsoZ = Instant.ofEpochSecond(BASE_EPOCH_SEC + 3600L).toString();
    String futureLocal = "2099-12-31 23:59:59";
    String futureEpoch = String.valueOf(BASE_EPOCH_SEC + 7200L);
    try (Database db = openCardDb(dir.resolve("future_ok.db"))) {
      insertPending(db, 1001L, "Card_Low_01", futureIsoZ, 0);
      insertPending(db, 1002L, "Card_Rare_01", futureLocal, 0);
      insertPending(db, 1003L, "Card_Rare_02", futureEpoch, 0);
      Phase9Endgame game = new Phase9Endgame(db, 1L, dir.toString(), FIXED_CLOCK);

      Packet redrawReply =
          Phase9GameplayRouter.dispatch(game, wirePacket(0xB5E2, 1001L), null, 1, 1L);
      check(
          redrawReply != null && redrawReply.opcode() == 0xC5C5 && status(redrawReply) == 0L,
          "0xB5E2 放行未来 ISO-8601 UTC 过期时间");
      check(
          scalar(
                  db,
                  "SELECT redraw_count FROM account_login_redraw_card WHERE account_id=10 AND"
                      + " oid_card=1001")
              == 1L,
          "0xB5E2 重抽次数自增为 1");
      check(
          scalar(db, "SELECT v FROM p9_traits WHERE owner=1 AND k='points'") == 19L,
          "0xB5E2 精确扣除 1 点数");

      Packet confirmOne =
          Phase9GameplayRouter.dispatch(game, wirePacket(0x9077, 1001L), null, 1, 2L);
      check(
          confirmOne != null && confirmOne.opcode() == 0x59CC && status(confirmOne) == 0L,
          "0x9077 放行未来 ISO-8601 UTC 过期时间单卡确认");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM account_login_redraw_card WHERE account_id=10 AND"
                      + " oid_card=1001")
              == 0L,
          "0x9077 确认后删除待确认记录");
      check(
          scalar(db, "SELECT coalesce(sum(count),0) FROM account_login_card WHERE account_id=10")
              == 1L,
          "0x9077 确认后入库 1 张卡片");

      // Grade index 3 == RARE: 同时覆盖 local UTC 与纯数字 epoch 秒
      Packet confirmBatch =
          Phase9GameplayRouter.dispatch(game, wirePacket(0x1CDC, 3), null, 1, 3L);
      check(
          confirmBatch != null && confirmBatch.opcode() == 0xEBB3 && status(confirmBatch) == 0L,
          "0x1CDC 放行未来本地 UTC 与纯数字 epoch 秒批量确认");
      check(
          scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=10") == 0L,
          "0x1CDC 批量确认后清空未过期 RARE 记录");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(count),0) FROM account_login_card WHERE account_id=10 AND"
                      + " card_id IN ('Card_Rare_01','Card_Rare_02')")
              == 2L,
          "0x1CDC 批量确认后精确入库 2 张 RARE 卡片");
    }
  }

  private static void verifyExpiredAndMalformedRejected(Path dir) throws Exception {
    String pastIsoZ = Instant.ofEpochSecond(BASE_EPOCH_SEC - 1L).toString();
    String equalNowIsoZ = Instant.ofEpochSecond(BASE_EPOCH_SEC).toString();
    String pastEpoch = String.valueOf(BASE_EPOCH_SEC - 60L);
    String equalEpoch = String.valueOf(BASE_EPOCH_SEC);
    try (Database db = openCardDb(dir.resolve("expired_rejected.db"))) {
      insertPending(db, 2001L, "Card_Myth_01", pastIsoZ, 0);
      insertPending(db, 2002L, "Card_Myth_01", equalNowIsoZ, 0);
      insertPending(db, 2003L, "Card_Myth_01", pastEpoch, 0);
      insertPending(db, 2004L, "Card_Myth_01", equalEpoch, 0);
      insertPending(db, 2005L, "Card_Myth_01", "not-a-timestamp", 0);
      insertPending(db, 2006L, "Card_Myth_01", "2099-01-01T00:00:00GARBAGE", 0);
      Phase9Endgame game = new Phase9Endgame(db, 1L, dir.toString(), FIXED_CLOCK);

      for (long oid = 2001L; oid <= 2006L; oid++) {
        Packet redraw =
            Phase9GameplayRouter.dispatch(game, wirePacket(0xB5E2, oid), null, 1, oid);
        check(status(redraw) == 1L, "0xB5E2 拒绝已过期/非法时间戳 oid=" + oid);
        Packet confirmOne =
            Phase9GameplayRouter.dispatch(game, wirePacket(0x9077, oid), null, 1, oid + 100L);
        check(status(confirmOne) == 1L, "0x9077 拒绝已过期/非法时间戳 oid=" + oid);
      }

      // Grade index 5 == MYTH: 全部已过期/非法
      Packet confirmAll =
          Phase9GameplayRouter.dispatch(game, wirePacket(0x1CDC, 5), null, 1, 300L);
      check(status(confirmAll) == 1L, "0x1CDC 拒绝全部已过期/非法时间戳的 MYTH 批次");
      check(
          scalar(db, "SELECT v FROM p9_traits WHERE owner=1 AND k='points'") == 20L,
          "被拒重抽不得扣减点数");
      check(
          scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=10") == 6L,
          "被拒确认不得删除任何待确认行");
      check(
          scalar(db, "SELECT coalesce(sum(redraw_count),0) FROM account_login_redraw_card") == 0L,
          "被拒重抽不得修改 redraw_count");
      check(
          scalar(db, "SELECT count(*) FROM account_login_card WHERE account_id=10") == 0L,
          "被拒确认不得入库任何卡片");
    }
  }

  private static void verifyNullAndBlankBackwardCompatibility(Path dir) throws Exception {
    try (Database db = openCardDb(dir.resolve("null_blank_ok.db"))) {
      insertPending(db, 3001L, "Card_Low_01", null, 0);
      insertPending(db, 3002L, "Card_Rare_01", "", 0);
      insertPending(db, 3003L, "Card_Rare_02", "   ", 0);
      Phase9Endgame game = new Phase9Endgame(db, 1L, dir.toString(), FIXED_CLOCK);

      Packet redrawNull =
          Phase9GameplayRouter.dispatch(game, wirePacket(0xB5E2, 3001L), null, 1, 10L);
      check(status(redrawNull) == 0L, "0xB5E2 向后兼容 NULL expiration_time");

      Packet confirmNull =
          Phase9GameplayRouter.dispatch(game, wirePacket(0x9077, 3001L), null, 1, 11L);
      check(status(confirmNull) == 0L, "0x9077 向后兼容 NULL expiration_time");

      Packet confirmBlankBatch =
          Phase9GameplayRouter.dispatch(game, wirePacket(0x1CDC, 3), null, 1, 12L);
      check(status(confirmBlankBatch) == 0L, "0x1CDC 向后兼容空串与空白 expiration_time");
      check(
          scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=10") == 0L,
          "NULL/空白待确认记录全部正常确认并删除");
      check(
          scalar(db, "SELECT coalesce(sum(count),0) FROM account_login_card WHERE account_id=10")
              == 3L,
          "NULL/空白待确认记录共入库 3 张卡片");
    }
  }

  private static void verifyMixedBatchAndRedrawCap(Path dir) throws Exception {
    String futureIsoZ = Instant.ofEpochSecond(BASE_EPOCH_SEC + 1800L).toString();
    String pastIsoZ = Instant.ofEpochSecond(BASE_EPOCH_SEC - 1800L).toString();
    try (Database db = openCardDb(dir.resolve("mixed_and_cap.db"))) {
      insertPending(db, 4001L, "Card_Rare_01", futureIsoZ, 0);
      insertPending(db, 4002L, "Card_Rare_02", pastIsoZ, 0);
      insertPending(db, 4003L, "Card_Low_01", futureIsoZ, 5);
      Phase9Endgame game = new Phase9Endgame(db, 1L, dir.toString(), FIXED_CLOCK);

      // 混合批次：仅确认未过期的 4001，已过期的 4002 保留不动
      Packet mixedBatch =
          Phase9GameplayRouter.dispatch(game, wirePacket(0x1CDC, 3), null, 1, 20L);
      check(status(mixedBatch) == 0L, "0x1CDC 混合批次放行未过期记录");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM account_login_redraw_card WHERE account_id=10 AND"
                      + " oid_card=4001")
              == 0L,
          "0x1CDC 混合批次删除未过期记录 4001");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM account_login_redraw_card WHERE account_id=10 AND"
                      + " oid_card=4002")
              == 1L,
          "0x1CDC 混合批次保留已过期记录 4002");
      check(
          scalar(
                  db,
                  "SELECT count FROM account_login_card WHERE account_id=10 AND"
                      + " card_id='Card_Rare_01'")
              == 1L,
          "0x1CDC 混合批次仅入库未过期卡 Card_Rare_01");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM account_login_card WHERE account_id=10 AND"
                      + " card_id='Card_Rare_02'")
              == 0L,
          "0x1CDC 混合批次未入库已过期卡 Card_Rare_02");

      // 再次对同一品级批量确认：仅剩已过期记录 4002，应返回 status=1
      Packet secondBatch =
          Phase9GameplayRouter.dispatch(game, wirePacket(0x1CDC, 3), null, 1, 21L);
      check(status(secondBatch) == 1L, "0x1CDC 仅剩已过期记录时返回 status=1");

      // 未过期但已达重抽上限 redraw_count=5：0xB5E2 仍必须拒绝
      Packet capRejected =
          Phase9GameplayRouter.dispatch(game, wirePacket(0xB5E2, 4003L), null, 1, 22L);
      check(status(capRejected) == 1L, "0xB5E2 未过期但 redraw_count=5 仍拒绝");
      check(
          scalar(db, "SELECT v FROM p9_traits WHERE owner=1 AND k='points'") == 20L,
          "上限被拒未扣减点数");
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-card-redraw-expiration-");
    try {
      verifyFutureTimestampsAccepted(dir);
      verifyExpiredAndMalformedRejected(dir);
      verifyNullAndBlankBackwardCompatibility(dir);
      verifyMixedBatchAndRedrawCap(dir);
      System.out.println(
          "PASS: Phase9CardRedrawExpirationRegression assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(dir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
