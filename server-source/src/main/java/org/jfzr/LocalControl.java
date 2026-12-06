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
  private final String token;
  private final Runnable stop;
  private volatile boolean closed;

  LocalControl(String filename, Runnable stop) throws IOException {
    this.stop = stop;
    byte[] random = new byte[32];
    new SecureRandom().nextBytes(random);
    token = HexFormat.of().formatHex(random);
    state = Path.of(filename).toAbsolutePath();
    server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
    try {
      Files.createDirectories(state.getParent());
      Path temporary = state.resolveSibling(state.getFileName() + ".tmp");
      String json = "{\"pid\":" + ProcessHandle.current().pid() + ",\"port\":" + server.getLocalPort() + ",\"token\":\"" + token + "\"}";
      Files.writeString(temporary, json, StandardCharsets.UTF_8);
      Files.move(temporary, state, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      server.close();
      throw e;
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
          if (b < 0 || b == '\n') break;
          request.write(b);
        }
        String command = request.toString(StandardCharsets.US_ASCII).trim();
        boolean shutdown = command.equals("STOP " + token);
        boolean valid = shutdown || command.equals("PING " + token);
        socket.getOutputStream().write((valid ? "OK " + ProcessHandle.current().pid() + "\n" : "DENIED\n").getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
        if (shutdown) {
          stop.run();
          return;
        }
      } catch (IOException ignored) {
        if (closed) return;
      }
    }
  }

  @Override public void close() {
    closed = true;
    try { server.close(); } catch (IOException ignored) {}
    try {
      if (Files.exists(state) && Files.readString(state).contains(token)) Files.delete(state);
    } catch (IOException ignored) {}
  }
}
