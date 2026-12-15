/*
 * 【模块职责】逐条解开 StageList 原生门组、扇区、初始对象与增援组，保留每个子项和抽选池的顺序。
 * 【上游入口与下游输出】StageReferences 只读提供原始行；返回不可变身份、拓扑和明确的已解析区段边界。
 * 【线程模型与不变量】聚合前核实 SDBM 主键及数组上限；每条记录从头读取，不借 XML 猜测数量或定位下一扇区。
 * 【安全修改指南（供人类与轻量 AI 阅读）】固定区段仅适配已审版本；另版不应平移偏移，应核对独立原生回读器。
 */
package org.jfzr.world.stage;

import static org.jfzr.world.stage.StageListGraph.*;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jfzr.protocol.ItemHash;

final class StageListReader {
  private final StageListInput in;
  private final StageListSections sections;

  private StageListReader(byte[] data) {
    in = new StageListInput(data);
    sections = new StageListSections(in);
  }

  static StageReferences.Identity read(long expected, byte[] data) throws Exception {
    var parser = new StageListReader(data);
    String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    return parser.identity(expected, digest);
  }

  private StageReferences.Identity identity(long expected, String digest) {
    String type = in.key();
    String id = in.key();
    in.require(expected == ItemHash.of(id), "StageList hash mismatch");
    for (int i = 0; i < 4; i++) {
      in.string();
    }
    in.fixed(13 * Integer.BYTES);
    String start = in.key();
    in.string();
    in.numbers(3);
    var links = in.array(4096, this::link);
    var areas = new LinkedHashMap<String, Sector>();
    for (var sector : in.array(4096, this::sector)) {
      in.require(areas.putIfAbsent(sector.id(), sector) == null, "Duplicate native sector");
    }
    var graph = new StageListGraph(start, links, areas, in.offset(), in.remaining(), digest);
    return new StageReferences.Identity((int) expected, type, id, graph);
  }

  private StageGraph.Link link() {
    in.require(in.count(2) == 2, "Expected paired native gate");
    return new StageGraph.Link(List.of(endpoint(), endpoint()));
  }

  private StageGraph.Endpoint endpoint() {
    var endpoint = new StageGraph.Endpoint(in.key(), in.key(), in.key());
    in.fixed(2 * Integer.BYTES);
    return endpoint;
  }

  private Sector sector() {
    String id = in.key();
    in.string();
    in.string();
    in.integer();
    in.string();
    String path = in.key();
    String lower = path.toLowerCase(Locale.ROOT);
    in.require(lower.endsWith(".exportedmap") || lower.endsWith(".map"), "Invalid native map");
    sections.space();
    boolean boss = in.bool();
    in.fixed(6 * Integer.BYTES);
    var gates = gates();
    var starts = in.array(512, this::startGate);
    var initial = in.array(16384, this::actor);
    var props = sections.properties();
    var groups = in.array(1024, this::group);
    return new Sector(id, path, boss, gates, starts, initial, groups, sections.complete(props));
  }

  private Map<String, StageGraph.Gate> gates() {
    var values = new LinkedHashMap<String, StageGraph.Gate>();
    for (var gate : in.array(1024, this::gate)) {
      in.require(values.putIfAbsent(gate.id(), gate) == null, "Duplicate native gate");
    }
    return values;
  }

  private StageGraph.Gate gate() {
    var value = new StageGraph.Gate(in.key(), point(), vector(), null);
    in.numbers(2);
    in.string();
    in.string();
    sections.polygon();
    in.string();
    return value;
  }

  private String startGate() {
    String id = in.key();
    in.numbers(7);
    in.string();
    sections.polygon();
    in.string();
    in.string();
    in.each(1024, () -> {
      in.key();
      in.string();
      in.integer();
    });
    return id;
  }

  private StageGraph.Point point() {
    return new StageGraph.Point(in.number(), in.number());
  }

  private StageGraph.Vector vector() {
    return new StageGraph.Vector(in.number(), in.number(), in.number());
  }

  private Actor actor() {
    var position = point();
    var direction = vector();
    var result = new Actor(in.key(), in.string(), in.string(), in.key(), position, direction);
    in.zero(Integer.BYTES);
    return result;
  }

  private Group group() {
    var group = new Group(in.bool(), in.array(1024, this::info));
    in.require(!group.entries().isEmpty(), "Empty native wave group");
    return group;
  }

  private Info info() {
    return new Info(in.integer(), in.number(), in.number(), in.string(), in.bool(), in.integer(),
        in.number(), in.string(), in.integer(), in.array(1024, in::key), in.key(), in.bool(),
        in.string(), in.string(), in.array(1024, this::pool), in.string(), in.bool());
  }

  private Pool pool() {
    return new Pool(in.number(), in.array(16384, this::actor));
  }
}
