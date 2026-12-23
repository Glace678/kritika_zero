// 【模块职责】从已登记的原始 NPC 动作 XML 取得单次发射与动作结束时刻，不猜测命中或伤害。
// 【上游入口与下游输出】道场传入已核实注册项与动作组，返回只读时标；动画文件名不是证据。
// 【线程模型与不变量】每个显式资源目录独立缓存；重复组或动作、无投射和多投射不产生时标。
// 【安全修改指南（供人类与轻量 AI 阅读）】时标仅限单位播放速率，发射不等于碰撞；保留原动作概率和伤害路径。
package org.jfzr.combat;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.w3c.dom.Element;

public final class NativeNpcActionClock {
  public record Cue(String projectile, long launchNanos, long endNanos) {
    public long launchTicks(long step) { return Math.ceilDiv(launchNanos, step); }
    public long endTicks(long step) { return Math.ceilDiv(endNanos, step); }
  }

  private final Path database;
  private record RegisteredGroup(List<String> sources, Map<String, Cue> cues) {}

  private final Map<String, RegisteredGroup> cache = new HashMap<>();

  public NativeNpcActionClock(Path database) throws java.io.IOException {
    this.database = database.toRealPath();
  }

  public synchronized Map<String, Cue> actions(String group, List<String> registered) {
    List<String> sources = registered.stream()
        .filter(path -> path.startsWith("/Database/Action/")).toList();
    if (sources.isEmpty()) {
      return Map.of();
    }
    RegisteredGroup cached = cache.get(group);
    if (cached != null && cached.sources().equals(sources)) {
      return cached.cues();
    }
    Map<String, Cue> answer = loadGroup(group, sources);
    cache.put(group, new RegisteredGroup(sources, answer));
    return answer;
  }

  private Map<String, Cue> loadGroup(String group, List<String> sources) {
    Map<String, Cue> found = null;
    try {
      for (String resource : sources) {
        Path path = database.resolve(resource.substring("/Database/".length())).toRealPath();
        if (!path.startsWith(database.resolve("Action"))) {
          throw new IllegalArgumentException("NPC action outside registered directory");
        }
        var root = CombatXml.load(path);
        if (!group.equals(CombatXml.val(root, "Id"))) {
          continue;
        }
        if (found != null) {
          found = Map.of();
          break;
        }
        found = readGroup(root);
      }
    } catch (Exception unreadable) {
      throw new IllegalStateException("Unable to read registered NPC action group " + group, unreadable);
    }
    return found == null ? Map.of() : found;
  }

  private static Map<String, Cue> readGroup(Element root) {
    var result = new HashMap<String, Cue>();
    var seen = new HashSet<String>();
    for (var action : CombatXml.children(CombatXml.child(root, "Actions"), "item")) {
      String id = CombatXml.val(action, "Id");
      if (!"Apple::Sdb::ActionInfo".equals(action.getAttribute("type")) || id.isBlank()) {
        continue;
      }
      if (!seen.add(id)) {
        result.remove(id);
        continue;
      }
      var clock = singleLaunch(action);
      if (clock != null) {
        result.put(id, clock);
      }
    }
    return Map.copyOf(result);
  }

  private static Cue singleLaunch(Element action) {
    var launches = CombatXml.children(CombatXml.child(action, "States"), "item").stream()
        .filter(state -> "Apple::Sdb::ActionInfo::State".equals(state.getAttribute("type")))
        .filter(state -> "CreateProjectile".equals(CombatXml.val(state, "Id"))).toList();
    if (launches.size() != 1) {
      return null;
    }
    Element state = launches.getFirst();
    var projectiles = CombatXml.children(CombatXml.child(state, "Params"), "item").stream()
        .filter(pair -> "pair".equals(pair.getAttribute("type")))
        .filter(pair -> "ProjectileId".equals(CombatXml.val(pair, "key")))
        .map(pair -> CombatXml.val(pair, "value")).toList();
    if (projectiles.size() != 1 || projectiles.getFirst().isBlank()) {
      return null;
    }
    long launch = nanos(CombatXml.val(state, "StartTime"));
    long end = nanos(CombatXml.val(action, "PlayTime"));
    if (launch < 0 || launch >= end) {
      return null;
    }
    return new Cue(projectiles.getFirst(), launch, end);
  }

  private static long nanos(String text) {
    try {
      return new BigDecimal(text).movePointRight(9).longValueExact();
    } catch (NumberFormatException | ArithmeticException notExact) {
      return -1;
    }
  }
}
