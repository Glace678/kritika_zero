// 【模块职责】宠物远征保管箱入库上限管控、0x9912 推送编码解码与 0xDF8A 单账本原子领删闭环。
// 【上游入口与下游输出】供远征结算与 0xDF8A 路由委派调用；读写 p9_pet_storage 并经 L014PetStorageInventoryGrant 单账本发放。
// 【线程模型与不变量】ensureSchema 独立幂等提交；0xDF8A 独立入口经 WriteTxn.withFiveSecondWait 串行化防并发双领，满包回滚不丢记录。
// 【修改后的验证入口】运行 L014PetMutexAndStorageTest、PetExpeditionMutexRegression 与 Phase9PetExpeditionRegression。

package org.jfzr.expansion.l014;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l014.L014PetStorageInventoryGrant.InventoryFullException;
import org.jfzr.feature.SoloEndgamePolicy;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

/**
 * Transactional pet storage service and wire codec for {@code 0x9912 UpdatePetStorage} and {@code
 * 0xDF8A / 0x911E DeletePetStorage}.
 */
public final class L014PetStorageService {
  public static final int OP_UPDATE_PET_STORAGE = 0x9912;
  public static final int OP_DELETE_PET_STORAGE_C2S = 0xDF8A;
  public static final int OP_DELETE_PET_STORAGE_S2C = 0x911E;

  /** Tag16 from {@code p12_s2c_catalog.tsv:600}: {@code PetStorageInfos|array|33899|14652}. */
  public static final int PET_STORAGE_INFOS_TAG16 = 33899;
  public static final int PET_STORAGE_INFO_TYPE_TAG = OpcodeHash.hash16("Apple::PetStorageInfo");
  public static final int DEFAULT_TAB_CAPACITY = L014PetStorageInventoryGrant.DEFAULT_TAB_CAPACITY;

  /**
   * Explicit opt-in switch for experimental 4-field {@code Apple::PetStorageInfo} wire encoding.
   * Disabled by default because {@code native_structured_schema.xml:49} confirms native writer
   * {@code 005071d0} is not exported.
   */
  public static final String PROP_EXPERIMENTAL_0X9912_ENTRIES =
      "jfzr.l014.petStorage.experimentalEntries";

  private static final int MAX_WIRE_ENTRIES = 65535;
  private static final String TABLE_PET_STORAGE = "p9_pet_storage";
  private static final String CLAIM_SAVEPOINT = "l014_pet_storage_claim";

  public enum StorageStatus {
    OK(0),
    INVALID_ARGUMENT(1),
    STORAGE_FULL(2),
    NOT_FOUND_OR_FORBIDDEN(3),
    INVENTORY_FULL(4),
    QUANTITY_OVERFLOW(5);

    private final int code;

    StorageStatus(int code) {
      this.code = code;
    }

    public int code() {
      return code;
    }
  }

  public record StorageEntry(long oid, String itemId, int count) {}

  public record EnqueueResult(StorageStatus status, long oid, int currentCount) {}

  public record ClaimResult(
      StorageStatus status, long oid, boolean rewardReceive, String itemId, int count) {}

  private record RawStorageRow(String itemId, long rawCount) {}

  private L014PetStorageService() {}

  /** Idempotently initializes {@code p9_pet_storage} outside caller transactions. */
  public static void ensureSchema(Database db) throws SQLException {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    try (Connection conn = db.open();
        WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
      ensureSchema(conn);
      txn.commit();
    }
  }

  /** Idempotently creates {@code p9_pet_storage} compatible with {@code Phase9Expansion}. */
  public static void ensureSchema(Connection conn) throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS " + TABLE_PET_STORAGE
              + "(oid INTEGER PRIMARY KEY,owner INTEGER,kind TEXT,n INTEGER)");
    }
  }

  /** Validates {@code 0x54C1} claimMode against the allowed whitelist {@code {0, 1, 2}}. */
  public static void validateClaimMode(int claimMode) {
    if (claimMode < 0 || claimMode > 2) {
      throw new IllegalArgumentException("Unsupported pet expedition claimMode: " + claimMode);
    }
  }

  /** Enqueues a reward into {@code p9_pet_storage} using {@link SoloEndgamePolicy} max count. */
  public static EnqueueResult enqueueStorageReward(
      Connection conn, long owner, String itemId, int count, String resourceRoot)
      throws SQLException {
    int maxCount = SoloEndgamePolicy.catalog(resourceRoot).petStorageMaxCount();
    return enqueueStorageReward(conn, owner, itemId, count, maxCount);
  }

  /** Enqueues a reward with strict {@code count > 0} and {@code petStorageMaxCount} enforcement. */
  public static EnqueueResult enqueueStorageReward(
      Connection conn, long owner, String itemId, int count, int petStorageMaxCount)
      throws SQLException {
    if (conn == null || owner <= 0L || itemId == null || itemId.isBlank()
        || count <= 0 || petStorageMaxCount <= 0) {
      return new EnqueueResult(StorageStatus.INVALID_ARGUMENT, 0L, 0);
    }
    int currentCount = countStorageRows(conn, owner);
    if (currentCount >= petStorageMaxCount) {
      return new EnqueueResult(StorageStatus.STORAGE_FULL, 0L, currentCount);
    }
    long oid = insertStorageRow(conn, owner, itemId.trim(), count);
    return new EnqueueResult(StorageStatus.OK, oid, currentCount + 1);
  }

  /** Loads all current storage entries for {@code owner} ordered by ascending {@code oid}. */
  public static List<StorageEntry> listStorageEntries(Connection conn, long owner)
      throws SQLException {
    if (conn == null || owner <= 0L || !TradeModels.tableExists(conn, TABLE_PET_STORAGE)) {
      return List.of();
    }
    List<StorageEntry> entries = new ArrayList<>();
    String sql = "SELECT oid, kind, n FROM " + TABLE_PET_STORAGE + " WHERE owner = ? ORDER BY oid ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String kind = rs.getString(2);
          entries.add(new StorageEntry(rs.getLong(1), kind == null ? "" : kind, Math.toIntExact(rs.getLong(3))));
        }
      }
    }
    return List.copyOf(entries);
  }

  /**
   * Encodes {@code 0x9912 UpdatePetStorage} per {@code p12_s2c_catalog.tsv:604}.
   *
   * <p>Because {@code native_structured_schema.xml:49} confirms {@code Apple::PetStorageInfo}
   * native writer ({@code 005071d0}) is not exported, production frames default to a protocol-safe
   * empty array (matching {@code RolePlayerInfoNativeCodec} and {@code
   * L013PartialCrestSnapshotBuilder}) unless {@link #PROP_EXPERIMENTAL_0X9912_ENTRIES} is
   * explicitly enabled.
   */
  public static Packet encodeUpdatePetStorage0x9912(List<StorageEntry> entries) {
    return encodeUpdatePetStorage0x9912(
        entries, Boolean.getBoolean(PROP_EXPERIMENTAL_0X9912_ENTRIES));
  }

  /**
   * Encodes {@code 0x9912 UpdatePetStorage}, optionally enabling the experimental 4-field element
   * encoding when {@code enableExperimentalEntries} is {@code true}.
   */
  public static Packet encodeUpdatePetStorage0x9912(
      List<StorageEntry> entries, boolean enableExperimentalEntries) {
    List<StorageEntry> safeEntries = entries == null ? List.of() : entries;
    if (safeEntries.size() > MAX_WIRE_ENTRIES) {
      throw new IllegalArgumentException("PetStorageInfos exceeds wire limit: " + safeEntries.size());
    }
    if (!enableExperimentalEntries || safeEntries.isEmpty()) {
      ContainerPayload emptyPayload = ContainerPayload.arrayOf(List.of(), 0);
      return P12BinaryWireCodec.encodeS2c(
          OP_UPDATE_PET_STORAGE, Map.of("PetStorageInfos", emptyPayload));
    }
    List<byte[]> encodedItems = new ArrayList<>(safeEntries.size());
    for (StorageEntry entry : safeEntries) {
      validateStorageEntryForWire(entry);
      PacketWriter itemWriter = new PacketWriter();
      itemWriter
          .u64(entry.oid())
          .bytes(RoleListBuilder.wstr(entry.itemId()))
          .u32(ItemHash.of(entry.itemId()))
          .u32(entry.count());
      encodedItems.add(itemWriter.toByteArray());
    }
    ContainerPayload payload = ContainerPayload.arrayOf(encodedItems, PET_STORAGE_INFO_TYPE_TAG);
    return P12BinaryWireCodec.encodeS2c(OP_UPDATE_PET_STORAGE, Map.of("PetStorageInfos", payload));
  }

  /** Decodes {@code 0x9912 UpdatePetStorage} body bytes and verifies all wire headers and hashes. */
  public static List<StorageEntry> decodeUpdatePetStorage0x9912(byte[] body) {
    if (body == null) {
      throw new IllegalArgumentException("0x9912 body must not be null");
    }
    PacketReader reader = new PacketReader(body);
    int tag16 = reader.u16();
    int type16 = reader.u16();
    if (tag16 != PET_STORAGE_INFOS_TAG16 || type16 != P12BinaryWireCodec.ARRAY_TYPE_TAG) {
      throw new IllegalArgumentException("0x9912 header mismatch: tag16=" + tag16 + " type16=" + type16);
    }
    int count = Math.toIntExact(reader.u32());
    if (count < 0 || count > MAX_WIRE_ENTRIES) {
      throw new IllegalArgumentException("0x9912 invalid entry count: " + count);
    }
    List<StorageEntry> decoded = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      decoded.add(readSingleStorageEntry(reader, i));
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("0x9912 trailing unread bytes: " + reader.remaining());
    }
    return List.copyOf(decoded);
  }

  /** Encodes {@code 0x911E DeletePetStorage} reply per {@code p12_s2c_catalog.tsv:599}. */
  public static Packet encodeDeletePetStorageReply0x911E(
      int result, boolean rewardReceive, long oid) {
    return P12BinaryWireCodec.encodeS2c(
        OP_DELETE_PET_STORAGE_S2C,
        Map.of(
            "Result", Integer.toUnsignedLong(result),
            "RewardReceive", rewardReceive,
            "OidPetStorage", oid));
  }

  /** Atomically executes {@code 0xDF8A} inside {@link WriteTxn#withFiveSecondWait}. */
  public static ClaimResult deleteOrClaimStorage0xDF8A(
      Database db, long owner, long oid, int rewardReceive) throws SQLException {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    if (owner <= 0L || oid <= 0L || (rewardReceive != 0 && rewardReceive != 1)) {
      return new ClaimResult(StorageStatus.INVALID_ARGUMENT, oid, rewardReceive == 1, "", 0);
    }
    try (Connection conn = db.open();
        WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
      ClaimResult result = deleteOrClaimStorage0xDF8AInTx(conn, owner, oid, rewardReceive);
      if (result.status() == StorageStatus.OK) {
        txn.commit();
      } else {
        txn.rollback();
      }
      return result;
    }
  }

  /** Executes {@code 0xDF8A} inside an existing write transaction with single-ledger credit. */
  public static ClaimResult deleteOrClaimStorage0xDF8AInTx(
      Connection conn, long owner, long oid, int rewardReceive) throws SQLException {
    if (conn == null || owner <= 0L || oid <= 0L || (rewardReceive != 0 && rewardReceive != 1)) {
      return new ClaimResult(StorageStatus.INVALID_ARGUMENT, oid, rewardReceive == 1, "", 0);
    }
    boolean receive = rewardReceive == 1;
    if (!TradeModels.tableExists(conn, TABLE_PET_STORAGE)) {
      return new ClaimResult(StorageStatus.NOT_FOUND_OR_FORBIDDEN, oid, receive, "", 0);
    }
    RawStorageRow row = loadOwnedStorageRow(conn, owner, oid);
    if (row == null) {
      return new ClaimResult(StorageStatus.NOT_FOUND_OR_FORBIDDEN, oid, receive, "", 0);
    }
    int safeCount = validateAndConvertQuantity(row.rawCount());
    if (safeCount <= 0) {
      return new ClaimResult(StorageStatus.QUANTITY_OVERFLOW, oid, receive, row.itemId(), 0);
    }
    if (!receive) {
      if (!deleteOwnedStorageRow(conn, owner, oid)) {
        return new ClaimResult(StorageStatus.NOT_FOUND_OR_FORBIDDEN, oid, false, "", 0);
      }
      return new ClaimResult(StorageStatus.OK, oid, false, row.itemId(), safeCount);
    }
    execSavepoint(conn, "SAVEPOINT " + CLAIM_SAVEPOINT);
    try {
      L014PetStorageInventoryGrant.grantSingleLedger(conn, owner, row.itemId(), safeCount);
      if (!deleteOwnedStorageRow(conn, owner, oid)) {
        rollbackSavepoint(conn, CLAIM_SAVEPOINT);
        return new ClaimResult(StorageStatus.NOT_FOUND_OR_FORBIDDEN, oid, true, "", 0);
      }
      execSavepoint(conn, "RELEASE SAVEPOINT " + CLAIM_SAVEPOINT);
    } catch (InventoryFullException full) {
      rollbackSavepoint(conn, CLAIM_SAVEPOINT);
      return new ClaimResult(StorageStatus.INVENTORY_FULL, oid, true, row.itemId(), 0);
    } catch (SQLException | RuntimeException ex) {
      rollbackSavepoint(conn, CLAIM_SAVEPOINT);
      throw ex;
    }
    return new ClaimResult(StorageStatus.OK, oid, true, row.itemId(), safeCount);
  }

  private static void execSavepoint(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void rollbackSavepoint(Connection conn, String name) throws SQLException {
    execSavepoint(conn, "ROLLBACK TO SAVEPOINT " + name);
    execSavepoint(conn, "RELEASE SAVEPOINT " + name);
  }

  private static int countStorageRows(Connection conn, long owner) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT count(*) FROM " + TABLE_PET_STORAGE + " WHERE owner = ?")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long insertStorageRow(Connection conn, long owner, String itemId, int count)
      throws SQLException {
    String sql = "INSERT INTO " + TABLE_PET_STORAGE + "(owner, kind, n) VALUES(?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, owner);
      ps.setString(2, itemId);
      ps.setInt(3, count);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        if (keys.next()) {
          return keys.getLong(1);
        }
      }
    }
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void validateStorageEntryForWire(StorageEntry entry) {
    if (entry == null || entry.oid() <= 0L || entry.itemId() == null
        || entry.itemId().isBlank() || entry.count() <= 0) {
      throw new IllegalArgumentException("Invalid StorageEntry for 0x9912 encoding");
    }
  }

  private static StorageEntry readSingleStorageEntry(PacketReader reader, int index) {
    int itemTag = reader.u16();
    int elemType = reader.u16();
    if (itemTag != P12BinaryWireCodec.itemTag16(index) || elemType != PET_STORAGE_INFO_TYPE_TAG) {
      throw new IllegalArgumentException("0x9912 element header mismatch at index " + index);
    }
    long oid = reader.u64();
    String itemId = readWideString(reader);
    int itemHash = (int) reader.u32();
    int qty = Math.toIntExact(reader.u32());
    if (oid <= 0L || itemId.isBlank() || qty <= 0 || itemHash != ItemHash.of(itemId)) {
      throw new IllegalArgumentException("0x9912 invalid element payload at index " + index);
    }
    return new StorageEntry(oid, itemId, qty);
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wide string length: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated wide string");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static RawStorageRow loadOwnedStorageRow(Connection conn, long owner, long oid)
      throws SQLException {
    String sql = "SELECT kind, n FROM " + TABLE_PET_STORAGE + " WHERE oid = ? AND owner = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, oid);
      ps.setLong(2, owner);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String kind = rs.getString(1);
        return (kind == null || kind.isBlank()) ? null : new RawStorageRow(kind.trim(), rs.getLong(2));
      }
    }
  }

  private static int validateAndConvertQuantity(long rawCount) {
    if (rawCount <= 0L) {
      return -1;
    }
    try {
      return Math.toIntExact(rawCount);
    } catch (ArithmeticException overflow) {
      return -1;
    }
  }

  private static boolean deleteOwnedStorageRow(Connection conn, long owner, long oid)
      throws SQLException {
    String sql = "DELETE FROM " + TABLE_PET_STORAGE + " WHERE oid = ? AND owner = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, oid);
      ps.setLong(2, owner);
      return ps.executeUpdate() == 1;
    }
  }
}
