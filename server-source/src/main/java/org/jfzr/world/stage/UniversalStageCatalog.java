/* 【模块职责】完整扫描 Stage，按 StageList 注册路径消解重名，不以磁盘枚举顺序决定玩法。
 * 【上游入口与下游输出】WaveSpawner 在服务启动时加载；StageInfoDao 按关卡、扇区、触发组与子索引查询。
 * 【线程模型与不变量】全部文件成功才发布不可变快照；按源路径留存哈希，空资源包与编译失败绝不混淆。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩展语料后运行 tools/zenith_stages_verify.py，对照全目录和逐文件回执。
 */

package org.jfzr.world.stage;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class UniversalStageCatalog {
  public record Source(String path, String encoding, String sha256, String family, int records) {}

  private final Path root;
  private final List<Source> files;
  private final List<StageGraph> all;
  private final Map<String, StageGraph> unique;
  private final Set<String> ambiguous;
  private final StageReferences references;
  private final int directories;

  private UniversalStageCatalog(Builder builder) {
    root = builder.root;
    files = List.copyOf(builder.sources);
    all = List.copyOf(builder.records);
    unique = StageGraph.ordered(builder.unique);
    ambiguous = Set.copyOf(builder.ambiguous);
    references = builder.references;
    directories = builder.directories;
  }

  public static UniversalStageCatalog load(Path resources) {
    Path root = resources.toAbsolutePath().normalize();
    String explicit = System.getProperty("jfzr.stageListDb");
    if (explicit != null && !explicit.isBlank()) {
      return load(root, Path.of(explicit));
    }
    Path local = root.resolve("Common/Database/Sdb/StageList.db");
    Path client = root.resolveSibling("kritika_test/resource/Common/Database/Sdb/StageList.db");
    if (Files.isRegularFile(local)) {
      return load(root, local);
    }
    return load(root, Files.isRegularFile(client) ? client : null);
  }

  public static UniversalStageCatalog load(Path resources, Path binary) {
    var root = resources.toAbsolutePath().normalize();
    var builder = new Builder(root);
    var directory = root.resolve("Common/Database/Stage");
    if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
      if (binary != null) {
        throw new IllegalArgumentException("StageList supplied without Stage XML directory");
      }
      return new UniversalStageCatalog(builder);
    }
    try {
      builder.load(directory, binary);
      return new UniversalStageCatalog(builder);
    } catch (Exception failure) {
      throw new IllegalStateException("Could not compile stage catalog at " + directory, failure);
    }
  }

  private static final class Builder {
    final Path root;
    final List<Source> sources = new ArrayList<>();
    final List<StageGraph> records = new ArrayList<>();
    final Set<String> ambiguous = new LinkedHashSet<>();
    final Map<String, StageGraph> unique = new LinkedHashMap<>();
    final StageReferences references = new StageReferences();
    int directories;

    Builder(Path root) {
      this.root = root;
    }

    private record StageFile(String path, String codec, String digest, List<StageGraph> stages,
        StageNode auxiliary) {}

    void load(Path directory, Path binary) throws Exception {
      var xml = new StageXml();
      if (binary == null || Runtime.getRuntime().availableProcessors() < 4) {
        loadXml(directory, binary, xml);
        if (binary != null) {
          references.readBinary(binary);
        }
        return;
      }
      // Native StageList rows do not depend on the XML graph. Join before publishing either index.
      var thread = Thread.ofPlatform().daemon().name("stage-native-reference-loader").factory();
      try (var loader = Executors.newSingleThreadExecutor(thread)) {
        var nativeRows = loader.submit(() -> {
          references.readBinary(binary);
          return null;
        });
        try {
          loadXml(directory, binary, xml);
          awaitNative(nativeRows);
        } catch (Exception | Error failure) {
          nativeRows.cancel(true);
          throw failure;
        }
      }
    }

    private void loadXml(Path directory, Path binary, StageXml xml) throws Exception {
      scan(directory);
      resolveRegistered(xml);
      references.link(root, xml, unique, binary);
    }

    private static void awaitNative(Future<?> future) throws Exception {
      try {
        future.get();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw interrupted;
      } catch (ExecutionException transport) {
        var failure = transport.getCause();
        if (failure instanceof Exception problem) {
          throw problem;
        }
        if (failure instanceof Error fatal) {
          throw fatal;
        }
        throw new IllegalStateException("Native stage reference reader failed", failure);
      }
    }

    void scan(Path directory) throws Exception {
      List<Path> files;
      try (var walk = Files.find(directory, Integer.MAX_VALUE,
          (path, attributes) -> includeSource(directory, path, attributes))) {
        files = walk.sorted().toList();
      }
      if (files.isEmpty()) {
        throw new IllegalArgumentException("Stage directory contains no XML definitions");
      }
      org.jfzr.data.OrderedXmlBatch.visit(files, () -> {
        StageXml xml = StageXml.newReader();
        var graphs = new StageGraphReader();
        return path -> readFile(path, directory, xml, graphs);
      }, this::merge);
    }

    // The directory walker already retrieved these attributes. Avoid a second pair of file probes.
    private boolean includeSource(Path root, Path path, BasicFileAttributes attributes) {
      if (attributes.isSymbolicLink()) {
        throw new IllegalArgumentException("Symbolic link in Stage tree: " + path);
      }
      if (!attributes.isDirectory()) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xml");
      }
      if (!path.equals(root)) {
        directories++;
      }
      return false;
    }

    private static StageFile readFile(Path file, Path directory, StageXml xml, StageGraphReader graphs) {
      String source = directory.relativize(file).toString().replace('\\', '/');
      try {
        var parsed = xml.parse(file);
        var node = parsed.root();
        if (!"Stage".equals(node.tag)) {
          return new StageFile(source, parsed.codec(), parsed.digest(), List.of(), node);
        }
        var rows = StageXml.children(node, "item");
        if (rows.isEmpty()) {
          throw new IllegalArgumentException("No stage record");
        }
        var stages = rows.stream().map(row -> graphs.readStage(source, row)).toList();
        // Do not retain the XML field tree once the stage graphs have been projected.
        return new StageFile(source, parsed.codec(), parsed.digest(), stages, null);
      } catch (Exception failure) {
        throw new IllegalArgumentException("Invalid stage document " + source, failure);
      }
    }

    private void merge(StageFile file) {
      String family = "Stage";
      int count = file.stages().size();
      if (file.auxiliary() == null) {
        file.stages().forEach(this::add);
      } else {
        family = file.auxiliary().tag;
        references.auxiliary(file.path(), file.auxiliary());
        count = references.auxiliary().get(file.path()).ids().size();
      }
      sources.add(new Source(file.path(), file.codec(), file.digest(), family, count));
    }

    void resolveRegistered(StageXml xml) throws Exception {
      if (ambiguous.isEmpty()) {
        return;
      }
      Path registry = root.resolve("Common/Database/StageList.xml");
      if (!Files.isRegularFile(registry, LinkOption.NOFOLLOW_LINKS)) {
        return;
      }
      var container = xml.parse(registry).root();
      if (!"StageList".equals(container.tag)) {
        throw new IllegalArgumentException("Invalid StageList registration document");
      }
      var byPath = ambiguousByPath();
      var selected = new LinkedHashMap<String, StageGraph>();
      var conflicts = new LinkedHashSet<String>();
      for (var item : StageXml.children(container, "item")) {
        if ("resource".equals(item.type)) {
          String path = item.value.replace('\\', '/').toLowerCase(Locale.ROOT);
          selectRegistered(byPath.getOrDefault(path, List.of()), selected, conflicts);
        }
      }
      conflicts.forEach(selected::remove);
      unique.putAll(selected);
      ambiguous.removeAll(selected.keySet());
    }

    private Map<String, List<StageGraph>> ambiguousByPath() {
      var byPath = new LinkedHashMap<String, List<StageGraph>>();
      for (var stage : records) {
        if (ambiguous.contains(stage.id())) {
          String resource = ("/Database/Stage/" + stage.source()).toLowerCase(Locale.ROOT);
          byPath.computeIfAbsent(resource, key -> new ArrayList<>()).add(stage);
        }
      }
      return byPath;
    }

    private static void selectRegistered(
        List<StageGraph> records, Map<String, StageGraph> selected, Set<String> conflicts) {
      for (var stage : records) {
        var earlier = selected.putIfAbsent(stage.id(), stage);
        // Repeating a registry path refers to the same record; two definitions remain ambiguous.
        if (earlier != null && earlier != stage) {
          conflicts.add(stage.id());
        }
      }
    }

    void add(StageGraph graph) {
      records.add(graph);
      if (ambiguous.contains(graph.id()) || unique.putIfAbsent(graph.id(), graph) != null) {
        unique.remove(graph.id());
        ambiguous.add(graph.id());
      }
    }
  }

  public Path root() {
    return root;
  }

  public List<Source> sources() {
    return files;
  }

  public int directoryCount() {
    return directories;
  }

  public List<StageGraph> records() {
    return all;
  }

  public java.util.Collection<StageGraph> activeStages() {
    return unique.values();
  }

  public StageReferences references() {
    return references;
  }

  public Set<String> ambiguousIds() {
    return ambiguous;
  }

  public StageGraph stage(String id) {
    if (id == null || id.isBlank()) {
      return null;
    }
    if (ambiguous.contains(id)) {
      throw new IllegalArgumentException("Ambiguous stage ID: " + id);
    }
    return unique.get(id);
  }

  public StageGraph.Sector sector(String stage, String sector) {
    StageGraph graph = stage(stage);
    return graph == null ? null : graph.sectors().get(sector);
  }

  public StageGraph.Trigger trigger(String stage, String sector, int group, int info) {
    var definition = sector(stage, sector);
    return definition == null ? null : definition.trigger(group, info);
  }
}
