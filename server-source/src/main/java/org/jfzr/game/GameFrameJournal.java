// 【模块职责】管理可选游戏事件记录及有序关闭。
// 【上游入口与下游输出】GameContext 创建和关闭记录器；工作线程消费已提交的记录。
// 【线程模型与不变量】单个记录器拥有自己的写入生命周期，不占用玩家状态锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】验证启用、禁用与停机清空三种路径。
// Optional owned frame journal and orderly writer shutdown.
package org.jfzr.game;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class GameFrameJournal {
  private static final Logger log = LoggerFactory.getLogger(GameContext.class);
  private BufferedWriter frameLog;
  private final Object lock = new Object();
  private boolean closed;
  private boolean writeUnavailable;

  void close() {
    synchronized (lock) {
      closed = true;
      closeWriter();
    }
  }

  private void closeWriter() {
    if (frameLog == null) {
      return;
    }
    try {
      frameLog.close();
    } catch (IOException failure) {
      log.warn("Frame log close failed", failure);
    } finally {
      frameLog = null;
    }
  }

  void appendFrameHex(Session clientSession, int inputOpcode, byte[] frameBytes) {
    if (!Boolean.getBoolean("jfzr.diagnostics.frames")
        || org.jfzr.protocol.FramePrivacy.sensitive(inputOpcode)) {
      return;
    }

    if (!Boolean.getBoolean("jfzr.trace.frames")) {
      return;
    }

    synchronized (lock) {
      if (closed || writeUnavailable) {
        return;
      }
      try {
        if (frameLog == null) {
          Files.createDirectories(Path.of("logs"));
          frameLog = Files.newBufferedWriter(Path.of("logs/frames_sent.hex"), StandardCharsets.UTF_8,
              StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        frameLog.write("op=0x" + Integer.toHexString(inputOpcode).toUpperCase()
            + " bodyLen=" + frameBytes.length + " body_hex=" + HexFormat.of().formatHex(frameBytes));
        frameLog.write('\n');
        frameLog.flush();
      } catch (IOException | SecurityException failure) {
        writeUnavailable = true;
        closeWriter();
        log.warn("Frame journal unavailable; recording paused for this context", failure);
      }
    }
  }
}
