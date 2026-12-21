// 【职责】机主本机 /save 操作台。复用唯一 Python 事务实现，不再复制一套玩家存档格式。
// 【上下游】启动时指定可信 Python、配对仓运维入口、游戏 SQLite 与独立私库；之后只收固定词法。
// 【不变量】命令不经过 shell，不接受聊天侧身份或路径，默认还原只预览；写入须提供独立当前 SHA。
// 【修改指南】不绑定远程管理端口，不在游戏聊天公开存档或余额，更不能把房码当管理权限。
package org.jfzr.feature.room;

import java.io.*;
import java.nio.file.*;
import java.util.*;

public final class IncrementalSaveVaultService {
  private final List<String> prefix;
  private final String source;

  public IncrementalSaveVaultService(Path python, Path ctl, Path game, Path vault, int character)
      throws IOException {
    Path exe = python.toRealPath(),
        script = ctl.toRealPath(),
        db = game.toRealPath(),
        destination = vault.toAbsolutePath().normalize();
    if (character <= 0
        || !Files.isRegularFile(script)
        || !script.getFileName().toString().equals("kritika_ctl.py")
        || !Files.isExecutable(exe)
        || !Files.isRegularFile(db)
        || db.equals(destination)) {
      throw new IllegalArgumentException("explicit local owner paths required");
    }
    source = db.toString();
    prefix =
        List.of(
            exe.toString(),
            script.toString(),
            "save-vault",
            "--vault",
            destination.toString(),
            "--character",
            Integer.toString(character));
  }

  public List<String> command(String line) {
    if (line == null || line.length() > 110) {
      throw new IllegalArgumentException("invalid /save");
    }
    String[] parts = line.strip().split("\\s+");
    if (parts.length < 2 || !parts[0].equals("/save")) {
      throw new IllegalArgumentException("expected /save");
    }
    List<String> out = new ArrayList<>(prefix);
    switch (parts[1]) {
      case "snapshot" -> {
        exact(parts, 2);
        out.addAll(List.of("snapshot", "--game-db", source));
      }
      case "list" -> {
        exact(parts, 2);
        out.add("list");
      }
      case "verify" -> {
        exact(parts, 3);
        out.addAll(List.of("verify", "--snapshot", number(parts[2])));
      }
      case "preview" -> {
        exact(parts, 3);
        out.addAll(List.of("restore", "--snapshot", number(parts[2]), "--game-db", source));
      }
      case "restore" -> {
        exact(parts, 4);
        if (!parts[3].matches("[a-f0-9]{64}")) {
          throw new IllegalArgumentException("current SHA-256 is required");
        }
        out.addAll(
            List.of(
                "restore",
                "--snapshot",
                number(parts[2]),
                "--game-db",
                source,
                "--expected-current-sha256",
                parts[3],
                "--apply"));
      }
      default -> throw new IllegalArgumentException("unknown /save operation");
    }
    return List.copyOf(out);
  }

  private static void exact(String[] p, int n) {
    if (p.length != n) {
      throw new IllegalArgumentException("unexpected number of arguments");
    }
  }

  private static String number(String s) {
    if (!s.matches("[1-9][0-9]{0,17}")) {
      throw new IllegalArgumentException("positive snapshot number required");
    }
    return s;
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 5) {
      throw new IllegalArgumentException("PYTHON CTL GAME_DB PRIVATE_VAULT CHARACTER");
    }
    var service =
        new IncrementalSaveVaultService(
            Path.of(args[0]),
            Path.of(args[1]),
            Path.of(args[2]),
            Path.of(args[3]),
            Integer.parseInt(args[4]));
    try (var in =
        new BufferedReader(
            new InputStreamReader(System.in, java.nio.charset.StandardCharsets.UTF_8))) {
      for (String s; (s = in.readLine()) != null; ) {
        var cmd = service.command(s);
        var p =
            new ProcessBuilder(cmd)
                .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        if (p.waitFor() != 0) {
          throw new IOException("private save operator action was not completed");
        }
      }
    }
  }
}
