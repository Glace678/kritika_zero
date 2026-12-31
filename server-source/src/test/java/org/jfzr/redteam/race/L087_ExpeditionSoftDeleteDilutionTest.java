// 【模块职责】复现 L087 SCENARIO_5 软删除角色稀释远征钻石奖池基线，并验证 L087_ExpeditionAliveGuard 防线过滤、拒入与宽限期恢复契约。
// 【上游入口与下游输出】独立 main 入口，使用隔离临时 SQLite 库驱动 GuildExpeditionService 与 L087_ExpeditionAliveGuard，输出可机器解析的 PASS 断言。
// 【线程模型与不变量】单线程隔离临时目录运行，绝不触碰真实存档或存量业务类；覆盖基线复现、防线分摊、全员软删、恢复即刻生效与极简夹具降级。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L087_ExpeditionAliveGuard 或接线 GuildExpeditionService 后复跑本测试。
package org.jfzr.redteam.race;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.GuildExpeditionService.DiamondSplitResult;
import org.jfzr.pvp.GuildExpeditionService.MemberShare;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.redteam.guards.L087_ExpeditionAliveGuard;

public final class L087_ExpeditionSoftDeleteDilutionTest {
  private static final int GUILD_ID = 9001;
  private static final int ACTIVE_MASTER_ID = 101;
  private static final int ACTIVE_MEM_ID = 102;
  private static final int SOFT_DEL_MEM_ID = 103;
  private static final long DIAMOND_POOL = 1000L;
  private static final String GRACE_DELETE_AT = "2099-01-01 00:00:00";

  private L087_ExpeditionSoftDeleteDilutionTest() {}

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("ASSERTION FAILED: " + message);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int countGuildMembers(Database db, int guildId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM guild_member WHERE guild_id=?")) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "countGuildMembers missing row");
        return rs.getInt(1);
      }
    }
  }

  private static void seedFullFixture(Database db) throws Exception {
    db.applySchema();
    exec(db, "CREATE TABLE IF NOT EXISTS game_guild("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id TEXT UNIQUE NOT NULL, "
        + "master_character_id INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 1, "
        + "capacity INTEGER NOT NULL DEFAULT 20, novice INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE IF NOT EXISTS guild_member("
        + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
        + "grade TEXT NOT NULL, joined_at INTEGER NOT NULL DEFAULT 0)");
    exec(db, "INSERT OR REPLACE INTO account(id,login,password_hash) VALUES(1,'l087-test','x')");
    addChar(db, ACTIVE_MASTER_ID, 1, "ActiveMaster");
    addChar(db, ACTIVE_MEM_ID, 2, "ActiveMem");
    addChar(db, SOFT_DEL_MEM_ID, 3, "SoftDelMem");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice) "
        + "VALUES(" + GUILD_ID + ",'L087Guild'," + ACTIVE_MASTER_ID + ",5,20,0)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
        + "(" + ACTIVE_MASTER_ID + "," + GUILD_ID + ",'MASTER',1),"
        + "(" + ACTIVE_MEM_ID + "," + GUILD_ID + ",'NORMAL',2),"
        + "(" + SOFT_DEL_MEM_ID + "," + GUILD_ID + ",'NORMAL',3)");
    try (Connection conn = db.open()) {
      GuildExpeditionService.ensureSchema(conn);
    }
  }

  private static void addChar(Database db, int id, int slot, String name) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) "
                + "VALUES(?,1,?,?,1,99,0,5000)")) {
      ps.setInt(1, id);
      ps.setInt(2, slot);
      ps.setString(3, name);
      ps.executeUpdate();
    }
  }

  private static long createScenario5Run(P12WaveStateDao dao, int stageHash) {
    long runId = GuildExpeditionService.startExpedition(dao, GUILD_ID, "L087Guild", stageHash, 1000L);
    require(runId > 0L, "startExpedition must succeed for stageHash=" + stageHash);
    GuildExpeditionService.recordBossDamage(dao, runId, ACTIVE_MASTER_ID, "ActiveMaster", 400L);
    GuildExpeditionService.recordBossDamage(dao, runId, ACTIVE_MEM_ID, "ActiveMem", 300L);
    long rem = GuildExpeditionService.recordBossDamage(dao, runId, SOFT_DEL_MEM_ID, "SoftDelMem", 300L);
    require(rem == 0L, "boss must be defeated with 400+300+300=1000 damage");
    return runId;
  }

  private static List<MemberShare> computeHamiltonSplit(
      List<MemberShare> raw, long totalDamage, long diamondPool) {
    record Remainder(int index, long rem, long dmg, int charId) {}
    long[] floors = new long[raw.size()];
    long allocated = 0L;
    List<Remainder> rems = new ArrayList<>(raw.size());
    for (int i = 0; i < raw.size(); i++) {
      MemberShare m = raw.get(i);
      BigInteger prod = BigInteger.valueOf(diamondPool).multiply(BigInteger.valueOf(m.damageDealt()));
      BigInteger[] qr = prod.divideAndRemainder(BigInteger.valueOf(totalDamage));
      floors[i] = qr[0].longValueExact();
      allocated += floors[i];
      rems.add(new Remainder(i, qr[1].longValueExact(), m.damageDealt(), m.characterId()));
    }
    long leftover = diamondPool - allocated;
    rems.sort(Comparator.comparingLong(Remainder::rem).reversed()
        .thenComparing(Comparator.comparingLong(Remainder::dmg).reversed())
        .thenComparingInt(Remainder::charId));
    for (int i = 0; i < leftover; i++) {
      floors[rems.get(i).index()]++;
    }
    List<MemberShare> result = new ArrayList<>(raw.size());
    for (int i = 0; i < raw.size(); i++) {
      MemberShare m = raw.get(i);
      result.add(new MemberShare(m.characterId(), m.playerName(), m.damageDealt(), floors[i]));
    }
    return result;
  }

  private static Map<Integer, Long> toDiamondMap(List<MemberShare> shares) {
    Map<Integer, Long> map = new HashMap<>();
    for (MemberShare s : shares) {
      map.put(s.characterId(), s.diamonds());
    }
    return map;
  }

  private static void verifyBaselineScenario5(Database db, P12WaveStateDao dao) throws Exception {
    long runId = createScenario5Run(dao, 5001);
    exec(db, "UPDATE game_character SET delete_at='" + GRACE_DELETE_AT + "' WHERE id=" + SOFT_DEL_MEM_ID);
    require(countGuildMembers(db, GUILD_ID) == 3,
        "72h grace period must preserve all 3 guild_member rows");

    DiamondSplitResult baseline =
        GuildExpeditionService.settleAndDistributeDiamonds(dao, runId, DIAMOND_POOL);
    Map<Integer, Long> awarded = toDiamondMap(baseline.shares());
    require(awarded.size() == 3, "Baseline bug: unpatched service splits across 3 rows");
    require(Long.valueOf(400L).equals(awarded.get(ACTIVE_MASTER_ID)),
        "Baseline bug: ActiveMaster diluted to 400 Dia, got=" + awarded.get(ACTIVE_MASTER_ID));
    require(Long.valueOf(300L).equals(awarded.get(ACTIVE_MEM_ID)),
        "Baseline bug: ActiveMem diluted to 300 Dia, got=" + awarded.get(ACTIVE_MEM_ID));
    require(Long.valueOf(300L).equals(awarded.get(SOFT_DEL_MEM_ID)),
        "Baseline bug: SoftDelMem receives 300 Dia, got=" + awarded.get(SOFT_DEL_MEM_ID));
    System.out.println("PASS [BASELINE_REPRO] SCENARIO_5 confirmed: ActiveMaster=400, ActiveMem=300, SoftDelMem=300 (30% dilution)");
  }

  private static void verifyGuardFilteringAndRejection(Database db, P12WaveStateDao dao)
      throws Exception {
    exec(db, "UPDATE game_character SET delete_at=NULL WHERE id=" + SOFT_DEL_MEM_ID);
    long runId = createScenario5Run(dao, 5002);
    exec(db, "UPDATE game_character SET delete_at='" + GRACE_DELETE_AT + "' WHERE id=" + SOFT_DEL_MEM_ID);
    String weekKey = RaidInstanceService.weekKey(Instant.now());

    try (Connection conn = db.open()) {
      List<MemberShare> filtered =
          L087_ExpeditionAliveGuard.loadAliveRawContributions(conn, runId, GUILD_ID, 5002, weekKey);
      require(filtered.size() == 2, "Guard must exclude soft-deleted contributor; size=" + filtered.size());
      long totalDamage = filtered.stream().mapToLong(MemberShare::damageDealt).sum();
      require(totalDamage == 700L, "Filtered active totalDamage must be 700, got=" + totalDamage);

      List<MemberShare> shares = computeHamiltonSplit(filtered, totalDamage, DIAMOND_POOL);
      Map<Integer, Long> awarded = toDiamondMap(shares);
      require(Long.valueOf(571L).equals(awarded.get(ACTIVE_MASTER_ID)),
          "Guard split: ActiveMaster must receive 571 Dia, got=" + awarded.get(ACTIVE_MASTER_ID));
      require(Long.valueOf(429L).equals(awarded.get(ACTIVE_MEM_ID)),
          "Guard split: ActiveMem must receive 429 Dia, got=" + awarded.get(ACTIVE_MEM_ID));
      require(!awarded.containsKey(SOFT_DEL_MEM_ID), "Guard split: SoftDelMem must receive 0 Dia");

      require(L087_ExpeditionAliveGuard.isAliveGuildMember(conn, GUILD_ID, ACTIVE_MASTER_ID),
          "ActiveMaster must pass isAliveGuildMember");
      require(L087_ExpeditionAliveGuard.isAliveGuildMember(conn, GUILD_ID, ACTIVE_MEM_ID),
          "ActiveMem must pass isAliveGuildMember");
      require(!L087_ExpeditionAliveGuard.isAliveGuildMember(conn, GUILD_ID, SOFT_DEL_MEM_ID),
          "SoftDelMem must fail isAliveGuildMember");

      L087_ExpeditionAliveGuard.requireAliveMemberOrThrow(conn, GUILD_ID, ACTIVE_MASTER_ID);
      boolean rejected = false;
      try {
        L087_ExpeditionAliveGuard.requireAliveMemberOrThrow(conn, GUILD_ID, SOFT_DEL_MEM_ID);
      } catch (BusinessRejectionException expected) {
        rejected = true;
      }
      require(rejected, "SoftDelMem must be rejected by requireAliveMemberOrThrow (100% rejection)");
    }
    System.out.println("PASS [GUARD_FILTER] L087_ExpeditionAliveGuard split: ActiveMaster=571, ActiveMem=429, SoftDelMem=EXCLUDED (0% dilution)");
  }

  private static void verifyEdgeCasesAllSoftDeletedAndRestore(Database db, P12WaveStateDao dao)
      throws Exception {
    exec(db, "UPDATE game_character SET delete_at=NULL");
    long runId = createScenario5Run(dao, 5003);
    String weekKey = RaidInstanceService.weekKey(Instant.now());

    exec(db, "UPDATE game_character SET delete_at='" + GRACE_DELETE_AT + "'");
    try (Connection conn = db.open()) {
      List<MemberShare> empty =
          L087_ExpeditionAliveGuard.loadAliveRawContributions(conn, runId, GUILD_ID, 5003, weekKey);
      require(empty.isEmpty(), "All soft-deleted contributors must yield empty contribution list");
    }

    exec(db, "UPDATE game_character SET delete_at=NULL WHERE id=" + SOFT_DEL_MEM_ID);
    try (Connection conn = db.open()) {
      require(L087_ExpeditionAliveGuard.isAliveGuildMember(conn, GUILD_ID, SOFT_DEL_MEM_ID),
          "Restored SoftDelMem must immediately regain alive membership");
      L087_ExpeditionAliveGuard.requireAliveMemberOrThrow(conn, GUILD_ID, SOFT_DEL_MEM_ID);
      List<MemberShare> restored =
          L087_ExpeditionAliveGuard.loadAliveRawContributions(conn, runId, GUILD_ID, 5003, weekKey);
      require(restored.size() == 1 && restored.getFirst().characterId() == SOFT_DEL_MEM_ID,
          "Restored SoftDelMem must immediately reappear in loadAliveRawContributions");
    }
    System.out.println("PASS [EDGE_CASES] All-soft-deleted returns empty list & grace-period restore immediately recovers eligibility");
  }

  private static void verifyMinimalFixtureSafeDegradation(Path dir) throws Exception {
    try (Database minDb = new Database(dir.resolve("minimal.db").toString())) {
      exec(minDb, "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, grade TEXT NOT NULL)");
      exec(minDb, "INSERT INTO guild_member VALUES(201, 77, 'MASTER')");
      try (Connection conn = minDb.open()) {
        GuildExpeditionService.ensureSchema(conn);
        String clause = L087_ExpeditionAliveGuard.aliveCharacterJoinClause(conn, "gm");
        require(clause.isEmpty(), "Minimal fixture without game_character must safely degrade to empty join clause");
        require(L087_ExpeditionAliveGuard.isAliveGuildMember(conn, 77, 201),
            "Minimal fixture must still validate guild_member rows");
      }
    }
    System.out.println("PASS [MINIMAL_FIXTURE] Safe degradation confirmed when game_character table is absent");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l087-expedition-soft-delete-");
    try (Database db = new Database(dir.resolve("l087.db").toString())) {
      seedFullFixture(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyBaselineScenario5(db, dao);
      verifyGuardFilteringAndRejection(db, dao);
      verifyEdgeCasesAllSoftDeletedAndRestore(db, dao);
      verifyMinimalFixtureSafeDegradation(dir);
    }
    System.out.println("ALL L087 EXPEDITION SOFT-DELETE DILUTION CHECKS PASSED");
  }
}
