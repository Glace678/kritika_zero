// 【模块职责】维护宽容版原版位置事件只读目录，支持从 XML/SQLite 预加载及按需回退读取 StageInfoDao.catalog()。
// 【上游入口与下游输出】启动期经 L016LenientXmlReader 装载；供 L016LocationFairPlayGuard 与 L016LocationEventDispatcher 无锁查询。
// 【线程模型与不变量】加载后全部以 Map.copyOf/List.copyOf 不可变缓存；热路径零磁盘 I/O 与零写库，完全线程安全。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更缓存或回退逻辑后运行 L016LocationEventEngineTest 核对宽容解析与并发查表。
package org.jfzr.expansion.l016;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.expansion.l016.L016LocationEventSpec.SectorKey;
import org.jfzr.expansion.l016.L016LocationEventSpec.SpawnSpec;
import org.jfzr.expansion.l016.L016LocationEventSpec.ZoneRule;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.UniversalStageCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 宽容版原版位置事件目录：支持多区域、UserCount>1、MonsterCount>=0 与 Achieve/Buffs。 */
public final class L016LenientEventCatalog {
  private static final Logger log = LoggerFactory.getLogger(L016LenientEventCatalog.class);
  private static final L016LenientEventCatalog EMPTY = new L016LenientEventCatalog(Map.of());

  private final Map<SectorKey, Map<String, L016LocationEventSpec>> bySector;
  private final ConcurrentHashMap<SectorKey, Map<String, L016LocationEventSpec>> fallbackCache =
      new ConcurrentHashMap<>();

  private L016LenientEventCatalog(Map<SectorKey, Map<String, L016LocationEventSpec>> raw) {
    Map<SectorKey, Map<String, L016LocationEventSpec>> frozen = new LinkedHashMap<>();
    for (var entry : raw.entrySet()) {
      frozen.put(entry.getKey(), Map.copyOf(entry.getValue()));
    }
    this.bySector = Map.copyOf(frozen);
  }

  public static L016LenientEventCatalog empty() {
    return EMPTY;
  }

  public static L016LenientEventCatalog of(Map<SectorKey, List<L016LocationEventSpec>> specs) {
    if (specs == null || specs.isEmpty()) {
      return EMPTY;
    }
    Map<SectorKey, Map<String, L016LocationEventSpec>> indexed = new LinkedHashMap<>();
    for (var entry : specs.entrySet()) {
      Map<String, L016LocationEventSpec> events = new LinkedHashMap<>();
      for (var spec : entry.getValue()) {
        events.putIfAbsent(spec.eventId(), spec);
      }
      indexed.put(entry.getKey(), events);
    }
    return new L016LenientEventCatalog(indexed);
  }

  /** 解析单份 AllM Stage XML 字节流，返回不可变宽容目录。 */
  public static L016LenientEventCatalog fromXmlBytes(String sourceName, byte[] xmlBytes)
      throws Exception {
    Map<SectorKey, Map<String, L016LocationEventSpec>> parsed = new LinkedHashMap<>();
    L016LenientXmlReader.parseStageXmlInto(sourceName, xmlBytes, parsed);
    return new L016LenientEventCatalog(parsed);
  }

  /** 启动期从资源根目录扫描 Common/Database/Stage 下的 XML（拒绝符号链接，单文件异常隔离）。 */
  public static L016LenientEventCatalog loadFromResourceRoot(Path resourceRoot) {
    if (resourceRoot == null) {
      return EMPTY;
    }
    Path stageDir = resourceRoot.toAbsolutePath().normalize().resolve("Common/Database/Stage");
    if (!Files.isDirectory(stageDir, LinkOption.NOFOLLOW_LINKS)) {
      return EMPTY;
    }
    Map<SectorKey, Map<String, L016LocationEventSpec>> merged = new LinkedHashMap<>();
    try (var walk = Files.find(stageDir, Integer.MAX_VALUE, L016LenientEventCatalog::isStageXml)) {
      List<Path> files = walk.sorted().toList();
      for (Path file : files) {
        parseFileSafely(file, merged);
      }
    } catch (Exception ex) {
      log.warn("[l016] 扫描 Stage 目录失败 {}: {}", stageDir, ex.getMessage());
    }
    return new L016LenientEventCatalog(merged);
  }

  /** 只读查询静态 SQLite 中的 SectorSpecificEventInfo 与关联子表。 */
  public static L016LenientEventCatalog loadFromSqlite(Connection conn) throws SQLException {
    Map<SectorKey, Map<String, L016LocationEventSpec>> merged = new LinkedHashMap<>();
    L016LenientXmlReader.readSqliteInto(conn, merged);
    return new L016LenientEventCatalog(merged);
  }

  /** 查找指定关卡与扇区下的位置事件；主表未命中时按需回退转换 StageInfoDao.catalog()。 */
  public L016LocationEventSpec find(
      String stageId, String sectorId, String eventId, UniversalStageCatalog fallbackCatalog) {
    if (stageId == null || sectorId == null || eventId == null) {
      return null;
    }
    SectorKey key = new SectorKey(stageId, sectorId);
    Map<String, L016LocationEventSpec> sectorEvents = bySector.get(key);
    if (sectorEvents != null && sectorEvents.containsKey(eventId)) {
      return sectorEvents.get(eventId);
    }
    return resolveFallbackSector(key, fallbackCatalog).get(eventId);
  }

  /** 返回指定扇区下已索引的全部不可变位置事件列表。 */
  public List<L016LocationEventSpec> sectorEvents(
      String stageId, String sectorId, UniversalStageCatalog fallbackCatalog) {
    if (stageId == null || sectorId == null) {
      return List.of();
    }
    SectorKey key = new SectorKey(stageId, sectorId);
    Map<String, L016LocationEventSpec> direct = bySector.get(key);
    if (direct != null && !direct.isEmpty()) {
      return List.copyOf(direct.values());
    }
    return List.copyOf(resolveFallbackSector(key, fallbackCatalog).values());
  }

  public int totalEventCount() {
    int count = 0;
    for (var sectorMap : bySector.values()) {
      count += sectorMap.size();
    }
    return count;
  }

  private Map<String, L016LocationEventSpec> resolveFallbackSector(
      SectorKey key, UniversalStageCatalog fallbackCatalog) {
    if (fallbackCatalog == null) {
      return Map.of();
    }
    return fallbackCache.computeIfAbsent(key, k -> convertCompiledSector(k, fallbackCatalog));
  }

  private static Map<String, L016LocationEventSpec> convertCompiledSector(
      SectorKey key, UniversalStageCatalog catalog) {
    StageGraph.Sector sector = safeSectorLookup(catalog, key);
    if (sector == null || sector.locations().isEmpty()) {
      return Map.of();
    }
    Map<String, L016LocationEventSpec> converted = new LinkedHashMap<>();
    for (StageGraph.LocationEffect effect : sector.locations()) {
      ZoneRule zone =
          new ZoneRule(
              effect.center().x(),
              effect.center().z(),
              effect.range().x(),
              effect.range().z(),
              effect.users());
      L016LocationEventSpec spec =
          new L016LocationEventSpec(
              effect.id(),
              "ENTER_LOCATION",
              List.of(zone),
              effect.monsters(),
              convertPopulations(effect.actors()),
              List.of());
      converted.putIfAbsent(spec.eventId(), spec);
    }
    return Map.copyOf(converted);
  }

  private static StageGraph.Sector safeSectorLookup(
      UniversalStageCatalog catalog, SectorKey key) {
    try {
      return catalog.sector(key.stageId(), key.sectorId());
    } catch (IllegalArgumentException ambiguous) {
      return null;
    }
  }

  private static List<SpawnSpec> convertPopulations(List<StageGraph.Population> actors) {
    List<SpawnSpec> spawns = new ArrayList<>(actors.size());
    for (var actor : actors) {
      double px = actor.position() == null ? 0.0 : actor.position().x();
      double pz = actor.position() == null ? 0.0 : actor.position().z();
      double dx = actor.direction() == null ? 0.0 : actor.direction().x();
      double dy = actor.direction() == null ? 0.0 : actor.direction().y();
      double dz = actor.direction() == null ? 1.0 : actor.direction().z();
      spawns.add(
          new SpawnSpec(
              actor.npc(),
              actor.action(),
              px,
              pz,
              dx,
              dy,
              dz,
              actor.sourcePosition(),
              actor.sourceDirection()));
    }
    return List.copyOf(spawns);
  }

  private static boolean isStageXml(Path path, BasicFileAttributes attrs) {
    if (attrs.isSymbolicLink() || attrs.isDirectory()) {
      return false;
    }
    return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xml");
  }

  private static void parseFileSafely(
      Path file, Map<SectorKey, Map<String, L016LocationEventSpec>> merged) {
    try {
      byte[] bytes = Files.readAllBytes(file);
      L016LenientXmlReader.parseStageXmlInto(file.getFileName().toString(), bytes, merged);
    } catch (Exception ex) {
      log.debug("[l016] 跳过非标准或无法解析的 XML {}: {}", file.getFileName(), ex.getMessage());
    }
  }
}
