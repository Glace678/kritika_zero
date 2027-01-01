// 【模块职责】离线验证 L005 公会技能 3 字节包尾双兼容解码、0x6CCE/0x7E87 逐字节编码及 16 线程并发 SP 守恒。
// 【上游入口与下游输出】直接调用 L005GuildSkillCodec、L005GuildSkillDispatcher 与共享 SqliteWriteBatchEngine 校验 SQLite 持久化与回包。
// 【线程模型与不变量】每次运行使用独占临时库；16 线程并发压测全程断言 0 <= usedSp <= maxSp 且无负数或双倍返还。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 L005 编解码或分发逻辑后运行本测试及 GuildSkillAndRenameRegression。

package org.jfzr.expansion;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l005.L005GuildAuthorityGuard;
import org.jfzr.expansion.l005.L005GuildSkillCodec;
import org.jfzr.expansion.l005.L005GuildSkillDispatcher;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L005GuildSkillWireAndConcurrencyTest {
  private static final byte[] CLIENT_TAIL = new byte[] {0x11, 0x22, 0x33};
  private static final int CONCURRENCY_THREADS = 16;
  private static final int OPS_PER_THREAD = 25;

  private L005GuildSkillWireAndConcurrencyTest() {}

  public static void main(String[] args) throws Exception {
    verifyWideArgsDecoding();
    verifyS2cPacketBytesAndRoundTrip();
    Path dir = Files.createTempDirectory("l005-guild-skill-");
    try {
      verifyDispatcherLifecycleWithTailAndRaw(dir);
      verifyGuardsExpiryAndSingleQueryBroadcast(dir);
      verifySixteenThreadSpConservation(dir);
    } finally {
      deleteTree(dir);
    }
    System.out.println(
        "PASS L005GuildSkillWireAndConcurrencyTest: tail/raw decode, 0x6CCE/0x7E87 wire bytes, 16-thread SP conservation");
  }

  private static void verifyWideArgsDecoding() {
    // 0/1/2 参数 + 3 字节客户端包尾
    check(List.of().equals(L005GuildSkillCodec.decodeWideArgsWithTail(CLIENT_TAIL)),
        "0-arg + 3B tail must decode to empty list");
    check(List.of("GUILD_ATK_01").equals(
            L005GuildSkillCodec.decodeWideArgsWithTail(wstrWithTail("GUILD_ATK_01"))),
        "1-arg + 3B tail must decode to [GUILD_ATK_01]");
    check(List.of("AlphaGuild", "GUILD_ATK_01").equals(
            L005GuildSkillCodec.decodeWideArgsWithTail(wstrWithTail("AlphaGuild", "GUILD_ATK_01"))),
        "2-arg + 3B tail must decode to [AlphaGuild, GUILD_ATK_01]");
    check(List.of("").equals(L005GuildSkillCodec.decodeWideArgsWithTail(wstrWithTail(""))),
        "empty 1-arg + 3B tail must decode to [\"\"]");

    // 裸流（无 3 字节尾）向后兼容
    check(List.of().equals(L005GuildSkillCodec.decodeWideArgsWithTail(null)),
        "null body must decode to empty list");
    check(List.of().equals(L005GuildSkillCodec.decodeWideArgsWithTail(new byte[0])),
        "empty raw body must decode to empty list");
    check(List.of("GUILD_ATK_01").equals(
            L005GuildSkillCodec.decodeWideArgsWithTail(wstrRaw("GUILD_ATK_01"))),
        "1-arg raw stream must decode");
    check(List.of("AlphaGuild", "GUILD_DEF_01").equals(
            L005GuildSkillCodec.decodeWideArgsWithTail(wstrRaw("AlphaGuild", "GUILD_DEF_01"))),
        "2-arg raw stream must decode");

    // 异常畸形包拒绝（2 字节残尾、4 字节垃圾尾、截断宽串、3 参数）
    check(L005GuildSkillCodec.decodeWideArgsWithTail(new byte[] {0x01, 0x02}) == null,
        "2B stray bytes must return null");
    check(L005GuildSkillCodec.decodeWideArgsWithTail(concat(wstrRaw("GUILD_ATK_01"), new byte[] {1, 2})) == null,
        "1-arg + 2B tail must return null");
    check(L005GuildSkillCodec.decodeWideArgsWithTail(concat(wstrRaw("GUILD_ATK_01"), new byte[] {1, 2, 3, 4})) == null,
        "1-arg + 4B garbage must return null");
    check(L005GuildSkillCodec.decodeWideArgsWithTail(new byte[] {0x05, 0x00, 0x41, 0x00}) == null,
        "truncated wstring must return null");
    check(L005GuildSkillCodec.decodeWideArgsWithTail(wstrWithTail("A", "B", "C")) == null,
        "3-arg payload must return null");
  }

  private static void verifyS2cPacketBytesAndRoundTrip() {
    // 0x6CCE ChangeGuildSkillInfo: GuildId|wstring + SkillId|wstring + SkillLevel|u32
    Packet change = L005GuildSkillCodec.encodeChangeGuildSkillInfo("AlphaGuild", "GUILD_ATK_01", 2);
    check(change.opcode() == 0x6CCE, "0x6CCE opcode");
    byte[] expectedChange = buildExpectedChangeBytes("AlphaGuild", "GUILD_ATK_01", 2);
    check(Arrays.equals(expectedChange, change.body()), "0x6CCE exact wire bytes match");

    Map<String, Object> decodedChange = P12BinaryWireCodec.decodeS2c(0x6CCE, change.body());
    check("AlphaGuild".equals(decodedChange.get("GuildId")), "0x6CCE decoded GuildId");
    check("GUILD_ATK_01".equals(decodedChange.get("SkillId")), "0x6CCE decoded SkillId");
    check(Long.valueOf(2L).equals(decodedChange.get("SkillLevel")), "0x6CCE decoded SkillLevel");

    // 0x7E87 GuildSkillPointUseFailed: Result|i32
    Packet failed = L005GuildSkillCodec.encodeSkillPointUseFailed(4);
    check(failed.opcode() == 0x7E87, "0x7E87 opcode");
    byte[] expectedFailed = new byte[] {0x04, 0x00, 0x00, 0x00};
    check(Arrays.equals(expectedFailed, failed.body()), "0x7E87 exact wire bytes match");

    Map<String, Object> decodedFailed = P12BinaryWireCodec.decodeS2c(0x7E87, failed.body());
    check(Long.valueOf(4L).equals(decodedFailed.get("Result")), "0x7E87 decoded Result");

    // 负数 skillLevel 必须被拒绝
    boolean negRejected = false;
    try {
      L005GuildSkillCodec.encodeChangeGuildSkillInfo("AlphaGuild", "GUILD_ATK_01", -1);
    } catch (IllegalArgumentException expected) {
      negRejected = true;
    }
    check(negRejected, "negative skillLevel must throw IllegalArgumentException");
  }

  private static void verifyDispatcherLifecycleWithTailAndRaw(Path dir) throws Exception {
    Path dbPath = dir.resolve("dispatcher-lifecycle.db");
    try (Database db = new Database(dbPath.toString())) {
      seedGuildDb(db, 3, 1);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session master = session(101, "MasterAcct");
      Session normal = session(103, "NormalAcct");

      // 1. 普通成员带 3 字节尾请求 0x3C2D -> 推送 0x7E87(Result=1)
      List<Packet> pushes = new ArrayList<>();
      Map<String, Object> ov = new LinkedHashMap<>();
      L005GuildSkillDispatcher.handle(null, dao, normal,
          new Packet(GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstrWithTail("GUILD_ATK_01")), ov, pushes::add);
      check(Integer.valueOf(1).equals(ov.get("Result")), "normal learn rejected");
      check(pushes.size() == 1 && pushes.get(0).opcode() == 0x7E87, "normal learn emits 0x7E87");
      check(Long.valueOf(1L).equals(P12BinaryWireCodec.decodeS2c(0x7E87, pushes.get(0).body()).get("Result")),
          "normal learn 0x7E87 Result=1");

      // 2. 会长带 3 字节尾 1 参学习 Lv1 -> 推送 0x6CCE(AlphaGuild, GUILD_ATK_01, 1)
      pushes.clear();
      ov.clear();
      L005GuildSkillDispatcher.handle(null, dao, master,
          new Packet(GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstrWithTail("GUILD_ATK_01")), ov, pushes::add);
      check(Integer.valueOf(0).equals(ov.get("Result")), "master learn Lv1 result=0");
      check(pushes.size() == 1 && pushes.get(0).opcode() == 0x6CCE, "master learn Lv1 emits 0x6CCE");
      Map<String, Object> dec1 = P12BinaryWireCodec.decodeS2c(0x6CCE, pushes.get(0).body());
      check("AlphaGuild".equals(dec1.get("GuildId"))
          && "GUILD_ATK_01".equals(dec1.get("SkillId"))
          && Long.valueOf(1L).equals(dec1.get("SkillLevel")), "Lv1 0x6CCE fields match");

      // 3. 会长带 3 字节尾 2 参学习 Lv2 -> 推送 0x6CCE(AlphaGuild, GUILD_ATK_01, 2)
      pushes.clear();
      ov.clear();
      L005GuildSkillDispatcher.handle(null, dao, master,
          new Packet(GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstrWithTail("AlphaGuild", "GUILD_ATK_01")),
          ov, pushes::add);
      check(Integer.valueOf(0).equals(ov.get("Result")), "master learn Lv2 result=0");
      check(pushes.size() == 1 && pushes.get(0).opcode() == 0x6CCE, "master learn Lv2 emits 0x6CCE");
      check(Long.valueOf(2L).equals(P12BinaryWireCodec.decodeS2c(0x6CCE, pushes.get(0).body()).get("SkillLevel")),
          "Lv2 0x6CCE SkillLevel=2");

      // 4. SP 不足学习 GUILD_DEF_01 -> 推送 0x7E87(Result=4)
      pushes.clear();
      ov.clear();
      L005GuildSkillDispatcher.handle(null, dao, master,
          new Packet(GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstrWithTail("GUILD_DEF_01")), ov, pushes::add);
      check(Integer.valueOf(4).equals(ov.get("Result")), "SP exhausted returns Result=4");
      check(pushes.size() == 1 && pushes.get(0).opcode() == 0x7E87, "SP exhausted emits 0x7E87");
      check(Long.valueOf(4L).equals(P12BinaryWireCodec.decodeS2c(0x7E87, pushes.get(0).body()).get("Result")),
          "SP exhausted 0x7E87 Result=4");

      // 5. 带 3 字节尾续期 0x3D31 -> overrides 完整填充
      ov.clear();
      L005GuildSkillDispatcher.handle(null, dao, master,
          new Packet(GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION, wstrWithTail("GUILD_ATK_01")),
          ov, null);
      check(Integer.valueOf(0).equals(ov.get("Result")), "0x3D31 + 3B tail succeeds");
      check("AlphaGuild".equals(ov.get("GuildId")), "0x3D31 GuildId");
      check(((Number) ov.get("ExpirationTime")).longValue() > 0L, "0x3D31 ExpirationTime > 0");

      // 6. 带 3 字节尾 0 参重置 0x78E9 -> usedSp 清零
      ov.clear();
      L005GuildSkillDispatcher.handle(null, dao, master,
          new Packet(GuildExpeditionService.OP_RESET_GUILD_SKILL, CLIENT_TAIL), ov, null);
      check(Integer.valueOf(0).equals(ov.get("Result")), "0x78E9 0-arg + 3B tail succeeds");
      var snap = SoloGuildProgress.skillSnapshot(db, 10L, System.currentTimeMillis());
      check(snap.usedSp() == 0 && snap.skills().isEmpty(), "0x78E9 clears usedSp and skills");

      // 7. 无包尾裸流依然兼容
      pushes.clear();
      ov.clear();
      L005GuildSkillDispatcher.handle(null, dao, master,
          new Packet(GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstrRaw("GUILD_DEF_01")), ov, pushes::add);
      check(Integer.valueOf(0).equals(ov.get("Result")), "raw stream learn succeeds");
      check(pushes.size() == 1 && pushes.get(0).opcode() == 0x6CCE, "raw stream learn emits 0x6CCE");
    }
  }

  private static void verifyGuardsExpiryAndSingleQueryBroadcast(Path dir) throws Exception {
    Path dbPath = dir.resolve("dispatcher-guards-expiry.db");
    try (Database db = new Database(dbPath.toString())) {
      seedGuildDbWithDeleteAt(db, 5, 1);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session master = session(101, "MasterAcct");
      Session manager = session(102, "ManagerAcct");
      Session normal = session(103, "NormalAcct");
      Session deletedMember = session(104, "DeletedAcct");

      // 1. 空参 0x3C2D 前置拒绝：单播 0x7E87，不跑写事务 DDL（不建 guild_skill_state 表）
      List<Packet> pushes = new ArrayList<>();
      Map<String, Object> ov = new LinkedHashMap<>();
      L005GuildSkillDispatcher.handle(null, dao, master,
          new Packet(GuildExpeditionService.OP_LEARN_GUILD_SKILL, CLIENT_TAIL), ov, pushes::add);
      check(Integer.valueOf(1).equals(ov.get("Result")), "empty 0x3C2D rejected");
      check(pushes.size() == 1 && pushes.get(0).opcode() == 0x7E87, "empty 0x3C2D emits 0x7E87");
      try (Connection conn = db.open()) {
        check(!GuildDao.hasTable(conn, "guild_skill_state"),
            "empty 0x3C2D must not run DDL write tx");
      }

      // 2. 会长学习两个技能：GUILD_ATK_01(随后人工调成已过期) 与 GUILD_DEF_01(未过期)
      ov.clear();
      L005GuildSkillDispatcher.handle(null, dao, master,
          new Packet(GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstrWithTail("GUILD_ATK_01")), ov, null);
      check(Integer.valueOf(0).equals(ov.get("Result")), "master learns GUILD_ATK_01");
      ov.clear();
      L005GuildSkillDispatcher.handle(null, dao, master,
          new Packet(GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstrWithTail("GUILD_DEF_01")), ov, null);
      check(Integer.valueOf(0).equals(ov.get("Result")), "master learns GUILD_DEF_01");

      long pastMs = System.currentTimeMillis() - 60_000L;
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE guild_skill_state SET expiration_time_ms=" + pastMs
            + " WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
      }

      // 3. 软删角色发 0x5CBC 被拒绝且不改库
      ov.clear();
      L005GuildSkillDispatcher.handle(null, dao, deletedMember,
          new Packet(GuildExpeditionService.OP_EXPIRE_GUILD_SKILL, wstrWithTail("AlphaGuild", "")), ov, null);
      check(Integer.valueOf(1).equals(ov.get("Result")), "soft-deleted member 0x5CBC rejected");

      // 4. 存活普通成员发 0x5CBC：仅清理已过期 GUILD_ATK_01，未到期 GUILD_DEF_01 仍为 buff_active=1
      ov.clear();
      L005GuildSkillDispatcher.handle(null, dao, normal,
          new Packet(GuildExpeditionService.OP_EXPIRE_GUILD_SKILL, wstrWithTail("AlphaGuild", "")), ov, null);
      check(Integer.valueOf(0).equals(ov.get("Result")), "normal member 0x5CBC succeeds");
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "SELECT skill_id, buff_active FROM guild_skill_state WHERE guild_id=10")) {
        Map<String, Integer> activeBySkill = new LinkedHashMap<>();
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            activeBySkill.put(rs.getString(1), rs.getInt(2));
          }
        }
        check(Integer.valueOf(0).equals(activeBySkill.get("GUILD_ATK_01")),
            "expired GUILD_ATK_01 swept to buff_active=0 by normal member");
        check(Integer.valueOf(1).equals(activeBySkill.get("GUILD_DEF_01")),
            "unexpired GUILD_DEF_01 must remain buff_active=1");
      }

      // 5. 会长通过 0xCA1A 收回副会长技能权限后，副会长调用 0x3C2D / 0x3D31 / 0x78E9 均被稳定拒绝
      var revokeRes = L005GuildAuthorityGuard.applyAuthorityUpdate(
          db, 10L, 101L,
          Map.of(L005GuildAuthorityGuard.AUTH_KEY_SKILL_MANAGE, L005GuildAuthorityGuard.AUTH_MASK_MASTER),
          System.currentTimeMillis(), null);
      check(revokeRes.accepted(), "master revokes manager skill authority");

      pushes.clear();
      ov.clear();
      L005GuildSkillDispatcher.handle(null, dao, manager,
          new Packet(GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstrWithTail("GUILD_HP_01")), ov, pushes::add);
      check(Integer.valueOf(1).equals(ov.get("Result")), "revoked manager 0x3C2D denied");
      check(pushes.size() == 1 && pushes.get(0).opcode() == 0x7E87, "revoked manager 0x3C2D emits 0x7E87");

      ov.clear();
      L005GuildSkillDispatcher.handle(null, dao, manager,
          new Packet(GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION, wstrWithTail("GUILD_DEF_01")), ov, null);
      check(Integer.valueOf(1).equals(ov.get("Result")), "revoked manager 0x3D31 denied");

      pushes.clear();
      ov.clear();
      L005GuildSkillDispatcher.handle(null, dao, manager,
          new Packet(GuildExpeditionService.OP_RESET_GUILD_SKILL, CLIENT_TAIL), ov, pushes::add);
      check(Integer.valueOf(1).equals(ov.get("Result")), "revoked manager 0x78E9 denied");
      check(pushes.size() == 1 && pushes.get(0).opcode() == 0x7E87, "revoked manager 0x78E9 emits 0x7E87");

      // 6. 单条 SQL 批量查本公会存活成员集合：排除软删角色 104 与其他公会成员 201
      try (Connection conn = db.open()) {
        var aliveIds = L005GuildSkillDispatcher.loadAliveGuildMemberIds(conn, 10L);
        check(aliveIds.equals(java.util.Set.of(101, 102, 103)),
            "single-SQL alive guild members must match {101,102,103}, got " + aliveIds);
      }
    }
  }

  private static void seedGuildDbWithDeleteAt(Database db, int guildLevel, int spPerLevel) throws Exception {
    seedGuildDb(db, guildLevel, spPerLevel);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("ALTER TABLE game_character ADD COLUMN delete_at TEXT");
      st.execute("INSERT INTO game_character(id,name,level,delete_at) VALUES"
          + "(104,'DeletedChar',70,'2026-12-01T00:00:00Z'),"
          + "(201,'OtherGuildChar',70,NULL)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,novice) "
          + "VALUES(20,'BetaGuild',201,5,0)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) "
          + "VALUES(104,10,'NORMAL'),(201,20,'MASTER')");
    }
  }

  private static void verifySixteenThreadSpConservation(Path dir) throws Exception {
    Path dbPath = dir.resolve("concurrency-16t.db");
    int guildLevel = 6; // maxSp = (6 - 1) * 1 = 5
    int maxSp = 5;
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine batchEngine = new SqliteWriteBatchEngine(db, 5, 2)) {
      seedGuildDb(db, guildLevel, 1);
      P12WaveStateDao dao = new P12WaveStateDao(db, batchEngine);
      ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
      CountDownLatch startGate = new CountDownLatch(1);
      AtomicInteger learnOk = new AtomicInteger();
      AtomicInteger resetOk = new AtomicInteger();
      AtomicInteger extendOk = new AtomicInteger();
      List<Future<?>> futures = new ArrayList<>(CONCURRENCY_THREADS);

      try {
        for (int t = 0; t < CONCURRENCY_THREADS; t++) {
          int workerId = t;
          Session actor = session(workerId % 2 == 0 ? 101 : 102, "Officer" + workerId);
          futures.add(pool.submit(() -> runConcurrencyWorker(
              db, dao, actor, workerId, maxSp, startGate, learnOk, resetOk, extendOk)));
        }
        startGate.countDown();
        for (Future<?> f : futures) {
          f.get(30, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
        pool.awaitTermination(10, TimeUnit.SECONDS);
      }

      dao.flush();
      assertSpInvariant(db, maxSp);
      check(learnOk.get() > 0 && resetOk.get() > 0,
          "concurrency stress must execute real learns and resets");

      // 终态重置并验证总点数守恒：归零后可精确重学满 maxSp，再学 1 次必被拒(Result=4)
      Map<String, Object> resetOv = new LinkedHashMap<>();
      L005GuildSkillDispatcher.handle(null, dao, session(101, "MasterAcct"),
          new Packet(GuildExpeditionService.OP_RESET_GUILD_SKILL, CLIENT_TAIL), resetOv, null);
      dao.flush();
      check(Integer.valueOf(0).equals(resetOv.get("Result")), "post-stress reset succeeds");
      var afterReset = SoloGuildProgress.skillSnapshot(db, 10L, System.currentTimeMillis());
      check(afterReset.usedSp() == 0 && afterReset.skills().isEmpty(), "post-stress usedSp == 0");

      String[] refillOrder = {"GUILD_ATK_01", "GUILD_ATK_01", "GUILD_DEF_01", "GUILD_DEF_01", "GUILD_DEF_01"};
      for (String skill : refillOrder) {
        Map<String, Object> ov = new LinkedHashMap<>();
        L005GuildSkillDispatcher.handle(null, dao, session(101, "MasterAcct"),
            new Packet(GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstrWithTail(skill)), ov, null);
        check(Integer.valueOf(0).equals(ov.get("Result")), "refill learn succeeds for " + skill);
      }
      dao.flush();
      var fullSnap = SoloGuildProgress.skillSnapshot(db, 10L, System.currentTimeMillis());
      check(fullSnap.usedSp() == maxSp, "exact maxSp conserved after stress: " + fullSnap.usedSp());

      Map<String, Object> overOv = new LinkedHashMap<>();
      List<Packet> overPush = new ArrayList<>();
      L005GuildSkillDispatcher.handle(null, dao, session(101, "MasterAcct"),
          new Packet(GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstrWithTail("GUILD_HP_01")),
          overOv, overPush::add);
      check(Integer.valueOf(4).equals(overOv.get("Result")), "cannot exceed maxSp after refill");
      check(overPush.size() == 1 && overPush.get(0).opcode() == 0x7E87, "over-budget emits 0x7E87");
    }
  }

  private static void runConcurrencyWorker(
      Database db, P12WaveStateDao dao, Session actor, int workerId, int maxSp,
      CountDownLatch startGate, AtomicInteger learnOk, AtomicInteger resetOk, AtomicInteger extendOk) {
    try {
      startGate.await();
      String[] skills = {"GUILD_ATK_01", "GUILD_DEF_01", "GUILD_HP_01"};
      for (int i = 0; i < OPS_PER_THREAD; i++) {
        int selector = (workerId + i) % 5;
        Map<String, Object> ov = new LinkedHashMap<>();
        if (selector == 0) {
          L005GuildSkillDispatcher.handle(null, dao, actor,
              new Packet(GuildExpeditionService.OP_RESET_GUILD_SKILL, CLIENT_TAIL), ov, null);
          if (Integer.valueOf(0).equals(ov.get("Result"))) {
            resetOk.incrementAndGet();
          }
        } else if (selector == 1) {
          String target = skills[(workerId + i) % skills.length];
          L005GuildSkillDispatcher.handle(null, dao, actor,
              new Packet(GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION, wstrWithTail(target)),
              ov, null);
          if (Integer.valueOf(0).equals(ov.get("Result"))) {
            extendOk.incrementAndGet();
          }
        } else {
          String target = skills[(workerId + i) % skills.length];
          L005GuildSkillDispatcher.handle(null, dao, actor,
              new Packet(GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstrWithTail(target)), ov, null);
          if (Integer.valueOf(0).equals(ov.get("Result"))) {
            learnOk.incrementAndGet();
          }
        }
        assertSpInvariant(db, maxSp);
      }
    } catch (Exception ex) {
      throw new RuntimeException("Concurrency worker " + workerId + " failed", ex);
    }
  }

  private static void assertSpInvariant(Database db, int maxSp) throws Exception {
    var snap = SoloGuildProgress.skillSnapshot(db, 10L, System.currentTimeMillis());
    check(snap.usedSp() >= 0 && snap.usedSp() <= maxSp,
        "SP conservation violated: usedSp=" + snap.usedSp() + ", maxSp=" + maxSp);
    try (Connection conn = db.open()) {
      if (!GuildDao.hasTable(conn, "guild_skill_state")) {
        return;
      }
      try (PreparedStatement ps = conn.prepareStatement(
              "SELECT COALESCE(MIN(level),0), COALESCE(MIN(sp_cost),0), COALESCE(SUM(sp_cost),0) "
                  + "FROM guild_skill_state WHERE guild_id=10");
          ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          int minLevel = rs.getInt(1);
          int minSp = rs.getInt(2);
          int sumSp = rs.getInt(3);
          check(minLevel >= 0 && minSp >= 0, "no negative level/sp_cost");
          check(sumSp >= 0 && sumSp <= maxSp, "DB SUM(sp_cost) within [0, maxSp]: " + sumSp);
        }
      }
    }
  }

  private static byte[] buildExpectedChangeBytes(String guildId, String skillId, int skillLevel) {
    byte[] g = encodeWstrManual(guildId);
    byte[] s = encodeWstrManual(skillId);
    ByteBuffer buf = ByteBuffer.allocate(g.length + s.length + 4).order(ByteOrder.LITTLE_ENDIAN);
    buf.put(g).put(s).putInt(skillLevel);
    return buf.array();
  }

  private static byte[] encodeWstrManual(String text) {
    byte[] utf16 = (text + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    ByteBuffer buf = ByteBuffer.allocate(2 + utf16.length).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort((short) (utf16.length / 2));
    buf.put(utf16);
    return buf.array();
  }

  private static byte[] wstrRaw(String... values) {
    PacketWriter w = new PacketWriter();
    for (String v : values) {
      w.bytes(RoleListBuilder.wstr(v));
    }
    return w.toByteArray();
  }

  private static byte[] wstrWithTail(String... values) {
    return concat(wstrRaw(values), CLIENT_TAIL);
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = Arrays.copyOf(a, a.length + b.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  private static void seedGuildDb(Database db, int guildLevel, int spPerLevel) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL, level INTEGER NOT NULL)");
      st.execute("INSERT INTO game_character VALUES(101,'MasterChar',70),(102,'ManagerChar',70),(103,'NormalChar',70)");
      st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, "
          + "promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 1, "
          + "capacity INTEGER NOT NULL DEFAULT 30, novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0, "
          + "notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '', "
          + "notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,novice) "
          + "VALUES(10,'AlphaGuild',101," + guildLevel + ",0)");
      st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', "
          + "contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) "
          + "VALUES(101,10,'MASTER'),(102,10,'MANAGER'),(103,10,'NORMAL')");
      st.execute("CREATE TABLE p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1), fatigue INTEGER NOT NULL, "
          + "sp INTEGER NOT NULL, skill TEXT NOT NULL)");
      st.execute("INSERT INTO p3_guild_rule VALUES(1,2," + spPerLevel + ",'GUILD_ATK_01')");
      st.execute("CREATE TABLE Skill(src_file TEXT, Id TEXT, SkillDetailInfo_MaxLevel INTEGER, "
          + "SkillDetailInfo_SpToLearn INTEGER, SkillDetailInfo_MinLevelToLearn INTEGER, "
          + "SkillDetailInfo_LearnInterval INTEGER)");
      st.execute("INSERT INTO Skill VALUES"
          + "('Skill/Guild.xml','GUILD_ATK_01',2,1,2,1),"
          + "('Skill/Guild.xml','GUILD_DEF_01',3,1,2,1),"
          + "('Skill/Guild.xml','GUILD_HP_01',3,1,2,1)");
    }
  }

  private static Session session(int charId, String account) {
    Session s = new Session("l005-test-" + charId, null, Stage.GAME);
    s.characterId(charId);
    s.account(account);
    return s;
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("L005GuildSkillWireAndConcurrencyTest failed: " + msg);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
