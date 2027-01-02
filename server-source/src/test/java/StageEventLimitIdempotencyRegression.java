// 【模块职责】验证 StageEventLimitStore 主城票据幂等复用、跨关卡冲突拒绝、离图回城防死锁及 0/-1 额度语义。
// 【上游入口与下游输出】在独立临时 SQLite 库中经 P12WaveRouter 派发 0x81A0/0xD9DC/0xEB76 并核验落库与回包。
// 【线程模型与不变量】单 JVM 隔离临时库，测试结束恢复时钟并清理临时文件，不触碰玩家存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 StageEventLimitStore 限次或主城预占会话状态机后运行本回归。

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class StageEventLimitIdempotencyRegression {
  private static int assertions;

  private StageEventLimitIdempotencyRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("StageEventLimitIdempotencyRegression failed: " + label);
    }
  }

  private static Session makeTownSession(int charId, long accountId, int serial, String townStage) {
    Session session = new Session("event-idem-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(serial);
    session.account("Acct" + accountId);
    session.currentStage(townStage);
    return session;
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "dispatched op=0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "single reply for op=0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    if (opcode == P12CombatStageService.OP_LIST_ACCOUNT_STAGE_LIMIT) {
      return decodeLimitListReply(schema, sink.get(0).body());
    }
    return P12BinaryWireCodec.decodeReply(schema, sink.get(0).body());
  }

  private static Map<String, Object> decodeLimitListReply(
      P12BinaryWireCodec.RouteSchema schema, byte[] body) {
    PacketReader reader = new PacketReader(body);
    LinkedHashMap<String, Object> decoded = new LinkedHashMap<>();
    for (P12BinaryWireCodec.FieldSpec field : schema.fields()) {
      switch (field.type()) {
        case "u32", "i32" -> decoded.put(field.name(), reader.u32());
        case "u64", "i64" -> decoded.put(field.name(), reader.u64());
        case "map" -> {
          check(reader.u16() == field.tag16(), "map tag " + field.name());
          check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "map type " + field.name());
          int count = (int) reader.u32();
          LinkedHashMap<String, Long> map = new LinkedHashMap<>();
          for (int i = 0; i < count; i++) {
            String key = readWideString(reader);
            long val = reader.u32();
            map.put(key, val);
          }
          decoded.put(field.name(), map);
        }
        default -> throw new IllegalArgumentException("Unexpected field type: " + field.type());
      }
    }
    check(reader.remaining() == 0, "no trailing bytes in 0xD9DC reply");
    return decoded;
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    check(codeUnits >= 1 && codeUnits * 2 <= reader.remaining(), "valid wstring len");
    byte[] raw = reader.bytes(codeUnits * 2);
    check(raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0, "null terminated wstring");
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Long> asLongMap(Map<String, Object> decoded, String key) {
    Object value = decoded.get(key);
    return value instanceof Map<?, ?> map ? (Map<String, Long>) map : Map.of();
  }

  private static long readSessionStartedAt(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT started_at FROM g12_npc_hunting_session WHERE character_id = ? AND state = 'ACTIVE'")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static String readSessionStage(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT stage_key, state FROM g12_npc_hunting_session WHERE character_id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) + ":" + rs.getString(2) : "";
      }
    }
  }

  private static void verifyTownIdempotencyConflictTtlAndPostCombatReturn(
      Database db, P12WaveStateDao dao) throws Exception {
    Instant t0 = Instant.parse("2026-12-28T10:00:00Z");
    StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));

    StageEventLimitStore.configureStageLimitRule(dao, "Event_TownIdem", 1, 5, true, 10);
    StageEventLimitStore.configureStageLimitRule(dao, "Event_TownOther", 3, 10, true, 10);
    StageEventLimitStore.configureStageLimitRule(dao, "Event_TownTtl", 3, 10, true, 10);
    StageEventLimitStore.configureStageLimitRule(dao, "Event_CombatArena", 3, 10, true, 10);

    Session hero = makeTownSession(501, 7501L, 5010, "Ep01Village01");
    byte[] idemBody = RoleListBuilder.wstr("Event_TownIdem");
    byte[] idemLowerBody = RoleListBuilder.wstr("event_townidem");
    byte[] otherBody = RoleListBuilder.wstr("Event_TownOther");

    // 1. First 0x81A0 in town succeeds and deducts 1 daily/weekly quota
    check(
        Boolean.TRUE.equals(
            dispatchAndDecode(db, hero, P12CombatStageService.OP_START_EVENT_STAGE, idemBody)
                .get("IsValidationPass")),
        "first 0x81A0 in town succeeds");
    long initialStartedAt = readSessionStartedAt(db, 501);
    check(initialStartedAt == t0.toEpochMilli(), "ACTIVE session records initial started_at");

    // 2. Replay 0x81A0 in town (exact + case-insensitive) reuses ticket idempotently even at dailyLimit=1
    StageEventLimitStore.useClock(Clock.fixed(t0.plusSeconds(15), ZoneOffset.UTC));
    check(
        Boolean.TRUE.equals(
            dispatchAndDecode(db, hero, P12CombatStageService.OP_START_EVENT_STAGE, idemBody)
                .get("IsValidationPass")),
        "second 0x81A0 in town reuses active ticket idempotently");
    check(
        Boolean.TRUE.equals(
            dispatchAndDecode(db, hero, P12CombatStageService.OP_START_EVENT_STAGE, idemLowerBody)
                .get("IsValidationPass")),
        "case-insensitive 0x81A0 replay in town reuses active ticket idempotently");

    StageEventLimitStore.AccountStageLimitSnapshot snapAfterReplay =
        StageEventLimitStore.listAccountLimits(dao, 7501L, t0.plusSeconds(15));
    check(
        Integer.valueOf(1).equals(snapAfterReplay.dailyUsed().get("Event_TownIdem"))
            && Integer.valueOf(1).equals(snapAfterReplay.weeklyUsed().get("Event_TownIdem")),
        "town replay deducts daily/weekly quota only once");
    check(
        dao.loadProgressionLevel(501, "event_stage_runs", 0) == 1,
        "town replay does not double-increment event_stage_runs");
    check(
        readSessionStartedAt(db, 501) == initialStartedAt,
        "town replay keeps original ACTIVE ticket started_at intact");

    Map<String, Object> wireLimits =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_LIST_ACCOUNT_STAGE_LIMIT, new byte[0]);
    check(
        Long.valueOf(1L).equals(asLongMap(wireLimits, "DailyList").get("Event_TownIdem"))
            && Long.valueOf(1L).equals(asLongMap(wireLimits, "WeeklyList").get("Event_TownIdem")),
        "0xD9DC wire reply matches single deducted quota");

    // 3. Cross-stage 0x81A0 while holding active town ticket must be rejected
    check(
        Boolean.FALSE.equals(
            dispatchAndDecode(db, hero, P12CombatStageService.OP_START_EVENT_STAGE, otherBody)
                .get("IsValidationPass")),
        "cross-stage 0x81A0 rejected while holding town reservation");
    check(
        "Event_TownIdem:ACTIVE".equals(readSessionStage(db, 501)),
        "cross-stage rejection preserves original ACTIVE town reservation");
    check(
        !StageEventLimitStore.listAccountLimits(dao, 7501L, t0.plusSeconds(15))
            .dailyUsed()
            .containsKey("Event_TownOther"),
        "cross-stage rejection consumes zero quota for target stage");

    // 4. TTL expiration while still in town expires old ticket and allows fresh open (and new quota)
    Session ttlHero = makeTownSession(502, 7502L, 5020, "Ep01Village01");
    byte[] ttlBody = RoleListBuilder.wstr("Event_TownTtl");
    StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));
    check(
        Boolean.TRUE.equals(
            dispatchAndDecode(db, ttlHero, P12CombatStageService.OP_START_EVENT_STAGE, ttlBody)
                .get("IsValidationPass")),
        "ttlHero opens initial town ticket");
    Instant expiredAt = t0.plusMillis(StageEventLimitStore.HUNTING_SESSION_TTL_MS);
    StageEventLimitStore.useClock(Clock.fixed(expiredAt, ZoneOffset.UTC));
    check(
        Boolean.TRUE.equals(
            dispatchAndDecode(db, ttlHero, P12CombatStageService.OP_START_EVENT_STAGE, ttlBody)
                .get("IsValidationPass")),
        "town ticket expires past TTL and re-opens cleanly");
    check(
        readSessionStartedAt(db, 502) == expiredAt.toEpochMilli(),
        "post-TTL re-open creates fresh ACTIVE session timestamp");
    StageEventLimitStore.AccountStageLimitSnapshot ttlSnap =
        StageEventLimitStore.listAccountLimits(dao, 7502L, expiredAt);
    check(
        Integer.valueOf(2).equals(ttlSnap.dailyUsed().get("Event_TownTtl"))
            && Integer.valueOf(2).equals(ttlSnap.weeklyUsed().get("Event_TownTtl")),
        "post-TTL re-open consumes 2nd daily/weekly quota");

    // 5. Post-combat return to town must expire orphaned ACTIVE session (no deadlock)
    Session combatHero = makeTownSession(503, 7503L, 5030, "Ep01Village01");
    byte[] combatBody = RoleListBuilder.wstr("Event_CombatArena");
    StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));
    check(
        Boolean.TRUE.equals(
            dispatchAndDecode(db, combatHero, P12CombatStageService.OP_START_EVENT_STAGE, combatBody)
                .get("IsValidationPass")),
        "combatHero opens initial town ticket");

    // Enter combat dungeon (leaveStageRoom + dungeon stage)
    combatHero.leaveStageRoom();
    combatHero.currentStage("Event_CombatArena");
    combatHero.dungeonRunId("run-503-1");
    check(
        Boolean.FALSE.equals(
            dispatchAndDecode(db, combatHero, P12CombatStageService.OP_START_EVENT_STAGE, combatBody)
                .get("IsValidationPass")),
        "duplicate 0x81A0 while inside combat dungeon is rejected");

    // Abandon mid-run and return to town without 0xEB76
    combatHero.leaveStageRoom();
    combatHero.dungeonRunId(null);
    combatHero.currentStage("Ep01Village01");
    StageEventLimitStore.useClock(Clock.fixed(t0.plusSeconds(30), ZoneOffset.UTC));
    check(
        Boolean.TRUE.equals(
            dispatchAndDecode(db, combatHero, P12CombatStageService.OP_START_EVENT_STAGE, combatBody)
                .get("IsValidationPass")),
        "returning to town after entering combat expires orphaned session and allows re-entry");
    StageEventLimitStore.AccountStageLimitSnapshot combatSnap =
        StageEventLimitStore.listAccountLimits(dao, 7503L, t0.plusSeconds(30));
    check(
        Integer.valueOf(2).equals(combatSnap.dailyUsed().get("Event_CombatArena"))
            && Integer.valueOf(2).equals(combatSnap.weeklyUsed().get("Event_CombatArena")),
        "post-combat town return consumes fresh quota instead of reusing spent combat ticket");
  }

  private static void verifyZeroLimitRejectionAndUnlimitedSentinel(
      Database db, P12WaveStateDao dao) throws Exception {
    Instant t0 = Instant.parse("2026-12-28T11:00:00Z");
    StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));

    StageEventLimitStore.configureStageLimitRule(dao, "Event_ZeroDaily", 0, 5, true, 1);
    StageEventLimitStore.configureStageLimitRule(dao, "Event_ZeroWeekly", 5, 0, true, 1);
    StageEventLimitStore.configureStageLimitRule(dao, "Event_ZeroBoth", 0, 0, true, 1);
    StageEventLimitStore.configureStageLimitRule(
        dao, "Event_UnlimitedDaily", StageEventLimitStore.UNLIMITED_STAGE_LIMIT, 2, true, 1);
    StageEventLimitStore.configureStageLimitRule(
        dao,
        "Event_UnlimitedBoth",
        StageEventLimitStore.UNLIMITED_STAGE_LIMIT,
        StageEventLimitStore.UNLIMITED_STAGE_LIMIT,
        true,
        1);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO g12_account_stage_limit_rule "
              + "(stage_key, daily_limit, weekly_limit, enabled, min_level) "
              + "VALUES ('Event_InvalidNeg', -2, 5, 1, 1)");
    }

    Session tester = makeTownSession(504, 7504L, 5040, "Ep01Village01");

    // 1. Zero daily, zero weekly, both zero, and invalid negative (< -1) must all be rejected
    for (String blockedStage :
        List.of("Event_ZeroDaily", "Event_ZeroWeekly", "Event_ZeroBoth", "Event_InvalidNeg")) {
      check(
          Boolean.FALSE.equals(
              dispatchAndDecode(
                      db,
                      tester,
                      P12CombatStageService.OP_START_EVENT_STAGE,
                      RoleListBuilder.wstr(blockedStage))
                  .get("IsValidationPass")),
          blockedStage + " strictly rejected");
    }
    check(
        StageEventLimitStore.listAccountLimits(dao, 7504L, t0).dailyUsed().isEmpty(),
        "zero/invalid limit rejections consume zero quota");

    // 2. Explicit -1 daily with weeklyLimit=2 allows 2 distinct runs then blocks 3rd by weekly limit
    byte[] unlimitedDailyBody = RoleListBuilder.wstr("Event_UnlimitedDaily");
    for (int run = 1; run <= 2; run++) {
      check(
          Boolean.TRUE.equals(
              dispatchAndDecode(
                      db, tester, P12CombatStageService.OP_START_EVENT_STAGE, unlimitedDailyBody)
                  .get("IsValidationPass")),
          "unlimited daily run " + run + "/2 allowed");
      dispatchAndDecode(
          db,
          tester,
          P12CombatStageService.OP_NPC_HUNTING_END,
          new PacketWriter().u32(2).toByteArray());
    }
    check(
        Boolean.FALSE.equals(
            dispatchAndDecode(
                    db, tester, P12CombatStageService.OP_START_EVENT_STAGE, unlimitedDailyBody)
                .get("IsValidationPass")),
        "unlimited daily still enforces weeklyLimit=2 on 3rd run");

    // 3. Explicit -1 for both daily and weekly allows repeated runs
    byte[] unlimitedBothBody = RoleListBuilder.wstr("Event_UnlimitedBoth");
    for (int run = 1; run <= 4; run++) {
      check(
          Boolean.TRUE.equals(
              dispatchAndDecode(
                      db, tester, P12CombatStageService.OP_START_EVENT_STAGE, unlimitedBothBody)
                  .get("IsValidationPass")),
          "unlimited both run " + run + " allowed");
      dispatchAndDecode(
          db,
          tester,
          P12CombatStageService.OP_NPC_HUNTING_END,
          new PacketWriter().u32(2).toByteArray());
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-event-limit-idem-");
    Path dbPath = dir.resolve("event_limit.db");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS game_character ("
                + "id INTEGER PRIMARY KEY, account_id INTEGER, level INTEGER, "
                + "exp INTEGER NOT NULL DEFAULT 0, gold INTEGER NOT NULL DEFAULT 0)");
        st.execute(
            "INSERT OR REPLACE INTO game_character(id, account_id, level) VALUES "
                + "(501, 7501, 60), (502, 7502, 60), (503, 7503, 60), (504, 7504, 60)");
      }
      verifyTownIdempotencyConflictTtlAndPostCombatReturn(db, dao);
      verifyZeroLimitRejectionAndUnlimitedSentinel(db, dao);
      System.out.println("PASS StageEventLimitIdempotencyRegression checks=" + assertions);
    } finally {
      StageEventLimitStore.resetClock();
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }
}
