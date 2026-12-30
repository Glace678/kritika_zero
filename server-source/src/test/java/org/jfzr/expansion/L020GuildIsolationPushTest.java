// 【模块职责】确定性红队验证 L020 公会 4 条轻量推帧字节契约、触发器升级实时推送与双阶段防窃听屏障。
// 【上游入口与下游输出】创建隔离 SQLite 库及真实触发器，调用 L020GuildPushCodec 与 L020GuildPushModule 校验所有断言。
// 【线程模型与不变量】固定时钟驱动短窗口合帧与竞态窗口模拟；踢人/退会/解散及异步竞态下前成员严格 0 帧泄露。
// 【安全修改指南（供人类与轻量 AI 阅读）】直接运行 main 验证；不得削弱任何字节对比或 0 帧泄露断言。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.expansion.l020.L020GuildPushCodec;
import org.jfzr.expansion.l020.L020GuildPushModule;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L020GuildIsolationPushTest {
  private L020GuildIsolationPushTest() {}

  private static void expect(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void testWireContractByteAlignment() {
    var infoPayload =
        new L020GuildPushCodec.MyGuildInfoChanged(
            L020GuildPushCodec.CHANGE_TYPE_INT,
            L020GuildPushCodec.GUILD_CHANGE_LEVEL,
            "星辰公会",
            true,
            4294967295L);
    Packet infoPacket = L020GuildPushCodec.encodeMyGuildInfoChanged(infoPayload);
    Map<String, Object> infoMap = new LinkedHashMap<>();
    infoMap.put("ChangeType", infoPayload.changeType());
    infoMap.put("ChangeName", infoPayload.changeName());
    infoMap.put("StrValue", infoPayload.strValue());
    infoMap.put("BoolValue", infoPayload.boolValue());
    infoMap.put("IntValue", infoPayload.intValue());
    Packet catalogInfo = P12BinaryWireCodec.encodeS2c(0x3C05, infoMap);
    expect(
        Arrays.equals(infoPacket.body(), catalogInfo.body()),
        "0x3C05 bytes diverge from p12_s2c_catalog.tsv");
    expect(
        L020GuildPushCodec.decodeMyGuildInfoChanged(infoPacket).equals(infoPayload),
        "0x3C05 round-trip mismatch");

    var memberPayload =
        new L020GuildPushCodec.MemberInfoChanged(
            "StarGuild", "HeroAlpha", L020GuildPushCodec.MEMBER_CHANGE_GRADE, "MANAGER", 7L);
    Packet memberPacket = L020GuildPushCodec.encodeMemberInfoChanged(memberPayload);
    Map<String, Object> memberMap = new LinkedHashMap<>();
    memberMap.put("GuildId", memberPayload.guildId());
    memberMap.put("PlayerId", memberPayload.playerId());
    memberMap.put("ChangeName", memberPayload.changeName());
    memberMap.put("ChangeValue", memberPayload.changeValue());
    memberMap.put("CauseEnum", memberPayload.causeEnum());
    Packet catalogMember = P12BinaryWireCodec.encodeS2c(0x2926, memberMap);
    expect(
        Arrays.equals(memberPacket.body(), catalogMember.body()),
        "0x2926 bytes diverge from p12_s2c_catalog.tsv");
    expect(
        L020GuildPushCodec.decodeMemberInfoChanged(memberPacket).equals(memberPayload),
        "0x2926 round-trip mismatch");

    var contribPayload = new L020GuildPushCodec.NoticeGuildContribution("HeroAlpha", 250L);
    Packet contribPacket = L020GuildPushCodec.encodeNoticeGuildContribution(contribPayload);
    Packet catalogContrib =
        P12BinaryWireCodec.encodeS2c(
            0xBE91, Map.of("PlayerId", "HeroAlpha", "DeltaPoint", 250L));
    expect(
        Arrays.equals(contribPacket.body(), catalogContrib.body()),
        "0xBE91 bytes diverge from p12_s2c_catalog.tsv");
    expect(
        L020GuildPushCodec.decodeNoticeGuildContribution(contribPacket).equals(contribPayload),
        "0xBE91 round-trip mismatch");

    var noticePayload =
        new L020GuildPushCodec.GuildNoticeChanged(
            "StarGuild", "GuildMaster", "机密公告", "今晚20点集结");
    Packet noticePacket = L020GuildPushCodec.encodeGuildNoticeChanged(noticePayload);
    Map<String, Object> noticeMap = new LinkedHashMap<>();
    noticeMap.put("guildId", noticePayload.guildId());
    noticeMap.put("playerId", noticePayload.playerId());
    noticeMap.put("title", noticePayload.title());
    noticeMap.put("content", noticePayload.content());
    Packet catalogNotice = P12BinaryWireCodec.encodeS2c(0xE33B, noticeMap);
    expect(
        Arrays.equals(noticePacket.body(), catalogNotice.body()),
        "0xE33B bytes diverge from p12_s2c_catalog.tsv");
    expect(
        L020GuildPushCodec.decodeGuildNoticeChanged(noticePacket).equals(noticePayload),
        "0xE33B round-trip mismatch");

    Map<String, Object> decodedNotice =
        P12BinaryWireCodec.decodeS2c(0xE33B, noticePacket.body());
    expect("机密公告".equals(decodedNotice.get("title")), "P12 decodeS2c title mismatch");
  }

  private static void installGuildSchemaAndTriggers(Connection connection) throws Exception {
    try (Statement st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT NOT NULL"
              + " UNIQUE,promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,level"
              + " INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL DEFAULT 30,novice INTEGER"
              + " NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT NOT NULL"
              + " DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT NOT NULL"
              + " DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,"
              + "grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT NOT NULL DEFAULT '',"
              + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0,"
              + "joined_at INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE character_fatigue(character_id INTEGER PRIMARY KEY,business_day TEXT NOT"
              + " NULL,base_spent INTEGER NOT NULL DEFAULT 0,membership_spent INTEGER NOT NULL"
              + " DEFAULT 0)");
      st.execute(
          "CREATE TABLE p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1),fatigue INTEGER NOT NULL,"
              + "sp INTEGER NOT NULL,skill TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE p3_guild_level(level INTEGER PRIMARY KEY,threshold INTEGER NOT NULL"
              + " UNIQUE)");
      st.execute(
          "CREATE TABLE p3_guild_xp(gid INTEGER PRIMARY KEY REFERENCES game_guild(id) ON DELETE"
              + " CASCADE,xp INTEGER NOT NULL CHECK(xp BETWEEN 0 AND 2147483647))");
      String body =
          " INSERT INTO p3_guild_xp(gid,xp) SELECT g.id, (@DELTA@)*r.fatigue FROM guild_member m"
              + " JOIN game_guild g ON g.id=m.guild_id CROSS JOIN p3_guild_rule r WHERE"
              + " m.character_id=NEW.character_id AND g.novice=0 AND (@DELTA@)>0 ON CONFLICT(gid)"
              + " DO UPDATE SET xp=min(2147483647,xp+excluded.xp); END";
      st.execute(
          "CREATE TRIGGER p3_guild_fatigue_i AFTER INSERT ON character_fatigue BEGIN"
              + body.replace("@DELTA@", "NEW.base_spent+NEW.membership_spent"));
      st.execute(
          "CREATE TRIGGER p3_guild_fatigue_u AFTER UPDATE OF"
              + " business_day,base_spent,membership_spent ON character_fatigue BEGIN"
              + body.replace(
                  "@DELTA@",
                  "NEW.base_spent+NEW.membership_spent-CASE WHEN NEW.business_day=OLD.business_day"
                      + " THEN OLD.base_spent+OLD.membership_spent ELSE 0 END"));
      for (String op : List.of("INSERT", "UPDATE OF xp")) {
        st.execute(
            "CREATE TRIGGER p3_guild_level_"
                + op.charAt(0)
                + " AFTER "
                + op
                + " ON p3_guild_xp BEGIN UPDATE game_guild SET level=max(level,coalesce((SELECT"
                + " max(level) FROM p3_guild_level WHERE threshold<=NEW.xp),1)) WHERE id=NEW.gid;"
                + " END");
      }
      st.execute("INSERT INTO p3_guild_rule VALUES(1, 10, 1, 'GUILD_SOLO_PASSIVE')");
      st.execute("INSERT INTO p3_guild_level VALUES(1, 0),(2, 100),(3, 300)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level) VALUES(10,'StarGuild',101,1)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES(101,10,'MASTER')");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES(102,10,'MEMBER')");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES(103,10,'MEMBER')");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES(104,10,'MEMBER')");
    }
  }

  private static Session makeSession(int characterId) {
    Session session = new Session("s-" + characterId, null, Stage.GAME);
    session.characterId(characterId);
    return session;
  }

  private static void testTriggerLevelUpAndCoalescing(
      Database database,
      L020GuildPushModule module,
      AtomicLong clock,
      Map<Integer, List<Packet>> inbox)
      throws Exception {
    module.primeGuildProgress(10L);
    try (Connection conn = database.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO character_fatigue(character_id,business_day,base_spent,membership_spent)"
              + " VALUES(101,'2026-12-30',12,0)");
    }
    int enqueued = module.observeGuildProgress(10L, 101L, "HeroMaster");
    expect(enqueued > 0, "Expected trigger-driven progress push to enqueue frames");
    expect(module.flushDue() == 0, "Frames flushed prematurely before 50ms coalesce window");

    module.publishContribution(
        10L, new L020GuildPushCodec.NoticeGuildContribution("HeroMaster", 30L));
    module.publishGuildNoticeChanged(10L, "StarGuild", "HeroMaster", "升级祝贺", "全员冲刺");

    clock.addAndGet(60L);
    int delivered = module.flushDue();
    expect(delivered == 12, "Expected 3 frames (0x3C05, coalesced 0xBE91, 0xE33B) x 4 members, got " + delivered);
    expect(inbox.getOrDefault(999, List.of()).isEmpty(), "Outsider 999 must receive 0 frames");

    for (int memberId : List.of(101, 102, 103, 104)) {
      List<Packet> packets = inbox.getOrDefault(memberId, List.of());
      expect(packets.size() == 3, "Member " + memberId + " expected 3 frames, got " + packets.size());
      var info = L020GuildPushCodec.decodeMyGuildInfoChanged(packets.get(0));
      var contrib = L020GuildPushCodec.decodeNoticeGuildContribution(packets.get(1));
      var notice = L020GuildPushCodec.decodeGuildNoticeChanged(packets.get(2));
      expect(info.intValue() == 2L, "Expected guild level 2 from trigger, got " + info.intValue());
      expect(contrib.deltaPoint() == 150L, "Expected coalesced delta 120+30=150, got " + contrib.deltaPoint());
      expect("升级祝贺".equals(notice.title()), "Critical 0xE33B notice was not preserved");
    }
    expect(module.stats().coalescedContributions() == 4L, "Expected 4 coalesced 0xBE91 merges");
    inbox.values().forEach(List::clear);
  }

  private static void testAntiEavesdroppingAndRaceWindows(
      Database database,
      L020GuildPushModule module,
      AtomicLong clock,
      Map<Integer, List<Packet>> inbox)
      throws Exception {
    // 1. Race-window A: Enqueue secret notice + info + member change while 102 is still enrolled,
    // then kick 102 (DB delete + onMemberKicked) before window flushes -> 0 frames leaked.
    module.publishGuildNoticeChanged(10L, "StarGuild", "HeroMaster", "机密A", "核心口令");
    module.publishGuildInfoChanged(
        10L,
        new L020GuildPushCodec.MyGuildInfoChanged(
            L020GuildPushCodec.CHANGE_TYPE_INT, L020GuildPushCodec.GUILD_CHANGE_XP, "", false, 200L));
    module.publishMemberInfoChanged(
        10L, "StarGuild", "HeroMaster", L020GuildPushCodec.MEMBER_CHANGE_TITLE, "会长", 1L);

    long epochBeforeKick = module.sessionRevocationEpoch(102L);
    try (Connection conn = database.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM guild_member WHERE character_id=102 AND guild_id=10");
    }
    long epochAfterKick = module.onMemberKicked(10L, 102L);
    expect(epochAfterKick == epochBeforeKick + 1L, "Kick must increment revocation epoch");
    expect(module.sessionDirtyMask(102L) == 0, "Kick must immediately clear guild dirty bits");

    clock.addAndGet(60L);
    module.flushDue();
    expect(inbox.getOrDefault(102, List.of()).isEmpty(), "Kicked member 102 leaked frames in race window A");
    expect(inbox.getOrDefault(101, List.of()).size() == 3, "Enrolled member 101 must receive all 3 frames");
    inbox.values().forEach(List::clear);

    // 2. Subsequent pushes after kick must also leak 0 frames to 102.
    module.publishGuildNoticeChanged(10L, "StarGuild", "HeroMaster", "机密B", "踢人后公告");
    clock.addAndGet(60L);
    module.flushDue();
    expect(inbox.getOrDefault(102, List.of()).isEmpty(), "Kicked member 102 received post-kick notice");
    expect(inbox.getOrDefault(101, List.of()).size() == 1, "Enrolled member 101 must receive post-kick notice");
    inbox.values().forEach(List::clear);

    // 3. Leave guild: 103 leaves, subsequent pushes -> 0 frames to 103.
    try (Connection conn = database.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM guild_member WHERE character_id=103 AND guild_id=10");
    }
    module.onMemberLeft(10L, 103L);
    module.publishGuildNoticeChanged(10L, "StarGuild", "HeroMaster", "机密C", "退会后公告");
    module.publishMemberInfoChanged(
        10L, "StarGuild", "HeroMaster", L020GuildPushCodec.MEMBER_CHANGE_MEMO, "秘密备忘", 2L);
    clock.addAndGet(60L);
    module.flushDue();
    expect(inbox.getOrDefault(103, List.of()).isEmpty(), "Former member 103 leaked frames after leave");
    expect(inbox.getOrDefault(101, List.of()).size() == 2, "Enrolled member 101 must receive 2 frames");
    inbox.values().forEach(List::clear);

    // 4. Race-window B (worst-case): Enqueue frames while 104 is enrolled, then delete 104
    // directly from DB WITHOUT invoking onMemberKicked/onMemberLeft. Barrier 2 dequeue-time
    // read-only SQL membership assertion must block 100% of frames.
    module.publishGuildNoticeChanged(10L, "StarGuild", "HeroMaster", "机密D", "静默退会竞态");
    module.publishGuildInfoChanged(
        10L,
        new L020GuildPushCodec.MyGuildInfoChanged(
            L020GuildPushCodec.CHANGE_TYPE_INT, L020GuildPushCodec.GUILD_CHANGE_LEVEL, "", false, 3L));
    module.publishMemberInfoChanged(
        10L, "StarGuild", "HeroMaster", L020GuildPushCodec.MEMBER_CHANGE_GRADE, "MASTER", 3L);
    long droppedMemBefore = module.stats().droppedByMembership();
    long droppedEpochBefore = module.stats().droppedByEpoch();
    long epoch104Before = module.sessionRevocationEpoch(104L);
    try (Connection conn = database.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM guild_member WHERE character_id=104 AND guild_id=10");
    }
    clock.addAndGet(60L);
    module.flushDue();
    expect(
        inbox.getOrDefault(104, List.of()).isEmpty(),
        "Barrier 2 failed: member 104 leaked frames in unnotified DB race window");
    expect(
        module.stats().droppedByMembership() == droppedMemBefore + 1L,
        "Barrier 2 must catch first frame via live SQL membership check");
    expect(
        module.stats().droppedByEpoch() == droppedEpochBefore + 2L,
        "Barrier 2 auto-revocation must short-circuit remaining 2 frames via epoch check");
    expect(
        module.sessionRevocationEpoch(104L) == epoch104Before + 1L,
        "Barrier 2 must auto-increment revocation epoch on membership loss");
    expect(inbox.getOrDefault(101, List.of()).size() == 3, "Enrolled member 101 must still receive 3 frames");
    inbox.values().forEach(List::clear);

    // 5. Disband guild: delete guild + onGuildDisbanded -> 0 frames to former master 101.
    module.publishGuildNoticeChanged(10L, "StarGuild", "HeroMaster", "解散前排队", "不应送达");
    try (Connection conn = database.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM guild_member WHERE guild_id=10");
      st.execute("DELETE FROM game_guild WHERE id=10");
    }
    module.onGuildDisbanded(10L, List.of(101L));
    module.publishGuildNoticeChanged(10L, "StarGuild", "HeroMaster", "解散后公告", "不应送达");
    clock.addAndGet(60L);
    module.flushDue();
    expect(inbox.getOrDefault(101, List.of()).isEmpty(), "Disbanded guild leaked frames to former master");
  }

  public static void main(String[] args) throws Exception {
    testWireContractByteAlignment();

    Path tempDir = Files.createTempDirectory("l020-guild-push-test");
    Path dbPath = tempDir.resolve("l020_test.db");
    try (Database database = new Database(dbPath.toString())) {
      try (Connection conn = database.open()) {
        installGuildSchemaAndTriggers(conn);
      }
      List<Session> sessions =
          List.of(makeSession(101), makeSession(102), makeSession(103), makeSession(104), makeSession(999));
      Map<Integer, List<Packet>> inbox = new LinkedHashMap<>();
      AtomicLong clock = new AtomicLong(1_000L);
      L020GuildPushModule module =
          new L020GuildPushModule(
              database,
              () -> sessions,
              (session, packet) ->
                  inbox.computeIfAbsent(session.characterId(), ignored -> new ArrayList<>()).add(packet),
              clock::get,
              L020GuildPushModule.DEFAULT_COALESCE_WINDOW_MS);

      testTriggerLevelUpAndCoalescing(database, module, clock, inbox);
      testAntiEavesdroppingAndRaceWindows(database, module, clock, inbox);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir.resolve("l020_test.db-wal"));
      Files.deleteIfExists(tempDir.resolve("l020_test.db-shm"));
      Files.deleteIfExists(tempDir);
    }

    System.out.println("PASS L020GuildIsolationPushTest: 4-opcode wire contract, trigger level-up push, coalescing, and 0-frame leak revocation barrier verified");
  }
}
