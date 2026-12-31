// 【模块职责】汇总并执行角色创建/删除红队模糊测试套件（当前接入 L055 公会会长删角守卫与软删自愈用例）。
// 【上游入口与下游输出】作为统一 CLI 入口创建隔离临时目录并调度各子套件，输出汇总验收结果。
// 【线程模型与不变量】单线程顺序执行，确保各子套件使用独立临时 SQLite 库并在结束时清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增角色生命周期红队子套件时直接在本入口追加调用并验证退出码为 0。
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;

public final class CharacterCreateDeleteFuzzTest_PR1201 {
  private CharacterCreateDeleteFuzzTest_PR1201() {}

  public static void main(String[] args) throws Exception {
    Path workDir =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath()
            : Files.createTempDirectory("character-create-delete-fuzz-");
    boolean ownDir = args.length == 0;
    try {
      L055_GuildMasterDeleteFuzzTest.runSuite(workDir.resolve("l055-guild-master"));
      System.out.println("CHARACTER_CREATE_DELETE_FUZZ_OK: L055_GuildMasterDeleteFuzzTest");
    } finally {
      if (ownDir && Files.exists(workDir)) {
        try (var stream = Files.walk(workDir)) {
          for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
            Files.deleteIfExists(path);
          }
        }
      }
    }
  }
}
