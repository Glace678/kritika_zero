// 【模块职责】按 p12_s2c_catalog.tsv 实现 0x08E5、0xE61A 及带真实 IdentifiedOptions 的 Soul 线编解码器。
// 【上游入口与下游输出】读取 L011SoulOptionStore 持久化投影生成 S2C 字节流，并提供逐字段对称反向解码器。
// 【线程模型与不变量】无状态纯编解码，空数组输出与 RolePartialNativeCodec/Phase9Payloads 逐字节兼容。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止改字段顺序与类型标签；修改后运行 L011SoulProtocolWireTest。
package org.jfzr.expansion.l011;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12ItemWireHelper;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.protocol.QuestCodec;

/**
 * Byte-accurate S2C wire codec and symmetric reverse decoder for L011 soul protocol frames:
 *
 * <ul>
 *   <li>{@code ChangeSoulEquipSets} ({@code 0x08E5} / 2277): {@code PlayerId|wstring; Serial|i32;
 *       SoulEquipSets|array}
 *   <li>{@code PartialListPlayersEquipSouls} ({@code 0xE61A} / 58906): {@code AccountId|wstring;
 *       PlayerId|wstring; EquipSouls|array; SoulEquipSets|array}
 *   <li>{@code IdentifySoul} reply ({@code 0xF460}): {@code Result|i32; IdentifiedSouls|array}
 *       carrying real persisted {@code IdentifiedOptions} ({@code Apple::IncreaseStatus})
 * </ul>
 */
public final class L011SoulWireCodec {
  public static final int OPCODE_CHANGE_SOUL_EQUIP_SETS = 0x08E5;
  public static final int OPCODE_PARTIAL_LIST_PLAYERS_EQUIP_SOULS = 0xE61A;
  public static final int OPCODE_IDENTIFY_SOUL_REPLY = 0xF460;

  public static final int ARRAY_TAG = Phase8EconomyCodec.ARRAY_TAG; // 14652
  public static final int FIELD_EQUIP_SOULS = OpcodeHash.hash16("EquipSouls"); // 60400
  public static final int FIELD_SOUL_EQUIP_SETS = OpcodeHash.hash16("SoulEquipSets"); // 14192
  public static final int FIELD_IDENTIFIED_OPTIONS = OpcodeHash.hash16("IdentifiedOptions");
  public static final int FIELD_IDENTIFIED_SOULS = OpcodeHash.hash16("IdentifiedSouls");
  public static final int FIELD_STATUS = OpcodeHash.hash16("Status");

  public static final int TYPE_SOUL = OpcodeHash.hash16("Apple::Soul");
  public static final int TYPE_SOUL_EQUIP_SET = OpcodeHash.hash16("Apple::SoulEquipSet");
  public static final int TYPE_INCREASE_STATUS = P12ItemWireHelper.TYPE_INCREASE_STATUS;

  public static final String DEFAULT_INCREASE_TYPE = "ADD";
  private static final int MAX_COLLECTION_SIZE = 256;

  private L011SoulWireCodec() {}

  public record SoulOptionRecord(
      String statKey, String increaseType, float value, float relativeRate) {
    public SoulOptionRecord {
      if (statKey == null || statKey.isBlank()) {
        throw new IllegalArgumentException("statKey must not be blank");
      }
      increaseType =
          (increaseType == null || increaseType.isBlank()) ? DEFAULT_INCREASE_TYPE : increaseType;
      if (!Float.isFinite(value) || !Float.isFinite(relativeRate)) {
        throw new IllegalArgumentException("Option float values must be finite");
      }
    }

    public static SoulOptionRecord fromStore(L011SoulOptionStore.SoulOption opt) {
      return new SoulOptionRecord(
          opt.statKey(), DEFAULT_INCREASE_TYPE, (float) opt.statValue(), 0.0f);
    }
  }

  public record SoulRecord(
      int soulHash,
      long oid,
      long owner,
      int level,
      List<SoulOptionRecord> identifiedOptions,
      boolean identified,
      boolean equipped) {
    public SoulRecord {
      if (soulHash == 0) {
        throw new IllegalArgumentException("soulHash must be non-zero");
      }
      if (oid <= 0 || owner <= 0) {
        throw new IllegalArgumentException("oid and owner must be > 0");
      }
      if (level < 0) {
        throw new IllegalArgumentException("level must be >= 0");
      }
      identifiedOptions = identifiedOptions == null ? List.of() : List.copyOf(identifiedOptions);
    }

    public static SoulRecord fromKind(
        String kind,
        long oid,
        long owner,
        int level,
        List<SoulOptionRecord> identifiedOptions,
        boolean identified,
        boolean equipped) {
      int hash = ItemHash.of(kind);
      if (hash == 0) {
        throw new IllegalArgumentException("Invalid soul kind hash for: " + kind);
      }
      return new SoulRecord(hash, oid, owner, level, identifiedOptions, identified, equipped);
    }

    public static SoulRecord fromPersisted(L011SoulOptionStore.PersistedSoul soul) {
      List<SoulOptionRecord> opts =
          soul.options().stream().map(SoulOptionRecord::fromStore).toList();
      return fromKind(
          soul.kind(),
          soul.oid(),
          soul.owner(),
          soul.level(),
          opts,
          soul.identified(),
          soul.equipped());
    }
  }

  public record SoulEquipSetRecord(
      String setId, int equipCount, List<SoulOptionRecord> bonusOptions) {
    public SoulEquipSetRecord {
      if (setId == null || setId.isBlank()) {
        throw new IllegalArgumentException("setId must not be blank");
      }
      if (equipCount < 0) {
        throw new IllegalArgumentException("equipCount must be >= 0");
      }
      bonusOptions = bonusOptions == null ? List.of() : List.copyOf(bonusOptions);
    }
  }

  public record ChangeSoulEquipSetsMessage(
      String playerId, int serial, List<SoulEquipSetRecord> soulEquipSets) {
    public ChangeSoulEquipSetsMessage {
      soulEquipSets = soulEquipSets == null ? List.of() : List.copyOf(soulEquipSets);
    }
  }

  public record PartialListPlayersEquipSoulsMessage(
      String accountId,
      String playerId,
      List<SoulRecord> equipSouls,
      List<SoulEquipSetRecord> soulEquipSets) {
    public PartialListPlayersEquipSoulsMessage {
      equipSouls = equipSouls == null ? List.of() : List.copyOf(equipSouls);
      soulEquipSets = soulEquipSets == null ? List.of() : List.copyOf(soulEquipSets);
    }
  }

  public record IdentifySoulReplyMessage(int status, List<SoulRecord> identifiedSouls) {
    public IdentifySoulReplyMessage {
      identifiedSouls = identifiedSouls == null ? List.of() : List.copyOf(identifiedSouls);
    }
  }

  // ---- 0x08E5 ChangeSoulEquipSets ----

  public static byte[] encodeChangeSoulEquipSets(
      String playerId, int serial, List<SoulEquipSetRecord> sets) {
    requireNonNull(playerId, "playerId");
    List<SoulEquipSetRecord> safeSets = sets == null ? List.of() : sets;
    PacketWriter writer = new PacketWriter();
    Phase9Wire.wide(writer, playerId);
    writer.u32(Integer.toUnsignedLong(serial));
    writeSoulEquipSets(writer, safeSets);
    return writer.toByteArray();
  }

  public static Packet encodeChangeSoulEquipSetsPacket(
      String playerId, int serial, List<SoulEquipSetRecord> sets) {
    return new Packet(
        OPCODE_CHANGE_SOUL_EQUIP_SETS, encodeChangeSoulEquipSets(playerId, serial, sets));
  }

  public static ChangeSoulEquipSetsMessage decodeChangeSoulEquipSets(byte[] payload) {
    requireNonNull(payload, "payload");
    PacketReader reader = new PacketReader(payload);
    String playerId = QuestCodec.readString(reader);
    int serial = (int) reader.u32();
    List<SoulEquipSetRecord> sets = readSoulEquipSets(reader);
    requireEndOfStream(reader, "ChangeSoulEquipSets");
    return new ChangeSoulEquipSetsMessage(playerId, serial, sets);
  }

  // ---- 0xE61A PartialListPlayersEquipSouls ----

  public static byte[] encodePartialListPlayersEquipSouls(
      String accountId,
      String playerId,
      List<SoulRecord> equipSouls,
      List<SoulEquipSetRecord> sets) {
    requireNonNull(accountId, "accountId");
    requireNonNull(playerId, "playerId");
    List<SoulRecord> safeSouls = equipSouls == null ? List.of() : equipSouls;
    List<SoulEquipSetRecord> safeSets = sets == null ? List.of() : sets;
    PacketWriter writer = new PacketWriter();
    Phase9Wire.wide(writer, accountId);
    Phase9Wire.wide(writer, playerId);
    writeSoulArray(writer, "EquipSouls", safeSouls);
    writeSoulEquipSets(writer, safeSets);
    return writer.toByteArray();
  }

  public static Packet encodePartialListPlayersEquipSoulsPacket(
      String accountId,
      String playerId,
      List<SoulRecord> equipSouls,
      List<SoulEquipSetRecord> sets) {
    return new Packet(
        OPCODE_PARTIAL_LIST_PLAYERS_EQUIP_SOULS,
        encodePartialListPlayersEquipSouls(accountId, playerId, equipSouls, sets));
  }

  public static PartialListPlayersEquipSoulsMessage decodePartialListPlayersEquipSouls(
      byte[] payload) {
    requireNonNull(payload, "payload");
    PacketReader reader = new PacketReader(payload);
    String accountId = QuestCodec.readString(reader);
    String playerId = QuestCodec.readString(reader);
    List<SoulRecord> equipSouls = readSoulArray(reader, "EquipSouls");
    List<SoulEquipSetRecord> sets = readSoulEquipSets(reader);
    requireEndOfStream(reader, "PartialListPlayersEquipSouls");
    return new PartialListPlayersEquipSoulsMessage(accountId, playerId, equipSouls, sets);
  }

  // ---- 0xF460 IdentifySoul reply with real IdentifiedOptions ----

  public static byte[] encodeIdentifySoulReply(int status, List<SoulRecord> identifiedSouls) {
    List<SoulRecord> safeSouls = identifiedSouls == null ? List.of() : identifiedSouls;
    PacketWriter writer = new PacketWriter();
    writer.u32(Integer.toUnsignedLong(status));
    writeSoulArray(writer, "IdentifiedSouls", safeSouls);
    return writer.toByteArray();
  }

  public static Packet encodeIdentifySoulReplyPacket(
      int status, List<SoulRecord> identifiedSouls) {
    return new Packet(
        OPCODE_IDENTIFY_SOUL_REPLY, encodeIdentifySoulReply(status, identifiedSouls));
  }

  public static IdentifySoulReplyMessage decodeIdentifySoulReply(byte[] payload) {
    requireNonNull(payload, "payload");
    PacketReader reader = new PacketReader(payload);
    int status = (int) reader.u32();
    List<SoulRecord> souls = readSoulArray(reader, "IdentifiedSouls");
    requireEndOfStream(reader, "IdentifySoulReply");
    return new IdentifySoulReplyMessage(status, souls);
  }

  // ---- Real DB projection helpers ----

  public static Packet projectPartialListPlayersEquipSouls(
      Database db, String accountId, String playerId, long owner) throws SQLException {
    try (Connection conn = db.open()) {
      return projectPartialListPlayersEquipSouls(conn, accountId, playerId, owner);
    }
  }

  public static Packet projectPartialListPlayersEquipSouls(
      Connection conn, String accountId, String playerId, long owner) throws SQLException {
    List<L011SoulOptionStore.PersistedSoul> persisted = loadProjectedEquippedSouls(conn, owner);
    List<SoulRecord> equipSouls = persisted.stream().map(SoulRecord::fromPersisted).toList();
    List<SoulEquipSetRecord> sets = deriveEquipSets(conn, persisted);
    return encodePartialListPlayersEquipSoulsPacket(accountId, playerId, equipSouls, sets);
  }

  public static Packet projectChangeSoulEquipSets(
      Database db, String playerId, int serial, long owner) throws SQLException {
    try (Connection conn = db.open()) {
      return projectChangeSoulEquipSets(conn, playerId, serial, owner);
    }
  }

  public static Packet projectChangeSoulEquipSets(
      Connection conn, String playerId, int serial, long owner) throws SQLException {
    List<L011SoulOptionStore.PersistedSoul> persisted = loadProjectedEquippedSouls(conn, owner);
    List<SoulEquipSetRecord> sets = deriveEquipSets(conn, persisted);
    return encodeChangeSoulEquipSetsPacket(playerId, serial, sets);
  }

  private static List<L011SoulOptionStore.PersistedSoul> loadProjectedEquippedSouls(
      Connection conn, long owner) throws SQLException {
    if (!L011SoulBonusCache.tableExists(conn, "l011_soul_equip_slot")) {
      return L011SoulOptionStore.loadEquippedSouls(conn, owner);
    }
    int activePage = L011SoulEquipSetStore.activePage(conn, owner);
    List<L011SoulEquipSetStore.EquippedSlot> slots =
        L011SoulEquipSetStore.listEquippedSlots(conn, owner, activePage);
    if (slots.isEmpty()) {
      if (L011SoulEquipSetStore.hasEquipPageState(conn, owner)) {
        return List.of();
      }
      return L011SoulOptionStore.loadEquippedSouls(conn, owner);
    }
    Map<Long, List<L011SoulOptionStore.SoulOption>> optionsByOid =
        L011SoulOptionStore.loadOptionsByOwner(conn, owner);
    List<L011SoulOptionStore.PersistedSoul> projected = new ArrayList<>(slots.size());
    for (L011SoulEquipSetStore.EquippedSlot slot : slots) {
      projected.add(
          new L011SoulOptionStore.PersistedSoul(
              slot.oid(),
              owner,
              slot.kind(),
              slot.level(),
              true,
              true,
              optionsByOid.getOrDefault(slot.oid(), List.of())));
    }
    return List.copyOf(projected);
  }

  /**
   * Derives active {@link SoulEquipSetRecord} entries using {@link L011SoulPassiveBonusEngine} set
   * key resolution and 2/4/6-piece resonance calculation.
   */
  public static List<SoulEquipSetRecord> deriveEquipSets(
      Connection conn, List<L011SoulOptionStore.PersistedSoul> equippedSouls) throws SQLException {
    if (equippedSouls == null || equippedSouls.isEmpty()) {
      return List.of();
    }
    Map<String, Integer> countsBySet = new LinkedHashMap<>();
    for (L011SoulOptionStore.PersistedSoul soul : equippedSouls) {
      String setId = L011SoulPassiveBonusEngine.resolveSetKey(conn, soul.kind());
      if (setId != null && !setId.isBlank()) {
        countsBySet.merge(setId, 1, Integer::sum);
      }
    }
    List<SoulEquipSetRecord> sets = new ArrayList<>(countsBySet.size());
    for (Map.Entry<String, Integer> entry : countsBySet.entrySet()) {
      Map<String, Double> resonance =
          L011SoulPassiveBonusEngine.computeSetResonanceBonuses(
              conn, entry.getKey(), entry.getValue());
      sets.add(
          new SoulEquipSetRecord(entry.getKey(), entry.getValue(), toOptionRecords(resonance)));
    }
    return List.copyOf(sets);
  }

  /**
   * In-memory fallback overload deriving active {@link SoulEquipSetRecord} entries using prefix set
   * key resolution and default 2/4/6-piece resonance bonuses.
   */
  public static List<SoulEquipSetRecord> deriveEquipSets(
      List<L011SoulOptionStore.PersistedSoul> equippedSouls) {
    if (equippedSouls == null || equippedSouls.isEmpty()) {
      return List.of();
    }
    Map<String, Integer> countsBySet = new LinkedHashMap<>();
    for (L011SoulOptionStore.PersistedSoul soul : equippedSouls) {
      String setId = L011SoulPassiveBonusEngine.resolveSetKeyFallback(soul.kind());
      if (setId != null && !setId.isBlank()) {
        countsBySet.merge(setId, 1, Integer::sum);
      }
    }
    List<SoulEquipSetRecord> sets = new ArrayList<>(countsBySet.size());
    for (Map.Entry<String, Integer> entry : countsBySet.entrySet()) {
      Map<String, Double> resonance =
          L011SoulPassiveBonusEngine.computeDefaultSetResonanceBonuses(entry.getValue());
      sets.add(
          new SoulEquipSetRecord(entry.getKey(), entry.getValue(), toOptionRecords(resonance)));
    }
    return List.copyOf(sets);
  }

  private static List<SoulOptionRecord> toOptionRecords(Map<String, Double> stats) {
    if (stats == null || stats.isEmpty()) {
      return List.of();
    }
    List<SoulOptionRecord> bonuses = new ArrayList<>(stats.size());
    for (Map.Entry<String, Double> stat : stats.entrySet()) {
      bonuses.add(
          new SoulOptionRecord(
              stat.getKey(), DEFAULT_INCREASE_TYPE, stat.getValue().floatValue(), 0.0f));
    }
    return List.copyOf(bonuses);
  }

  // ---- Low-level Apple::Soul / Apple::SoulEquipSet / Apple::IncreaseStatus wire helpers ----

  public static void writeSoul(PacketWriter writer, String label, SoulRecord soul) {
    writer.fieldTag(label).u16(TYPE_SOUL);
    if (soul == null) {
      writer.u32(0);
      return;
    }
    writer
        .u32(Integer.toUnsignedLong(soul.soulHash()))
        .u64(soul.oid())
        .u64(soul.owner())
        .u32(Integer.toUnsignedLong(soul.level()));
    writeIncreaseStatusList(writer, "IdentifiedOptions", soul.identifiedOptions());
    writer.u8(soul.identified() ? 1 : 0).u8(soul.equipped() ? 1 : 0);
  }

  public static SoulRecord readSoul(PacketReader reader, String label) {
    expectHeader(reader, OpcodeHash.hash16(label), TYPE_SOUL, label);
    int soulHash = (int) reader.u32();
    if (soulHash == 0) {
      return null;
    }
    long oid = reader.u64();
    long owner = reader.u64();
    int level = (int) reader.u32();
    List<SoulOptionRecord> options = readIncreaseStatusList(reader, "IdentifiedOptions");
    boolean identified = readBool(reader, "Identified");
    boolean equipped = readBool(reader, "Equipped");
    return new SoulRecord(soulHash, oid, owner, level, options, identified, equipped);
  }

  private static void writeSoulArray(
      PacketWriter writer, String fieldName, List<SoulRecord> souls) {
    if (souls.size() > MAX_COLLECTION_SIZE) {
      throw new IllegalArgumentException("Soul list exceeds max size: " + souls.size());
    }
    writer.fieldTag(fieldName).u16(ARRAY_TAG).u32(souls.size());
    for (int i = 0; i < souls.size(); i++) {
      writeSoul(writer, "item_" + i, souls.get(i));
    }
  }

  private static List<SoulRecord> readSoulArray(PacketReader reader, String fieldName) {
    int count = readArrayCount(reader, fieldName);
    List<SoulRecord> souls = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      SoulRecord soul = readSoul(reader, "item_" + i);
      if (soul == null) {
        throw new IllegalArgumentException("Unexpected null Apple::Soul in " + fieldName);
      }
      souls.add(soul);
    }
    return List.copyOf(souls);
  }

  private static void writeSoulEquipSets(
      PacketWriter writer, List<SoulEquipSetRecord> sets) {
    if (sets.size() > MAX_COLLECTION_SIZE) {
      throw new IllegalArgumentException("SoulEquipSets exceeds max size: " + sets.size());
    }
    writer.u16(FIELD_SOUL_EQUIP_SETS).u16(ARRAY_TAG).u32(sets.size());
    for (int i = 0; i < sets.size(); i++) {
      SoulEquipSetRecord set = sets.get(i);
      writer.fieldTag("item_" + i).u16(TYPE_SOUL_EQUIP_SET);
      Phase9Wire.wide(writer, set.setId());
      writer.u32(Integer.toUnsignedLong(set.equipCount()));
      writeIncreaseStatusList(writer, "Status", set.bonusOptions());
    }
  }

  private static List<SoulEquipSetRecord> readSoulEquipSets(PacketReader reader) {
    int count = readArrayCount(reader, "SoulEquipSets");
    List<SoulEquipSetRecord> sets = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      expectHeader(reader, OpcodeHash.hash16("item_" + i), TYPE_SOUL_EQUIP_SET, "SoulEquipSet");
      String setId = QuestCodec.readString(reader);
      int equipCount = (int) reader.u32();
      List<SoulOptionRecord> bonuses = readIncreaseStatusList(reader, "Status");
      sets.add(new SoulEquipSetRecord(setId, equipCount, bonuses));
    }
    return List.copyOf(sets);
  }

  private static void writeIncreaseStatusList(
      PacketWriter writer, String fieldName, List<SoulOptionRecord> options) {
    List<SoulOptionRecord> safe = options == null ? List.of() : options;
    if (safe.size() > MAX_COLLECTION_SIZE) {
      throw new IllegalArgumentException("Options list exceeds max size: " + safe.size());
    }
    writer.fieldTag(fieldName).u16(ARRAY_TAG).u32(safe.size());
    for (int i = 0; i < safe.size(); i++) {
      SoulOptionRecord opt = safe.get(i);
      writer.fieldTag("item_" + i).u16(TYPE_INCREASE_STATUS);
      Phase9Wire.wide(writer, opt.statKey());
      Phase9Wire.wide(writer, opt.increaseType());
      writer.f32(opt.value()).f32(opt.relativeRate());
    }
  }

  private static List<SoulOptionRecord> readIncreaseStatusList(
      PacketReader reader, String fieldName) {
    int count = readArrayCount(reader, fieldName);
    List<SoulOptionRecord> options = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      expectHeader(reader, OpcodeHash.hash16("item_" + i), TYPE_INCREASE_STATUS, fieldName);
      String statKey = QuestCodec.readString(reader);
      String increaseType = QuestCodec.readString(reader);
      float value = Float.intBitsToFloat((int) reader.u32());
      float relativeRate = Float.intBitsToFloat((int) reader.u32());
      options.add(new SoulOptionRecord(statKey, increaseType, value, relativeRate));
    }
    return List.copyOf(options);
  }

  private static int readArrayCount(PacketReader reader, String fieldName) {
    expectHeader(reader, OpcodeHash.hash16(fieldName), ARRAY_TAG, fieldName);
    long count = reader.u32();
    if (count < 0 || count > MAX_COLLECTION_SIZE) {
      throw new IllegalArgumentException("Invalid array count for " + fieldName + ": " + count);
    }
    return (int) count;
  }

  private static void expectHeader(
      PacketReader reader, int expectedFieldTag, int expectedTypeTag, String label) {
    int fieldTag = reader.u16();
    int typeTag = reader.u16();
    if (fieldTag != expectedFieldTag || typeTag != expectedTypeTag) {
      throw new IllegalArgumentException(
          "Unexpected wire header for "
              + label
              + ": got ("
              + fieldTag
              + ", "
              + typeTag
              + "), expected ("
              + expectedFieldTag
              + ", "
              + expectedTypeTag
              + ")");
    }
  }

  private static boolean readBool(PacketReader reader, String label) {
    int b = reader.u8();
    if (b != 0 && b != 1) {
      throw new IllegalArgumentException("Invalid boolean byte for " + label + ": " + b);
    }
    return b == 1;
  }

  private static void requireEndOfStream(PacketReader reader, String messageName) {
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Trailing bytes in " + messageName + ": " + reader.remaining());
    }
  }

  private static void requireNonNull(Object value, String name) {
    if (value == null) {
      throw new IllegalArgumentException(name + " must not be null");
    }
  }
}
