// 【模块职责】双源加载副本 4 类隐藏彩蛋规则（只读 SQLite 规则表优先，无外部资源时回退离线确定性夹具）。
// 【上游入口与下游输出】L016SecretRoomEngine 按 stageId/sectorId 查询踏板暗门、隐藏雕像、乱入怪与密室宝箱规则；只读查询 Database。
// 【线程模型与不变量】构造完成后全部集合不可变，支持多线程并发只读访问；不修改 StageGraphReader 或任何存量表。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增夹具规则或只读表映射后运行 L016SecretRoomEngineTest 与 L016RedTeamSecurityTest。

package org.jfzr.expansion.l016;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Dual-source easter egg rule catalog supporting read-only SQLite tables, Stage XML, and explicit offline fixtures. */
public final class L016StageEasterEggCatalog {
  private static final Logger log = LoggerFactory.getLogger(L016StageEasterEggCatalog.class);
  public static final String FIXTURE_STAGE_ID = "St01_SecretRuins";
  public static final String FIXTURE_SECTOR_1 = "Sec01";
  public static final String FIXTURE_SECTOR_2 = "Sec02";
  public static final String FIXTURE_SECRET_SECTOR = "Sec04_Secret";
  public static final String FIXTURE_PLATE_EVENT_ID = "EV_L016_PLATE_01";
  public static final int FIXTURE_DOOR_GATE_ID = 4001;
  public static final int FIXTURE_STATUE_SERIAL = 91001;
  public static final String FIXTURE_STATUE_NPC_ID = "Npc_L016_SecretStatue";
  public static final int FIXTURE_HIDDEN_WARP_GATE_ID = 4002;
  public static final String FIXTURE_INTRUSION_ID = "INTR_L016_GOBLIN_KING";
  public static final String FIXTURE_INTRUSION_NPC_ID = "Npc_L016_TreasureGoblin";
  public static final int FIXTURE_INTRUSION_NPC_SERIAL = 92001;
  public static final String FIXTURE_CHEST_ID = "CHEST_L016_GOLD_01";

  public record Rect2D(float minX, float minZ, float maxX, float maxZ) {
    public boolean contains(float x, float z) {
      return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
    }
  }

  public record LootEntry(
      String itemId,
      int count,
      long gold,
      String grade,
      int enhanceLevel,
      int rank,
      float durability) {}

  public record PressurePlateRule(
      String stageId,
      String sectorId,
      String eventId,
      Rect2D triggerArea,
      int warpGateId,
      SweptColliderCCD.Box doorBlocker) {}

  public record StatueGateRule(
      String stageId,
      String sectorId,
      String statueNpcId,
      int statueSerial,
      String targetSecretSectorId,
      int hiddenWarpGateId,
      float x,
      float z,
      long maxHp,
      int level) {}

  public record IntrusionRule(
      String stageId,
      String sectorId,
      String intrusionId,
      String npcId,
      int npcSerial,
      float spawnX,
      float spawnZ,
      long maxHp,
      int level,
      List<LootEntry> drops) {}

  public record ChestRule(
      String stageId,
      String secretSectorId,
      String chestId,
      int requiredGateId,
      Rect2D interactionArea,
      int sourceSerial,
      List<LootEntry> drops) {}

  private final List<PressurePlateRule> pressurePlates;
  private final List<StatueGateRule> statueGates;
  private final List<IntrusionRule> intrusions;
  private final List<ChestRule> chests;
  private final boolean loadedFromDatabase;
  private final boolean loadedFromXml;
  private final Set<String> loadedCategories;

  private L016StageEasterEggCatalog(
      List<PressurePlateRule> pressurePlates,
      List<StatueGateRule> statueGates,
      List<IntrusionRule> intrusions,
      List<ChestRule> chests,
      boolean loadedFromDatabase,
      boolean loadedFromXml,
      Set<String> loadedCategories) {
    this.pressurePlates = List.copyOf(pressurePlates);
    this.statueGates = List.copyOf(statueGates);
    this.intrusions = List.copyOf(intrusions);
    this.chests = List.copyOf(chests);
    this.loadedFromDatabase = loadedFromDatabase;
    this.loadedFromXml = loadedFromXml;
    this.loadedCategories = Set.copyOf(loadedCategories);
  }

  public boolean isLoadedFromDatabase() {
    return loadedFromDatabase;
  }

  public boolean isLoadedFromXml() {
    return loadedFromXml;
  }

  public Set<String> loadedCategories() {
    return loadedCategories;
  }

  public Map<String, Integer> categoryCounts() {
    Map<String, Integer> counts = new LinkedHashMap<>();
    counts.put("PRESSURE_PLATES", pressurePlates.size());
    counts.put("STATUE_GATES", statueGates.size());
    counts.put("INTRUSIONS", intrusions.size());
    counts.put("CHESTS", chests.size());
    return Map.copyOf(counts);
  }

  public List<PressurePlateRule> pressurePlates() {
    return pressurePlates;
  }

  public List<StatueGateRule> statueGates() {
    return statueGates;
  }

  public List<IntrusionRule> intrusions() {
    return intrusions;
  }

  public List<ChestRule> chests() {
    return chests;
  }

  public static L016StageEasterEggCatalog offlineFixture() {
    SweptColliderCCD.Box doorBox =
        new SweptColliderCCD.Box(
            FIXTURE_DOOR_GATE_ID,
            new Vec(200.0, -10.0, 80.0),
            new Vec(210.0, 200.0, 220.0));
    PressurePlateRule plate =
        new PressurePlateRule(
            FIXTURE_STAGE_ID,
            FIXTURE_SECTOR_1,
            FIXTURE_PLATE_EVENT_ID,
            new Rect2D(100.0F, 100.0F, 160.0F, 160.0F),
            FIXTURE_DOOR_GATE_ID,
            doorBox);

    StatueGateRule statue =
        new StatueGateRule(
            FIXTURE_STAGE_ID,
            FIXTURE_SECTOR_2,
            FIXTURE_STATUE_NPC_ID,
            FIXTURE_STATUE_SERIAL,
            FIXTURE_SECRET_SECTOR,
            FIXTURE_HIDDEN_WARP_GATE_ID,
            140.0F,
            150.0F,
            5000L,
            35);

    List<LootEntry> goblinDrops =
        List.of(
            new LootEntry("Gold", 1, 2500L, "COMMON", 0, 3, 0.0F),
            new LootEntry("L016_GoblinTreasureKey", 1, 0L, "RARE", 0, 3, 0.0F));
    IntrusionRule intrusion =
        new IntrusionRule(
            FIXTURE_STAGE_ID,
            FIXTURE_SECTOR_2,
            FIXTURE_INTRUSION_ID,
            FIXTURE_INTRUSION_NPC_ID,
            FIXTURE_INTRUSION_NPC_SERIAL,
            180.0F,
            140.0F,
            12000L,
            40,
            goblinDrops);

    List<LootEntry> chestDrops =
        List.of(
            new LootEntry("Gold", 1, 5000L, "COMMON", 0, 4, 0.0F),
            new LootEntry("L016_SecretRelicBlade", 1, 0L, "RARE", 3, 4, 100.0F));
    ChestRule chest =
        new ChestRule(
            FIXTURE_STAGE_ID,
            FIXTURE_SECRET_SECTOR,
            FIXTURE_CHEST_ID,
            FIXTURE_HIDDEN_WARP_GATE_ID,
            new Rect2D(280.0F, 90.0F, 390.0F, 210.0F),
            93001,
            chestDrops);

    return new L016StageEasterEggCatalog(
        List.of(plate),
        List.of(statue),
        List.of(intrusion),
        List.of(chest),
        false,
        false,
        Set.of("OFFLINE_FIXTURE"));
  }

  public static L016StageEasterEggCatalog load(Database db) {
    return load(db, null);
  }

  public static L016StageEasterEggCatalog load(Database db, Path resourceRoot) {
    if (db == null && resourceRoot == null) {
      return emptyCatalog();
    }
    if (db == null) {
      return fromLoadedData(L016EasterEggDataLoader.loadAll(null, resourceRoot));
    }
    try (Connection conn = db.open()) {
      return fromLoadedData(L016EasterEggDataLoader.loadAll(conn, resourceRoot));
    } catch (SQLException ex) {
      log.warn("[l016] Failed to open database for easter egg catalog: {}", ex.getMessage());
      if (resourceRoot != null) {
        return fromLoadedData(L016EasterEggDataLoader.loadAll(null, resourceRoot));
      }
      return emptyCatalog();
    }
  }

  private static L016StageEasterEggCatalog fromLoadedData(L016EasterEggDataLoader.LoadedData data) {
    return new L016StageEasterEggCatalog(
        data.pressurePlates(),
        data.statueGates(),
        data.intrusions(),
        data.chests(),
        data.loadedFromDatabase(),
        data.loadedFromXml(),
        data.loadedCategories());
  }

  private static L016StageEasterEggCatalog emptyCatalog() {
    return new L016StageEasterEggCatalog(
        List.of(), List.of(), List.of(), List.of(), false, false, Set.of());
  }

  public List<PressurePlateRule> pressurePlatesFor(String stageId, String sectorId) {
    List<PressurePlateRule> out = new ArrayList<>();
    for (PressurePlateRule rule : pressurePlates) {
      if (rule.stageId().equals(stageId) && rule.sectorId().equals(sectorId)) {
        out.add(rule);
      }
    }
    return Collections.unmodifiableList(out);
  }

  public List<StatueGateRule> statuesFor(String stageId, String sectorId) {
    List<StatueGateRule> out = new ArrayList<>();
    for (StatueGateRule rule : statueGates) {
      if (rule.stageId().equals(stageId) && rule.sectorId().equals(sectorId)) {
        out.add(rule);
      }
    }
    return Collections.unmodifiableList(out);
  }

  public StatueGateRule findStatueBySerial(String stageId, String sectorId, int statueSerial) {
    for (StatueGateRule rule : statueGates) {
      if (rule.stageId().equals(stageId)
          && rule.sectorId().equals(sectorId)
          && rule.statueSerial() == statueSerial) {
        return rule;
      }
    }
    return null;
  }

  public StatueGateRule findSecretGateForTarget(String stageId, String targetSecretSectorId) {
    for (StatueGateRule rule : statueGates) {
      if (rule.stageId().equals(stageId)
          && rule.targetSecretSectorId().equals(targetSecretSectorId)) {
        return rule;
      }
    }
    return null;
  }

  public IntrusionRule findIntrusion(String stageId, String requestedId) {
    for (IntrusionRule rule : intrusions) {
      if (!rule.stageId().equals(stageId)) {
        continue;
      }
      if (requestedId == null
          || requestedId.isBlank()
          || rule.intrusionId().equals(requestedId)
          || rule.npcId().equals(requestedId)) {
        return rule;
      }
    }
    return null;
  }

  public IntrusionRule findIntrusionBySerial(String stageId, int npcSerial) {
    for (IntrusionRule rule : intrusions) {
      if (rule.stageId().equals(stageId) && rule.npcSerial() == npcSerial) {
        return rule;
      }
    }
    return null;
  }

  public ChestRule findChest(String stageId, String sectorId, String chestId) {
    for (ChestRule rule : chests) {
      if (rule.stageId().equals(stageId)
          && rule.secretSectorId().equals(sectorId)
          && rule.chestId().equals(chestId)) {
        return rule;
      }
    }
    return null;
  }
}
