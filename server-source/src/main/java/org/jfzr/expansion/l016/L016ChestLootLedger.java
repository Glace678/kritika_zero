// 【模块职责】基于 WriteTxn 管理 L016 独立 SQLite 幂等账本，并在目标表存在时原子桥接 monster_ground_loot。
// 【上游入口与下游输出】L016SecretRoomEngine 调用落库并产出 PersistedDrop；桥接行可直接由既有 MonsterLootDao.claim 合法拾取。
// 【线程模型与不变量】所有写操作在 WriteTxn.withFiveSecondWait 内串行化，异常自动回滚；序号与 MonsterLootDao.SERIAL_BASE 严格兼容。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改账本表或桥接 SQL 后运行 L016SecretRoomEngineTest 与 L016RedTeamSecurityTest。

package org.jfzr.expansion.l016;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.LootEntry;
import org.jfzr.feature.WriteTxn;

/** Independent SQLite idempotency ledger with atomic bridge to monster_ground_loot. */
public final class L016ChestLootLedger {
  private static final String DDL_CLAIMS =
      "CREATE TABLE IF NOT EXISTS l016_secret_egg_claims ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "shared_run_id TEXT NOT NULL,"
          + "sector_id TEXT NOT NULL,"
          + "event_type TEXT NOT NULL,"
          + "target_id TEXT NOT NULL,"
          + "character_id INTEGER NOT NULL,"
          + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
          + "UNIQUE(shared_run_id, sector_id, event_type, target_id))";

  private static final String DDL_ITEMS =
      "CREATE TABLE IF NOT EXISTS l016_chest_drop_items ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "claim_id INTEGER NOT NULL REFERENCES l016_secret_egg_claims(id) ON DELETE CASCADE,"
          + "shared_run_id TEXT NOT NULL,"
          + "sector_id TEXT NOT NULL,"
          + "target_id TEXT NOT NULL,"
          + "ordinal INTEGER NOT NULL,"
          + "ground_serial INTEGER NOT NULL,"
          + "item_id TEXT NOT NULL,"
          + "quantity INTEGER NOT NULL,"
          + "gold INTEGER NOT NULL,"
          + "grade TEXT NOT NULL,"
          + "enhance_level INTEGER NOT NULL,"
          + "npc_rank INTEGER NOT NULL,"
          + "x REAL NOT NULL,"
          + "y REAL NOT NULL,"
          + "z REAL NOT NULL)";

  private static final int STANDALONE_SERIAL_OFFSET = 100_000;
  private static final int DERIVED_SOURCE_SERIAL_PREFIX = 0x2000_0000;
  private static final int DERIVED_SOURCE_SERIAL_MASK = 0x0FFF_FFFF;

  public record MemberLootTarget(long characterId, String lootRunId) {
    public MemberLootTarget {
      if (characterId <= 0L) {
        throw new IllegalArgumentException("characterId must be positive");
      }
      if (lootRunId == null || lootRunId.isBlank()) {
        throw new IllegalArgumentException("lootRunId must not be blank");
      }
      lootRunId = lootRunId.strip();
    }
  }

  public record ClaimRequest(
      String sharedRunId,
      String lootRunId,
      String sectorId,
      String eventType,
      String targetId,
      long characterId,
      int sourceSerial,
      float x,
      float y,
      float z,
      List<MemberLootTarget> recipients) {
    public ClaimRequest {
      recipients = normalizeRecipients(recipients, characterId, lootRunId);
    }

    public ClaimRequest(
        String sharedRunId, String lootRunId, String sectorId, String eventType, String targetId,
        long characterId, int sourceSerial, float x, float y, float z) {
      this(sharedRunId, lootRunId, sectorId, eventType, targetId, characterId, sourceSerial,
          x, y, z, List.of(new MemberLootTarget(Math.max(1L, characterId), lootRunId)));
    }
  }

  public record PersistedDrop(
      int groundSerial, boolean bridgedToGroundLoot, LootEntry entry,
      float x, float y, float z, long ownerCharacterId) {
    public PersistedDrop(
        int groundSerial, boolean bridgedToGroundLoot, LootEntry entry, float x, float y, float z) {
      this(groundSerial, bridgedToGroundLoot, entry, x, y, z, 0L);
    }

    public L016ProtocolCodec.GroundDropSpec toWireSpec() {
      return new L016ProtocolCodec.GroundDropSpec(
          groundSerial, entry.itemId(), entry.count(), entry.gold(), entry.grade(),
          entry.enhanceLevel(), entry.rank(), entry.durability(), x, y, z, Map.of());
    }
  }

  public record ClaimOutcome(boolean claimed, List<PersistedDrop> drops) {
    public static ClaimOutcome alreadyClaimed() {
      return new ClaimOutcome(false, List.of());
    }

    public List<PersistedDrop> dropsForCharacter(long characterId) {
      List<PersistedDrop> matched = new ArrayList<>();
      for (PersistedDrop drop : drops) {
        if (drop.ownerCharacterId() == characterId) {
          matched.add(drop);
        }
      }
      return List.copyOf(matched);
    }
  }

  public boolean recordEventClaim(
      Database db,
      String sharedRunId,
      String sectorId,
      String eventType,
      String targetId,
      long characterId) {
    Objects.requireNonNull(db, "db");
    try (Connection conn = db.open();
        WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
      ensureSchema(conn);
      long claimId = insertClaim(conn, sharedRunId, sectorId, eventType, targetId, characterId);
      txn.commit();
      return claimId > 0L;
    } catch (SQLException ex) {
      throw new IllegalStateException("L016 event claim write failed", ex);
    }
  }

  public ClaimOutcome claimAndPersistDrops(
      Database db, ClaimRequest req, List<LootEntry> entries) {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(req, "req");
    Objects.requireNonNull(entries, "entries");
    try (Connection conn = db.open();
        WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
      ensureSchema(conn);
      long claimId =
          insertClaim(
              conn,
              req.sharedRunId(),
              req.sectorId(),
              req.eventType(),
              req.targetId(),
              req.characterId());
      if (claimId <= 0L) {
        txn.commit();
        return ClaimOutcome.alreadyClaimed();
      }
      Set<String> groundCols = readTableColumns(conn, "monster_ground_loot");
      boolean bridgeEnabled = !groundCols.isEmpty();
      List<PersistedDrop> drops =
          persistAllDrops(conn, claimId, req, entries, bridgeEnabled, groundCols);
      txn.commit();
      return new ClaimOutcome(true, List.copyOf(drops));
    } catch (SQLException ex) {
      throw new IllegalStateException("L016 chest loot ledger transaction failed", ex);
    }
  }

  private static void ensureSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(DDL_CLAIMS);
      st.execute(DDL_ITEMS);
    }
  }

  private static long insertClaim(
      Connection conn,
      String sharedRunId,
      String sectorId,
      String eventType,
      String targetId,
      long characterId)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO l016_secret_egg_claims"
            + "(shared_run_id, sector_id, event_type, target_id, character_id) VALUES(?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, sharedRunId);
      ps.setString(2, sectorId);
      ps.setString(3, eventType);
      ps.setString(4, targetId);
      ps.setLong(5, characterId);
      if (ps.executeUpdate() == 0) {
        return 0L;
      }
      try (ResultSet keys = ps.getGeneratedKeys()) {
        if (!keys.next()) {
          throw new SQLException("Missing generated claim id");
        }
        return keys.getLong(1);
      }
    }
  }

  private static List<PersistedDrop> persistAllDrops(
      Connection conn,
      long claimId,
      ClaimRequest req,
      List<LootEntry> entries,
      boolean bridgeEnabled,
      Set<String> groundCols)
      throws SQLException {
    List<MemberLootTarget> recipients = req.recipients();
    List<PersistedDrop> drops = new ArrayList<>(entries.size() * recipients.size());
    int derivedSourceSerial = deriveSourceSerial(claimId, req.eventType(), req.targetId());
    int memberIndex = 0;
    for (MemberLootTarget member : recipients) {
      persistDropsForMember(
          conn,
          claimId,
          req,
          member,
          memberIndex,
          derivedSourceSerial,
          entries,
          bridgeEnabled,
          groundCols,
          drops);
      memberIndex++;
    }
    return drops;
  }

  private static void persistDropsForMember(
      Connection conn,
      long claimId,
      ClaimRequest req,
      MemberLootTarget member,
      int memberIndex,
      int derivedSourceSerial,
      List<LootEntry> entries,
      boolean bridgeEnabled,
      Set<String> groundCols,
      List<PersistedDrop> drops)
      throws SQLException {
    int ordinal = 0;
    for (LootEntry entry : entries) {
      if (entry.count() <= 0 || ("Gold".equals(entry.itemId()) && entry.gold() <= 0L)) {
        continue;
      }
      int groundSerial =
          bridgeEnabled
              ? insertGroundLootBridge(
                  conn, req, member, derivedSourceSerial, entry, ordinal, groundCols)
              : allocateStandaloneSerial(claimId, memberIndex, ordinal);
      insertLedgerItem(conn, claimId, req, entry, ordinal, groundSerial);
      drops.add(
          new PersistedDrop(
              groundSerial,
              bridgeEnabled,
              entry,
              req.x(),
              req.y(),
              req.z(),
              member.characterId()));
      ordinal++;
    }
  }

  private static int allocateStandaloneSerial(long claimId, int memberIndex, int ordinal) {
    long offset = STANDALONE_SERIAL_OFFSET + claimId * 64L + memberIndex * 16L + ordinal;
    if (offset < 1L || offset > MonsterLootDao.MAX_RUN_SERIAL) {
      throw new IllegalStateException("L016 standalone ground-loot serial space exhausted");
    }
    return MonsterLootDao.SERIAL_BASE + (int) offset;
  }

  private static int deriveSourceSerial(long claimId, String eventType, String targetId) {
    int typeHash = eventType == null ? 0 : eventType.hashCode();
    int targetHash = targetId == null ? 0 : targetId.hashCode();
    long mixed = (claimId * 2_654_435_761L) ^ (typeHash * 31L) ^ targetHash;
    return DERIVED_SOURCE_SERIAL_PREFIX | ((int) mixed & DERIVED_SOURCE_SERIAL_MASK);
  }

  private static List<MemberLootTarget> normalizeRecipients(
      List<MemberLootTarget> recipients, long fallbackCharId, String fallbackRunId) {
    if (recipients == null || recipients.isEmpty()) {
      return List.of(new MemberLootTarget(Math.max(1L, fallbackCharId), fallbackRunId));
    }
    Map<Long, MemberLootTarget> dedup = new LinkedHashMap<>();
    for (MemberLootTarget target : recipients) {
      if (target != null) {
        dedup.putIfAbsent(target.characterId(), target);
      }
    }
    if (dedup.isEmpty()) {
      return List.of(new MemberLootTarget(Math.max(1L, fallbackCharId), fallbackRunId));
    }
    return List.copyOf(dedup.values());
  }

  private static int insertGroundLootBridge(
      Connection conn,
      ClaimRequest req,
      MemberLootTarget member,
      int derivedSourceSerial,
      LootEntry entry,
      int ordinal,
      Set<String> groundCols)
      throws SQLException {
    boolean hasRunSerial = groundCols.contains("run_serial");
    boolean hasEnhance = groundCols.contains("enhance_level");
    int runSerial =
        hasRunSerial ? nextRunSerial(conn, member.characterId(), member.lootRunId()) : 0;
    String sql = buildBridgeInsertSql(hasRunSerial, hasEnhance);
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      int idx = 1;
      ps.setLong(idx++, member.characterId());
      ps.setString(idx++, member.lootRunId());
      ps.setString(idx++, req.sectorId());
      ps.setInt(idx++, derivedSourceSerial);
      ps.setInt(idx++, ordinal);
      ps.setString(idx++, entry.itemId());
      ps.setInt(idx++, entry.count());
      ps.setLong(idx++, entry.gold());
      ps.setString(idx++, entry.grade());
      ps.setFloat(idx++, req.x());
      ps.setFloat(idx++, req.y());
      ps.setFloat(idx++, req.z());
      ps.setInt(idx++, entry.rank());
      if (hasEnhance) {
        ps.setInt(idx++, entry.enhanceLevel());
      }
      if (hasRunSerial) {
        ps.setInt(idx, runSerial);
      }
      if (ps.executeUpdate() != 1) {
        throw new SQLException("Bridge insert into monster_ground_loot affected 0 rows");
      }
      if (hasRunSerial) {
        return MonsterLootDao.SERIAL_BASE + runSerial;
      }
      try (ResultSet keys = ps.getGeneratedKeys()) {
        if (!keys.next()) {
          throw new SQLException("Missing monster_ground_loot id");
        }
        return MonsterLootDao.SERIAL_BASE + (int) keys.getLong(1);
      }
    }
  }

  private static String buildBridgeInsertSql(boolean hasRunSerial, boolean hasEnhance) {
    StringBuilder cols =
        new StringBuilder(
            "character_id,run_id,sector_id,npc_serial,ordinal,item_id,quantity,gold,grade,"
                + "status_xml,x,y,z,npc_rank");
    StringBuilder vals = new StringBuilder("?,?,?,?,?,?,?,?,?,'',?,?,?,?");
    if (hasEnhance) {
      cols.append(",enhance_level");
      vals.append(",?");
    }
    if (hasRunSerial) {
      cols.append(",run_serial");
      vals.append(",?");
    }
    return "INSERT INTO monster_ground_loot(" + cols + ") VALUES(" + vals + ")";
  }

  private static int nextRunSerial(Connection conn, long characterId, String lootRunId)
      throws SQLException {
    String sql =
        "SELECT COALESCE(MAX(run_serial), 0) + 1 FROM monster_ground_loot"
            + " WHERE character_id=? AND run_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, lootRunId);
      try (ResultSet rs = ps.executeQuery()) {
        long next = rs.next() ? rs.getLong(1) : 1L;
        if (next < 1L || next > MonsterLootDao.MAX_RUN_SERIAL) {
          throw new IllegalStateException("Ground-loot serial space exhausted");
        }
        return (int) next;
      }
    }
  }

  private static void insertLedgerItem(
      Connection conn, long claimId, ClaimRequest req, LootEntry entry, int ordinal,
      int groundSerial) throws SQLException {
    String sql =
        "INSERT INTO l016_chest_drop_items("
            + "claim_id,shared_run_id,sector_id,target_id,ordinal,ground_serial,"
            + "item_id,quantity,gold,grade,enhance_level,npc_rank,x,y,z)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, claimId);
      ps.setString(2, req.sharedRunId());
      ps.setString(3, req.sectorId());
      ps.setString(4, req.targetId());
      ps.setInt(5, ordinal);
      ps.setInt(6, groundSerial);
      ps.setString(7, entry.itemId());
      ps.setInt(8, entry.count());
      ps.setLong(9, entry.gold());
      ps.setString(10, entry.grade());
      ps.setInt(11, entry.enhanceLevel());
      ps.setInt(12, entry.rank());
      ps.setFloat(13, req.x());
      ps.setFloat(14, req.y());
      ps.setFloat(15, req.z());
      if (ps.executeUpdate() != 1) {
        throw new SQLException("Ledger drop item insert affected 0 rows");
      }
    }
  }

  private static Set<String> readTableColumns(Connection conn, String tableName)
      throws SQLException {
    Set<String> cols = new HashSet<>();
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String name = rs.getString("name");
        if (name != null) {
          cols.add(name.toLowerCase());
        }
      }
    }
    return cols;
  }
}
