/* 【模块职责】按原始 VerifyHit 高度与保护片段穷举合成条件；对照无高度信息时的投影差异。
 * 【上游入口与下游输出】只读已授权公式目录；测试使用独立 JAR 现有 DamageFormulaEngine。
 * 【线程模型与不变量】单线程、纯输入，无目标、账号、网络或角色写入；逐项记录而非抽样。
 * 【安全修改指南（供人类与轻量 AI 阅读）】限定受核脚本段，不能视作碰撞成功率或实战命中。
 */

package org.jfzr.practice.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;

public final class PracticeContactGateRegression {
  private static final String SOURCE =
      "61cbd618d06db33fe2d6366814e75bdd7ef55dc8ec41186d443fd568af200a7c";
  private static final List<String> STANCES = List.of("STAND", "AIR", "DOWN");
  private static final List<String> HEIGHTS =
      List.of("ALL", "HIGH", "MIDDLE", "MIDDLEONLY", "HIGHONLY", "LOWONLY", "CATCHONLY", "NONE");
  private static final Map<String, Set<String>> ACCEPTED =
      Map.of(
          "ALL", Set.copyOf(STANCES),
          "HIGH", Set.of("STAND", "AIR"),
          "MIDDLE", Set.of("STAND", "DOWN"),
          "MIDDLEONLY", Set.of("STAND"),
          "HIGHONLY", Set.of("AIR"),
          "LOWONLY", Set.of("DOWN"),
          "CATCHONLY", Set.copyOf(STANCES),
          "NONE", Set.of());

  private record Input(String shield, String stance, String defence, String effect) {
    // Positive table for VerifyHit.lua 136-158, not a script interpreter or a GuardProcess test.
    boolean expected(String height) {
      boolean caught = "CATCHED".equals(defence);
      return shield.isEmpty()
          && (!caught || effect.isEmpty())
          && (!"CATCHONLY".equals(height) || caught)
          && ACCEPTED.get(height).contains(stance);
    }

    boolean projected(DamageFormulaEngine engine) {
      // Mirrors the information available at this call site, not the full game decision.
      return engine.canContact(shield, "AIR".equals(stance) ? "AIR" : "STAND", "", "ALL", "");
    }
  }

  private static String sha(Path path) throws Exception {
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path));
    return HexFormat.of().formatHex(digest);
  }

  private static void review(DamageFormulaEngine engine, String height, String stance) {
    for (String shield : List.of("", "UNHITABLE")) {
      for (String defence : List.of("", "CATCHED")) {
        for (String effect : List.of("", "CATCH")) {
          Input row = new Input(shield, stance, defence, effect);
          boolean actual = engine.canContact(shield, stance, defence, height, effect);
          if (actual != row.expected(height)) {
            throw new AssertionError(height + " " + row);
          }
          System.out.println(
              String.join("\t", "gate", height, stance, shield, defence, effect,
                  Boolean.toString(actual), Boolean.toString(row.projected(engine))));
        }
      }
    }
  }

  private static Path resolveResourceRoot(String p14Root) throws Exception {
    if (p14Root != null && !p14Root.isBlank()) {
      return Path.of(p14Root).toRealPath().resolve("runtime/Resource");
    }
    String explicit = System.getProperty("jfzr.resourceRoot");
    List<Path> candidates = new java.util.ArrayList<>();
    if (explicit != null && !explicit.isBlank()) {
      candidates.add(Path.of(explicit));
    }
    candidates.add(Path.of("resource-minimal"));
    candidates.add(Path.of("../resource-minimal"));
    candidates.add(Path.of("../../Resource"));
    for (Path candidate : candidates) {
      Path script = candidate.resolve("Common/Script/Formula/VerifyHit.lua");
      Path difficulty = candidate.resolve("Common/Database/Stage/StageDifficultySettings.xml");
      if (Files.isRegularFile(script) && Files.isRegularFile(difficulty)) {
        return candidate.toRealPath();
      }
    }
    throw new IllegalStateException("cannot locate Common/Script/Formula/VerifyHit.lua");
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 0) {
      throw new IllegalArgumentException("uses local test classpath and P14_ROOT");
    }
    String p14Root = System.getenv("P14_ROOT");
    Path root = resolveResourceRoot(p14Root);
    Path script = root.resolve("Common/Script/Formula/VerifyHit.lua");
    Path codeSource = Path.of(DamageFormulaEngine.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    if (!script.toRealPath().equals(script) || !SOURCE.equals(sha(script))) {
      throw new IllegalStateException("review the reference formula before changing the test");
    }
    String codeId;
    if (Files.isRegularFile(codeSource)) {
      if (!codeSource.toRealPath().equals(codeSource)) {
        throw new IllegalStateException("an isolated compiled JAR is required");
      }
      codeId = sha(codeSource);
    } else if ((p14Root == null || p14Root.isBlank()) && Files.isDirectory(codeSource)) {
      Path classFile = codeSource.resolve("org/jfzr/combat/DamageFormulaEngine.class");
      codeId = Files.isRegularFile(classFile) ? sha(classFile) : codeSource.toRealPath().toString();
    } else {
      throw new IllegalStateException("an isolated compiled JAR is required");
    }
    System.out.println("sources\t" + SOURCE + "\t" + codeId);
    DamageFormulaEngine engine = new DamageFormulaEngine(FormulaTables.load(root));
    for (String height : HEIGHTS) {
      for (String stance : STANCES) {
        review(engine, height, stance);
      }
    }
    System.out.println("complete\t" + HEIGHTS.size() * STANCES.size() * 8);
  }
}
