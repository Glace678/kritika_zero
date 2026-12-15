// 【模块职责】提供本机控制服务及关闭管理。
// 【上游入口与下游输出】启动流程注册控制服务，serve 分派本机请求，close 回收资源。
// 【线程模型与不变量】控制服务与游戏事件循环分开；同步关闭不得留下监听资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】改生命周期后仅回归合法本机请求和正常退出。
package org.jfzr;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.SecureRandom;
import java.util.HexFormat;

/** Loopback-only, per-run authenticated status and graceful shutdown endpoint. */
final class LocalControl implements AutoCloseable {
  private final ServerSocket server;
  private final Path state;
  private final java.nio.channels.FileChannel ownership;
  private final String token;
  private final Runnable stop;
  private volatile boolean closed;

  LocalControl(String filename, Runnable stop) throws IOException {
    this.stop = stop;
    byte[] random = new byte[32];
    new SecureRandom().nextBytes(random);
    token = HexFormat.of().formatHex(random);
    state = Path.of(filename).toAbsolutePath();
    Files.createDirectories(state.getParent());
    ownership =
        java.nio.channels.FileChannel.open(
            state.resolveSibling(state.getFileName() + ".lock"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE);
    ServerSocket opened = null;
    try {
      try {
        if (ownership.tryLock() == null) {
          throw new IOException("Another local server owns the control file");
        }

      } catch (java.nio.channels.OverlappingFileLockException busy) {
        throw new IOException("Another local server owns the control file", busy);
      }
      opened = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
      server = opened;
      Path temporary = Files.createTempFile(state.getParent(), ".control-", ".tmp");
      try {
        String json =
            "{\"pid\":"
                + ProcessHandle.current().pid()
                + ",\"port\":"
                + server.getLocalPort()
                + ",\"token\":\""
                + token
                + "\"}";
        Files.writeString(temporary, json, StandardCharsets.UTF_8);
        Files.move(temporary, state, StandardCopyOption.REPLACE_EXISTING);
      } finally {
        Files.deleteIfExists(temporary);
      }
    } catch (IOException | RuntimeException ex) {
      if (opened != null) {
        opened.close();
      }

      ownership.close();
      throw ex;
    }
    Thread thread = new Thread(this::serve, "local-control");
    thread.setDaemon(true);
    thread.start();
  }

  private void serve() {
    while (!closed) {
      try (Socket socket = server.accept()) {
        socket.setSoTimeout(2000);
        ByteArrayOutputStream request = new ByteArrayOutputStream();
        for (int i = 0; i < 256; i++) {
          int b = socket.getInputStream().read();
          if (b < 0 || b == '\n') {
            break;
          }

          request.write(b);
        }
        String command = request.toString(StandardCharsets.US_ASCII).trim();
        boolean shutdown = command.equals("STOP " + token);
        boolean valid = shutdown || command.equals("PING " + token);
        socket
            .getOutputStream()
            .write(
                (valid ? "OK " + ProcessHandle.current().pid() + "\n" : "DENIED\n")
                    .getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
        if (shutdown) {
          stop.run();
          return;
        }
      } catch (IOException ignored) {
        if (closed) {
          return;
        }
      }
    }
  }

  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }

    closed = true;
    try {
      server.close();
    } catch (IOException ignored) {
    }
    try {
      if (Files.exists(state) && Files.readString(state).contains(token)) {
        Files.delete(state);
      }

    } catch (IOException ignored) {
    } finally {
      try {
        ownership.close();
      } catch (IOException ignored) {
      }
    }
  }
}
