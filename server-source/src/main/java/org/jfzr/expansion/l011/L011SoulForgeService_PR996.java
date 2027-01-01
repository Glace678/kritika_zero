// 【模块职责】实现 L011 灵魂石强化（0x0BA8）、同品阶异种3合1合成（0x24FC）、分解（0x3913）及穿戴/锁定状态机。
// 【上下游】受 -Djfzr.l011.soul.enabled 控制，依赖 L011SoulForgeTables_PR996 与 L011SoulLockAndConcurrencyGuard_PR996；通过 WriteTxn 原子落库。
// 【线程模型与不变量】所有写操作均经角色级串行锁与单 WriteTxn 条件乐观锁执行；余额不足、重复 OID、已穿戴或已锁定均整事务回滚且零扣费。
// 【验证入口】编译后运行 org.jfzr.expansion.L011SoulForgeAndAntiDupeTest_PR996 与 LoopG07CollectionSoulRegression。
package org.jfzr.expansion.l011;

import static org.jfzr.expansion.l011.L011SoulLockAndConcurrencyGuard_PR996.exec;
import static org.jfzr.expansion.l011.L011SoulLockAndConcurrencyGuard_PR996.queryLong;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.expansion.l011.L011SoulForgeTables_PR996.CombineRule;
import org.jfzr.expansion.l011.L011SoulForgeTables_PR996.EnhanceRule;
import org.jfzr.expansion.l011.L011SoulForgeTables_PR996.SoulGrade;
import org.jfzr.feature.SoulInventorySlotSupport;
import org.jfzr.feature.WriteTxn;

/** Authoritative soul stone forge state machine (0x0BA8, 0x24FC, 0x3913, lock, equip). */
public final class L011SoulForgeService_PR996 {
  public static final String ENABLED_PROPERTY = "jfzr.l011.soul.enabled";
  public static final int MAX_BATCH_SIZE = SoulInventorySlotSupport.MAX_BATCH_SIZE;
  private static final String ESSENCE_ITEM = "P9_Essence";

  private final L011SoulLockAndConcurrencyGuard_PR996 guard;
  private final LongSupplier randomSource;
  private final Clock clock;

  public L011SoulForgeService_PR996() {
    this(
        new L011SoulLockAndConcurrencyGuard_PR996(),
        L011SoulForgeTables_PR996.secureRandomSupplier(),
        Clock.systemUTC());
  }

  public L011SoulForgeService_PR996(
      L011SoulLockAndConcurrencyGuard_PR996 guard, LongSupplier randomSource, Clock clock) {
    if (guard == null || randomSource == null || clock == null) {
      throw new IllegalArgumentException("Guard, randomSource, and clock are required");
    }
    this.guard = guard;
    this.randomSource = randomSource;
    this.clock = clock;
  }

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "false"));
  }

  public L011SoulLockAndConcurrencyGuard_PR996 guard() {
    return guard;
  }

  public void ensureSchema(Database db) throws SQLException {
    guard.ensureSchema(db);
  }

  public record EnhanceResult(
      long oid,
      SoulGrade grade,
      int previousLevel,
      int newLevel,
      boolean succeeded,
      boolean pityTriggered,
      int rollBps,
      int successRateBps,
      int essenceSpent,
      long goldSpent,
      int pityFailCount,
      int pityThreshold,
      long remainingGold,
      long remainingEssence) {}

  public record CombineResult(
      long resultOid,
      String resultKind,
      int resultSlot,
      SoulGrade sourceGrade,
      SoulGrade resultGrade,
      boolean identified,
      boolean upgraded,
      boolean pityTriggered,
      int rollBps,
      int upgradeRateBps,
      long goldSpent,
      int pityFailCount,
      int pityThreshold,
      long remainingGold) {}

  public record DisassembleResult(
      int disassembledCount, int essenceGained, long remainingEssence) {}

  private record SoulRow(
      long oid, String kind, int level, boolean identified, boolean equipped, SoulGrade grade) {}

  @FunctionalInterface
  private interface TxAction<T> {
    T run(Connection connection) throws SQLException;
  }

  public EnhanceResult enhanceSoul(Database db, long owner, long oid) throws SQLException {
    validateOwnerAndOid(db, owner, oid);
    return runWriteTxn(db, owner, connection -> executeEnhanceInTxn(connection, owner, oid));
  }

  public CombineResult combineSouls(Database db, long owner, List<Long> oids) throws SQLException {
    validateBatchArgs(db, owner, oids, L011SoulForgeTables_PR996.COMBINE_MATERIAL_COUNT, true);
    return runWriteTxn(db, owner, connection -> executeCombineInTxn(connection, owner, oids));
  }

  public DisassembleResult disassembleSouls(Database db, long owner, List<Long> oids)
      throws SQLException {
    validateBatchArgs(db, owner, oids, MAX_BATCH_SIZE, false);
    return runWriteTxn(db, owner, connection -> executeDisassembleInTxn(connection, owner, oids));
  }

  public void setSoulLocked(Database db, long owner, long oid, boolean locked) throws SQLException {
    guard.setSoulLocked(db, owner, oid, locked, clock.instant().getEpochSecond());
  }

  public boolean isSoulLocked(Database db, long owner, long oid) throws SQLException {
    return guard.isLocked(db, owner, oid);
  }

  public void equipSoul(Database db, long owner, long oid) throws SQLException {
    setEquipped(db, owner, oid, true);
  }

  public void unequipSoul(Database db, long owner, long oid) throws SQLException {
    setEquipped(db, owner, oid, false);
  }

  private void setEquipped(Database db, long owner, long oid, boolean equip) throws SQLException {
    validateOwnerAndOid(db, owner, oid);
    runWriteTxn(
        db,
        owner,
        connection -> {
          applyEquipInTxn(connection, owner, oid, equip);
          return null;
        });
  }

  private <T> T runWriteTxn(Database db, long owner, TxAction<T> action) throws SQLException {
    guard.ensureSchemaOnce(db);
    return guard.withCharacterLock(
        owner,
        () -> {
          try (Connection connection = db.open();
              WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
            T result = action.run(connection);
            tx.commit();
            return result;
          }
        });
  }

  private EnhanceResult executeEnhanceInTxn(Connection connection, long owner, long oid)
      throws SQLException {
    SoulRow soul = readSoulWithGrade(connection, owner, oid);
    if (!soul.identified() || soul.equipped() || soul.level() >= L011SoulForgeTables_PR996.MAX_SOUL_LEVEL) {
      throw new IllegalStateException("Soul is not eligible for enhancement: oid=" + oid);
    }
    EnhanceRule rule = L011SoulForgeTables_PR996.enhanceRule(soul.grade(), soul.level());
    int failCount = guard.readEnhancePityInTxn(connection, owner, oid);
    deductGoldInTxn(connection, owner, rule.goldCost());
    deductEssenceInTxn(connection, owner, rule.essenceCost());

    boolean pityTriggered = failCount >= rule.pityThreshold();
    int roll = pityTriggered ? 0 : L011SoulForgeTables_PR996.rollBasisPoints(randomSource);
    boolean succeeded = pityTriggered || roll < rule.successRateBps();
    int newLevel = succeeded ? soul.level() + 1 : soul.level();
    int newFailCount = succeeded ? 0 : failCount + 1;

    guard.conditionalUpdateLevelInTxn(connection, owner, oid, soul.level(), newLevel);
    guard.writeEnhancePityInTxn(
        connection, owner, oid, newFailCount, clock.instant().getEpochSecond());
    long remainingGold = readGoldInTxn(connection, owner);
    long remainingEssence = readEssenceInTxn(connection, owner);
    return new EnhanceResult(
        oid,
        soul.grade(),
        soul.level(),
        newLevel,
        succeeded,
        pityTriggered,
        roll,
        rule.successRateBps(),
        rule.essenceCost(),
        rule.goldCost(),
        newFailCount,
        rule.pityThreshold(),
        remainingGold,
        remainingEssence);
  }

  private CombineResult executeCombineInTxn(Connection connection, long owner, List<Long> oids)
      throws SQLException {
    guard.syncMissingSlotsInTxn(connection, owner);
    List<SoulRow> materials = loadAndValidateCombineMaterials(connection, owner, oids);
    SoulGrade sourceGrade = materials.get(0).grade();
    CombineRule rule = L011SoulForgeTables_PR996.combineRule(sourceGrade);
    boolean allIdentified = materials.stream().allMatch(SoulRow::identified);

    deductGoldInTxn(connection, owner, rule.goldCost());
    for (SoulRow material : materials) {
      guard.conditionalDeleteSoulInTxn(connection, owner, material.oid(), material.level());
      guard.deleteSlotInTxn(connection, owner, material.oid());
      guard.cleanupSoulAuxInTxn(connection, owner, material.oid());
    }

    int failCount = guard.readCombinePityInTxn(connection, owner, sourceGrade.name());
    boolean pityTriggered = failCount >= rule.pityThreshold();
    int roll = pityTriggered ? 0 : L011SoulForgeTables_PR996.rollBasisPoints(randomSource);
    boolean upgraded = pityTriggered || roll < rule.upgradeRateBps();
    SoulGrade resultGrade = upgraded ? rule.targetGrade() : sourceGrade;
    int newFailCount = upgraded ? 0 : failCount + 1;
    guard.writeCombinePityInTxn(
        connection, owner, sourceGrade.name(), newFailCount, clock.instant().getEpochSecond());

    String resultKind = pickSoulKindByGrade(connection, resultGrade);
    long resultOid = insertSoulInTxn(connection, owner, resultKind, allIdentified);
    int resultSlot = guard.assignFirstFreeSlotInTxn(connection, owner, resultOid);
    if (allIdentified) {
      L011SoulOptionStore.identifyAndPersistOptions(
          connection, owner, resultOid, resultGrade.name(), new Random(randomSource.getAsLong()));
    }
    long remainingGold = readGoldInTxn(connection, owner);
    return new CombineResult(
        resultOid,
        resultKind,
        resultSlot,
        sourceGrade,
        resultGrade,
        allIdentified,
        upgraded,
        pityTriggered,
        roll,
        rule.upgradeRateBps(),
        rule.goldCost(),
        newFailCount,
        rule.pityThreshold(),
        remainingGold);
  }

  private DisassembleResult executeDisassembleInTxn(
      Connection connection, long owner, List<Long> oids) throws SQLException {
    guard.syncMissingSlotsInTxn(connection, owner);
    int totalEssence = 0;
    for (long oid : oids) {
      SoulRow soul = readSoulWithGrade(connection, owner, oid);
      if (soul.equipped()) {
        throw new IllegalStateException("Cannot disassemble equipped soul: oid=" + oid);
      }
      guard.requireUnlockedInTxn(connection, owner, oid);
      guard.conditionalDeleteSoulInTxn(connection, owner, oid, soul.level());
      guard.deleteSlotInTxn(connection, owner, oid);
      guard.cleanupSoulAuxInTxn(connection, owner, oid);
      totalEssence += L011SoulForgeTables_PR996.disassembleEssenceYield(soul.grade(), soul.level());
    }
    exec(
        connection,
        "INSERT INTO p9_goods(owner,item,n) VALUES(?,?,?)"
            + " ON CONFLICT(owner,item) DO UPDATE SET n=n+excluded.n",
        owner,
        ESSENCE_ITEM,
        totalEssence);
    long remainingEssence = readEssenceInTxn(connection, owner);
    return new DisassembleResult(oids.size(), totalEssence, remainingEssence);
  }

  private List<SoulRow> loadAndValidateCombineMaterials(
      Connection connection, long owner, List<Long> oids) throws SQLException {
    List<SoulRow> materials = new ArrayList<>(oids.size());
    SoulGrade expectedGrade = null;
    for (long oid : oids) {
      SoulRow row = readSoulWithGrade(connection, owner, oid);
      if (row.equipped()) {
        throw new IllegalStateException("Cannot combine equipped soul: oid=" + oid);
      }
      guard.requireUnlockedInTxn(connection, owner, oid);
      if (expectedGrade == null) {
        expectedGrade = row.grade();
      } else if (expectedGrade != row.grade()) {
        throw new IllegalArgumentException("All combined souls must share the same grade");
      }
      materials.add(row);
    }
    return materials;
  }

  private void applyEquipInTxn(Connection connection, long owner, long oid, boolean equip)
      throws SQLException {
    if (equip) {
      long eligible =
          queryLong(
              connection,
              "SELECT count(*) FROM p9_souls WHERE owner=? AND oid=?"
                  + " AND identified=1 AND equipped=0",
              owner,
              oid);
      if (eligible != 1L) {
        throw new IllegalStateException("Soul cannot be equipped: oid=" + oid);
      }
      exec(connection, "UPDATE p9_souls SET equipped=0 WHERE owner=?", owner);
      int updated =
          exec(
              connection,
              "UPDATE p9_souls SET equipped=1 WHERE owner=? AND oid=? AND identified=1",
              owner,
              oid);
      if (updated != 1) {
        throw new IllegalStateException("Failed to equip soul: oid=" + oid);
      }
      return;
    }
    int updated =
        exec(
            connection,
            "UPDATE p9_souls SET equipped=0 WHERE owner=? AND oid=? AND identified=1 AND equipped=1",
            owner,
            oid);
    if (updated != 1) {
      throw new IllegalStateException("Soul is not currently equipped: oid=" + oid);
    }
  }

  private SoulRow readSoulWithGrade(Connection connection, long owner, long oid)
      throws SQLException {
    String sql =
        "SELECT s.kind, s.lvl, s.identified, s.equipped, i.Grade"
            + " FROM p9_souls s JOIN SoulInfo i ON i.Id=s.kind"
            + " WHERE s.owner=? AND s.oid=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, oid);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Soul stone not found or unknown kind: oid=" + oid);
        }
        return new SoulRow(
            oid,
            rs.getString(1),
            rs.getInt(2),
            rs.getInt(3) == 1,
            rs.getInt(4) == 1,
            SoulGrade.parse(rs.getString(5)));
      }
    }
  }

  private String pickSoulKindByGrade(Connection connection, SoulGrade grade) throws SQLException {
    List<String> aliases = grade.sqlAliases();
    String placeholders = String.join(",", Collections.nCopies(aliases.size(), "?"));
    String sql =
        "SELECT Id FROM SoulInfo WHERE UPPER(TRIM(Grade)) IN ("
            + placeholders
            + ") ORDER BY Id ASC";
    List<String> candidates = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < aliases.size(); i++) {
        ps.setString(i + 1, aliases.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          candidates.add(rs.getString(1));
        }
      }
    }
    if (candidates.isEmpty()) {
      throw new IllegalStateException("No SoulInfo entries configured for grade: " + grade);
    }
    return candidates.get(L011SoulForgeTables_PR996.pickIndex(randomSource, candidates.size()));
  }

  private long insertSoulInTxn(
      Connection connection, long owner, String kind, boolean identified) throws SQLException {
    long currentCount = queryLong(connection, "SELECT count(*) FROM p9_souls WHERE owner=?", owner);
    if (currentCount >= L011SoulLockAndConcurrencyGuard_PR996.MAX_SOUL_CAPACITY) {
      throw new IllegalStateException("Soul inventory capacity reached");
    }
    int inserted =
        exec(
            connection,
            "INSERT INTO p9_souls(owner,kind,identified,equipped,lvl) VALUES(?,?,?,0,0)",
            owner,
            kind,
            identified ? 1 : 0);
    if (inserted != 1) {
      throw new IllegalStateException("Failed to insert synthesized soul");
    }
    return queryLong(connection, "SELECT last_insert_rowid()");
  }

  private void deductGoldInTxn(Connection connection, long owner, long cost) throws SQLException {
    if (cost <= 0L) {
      throw new IllegalArgumentException("Gold cost must be positive: " + cost);
    }
    int updated =
        exec(
            connection,
            "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?",
            cost,
            owner,
            cost);
    if (updated != 1) {
      throw new IllegalStateException("Insufficient gold for character " + owner + ": cost=" + cost);
    }
  }

  private void deductEssenceInTxn(Connection connection, long owner, int cost)
      throws SQLException {
    if (cost <= 0) {
      throw new IllegalArgumentException("Essence cost must be positive: " + cost);
    }
    int updated =
        exec(
            connection,
            "UPDATE p9_goods SET n=n-? WHERE owner=? AND item=? AND n>=?",
            cost,
            owner,
            ESSENCE_ITEM,
            cost);
    if (updated != 1) {
      throw new IllegalStateException(
          "Insufficient P9_Essence for character " + owner + ": cost=" + cost);
    }
  }

  private static long readGoldInTxn(Connection connection, long owner) throws SQLException {
    return queryLong(connection, "SELECT gold FROM game_character WHERE id=?", owner);
  }

  private static long readEssenceInTxn(Connection connection, long owner) throws SQLException {
    return queryLong(
        connection,
        "SELECT coalesce(sum(n),0) FROM p9_goods WHERE owner=? AND item=?",
        owner,
        ESSENCE_ITEM);
  }

  private static void validateOwnerAndOid(Database db, long owner, long oid) {
    if (db == null || owner <= 0 || oid <= 0) {
      throw new IllegalArgumentException("Valid database, owner, and oid are required");
    }
  }

  private static void validateBatchArgs(
      Database db, long owner, List<Long> oids, int limit, boolean exactSize) {
    if (db == null || owner <= 0 || oids == null || oids.isEmpty()) {
      throw new IllegalArgumentException("Valid database, owner, and non-empty oids are required");
    }
    if (exactSize && oids.size() != limit) {
      throw new IllegalArgumentException("Expected exactly " + limit + " soul oids");
    }
    if (!exactSize && oids.size() > limit) {
      throw new IllegalArgumentException("Batch size exceeds limit " + limit);
    }
    Set<Long> unique = new HashSet<>();
    for (Long oid : oids) {
      if (oid == null || oid <= 0 || !unique.add(oid)) {
        throw new IllegalArgumentException("Duplicate or invalid soul oid in batch");
      }
    }
  }
}
