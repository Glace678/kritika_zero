// 【模块职责】对抗验证 L005GuildTextGuard 的转义后定长限制、防二次转义幂等性与 0x63DD/0x6F91 等值短路。
// 【上游入口与下游输出】使用临时 SQLite 与 GuildCodec 驱动 L005GuildTextGuard；断言落库次数、广播次数与返回值。
// 【线程模型与不变量】主线程顺序执行并清理临时目录，不触碰真实存档或存量共享源码。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L005GuildTextGuard 长度或短路契约时同步更新本测试。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.expansion.l005.L005GuildTextGuard;
import org.jfzr.protocol.GuildCodec;

public final class L005GuildTextGuardTest {
  private static final int PROMOTION_LIMIT = 128;
  private static final int TITLE_LIMIT = 16;
  private static final int NOTICE_CONTENT_LIMIT = 512;

  private L005GuildTextGuardTest() {}

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void verifyPostEscapeExpansionRejection() {
    String promo128Amp = "&".repeat(PROMOTION_LIMIT);
    require(
        L005GuildTextGuard.sanitizeBounded(promo128Amp, PROMOTION_LIMIT, false) == null,
        "128 '&' promotion expands to 640 and must be rejected");

    String title16Amp = "&".repeat(TITLE_LIMIT);
    require(
        L005GuildTextGuard.sanitizeBounded(title16Amp, TITLE_LIMIT, false) == null,
        "16 '&' member title expands to 80 and must be rejected");

    String notice512Amp = "&".repeat(NOTICE_CONTENT_LIMIT);
    require(
        L005GuildTextGuard.sanitizeBounded(notice512Amp, NOTICE_CONTENT_LIMIT, true) == null,
        "512 '&' notice content expands to 2560 and must be rejected");

    String maxFittingAmp = "&".repeat(3);
    String escaped3Amp = L005GuildTextGuard.sanitizeBounded(maxFittingAmp, TITLE_LIMIT, false);
    require("&amp;&amp;&amp;".equals(escaped3Amp), "3 '&' expands to 15 <= 16 and must pass");
    require(
        L005GuildTextGuard.sanitizeBounded("&".repeat(4), TITLE_LIMIT, false) == null,
        "4 '&' expands to 20 > 16 and must be rejected");
    System.out.println("PASS Case 1: post-escape 5x expansion rejection");
  }

  private static void verifyFontTagBoundary() {
    String rawFont = "<font color='red'>";
    String expectedEscaped = "&lt;font color='red'&gt;";
    require(rawFont.codePointCount(0, rawFont.length()) == 18, "raw font tag is 18 code points");
    require(
        expectedEscaped.codePointCount(0, expectedEscaped.length()) == 24,
        "escaped font tag is 24 code points");

    require(
        L005GuildTextGuard.sanitizeBounded(rawFont, 18, false) == null,
        "<font color='red'> must be rejected when maxCodePoints=18");
    require(
        L005GuildTextGuard.sanitizeBounded(rawFont, 23, false) == null,
        "<font color='red'> must be rejected when maxCodePoints=23");
    String exact = L005GuildTextGuard.sanitizeBounded(rawFont, 24, false);
    require(expectedEscaped.equals(exact), "<font color='red'> must pass at exact boundary 24");
    require(
        expectedEscaped.equals(L005GuildTextGuard.sanitizeBounded(exact, 24, false)),
        "echo-back at exact boundary 24 must remain idempotent");
    System.out.println("PASS Case 2: <font color='red'> post-escape length boundary");
  }

  private static void verifyIdempotentEchoBackAndValidText() {
    String mixed = "公会招新<script>alert(1)</script> & <font color='#f00'>A&B</font>";
    String expected =
        "公会招新&lt;script&gt;alert(1)&lt;/script&gt; &amp; &lt;font color='#f00'&gt;A&amp;B&lt;/font&gt;";
    String first = L005GuildTextGuard.sanitizeBounded(mixed, PROMOTION_LIMIT, false);
    require(expected.equals(first), "first pass must escape HTML entities while keeping CJK/ASCII");

    String second = L005GuildTextGuard.sanitizeBounded(first, PROMOTION_LIMIT, false);
    require(expected.equals(second), "second echo-back must not double-escape");

    String third = L005GuildTextGuard.sanitizeBounded(second, PROMOTION_LIMIT, false);
    require(expected.equals(third), "third echo-back must stay strictly idempotent");

    String existingAmp = "PvE&amp;PvP 副本队";
    String onceAmp = L005GuildTextGuard.sanitizeBounded(existingAmp, PROMOTION_LIMIT, false);
    require(existingAmp.equals(onceAmp), "legal &amp; must not expand to &amp;amp;");

    String literalEntity = "&amp;lt;tag&amp;gt;";
    String escapedLiteral =
        L005GuildTextGuard.sanitizeBounded(literalEntity, PROMOTION_LIMIT, false);
    require(literalEntity.equals(escapedLiteral), "pre-escaped literal entity stays stable");
    System.out.println("PASS Case 3: idempotent echo-back without double escaping");
  }

  private static void verifyControlAndNewlineRules() {
    require("".equals(L005GuildTextGuard.sanitizeBounded(null, 16, false)), "null becomes empty");
    require(L005GuildTextGuard.sanitizeBounded("ok", -1, false) == null, "negative limit rejected");
    require(L005GuildTextGuard.sanitizeBounded("a\u0000b", 16, true) == null, "NUL rejected");
    require(L005GuildTextGuard.sanitizeBounded("safe\u202Ertl", 16, true) == null, "Bidi rejected");
    require(L005GuildTextGuard.sanitizeBounded("hi\uD83D", 16, true) == null, "surrogate rejected");
    require(L005GuildTextGuard.sanitizeBounded("a\u2028b", 16, true) == null, "U+2028 rejected");
    require(L005GuildTextGuard.sanitizeBounded("a\u2029b", 16, true) == null, "U+2029 rejected");

    require(
        L005GuildTextGuard.sanitizeBounded("line1\nline2", PROMOTION_LIMIT, false) == null,
        "promotion rejects LF");
    require(
        L005GuildTextGuard.sanitizeBounded("line1\rline2", TITLE_LIMIT, false) == null,
        "title rejects CR");
    String normalizedNotice =
        L005GuildTextGuard.sanitizeBounded("第一行\r\n第二行\r第三行", NOTICE_CONTENT_LIMIT, true);
    require(
        "第一行\n第二行\n第三行".equals(normalizedNotice),
        "notice content normalizes CRLF and CR to LF");
    String emoji = "\uD83D\uDE00";
    require(
        emoji.equals(L005GuildTextGuard.sanitizeBounded(emoji, 1, false)),
        "valid surrogate pair counts as 1 code point");
    System.out.println("PASS Case 4: control char, bidi, surrogate, and newline rules");
  }

  private static GuildDao.Guild loadGuild(Connection conn, long oid) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM game_guild WHERE id=?")) {
      ps.setLong(1, oid);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "guild row exists");
        return new GuildDao.Guild(
            rs.getLong("id"),
            rs.getString("guild_id"),
            rs.getString("promotion"),
            rs.getLong("master_character_id"),
            rs.getInt("level"),
            rs.getInt("capacity"),
            rs.getInt("novice") != 0,
            rs.getInt("hidden") != 0,
            rs.getString("notice_title"),
            rs.getString("notice_content"),
            rs.getString("notice_writer"),
            rs.getLong("notice_time"));
      }
    }
  }

  private static GuildDao.Change applyGuardedPromotion(
      Connection conn, byte[] encodedPayload, AtomicInteger dbWrites, AtomicInteger broadcasts)
      throws Exception {
    Map<String, Object> fields =
        GuildCodec.decode(L005GuildTextGuard.OPCODE_EDIT_PROMOTION, encodedPayload).values();
    GuildDao.Guild current = loadGuild(conn, 901L);
    String promo =
        L005GuildTextGuard.sanitizeBounded(
            String.valueOf(fields.get("Promotion")), PROMOTION_LIMIT, false);
    if (promo == null) {
      return new GuildDao.Change(3, current, 0L, false);
    }
    if (!L005GuildTextGuard.isPromotionChanged(current, promo)) {
      return new GuildDao.Change(0, current, 10L, false);
    }
    try (PreparedStatement ps =
        conn.prepareStatement("UPDATE game_guild SET promotion=? WHERE id=?")) {
      ps.setString(1, promo);
      ps.setLong(2, current.oid());
      ps.executeUpdate();
    }
    dbWrites.incrementAndGet();
    broadcasts.incrementAndGet();
    return new GuildDao.Change(0, loadGuild(conn, current.oid()), 10L, true);
  }

  private static GuildDao.Change applyGuardedNotice(
      Connection conn,
      byte[] encodedPayload,
      AtomicInteger dbWrites,
      AtomicInteger broadcasts,
      long now)
      throws Exception {
    Map<String, Object> fields =
        GuildCodec.decode(L005GuildTextGuard.OPCODE_EDIT_NOTICE, encodedPayload).values();
    GuildDao.Guild current = loadGuild(conn, 901L);
    String title =
        L005GuildTextGuard.sanitizeBounded(String.valueOf(fields.get("Title")), 64, false);
    String content =
        L005GuildTextGuard.sanitizeBounded(
            String.valueOf(fields.get("Content")), NOTICE_CONTENT_LIMIT, true);
    if (title == null || content == null) {
      return new GuildDao.Change(3, current, 0L, false);
    }
    if (!L005GuildTextGuard.isNoticeChanged(current, title, content)) {
      return new GuildDao.Change(0, current, 10L, false);
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "UPDATE game_guild SET notice_title=?,notice_content=?,notice_time=? WHERE id=?")) {
      ps.setString(1, title);
      ps.setString(2, content);
      ps.setLong(3, now);
      ps.setLong(4, current.oid());
      ps.executeUpdate();
    }
    dbWrites.incrementAndGet();
    broadcasts.incrementAndGet();
    return new GuildDao.Change(0, loadGuild(conn, current.oid()), 10L, true);
  }

  private static void verify0x63DDPromotionShortCircuit(
      Connection conn, AtomicInteger dbWrites, AtomicInteger broadcasts) throws Exception {
    require(L005GuildTextGuard.isPromotionChanged((GuildDao.Guild) null, "x"), "null guild changed");
    byte[] promoReq =
        GuildCodec.encode(
            L005GuildTextGuard.OPCODE_EDIT_PROMOTION,
            Map.of("GuildId", "L005Guild", "Promotion", "招新<font color='red'>&</font>"));
    var p1 = applyGuardedPromotion(conn, promoReq, dbWrites, broadcasts);
    require(p1.result() == 0 && p1.changed(), "0x63DD first edit must write and broadcast");
    require(dbWrites.get() == 1 && broadcasts.get() == 1, "expected 1 write and 1 broadcast");

    var p2 = applyGuardedPromotion(conn, promoReq, dbWrites, broadcasts);
    require(p2.result() == 0 && !p2.changed(), "0x63DD duplicate raw submit must short-circuit");
    require(dbWrites.get() == 1 && broadcasts.get() == 1, "0x63DD duplicate causes 0 write/broadcast");

    byte[] promoEcho =
        GuildCodec.encode(
            L005GuildTextGuard.OPCODE_EDIT_PROMOTION,
            Map.of("GuildId", "L005Guild", "Promotion", p1.guild().promotion()));
    var p3 = applyGuardedPromotion(conn, promoEcho, dbWrites, broadcasts);
    require(p3.result() == 0 && !p3.changed(), "0x63DD echo-back escaped submit must short-circuit");
    require(dbWrites.get() == 1 && broadcasts.get() == 1, "0x63DD echo-back causes 0 write/broadcast");
  }

  private static void verify0x6F91NoticeShortCircuit(
      Connection conn, AtomicInteger dbWrites, AtomicInteger broadcasts) throws Exception {
    require(L005GuildTextGuard.isNoticeChanged(null, "t", "c"), "null guild notice changed");
    byte[] noticeReq =
        GuildCodec.encode(
            L005GuildTextGuard.OPCODE_EDIT_NOTICE,
            Map.of("GuildId", "L005Guild", "Title", "活动&公告", "Content", "第一行\r\n<b>第二行</b>"));
    var n1 = applyGuardedNotice(conn, noticeReq, dbWrites, broadcasts, 3000L);
    require(n1.result() == 0 && n1.changed(), "0x6F91 first edit must write and broadcast");
    require(dbWrites.get() == 2 && broadcasts.get() == 2, "expected 2 writes and 2 broadcasts");
    require(n1.guild().noticeTime() == 3000L, "notice_time updated on real edit");

    var n2 = applyGuardedNotice(conn, noticeReq, dbWrites, broadcasts, 4000L);
    require(n2.result() == 0 && !n2.changed(), "0x6F91 duplicate raw submit must short-circuit");
    require(dbWrites.get() == 2 && broadcasts.get() == 2, "0x6F91 duplicate causes 0 write/broadcast");
    require(loadGuild(conn, 901L).noticeTime() == 3000L, "notice_time must not be overwritten");

    byte[] noticeEcho =
        GuildCodec.encode(
            L005GuildTextGuard.OPCODE_EDIT_NOTICE,
            Map.of(
                "GuildId", "L005Guild",
                "Title", n1.guild().noticeTitle(),
                "Content", n1.guild().noticeContent()));
    var n3 = applyGuardedNotice(conn, noticeEcho, dbWrites, broadcasts, 5000L);
    require(n3.result() == 0 && !n3.changed(), "0x6F91 echo-back submit must short-circuit");
    require(dbWrites.get() == 2 && broadcasts.get() == 2, "0x6F91 echo-back causes 0 write/broadcast");

    byte[] titleOnlyDiff =
        GuildCodec.encode(
            L005GuildTextGuard.OPCODE_EDIT_NOTICE,
            Map.of("GuildId", "L005Guild", "Title", "新标题", "Content", n1.guild().noticeContent()));
    var n4 = applyGuardedNotice(conn, titleOnlyDiff, dbWrites, broadcasts, 6000L);
    require(n4.result() == 0 && n4.changed(), "0x6F91 title-only change must write and broadcast");
    require(dbWrites.get() == 3 && broadcasts.get() == 3, "expected 3 writes and 3 broadcasts");
  }

  private static void verifyNoOpShortCircuitOn0x63DDAnd0x6F91() throws Exception {
    Path dir = Files.createTempDirectory("l005-guild-text-guard-");
    var dbWrites = new AtomicInteger();
    var broadcasts = new AtomicInteger();
    try (var db = new Database(dir.resolve("l005.db").toString());
        var conn = db.open()) {
      try (var stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE game_guild(id INTEGER PRIMARY KEY,guild_id TEXT,promotion TEXT,"
                + "master_character_id INTEGER,level INTEGER,capacity INTEGER,novice INTEGER,"
                + "hidden INTEGER,notice_title TEXT,notice_content TEXT,notice_writer TEXT,"
                + "notice_time INTEGER)");
        stmt.execute(
            "INSERT INTO game_guild VALUES(901,'L005Guild','InitPromo',10,1,20,0,0,"
                + "'InitTitle','InitBody','Master',1000)");
      }
      verify0x63DDPromotionShortCircuit(conn, dbWrites, broadcasts);
      verify0x6F91NoticeShortCircuit(conn, dbWrites, broadcasts);
    } finally {
      Files.deleteIfExists(dir.resolve("l005.db"));
      Files.deleteIfExists(dir.resolve("l005.db-wal"));
      Files.deleteIfExists(dir.resolve("l005.db-shm"));
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS Case 5: 0x63DD and 0x6F91 duplicate submit zero DB write and zero broadcast");
  }

  public static void main(String[] args) throws Exception {
    verifyPostEscapeExpansionRejection();
    verifyFontTagBoundary();
    verifyIdempotentEchoBackAndValidText();
    verifyControlAndNewlineRules();
    verifyNoOpShortCircuitOn0x63DDAnd0x6F91();
    System.out.println("PASS: L005GuildTextGuardTest");
  }
}
