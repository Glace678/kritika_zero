/* 【模块职责】验证 ExplorationEffectCatalogService 缺失特效降级表的大小写、斜杠与空白归一化及原始拼写保留契约。
 * 【上游入口与下游输出】独立 main() 回归测试，仅读写临时隔离目录并直接调用 ExplorationEffectCatalogService.scan 与 resolveEffectOrFallback。
 * 【线程模型与不变量】单线程隔离执行，测试结束回收临时目录并恢复默认 Locale，绝不触碰原版资源目录。
 * 【验证入口】编译后运行 org.jfzr.feature.zenith.ExplorationEffectFallbackCaseRegression。
 */

package org.jfzr.feature.zenith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class ExplorationEffectFallbackCaseRegression {
  private static final String FALLBACK_EFFECT =
      "Effect/Common/Zenith_SafeFallback_Aura.effectInfo";

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("exploration_effect_fallback_case_reg_");
    try {
      verifySameFileFirstSpellingAndDedup(tempDir);
      verifyCrossFileDedupAndLookupNormalization(tempDir);
      verifyExistingAndUnregisteredPreserved(tempDir);
      verifyNullAndBlankInputs(tempDir);
      verifyTurkishLocaleRootStability(tempDir);
      System.out.println("EXPLORATION_EFFECT_FALLBACK_CASE_REGRESSION_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifySameFileFirstSpellingAndDedup(Path root) throws Exception {
    Path fixture = Files.createDirectories(root.resolve("same_file"));
    Path stages = Files.createDirectories(fixture.resolve("Common/Database/Stage"));
    Files.createDirectories(fixture.resolve("AppleMain/Effect"));
    Files.writeString(stages.resolve("stage_same.xml"), """
        <stage a="Effect/Common/Missing_Aura.effectInfo"
            b="effect/common/missing_aura.effectinfo"
            c="EFFECT\\COMMON\\MISSING_AURA.EFFECTINFO"/>
        """);

    var catalog = ExplorationEffectCatalogService.scan(fixture);
    var summary = catalog.summary();
    check(summary.missingRefs() == 1,
        "Same-file mixed-case missing refs must deduplicate to 1, got " + summary.missingRefs());
    check(summary.bindings().size() == 1,
        "Expected 1 binding for same-file mixed-case refs, got " + summary.bindings().size());
    var binding = summary.bindings().get(0);
    check("Effect/Common/Missing_Aura.effectInfo".equals(binding.missingRef()),
        "First-seen original spelling must be preserved, got " + binding.missingRef());
    check("stage_same.xml".equals(binding.stageFile()),
        "Unexpected stageFile: " + binding.stageFile());
    check(FALLBACK_EFFECT.equals(binding.fallbackEffect()),
        "Unexpected fallbackEffect: " + binding.fallbackEffect());
  }

  private static void verifyCrossFileDedupAndLookupNormalization(Path root) throws Exception {
    Path fixture = Files.createDirectories(root.resolve("cross_file"));
    Path stages = Files.createDirectories(fixture.resolve("Common/Database/Stage"));
    Files.createDirectories(fixture.resolve("AppleMain/Effect"));
    String spellingA = "Effect/Common/Missing_Aura.effectInfo";
    String spellingB = "effect/common/missing_aura.effectinfo";
    Files.writeString(stages.resolve("stage_a.xml"), "<stage ref=\"" + spellingA + "\"/>");
    Files.writeString(stages.resolve("stage_b.xml"), "<stage ref=\"" + spellingB + "\"/>");

    var catalog = ExplorationEffectCatalogService.scan(fixture);
    var summary = catalog.summary();
    check(summary.scannedStages() == 2,
        "Expected 2 scanned stages, got " + summary.scannedStages());
    check(summary.missingRefs() == 1,
        "Cross-file mixed-case missing refs must deduplicate to 1, got " + summary.missingRefs());
    check(summary.bindings().size() == 1,
        "Expected 1 binding across stage_a/stage_b, got " + summary.bindings().size());
    String recorded = summary.bindings().get(0).missingRef();
    check(Set.of(spellingA, spellingB).contains(recorded),
        "Recorded missingRef must match one of the original spellings, got " + recorded);

    List<String> variants = List.of(
        "Effect/Common/Missing_Aura.effectInfo",
        "effect/common/missing_aura.effectinfo",
        "Effect/Common/MISSING_AURA.EFFECTINFO",
        "EFFECT/COMMON/MISSING_AURA.EFFECTINFO",
        "Effect\\Common\\MiSsInG_AuRa.EfFeCtInFo",
        "  Effect/Common/Missing_Aura.effectInfo  ",
        "\tEffect\\Common\\MISSING_AURA.EFFECTINFO \t\n");
    for (String variant : variants) {
      String resolved = catalog.resolveEffectOrFallback(variant);
      check(FALLBACK_EFFECT.equals(resolved),
          "Expected fallback for missing ref variant [" + variant + "], got [" + resolved + "]");
    }
  }

  private static void verifyExistingAndUnregisteredPreserved(Path root) throws Exception {
    Path fixture = Files.createDirectories(root.resolve("existing_and_unregistered"));
    Path effects = Files.createDirectories(fixture.resolve("AppleMain/Effect"));
    Path stages = Files.createDirectories(fixture.resolve("Common/Database/Stage"));
    Files.writeString(effects.resolve("Present_Aura.effectInfo"), "present");
    Files.writeString(stages.resolve("stage_present.xml"), """
        <stage a="Effect/Common/Present_Aura.effectInfo"
            b="EFFECT\\COMMON\\PRESENT_AURA.EFFECTINFO"
            c="Effect/Common/Missing_One.effectInfo"/>
        """);

    var catalog = ExplorationEffectCatalogService.scan(fixture);
    check(catalog.summary().missingRefs() == 1,
        "Only Missing_One should be recorded as missing, got " + catalog.summary().missingRefs());

    List<String> preservedRefs = List.of(
        "Effect/Common/Present_Aura.effectInfo",
        "EFFECT/COMMON/PRESENT_AURA.EFFECTINFO",
        "Effect\\Common\\Present_Aura.effectInfo",
        "  Effect/Common/Present_Aura.effectInfo  ",
        "Effect/Valid/Unregistered_Slash.effectInfo",
        "Effect\\Valid\\Unregistered_Slash.effectInfo",
        "  Effect/Valid/Unregistered_Slash.effectInfo\t");
    for (String ref : preservedRefs) {
      String resolved = catalog.resolveEffectOrFallback(ref);
      check(ref.equals(resolved),
          "Existing/unregistered ref must be returned unchanged: expected [" + ref
              + "], got [" + resolved + "]");
    }
  }

  private static void verifyNullAndBlankInputs(Path root) throws Exception {
    Path fixture = Files.createDirectories(root.resolve("null_blank"));
    var catalog = ExplorationEffectCatalogService.scan(fixture);
    check(FALLBACK_EFFECT.equals(catalog.resolveEffectOrFallback(null)),
        "null ref must return fallback");
    check(FALLBACK_EFFECT.equals(catalog.resolveEffectOrFallback("")),
        "empty ref must return fallback");
    check(FALLBACK_EFFECT.equals(catalog.resolveEffectOrFallback("   ")),
        "spaces-only ref must return fallback");
    check(FALLBACK_EFFECT.equals(catalog.resolveEffectOrFallback("\t \n\r ")),
        "whitespace-only ref must return fallback");
  }

  private static void verifyTurkishLocaleRootStability(Path root) throws Exception {
    Locale previous = Locale.getDefault();
    try {
      Locale.setDefault(Locale.forLanguageTag("tr-TR"));
      Path fixture = Files.createDirectories(root.resolve("turkish_locale"));
      Path stages = Files.createDirectories(fixture.resolve("Common/Database/Stage"));
      Files.createDirectories(fixture.resolve("AppleMain/Effect"));
      Files.writeString(stages.resolve("stage_i.xml"), """
          <stage a="Effect/Common/Missing_Icon.effectInfo"
              b="EFFECT/COMMON/MISSING_ICON.EFFECTINFO"/>
          """);

      var catalog = ExplorationEffectCatalogService.scan(fixture);
      check(catalog.summary().missingRefs() == 1,
          "Turkish locale must not split I/i missing refs, got " + catalog.summary().missingRefs());
      check(FALLBACK_EFFECT.equals(
          catalog.resolveEffectOrFallback("  EFFECT\\COMMON\\MISSING_ICON.EFFECTINFO  ")),
          "Turkish locale lookup must still hit fallback");
    } finally {
      Locale.setDefault(previous);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      var paths = stream.sorted(Comparator.reverseOrder()).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
