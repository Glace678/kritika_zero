// 【模块职责】仅将一个有界自有回放块交给机主指定的标准 Zstd 可执行文件。
// 【上下游】录制器提供整数数据，不接受归档中的命令、文件名、外部地址。
// 【不变量】串行单线程压缩，输入输出限于本次新临时目录；失败不发布录像。
// 【修改指南】指向可信已安装 zstd，压缩等级改变不应影响读回的帧。
package org.jfzr.feature.replay;

import java.io.IOException;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;

final class ReplayCompression {
  private final Path program, input, output;

  ReplayCompression(Path executable, Path scratch) throws IOException {
    program = executable.toRealPath();
    if (!Files.isRegularFile(program) || !Files.isExecutable(program)) {
      throw new IOException("standard zstd required");
    }
    input = scratch.resolve("block.raw");
    output = scratch.resolve("block.zst");
  }

  byte[] compress(byte[] data) throws IOException {
    if (data.length < 1 || data.length > 1048576) {
      throw new IOException("oversized replay block");
    }
    Files.write(input, data);
    var process =
        new ProcessBuilder(
                program.toString(), "-q", "-3", "--single-thread", "-c", "--", input.toString())
            .redirectOutput(output.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    try {
      if (!process.waitFor(6, TimeUnit.SECONDS) || process.exitValue() != 0) {
        throw new IOException("Zstd did not finish");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Zstd interrupted", e);
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly();
      }
    }
    long size = Files.size(output);
    if (size <= 0 || size > 1100000) {
      throw new IOException("invalid compressed replay block");
    }
    return Files.readAllBytes(output);
  }
}
