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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.expansion.l016.L016LenientXmlReader.ParsedStage;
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

  /** 启动期从资源根目录扫描 Common/Database/Stage 下的 XML，并按 StageList.xml 消解重名关卡。 */
  public static L016LenientEventCatalog loadFromResourceRoot(Path resourceRoot) {
    if (resourceRoot == null) {
      return EMPTY;
    }
    Path root = resourceRoot.toAbsolutePath().normalize();
    Path stageDir = root.resolve("Common/Database/Stage");
    if (!Files.isDirectory(stageDir, LinkOption.NOFOLLOW_LINKS)) {
      return EMPTY;
    }
    List<ParsedStage> allRecords = new ArrayList<>();
    Map<String, ParsedStage> unique = new LinkedHashMap<>();
    Set<String> ambiguous = new LinkedHashSet<>();
    try (var walk = Files.find(stageDir, Integer.MAX_VALUE, L016LenientEventCatalog::isStageXml)) {
      for (Path file : walk.sorted().toList()) {
        collectStageFile(stageDir, file, allRecords, unique, ambiguous);
      }
    } catch (Exception ex) {
      log.warn("[l016] 扫描 Stage 目录失败 {}: {}", stageDir, ex.getMessage());
    }
    disambiguateWithStageList(root, allRecords, unique, ambiguous);
    Map<SectorKey, Map<String, L016LocationEventSpec>> merged = new LinkedHashMap<>();
    for (ParsedStage stage : unique.values()) {
      L016LenientXmlReader.mergeEvents(stage.events(), merged);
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

  private static void collectStageFile(
      Path stageDir,
      Path file,
      List<ParsedStage> allRecords,
      Map<String, ParsedStage> unique,
      Set<String> ambiguous) {
    String relativePath = stageDir.relativize(file).toString().replace('\\', '/');
    for (ParsedStage stage : parseFileSafely(file, relativePath)) {
      allRecords.add(stage);
      if (ambiguous.contains(stage.stageId()) || unique.putIfAbsent(stage.stageId(), stage) != null) {
        unique.remove(stage.stageId());
        ambiguous.add(stage.stageId());
      }
    }
  }

  private static void disambiguateWithStageList(
      Path root,
      List<ParsedStage> allRecords,
      Map<String, ParsedStage> unique,
      Set<String> ambiguous) {
    if (ambiguous.isEmpty()) {
      return;
    }
    Path registry = root.resolve("Common/Database/StageList.xml");
    if (Files.isRegularFile(registry, LinkOption.NOFOLLOW_LINKS)) {
      resolveRegisteredStages(registry, allRecords, unique, ambiguous);
    }
    for (String unresolved : ambiguous) {
      log.warn("[l016] 重名关卡 {} 未在 StageList.xml 中唯一注册，已从自动加载排除", unresolved);
    }
  }

  private static void resolveRegisteredStages(
      Path registry,
      List<ParsedStage> allRecords,
      Map<String, ParsedStage> unique,
      Set<String> ambiguous) {
    List<String> registeredPaths;
    try {
      registeredPaths = L016LenientXmlReader.parseStageListPaths(Files.readAllBytes(registry));
    } catch (Exception ex) {
      log.warn("[l016] 解析 StageList.xml 失败 {}: {}", registry, ex.getMessage());
      return;
    }
    Map<String, List<ParsedStage>> byPath = ambiguousByPath(allRecords, ambiguous);
    Map<String, ParsedStage> selected = new LinkedHashMap<>();
    Set<String> conflicts = new LinkedHashSet<>();
    for (String path : registeredPaths) {
      selectRegistered(byPath.getOrDefault(path, List.of()), selected, conflicts);
    }
    conflicts.forEach(selected::remove);
    unique.putAll(selected);
    ambiguous.removeAll(selected.keySet());
  }

  private static Map<String, List<ParsedStage>> ambiguousByPath(
      List<ParsedStage> allRecords, Set<String> ambiguous) {
    Map<String, List<ParsedStage>> byPath = new LinkedHashMap<>();
    for (ParsedStage stage : allRecords) {
      if (ambiguous.contains(stage.stageId())) {
        String resource = ("/Database/Stage/" + stage.sourcePath()).toLowerCase(Locale.ROOT);
        byPath.computeIfAbsent(resource, ignored -> new ArrayList<>()).add(stage);
      }
    }
    return byPath;
  }

  private static void selectRegistered(
      List<ParsedStage> candidates, Map<String, ParsedStage> selected, Set<String> conflicts) {
    for (ParsedStage stage : candidates) {
      ParsedStage earlier = selected.putIfAbsent(stage.stageId(), stage);
      if (earlier != null && earlier != stage) {
        conflicts.add(stage.stageId());
      }
    }
  }

  private static List<ParsedStage> parseFileSafely(Path file, String relativePath) {
    try {
      byte[] bytes = Files.readAllBytes(file);
      return L016LenientXmlReader.parseStageRecords(relativePath, bytes);
    } catch (Exception ex) {
      log.warn("[l016] 跳过非标准或无法解析的 XML {}: {}", relativePath, ex.getMessage());
      return List.of();
    }
  }
}
