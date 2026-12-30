// 【模块职责】验证离线备份清单的检查与恢复识别同一标准分块。
// 【上下游】用公开的 SaveGuardianService 备份/检查/恢复，独立新合成 SQLite 文件。
// 【不变量】原始坏库隔离留存，不以损坏/残缺的历史备份替代最近一个标准可恢复快照。
// 【复核】原正常双快照顺序与三种非规范写盘历史；绝不接触实际玩家存档。
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.data.SaveGuardianService;

public final class SaveGuardianCanonicalChunksRegression {
  private static final int CHUNK = 262144;
  private static final byte[] DAMAGED = {1, 2, 3};
  private SaveGuardianCanonicalChunksRegression() {}

  public static void main(String[] args) throws Exception {
    run(args[0]);
  }

  public static void runAll() throws Exception {
    for (String mode : List.of("short_middle", "trailing_empty", "trailing_line", "canonical",
        "rotation-missing", "rotation-corrupt", "rotation-normal", "rotation-heals")) {
      run(mode);
    }
  }

  private static void run(String mode) throws Exception {
    if (mode.startsWith("rotation-")) {
      rotation(mode);
      return;
    }
    Path root = Files.createTempDirectory("owned-guardian-chunks-");
    Path save = root.resolve("owned.sqlite");
    makeDatabase(save, "older");
    try (var guardian = new SaveGuardianService(save, 4)) {
      Path canonical = guardian.snapshot();
      require(SaveGuardianService.inspect(save, canonical.getFileName().toString()).blocks() >= 2,
          "standard source has multiple full blocks");
      if (mode.equals("canonical")) {
        updateDatabase(save, "newer");
        Path newer = guardian.snapshot();
        SaveGuardianService.inspect(save, newer.getFileName().toString());
      } else {
        Path later = root.resolve("owned-later.sqlite");
        makeDatabase(later, "newer");
        Path incomplete = writeHistoricalLayout(canonical.getParent(), Files.readAllBytes(later), mode);
        verifyInspectionRefuses(save, incomplete);
      }
      Files.write(save, DAMAGED);
      require(guardian.recoverIfNeeded(), "ordinary local recovery did not find valid snapshot");
      String actual = readMarker(save);
      String expected = mode.equals("canonical") ? "newer" : "older";
      require(actual.equals(expected), "ordinary guardian recovered " + mode + ": " + actual);
      require(damagedOriginalPreserved(canonical.getParent(), save.getFileName()),
          "synthetic damaged source missing");
      System.out.println("PASS ordinary guardian canonical chunks " + mode);
    }
  }

  private static void rotation(String mode) throws Exception {
    Path root = Files.createTempDirectory("owned-guardian-rotation-");
    Path save = root.resolve("owned.sqlite");
    makeDatabase(save, "first");
    try (var guardian = new SaveGuardianService(save, 2)) {
      Path first = guardian.snapshot();
      updateDatabase(save, "second");
      Path second = guardian.snapshot();
      boolean intact = mode.equals("rotation-normal");
      Path broken = uniqueChunk(second, first);
      if (!intact) {
        breakChunk(broken, mode.equals("rotation-missing"));
      }
      updateDatabase(save, "third");
      Path third = guardian.snapshot();
      SaveGuardianService.inspect(save, third.getFileName().toString());
      require(!Files.readAllLines(third).contains(broken.getFileName().toString().replace(".blk", "")),
          "a later snapshot reused the deliberately broken block");
      if (intact) {
        require(Files.notExists(first), "ordinary complete retention did not prune the oldest");
        SaveGuardianService.inspect(save, second.getFileName().toString());
      } else if (mode.equals("rotation-heals")) {
        require(Files.isRegularFile(first), "incomplete retained set pruned the oldest recovery");
        updateDatabase(save, "fourth");
        Path fourth = guardian.snapshot();
        require(Files.notExists(first) && Files.notExists(second), "complete later pair did not rotate");
        SaveGuardianService.inspect(save, third.getFileName().toString());
        SaveGuardianService.inspect(save, fourth.getFileName().toString());
      } else {
        verifyFallbackAfterRotation(guardian, save, first, second, third);
      }
      System.out.println("PASS ordinary guardian retention " + mode);
    }
  }

  private static void verifyFallbackAfterRotation(SaveGuardianService guardian, Path save, Path first,
      Path second, Path third) throws Exception {
    Path latest = uniqueChunk(third, first, second);
    breakChunk(latest, false);
    Files.write(save, DAMAGED);
    require(guardian.recoverIfNeeded(), "oldest verified snapshot could not restore");
    require(readMarker(save).equals("first"), "incomplete retained set lost the last valid fallback");
    require(Files.isRegularFile(first), "older verified manifest was deleted");
    require(damagedOriginalPreserved(first.getParent(), save.getFileName()), "original damaged file lost");
  }

  private static Path uniqueChunk(Path manifest, Path... earlier) throws Exception {
    var others = new java.util.HashSet<String>();
    for (Path path : earlier) {
      if (Files.isRegularFile(path)) {
        others.addAll(Files.readAllLines(path));
      }
    }
    String id = Files.readAllLines(manifest).stream().filter(value -> !others.contains(value))
        .findFirst().orElseThrow();
    return manifest.getParent().resolve(id + ".blk");
  }

  private static void breakChunk(Path block, boolean missing) throws Exception {
    if (missing) {
      Files.delete(block);
    } else {
      Files.write(block, DAMAGED);
    }
  }

  private static void makeDatabase(Path path, String marker) throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + path);
        var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE save_note(mark TEXT, padding BLOB)");
      try (var insert = connection.prepareStatement("INSERT INTO save_note VALUES(?,zeroblob(400000))")) {
        insert.setString(1, marker);
        require(insert.executeUpdate() == 1, "private fixture insert");
      }
    }
  }

  private static void updateDatabase(Path path, String marker) throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + path);
        var update = connection.prepareStatement("UPDATE save_note SET mark=?")) {
      update.setString(1, marker);
      require(update.executeUpdate() == 1, "private fixture update");
    }
  }

  private static String readMarker(Path path) throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + path);
        var statement = connection.createStatement();
        var result = statement.executeQuery("SELECT mark FROM save_note")) {
      require(result.next(), "missing private fixture marker");
      return result.getString(1);
    }
  }

  private static String hash(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private static String saveChunk(Path dir, byte[] bytes) throws Exception {
    String id = hash(bytes);
    Path block = dir.resolve(id + ".blk");
    if (Files.exists(block)) {
      require(Arrays.equals(Files.readAllBytes(block), bytes), "private fixture block mismatch");
    } else {
      Files.write(block, bytes, java.nio.file.StandardOpenOption.CREATE_NEW);
    }
    return id;
  }

  private static Path writeHistoricalLayout(Path dir, byte[] raw, String mode) throws Exception {
    List<String> ids = new ArrayList<>();
    int offset = 0;
    if (mode.equals("short_middle")) {
      offset = 17;
      ids.add(saveChunk(dir, Arrays.copyOfRange(raw, 0, offset)));
    }
    while (offset < raw.length) {
      int end = Math.min(raw.length, offset + CHUNK);
      ids.add(saveChunk(dir, Arrays.copyOfRange(raw, offset, end)));
      offset = end;
    }
    if (mode.equals("trailing_empty")) {
      ids.add(saveChunk(dir, new byte[0]));
    }
    String text = String.join("\n", ids);
    if (mode.equals("trailing_line")) {
      text += "\n";
    }
    byte[] body = text.getBytes(StandardCharsets.US_ASCII);
    Path manifest = dir.resolve("0000000000000002-" + hash(body) + ".idx");
    Files.write(manifest, body, java.nio.file.StandardOpenOption.CREATE_NEW);
    return manifest;
  }

  private static void verifyInspectionRefuses(Path save, Path manifest) throws Exception {
    boolean refused = false;
    try {
      SaveGuardianService.inspect(save, manifest.getFileName().toString());
    } catch (IllegalArgumentException invalid) {
      refused = true;
    }
    require(refused, "standard existing inspection should refuse noncanonical backup");
  }

  private static boolean damagedOriginalPreserved(Path dir, Path name) throws Exception {
    try (var entries = Files.list(dir)) {
      for (Path quarantine : entries.filter(p -> p.getFileName().toString().startsWith("damaged-")).toList()) {
        Path original = quarantine.resolve(name);
        if (Files.isRegularFile(original) && Arrays.equals(Files.readAllBytes(original), DAMAGED)) {
          return true;
        }
      }
    }
    return false;
  }

  private static void require(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }
}
