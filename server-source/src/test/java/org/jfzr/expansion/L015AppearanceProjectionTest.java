// 【模块职责】L015 外观投影适配器回归测试：验证城镇藏武开关联动、非 solo 回放与边界隔离。
// 【上游入口与下游输出】独立运行于临时 SQLite 库；验证 L015AppearanceProjectionAdapter 与 15724/16326/0x5EEB 原生编解码。
// 【线程模型与不变量】单线程隔离临时库；不修改生产配置或共享源码，严格校验解码后的协议字段值。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L015AppearanceProjectionAdapter 或显隐协议后必须执行本测试并全部通过。

package org.jfzr.expansion;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.expansion.l015.L015AppearanceProjectionAdapter;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.WearPreferences;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleDynamicNativeCodec;
import org.jfzr.protocol.RoleOtherPlayerNativeCodec;
import org.jfzr.protocol.RolePartialNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;

public final class L015AppearanceProjectionTest {
  private static int checks = 0;

  private L015AppearanceProjectionTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l015-appearance-projection-");
    try {
      Path dbPath = work.resolve("l015.db");
      // Use SoloBalance.VANILLA so db.solo().enabled() == false (non-solo mode).
      try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
        require(!db.solo().enabled(), "test DB must run in non-solo mode");
        installBaseSchemaAndCharacters(db);
        ServerConfig config = ServerConfig.load();
        Constructor<GameContext> ctor =
            GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        try (GameContext ctx = ctor.newInstance(config, db)) {
          RoleBusinessFrames frames = new RoleBusinessFrames(ctx);
          RoleBusinessFrames.Scene scene =
              new RoleBusinessFrames.Scene(
                  2001, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, 7, false, true);

          testSelectorZeroTrueProjectsToSelfAndOther(db, frames, scene);
          testSelectorZeroUnsetAndFalseDefaultToZero(db, frames, scene);
          testNonSoloReplaysHiddenAndVisibleAvatar(db, frames, scene);
          testOtherSelectorDoesNotTriggerDisableWeapon(db, frames, scene);
          testImmutableSnapshotMapsAndNonOtherPacketPassthrough(db, frames, scene);
        }
      }
      System.out.println("PASS L015AppearanceProjectionTest checks=" + checks);
    } finally {
      deleteTree(work);
    }
  }

  private static void installBaseSchemaAndCharacters(Database db) throws Exception {
    String sql =
        """
        CREATE TABLE account(id INTEGER PRIMARY KEY, name TEXT, password_hash TEXT);
        CREATE TABLE game_character(
            id INTEGER PRIMARY KEY,
            account_id INTEGER,
            slot_index INTEGER,
            name TEXT,
            class_id INTEGER,
            level INTEGER,
            delete_at TEXT,
            updated_at TEXT);
        CREATE TABLE character_quest(character_id INTEGER, quest_id TEXT, state TEXT);
        CREATE TABLE role_protocol_status_type(status_key TEXT PRIMARY KEY, status_type TEXT);
        CREATE TABLE vip_scene_step_enum(tier TEXT PRIMARY KEY, wire_value INTEGER);
        CREATE TABLE character_title_slot(
            character_id INTEGER,
            slot INTEGER,
            title_id TEXT,
            PRIMARY KEY(character_id, slot));
        CREATE TABLE IF NOT EXISTS p4_hidden_equipment(
            character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
            selector INTEGER NOT NULL CHECK(selector BETWEEN 0 AND 31),
            hidden INTEGER NOT NULL CHECK(hidden IN(0,1)),
            PRIMARY KEY(character_id, selector));
        CREATE TABLE IF NOT EXISTS p4_avatar_visibility(
            character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
            tab INTEGER NOT NULL CHECK(tab IN(1,2)),
            slot INTEGER NOT NULL CHECK(slot BETWEEN 0 AND 14),
            visible INTEGER NOT NULL CHECK(visible IN(0,1)),
            PRIMARY KEY(character_id, tab, slot));
        CREATE TABLE IF NOT EXISTS p3_worn(
            character_id INTEGER NOT NULL,
            tab INTEGER NOT NULL,
            slot INTEGER NOT NULL,
            visible INTEGER NOT NULL DEFAULT 1,
            PRIMARY KEY(character_id, tab, slot));
        INSERT INTO vip_scene_step_enum VALUES('NONE', 0);
        INSERT INTO role_protocol_status_type VALUES('MaxHp', 'Int64'), ('MaxMp', 'Int64');
        INSERT INTO account(id, name, password_hash) VALUES (1, 'l015_acc', 'hash');
        INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, delete_at)
            VALUES (101, 1, 0, 'Hero101', 1, 70, NULL),
                   (102, 1, 1, 'Hero102', 1, 70, NULL),
                   (103, 1, 2, 'Hero103', 1, 70, NULL),
                   (104, 1, 3, 'Hero104', 1, 70, NULL);
        """;
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      for (String stmt : sql.split(";")) {
        if (!stmt.isBlank()) {
          st.execute(stmt);
        }
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static void testSelectorZeroTrueProjectsToSelfAndOther(
      Database db, RoleBusinessFrames frames, RoleBusinessFrames.Scene scene) {
    long charId = 101L;
    WearPreferences.setHidden(db, charId, Map.of(0, true));

    RoleBusinessFrames.Snapshot raw = snapshotFor(charId, "Hero101", false);
    RoleBusinessFrames.Snapshot patched = L015AppearanceProjectionAdapter.enrichSnapshot(db, raw);

    Packet dynamicPacket = frames.byOpcode(patched, RoleDynamicNativeCodec.OPCODE);
    NativeWireCodec.Decoded decodedDynamic = RoleDynamicNativeCodec.decode(dynamicPacket.body());
    Map<String, Object> dynamicInfo =
        (Map<String, Object>) decodedDynamic.values().get("DynamicInfo");
    require(
        Long.valueOf(1L).equals(dynamicInfo.get("DisableWeaponInVillage")),
        "selector=0 true -> 15724 DisableWeaponInVillage == 1L");
    List<Map<String, Object>> selfHidden =
        (List<Map<String, Object>>) dynamicInfo.get("HiddenEquipments");
    require(
        containsEntry(selfHidden, 0, 1),
        "selector=0 true -> 15724 HiddenEquipments contains {Key=0, Value=1}");

    Packet rawOther = frames.otherPlayer(raw, scene);
    Packet patchedOther =
        L015AppearanceProjectionAdapter.patchOtherPlayerPacket(db, charId, rawOther);
    require(
        patchedOther.opcode() == RoleOtherPlayerNativeCodec.OPCODE,
        "patched other-player packet opcode == 0x5EEB");

    NativeWireCodec.Decoded decodedOther = RoleOtherPlayerNativeCodec.decode(patchedOther.body());
    require(
        Long.valueOf(1L).equals(decodedOther.values().get("DisableWeaponInVillage")),
        "selector=0 true -> 0x5EEB DisableWeaponInVillage == 1L");
    List<Map<String, Object>> otherHidden =
        (List<Map<String, Object>>) decodedOther.values().get("HiddenEquipments");
    require(
        containsEntry(otherHidden, 0, 1),
        "selector=0 true -> 0x5EEB HiddenEquipments contains {Key=0, Value=1}");
  }

  @SuppressWarnings("unchecked")
  private static void testSelectorZeroUnsetAndFalseDefaultToZero(
      Database db, RoleBusinessFrames frames, RoleBusinessFrames.Scene scene) {
    long charId = 102L;

    // 1) Unset (fresh character with no p4_hidden_equipment row)
    RoleBusinessFrames.Snapshot rawUnset = snapshotFor(charId, "Hero102", false);
    RoleBusinessFrames.Snapshot patchedUnset =
        L015AppearanceProjectionAdapter.enrichSnapshot(db, rawUnset);
    Map<String, Object> dynUnset =
        (Map<String, Object>)
            RoleDynamicNativeCodec.decode(frames.byOpcode(patchedUnset, 15724).body())
                .values()
                .get("DynamicInfo");
    require(
        Long.valueOf(0L).equals(dynUnset.get("DisableWeaponInVillage")),
        "unset selector=0 -> 15724 DisableWeaponInVillage == 0L");

    Packet patchedOtherUnset =
        L015AppearanceProjectionAdapter.patchOtherPlayerPacket(
            db, charId, frames.otherPlayer(rawUnset, scene));
    NativeWireCodec.Decoded decOtherUnset =
        RoleOtherPlayerNativeCodec.decode(patchedOtherUnset.body());
    require(
        Long.valueOf(0L).equals(decOtherUnset.values().get("DisableWeaponInVillage")),
        "unset selector=0 -> 0x5EEB DisableWeaponInVillage == 0L");

    // 2) Explicitly set selector=0 to false
    WearPreferences.setHidden(db, charId, Map.of(0, false));
    RoleBusinessFrames.Snapshot patchedFalse =
        L015AppearanceProjectionAdapter.enrichSnapshot(db, rawUnset);
    Map<String, Object> dynFalse =
        (Map<String, Object>)
            RoleDynamicNativeCodec.decode(frames.byOpcode(patchedFalse, 15724).body())
                .values()
                .get("DynamicInfo");
    require(
        Long.valueOf(0L).equals(dynFalse.get("DisableWeaponInVillage")),
        "selector=0 false -> 15724 DisableWeaponInVillage == 0L");

    Packet patchedOtherFalse =
        L015AppearanceProjectionAdapter.patchOtherPlayerPacket(
            db, charId, frames.otherPlayer(rawUnset, scene));
    NativeWireCodec.Decoded decOtherFalse =
        RoleOtherPlayerNativeCodec.decode(patchedOtherFalse.body());
    require(
        Long.valueOf(0L).equals(decOtherFalse.values().get("DisableWeaponInVillage")),
        "selector=0 false -> 0x5EEB DisableWeaponInVillage == 0L");
  }

  @SuppressWarnings("unchecked")
  private static void testNonSoloReplaysHiddenAndVisibleAvatar(
      Database db, RoleBusinessFrames frames, RoleBusinessFrames.Scene scene) {
    long charId = 103L;
    require(!db.solo().enabled(), "non-solo replay check requires solo().enabled() == false");

    WearPreferences.setHidden(db, charId, Map.of(0, true, 16, true));
    Phase3Gear.visibility(db, charId, Map.of(1, Map.of(1, false, 2, true)));

    RoleBusinessFrames.Snapshot raw = snapshotFor(charId, "Hero103", false);
    RoleBusinessFrames.Snapshot patched = L015AppearanceProjectionAdapter.enrichSnapshot(db, raw);

    // 15724 dynamic frame replays HiddenEquipments and DisableWeaponInVillage
    Map<String, Object> dyn =
        (Map<String, Object>)
            RoleDynamicNativeCodec.decode(frames.byOpcode(patched, 15724).body())
                .values()
                .get("DynamicInfo");
    List<Map<String, Object>> hidden = (List<Map<String, Object>>) dyn.get("HiddenEquipments");
    require(
        containsEntry(hidden, 0, 1) && containsEntry(hidden, 16, 1),
        "non-solo 15724 replays HiddenEquipments");
    require(
        Long.valueOf(1L).equals(dyn.get("DisableWeaponInVillage")),
        "non-solo 15724 replays DisableWeaponInVillage=1L");

    // 16326 etc frame replays VisibleAvatar
    Packet etcPacket = frames.byOpcode(patched, 16326);
    NativeWireCodec.Decoded decodedEtc = RolePartialNativeCodec.decode(16326, etcPacket.body());
    List<Map<String, Object>> visibleAvatar =
        (List<Map<String, Object>>) decodedEtc.values().get("VisibleAvatar");
    require(
        hasAvatarVisibility(visibleAvatar, 1, 1, 0) && hasAvatarVisibility(visibleAvatar, 1, 2, 1),
        "non-solo 16326 replays VisibleAvatar tab=1 slots 1(0) and 2(1)");

    // 0x5EEB replays HiddenEquipments even when raw snapshot had empty HiddenEquipments
    Packet patchedOther =
        L015AppearanceProjectionAdapter.patchOtherPlayerPacket(
            db, charId, frames.otherPlayer(raw, scene));
    NativeWireCodec.Decoded decOther = RoleOtherPlayerNativeCodec.decode(patchedOther.body());
    List<Map<String, Object>> otherHidden =
        (List<Map<String, Object>>) decOther.values().get("HiddenEquipments");
    require(
        containsEntry(otherHidden, 0, 1) && containsEntry(otherHidden, 16, 1),
        "non-solo 0x5EEB replays HiddenEquipments");
  }

  @SuppressWarnings("unchecked")
  private static void testOtherSelectorDoesNotTriggerDisableWeapon(
      Database db, RoleBusinessFrames frames, RoleBusinessFrames.Scene scene) {
    long charId = 104L;
    WearPreferences.setHidden(db, charId, Map.of(16, true));

    RoleBusinessFrames.Snapshot raw = snapshotFor(charId, "Hero104", false);
    RoleBusinessFrames.Snapshot patched = L015AppearanceProjectionAdapter.enrichSnapshot(db, raw);

    Map<String, Object> dyn =
        (Map<String, Object>)
            RoleDynamicNativeCodec.decode(frames.byOpcode(patched, 15724).body())
                .values()
                .get("DynamicInfo");
    require(
        Long.valueOf(0L).equals(dyn.get("DisableWeaponInVillage")),
        "selector=16 true alone must keep 15724 DisableWeaponInVillage == 0L");
    List<Map<String, Object>> selfHidden = (List<Map<String, Object>>) dyn.get("HiddenEquipments");
    require(
        containsEntry(selfHidden, 16, 1),
        "selector=16 true still appears in 15724 HiddenEquipments");

    Packet patchedOther =
        L015AppearanceProjectionAdapter.patchOtherPlayerPacket(
            db, charId, frames.otherPlayer(raw, scene));
    NativeWireCodec.Decoded decOther = RoleOtherPlayerNativeCodec.decode(patchedOther.body());
    require(
        Long.valueOf(0L).equals(decOther.values().get("DisableWeaponInVillage")),
        "selector=16 true alone must keep 0x5EEB DisableWeaponInVillage == 0L");
    List<Map<String, Object>> otherHidden =
        (List<Map<String, Object>>) decOther.values().get("HiddenEquipments");
    require(
        containsEntry(otherHidden, 16, 1),
        "selector=16 true still appears in 0x5EEB HiddenEquipments");
  }

  private static void testImmutableSnapshotMapsAndNonOtherPacketPassthrough(
      Database db, RoleBusinessFrames frames, RoleBusinessFrames.Scene scene) {
    RoleBusinessFrames.Snapshot immutableSnapshot = snapshotFor(101L, "Hero101", true);
    RoleBusinessFrames.Snapshot patched =
        L015AppearanceProjectionAdapter.enrichSnapshot(db, immutableSnapshot);
    require(
        Long.valueOf(1L).equals(patched.dynamicInfo().get("DisableWeaponInVillage")),
        "immutable snapshot maps copied safely without UnsupportedOperationException");
    require(
        Long.valueOf(0L).equals(immutableSnapshot.dynamicInfo().get("DisableWeaponInVillage")),
        "original snapshot dynamicInfo remains unmodified");

    Packet unrelated = new Packet(15724, new byte[] {1, 2, 3});
    Packet passed = L015AppearanceProjectionAdapter.patchOtherPlayerPacket(db, 101L, unrelated);
    require(passed == unrelated, "non-0x5EEB packet passed through unchanged");

    // Sanity: otherPlayer packet for 101L is not null
    Packet other = frames.otherPlayer(immutableSnapshot, scene);
    require(other.opcode() == RoleOtherPlayerNativeCodec.OPCODE, "otherPlayer opcode is 0x5EEB");
  }

  private static RoleBusinessFrames.Snapshot snapshotFor(
      long id, String name, boolean immutableMaps) {
    CharacterDao.Character ch =
        new CharacterDao.Character(
            id, 1L, 0, name, 1, 70, 0L, 0L, 0L, new int[0], new int[0]);
    Map<String, Object> dynamic =
        immutableMaps ? Map.copyOf(RoleProtocolDefaults.dynamic()) : RoleProtocolDefaults.dynamic();
    Map<String, Object> etc =
        immutableMaps ? Map.copyOf(RoleProtocolDefaults.etc()) : RoleProtocolDefaults.etc();
    Map<String, Object> customizing =
        Map.of("CustomizingPartDatas", List.of(), "SelectedSkinColorIndex", 0L);
    List<Map<String, Object>> emptySkills =
        RoleProtocolDefaults.skillSetKeys().stream()
            .map(k -> Map.<String, Object>of("Key", (long) k, "Value", List.of()))
            .toList();
    return new RoleBusinessFrames.Snapshot(
        "l015_acc",
        ch,
        new EquipmentSnapshot(id, List.of(), ""),
        "WARRIOR",
        "WARRIOR",
        "Idle",
        10000L + id,
        Map.of(),
        dynamic,
        customizing,
        Map.of("MaxHp", 1000.0, "MaxMp", 500.0),
        emptySkills,
        List.of(),
        etc,
        new VipEffectsDao.Active(0, "NONE", false, Map.of()));
  }

  private static boolean containsEntry(
      List<Map<String, Object>> entries, int expectedKey, int expectedValue) {
    if (entries == null) {
      return false;
    }
    for (Map<String, Object> entry : entries) {
      Object k = entry.get("Key");
      Object v = entry.get("Value");
      if (k instanceof Number kn
          && v instanceof Number vn
          && kn.intValue() == expectedKey
          && vn.intValue() == expectedValue) {
        return true;
      }
    }
    return false;
  }

  @SuppressWarnings("unchecked")
  private static boolean hasAvatarVisibility(
      List<Map<String, Object>> tabs, int tab, int slot, int expectedVisible) {
    if (tabs == null) {
      return false;
    }
    for (Map<String, Object> tabEntry : tabs) {
      Object tabKey = tabEntry.get("Key");
      if (tabKey instanceof Number tn && tn.intValue() == tab) {
        List<Map<String, Object>> slots = (List<Map<String, Object>>) tabEntry.get("Value");
        return containsEntry(slots, slot, expectedVisible);
      }
    }
    return false;
  }

  private static void require(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
    checks++;
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
