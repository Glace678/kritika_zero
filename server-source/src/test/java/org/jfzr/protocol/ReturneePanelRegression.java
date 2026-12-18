// 【模块职责】核对真实登录业务帧的返场显示遮断、显式时区和跨进程持久投影。
// 【上游入口与下游输出】使用已审阅的零玩家静态镜像，以合成账号调用 LoginBusinessFrames 的 22454 入口。
// 【线程模型与不变量】每轮独占新数据库；只比较服务器正常登录结果，不执行任何领赏或资格写入。
// 【安全修改指南】保留原版头标签、非返场字节逐位比较，并区分时区歧义、缺值与显式失效。
package org.jfzr.protocol;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.GuildMigration;
import org.jfzr.data.LoginProtocolMigration;
import org.jfzr.data.QuestAuxiliaryMigration;
import org.jfzr.data.SessionValuesMigration;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.feature.FeatureSchema;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ReturneePanelRegression {
  private static final String ENABLE = "jfzr.p14.hideExpiredReturneePanel";
  private static final String ZONE = "jfzr.p14.returneeExpiryZone";
  private static final String MODE = "jfzr.frame.mode";
  private static final String LOGIN = "fixture_returnee_panel";
  private static final String PAST = "2004-08-05 12:34:56";
  private static final String FUTURE = "2199-05-04T12:34:56";
  private static final SoloBalance SOLO = new SoloBalance(true, 0, 0, 0, 1, 150, 0);

  private ReturneePanelRegression() {}

  public static void main(String[] args) throws Exception {
    check(args.length == 2, "Expected approved zero-player static seed and a new fixture folder");
    Path seed = Path.of(args[0]).toRealPath();
    Path work = Path.of(args[1]).toAbsolutePath().normalize();
    check(seed.getFileName().toString().equals("reviewed-catalog.db"), "Need reviewed static seed");
    check(work.getParent().toRealPath().equals(work.getParent()) && !Files.exists(work), "Need new private work");
    check(staticSeedSha(seed).equals("8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e"),
        "Need the independently verified reviewed seed (never a player database)");
    Files.createDirectory(work);
    Path target = work.resolve("fixture.db");
    Files.copy(seed, target);
    boundaries();
    initialize(target, seed.getParent().resolve("Resource"));
    verify(target);
    System.out.println("RETURN_PANEL LogOn=22454 stored=unchanged expiry=explicit_zone grants=false");
  }

  private static String staticSeedSha(Path seed) throws Exception {
    var sha = java.security.MessageDigest.getInstance("SHA-256");
    try (var input = new java.security.DigestInputStream(Files.newInputStream(seed), sha)) {
      input.transferTo(java.io.OutputStream.nullOutputStream());
    }
    return java.util.HexFormat.of().formatHex(sha.digest());
  }

  private static void boundaries() {
    var zone = ZoneId.of("+08:00");
    var time = Instant.parse("2026-12-18T08:30:00Z");
    String value = "2026-12-18 16:30:00";
    check(ReturneePanel.visible(true, value, zone, time.minusNanos(1)), "unexpired by one tick");
    check(!ReturneePanel.visible(true, value, zone, time), "equal timestamp must expire");
    check(!ReturneePanel.visible(true, value, zone, time.plusNanos(1)), "expired by one tick");
    check(ReturneePanel.visible(true, value, ZoneId.of("UTC"), time), "explicit zone selected");
    check(ReturneePanel.visible(true, value, null, time), "unknown time zone preserved");
    check(ReturneePanel.explicitZone("not/a-zone") == null, "unknown zone fail closed");
    var overlap = ZoneId.of("America/New_York");
    check(ReturneePanel.visible(true, "2023-11-05 01:30:00", overlap, time), "ambiguous time preserved");
    check(ReturneePanel.visible(true, "2023-03-12 02:30:00", overlap, time), "nonexistent time preserved");
    check(ReturneePanel.visible(true, "2026-01-01", zone, time), "date alone cannot expire membership");
    check(ReturneePanel.visible(true, "2004-08-05 12:34:56Z", zone, time), "new input form untouched");
    check(!ReturneePanel.visible(false, FUTURE, zone, time), "cannot assert new eligibility");
  }

  private static void initialize(Path target, Path resources) throws Exception {
    try (var database = new Database(target.toString(), SOLO)) {
      try (var connection = database.open();
          var query = connection.createStatement();
          var rows = query.executeQuery("SELECT COUNT(*) FROM account")) {
        check(rows.next() && rows.getLong(1) == 0, "No private/player rows allowed");
      }
      staticSchema(database);
      EquipmentMigration.apply(database, resources.toString());
      SessionValuesMigration.apply(database, resources.toString());
      QuestAuxiliaryMigration.apply(database, resources.toString());
      GuildMigration.apply(database, resources.toString());
      FeatureSchema.apply(database, resources.toString());
      LoginProtocolMigration.apply(database, resources.toString());
      var dao = new AccountDao(database);
      long account = dao.findOrCreate(LOGIN, "").id();
      try (var connection = database.open();
          var insert = connection.prepareStatement("""
              INSERT INTO account_login_profile(account_id,is_returnee,return_expiration,
                returnee_grade,return_attend_count,leave_days)
              VALUES (?,1,?,1,3,28)
              """)) {
        insert.setLong(1, account);
        insert.setString(2, PAST);
        check(insert.executeUpdate() == 1, "synthetic profile was not stored");
      }
    }
  }

  private static void staticSchema(Database database) throws Exception {
    // Apply the real bundled prerequisite SQL without booting any missing settlement data.
    try (var input = Database.class.getResourceAsStream("/gameplay_defaults.sql");
        var connection = database.open();
        var schema = connection.createStatement()) {
      check(input != null, "gameplay schema unavailable");
      schema.executeUpdate(new String(input.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  private static void verify(Path target) throws Exception {
    System.setProperty(MODE, "framed");
    try (var database = new Database(target.toString(), SOLO)) {
      byte[] old = panel(database, false, "+08:00");
      byte[] current = panel(database, true, "+08:00");
      int position = flagAt(old);
      check(old[position] == 1 && current[position] == 0, "expired flag not masked");
      old[position] = 0;
      check(Arrays.equals(withoutVipClock(old), withoutVipClock(current)), "other login bytes changed");
      stored(database, PAST);
      check(flag(panel(database, true, null)) == 1, "unspecified time zone changed flag");
      check(flag(panel(database, true, "not/a-zone")) == 1, "invalid time zone changed flag");
      check(variant(database, FUTURE) == 1, "future timestamp masked");
      check(variant(database, null) == 1, "no timestamp masked");
      check(variant(database, "2004-08-05") == 1, "date-only timestamp masked");
      check(variant(database, PAST) == 0, "reopened expired profile not masked");
      stored(database, PAST);
      System.setProperty(MODE, "dump");
      check(flag(panel(database, true, "+08:00")) == 1, "dump behavior changed");
      System.setProperty(MODE, "framed");
    }
    try (var database = new Database(target.toString(), SoloBalance.VANILLA)) {
      check(flag(panel(database, true, "+08:00")) == 1, "original balance behavior changed");
    } finally {
      System.clearProperty(ENABLE);
      System.clearProperty(ZONE);
      System.clearProperty(MODE);
    }
  }

  private static byte[] panel(Database database, boolean enable, String zone) {
    if (enable) {
      System.setProperty(ENABLE, "true");
    } else {
      System.clearProperty(ENABLE);
    }
    if (zone == null) {
      System.clearProperty(ZONE);
    } else {
      System.setProperty(ZONE, zone);
    }
    var channel = new EmbeddedChannel();
    try {
      var session = new Session("returnee-panel-fixture", channel, Stage.GATEWAY);
      session.account(LOGIN);
      var frames = new LoginBusinessFrames(database, ServerConfig.load(), new AccountDao(database), () -> 0);
      Packet response = frames.byOpcode(session, 22454);
      check(response.opcode() == 22454, "wrong login reply");
      return response.body();
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static int variant(Database database, String expiration) throws Exception {
    try (var connection = database.open();
        var update = connection.prepareStatement("UPDATE account_login_profile SET return_expiration=?")) {
      update.setString(1, expiration);
      check(update.executeUpdate() == 1, "fixture profile count");
    }
    return flag(panel(database, true, "+08:00"));
  }

  private static void stored(Database database, String expiration) throws Exception {
    try (var connection = database.open();
          var query = connection.createStatement();
        var rows = query.executeQuery("""
            SELECT is_returnee,return_expiration,returnee_grade,return_attend_count,leave_days
            FROM account_login_profile
            """)) {
      check(rows.next() && rows.getInt(1) == 1 && expiration.equals(rows.getString(2))
          && rows.getInt(3) == 1 && rows.getInt(4) == 3 && rows.getInt(5) == 28 && !rows.next(),
          "read-only wire policy changed stored returnee data");
    }
  }

  private static int flag(byte[] body) {
    int position = flagAt(body);
    return Byte.toUnsignedInt(body[position]);
  }

  private static int flagAt(byte[] body) {
    var read = new PacketReader(body);
    check(read.u32() == 0, "not a valid login result");
    wide(read);
    read.bytes(16);
    wide(read);
    wide(read);
    wide(read);
    check(read.u64() > 0, "missing account");
    check(read.u16() == 37632 && read.u16() == 36892, "native ReturneeInfo header");
    int position = read.position();
    read.u8();
    check(read.u16() == 61409 && read.u16() == 30425, "native ReturnExpiration header");
    return position;
  }

  private static byte[] withoutVipClock(byte[] body) {
    // The independent stock VIP update clock is emitted anew on each login, even without this option.
    var read = new PacketReader(body);
    read.bytes(flagAt(body) + 1 + 12 + 20 + 1 + 36 + 4);
    wide(read); // BlockReason
    read.bytes(4 + 12);
    wide(read); // PortalId
    wide(read); // PortalUserId
    read.bytes(4 + 8); // VipInfo object and point fields
    wide(read); // BoostExpiredTime
    int start = read.position();
    int units = read.u16();
    String clock = new String(read.bytes((units - 1) * 2), StandardCharsets.UTF_16LE);
    java.time.LocalDateTime.parse(clock);
    check(read.u16() == 0, "VIP clock terminator");
    byte[] normalized = new byte[body.length - (read.position() - start)];
    System.arraycopy(body, 0, normalized, 0, start);
    System.arraycopy(body, read.position(), normalized, start, body.length - read.position());
    return normalized;
  }

  private static void wide(PacketReader read) {
    int units = read.u16();
    check(units >= 1, "invalid text");
    read.bytes((units - 1) * 2);
    check(read.u16() == 0, "unterminated text");
  }

  private static void check(boolean ok, String description) {
    if (!ok) {
      throw new AssertionError(description);
    }
  }
}
