// 【模块职责】专项回归验证城镇木桩 DPS 多库隔离、安全清零、线上场景/增量校验及怪物波次竞速榜分页与搜索。
// 【上游入口与下游输出】通过 P12WaveRouter 派发 0x140C / 0xC215 / 0xE252 报文，验证 P12CombatStageService 与 StageLobbyStateStore。
// 【线程模型与不变量】独立临时 SQLite 库单线程执行，退出时关闭批写引擎、清理 DB 缓存并删除临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】只读前置依赖（本边界内不越界修改）：StageG12LifecycleBridge 的 SYNC_BATCH_LIMIT=128 懒同步截断与启发式造数、p12_wire_schemas.tsv 中 0xE252 S2C 映射。

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.session.Session;

public final class VillageDpsAndMonsterWaveRegression {
  private static int assertions;

  private VillageDpsAndMonsterWaveRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("城镇木桩与波次榜回归失败: " + label);
    }
  }

  private static Session makeOfflineSession(int charId, String name) {
    Session session = new Session("vdps-off-" + charId, null, null);
    session.characterId(charId);
    session.accountId(charId);
    session.playerSerial(charId * 10);
    session.account(name);
    return session;
  }

  private static Session makeOnlineSession(EmbeddedChannel channel, int charId, String name) {
    Session session = new Session("vdps-on-" + charId, channel, null);
    session.characterId(charId);
    session.accountId(charId);
    session.playerSerial(charId * 10);
    session.account(name);
    return session;
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "派发成功 op=0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    check(sink.size() == 1, "单条回包 op=0x" + Integer.toHexString(opcode));
    check(
        sink.get(0).opcode() == schema.s2cOpcode(),
        "回包 S2C 协议号对齐 schema op=0x" + Integer.toHexString(opcode));
    byte[] replyBody = sink.get(0).body();
    if (StageRankingStore.supportsStageRank(opcode)) {
      return decodeRankReply(schema, replyBody);
    }
    return P12BinaryWireCodec.decodeReply(schema, replyBody);
  }

  private static Map<String, Object> decodeRankReply(
      P12BinaryWireCodec.RouteSchema schema, byte[] body) {
    PacketReader reader = new PacketReader(body);
    LinkedHashMap<String, Object> decoded = new LinkedHashMap<>();
    for (P12BinaryWireCodec.FieldSpec field : schema.fields()) {
      decoded.put(field.name(), readRankField(field, reader));
    }
    check(reader.remaining() == 0, "波次榜回包无尾部残留字节");
    return decoded;
  }

  private static Object readRankField(P12BinaryWireCodec.FieldSpec field, PacketReader reader) {
    return switch (field.type()) {
      case "bool" -> reader.u8() != 0;
      case "u8", "i8" -> reader.u8();
      case "u16", "i16" -> reader.u16();
      case "u32", "i32" -> reader.u32();
      case "u64", "i64" -> reader.u64();
      case "wstring" -> readWideString(reader);
      case "date_time" -> {
        check(reader.u16() == field.tag16(), "date_time tag");
        check(reader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "date_time type");
        yield reader.u64();
      }
      case "struct_hdr" -> {
        check(reader.u16() == field.tag16(), "struct tag");
        check(reader.u16() == field.type16(), "struct type");
        yield field.tag16() + ":" + field.type16();
      }
      case "array" -> readMonsterWaveArray(field, reader);
      default -> throw new IllegalArgumentException("不支持的测试字段类型: " + field.type());
    };
  }

  private static List<Map<String, Object>> readMonsterWaveArray(
      P12BinaryWireCodec.FieldSpec field, PacketReader reader) {
    check(reader.u16() == field.tag16(), "array tag");
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "array type");
    int count = (int) reader.u32();
    List<Map<String, Object>> items = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "波次榜条目 tag");
      check(reader.u16() == StageRankingStore.MONSTER_WAVE_RANK_ELEM_TYPE16, "波次榜条目 type16");
      LinkedHashMap<String, Object> entry = new LinkedHashMap<>();
      entry.put("RankNumber", reader.u32());
      entry.put("OidPlayer", reader.u64());
      entry.put("PlayerId", readWideString(reader));
      entry.put("Level", reader.u32());
      entry.put("AttackPowerForSecond", reader.u64());
      entry.put("Point", reader.u32());
      entry.put("IsOvercome", reader.u8() != 0);
      items.add(entry);
    }
    return items;
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    check(codeUnits >= 1 && codeUnits * 2 <= reader.remaining(), "合法 wstring 长度");
    byte[] raw = reader.bytes(codeUnits * 2);
    check(raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0, "wstring 以 NUL 结尾");
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> asRankList(Map<String, Object> map, String key) {
    return (List<Map<String, Object>>) map.get(key);
  }

  private static long asLong(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).longValue();
  }

  private static int asInt(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static void seedAuthoritativeCharacter(
      Database db, int charId, String name, double weaponAtk) throws Exception {
    db.applySchema();
    try (java.sql.Connection conn = db.open();
        java.sql.Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT, BaseStatusId TEXT, ActionListId TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, EquipPosition TEXT, Grade TEXT, LimitLevel TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT, EquipInfo_MaxDurability TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT NOT NULL, item_level INTEGER, grade TEXT, equip_category TEXT, equip_part TEXT, base_status_id TEXT, attack_power REAL, src_file TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS EquipSlotIndex(slot_name TEXT PRIMARY KEY, slot_index INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL, instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER DEFAULT 0, slot_index INTEGER DEFAULT 0, item_serial INTEGER DEFAULT 1, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LEGEND', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER DEFAULT 0, tab INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER NOT NULL, status_key TEXT NOT NULL, factor REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(level, status_key))");
      st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY, panel_attack_power REAL NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER DEFAULT 0, tier TEXT DEFAULT 'BRONZE', sub INTEGER DEFAULT 1)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL, status_key TEXT NOT NULL, value INTEGER DEFAULT 0, PRIMARY KEY(character_id, status_key))");
      st.execute("INSERT OR REPLACE INTO ClassInfo(row_id, ClassType, Id, BaseStatusId) VALUES(1, 10, 'Warrior', 'Strength')");
      st.execute("INSERT OR REPLACE INTO DefaultStatusData(row_id, Key, StatusType, Range) VALUES (1,'AttackPower','Int','(0, 999999999)'),(2,'AttackSpeed','Float','(0, 1000)'),(3,'Strength','Int','(0, 999999)'),(4,'CriticalRating','Int','(0, 999999)'),(5,'CriticalDamageRate','Float','(0, 100)'),(6,'CriticalDamageRatePlusToMonster','Float','(0, 100)'),(7,'CriticalBonusRate','Float','(0, 100)'),(8,'DamagePlusRate','Float','(0, 100)'),(9,'DamagePlus','Int','(0, 999999999)'),(10,'DamageMinusRate','Float','(0, 100)'),(11,'DamageMinus','Int','(0, 999999999)'),(12,'TierAttackPower','Int','(0, 999999999)'),(13,'MaxHp','Int','(1, 999999999)'),(14,'MaxMp','Int','(1, 999999999)')");
      st.execute("INSERT OR REPLACE INTO stage_combat_power_setting(key, value) VALUES ('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)");
      st.execute("INSERT OR REPLACE INTO stage_combat_power_critical_requirement(level, required_rating) VALUES(60, 1791.95)");
      st.execute("INSERT OR REPLACE INTO EquipSlotIndex(slot_name, slot_index) VALUES('MAIN_WEAPON', 0)");
      st.execute("INSERT OR REPLACE INTO ItemInfo(row_id, Id, src_file, EquipPosition, Grade, LimitLevel, EquipInfo_Status_key, EquipInfo_Status_value, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) VALUES(1001, 'Weapon_Vdps', 'w.xml', 'MAIN_WEAPON', 'LEGEND', '1', 'AttackPower', '" + weaponAtk + "', 'Strength', '100')");
      st.execute("INSERT OR REPLACE INTO item_detail(equip_id, item_def_id, item_level, grade, equip_category, equip_part, base_status_id, attack_power, src_file) VALUES(1001, 'Weapon_Vdps', 60, 'LEGEND', 'WEAPON', 'MAIN_WEAPON', 'Strength', " + weaponAtk + ", 'w.xml')");
      st.execute("INSERT OR REPLACE INTO account(id, login, password_hash) VALUES(" + charId + ", '" + name + "', 'h')");
      st.execute("INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id, level, gold) VALUES(" + charId + ", " + charId + ", 0, '" + name + "', 10, 60, 1000)");
      st.execute("INSERT OR REPLACE INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_id, item_row_id, equipped, tab) VALUES(1, " + charId + ", 0, 0, 1001, 'Weapon_Vdps', 1001, 1, 0)");
      st.execute("INSERT OR REPLACE INTO character_equipment(character_id, slot, equip_id, instance_id) VALUES(" + charId + ", 'MAIN_WEAPON', 1001, 1)");
      st.execute("INSERT OR REPLACE INTO equipment_instance_status(instance_id, kind, status_key, value, source) VALUES(1, 'STATUS', 'AttackPower', " + weaponAtk + ", 'test')");
    }
  }

  private static void verifyDpsRollback(Database db, P12WaveStateDao dao, boolean reset) throws Exception {
    int id = reset ? 8402 : 8401;
    String name = reset ? "ResetHero" : "UpdateHero";
    seedAuthoritativeCharacter(db, id, name, 7000);
    Session hero = makeOfflineSession(id, name);
    hero.currentStage("Ep01Village01");
    long power = TownCombatPowerSync.computeAuthoritativeCombatPower(db, hero, id).orElseThrow();
    long sessionBefore = 37L, peakBefore = 91L;
    String currentKey = StageLobbyStateStore.KEY_VILLAGE_DPS_SESSION;
    String peakKey = StageLobbyStateStore.KEY_VILLAGE_DPS_PEAK;
    dao.upsertProgressionState(id, currentKey, "37", 37);
    dao.upsertProgressionState(id, peakKey, "91", 91);
    check(power > peakBefore && P12CombatStageService.peakVillageDps(dao, id) == peakBefore,
        "seed legitimate reference power and previously published peak");
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TRIGGER refuse_peak BEFORE INSERT ON p12_progression_state "
          + "WHEN NEW.character_id=" + id + " AND NEW.state_key='village_dps_peak' "
          + "BEGIN SELECT RAISE(ABORT,'training peak unavailable'); END");
      try {
        if (reset) {
          P12CombatStageService.resetVillageDpsPeak(dao, id);
        } else {
          dispatchAndDecode(db, hero, P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
              new PacketWriter().u64(power).toByteArray());
        }
        throw new AssertionError("failed storage returned success");
      } catch (IllegalStateException failure) {
        Throwable cause = failure;
        while (cause.getCause() != null) {
          cause = cause.getCause();
        }
        check(cause instanceof java.sql.SQLException && cause.getMessage().contains("training peak unavailable"),
            "keep SQLite rollback reason");
      } finally {
        st.execute("DROP TRIGGER refuse_peak");
      }
    }
    long remembered = P12CombatStageService.peakVillageDps(id);
    long current = P12CombatStageService.currentVillageDps(dao, id);
    long persisted = Long.parseLong(dao.loadProgressionValue(id, peakKey, "-1"));
    check(remembered == peakBefore && current == sessionBefore && persisted == peakBefore,
        "DPS rollback split: reset=" + reset + " cache=" + remembered + " current=" + current + " peak=" + persisted);
    Map<String, Object> retry = dispatchAndDecode(db, hero, P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
        new PacketWriter().u64(power).toByteArray());
    check(asLong(retry, "Value") == power && P12CombatStageService.currentVillageDps(dao, id) == power
        && P12CombatStageService.peakVillageDps(dao, id) == power, "legitimate retry commits both values");
    P12CombatStageService.resetVillageDpsPeak(dao, id);
    check(P12CombatStageService.peakVillageDps(id) == 0L && P12CombatStageService.currentVillageDps(dao, id) == 0L
        && Long.parseLong(dao.loadProgressionValue(id, peakKey, "-1")) == 0L, "reset commits both scores and cache");
  }

  private static void verifyMultiDbIsolation() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-vdps-iso-");
    Path pathA = dir.resolve("dbA.db");
    Path pathB = dir.resolve("dbB.db");
    Database dbA = new Database(pathA.toString());
    Database dbB = new Database(pathB.toString());
    try {
      seedAuthoritativeCharacter(dbA, 801, "IsoHeroA", 8000.0);
      seedAuthoritativeCharacter(dbB, 801, "IsoHeroB", 2000.0);
      P12WaveStateDao daoA = new P12WaveStateDao(dbA);
      P12WaveStateDao daoB = new P12WaveStateDao(dbB);
      Session heroA = makeOfflineSession(801, "IsoHeroA");
      Session heroB = makeOfflineSession(801, "IsoHeroB");

      long expectedA = org.jfzr.protocol.TownCombatPowerSync
          .computeAuthoritativeCombatPower(dbA, heroA, 801).orElseThrow();
      long expectedB = org.jfzr.protocol.TownCombatPowerSync
          .computeAuthoritativeCombatPower(dbB, heroB, 801).orElseThrow();
      check(expectedA > 0L && expectedB > 0L && expectedA != expectedB,
          "dbA 与 dbB 权威战力均有效且可区分: A=" + expectedA + " B=" + expectedB);

      dispatchAndDecode(
          dbA, heroA, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(77777L).toByteArray());
      check(P12CombatStageService.peakVillageDps(daoA, 801) == expectedA, "dbA 峰值落库权威值并忽略伪造 77777");
      check(P12CombatStageService.currentVillageDps(daoA, 801) == expectedA, "dbA 实时值落库权威值");
      check(P12CombatStageService.peakVillageDps(daoB, 801) == 0L, "dbB 同 characterId 不受 dbA 污染");
      check(P12CombatStageService.currentVillageDps(daoB, 801) == 0L, "dbB 实时值保持 0");

      dispatchAndDecode(
          dbB, heroB, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(33333L).toByteArray());
      check(P12CombatStageService.peakVillageDps(801) == expectedB, "兼容静态 peakVillageDps 绑定最近活跃 dbB");
      check(P12CombatStageService.peakVillageDps(daoA, 801) == expectedA, "dbA 峰值不受 dbB 覆盖");
      check(P12CombatStageService.peakVillageDps(daoB, 801) == expectedB, "dbB 峰值独立为权威值");

      P12CombatStageService.resetVillageDpsPeak(dbB);
      check(P12CombatStageService.peakVillageDps(daoA, 801) == expectedA, "驱逐 dbB 缓存不影响 dbA");
      P12CombatStageService.resetVillageDpsPeak(daoA, 801);
      check(P12CombatStageService.peakVillageDps(daoA, 801) == 0L, "显式 resetVillageDpsPeak 清零 dbA 峰值");
      check(P12CombatStageService.currentVillageDps(daoA, 801) == 0L, "显式 resetVillageDpsPeak 同步清零实时值");
    } finally {
      cleanupDb(dbA, pathA);
      cleanupDb(dbB, pathB);
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyVillageDpsResetAndOnlineGuards(Database db, P12WaveStateDao dao)
      throws Exception {
    seedAuthoritativeCharacter(db, 802, "TownDummyHero", 8000.0);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session online = makeOnlineSession(channel, 802, "TownDummyHero");
      online.currentStage("Ep01Village01");

      long highPower = org.jfzr.protocol.TownCombatPowerSync
          .computeAuthoritativeCombatPower(db, online, 802).orElseThrow();
      Map<String, Object> first = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(50000L).toByteArray());
      check(asLong(first, "Value") == highPower
          && P12CombatStageService.currentVillageDps(dao, 802) == highPower
          && P12CombatStageService.peakVillageDps(dao, 802) == highPower,
          "城镇木桩首次上报同时更新权威实时值与历史峰值");

      try (java.sql.Connection conn = db.open();
          java.sql.Statement st = conn.createStatement()) {
        st.execute("UPDATE character_inventory SET equipped = 0 WHERE character_id = 802");
        st.execute("DELETE FROM character_equipment WHERE character_id = 802");
      }
      long lowPower = org.jfzr.protocol.TownCombatPowerSync
          .computeAuthoritativeCombatPower(db, online, 802).orElseThrow();
      check(lowPower > 0L && lowPower < highPower,
          "卸下武器后权威战力下降: low=" + lowPower + " high=" + highPower);

      Map<String, Object> lower = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(30000L).toByteArray());
      check(asLong(lower, "Value") == lowPower
          && P12CombatStageService.currentVillageDps(dao, 802) == lowPower
          && P12CombatStageService.peakVillageDps(dao, 802) == highPower,
          "较低权威值解耦落库且不降低历史峰值");

      P12CombatStageService.resetVillageDpsSession(dao, 802);
      check(P12CombatStageService.currentVillageDps(dao, 802) == 0L
          && P12CombatStageService.peakVillageDps(dao, 802) == highPower,
          "专用 resetVillageDpsSession 入口清零会话值且保留历史峰值");

      long spike = StageLobbyStateStore.MAX_ONLINE_VILLAGE_DPS_DELTA + 1L;
      Map<String, Object> spikeReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(spike).toByteArray());
      check(asLong(spikeReply, "Value") == lowPower
          && P12CombatStageService.currentVillageDps(dao, 802) == lowPower
          && P12CombatStageService.peakVillageDps(dao, 802) == highPower,
          "客户端伪造异常增量被忽略且不污染峰值");

      P12CombatStageService.resetVillageDpsSession(dao, 802);
      verifyNonTownRejection(db, dao, online, highPower);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyNonTownRejection(
      Database db, P12WaveStateDao dao, Session online, long expectedPeak) {
    String[] blockedScenes = {
      null, "", "   ", "Ep01Stage01", "Arena_Village01", "MonsterWave_Town01",
      "Pvp_Lobby01", "Raid_Town01", "ChaosTower_Lobby01", "Bad Town;drop"
    };
    for (String scene : blockedScenes) {
      online.currentStage(scene);
      Map<String, Object> reply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(88000L).toByteArray());
      check(asLong(reply, "Value") == expectedPeak
          && P12CombatStageService.peakVillageDps(dao, 802) == expectedPeak
          && P12CombatStageService.currentVillageDps(dao, 802) == 0L,
          "非城镇场景发送 0x140C 被拒: " + scene);
    }
    online.currentStage("Ep01Stage01");
    Map<String, Object> dungeonZero = dispatchAndDecode(
        db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(0L).toByteArray());
    check(asLong(dungeonZero, "Value") == expectedPeak, "副本内发送 0L 被拒并返回历史峰值");
  }

  private static void verifyMonsterWavePaginationAndSearch(Database db, P12WaveStateDao dao) {
    check(StageRankingStore.recordMonsterWaveClear(dao, 901, "WaveTieA", 1, 70, 25, 20000, 60000L, 50000L, true), "seed 901");
    check(StageRankingStore.recordMonsterWaveClear(dao, 902, "WaveTieB", 2, 70, 25, 20000, 60000L, 50000L, true), "seed 902 tie");
    check(StageRankingStore.recordMonsterWaveClear(dao, 903, "WaveThird", 3, 69, 25, 20000, 65000L, 48000L, true), "seed 903");
    check(StageRankingStore.recordMonsterWaveClear(dao, 904, "WaveFourth", 4, 68, 22, 18000, 55000L, 45000L, false), "seed 904");
    check(StageRankingStore.recordMonsterWaveClear(dao, 905, "WaveFifth", 5, 67, 20, 16000, 50000L, 42000L, false), "seed 905");

    Session third = makeOfflineSession(903, "WaveThird");
    Session unranked = makeOfflineSession(999, "WaveUnranked");

    Map<String, Object> page1 = dispatchAndDecode(
        db, third, P12CombatStageService.OP_MONSTER_WAVE_RANK, new PacketWriter().u32(1).u32(2).toByteArray());
    List<Map<String, Object>> list1 = asRankList(page1, "Top100RankList");
    check(asLong(page1, "TotalRankCount") == 5L && asLong(page1, "PageIndex") == 1L
        && asLong(page1, "PageCount") == 3L && asLong(page1, "RankNumber") == 3L,
        "0xC215 第 1 页分页元信息与自身并列后排名正确");
    check(list1.size() == 2 && asLong(list1.get(0), "RankNumber") == 1L
        && asLong(list1.get(1), "RankNumber") == 1L
        && "WaveTieA".equals(list1.get(0).get("PlayerId"))
        && "WaveTieB".equals(list1.get(1).get("PlayerId")),
        "0xC215 第 1 页并列第 1 名正确");

    Map<String, Object> page2 = dispatchAndDecode(
        db, third, P12CombatStageService.OP_MONSTER_WAVE_RANK, new PacketWriter().u32(2).u32(2).toByteArray());
    List<Map<String, Object>> list2 = asRankList(page2, "Top100RankList");
    check(asLong(page2, "PageIndex") == 2L && list2.size() == 2
        && asLong(list2.get(0), "RankNumber") == 3L && "WaveThird".equals(list2.get(0).get("PlayerId"))
        && asLong(list2.get(1), "RankNumber") == 4L && "WaveFourth".equals(list2.get(1).get("PlayerId")),
        "0xC215 第 2 页跳过并列第 2 名返回第 3、4 名");

    Map<String, Object> page3 = dispatchAndDecode(
        db, unranked, P12CombatStageService.OP_MONSTER_WAVE_RANK, new PacketWriter().u32(3).u32(2).toByteArray());
    List<Map<String, Object>> list3 = asRankList(page3, "Top100RankList");
    check(asLong(page3, "PageIndex") == 3L && asLong(page3, "RankNumber") == 0L
        && Boolean.FALSE.equals(page3.get("IsMyRank"))
        && list3.size() == 1 && asLong(list3.get(0), "RankNumber") == 5L,
        "0xC215 第 3 页与未上榜玩家 RankNumber=0 正确");

    check(P12BinaryWireCodec.route(P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK).s2cOpcode() == 12051,
        "0xE252 映射至原生 S2C 12051");
    Map<String, Object> searchTie = dispatchAndDecode(
        db, third, P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK, RoleListBuilder.wstr("WaveTieB"));
    check(asInt(searchTie, "Result") == 0 && "10381:12713".equals(searchTie.get("Rank"))
        && asLong(searchTie, "RankNumber") == 1L && asLong(searchTie, "OidPlayer") == 902L
        && "WaveTieB".equals(searchTie.get("PlayerId")) && asInt(searchTie, "ClassType") == 2
        && !searchTie.containsKey("Top100RankList") && !searchTie.containsKey("IsMyRank"),
        "0xE252 S2C 12051 精确搜索并列第 1 名 WaveTieB 正确");

    Map<String, Object> searchSelf = dispatchAndDecode(
        db, third, P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK, RoleListBuilder.wstr("WaveThird"));
    check(asInt(searchSelf, "Result") == 0 && "10381:12713".equals(searchSelf.get("Rank"))
        && asLong(searchSelf, "RankNumber") == 3L && asLong(searchSelf, "OidPlayer") == 903L
        && "WaveThird".equals(searchSelf.get("PlayerId")) && asInt(searchSelf, "ClassType") == 3
        && !searchSelf.containsKey("Top100RankList"),
        "0xE252 S2C 12051 精确搜索自身 WaveThird 返回单条 RankNumber=3");

    Map<String, Object> searchMiss = dispatchAndDecode(
        db, unranked, P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK, RoleListBuilder.wstr("NoSuchWavePlayer"));
    check(asInt(searchMiss, "Result") == 1 && "10381:12713".equals(searchMiss.get("Rank"))
        && asLong(searchMiss, "RankNumber") == 0L && !searchMiss.containsKey("Top100RankList"),
        "0xE252 S2C 12051 搜索未上榜玩家返回 Result=1 RankNumber=0 且无 Top100RankList");
  }

  private static Map<String, Object> readChannelVillageDpsReply(EmbeddedChannel channel) {
    Object msg = channel.readOutbound();
    check(msg != null, "在线 0x140C 必须下发合法 S2C 回包");
    byte[] body;
    if (msg instanceof Packet direct) {
      body = direct.body();
    } else {
      ByteBuf buf = (ByteBuf) msg;
      try {
        int totalLen = buf.readUnsignedShortLE();
        buf.skipBytes(4);
        body = new byte[Math.max(0, Math.min(buf.readableBytes(), totalLen - 6))];
        buf.readBytes(body);
      } finally {
        buf.release();
      }
    }
    var schema = P12BinaryWireCodec.route(P12CombatStageService.OP_CHANGE_VILLAGE_DPS);
    return P12BinaryWireCodec.decodeReply(schema, body);
  }

  private static void verifyOnlineAuthoritativeUnavailableFallback(
      Database db, Path dbPath, P12WaveStateDao dao) throws Exception {
    Path resPath = Files.isDirectory(Path.of("resource-minimal"))
        ? Path.of("resource-minimal") : Path.of("../resource-minimal");
    ServerConfig cfg = new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), resPath.toAbsolutePath().normalize().toString(),
        ServerConfig.FrameMode.DUMP, 4096, "TestWorld", "OK", "127.0.0.1", "WARN",
        false, 0, false, false, "", false, 1, 1, 1, 30, false, "", new SoloBalance(true, 0, 0, 0, 1, 1, 0));
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    EmbeddedChannel channel = new EmbeddedChannel();
    try (GameContext ctx = ctor.newInstance(cfg, db)) {
      Session online = makeOnlineSession(channel, 802, "TownDummyHero");
      online.currentStage("Ep01Village01");
      long existingPeak = P12CombatStageService.peakVillageDps(dao, 802);
      check(existingPeak > 0L, "在线降级测试前已有有效历史峰值");
      try (var conn = db.open(); var st = conn.createStatement()) {
        st.execute("DELETE FROM stage_combat_power_critical_requirement");
      }
      CharacterDao.Character ch = ctx.characters().findById(802L);
      check(TownCombatPowerSync.computeAuthoritativeCombatPower(ctx, online, ch).isEmpty(),
          "在线权威战力表缺失触发 IllegalStateException 时应降级返回 empty");
      Packet req = new Packet(P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(999999L).toByteArray());
      check(P12WaveRouter.tryHandle(ctx, online, req), "在线 0x140C 在权威计算异常时不得抛出未捕获异常");
      P12WaveRouter.flushBatchEngine(db);
      Map<String, Object> reply = readChannelVillageDpsReply(channel);
      check(asLong(reply, "Value") == existingPeak, "在线 authoritative_unavailable 降级回包保留历史峰值");
      check(P12CombatStageService.peakVillageDps(dao, 802) == existingPeak, "在线降级后峰值不被客户端伪造值污染");
    } finally {
      channel.finishAndReleaseAll();
      NpcClassifier.bindDatabase(null);
    }
  }

  private static void cleanupDb(Database db, Path dbPath) throws Exception {
    P12CombatStageService.resetVillageDpsPeak(db);
    P12WaveRouter.shutdownBatchEngine(db);
    db.close();
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  public static void main(String[] args) throws Exception {
    verifyMultiDbIsolation();
    Path dir = Files.createTempDirectory("jfzr-vdps-mw-");
    Path dbPath = dir.resolve("vdps-mw.db");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyVillageDpsResetAndOnlineGuards(db, dao);
      verifyDpsRollback(db, dao, false);
      verifyDpsRollback(db, dao, true);
      verifyMonsterWavePaginationAndSearch(db, dao);
      verifyOnlineAuthoritativeUnavailableFallback(db, dbPath, dao);
      System.out.println("{\"villageDpsAndMonsterWaveAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      cleanupDb(db, dbPath);
      Files.deleteIfExists(dir);
    }
  }
}
