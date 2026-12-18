// 【模块职责】还原地面领域的目标过滤、进入/离开时的四组增删规则；只解配置，不颁发增益。
// 【上游入口与下游输出】FloorCatalog 对本地静态原表逐行读取，生成可用另一门语言复算的摘要。
// 【线程模型与不变量】不可变、按原顺序保留重复引用；五个未命名的尾槽保留位模式，不能解作时长或半径。
// 【安全修改指南（供人类与轻量 AI 阅读）】新的布局要单独举证；不能把相同名字或冷却时间当作领域实例。
package org.jfzr.combat;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

record NativeFloor(String id, List<Target> targets, String visual, Tail tail, int used) {
  record Grant(String id, int level) {}

  record Scope(String team, String kind, String status, String value, boolean check) {}

  record Target(Scope scope, List<Grant> addEnter, List<Grant> addExit,
      List<Grant> removeEnter, List<Grant> removeExit) {}

  record Tail(int first, int second, int third, int fourth, int fifth) {}

  static NativeFloor decode(ByteBuffer source, int key) {
    var in = new NativeEffectReader(source);
    String name = in.id(key);
    var targets = in.sequence(0, 32, () -> target(in));
    String visual = in.wide();
    var tail = new Tail(in.integer(), in.integer(), in.integer(), in.integer(), in.integer());
    return new NativeFloor(name, targets, visual, tail, in.finish());
  }

  private static Target target(NativeEffectReader in) {
    var scope = new Scope(in.wide(), in.wide(), in.wide(), in.wide(), in.flag());
    return new Target(scope, grants(in), grants(in), grants(in), grants(in));
  }

  private static List<Grant> grants(NativeEffectReader in) {
    return in.sequence(0, 128, () -> {
      String name = in.wide();
      NativeEffectReader.require(!name.isBlank());
      return new Grant(name, in.between(1, 65535));
    });
  }

  void write(DataOutputStream out) throws IOException {
    text(out, id);
    out.writeInt(targets.size());
    for (var target : targets) {
      var scope = target.scope();
      text(out, scope.team());
      text(out, scope.kind());
      text(out, scope.status());
      text(out, scope.value());
      out.writeBoolean(scope.check());
      writeGrants(out, target.addEnter());
      writeGrants(out, target.addExit());
      writeGrants(out, target.removeEnter());
      writeGrants(out, target.removeExit());
    }
    text(out, visual);
    out.writeInt(tail.first());
    out.writeInt(tail.second());
    out.writeInt(tail.third());
    out.writeInt(tail.fourth());
    out.writeInt(tail.fifth());
    out.writeInt(used);
  }

  private static void writeGrants(DataOutputStream out, List<Grant> grants) throws IOException {
    out.writeInt(grants.size());
    for (var grant : grants) {
      text(out, grant.id());
      out.writeInt(grant.level());
    }
  }

  private static void text(DataOutputStream out, String name) throws IOException {
    byte[] encoded = name.getBytes(StandardCharsets.UTF_8);
    out.writeInt(encoded.length);
    out.write(encoded);
  }
}
