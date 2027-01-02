// 【模块职责】分派前会话准备与显式诊断开关。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】诊断必须由原开关显式启用，不发布真实账户或原始载荷。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import org.jfzr.protocol.FcaaProbe;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import static org.jfzr.handler.GameHandler.log;

final class SessionPreparation {
  private static final Object UPLINK_DUMP_LOCK = new Object();

  static void prepareSession(GameHandler game, Session clientSession, Packet packet) {
    if (clientSession.isRevoked()) {
      return;
    }
    var gate = clientSession.gate();
    if (gate != null && (gate.expired() || gate.overflowed())) {
      return;
    }
    if (!clientSession.keepAliveStarted()) {
      clientSession.keepAliveStarted(true);
      game.ctx.startKeepAlive(clientSession);
    }

    if (GameHandler.FCAA_PROBE && packet.opcode() == 4985) {
      long currentTimeMillis = System.currentTimeMillis();
      if (currentTimeMillis - clientSession.diagnosticProbeMillis() >= GameHandler.FCAA_PROBE_INTERVAL_MS) {
        clientSession.diagnosticProbeMillis(currentTimeMillis);
        byte[] build = FcaaProbe.build();
        game.ctx.sendRaw(clientSession, build);
        log.info(
            "[Game] ★FCAA 探针已下发（{}）—— 请在 x64dbg 断点 008FF5AA/0043A9B7 观测",
            FcaaProbe.describe(build));
      }
    }

    dumpUplink(game, packet.opcode(), packet.body());
  }

  static void dumpUplink(GameHandler game, int dumpUnifiedOpcodeDispatcher, byte[] payload) {
    if (!Boolean.getBoolean("jfzr.diagnostics.frames")
        || org.jfzr.protocol.FramePrivacy.sensitive(dumpUnifiedOpcodeDispatcher)) {
      return;
    }

    try {
      byte[] safePayload = payload == null ? new byte[0] : payload;
      StringBuilder textBuilder = new StringBuilder(64 + safePayload.length * 2);
      textBuilder
          .append("{\"op\":\"0x")
          .append(Integer.toHexString(dumpUnifiedOpcodeDispatcher).toUpperCase())
          .append("\",\"len\":")
          .append(safePayload.length)
          .append(",\"hex\":\"");

      for (byte flag : safePayload) {
        textBuilder.append(String.format("%02x", flag & 255));
      }

      textBuilder.append("\"}\n");
      byte[] encoded = textBuilder.toString().getBytes(StandardCharsets.UTF_8);
      Path path = Paths.get("docs", "uplink_dump");
      Path currentPath = path.resolve("uplink.jsonl");
      synchronized (UPLINK_DUMP_LOCK) {
        Files.createDirectories(path);
        Files.write(
            currentPath,
            encoded,
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND);
      }
    } catch (java.io.IOException | RuntimeException failure) {
      log.warn("[Game] Failed to record local diagnostics: {}", failure.getClass().getSimpleName());
    }
  }
}
