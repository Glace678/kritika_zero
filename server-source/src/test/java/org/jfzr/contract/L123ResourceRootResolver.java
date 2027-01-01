// 【模块职责】按固定优先级解析 L123 契约测试所需的 resource-minimal 资源根目录，消除工作目录硬编码。
// 【上游入口与下游输出】供 L123R4RaidWireContractTest 等测试调用 resolve()，返回存在的规范化 Path 或抛明确诊断异常。
// 【线程模型与不变量】纯静态无状态工具类，只读探测环境变量、系统属性与当前/上级目录，不修改文件系统或全局状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整优先级或候选路径后，使用仓库根目录与 server-source 两个 cwd 运行 L123R4AlignedContractSuite 验证。
package org.jfzr.contract;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class L123ResourceRootResolver {
  public static final String ENV_RESOURCE_ROOT = "JFZR_RESOURCE_ROOT";
  public static final String PROP_RESOURCE_ROOT = "jfzr.resource.root";
  private static final String DEFAULT_DIR_NAME = "resource-minimal";

  private record Candidate(String source, Path path) {}

  private L123ResourceRootResolver() {}

  public static Path resolve() {
    return resolve(
        System.getenv(ENV_RESOURCE_ROOT),
        System.getProperty(PROP_RESOURCE_ROOT),
        Path.of("").toAbsolutePath().normalize());
  }

  static Path resolve(String envValue, String propValue, Path cwd) {
    Objects.requireNonNull(cwd, "cwd");
    Path baseDir = cwd.toAbsolutePath().normalize();
    List<Candidate> candidates = buildCandidates(envValue, propValue, baseDir);
    List<String> probed = new ArrayList<>(candidates.size());

    for (Candidate candidate : candidates) {
      Path normalized = candidate.path().toAbsolutePath().normalize();
      if (Files.isDirectory(normalized)) {
        return normalized;
      }
      probed.add(candidate.source() + "=" + normalized);
    }
    throw new IllegalStateException(
        "Failed to resolve resource-minimal directory (cwd="
            + baseDir
            + "). Probed paths in priority order: "
            + String.join(", ", probed));
  }

  private static List<Candidate> buildCandidates(String envValue, String propValue, Path baseDir) {
    List<Candidate> candidates = new ArrayList<>(4);
    if (envValue != null && !envValue.isBlank()) {
      candidates.add(new Candidate("env:" + ENV_RESOURCE_ROOT, resolveAgainst(baseDir, envValue)));
    }
    if (propValue != null && !propValue.isBlank()) {
      candidates.add(new Candidate("prop:" + PROP_RESOURCE_ROOT, resolveAgainst(baseDir, propValue)));
    }
    candidates.add(new Candidate("cwd:" + DEFAULT_DIR_NAME, baseDir.resolve(DEFAULT_DIR_NAME)));
    Path parent = baseDir.getParent();
    if (parent != null) {
      candidates.add(new Candidate("parent:../" + DEFAULT_DIR_NAME, parent.resolve(DEFAULT_DIR_NAME)));
    }
    return candidates;
  }

  private static Path resolveAgainst(Path baseDir, String rawPath) {
    Path parsed = Path.of(rawPath.trim());
    return parsed.isAbsolute() ? parsed : baseDir.resolve(parsed);
  }
}
