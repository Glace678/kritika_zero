import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.Bootstrap;
import org.jfzr.ServerEntry;

/**
 * 验证 Bootstrap 与 ServerEntry 严格 CLI 白名单 Fail-Closed 行为、旧入口 --import-sdb 防覆盖原子导入，以及合法离线子命令回归。
 */
public final class BootstrapCliContractRegression {
  private static int assertions;

  private BootstrapCliContractRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("bootstrap-cli-contract-");
    try {
      verifyUnknownAndInvalidArgsFailClosed(tempDir);
      verifyLegacyImportRefusesExistingDatabase(tempDir);
      verifyLegacyImportRefusesExistingWalCompanion(tempDir);
      verifyValidOfflineSubcommands(tempDir);
      System.out.println("PASS BootstrapCliContractRegression (" + assertions + " assertions)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyUnknownAndInvalidArgsFailClosed(Path tempDir) throws Exception {
    int[] ports = allocateFreePorts(3);
    Path targetDb = tempDir.resolve("never-created.db");
    Map<String, String> overrides =
        Map.of(
            "jfzr.db.path", targetDb.toString(),
            "jfzr.bind.address", "127.0.0.1",
            "jfzr.port.worldstatus", String.valueOf(ports[0]),
            "jfzr.port.gateway", String.valueOf(ports[1]),
            "jfzr.port.game", String.valueOf(ports[2]));

    String[][] invalidCases =
        new String[][] {
          {"--help"},
          {"--unknown"},
          {"--schema-only", "--extra"},
          {"--import-sdb", "--relink"},
          {""},
          {"   "},
          {null},
          {"--seed-characters", "--seed-account="},
          {"--seed-characters", "--seed-account=   "},
          {"--seed-characters", "--seed-characters"},
          {"--seed-account=alice"},
          {"--seed-characters", "--seed-account=alice", "--extra"}
        };

    withProperties(
        overrides,
        () -> {
          for (String[] badArgs : invalidCases) {
            expectIllegalArgument(() -> Bootstrap.main(badArgs), "Bootstrap.main " + Arrays.toString(badArgs));
            expectIllegalArgument(
                () -> ServerEntry.main(badArgs), "ServerEntry.main " + Arrays.toString(badArgs));
            check(!Files.exists(targetDb), "DB must not be created for " + Arrays.toString(badArgs));
            verifyPortsRemainFree(ports);
          }
        });
  }

  private static void verifyLegacyImportRefusesExistingDatabase(Path tempDir) throws Exception {
    Path resourceRoot = createCatalogDir(tempDir.resolve("res-existing-db"));
    Path targetDb = tempDir.resolve("existing-target.db");
    byte[] sentinel = "PROTECTED_PLAYER_SAVE_DATA".getBytes(StandardCharsets.UTF_8);
    Files.write(targetDb, sentinel);

    Map<String, String> overrides =
        Map.of(
            "jfzr.db.path", targetDb.toString(),
            "jfzr.resource.root", resourceRoot.toString(),
            "jfzr.resourceRoot", "");

    withProperties(
        overrides,
        () -> {
          expectFileAlreadyExists(
              () -> Bootstrap.main(new String[] {"--import-sdb"}),
              "Bootstrap.main --import-sdb with existing target.db");
          byte[] after = Files.readAllBytes(targetDb);
          check(Arrays.equals(sentinel, after), "Existing target.db bytes must remain unchanged");
        });
  }

  private static void verifyLegacyImportRefusesExistingWalCompanion(Path tempDir) throws Exception {
    Path resourceRoot = createCatalogDir(tempDir.resolve("res-existing-wal"));
    Path targetDb = tempDir.resolve("wal-only-target.db");
    Path targetWal = Path.of(targetDb.toString() + "-wal");
    byte[] sentinel = "PROTECTED_WAL_FRAME".getBytes(StandardCharsets.UTF_8);
    Files.write(targetWal, sentinel);

    Map<String, String> overrides =
        Map.of(
            "jfzr.db.path", targetDb.toString(),
            "jfzr.resource.root", resourceRoot.toString(),
            "jfzr.resourceRoot", "");

    withProperties(
        overrides,
        () -> {
          expectFileAlreadyExists(
              () -> Bootstrap.main(new String[] {"--import-sdb"}),
              "Bootstrap.main --import-sdb with existing target.db-wal");
          check(!Files.exists(targetDb), "target.db must not be created when -wal exists");
          byte[] after = Files.readAllBytes(targetWal);
          check(Arrays.equals(sentinel, after), "Existing target.db-wal bytes must remain unchanged");
        });
  }

  private static void verifyValidOfflineSubcommands(Path tempDir) throws Exception {
    verifyValidModeParsing();

    int[] ports = allocateFreePorts(3);
    Path schemaDb = tempDir.resolve("schema-only.db");
    String staticDbProp = System.getProperty("jfzr.test.staticDb", "").trim();
    boolean hasStaticCatalog = !staticDbProp.isEmpty() && Files.isRegularFile(Path.of(staticDbProp));
    if (hasStaticCatalog) {
      Files.copy(Path.of(staticDbProp), schemaDb);
    }

    Map<String, String> schemaOverrides =
        Map.of(
            "jfzr.db.path", schemaDb.toString(),
            "jfzr.bind.address", "127.0.0.1",
            "jfzr.port.worldstatus", String.valueOf(ports[0]),
            "jfzr.port.gateway", String.valueOf(ports[1]),
            "jfzr.port.game", String.valueOf(ports[2]),
            "jfzr.seed.account", "");

    withProperties(
        schemaOverrides,
        () -> {
          if (hasStaticCatalog) {
            Bootstrap.main(new String[] {"--schema-only"});
          } else {
            try {
              Bootstrap.main(new String[] {"--schema-only"});
            } catch (IllegalStateException expectedWithoutCommercialCatalog) {
              check(
                  expectedWithoutCommercialCatalog.getMessage() != null,
                  "Missing commercial catalog error has message");
            }
          }
          check(
              Files.isRegularFile(schemaDb) && Files.size(schemaDb) > 0,
              "--schema-only creates and initializes SQLite DB");
          verifyCoreSchemaTablesPresent(schemaDb);
          verifyPortsRemainFree(ports);

          expectIllegalArgument(
              () -> Bootstrap.main(new String[] {"--seed-characters"}),
              "--seed-characters without --seed-account must throw IllegalArgumentException");
        });
  }

  private static void verifyValidModeParsing() throws Exception {
    var parseMode = Bootstrap.class.getDeclaredMethod("parseMode", String[].class);
    parseMode.setAccessible(true);
    check("SERVE".equals(String.valueOf(parseMode.invoke(null, (Object) new String[0]))), "empty -> SERVE");
    check(
        "SCHEMA_ONLY".equals(String.valueOf(parseMode.invoke(null, (Object) new String[] {"--schema-only"}))),
        "--schema-only -> SCHEMA_ONLY");
    check(
        "LOCALIZE".equals(String.valueOf(parseMode.invoke(null, (Object) new String[] {"--cn-name"}))),
        "--cn-name -> LOCALIZE");
    check(
        "LOCALIZE".equals(String.valueOf(parseMode.invoke(null, (Object) new String[] {"--localize"}))),
        "--localize -> LOCALIZE");
    check(
        "RELINK".equals(String.valueOf(parseMode.invoke(null, (Object) new String[] {"--relink"}))),
        "--relink -> RELINK");
    check(
        "IMPORT_SDB".equals(String.valueOf(parseMode.invoke(null, (Object) new String[] {"--import-sdb"}))),
        "--import-sdb -> IMPORT_SDB");
    check(
        "SEED_CHARACTERS"
            .equals(String.valueOf(parseMode.invoke(null, (Object) new String[] {"--seed-characters"}))),
        "--seed-characters -> SEED_CHARACTERS");
    check(
        "SEED_CHARACTERS"
            .equals(
                String.valueOf(
                    parseMode.invoke(
                        null, (Object) new String[] {"--seed-characters", "--seed-account=tester"}))),
        "--seed-characters --seed-account=tester -> SEED_CHARACTERS");
    check(
        "SEED_CHARACTERS"
            .equals(
                String.valueOf(
                    parseMode.invoke(
                        null, (Object) new String[] {"--seed-account=tester", "--seed-characters"}))),
        "--seed-account=tester --seed-characters -> SEED_CHARACTERS");
  }

  private static void verifyCoreSchemaTablesPresent(Path dbPath) throws Exception {
    try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:file:" + dbPath.toAbsolutePath() + "?mode=ro");
        var stmt = conn.createStatement();
        var rs =
            stmt.executeQuery(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('account','game_character')")) {
      check(rs.next() && rs.getInt(1) == 2, "--schema-only applied core account & game_character tables");
    }
  }

  private static Path createCatalogDir(Path resourceRoot) throws IOException {
    Files.createDirectories(resourceRoot.resolve("Common").resolve("Database"));
    return resourceRoot;
  }

  private static int[] allocateFreePorts(int count) throws IOException {
    int[] ports = new int[count];
    ServerSocket[] sockets = new ServerSocket[count];
    try {
      for (int i = 0; i < count; i++) {
        sockets[i] = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
        ports[i] = sockets[i].getLocalPort();
      }
      return ports;
    } finally {
      for (ServerSocket socket : sockets) {
        if (socket != null) {
          socket.close();
        }
      }
    }
  }

  private static void verifyPortsRemainFree(int[] ports) throws IOException {
    for (int port : ports) {
      try (ServerSocket socket = new ServerSocket()) {
        socket.setReuseAddress(false);
        socket.bind(new InetSocketAddress("127.0.0.1", port));
      }
    }
    assertions++;
  }

  private static void expectIllegalArgument(ThrowingRunnable action, String label) throws Exception {
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException for " + label);
    } catch (IllegalArgumentException expected) {
      check(
          expected.getMessage() != null && !expected.getMessage().isBlank(),
          "Exception message present for " + label);
    }
  }

  private static void expectFileAlreadyExists(ThrowingRunnable action, String label)
      throws Exception {
    try {
      action.run();
      throw new AssertionError("Expected FileAlreadyExistsException for " + label);
    } catch (FileAlreadyExistsException expected) {
      assertions++;
    }
  }

  private static void withProperties(Map<String, String> overrides, ThrowingRunnable body)
      throws Exception {
    Map<String, String> previous = new LinkedHashMap<>();
    for (Map.Entry<String, String> entry : overrides.entrySet()) {
      previous.put(entry.getKey(), System.getProperty(entry.getKey()));
      if (entry.getValue().isEmpty()) {
        System.clearProperty(entry.getKey());
      } else {
        System.setProperty(entry.getKey(), entry.getValue());
      }
    }
    try {
      body.run();
    } finally {
      for (Map.Entry<String, String> entry : previous.entrySet()) {
        if (entry.getValue() == null) {
          System.clearProperty(entry.getKey());
        } else {
          System.setProperty(entry.getKey(), entry.getValue());
        }
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
