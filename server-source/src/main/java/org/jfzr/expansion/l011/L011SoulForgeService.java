// 【模块职责】实现 L011 灵魂石原版强化(0x0BA8)、异种升品合成(0x24FC)、分解(0x3913)与穿戴/锁定状态机。
// 【上下游】通过 -Djfzr.l011.soul.enabled 门控接入；读写 p9_souls/p9_soul_slot/p9_goods/game_character 与 l011_* 扩展表。
// 【线程模型与不变量】所有写操作经 L011SoulLockAndConcurrencyGuard 串行 + WriteTxn 条件乐观锁，绝不出现双花或残留。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止弱化去重/锁定/affectedRows==1 校验；改动后跑 L011SoulForgeAndAntiDupeTest。
package org.jfzr.expansion.l011;

import static org.jfzr.expansion.l011.L011SoulLockAndConcurrencyGuard.execUpdate;
import static org.jfzr.expansion.l011.L011SoulLockAndConcurrencyGuard.findFirstFreeSlot;
import static org.jfzr.expansion.l011.L011SoulLockAndConcurrencyGuard.require;
import static org.jfzr.expansion.l011.L011SoulLockAndConcurrencyGuard.requirePositive;
import static org.jfzr.expansion.l011.L011SoulLockAndConcurrencyGuard.scalarLong;
import static org.jfzr.expansion.l011.L011SoulLockAndConcurrencyGuard.syncMissingSlots;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.expansion.l011.L011SoulForgeTables.CombineRule;
import org.jfzr.expansion.l011.L011SoulForgeTables.EnhanceRule;
import org.jfzr.expansion.l011.L011SoulForgeTables.Grade;

/** Vanilla-faithful Kritika soul forge state machine with pity, lock protection, and anti-dupe guards. */
public final class L011SoulForgeService {
  public static final String ENABLED_PROPERTY = "jfzr.l011.soul.enabled";

  private static final String ENHANCE_PITY_DDL =
      "CREATE TABLE IF NOT EXISTS l011_soul_pity("
          + "owner INTEGER NOT NULL, oid INTEGER NOT NULL,"
          + " fail_count INTEGER NOT NULL DEFAULT 0 CHECK(fail_count>=0),"
          + " updated_at INTEGER NOT NULL, PRIMARY KEY(owner,oid))";

  private static final String COMBINE_PITY_DDL =
      "CREATE TABLE IF NOT EXISTS l011_soul_combine_pity("
          + "owner INTEGER NOT NULL, grade TEXT NOT NULL,"
          + " fail_count INTEGER NOT NULL DEFAULT 0 CHECK(fail_count>=0),"
          + " updated_at INTEGER NOT NULL, PRIMARY KEY(owner,grade))";

  private final Database db;
  private final L011SoulLockAndConcurrencyGuard guard;
  private final LongSupplier randomSource;
  private final Clock clock;

  public record EnhanceResult(
      long oid, String kind, Grade grade, int previousLevel, int newLevel,
      boolean succeeded, boolean pityTriggered, int pityCountAfter,
      int essenceSpent, long goldSpent, int remainingEssence, long remainingGold) {}

  public record CombineResult(
      List<Long> consumedOids, long createdOid, String createdKind,
      Grade inputGrade, Grade outputGrade, int outputLevel, boolean identified,
      boolean upgraded, boolean pityTriggered, int pityCountAfter,
      long goldSpent, long remainingGold) {}

  public record DisassembleResult(
      List<Long> disassembledOids, int essenceGained, int remainingEssence) {}

  private record SoulRow(
      long oid, String kind, Grade grade, int level, boolean identified, boolean equipped) {}

  public L011SoulForgeService(Database db) {
    this(
        db,
        new L011SoulLockAndConcurrencyGuard(),
        L011SoulForgeTables.DEFAULT_RANDOM_SOURCE,
        Clock.systemUTC());
  }

  public L011SoulForgeService(
      Database db,
      L011SoulLockAndConcurrencyGuard guard,
      LongSupplier randomSource,
      Clock clock) {
    this.db = Objects.requireNonNull(db, "db");
    this.guard = Objects.requireNonNull(guard, "guard");
    this.randomSource = Objects.requireNonNull(randomSource, "randomSource");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "false"));
  }

  public boolean setSoulLocked(long owner, long oid, boolean locked) throws SQLException {
    return guard.setSoulLocked(db, owner, oid, locked, clock.instant().getEpochSecond());
  }

  public boolean isSoulLocked(long owner, long oid) throws SQLException {
    return guard.isSoulLocked(db, owner, oid);
  }

  public void equipSoul(long owner, long oid) throws SQLException {
    requirePositive(oid, "oid");
    guard.inWriteTxn(
        db,
        owner,
        connection -> {
          SoulRow soul = readSoulRow(connection, owner, oid);
          require(soul.identified() && !soul.equipped(), "Soul must be identified and unequipped");
          execUpdate(connection, "UPDATE p9_souls SET equipped=0 WHERE owner=?", owner);
          int updated =
              execUpdate(
                  connection,
                  "UPDATE p9_souls SET equipped=1 WHERE owner=? AND oid=? AND identified=1"
                      + " AND equipped=0",
                  owner,
                  oid);
          require(updated == 1, "Concurrent equip conflict for soul " + oid);
          return null;
        });
  }

  public void unequipSoul(long owner, long oid) throws SQLException {
    requirePositive(oid, "oid");
    guard.inWriteTxn(
        db,
        owner,
        connection -> {
          int updated =
              execUpdate(
                  connection,
                  "UPDATE p9_souls SET equipped=0 WHERE owner=? AND oid=? AND identified=1"
                      + " AND equipped=1",
                  owner,
                  oid);
          require(updated == 1, "Soul is not equipped: " + oid);
          return null;
        });
  }

  /** Opcode 0x0BA8: server-authoritative enhance with grade/level curve, gold/essence cost, and pity. */
  public EnhanceResult enhanceSoul(long owner, long oid) throws SQLException {
    requirePositive(oid, "oid");
    long now = clock.instant().getEpochSecond();
    return guard.inWriteTxn(
        db,
        owner,
        connection -> {
          ensureForgeSchemas(connection);
          SoulRow soul = readSoulRow(connection, owner, oid);
          require(soul.identified(), "Soul must be identified before enhancing");
          require(soul.level() < L011SoulForgeTables.MAX_SOUL_LEVEL, "Soul already at max level");
          EnhanceRule rule = L011SoulForgeTables.enhanceRule(soul.grade(), soul.level());
          int currentPity = readEnhancePity(connection, owner, oid);
          deductGold(connection, owner, rule.goldCost());
          deductEssence(connection, owner, rule.essenceCost());
          boolean pityTriggered = currentPity >= rule.pityThreshold();
          boolean succeeded =
              pityTriggered || L011SoulForgeTables.rollSuccess(rule.successRateBps(), randomSource);
          int newLevel = applyEnhanceOutcome(connection, owner, soul, succeeded, currentPity, now);
          return new EnhanceResult(
              oid, soul.kind(), soul.grade(), soul.level(), newLevel,
              succeeded, pityTriggered, succeeded ? 0 : currentPity + 1,
              rule.essenceCost(), rule.goldCost(),
              readEssence(connection, owner), readGold(connection, owner));
        });
  }

  /** Opcode 0x24FC: 3-to-1 same-grade (cross-kind allowed) combine with upgrade pity and lock checks. */
  public CombineResult combineSouls(long owner, List<Long> materialOids) throws SQLException {
    List<Long> validatedOids = validateDistinctOids(materialOids, 3, 3);
    long now = clock.instant().getEpochSecond();
    return guard.inWriteTxn(
        db,
        owner,
        connection -> {
          ensureForgeSchemas(connection);
          syncMissingSlots(connection, owner);
          List<SoulRow> materials = loadCombineMaterials(connection, owner, validatedOids);
          Grade inputGrade = materials.getFirst().grade();
          CombineRule rule = L011SoulForgeTables.combineRule(inputGrade);
          boolean allIdentified = materials.stream().allMatch(SoulRow::identified);
          deductGold(connection, owner, rule.goldCost());
          for (SoulRow soul : materials) {
            deleteSoulConditionally(connection, owner, soul);
          }
          int currentPity = readCombinePity(connection, owner, inputGrade);
          boolean pityTriggered = currentPity >= rule.pityThreshold();
          boolean upgraded =
              pityTriggered || L011SoulForgeTables.rollSuccess(rule.upgradeRateBps(), randomSource);
          Grade outputGrade = upgraded ? rule.nextGrade() : inputGrade;
          int pityAfter = upgraded ? 0 : currentPity + 1;
          saveCombinePity(connection, owner, inputGrade, pityAfter, now);
          String createdKind = pickRandomKindForGrade(connection, outputGrade);
          long createdOid = insertCombinedSoul(connection, owner, createdKind, allIdentified);
          if (allIdentified) {
            L011SoulOptionStore.identifyAndPersistOptions(
                connection, owner, createdOid, outputGrade.name(), new Random(randomSource.getAsLong()));
          }
          return new CombineResult(
              List.copyOf(validatedOids), createdOid, createdKind,
              inputGrade, outputGrade, 0, allIdentified,
              upgraded, pityTriggered, pityAfter, rule.goldCost(), readGold(connection, owner));
        });
  }

  /** Opcode 0x3913: batch disassemble with lock check, conditional optimistic delete, and cleanup. */
  public DisassembleResult disassembleSouls(long owner, List<Long> oids) throws SQLException {
    List<Long> validatedOids = validateDistinctOids(oids, 1, L011SoulForgeTables.MAX_BATCH_SIZE);
    return guard.inWriteTxn(
        db,
        owner,
        connection -> {
          ensureForgeSchemas(connection);
          syncMissingSlots(connection, owner);
          int totalEssence = 0;
          for (long oid : validatedOids) {
            SoulRow soul = readSoulRow(connection, owner, oid);
            require(!soul.equipped(), "Cannot disassemble equipped soul: " + oid);
            L011SoulLockAndConcurrencyGuard.requireNotLockedInTxn(connection, owner, oid);
            deleteSoulConditionally(connection, owner, soul);
            int gain = L011SoulForgeTables.disassembleEssence(soul.grade(), soul.level());
            totalEssence = Math.addExact(totalEssence, gain);
          }
          creditEssence(connection, owner, totalEssence);
          return new DisassembleResult(
              List.copyOf(validatedOids), totalEssence, readEssence(connection, owner));
        });
  }

  private int applyEnhanceOutcome(
      Connection connection, long owner, SoulRow soul,
      boolean succeeded, int currentPity, long now) throws SQLException {
    if (succeeded) {
      int updated =
          execUpdate(
              connection,
              "UPDATE p9_souls SET lvl=lvl+1 WHERE owner=? AND oid=? AND lvl=?"
                  + " AND identified=1 AND equipped=? AND lvl<?",
              owner, soul.oid(), soul.level(), soul.equipped() ? 1 : 0,
              L011SoulForgeTables.MAX_SOUL_LEVEL);
      require(updated == 1, "Concurrent modification during enhance for oid=" + soul.oid());
      deleteEnhancePity(connection, owner, soul.oid());
      return soul.level() + 1;
    }
    require(
        scalarLong(
                connection,
                "SELECT count(*) FROM p9_souls WHERE owner=? AND oid=? AND lvl=?",
                owner, soul.oid(), soul.level())
            == 1,
        "Soul stone vanished during enhance for oid=" + soul.oid());
    saveEnhancePity(connection, owner, soul.oid(), currentPity + 1, now);
    return soul.level();
  }

  private List<SoulRow> loadCombineMaterials(
      Connection connection, long owner, List<Long> validatedOids) throws SQLException {
    List<SoulRow> materials = new ArrayList<>(3);
    Grade expectedGrade = null;
    for (long oid : validatedOids) {
      SoulRow row = readSoulRow(connection, owner, oid);
      require(!row.equipped(), "Cannot combine equipped soul: " + oid);
      L011SoulLockAndConcurrencyGuard.requireNotLockedInTxn(connection, owner, oid);
      if (expectedGrade == null) {
        expectedGrade = row.grade();
      } else {
        require(expectedGrade == row.grade(), "Combine requires 3 souls of identical grade");
      }
      materials.add(row);
    }
    return materials;
  }

  private void deleteSoulConditionally(Connection connection, long owner, SoulRow soul)
      throws SQLException {
    int deleted =
        execUpdate(
            connection,
            "DELETE FROM p9_souls WHERE owner=? AND oid=? AND lvl=? AND equipped=0"
                + " AND NOT EXISTS ("
                + "SELECT 1 FROM l011_soul_lock WHERE owner=? AND oid=? AND locked=1)",
            owner, soul.oid(), soul.level(), owner, soul.oid());
    require(deleted == 1, "Concurrent modification or lock prevented deleting soul " + soul.oid());
    execUpdate(connection, "DELETE FROM p9_soul_slot WHERE owner=? AND oid=?", owner, soul.oid());
    deleteEnhancePity(connection, owner, soul.oid());
    L011SoulLockAndConcurrencyGuard.deleteLockRowInTxn(connection, owner, soul.oid());
    L011SoulOptionStore.deleteOptions(connection, owner, soul.oid());
  }

  private long insertCombinedSoul(
      Connection connection, long owner, String kind, boolean identified) throws SQLException {
    long count = scalarLong(connection, "SELECT count(*) FROM p9_souls WHERE owner=?", owner);
    require(count < L011SoulForgeTables.MAX_SOUL_CAPACITY, "Soul inventory full");
    execUpdate(
        connection,
        "INSERT INTO p9_souls(owner,kind,identified,equipped,lvl) VALUES(?,?,?,0,0)",
        owner, kind, identified ? 1 : 0);
    long createdOid = scalarLong(connection, "SELECT last_insert_rowid()");
    int freeSlot = findFirstFreeSlot(connection, owner);
    require(freeSlot >= 0, "No free soul slot available");
    int inserted =
        execUpdate(
            connection,
            "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES(?,?,?)",
            owner, freeSlot, createdOid);
    require(inserted == 1, "Failed to assign slot for combined soul");
    return createdOid;
  }

  private String pickRandomKindForGrade(Connection connection, Grade grade) throws SQLException {
    List<String> candidates = new ArrayList<>();
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT Id FROM SoulInfo WHERE Grade=? ORDER BY Id ASC")) {
      ps.setString(1, grade.name());
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          candidates.add(rs.getString(1));
        }
      }
    }
    require(!candidates.isEmpty(), "No SoulInfo entries for grade: " + grade);
    return candidates.get(L011SoulForgeTables.pickIndex(candidates.size(), randomSource));
  }

  private static void ensureForgeSchemas(Connection connection) throws SQLException {
    L011SoulLockAndConcurrencyGuard.ensureLockAndSlotSchema(connection);
    try (Statement statement = connection.createStatement()) {
      statement.execute(ENHANCE_PITY_DDL);
      statement.execute(COMBINE_PITY_DDL);
    }
  }

  private static SoulRow readSoulRow(Connection connection, long owner, long oid)
      throws SQLException {
    String sql =
        "SELECT s.kind, i.Grade, s.lvl, s.identified, s.equipped"
            + " FROM p9_souls s JOIN SoulInfo i ON i.Id = s.kind"
            + " WHERE s.owner=? AND s.oid=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, oid);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "Soul stone not found: owner=" + owner + ", oid=" + oid);
        return new SoulRow(
            oid, rs.getString(1), Grade.parse(rs.getString(2)),
            rs.getInt(3), rs.getInt(4) == 1, rs.getInt(5) == 1);
      }
    }
  }

  private static void deductGold(Connection connection, long owner, long cost) throws SQLException {
    require(cost > 0, "Gold cost must be positive");
    int updated =
        execUpdate(
            connection,
            "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?",
            cost, owner, cost);
    require(updated == 1, "Insufficient gold for character " + owner);
  }

  private static void deductEssence(Connection connection, long owner, int cost)
      throws SQLException {
    require(cost > 0, "Essence cost must be positive");
    int updated =
        execUpdate(
            connection,
            "UPDATE p9_goods SET n=n-? WHERE owner=? AND item='P9_Essence' AND n>=?",
            cost, owner, cost);
    require(updated == 1, "Insufficient P9_Essence for character " + owner);
  }

  private static void creditEssence(Connection connection, long owner, int amount)
      throws SQLException {
    require(amount > 0, "Essence credit must be positive");
    execUpdate(
        connection,
        "INSERT INTO p9_goods(owner,item,n) VALUES(?,'P9_Essence',?)"
            + " ON CONFLICT(owner,item) DO UPDATE SET n=n+excluded.n",
        owner, amount);
  }

  private static int readEssence(Connection connection, long owner) throws SQLException {
    return (int)
        scalarLong(
            connection,
            "SELECT coalesce(sum(n),0) FROM p9_goods WHERE owner=? AND item='P9_Essence'",
            owner);
  }

  private static long readGold(Connection connection, long owner) throws SQLException {
    return scalarLong(connection, "SELECT gold FROM game_character WHERE id=?", owner);
  }

  private static int readEnhancePity(Connection connection, long owner, long oid)
      throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT fail_count FROM l011_soul_pity WHERE owner=? AND oid=?")) {
      ps.setLong(1, owner);
      ps.setLong(2, oid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void saveEnhancePity(
      Connection connection, long owner, long oid, int failCount, long now) throws SQLException {
    execUpdate(
        connection,
        "INSERT INTO l011_soul_pity(owner,oid,fail_count,updated_at) VALUES(?,?,?,?)"
            + " ON CONFLICT(owner,oid) DO UPDATE"
            + " SET fail_count=excluded.fail_count, updated_at=excluded.updated_at",
        owner, oid, failCount, now);
  }

  private static void deleteEnhancePity(Connection connection, long owner, long oid)
      throws SQLException {
    execUpdate(connection, "DELETE FROM l011_soul_pity WHERE owner=? AND oid=?", owner, oid);
  }

  private static int readCombinePity(Connection connection, long owner, Grade grade)
      throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT fail_count FROM l011_soul_combine_pity WHERE owner=? AND grade=?")) {
      ps.setLong(1, owner);
      ps.setString(2, grade.name());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void saveCombinePity(
      Connection connection, long owner, Grade grade, int failCount, long now)
      throws SQLException {
    execUpdate(
        connection,
        "INSERT INTO l011_soul_combine_pity(owner,grade,fail_count,updated_at) VALUES(?,?,?,?)"
            + " ON CONFLICT(owner,grade) DO UPDATE"
            + " SET fail_count=excluded.fail_count, updated_at=excluded.updated_at",
        owner, grade.name(), failCount, now);
  }

  private static List<Long> validateDistinctOids(List<Long> oids, int minSize, int maxSize) {
    require(oids != null && oids.size() >= minSize && oids.size() <= maxSize, "Invalid OID count");
    Set<Long> seen = new HashSet<>();
    for (Long oid : oids) {
      require(oid != null && oid > 0 && seen.add(oid), "Duplicate or non-positive soul OID");
    }
    return oids;
  }
}
