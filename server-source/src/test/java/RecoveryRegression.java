// 【模块职责】对恢复源码无法靠编译发现的回归进行独立断言。
// 【上游入口与下游输出】由 server-source/test.py 启动，检查隔离库、正常房间接口和源码测试夹具。
// 【线程模型与不变量】每轮使用新对象和测试目录；仍要求原版黄金探针由外部对照独立执行。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留旧负对照和真实副作用，不读写玩家档。
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.protocol.*;

/** Checks bugs that compiling alone cannot detect in recovered source. */
public class RecoveryRegression {
  /**
   * Isolated SQL regression. Starting at +15 here exercises a bounded case and is not a TCP
   * playthrough.
   */
  private static void enhancementPityAndRollback(org.jfzr.balance.SoloBalance policy)
      throws Exception {
    Path dir = Files.createTempDirectory("local-gear-blessing-");
    Path file = dir.resolve("synthetic.db");
    try {
      var db = new org.jfzr.data.Database(file.toString(), policy);
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute(
            "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER NOT NULL)");
        statement.execute(
            "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id "
                + "INTEGER NOT NULL,tab INTEGER,slot_index INTEGER,item_row_id "
                + "INTEGER,item_id TEXT,stack_count INTEGER,equipped "
                + "INTEGER,enhance_level INTEGER)");
        statement.execute(
            "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,ItemLevel "
                + "INTEGER,EquipInfo_EquipPart TEXT,EnhanceInfo_Enable TEXT)");
        statement.execute(
            "CREATE TABLE solo_enhance_blessing(instance_id INTEGER PRIMARY "
                + "KEY,character_id INTEGER,misses INTEGER)");
        statement.execute("INSERT INTO ItemInfo VALUES(1,75,'MAIN_WEAPON','true')");
        statement.execute("INSERT INTO game_character VALUES(1,1000000)");
        statement.execute(
            "INSERT INTO character_inventory "
                + "VALUES(101,1,0,0,1,'SyntheticBlade',1,0,15),(102,1,3,1,2,'Event_Bind_EnhanceStone',20,0,0)");
      }
      final String mat = org.jfzr.balance.EnhanceService.MATERIAL;
      var alwaysWorst =
          new Random(1) {
            @Override
            public int nextInt(int b) {
              return b - 1;
            }
          };
      var svc = new org.jfzr.balance.EnhanceService(db, alwaysWorst);
      int tries = exerciseEnhancementGuarantee(svc, mat);

      verifyEnhancementRollback(db, svc, mat, tries);
      System.out.println(
          "PASS: isolated +15 gear: 7 non-destructive failures, guaranteed next "
              + "success, exact gold/materials and rejected purchase rollback");
    } finally {
      for (String currentText :
          List.of("synthetic.db-wal", "synthetic.db-shm", "synthetic.db-journal", "synthetic.db")) {
        Files.deleteIfExists(dir.resolve(currentText));
      }
      Files.deleteIfExists(dir);
    }
  }

  private static void auditConfigRegression(Path dir) throws Exception {
    String priorConfig = System.getProperty("jfzr.config");
    String priorRoot = System.getProperty("jfzr.resourceRoot");
    String priorAdvance = System.getProperty("jfzr.gateway.auto.advance");
    try {
      Path config = dir.resolve("explicit.properties");
      System.setProperty("jfzr.config", config.toString());
      System.clearProperty("jfzr.gateway.auto.advance");
      try {
        org.jfzr.config.ServerConfig.load();
        throw new AssertionError("explicit missing config silently replaced");
      } catch (IllegalStateException expected) {
        if (!(expected.getCause() instanceof NoSuchFileException)) {
          throw expected;
        }
        if (expected.getMessage() != null && expected.getMessage().contains(config.toString())) {
          throw new AssertionError("load error message leaked absolute path: " + expected.getMessage());
        }
      }
      Files.writeString(config, "resource.root=unused");
      System.setProperty("jfzr.resourceRoot", dir.toString());
      var selected = org.jfzr.config.ServerConfig.load();
      if (!dir.toString().equals(selected.resourceRoot())
          || !selected.resourceRoot().equals(selected.effectiveResourceRoot())) {
        throw new AssertionError("preflight and gameplay disagree on the resource tree");
      }
      if (org.jfzr.config.ServerConfig.load().autoAdvanceEnabled()) {
        throw new AssertionError("incomplete configuration enabled automatic advancement");
      }
      auditConfigValidationAndMasking(config);
    } finally {
      if (priorRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", priorRoot);
      }

      if (priorConfig == null) {
        System.clearProperty("jfzr.config");
      } else {
        System.setProperty("jfzr.config", priorConfig);
      }

      if (priorAdvance == null) {
        System.clearProperty("jfzr.gateway.auto.advance");
      } else {
        System.setProperty("jfzr.gateway.auto.advance", priorAdvance);
      }
    }
  }

  private static void auditConfigValidationAndMasking(Path config) throws Exception {
    assertInvalidConfig(config, "port.gateway=99999\n", "out-of-range gateway port");
    assertInvalidConfig(config, "port.worldstatus=0\n", "zero worldstatus port");
    assertInvalidConfig(config, "port.gateway=7100\nport.game=7100\n", "duplicate ports");
    assertInvalidConfig(config, "keepalive.enabled=ture\n", "misspelled boolean");
    assertInvalidConfig(config, "keepalive.sec=-5\n", "negative keepAliveSec");
    assertInvalidConfig(config, "frame.dump.limit=-10\n", "negative frameDumpLimit");
    assertInvalidConfig(config, "game.rolelist.from=31\ngame.rolelist.to=30\n", "inverted roleList");
    assertInvalidConfig(config, "worldstatus.push.hex=abc\n", "odd-length push hex");
    assertInvalidConfig(config, "worldstatus.push.hex=zzzz\n", "non-hex push payload");
    assertInvalidConfig(config, "bind.address=127.0.0.1 extra\n", "whitespace in bindAddress");

    Files.writeString(
        config,
        "db.path=/secret/dir/prod.db\n"
            + "resource.root=/secret/res\n"
            + "worldstatus.push.hex=deadbeef\n");
    var masked = org.jfzr.config.ServerConfig.load();
    String summary = masked.maskedSummary();
    if (!summary.equals(masked.toString())) {
      throw new AssertionError("toString must delegate to maskedSummary");
    }
    if (summary.contains("/secret/dir/prod.db")
        || summary.contains("/secret/res")
        || summary.contains("deadbeef")) {
      throw new AssertionError("maskedSummary exposed protected fields: " + summary);
    }
    if (!summary.contains("databasePath=<redacted>")
        || !summary.contains("resourceRoot=<redacted>")
        || !summary.contains("worldStatusPushHex=<redacted:4 bytes>")) {
      throw new AssertionError("maskedSummary missing redaction markers: " + summary);
    }

    Files.writeString(config, "db.path=/secret/dir/prod.db\nresource.root=/secret/res\n");
    String emptyHexSummary = org.jfzr.config.ServerConfig.load().maskedSummary();
    if (!emptyHexSummary.contains("worldStatusPushHex=<empty>")) {
      throw new AssertionError("maskedSummary missing empty push hex marker: " + emptyHexSummary);
    }
    auditConfigStrictChecks(config);
  }

  private static void auditConfigStrictChecks(Path config) throws Exception {
    assertInvalidConfig(config, "loginbatch.reply.indices=abc\n", "non-numeric reply index");
    assertInvalidConfig(config, "loginbatch.reply.indices=0\n", "zero reply index");
    assertInvalidConfig(config, "loginbatch.reply.indices=18\n", "out-of-range reply index");
    assertInvalidConfig(config, "log.level=INFO\\nFAKE=1\n", "newline-injected log.level");
    assertInvalidConfig(config, "log.level=VERBOSE\n", "unsupported log.level");
    for (String level : List.of("debug", "INFO", "WARN")) {
      Files.writeString(config, "log.level=" + level + "\n");
      org.jfzr.config.ServerConfig.load();
    }
    assertInvalidConfig(
        config, "worldstatus.push.hex=" + "ab".repeat(4097) + "\n", "oversized push hex");
    Files.writeString(config, "worldstatus.push.hex=" + "ab".repeat(4096) + "\n");
    org.jfzr.config.ServerConfig.load();

    Path emptyRoot = Files.createTempDirectory("empty-resource-root-");
    String priorRoot = System.getProperty("jfzr.resourceRoot");
    try {
      String absEmptyRoot = emptyRoot.toAbsolutePath().toString();
      System.setProperty("jfzr.resourceRoot", absEmptyRoot);
      Files.writeString(config, "log.level=INFO\n");
      try {
        org.jfzr.config.ServerConfig.load().checkLocalEnvironment();
        throw new AssertionError("Expected IllegalArgumentException for missing DBList.xml");
      } catch (IllegalArgumentException expected) {
        String msg = expected.getMessage();
        if (msg == null || !msg.contains("<redacted>") || msg.contains(absEmptyRoot)) {
          throw new AssertionError("checkLocalEnvironment leaked or omitted redaction: " + msg);
        }
      }
    } finally {
      if (priorRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", priorRoot);
      }
      Files.deleteIfExists(emptyRoot);
    }
  }

  private static void assertInvalidConfig(Path config, String content, String label)
      throws Exception {
    Files.writeString(config, content);
    try {
      org.jfzr.config.ServerConfig.load();
      throw new AssertionError("Expected IllegalArgumentException for " + label);
    } catch (IllegalArgumentException expected) {
      // Expected fail-fast validation failure.
    }
  }

  private static void auditFirstLogin(org.jfzr.data.Database db) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE account(id INTEGER PRIMARY KEY,login TEXT UNIQUE NOT NULL,password_hash TEXT,"
              + "publisher TEXT,banned INTEGER DEFAULT 0,cash_point INTEGER DEFAULT 0)");
      // Model the competing winner between the first lookup and the insert deterministically.
      statement.execute(
          "CREATE TRIGGER other_creator BEFORE INSERT ON account WHEN NEW.login='fixture-race' BEGIN "
              + "INSERT INTO account(login,publisher,banned,cash_point) VALUES(NEW.login,'winner',1,77); END");
    }
    var dao = new org.jfzr.data.dao.AccountDao(db);
    var row = dao.findOrCreate("fixture-race", "");
    if (row.id() < 1
        || !row.banned()
        || row.cashPoint() != 77
        || !"winner".equals(row.publisher())) {
      throw new AssertionError("first login must return the actually stored account");
    }
    var callers = java.util.concurrent.Executors.newFixedThreadPool(4);
    try {
      var gate = new java.util.concurrent.CyclicBarrier(4);
      java.util.concurrent.Callable<Long> first =
          () -> {
            gate.await(2, java.util.concurrent.TimeUnit.SECONDS);
            return dao.findOrCreate("fixture-concurrent", "").id();
          };
      var ids = new HashSet<Long>();
      for (var currentFuture : callers.invokeAll(java.util.Collections.nCopies(4, first))) {
        ids.add(currentFuture.get());
      }

      if (ids.size() != 1 || ids.contains(0L)) {
        throw new AssertionError("concurrent logins diverged");
      }

    } finally {
      callers.shutdownNow();
    }
    System.out.println(
        "PASS: conflicting account insert and four concurrent ordinary first logins");
  }

  private static void auditResourceUpdate(org.jfzr.data.Database db, Path dir, Path general)
      throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT)");
      statement.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT)");
      statement.execute("CREATE TABLE gameplay_import_state(source TEXT PRIMARY KEY,stamp TEXT)");
      statement.execute(
          "CREATE TABLE stage_difficulty_rule(stage_id,difficulty,rule_value,source)");
      statement.execute(
          "CREATE TABLE quest_stage_license_reward(quest_id,event,stage_id,difficulty,source)");
      statement.execute(
          "CREATE TABLE "
              + "stage_default_license(class_code,stage_id,difficulty,source,"
              + "UNIQUE(class_code,stage_id,difficulty))");
    }
    String entries =
        "<root><DefaultLicenses><item><StageId value='FixtureA'/><Difficulty value='NORMAL'/>"
            + "</item></DefaultLicenses></root>";
    Files.writeString(general, entries);
    var stamp = Files.getLastModifiedTime(general);
    org.jfzr.data.StageLicenseRulesImporter.apply(db, dir.toString());
    Files.writeString(general, entries.replace("FixtureA", "FixtureB"));
    Files.setLastModifiedTime(general, stamp);
    org.jfzr.data.StageLicenseRulesImporter.apply(db, dir.toString());
    try (var currentConnection = db.open();
        var currentStatement = currentConnection.createStatement();
        var currentRows =
            currentStatement.executeQuery(
                "SELECT count(*) FROM stage_default_license WHERE stage_id='FixtureB'")) {
      if (!currentRows.next() || currentRows.getInt(1) != 1) {
        throw new AssertionError("same-size, same-mtime new rule not imported");
      }
    }
  }

  private static void auditCharacterCreation(Path dir) throws Exception {
    try (var db = new org.jfzr.data.Database(dir.resolve("characters.sqlite").toString())) {
      db.applySchema();
      var accounts = new org.jfzr.data.dao.AccountDao(db);
      long owner = accounts.findOrCreate("fixture-owner", "").id();
      var characters = new org.jfzr.data.dao.CharacterDao(db);
      var role =
          characters.create("fixture-owner", 0, "FixtureRole", 1, 7, new int[] {4}, new int[] {8});
      if (role == null
          || role.level() != 7
          || role.partHash()[0] != 4
          || role.partColor()[0] != 8) {
        throw new AssertionError("character and appearance not committed together");
      }
      if (characters.create(owner, 1, "FixtureRole", 1) != null
          || characters.create(owner, 0, "FixtureOther", 1) != null
          || characters.create(owner, -1, "FixtureUnderflow", 1) != null
          || characters.create(owner, 8, "FixtureOverflow", 1) != null) {
        throw new AssertionError("same account name, occupied slot or out-of-range slot accepted");
      }
      characters.updateGender(role.id(), 2);
      try (var conn = db.open();
          var query = conn.prepareStatement("SELECT gender FROM game_character WHERE id = ?")) {
        query.setLong(1, role.id());
        try (var rows = query.executeQuery()) {
          if (!rows.next() || rows.getInt(1) != 2) {
            throw new AssertionError("updateGender did not persist gender");
          }
        }
      }
      var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
      try {
        var gate = new java.util.concurrent.CyclicBarrier(2);
        var results =
            pool.invokeAll(
                List.<java.util.concurrent.Callable<Boolean>>of(
                    () -> {
                      gate.await(3, java.util.concurrent.TimeUnit.SECONDS);
                      return characters.create(owner, 1, "FixtureTwin", 1) != null;
                    },
                    () -> {
                      gate.await(3, java.util.concurrent.TimeUnit.SECONDS);
                      return characters.create(owner, 2, "FixtureTwin", 1) != null;
                    }));
        if (results.get(0).get().equals(results.get(1).get())
            || characters.listByAccount(owner).size() != 2) {
          throw new AssertionError(
              "concurrent character creation did not choose exactly one winner");
        }
      } finally {
        pool.shutdownNow();
      }
      System.out.println(
          "PASS: one-step character and appearance creation; name and slot collisions do not commit");
    }
    auditCharacterSqlFailFast(dir);
  }

  private static void auditCharacterSqlFailFast(Path dir) throws Exception {
    try (var brokenDb =
        new org.jfzr.data.Database(dir.resolve("characters-broken.sqlite").toString())) {
      try (var conn = brokenDb.open();
          var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY)");
      }
      var brokenCharacters = new org.jfzr.data.dao.CharacterDao(brokenDb);
      assertSqlIllegalState(
          () -> brokenCharacters.create(1L, 0, "BrokenRole", 1),
          "CharacterDao.create(long, ...)");
      assertSqlIllegalState(
          () -> brokenCharacters.updateGender(1L, 2),
          "CharacterDao.updateGender");
      System.out.println("PASS: character creation and gender update fail fast on SQL errors");
    }
  }

  private static void worldBossQueryErrors(String databasePath) throws Exception {
    try (var db = new org.jfzr.data.Database(databasePath)) {
      var now = java.time.Instant.parse("2026-12-31T12:00:00Z");
      var emptyInfo = org.jfzr.world.zenithboss.WorldBossQueries.infoPacket(db, 1, now);
      var emptyReward = org.jfzr.world.zenithboss.WorldBossQueries.rewardPacket(db, 1, now);
      if (emptyInfo.opcode() != Phase8EconomyCodec.worldBossInfoEmpty().opcode()
          || !Arrays.equals(emptyInfo.body(), Phase8EconomyCodec.worldBossInfoEmpty().body())
          || emptyReward.opcode() != Phase8EconomyCodec.worldBossRewardEmpty().opcode()
          || !Arrays.equals(emptyReward.body(), Phase8EconomyCodec.worldBossRewardEmpty().body())) {
        throw new AssertionError("world boss absence changed its ordinary wire response");
      }
      try (var connection = db.open(); var schema = connection.createStatement()) {
        schema.execute("CREATE TABLE wb_instances (instance_id INTEGER PRIMARY KEY)");
      }
      assertSqlIllegalState(
          () -> org.jfzr.world.zenithboss.WorldBossQueries.infoPacket(db, 1, now), "world boss info");
      assertSqlIllegalState(
          () -> org.jfzr.world.zenithboss.WorldBossQueries.rewardPacket(db, 1, now), "world boss reward");
      System.out.println("PASS: failed info/reward reads do not send an empty success packet");
    }
  }

  private static void assertSqlIllegalState(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalStateException failure) {
      if (failure.getCause() instanceof java.sql.SQLException) {
        return;
      }
      throw new AssertionError(label + " threw IllegalStateException without SQLException cause", failure);
    }
    throw new AssertionError(label + " did not fail fast on SQL error");
  }

  private static void auditResourceEdges(Path nativeResource, Path dir) throws Exception {
    var bounds =
        org.jfzr.data.dao.QuestRuntimeDao.class.getDeclaredMethod("questLevelBounds", String.class);
    bounds.setAccessible(true);
    var accepted = (double[]) bounds.invoke(null, "(1,75)");
    if (!Arrays.equals(accepted, new double[] {1, 75}) || bounds.invoke(null, "") != null) {
      throw new AssertionError("optional native quest level range");
    }
    for (String invalid : List.of("(1)", "(1,)", "(75,1)", "(NaN,75)", "(1,Infinity)", "(1,2,3)")) {
      if (((double[]) bounds.invoke(null, invalid)).length != 0) {
        throw new AssertionError("quest accepted invalid range");
      }
    }
    if (!Arrays.equals(
        org.jfzr.protocol.SdbSectorReader.parseVec("(1,-2.5,3)"), new double[] {1, -2.5, 3})) {
      throw new AssertionError("ordinary three-dimensional geometry changed");
    }

    var nativePricing = new org.jfzr.economy.SalvageFormulas(nativeResource);
    Path root = Files.createDirectory(dir.resolve("bom-pricing"));
    Path currentPath = Files.createDirectories(root.resolve("Common/Script/Formula"));
    for (String name :
        List.of(
            "PriceTable.lua",
            "GetPrice.lua",
            "GetDisassembleFee.lua",
            "GetDisassembleOutputId.lua")) {
      byte[] src =
          Files.readAllBytes(nativeResource.resolve("Common/Script/Formula").resolve(name));
      try (var out = Files.newOutputStream(currentPath.resolve(name))) {
        out.write(new byte[] {(byte) 0xef, (byte) 0xbb, (byte) 0xbf});
        out.write(src);
      }
    }
    var bomPricing = new org.jfzr.economy.SalvageFormulas(root);
    for (int level : new int[] {1, 15, 45, 75}) {
      for (String grade : List.of("LOW", "MIDDLE", "HIGH", "RARE")) {
        if (nativePricing.equipmentPrice(level, grade) != bomPricing.equipmentPrice(level, grade)) {
          throw new AssertionError("BOM changed the installed formula price");
        }
      }
    }

    auditLoadingTimeout();
    auditCreatingAppearance();
    auditReviewFixes(dir);
    System.out.println(
        "PASS: optional quest ranges, finite geometry, native formula BOM parity and two loading windows");
  }

  private static void auditReviewFixes(Path dir) throws Exception {
    verifyInventoryRewrite();

    verifyInventoryLockOrder(dir);

    verifyOverlayLuaPricing(dir);
    System.out.println(
        "PASS: inventory grade/enhance preservation, EquipmentDao lock-order freedom, and overlay Lua formulas");
  }

  private static void auditCreatingAppearance() {
    String name = "LocalFixture";
    var out =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(name))
            .u32(1)
            .u32(12)
            .fieldTag("CustomizingData")
            .fieldTag("Apple::CustomizingData")
            .fieldTag("CustomizingPartDatas")
            .u16(14652)
            .u32(2);
    String[] parts = {"EYE", "HEAD"};
    for (int i = 0; i < parts.length; i++) {
      out.fieldTag("item_" + i)
          .fieldTag("Apple::CustomizingData::CustomizingPartData")
          .bytes(RoleListBuilder.wstr(parts[i]))
          .u8(8 + i)
          .u8(2 + i)
          .u8(4 + i);
    }
    byte[] body = out.u32(7).toByteArray();
    if (PlayerManagement.parseClassType(body, name) != 12
        || !Arrays.equals(
            PlayerManagement.parseAppearance(body, name), new int[] {9, 0, 0, 0, 0, 0, 8})
        || !Arrays.equals(
            PlayerManagement.parseAppearanceColors(body, name),
            new int[] {0x503, 0, 0, 0, 0, 0, 0x402})) {
      throw new AssertionError(
          "native mesh/color must identify the actual selected part, not an item tag");
    }
    var ui = PlayerManagement.parseCustomizing(body, name);
    if (ui == null || ui.skinIndex() != 7) {
      throw new AssertionError("native skin changed");
    }

    System.out.println(
        "PASS: native character creation retains distinct mesh and color selections");
  }

  private static void auditLoadingTimeout() throws Exception {
    var gate = new org.jfzr.protocol.LoadingGate();
    if (org.jfzr.protocol.LoadingGate.MODE != org.jfzr.protocol.LoadingGate.Mode.SUSPEND) {
      return;
    }

    int op = org.jfzr.protocol.LoadingGate.GATED_OPS.iterator().next();
    var session = new org.jfzr.session.Session("test-only", null, null);
    var opened = gate.getClass().getDeclaredField("openedAt");
    opened.setAccessible(true);
    var observed = new java.util.ArrayList<Integer>();
    org.jfzr.protocol.LoadingGate.Sender sink =
        (clientSession, o, inputPayload) -> observed.add((int) inputPayload[0]);
    if (!gate.open("stage-1") || !gate.intercept(op, new byte[] {1})) {
      throw new AssertionError("open stage");
    }

    opened.setLong(gate, 0);
    if (gate.close(session, sink, "expired") != 0 || !observed.isEmpty()) {
      throw new AssertionError("expired flush");
    }

    gate.open("stage-2");
    gate.intercept(op, new byte[] {2});
    opened.setLong(gate, 0);
    if (!gate.open("stage-3")
        || !gate.intercept(op, new byte[] {3})
        || gate.close(session, sink, "ready") != 1
        || !observed.equals(List.of(3))) {
      throw new AssertionError("stage loaded an earlier window");
    }
  }

  private static void auditMigrationRegression(Path nativeResource) throws Exception {
    Path dir = Files.createTempDirectory("audit-cold-migration-");
    try (var db = new org.jfzr.data.Database(dir.resolve("isolated.sqlite").toString())) {
      auditResourceEdges(nativeResource, dir);
      auditConfigRegression(dir);
      auditCommerce(dir);
      auditStageCatalog(dir);
      auditSdbAndLocale(dir);
      auditInputDefaults(dir);
      auditCharacterCreation(dir);
      auditFirstLogin(db);
      org.jfzr.data.StageCombatPowerMigration.apply(db, nativeResource.toString());
      org.jfzr.data.StageCombatPowerMigration.apply(db, nativeResource.toString());
      try (var connection = db.open();
          var statement = connection.createStatement();
          var rs =
              statement.executeQuery(
                  "SELECT (SELECT COUNT(*) FROM stage_combat_power_import_state),"
                      + "(SELECT value FROM stage_combat_power_setting WHERE key='primary_linear'),"
                      + "(SELECT value FROM stage_combat_power_setting WHERE key='primary_step_bonus'),"
                      + "(SELECT COUNT(*) FROM stage_combat_power_critical_requirement)")) {
        if (!rs.next()
            || rs.getInt(1) != 1
            || rs.getDouble(2) != (double) 5e-4F
            || rs.getDouble(3) != (double) 0.03F
            || rs.getInt(4) == 0) {
          throw new AssertionError("cold combat curve");
        }
      }
      Path formulas = Files.createDirectories(dir.resolve("Common/Script/Formula"));
      Path general =
          Files.createDirectories(dir.resolve("Common/Database")).resolve("GeneralInfo_CN.xml");
      Files.writeString(
          general,
          "<root><GeneralInfo><StageLevelDiffExpRates/>"
              + "<StageLevelDiffExpRateLimit value='(0,1)'/><StageLevelDiffExpLimit value='(1,1000)'/>"
              + "<DeadPlayerGetExpRate value='1'/></GeneralInfo></root>");
      Files.writeString(
          formulas.resolve("NpcStatus.lua"),
          "\ufeffNpcStatus[\"Exp\"][1] = 47;\n",
          StandardCharsets.UTF_16LE);
      org.jfzr.data.MonsterExperienceMigration.apply(db, dir.toString());
      try (var currentConnection = db.open();
          var currentStatement = currentConnection.createStatement();
          var rs =
              currentStatement.executeQuery(
                  "SELECT base_exp FROM monster_exp_curve WHERE level=1")) {
        if (!rs.next() || rs.getLong(1) != 47 || rs.next()) {
          throw new AssertionError("UTF-16 level XP");
        }
      }
      auditResourceUpdate(db, dir, general);
      System.out.println(
          "PASS: same-size resource update, safe config defaults, cold combat "
              + "import/restart and UTF-16 NPC experience");
    } finally {
      try (var paths = Files.walk(dir)) {
        for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) {
          Files.delete(file);
        }
      }
    }
  }

  private static void auditSdbAndLocale(Path dir) throws Exception {
    var catalog = Files.createDirectory(dir.resolve("sdb"));
    var xml = catalog.resolve("one.xml");
    String item =
        "<root><item type='Game::Sample'><Id value='one'/><NewField value='7'/></item></root>";
    Files.writeString(xml, item);
    try (var db = new org.jfzr.data.Database(dir.resolve("catalog.sqlite").toString());
        var connection = db.open();
        var statement = connection.createStatement()) {
      verifySdbImport(db, statement, catalog, xml, item);
      var links = new org.jfzr.data.sdb.RelationBuilder(db);
      verifySdbParentLinks(links, statement);
      verifySdbDdl(links, connection, statement);
    }
    var root = Files.createDirectory(dir.resolve("locale"));
    var file =
        Files.createDirectories(root.resolve("Common/Database")).resolve("FontConfig_zh-Hans.txt");
    org.jfzr.data.Locale.preloadAsync(root.toString());
    org.jfzr.data.Locale.size(); // waits for deliberately missing first load
    Files.writeString(file, "tr \"test.key\" = \"fixture translation\"\n");
    org.jfzr.data.Locale.load(root.toString());
    if (!"fixture translation".equals(org.jfzr.data.Locale.zh("test.key"))) {
      throw new AssertionError("locale retry");
    }

    System.out.println(
        "PASS: SDB idempotence, safe schema growth, atomic import/views, "
            + "incremental links, DDL errors and locale retry");
  }

  private static void auditInputDefaults(Path dir) throws Exception {
    try (var db = new org.jfzr.data.Database(dir.resolve("input-defaults.sqlite").toString());
        var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE account_protocol_option(id INTEGER PRIMARY KEY,json_value"
              + " TEXT,source TEXT,updated_at TEXT)");
      var known = "native 00B977A0 + OptionController SetDefaultCommands";
      try (var add =
          connection.prepareStatement("INSERT INTO account_protocol_option VALUES(?,?,?,NULL)")) {
        var rows =
            List.of(
                "{}",
                "{\"IC\":{\"Commands\":[]}}",
                "{\"IC\":{\"Commands\":[2]}}",
                "{\"IC\":1}",
                "malformed");
        for (int i = 0; i < rows.size(); i++) {
          add.setInt(1, i);
          add.setString(2, rows.get(i));
          add.setString(3, known);
          add.executeUpdate();
        }
      }
      Method normalize =
          org.jfzr.data.InputCommandMigration.class.getDeclaredMethod(
              "normalizeMissingCommands", java.sql.Connection.class, String.class);
      normalize.setAccessible(true);
      normalize.invoke(null, connection, "[7]");
      try (var currentRows =
          statement.executeQuery(
              "SELECT id,json_value,source FROM account_protocol_option ORDER BY id")) {
        for (int i = 0; i < 5; i++) {
          if (!currentRows.next()) {
            throw new AssertionError("missing setting");
          }

          boolean changed = !known.equals(currentRows.getString(3));
          if (changed != (i < 2) || (changed && !currentRows.getString(2).contains("[7]"))) {
            throw new AssertionError("setting " + i);
          }
        }
      }
    }
  }

  private static void auditStageCatalog(Path dir) throws Exception {
    try (var db = new org.jfzr.data.Database(dir.resolve("stage-catalog.sqlite").toString())) {
      createStageCatalog(db);
      var dao = new org.jfzr.data.dao.StageLicenseDao(db);
      if (!dao.refresh(101).isEmpty()) {
        throw new AssertionError("early level unlock");
      }

      refreshStageLicensesConcurrently(dao);
      try (var currentConnection = db.open();
          var st = currentConnection.createStatement();
          var rs =
              st.executeQuery(
                  "SELECT stage_id,difficulty FROM character_stage_license ORDER BY stage_id,difficulty")) {
        var actual = new ArrayList<String>();
        while (rs.next()) {
          actual.add(rs.getString(1) + ":" + rs.getString(2));
        }

        if (!actual.equals(List.of("all:EXPERT", "all:HARD", "all:NORMAL", "first:NORMAL"))) {
          throw new AssertionError(actual);
        }
      }
      verifyZeroQuantityStageReward(db);
      System.out.println(
          "PASS: four concurrent license refreshes; threshold, all difficulties, single unlock, zero-item card");
    }
  }

  private static void auditLootBounds() throws Exception {
    var type = org.jfzr.data.dao.MonsterLootDao.class;
    Method range = type.getDeclaredMethod("range", String.class);
    Method choose = type.getDeclaredMethod("choose", List.class);
    range.setAccessible(true);
    choose.setAccessible(true);
    if (!Arrays.equals((int[]) range.invoke(null, "17"), new int[] {17, 17})
        || !Arrays.equals((int[]) range.invoke(null, "(2,4)"), new int[] {2, 4})) {
      throw new AssertionError("ordinary drop range");
    }
    for (String bad : List.of("-1", "1000001", "NaN", "(0,Infinity)")) {
      try {
        range.invoke(null, bad);
        throw new AssertionError("expected rejected drop bound");
      } catch (java.lang.reflect.InvocationTargetException invocationTargetException) {
        if (!(invocationTargetException.getCause() instanceof IllegalArgumentException)) {
          throw invocationTargetException;
        }
      }
    }
    var dao =
        new org.jfzr.data.dao.MonsterLootDao(
            null,
            new java.util.Random() {
              @Override
              public double nextDouble() {
                return Math.nextDown(1.0);
              }
            });
    if ((int) choose.invoke(dao, List.of(Double.MIN_VALUE, 0.0)) != 0
        || (int) choose.invoke(dao, List.of(0.0, 2.0, 0.0)) != 1) {
      throw new AssertionError("positive weight only");
    }
    try {
      choose.invoke(dao, List.of(Double.MAX_VALUE, Double.MAX_VALUE));
      throw new AssertionError();
    } catch (java.lang.reflect.InvocationTargetException currentInvocationTargetException) {
      if (!(currentInvocationTargetException.getCause() instanceof IllegalArgumentException)) {
        throw currentInvocationTargetException;
      }
    }
    System.out.println("PASS: ordinary loot ranges, config limits and zero-weight tails");
  }

  private static int ledgerValue(org.jfzr.data.Database db, String sql) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var currentRows = statement.executeQuery(sql)) {
      if (!currentRows.next()) {
        throw new AssertionError("No fixture result");
      }

      return currentRows.getInt(1);
    }
  }

  private static void auditCommerce(Path dir) throws Exception {
    var db = new org.jfzr.data.Database(dir.resolve("ledger.db").toString());
    try (db) {
      createCommerceFixtures(db);
      var dao = new org.jfzr.feature.FeatureDb(db);
      var service = new org.jfzr.feature.FeatureService(dao);
      try {
        service.purchase(1, 7, "gear");
        throw new AssertionError("Expected delivery failure");
      } catch (IllegalStateException expected) {
        if (!(expected.getCause() instanceof java.sql.SQLException)) {
          throw expected;
        }
      }
      if (dao.cashPoint(1) != 12
          || ledgerValue(db, "SELECT count(*) FROM cash_purchase_log") != 0) {
        throw new AssertionError("Failed delivery charged or recorded");
      }

      try (var localConnection = db.open();
          var localStatement = localConnection.createStatement()) {
        localStatement.execute("DROP TRIGGER fixture_disk_error");
      }
      verifyConcurrentCheckout(db, dao, service);
      verifyDailyRevivalRollover(db, dao);
      verifyReviveSpending(db, dao);
      System.out.println(
          "PASS: checkout rollback, parallel capped purchase, independent VIP "
              + "renewal/daily grant, 06:00 rollover");
    }
  }

  private static void exactNpcXmlOwner(String restoredRoot) throws Exception {
    Path root = Files.createTempDirectory("npc-catalog-fixture-");
    try {
      Path files = Files.createDirectories(root.resolve("Common/Database/NpcList"));
      String xml =
          "<root><item type='Apple::Sdb::Npc'><Id type='wstring' value='First'/>"
              + "<Other type='wstring' value='Second'/><Scale type='float3' value='(9,9,9)'/>"
              + "<Nested><item type='Other'><Hp type='int' value='100'/></item></Nested></item>"
              + "<item type='Apple::Sdb::Npc'><Id type='wstring' "
              + "value='Second'/><AiScript type='wstring' value='AI_Object'/>"
              + "<Scale type='float3' value='(2,3,4)'/><Hp type='int' value='71'/></item>"
              + "<item type='Apple::Sdb::NamedNpc'><Id type='wstring' value='Alias'/>"
              + "<BaseNpcId type='wstring' value='Second'/><Ignorable type='bool' value='true'/></item></root>";
      Files.writeString(files.resolve("fixture.xml"), xml);
      WaveSpawner.bindResourceRoot(root.toString());
      NpcClassifier.bindResourceRoot(root.toString());
      if (!Arrays.equals(WaveSpawner.scaleOf("Second"), new float[] {2, 3, 4})
          || WaveSpawner.hpOf("Second") != 71
          || !"NEUTRAL".equals(NpcClassifier.kindName("Second"))
          || !"FRIENDLY".equals(NpcClassifier.kindName("Alias"))
          || WaveSpawner.npcSeg("nonexistent") != null) {
        throw new AssertionError("NPC attributes must use the owner's direct Id");
      }

      System.out.println(
          "PASS: exact NPC XML owner, nested unrelated item, named alias and unchanged absent-ID fallback");
    } finally {
      WaveSpawner.bindResourceRoot(restoredRoot);
      NpcClassifier.bindResourceRoot(restoredRoot);
      try (var files = Files.walk(root)) {
        for (var file : files.sorted(Comparator.reverseOrder()).toList()) {
          Files.delete(file);
        }
      }
    }
  }

  private static void savedPolicyContracts() throws Exception {
    Path root = Files.createTempDirectory("saved-config-fixture-");
    var properties = new java.util.Properties();
    properties.setProperty("singleplayer.rebalance.enabled", "true");
    try (var db =
            new org.jfzr.data.Database(
                root.resolve("fixture.db").toString(),
                org.jfzr.balance.SoloBalance.from(properties));
        var connection = db.open();
        var sql = connection.createStatement()) {
      verifySavedExperiencePolicy(connection, sql);

      verifyQuestObjectives(db, connection, sql);
      verifyWardrobeReplacementAndEvidence(root, connection, sql);

      verifyMailboxSnapshotAndSkillAtomicity(db, connection, sql);
      verifyLocalControlLock(root);
      verifyWardrobePalettesAndSqlScript(db, sql);
      verifyCombatReservationAndDailyTimer();
      System.out.println(
          "PASS: stored policy read without mutation, quest objective validation and daily timer close");
    } finally {
      try (var entries = Files.walk(root)) {
        for (var path : entries.sorted(Comparator.reverseOrder()).toList()) {
          Files.delete(path);
        }
      }
    }
  }

  private static void valueAndCatalogContracts() throws Exception {
    var hp = org.jfzr.data.dao.NpcVitalDao.class.getDeclaredMethod("configuredLife", double.class);
    hp.setAccessible(true);
    if (!hp.invoke(null, 0.25).equals(1L) || !hp.invoke(null, 10.75).equals(10L)) {
      throw new AssertionError("NPC life");
    }

    try {
      hp.invoke(null, 0x1p63);
      throw new AssertionError("out-of-range catalog HP accepted");
    } catch (java.lang.reflect.InvocationTargetException ex) {
      if (!(ex.getCause() instanceof IllegalStateException)) {
        throw ex;
      }
    }
    var pages =
        org.jfzr.feature.FeatureHandler.class.getDeclaredMethod(
            "catalogOffset", int.class, int.class);
    pages.setAccessible(true);
    if (!pages.invoke(null, 0, 200).equals(0)
        || !pages.invoke(null, 17, 200).equals(3200)
        || !pages.invoke(null, Integer.MAX_VALUE, 200).equals(-1)) {
      throw new AssertionError("catalog page boundaries");
    }

    String prev = System.getProperty("jfzr.loginbatch.reply.indices");
    try {
      System.setProperty("jfzr.loginbatch.reply.indices", "1,17,1");
      if (!org.jfzr.config.ServerConfig.load().replyIndices().equals(List.of(1, 17, 1))) {
        throw new AssertionError("ordered replies");
      }

      System.setProperty("jfzr.loginbatch.reply.indices", "1,18");
      try {
        org.jfzr.config.ServerConfig.load().replyIndices();
        throw new AssertionError("bad login configuration accepted");
      } catch (IllegalArgumentException expected) {
      }
    } finally {
      if (prev == null) {
        System.clearProperty("jfzr.loginbatch.reply.indices");
      } else {
        System.setProperty("jfzr.loginbatch.reply.indices", prev);
      }
    }
    verifyCombatFeedbackScheduling();
    System.out.println(
        "PASS: bounded catalog arithmetic and replies; periodic combat feedback release");
  }

  private static void lifecycleContracts() throws Exception {
    var factory = org.jfzr.session.SessionManager.class.getDeclaredConstructor(int.class);
    factory.setAccessible(true);
    var sessions = factory.newInstance(3);
    var channel = new io.netty.channel.embedded.EmbeddedChannel();
    try {
      var users = new ArrayList<org.jfzr.session.Session>();
      for (int i = 0; i < 4; i++) {
        var session =
            new org.jfzr.session.Session("scene-" + i, channel, org.jfzr.session.Stage.GAME);
        sessions.add(session);
        users.add(session);
      }
      try (var threads = java.util.concurrent.Executors.newFixedThreadPool(3)) {
        var assigned = new HashSet<Integer>();
        var result = new ArrayList<java.util.concurrent.Future<Integer>>();
        for (var owner : users.subList(0, 3)) {
          result.add(threads.submit(() -> sessions.sceneSerial(owner)));
        }

        for (var future : result) {
          assigned.add(future.get());
        }

        if (!assigned.equals(Set.of(1, 2, 3))) {
          throw new AssertionError("active sessions require unique serials");
        }
      }
      int live = users.get(1).playerSerial();
      if (sessions.sceneSerial(users.get(1)) != live) {
        throw new AssertionError("active serial changed");
      }

      try {
        sessions.sceneSerial(users.get(3));
        throw new AssertionError("full namespace was reused");
      } catch (IllegalStateException expected) {
      }
      sessions.remove(users.get(1));
      if (sessions.sceneSerial(users.get(3)) != live) {
        throw new AssertionError("released serial not reusable after wrap");
      }

    } finally {
      channel.finishAndReleaseAll();
    }
    var after =
        org.jfzr.game.QuestSync.class.getDeclaredMethod(
            "afterCommit", String.class, String.class, Runnable.class);
    after.setAccessible(true);
    var notifications = new ArrayList<String>();
    after.invoke(
        null,
        "fixture",
        "reward",
        (Runnable)
            () -> {
              notifications.add("first");
              throw new IllegalStateException("test observer");
            });
    after.invoke(null, "fixture", "snapshot", (Runnable) () -> notifications.add("snapshot"));
    if (!notifications.equals(List.of("first", "snapshot"))) {
      throw new AssertionError("post-commit notifications retried or suppressed");
    }

    System.out.println(
        "PASS: concurrent live scene leases, wrap and safe reuse; committed quest notification isolation");
  }

  private static void verifyCheckoutWriteReceipts(Path root, String fault) throws Exception {
    try (var db = new org.jfzr.data.Database(root.resolve("isolated-checkout.sqlite").toString())) {
      createCommerceFixtures(db);
      var dao = new org.jfzr.feature.FeatureDb(db);
      var service = new org.jfzr.feature.FeatureService(dao);
      String trigger = switch (fault) {
        case "wallet" -> "AFTER UPDATE OF cash_point ON account BEGIN UPDATE account SET cash_point=8 WHERE id=NEW.id; END";
        case "storage-delete" -> "AFTER INSERT ON character_cash_storage BEGIN DELETE FROM character_cash_storage WHERE rowid=NEW.rowid; END";
        case "storage-fields" -> "AFTER INSERT ON character_cash_storage BEGIN UPDATE character_cash_storage SET stack_count=2 WHERE rowid=NEW.rowid; END";
        case "receipt" -> "AFTER INSERT ON cash_purchase_log BEGIN UPDATE cash_purchase_log SET cash_point_after=-1 WHERE rowid=NEW.rowid; END";
        case "expiry" -> "AFTER INSERT ON account_vip BEGIN UPDATE account_vip SET membership_expire='2000-01-01 00:00:00' WHERE account_id=NEW.account_id; END";
        default -> throw new IllegalArgumentException(fault);
      };
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DROP TRIGGER fixture_disk_error");
        sql.execute("CREATE TRIGGER fixture_bad_receipt " + trigger);
      }
      boolean membership = fault.equals("expiry");
      String product = membership ? "month" : "gear";
      try {
        service.purchase(1, 7, product);
        throw new AssertionError("Unexpected successful checkout after a bad saved value: " + fault);
      } catch (IllegalStateException expected) {
        if (!(expected.getCause() instanceof java.sql.SQLException)) {
          throw expected;
        }
      }
      if (dao.cashPoint(1) != 12 || ledgerValue(db, "SELECT COUNT(*) FROM cash_purchase_log") != 0
          || ledgerValue(db, "SELECT COUNT(*) FROM character_cash_storage") != 0
          || ledgerValue(db, "SELECT COUNT(*) FROM account_vip") != 0) {
        throw new AssertionError("Failed checkout did not roll back atomically: " + fault);
      }
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DROP TRIGGER fixture_bad_receipt");
      }
      int remaining = membership ? 8 : 9;
      if (!service.purchase(1, 7, product).ok() || dao.cashPoint(1) != remaining
          || ledgerValue(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE cash_point_after=" + remaining) != 1
          || ledgerValue(db, "SELECT COUNT(*) FROM character_cash_storage") != (membership ? 0 : 1)
          || ledgerValue(db, "SELECT COUNT(*) FROM account_vip") != (membership ? 1 : 0)) {
        throw new AssertionError("Clean retry did not write the exact transaction");
      }
      System.out.println("PASS: checkout ordinary rollback and exact retry: " + fault);
    }
  }

  private static void combatPowerWriteFault(Path directory, String fault) throws Exception {
    Path root = Files.createDirectories(directory.resolve("Common/Script/Formula"));
    Files.writeString(root.resolve("RequiredValueTable.lua"),
        "CriticalRating_BaseProbability=0.05;\nCriticalRating_DeltaPerValueDiff=1;\n"
            + "CriticalRating_Min=0;\nCriticalRating_Max=1;\n"
            + "RequiredCriticalRatingList[1]=100;\nRequiredCriticalRatingList[2]=200;\n");
    try (var db = new org.jfzr.data.Database(directory.resolve("power.sqlite").toString())) {
      org.jfzr.data.StageCombatPowerMigration.apply(db, directory.toString());
      preparePowerFault(db, fault);
      if (!fault.equals("repair")) {
        expectPowerWriteFailure(db, directory, fault);
      }
      org.jfzr.data.StageCombatPowerMigration.apply(db, directory.toString());
      org.jfzr.data.StageCombatPowerMigration.apply(db, directory.toString());
      if (ledgerValue(db, "SELECT count(*) FROM stage_combat_power_critical_requirement") != 2
          || ledgerValue(db, "SELECT count(*) FROM stage_combat_power_setting") != 9
          || ledgerValue(db, "SELECT value FROM stage_combat_power_setting WHERE key='percent'") != 99
          || ledgerValue(db, "SELECT count(*) FROM stage_combat_power_import_state") != 1) {
        throw new AssertionError("Combat power recovery did not restore exact rule keys: " + fault);
      }
      System.out.println("PASS combat power ordinary recovery and preserved local values: " + fault);
    }
  }

  private static void preparePowerFault(org.jfzr.data.Database db, String fault) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("UPDATE stage_combat_power_setting SET value=99 WHERE key='percent'");
      if (fault.equals("repair")) {
        sql.execute("DROP TABLE stage_combat_power_critical_requirement");
        return;
      }
      sql.execute("DELETE FROM stage_combat_power_import_state");
      String table = switch (fault) {
        case "setting" -> "stage_combat_power_setting";
        case "level" -> "stage_combat_power_critical_requirement";
        case "marker" -> "stage_combat_power_import_state";
        default -> throw new IllegalArgumentException(fault);
      };
      if (fault.equals("setting")) {
        sql.execute("DELETE FROM stage_combat_power_setting WHERE key='critical_Min'");
      } else if (fault.equals("level")) {
        sql.execute("DELETE FROM stage_combat_power_critical_requirement WHERE level=2");
      }
      sql.execute("CREATE TRIGGER fixture_power BEFORE INSERT ON " + table
          + " BEGIN SELECT RAISE(IGNORE); END");
    }
  }

  private static void expectPowerWriteFailure(org.jfzr.data.Database db, Path root, String fault)
      throws Exception {
    try {
      org.jfzr.data.StageCombatPowerMigration.apply(db, root.toString());
      throw new AssertionError("Incomplete combat power import reported success: " + fault);
    } catch (IllegalStateException expected) {
      if (!(expected.getCause() instanceof java.sql.SQLException)) {
        throw expected;
      }
    }
    if (ledgerValue(db, "SELECT count(*) FROM stage_combat_power_import_state") != 0) {
      throw new AssertionError("Failed combat power import wrote its marker");
    }
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("DROP TRIGGER fixture_power");
    }
  }

  private static void capacityMappingFault(Path directory, String fault) throws Exception {
    try (var db = new org.jfzr.data.Database(directory.resolve("capacity.sqlite").toString())) {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("CREATE TABLE InventoryExpandInfo(OidProduct INTEGER,ExpandLevel TEXT,CashInventoryNumber TEXT,src_file TEXT)");
        sql.execute("CREATE TABLE direct_purchase_product(oid_product INTEGER,discount_price INTEGER,price INTEGER,product_type INTEGER,is_cash_usable INTEGER,enabled INTEGER)");
        sql.execute("INSERT INTO InventoryExpandInfo VALUES(700,'1','0','DirectPurchaseProductInfo.xml')");
        sql.execute("INSERT INTO direct_purchase_product VALUES(700,8,12,4,1,1)");
      }
      org.jfzr.data.InventoryCapacityMigration.apply(db);
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DELETE FROM inventory_expansion_product");
        String trigger = switch (fault) {
          case "ignored" -> "BEFORE INSERT ON inventory_expansion_product BEGIN SELECT RAISE(IGNORE); END";
          case "rewritten" -> "AFTER INSERT ON inventory_expansion_product BEGIN UPDATE inventory_expansion_product SET price_point=1 WHERE expand_level=NEW.expand_level; END";
          default -> throw new IllegalArgumentException(fault);
        };
        sql.execute("CREATE TRIGGER fixture_capacity " + trigger);
      }
      expectCapacityWriteFailure(db, fault);
      if (ledgerValue(db, "SELECT count(*) FROM inventory_expansion_product") != 0) {
        throw new AssertionError("Failed expansion mapping persisted a wrong product");
      }
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DROP TRIGGER fixture_capacity");
      }
      org.jfzr.data.InventoryCapacityMigration.apply(db);
      org.jfzr.data.InventoryCapacityMigration.apply(db);
      if (ledgerValue(db, "SELECT count(*) FROM inventory_expansion_product WHERE expand_level=1 AND oid_product=700 AND price_point=8 AND product_type=4") != 1) {
        throw new AssertionError("Expansion mapping did not preserve the configured discounted product");
      }
      System.out.println("PASS ordinary capacity mapping rollback and retry: " + fault);
    }
  }

  private static void expectCapacityWriteFailure(org.jfzr.data.Database db, String fault)
      throws Exception {
    try {
      org.jfzr.data.InventoryCapacityMigration.apply(db);
      throw new AssertionError("Incomplete expansion mapping reported success: " + fault);
    } catch (IllegalStateException expected) {
      if (!(expected.getCause() instanceof java.sql.SQLException)) {
        throw expected;
      }
    }
  }

  private static void actorDefaultsFault(Path directory, String fault) throws Exception {
    Path sourceDirectory = Files.createDirectories(directory.resolve("Common/Database"));
    Path source = sourceDirectory.resolve("Actor.xml");
    String xml = """
        <?xml version="1.0" encoding="UTF-16"?>
        <db><item type="Apple::Sdb::ClassInfo"><Id value="Fighter"/>
        <DefaultStatus type="associative_array">
          <item type="pair"><key value="Hp"/><value value="25"/></item>
          <item type="pair"><key value="SkillRate"/><value value="1.0"/></item>
        </DefaultStatus></item></db>
        """;
    Files.writeString(source, xml, java.nio.charset.StandardCharsets.UTF_16);
    try (var db = new org.jfzr.data.Database(directory.resolve("actor.sqlite").toString())) {
      installActorDefaultsFixture(db, directory);
      prepareActorDefaultsFault(db, fault);
      expectActorDefaultsFailure(db, directory, fault);
      if (ledgerValue(db, "SELECT count(*) FROM class_actor_status_default") != 1
          || ledgerValue(db, "SELECT count(*) FROM class_actor_status_source") != 0) {
        throw new AssertionError("Class actor failed import was not rolled back: " + fault);
      }
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DROP TRIGGER fixture_actor");
      }
      org.jfzr.data.ClassActorStatusMigration.apply(db, directory.toString());
      org.jfzr.data.ClassActorStatusMigration.apply(db, directory.toString());
      verifyActorDefaults(db, source, fault);
    }
  }

  private static void installActorDefaultsFixture(org.jfzr.data.Database db, Path directory)
      throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE ClassInfo(src_file TEXT)");
      sql.execute("INSERT INTO ClassInfo VALUES('Actor.xml')");
      sql.execute("CREATE TABLE role_protocol_status_type(status_key TEXT PRIMARY KEY,status_type TEXT)");
      sql.execute("INSERT INTO role_protocol_status_type VALUES('Hp','Int')");
    }
    org.jfzr.data.ClassActorStatusMigration.apply(db, directory.toString());
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("UPDATE class_actor_status_default SET value='99' WHERE status_key='Hp'");
      sql.execute("DELETE FROM class_actor_status_default WHERE status_key='SkillRate'");
      sql.execute("DELETE FROM class_actor_status_source");
    }
  }

  private static void prepareActorDefaultsFault(org.jfzr.data.Database db, String fault)
      throws Exception {
    String action = switch (fault) {
      case "default-ignored" -> "BEFORE INSERT ON class_actor_status_default "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "default-rewritten" -> "AFTER INSERT ON class_actor_status_default "
          + "BEGIN UPDATE class_actor_status_default SET value='bad' "
          + "WHERE class_id=NEW.class_id AND status_key=NEW.status_key; END";
      case "digest-ignored" -> "BEFORE INSERT ON class_actor_status_source "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "digest-rewritten" -> "AFTER INSERT ON class_actor_status_source "
          + "BEGIN UPDATE class_actor_status_source SET sha256='bad' WHERE source_file=NEW.source_file; END";
      default -> throw new IllegalArgumentException(fault);
    };
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TRIGGER fixture_actor " + action);
    }
  }

  private static void expectActorDefaultsFailure(
      org.jfzr.data.Database db, Path directory, String fault) throws Exception {
    try {
      org.jfzr.data.ClassActorStatusMigration.apply(db, directory.toString());
      throw new AssertionError("Incomplete actor defaults import reported success: " + fault);
    } catch (IllegalStateException failure) {
      if (!(failure.getCause() instanceof java.sql.SQLException)) {
        throw failure;
      }
    }
  }

  private static void verifyActorDefaults(org.jfzr.data.Database db, Path source, String fault)
      throws Exception {
    if (ledgerValue(db, "SELECT count(*) FROM class_actor_status_default WHERE "
        + "status_key='Hp' AND status_type='Int' AND value='99'") != 1
        || ledgerValue(db, "SELECT count(*) FROM class_actor_status_default WHERE "
        + "status_key='SkillRate' AND status_type='String' AND value='1.0'") != 1
        || ledgerValue(db, "SELECT count(*) FROM class_actor_status_default") != 2) {
      throw new AssertionError("Class actor defaults lost an original or local value");
    }
    String expected = java.util.HexFormat.of().formatHex(java.security.MessageDigest
        .getInstance("SHA-256").digest(Files.readAllBytes(source)));
    try (var connection = db.open();
        var sql = connection.createStatement();
        var rows = sql.executeQuery("SELECT sha256 FROM class_actor_status_source")) {
      if (!rows.next() || !expected.equals(rows.getString(1)) || rows.next()) {
        throw new AssertionError("Class actor source fingerprint differs");
      }
    }
    System.out.println("PASS actor defaults exact snapshot and rollback: " + fault);
  }

  private static void missingClassDefaultsTable(Path directory) throws Exception {
    Path root = Files.createDirectories(directory.resolve("Common/Database"));
    Files.writeString(root.resolve("Actor.xml"), """
        <db><item type="Apple::Sdb::ClassInfo"><Id value="Fighter"/>
        <DefaultStatus type="associative_array">
          <item type="pair"><key value="Hp"/><value value="25"/></item>
          <item type="pair"><key value="SkillRate"/><value value="1.0"/></item>
        </DefaultStatus></item></db>
        """);
    try (var db = new org.jfzr.data.Database(directory.resolve("actor-recovery.sqlite").toString())) {
      installActorDefaultsFixture(db, directory);
      org.jfzr.data.ClassActorStatusMigration.apply(db, directory.toString());
      try (var connection = db.open(); var statement = connection.createStatement()) {
        statement.execute("DROP TABLE class_actor_status_default");
      }
      org.jfzr.data.ClassActorStatusMigration.apply(db, directory.toString());
      org.jfzr.data.ClassActorStatusMigration.apply(db, directory.toString());
      if (ledgerValue(db, "SELECT count(*) FROM class_actor_status_default") != 2
          || ledgerValue(db, "SELECT count(*) FROM class_actor_status_default WHERE "
              + "status_key='Hp' AND value='25' AND status_type='Int'") != 1
          || ledgerValue(db, "SELECT count(*) FROM class_actor_status_source") != 1) {
        throw new AssertionError("Marked but absent actor defaults table was not restored");
      }
      System.out.println("PASS missing class defaults table restored from exact authored sources");
    }
  }

  public static void main(String[] args) throws Exception {
    if (args[0].equals("--actor-default-missing-table")) {
      missingClassDefaultsTable(Path.of(args[1]));
      return;
    }
    if (args[0].equals("--actor-default-write-receipts")) {
      actorDefaultsFault(Path.of(args[1]), args[2]);
      return;
    }
    if (args[0].equals("--combat-power-write-receipts")) {
      combatPowerWriteFault(Path.of(args[1]), args[2]);
      return;
    }
    if (args[0].equals("--capacity-mapping-write-receipts")) {
      capacityMappingFault(Path.of(args[1]), args[2]);
      return;
    }
    if (args[0].equals("--checkout-write-receipts")) {
      verifyCheckoutWriteReceipts(Path.of(args[1]), args[2]);
      return;
    }
    if (args[0].equals("--checkout-original")) {
      auditCommerce(Path.of(args[1]));
      return;
    }
    if (args[0].equals("--world-boss-query-errors")) {
      worldBossQueryErrors(args[1]);
      return;
    }
    if (args[0].equals("--character-creation")) {
      Path dir = Path.of(args[1]);
      Files.createDirectories(dir);
      auditCharacterCreation(dir);
      return;
    }
    verifyOpcodeRegistry();

    lifecycleContracts();
    valueAndCatalogContracts();
    savedPolicyContracts();
    exactNpcXmlOwner(args[0]);
    for (double hp : new double[] {0, 0.55, 0.85, 1, 1.75, 42}) {
      byte[] published = org.jfzr.protocol.CombatHandler.buildChangeHpResult(7, hp, true, true, 3);
      long value =
          java.nio.ByteBuffer.wrap(published).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong(4);
      if (value != (hp > 0 ? Math.max(1L, (long) hp) : 0L)) {
        throw new AssertionError("living fractional HP published as dead");
      }
    }
    System.out.println("PASS: only zero authoritative HP is encoded as dead in integer HP frames");
    auditLootBounds();
    auditMigrationRegression(Path.of(args[0]));
    int parsed = verifyLuaAndNestedValues(args[0]);

    verifyOwnedFrameCryptor();

    verifyTransferAndRoomIsolation();

    verifyRunScoreAndBalance(args[0]);
    verifyConcurrentSchemas();
    WhoAreYou.selfCheck();
    WorldStatusPush.selfCheck();
    verifyTutorialWire();
    System.out.println(
        "PASS: Lua quoting/comments ("
            + parsed
            + " real formula scripts), nested scalar update, Sbox, handshake, "
            + "WorldInfo and 0xD04F tutorial vectors");
  }

  private static int exerciseEnhancementGuarantee(org.jfzr.balance.EnhanceService svc, String mat)
      throws Exception {
    int tries = 0;
    long gold = 1000000;
    for (; tries < 12; ) {
      var attempt = svc.apply(1, 0, 0, 1, mat);
      tries++;
      if (attempt.item() != 101
          || attempt.fee() != 1285
          || attempt.gold() != gold - attempt.fee()
          || attempt.materialTab() != 3
          || attempt.materialSlot() != 1) {
        throw new AssertionError("identity, currency or material");
      }

      gold = attempt.gold();
      if (attempt.improved()) {
        if (attempt.level() != 16 || attempt.losses() != 0 || tries != 8) {
          throw new AssertionError("deterministic +15 guarantee");
        }

        break;
      }
      if (attempt.level() != 15 || attempt.losses() != tries) {
        throw new AssertionError("a failure destroyed, demoted, or reset the item");
      }
    }
    if (tries != 8) {
      throw new AssertionError("worst-case guarantee missing");
    }
    return tries;
  }

  private static void verifyEnhancementRollback(
      org.jfzr.data.Database db, org.jfzr.balance.EnhanceService svc, String mat, int tries)
      throws Exception {
    try (var currentConnection = db.open();
        var currentStatement = currentConnection.createStatement()) {
      try (var row =
          currentStatement.executeQuery(
              "SELECT stack_count FROM character_inventory WHERE id=102 AND character_id=1")) {
        if (!row.next() || row.getInt(1) != 20 - tries) {
          throw new AssertionError("material debited incorrectly");
        }
      }
      currentStatement.execute("UPDATE game_character SET gold=0 WHERE id=1");
    }
    boolean refused = false;
    try {
      svc.apply(1, 0, 0, 1, mat);
    } catch (IllegalArgumentException expected) {
      refused = true;
    }
    if (!refused) {
      throw new AssertionError("unfunded enhancement was accepted");
    }

    try (var localConnection = db.open();
        var localStatement = localConnection.createStatement();
        var row =
            localStatement.executeQuery(
                "SELECT gear.enhance_level,m.stack_count,ch.gold,b.misses FROM "
                    + "character_inventory gear JOIN character_inventory m ON m.id=102 JOIN "
                    + "game_character ch ON ch.id=gear.character_id JOIN "
                    + "solo_enhance_blessing b ON b.instance_id=gear.id WHERE gear.id=101")) {
      if (!row.next()
          || row.getInt(1) != 16
          || row.getInt(2) != 12
          || row.getLong(3) != 0
          || row.getInt(4) != 0) {
        throw new AssertionError("rejected operation was not atomic");
      }
    }
  }

  private static void verifyInventoryRewrite() throws Exception {
    // 1. InventoryItemMetadataSync + EquipmentCodec: invalid persisted grade preserves original
    // grade (no NPE)
    //    AND positive enhanceLevel is preserved in rewritten 0xED8C packet.
    Map<String, Object> itemMap =
        org.jfzr.protocol.NativeItemCodec.basic(
            org.jfzr.protocol.ItemHash.of("TEST_SWORD"),
            42L,
            1,
            "RARE",
            90.0f,
            100.0f,
            Map.of("AttackPower", 50.0f),
            0L,
            0L);
    byte[] packetBody =
        org.jfzr.protocol.ActorInventoryNativeCodec.encode(
            60812,
            Map.of(
                "TabIndex",
                0L,
                "ItemInfo",
                itemMap,
                "SlotIndex",
                1L,
                "DeltaStackCount",
                0L,
                "ChangeReason",
                0L,
                "OldItemId",
                ""));
    var invalidGradeMeta =
        new org.jfzr.data.dao.EquipmentDao.InventoryMetadata(
            "X".repeat(70), 65.5f, Map.of("AttackPower", 88.0f), 12);
    byte[] patched =
        org.jfzr.protocol.InventoryItemMetadataSync.applyMetadata(packetBody, invalidGradeMeta);
    var view = org.jfzr.protocol.EquipmentCodec.readInventoryItem(patched);
    if (!"RARE".equals(view.grade())
        || Math.abs(view.durability() - 65.5f) > 0.001f
        || org.jfzr.protocol.EquipmentCodec.itemEnhanceLevel(patched, 6) != 12) {
      throw new AssertionError(
          "InventoryItemMetadataSync failed null-grade fallback or enhanceLevel preservation");
    }
    var nulGradeMeta =
        new org.jfzr.data.dao.EquipmentDao.InventoryMetadata(
            "BAD\u0000GRADE", 70.0f, Map.of("AttackPower", 90.0f), 7);
    byte[] patchedNul =
        org.jfzr.protocol.InventoryItemMetadataSync.applyMetadata(packetBody, nulGradeMeta);
    if (!"RARE".equals(org.jfzr.protocol.EquipmentCodec.readInventoryItem(patchedNul).grade())
        || org.jfzr.protocol.EquipmentCodec.itemEnhanceLevel(patchedNul, 6) != 7) {
      throw new AssertionError("InventoryItemMetadataSync failed NUL-grade fallback");
    }
  }

  private static void verifyInventoryLockOrder(Path dir) throws Exception {
    // 2. EquipmentDao.inventoryMetadata(Connection, ...) must NOT acquire EquipmentDao monitor
    //    (prevents AB-BA deadlock when called inside SQLite BEGIN IMMEDIATE by RebuyWire /
    // BuyBackSync).
    try (var lockDb = new org.jfzr.data.Database(dir.resolve("dao-lock-order.sqlite").toString())) {
      lockDb.applySchema();
      try (var initConn = lockDb.open();
          var st = initConn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,"
                + " character_id INTEGER, tab INTEGER, item_id TEXT, grade TEXT, "
                + "durability REAL, equipped INTEGER, enhance_level INTEGER)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id "
                + "TEXT, ItemLevel INTEGER, EquipInfo_EquipPart TEXT, src_file TEXT, "
                + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      }
      var dao = new org.jfzr.data.dao.EquipmentDao(lockDb);
      var locked = new java.util.concurrent.CountDownLatch(1);
      var release = new java.util.concurrent.CountDownLatch(1);
      Thread holder =
          new Thread(
              () -> {
                synchronized (dao) {
                  locked.countDown();
                  try {
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                  } catch (InterruptedException ignored) {
                  }
                }
              },
              "dao-monitor-holder");
      holder.start();
      if (!locked.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
        throw new AssertionError("monitor holder did not start");
      }

      var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
      try {
        var future =
            pool.submit(
                () -> {
                  try (var connection = lockDb.open();
                      var tx = new org.jfzr.feature.WriteTxn(connection)) {
                    var meta = dao.inventoryMetadata(connection, 1L, 999L, 0, 12345);
                    tx.commit();
                    return meta == null;
                  }
                });
        if (!Boolean.TRUE.equals(future.get(2, java.util.concurrent.TimeUnit.SECONDS))) {
          throw new AssertionError("unexpected metadata row in empty fixture");
        }
      } finally {
        release.countDown();
        pool.shutdownNow();
        holder.join(2000);
      }
    }
  }

  private static void verifyOverlayLuaPricing(Path dir) throws Exception {
    // 3. SalvageFormulas supports solo overlay Lua syntax (table literals, local function,
    // tonumber, tostring).
    Path overlayRoot = Files.createDirectory(dir.resolve("overlay-lua-pricing"));
    Path overlayFormulas = Files.createDirectories(overlayRoot.resolve("Common/Script/Formula"));
    Files.writeString(
        overlayFormulas.resolve("PriceTable.lua"),
        "ItemPriceRateByGrade = {}; EquipmentPrice = {}; CommonItemPrice = {};\n"
            + "ItemPriceRateByGrade[\"LOW\"] = 1; ItemPriceRateByGrade[\"RARE\"] = 2;"
            + " ItemPriceRateByGrade[\"LEGENDARY\"] = 2.5;\n"
            + "EquipmentPrice[65] = 1000; CommonItemPrice[1] = 5; CommonItemPrice[65] = 300;\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        overlayFormulas.resolve("GetPrice.lua"),
        "local grades={MIDDLE=2,HIGH=3,RARE=4,LEGENDARY=5}\n"
            + "local categories={COMMON=1,EQUIPMENT=2}\n"
            + "function GetSellPrice(itemLevel,itemGrade,priceCategory)\n"
            + "  local level=math.max(1,math.min(150,math.floor(tonumber(itemLevel) or 1)))\n"
            + "  return level*(grades[string.upper(tostring(itemGrade or \"\"))] or "
            + "1)*(categories[string.upper(tostring(priceCategory or \"\"))] or 0)\n"
            + "end\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        overlayFormulas.resolve("GetDisassembleFee.lua"),
        "local function has(id, fragment) return string.find(id, fragment) ~= nil end\n"
            + "local function tier(id, a) if has(id, \"_1\") then return a end end\n"
            + "function GetDisassembleFee(id, level, grade)\n"
            + "  local u = tier(id, 10)\n"
            + "  if u then return math.floor(CommonItemPrice[1]) * u end\n"
            + "  return math.max(1, math.floor(EquipmentPrice[level] * 0.3))\n"
            + "end\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        overlayFormulas.resolve("GetDisassembleOutputId.lua"),
        "function GetDisassembleOutputId(id, level, grade, tab, part) return \"Shard_\" .. grade end\n",
        StandardCharsets.UTF_8);
    var parsedOverlay = new org.jfzr.economy.SalvageFormulas(overlayRoot);
    if (parsedOverlay.equipmentPrice(15, "RARE") != 120.0
        || parsedOverlay.equipmentPrice(10, "LOW") != 20.0) {
      throw new AssertionError("overlay GetSellPrice evaluation mismatch");
    }
    var q1 =
        parsedOverlay.quote(
            "Box_1", 65, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", new java.util.Random(1));
    var q2 =
        parsedOverlay.quote(
            "Sword", 65, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", new java.util.Random(1));
    if (q1.fee() != 50 || q2.fee() != 300 || !"Shard_RARE".equals(q1.outputKey())) {
      throw new AssertionError("overlay GetDisassembleFee evaluation mismatch: " + q1 + " / " + q2);
    }
  }

  private static void verifySdbImport(
      org.jfzr.data.Database db, java.sql.Statement statement, Path catalog, Path xml, String item)
      throws Exception {
    statement.execute(
        "CREATE TABLE Sample(row_id INTEGER PRIMARY KEY,src_file,_parent_type,_parent_row_id,_ordinal,Id)");
    statement.execute(
        "INSERT INTO Sample VALUES(1,'elsewhere.xml','Game::Parent','9','0','original')");
    var importer = new org.jfzr.data.sdb.SdbImporter(db);
    importer.importAll(catalog);
    importer.importAll(catalog);
    try (var currentRows = statement.executeQuery("SELECT count(*),max(NewField) FROM Sample")) {
      if (!currentRows.next()
          || currentRows.getInt(1) != 2
          || !"7".equals(currentRows.getString(2))) {
        throw new AssertionError("catalog idempotence/columns");
      }
    }
    Files.writeString(xml, item.replace("one", "updated"));
    try {
      importer.importAll(catalog);
      throw new AssertionError("changed input must not silently renumber static rows");
    } catch (IllegalStateException expected) {
      if (expected.getCause() == null) {
        throw expected;
      }
    }
    Files.writeString(xml, item);
    Files.writeString(catalog.resolve("two.xml"), item.substring(0, item.length() - 5));
    try {
      importer.importAll(catalog);
      throw new AssertionError("invalid source must not be published as successful");
    } catch (IllegalStateException expected) {
      if (expected.getCause() == null) {
        throw expected;
      }
    }
    try (var localRows = statement.executeQuery("SELECT count(*) FROM Sample")) {
      if (!localRows.next() || localRows.getInt(1) != 2) {
        throw new AssertionError("partial import");
      }
    }
    Files.delete(catalog.resolve("two.xml"));
    Files.writeString(
        catalog.resolve("fields.xml"),
        "<root><item type='Game::Extra'><Name-X value='first'/>"
            + "<Name_X value='second'/><Alias value='a'/></item><item "
            + "type='Game::extra'><alias value='b'/></item></root>");
    String mixed =
        "<?xml version='1.0' encoding='utf-8'?><root><item type='Game::MixedBOM'><Id value='read'/></item></root>";
    byte[] encoded = ("\ufeff" + mixed).getBytes(StandardCharsets.UTF_16LE);
    Files.write(catalog.resolve("mixed.xml"), encoded);
    importer.importAll(catalog);
    importer.importAll(catalog);
    try (var rows2 =
        statement.executeQuery("SELECT Name_X,Name_X_2,Alias,alias_2 FROM Extra ORDER BY row_id")) {
      if (!rows2.next()
          || !"first".equals(rows2.getString(1))
          || !"second".equals(rows2.getString(2))
          || !"a".equals(rows2.getString(3))
          || !rows2.next()
          || !"b".equals(rows2.getString(4))
          || rows2.next()) {
        throw new AssertionError("mapped source fields lost or merged");
      }
    }
  }

  private static void verifySdbParentLinks(
      org.jfzr.data.sdb.RelationBuilder links, java.sql.Statement statement) throws Exception {
    Method refresh = links.getClass().getDeclaredMethod("buildParentTable", int[].class);
    refresh.setAccessible(true);
    refresh.invoke(links, new int[2]);
    statement.execute("UPDATE Sample SET _parent_table='curated' WHERE Id='original'");
    statement.execute(
        "INSERT INTO Sample(src_file,_parent_type,_parent_row_id,Id) "
            + "VALUES('another.xml','Game::Parent','9','new')");
    refresh.invoke(links, new int[2]);
    try (var rows3 =
        statement.executeQuery(
            "SELECT Id,_parent_table FROM Sample WHERE Id IN ('original','new') ORDER BY Id")) {
      if (!rows3.next()
          || !"Parent".equals(rows3.getString(2))
          || !rows3.next()
          || !"curated".equals(rows3.getString(2))) {
        throw new AssertionError("incremental parent mappings");
      }
    }
  }

  private static void verifySdbDdl(
      org.jfzr.data.sdb.RelationBuilder links,
      java.sql.Connection connection,
      java.sql.Statement statement)
      throws Exception {
    Method view =
        links
            .getClass()
            .getDeclaredMethod(
                "replaceView", java.sql.Connection.class, String.class, String.class);
    view.setAccessible(true);
    view.invoke(null, connection, "local_view", "CREATE VIEW local_view AS SELECT 7 AS x");
    try {
      view.invoke(null, connection, "local_view", "CREATE VIEW local_view AS");
      throw new AssertionError("invalid view");
    } catch (java.lang.reflect.InvocationTargetException invocationTargetException) {
      if (!(invocationTargetException.getCause() instanceof java.sql.SQLException)) {
        throw invocationTargetException;
      }
    }
    try (var rows4 = statement.executeQuery("SELECT x FROM local_view")) {
      if (!rows4.next() || rows4.getInt(1) != 7) {
        throw new AssertionError("previous working view lost");
      }
    }
    var alter =
        org.jfzr.data.GameplayMigration.class.getDeclaredMethod(
            "ensureTextColumn", java.sql.Connection.class, String.class, String.class);
    alter.setAccessible(true);
    alter.invoke(null, connection, "Sample", "new_col");
    alter.invoke(null, connection, "Sample", "new_col");
    try {
      alter.invoke(null, connection, "missing_table", "new_col");
      throw new AssertionError("missing table hidden");
    } catch (java.lang.reflect.InvocationTargetException currentInvocationTargetException) {
      if (!(currentInvocationTargetException.getCause() instanceof java.sql.SQLException)) {
        throw currentInvocationTargetException;
      }
    }
  }

  private static void createStageCatalog(org.jfzr.data.Database db) throws Exception {
    try (var connection = db.open();
        var stmt = connection.createStatement()) {
      for (String ddl :
          List.of(
              "game_character(id,level,class_id)",
              "ClassInfo(row_id,Id,ClassType)",
              "stage_default_license(class_code,stage_id,difficulty,source)",
              "gameplay_setting(key,value)",
              "StageInfo(row_id,Id,StageType,MinimumLevelToGetLicense,OpenAllDifficultiesByLevelUp)",
              "stage_difficulty_rule(stage_id,difficulty)",
              "stage_difficulty_enum(name,wire_value)",
              "quest_stage_license_reward(stage_id,difficulty,quest_id,event)",
              "character_quest_history(character_id,quest_id)",
              "character_quest(character_id,quest_id,state)",
              "character_stage_license(character_id,stage_id,difficulty,oid,license_type,source,PRIMARY"
                  + " KEY(character_id,stage_id,difficulty))")) {
        stmt.execute("CREATE TABLE " + ddl);
      }
      stmt.execute("INSERT INTO game_character VALUES(101,1,1),(102,75,1)");
      stmt.execute("INSERT INTO ClassInfo VALUES(1,'fixture',1)");
      stmt.execute("INSERT INTO gameplay_setting VALUES('stage_license.level_unlock','true')");
      stmt.execute(
          "INSERT INTO StageInfo VALUES(1,'all','STAGE','75','true'),(2,'first','STAGE','75',NULL)");
      stmt.execute("INSERT INTO stage_difficulty_enum VALUES('NORMAL',0),('HARD',1),('EXPERT',2)");
      stmt.execute(
          "INSERT INTO stage_difficulty_rule SELECT Id,name FROM StageInfo CROSS JOIN stage_difficulty_enum");
    }
  }

  private static void refreshStageLicensesConcurrently(org.jfzr.data.dao.StageLicenseDao dao)
      throws Exception {
    var queue = java.util.concurrent.Executors.newFixedThreadPool(4);
    var barrier = new java.util.concurrent.CyclicBarrier(4);
    try {
      var futures = new ArrayList<java.util.concurrent.Future<?>>();
      for (int i = 0; i < 4; i++) {
        futures.add(
            queue.submit(
                () -> {
                  barrier.await();
                  return dao.refresh(102);
                }));
      }

      for (var currentFuture : futures) {
        currentFuture.get(8, java.util.concurrent.TimeUnit.SECONDS);
      }

    } finally {
      queue.shutdownNow();
    }
  }

  private static void verifyZeroQuantityStageReward(org.jfzr.data.Database db) throws Exception {
    var settlement = new org.jfzr.data.dao.StageSettlementDao(db, new java.util.Random(42));
    var value =
        org.jfzr.data.dao.QuestRulesDao.parse(
            "<item><RandomDropInfo><DropCount value='1'/>"
                + "<DropInfos><item><Probability value='1'/><Id value='synthetic'/><DropCount value='(0,0)'/>"
                + "</item></DropInfos></RandomDropInfo></item>");
    var sample =
        settlement
            .getClass()
            .getDeclaredMethod(
                "sample",
                java.sql.Connection.class,
                org.jfzr.data.dao.QuestRulesDao.Value.class,
                String.class,
                int.class,
                String.class,
                String.class,
                int.class,
                long.class);
    sample.setAccessible(true);
    try (var localConnection = db.open()) {
      var reward =
          (org.jfzr.data.dao.StageSettlementDao.Reward)
              sample.invoke(
                  settlement, localConnection, value, "fixture", 1, "NORMAL", "NORMAL", 0, 102L);
      if (!"NONE".equals(reward.kind()) || reward.count() != 0) {
        throw new AssertionError("zero quantity card");
      }
    }
  }

  private static void createCommerceFixtures(org.jfzr.data.Database db) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      for (String sql :
          List.of(
              "CREATE TABLE account(id INTEGER PRIMARY KEY,cash_point INTEGER)",
              "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id "
                  + "INTEGER,revive_stone_daily INTEGER,revive_daily_date TEXT,daily_time "
                  + "TEXT)",
              "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY,item_row_id "
                  + "INTEGER,item_id TEXT,category TEXT,price_point INTEGER,on_shelf "
                  + "INTEGER,purchase_limit INTEGER,memo TEXT)",
              "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,vip_point "
                  + "INTEGER DEFAULT 0,vip_step INTEGER DEFAULT 1,last_daily_grant "
                  + "TEXT,noble_ticket_expire TEXT,membership_expire TEXT,updated_at TEXT)",
              "CREATE TABLE character_cash_storage(character_id INTEGER,item_row_id "
                  + "INTEGER,item_id TEXT,product_id TEXT,status TEXT,tab TEXT,slot_index "
                  + "INTEGER,stack_count INTEGER)",
              "CREATE TABLE character_vip_reward(character_id INTEGER NOT NULL,step INTEGER NOT NULL,"
                  + "PRIMARY KEY(character_id,step))",
              "CREATE TABLE cash_purchase_log(account_id INTEGER,character_id "
                  + "INTEGER,product_id TEXT,price_point INTEGER,cash_point_after "
                  + "INTEGER,result TEXT)",
              "INSERT INTO account VALUES(1,12)",
              "INSERT INTO game_character VALUES(7,1,1,NULL,NULL)",
              "INSERT INTO cash_product "
                  + "VALUES('gear',15,'fixture','GEAR',3,1,1,NULL),('month',0,'fixture','MEMBERSHIP',4,1,0,'30')",
              "CREATE TRIGGER fixture_disk_error BEFORE INSERT ON "
                  + "character_cash_storage BEGIN SELECT RAISE(ABORT,'fixture storage "
                  + "offline'); END")) {
        statement.execute(sql);
      }
    }
    try (var currentConnection = db.open();
        var currentStatement = currentConnection.createStatement()) {
      currentStatement.execute("ALTER TABLE game_character ADD COLUMN level INTEGER DEFAULT 43");
      currentStatement.execute(
          "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Level TEXT,IsStageLevelByPlayer TEXT)");
      currentStatement.execute(
          "INSERT INTO StageInfo VALUES(1,'scaled','30','true'),(2,'fixed','30',NULL)");
      currentStatement.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY,value TEXT)");
    }
    var stages = new org.jfzr.data.dao.StageInfoDao(db);
    if (stages.effectiveStageLevel("scaled", 7) != 43
        || stages.effectiveStageLevel("fixed", 7) != 30
        || stages.optionalSetting("stage.quick_service_npc") != null) {
      throw new AssertionError("incorrect stage source");
    }

    try {
      stages.effectiveStageLevel("scaled", 14);
      throw new AssertionError("Scaled unknown role accepted");
    } catch (IllegalStateException expected) {
      /* missing character must not become a level-0 role */
    }
  }

  private static void verifyConcurrentCheckout(
      org.jfzr.data.Database db,
      org.jfzr.feature.FeatureDb dao,
      org.jfzr.feature.FeatureService service)
      throws Exception {
    try (var workers = java.util.concurrent.Executors.newFixedThreadPool(4)) {
      var gate = new java.util.concurrent.CountDownLatch(1);
      var currentFuture =
          workers.submit(
              () -> {
                gate.await();
                return service.purchase(1, 7, "gear");
              });
      var localFuture =
          workers.submit(
              () -> {
                gate.await();
                return service.purchase(1, 7, "gear");
              });
      gate.countDown();
      if (currentFuture.get().ok() == localFuture.get().ok()
          || dao.cashPoint(1) != 9
          || ledgerValue(db, "SELECT COUNT(*) FROM character_cash_storage") != 1) {
        throw new AssertionError("Exactly one ordinary capped purchase expected");
      }

      var vipGate = new java.util.concurrent.CountDownLatch(1);
      var daily1 =
          workers.submit(
              () -> {
                vipGate.await();
                return service.dailyVip(1);
              });
      var daily2 =
          workers.submit(
              () -> {
                vipGate.await();
                return service.dailyVip(1);
              });
      var month =
          workers.submit(
              () -> {
                vipGate.await();
                return service.purchase(1, 7, "month");
              });
      vipGate.countDown();
      if (daily1.get() == daily2.get()
          || !month.get().ok()
          || dao.cashPoint(1) != 5
          || ledgerValue(db, "SELECT COUNT(*) FROM cash_purchase_log") != 2
          || ledgerValue(
                  db,
                  "SELECT vip_point FROM account_vip WHERE membership_expire IS NOT NULL AND account_id=1")
              != org.jfzr.feature.FeatureConfig.DAILY_VIP_POINT) {
        throw new AssertionError("Daily grant and renewal overlap");
      }
    }
  }

  private static void verifyDailyRevivalRollover(
      org.jfzr.data.Database db, org.jfzr.feature.FeatureDb dao) throws Exception {
    var before = java.time.LocalDateTime.parse("2026-06-15T05:59:59");
    var at = before.plusSeconds(1);
    if (dao.dailyRevival(7, before) != 3) {
      throw new AssertionError("Missing prior business day allotment");
    }

    try (var connection2 = db.open();
        var statement2 = connection2.createStatement()) {
      statement2.execute("UPDATE game_character SET revive_stone_daily=1 WHERE id=7");
    }
    if (dao.dailyRevival(7, before) != 1 || dao.dailyRevival(7, at) != 3) {
      throw new AssertionError("Business day did not roll precisely at 06:00");
    }

    try (var connection3 = db.open();
        var statement3 = connection3.createStatement()) {
      statement3.execute("UPDATE game_character SET revive_stone_daily=2 WHERE id=7");
    }
    if (dao.dailyRevival(7, before) != 2 || dao.dailyRevival(7, at) != 2) {
      throw new AssertionError("Delayed or repeated same-day callback re-granted");
    }
  }

  private static void verifyReviveSpending(
      org.jfzr.data.Database db, org.jfzr.feature.FeatureDb dao) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0");
      sql.execute("UPDATE game_character SET revive_stone_daily=1,revive_stone=1 WHERE id=7");
      sql.execute("CREATE TABLE fixture_revive_spends(role_id INTEGER)");
      sql.execute("CREATE TRIGGER fixture_revive_update AFTER UPDATE OF revive_stone ON game_character "
          + "BEGIN INSERT INTO fixture_revive_spends VALUES(NEW.id); END");
    }
    requireStones(dao.consumeRevive(7), 0, 1);
    requireStones(dao.consumeRevive(7), 0, 0);
    requireStones(dao.consumeRevive(7), 0, 0);
    requireStones(dao.consumeRevive(404), 0, 0);
    int changes = ledgerValue(db, "SELECT COUNT(*) FROM fixture_revive_spends");
    if (changes != 2) {
      throw new AssertionError("Only actually consumed stones may emit writes: " + changes);
    }
    if (dao.refreshDailyRevive(7, 4, "fixture-day") != 4
        || dao.refreshDailyRevive(7, 99, "fixture-day") != 4
        || dao.refreshDailyRevive(7, 55, null) != 4
        || dao.refreshDailyRevive(404, 9, "fixture-day") != 0) {
      throw new AssertionError("Legacy daily grant did not return its own committed role balance");
    }
  }

  private static void requireStones(long[] stones, long daily, long regular) {
    if (!java.util.Arrays.equals(stones, new long[] {daily, regular})) {
      throw new AssertionError("Wrong remaining daily/regular stones: " + java.util.Arrays.toString(stones));
    }
  }

  private static void verifySavedExperiencePolicy(
      java.sql.Connection connection, java.sql.Statement sql) throws Exception {
    sql.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY,value TEXT,source TEXT)");
    if (org.jfzr.launcher.ExperiencePolicy.get(connection) != 3) {
      throw new AssertionError("missing saved default");
    }

    sql.execute(
        "INSERT INTO gameplay_setting VALUES('progression.experience_multiplier','old setting','fixture')");
    if (org.jfzr.launcher.ExperiencePolicy.get(connection) != 3) {
      throw new AssertionError("invalid saved setting stalled normal play");
    }

    try (var currentRows = sql.executeQuery("SELECT value FROM gameplay_setting")) {
      if (!currentRows.next() || !"old setting".equals(currentRows.getString(1))) {
        throw new AssertionError("read rewrote the local setting");
      }
    }
    org.jfzr.launcher.ExperiencePolicy.set(connection, 7);
    if (org.jfzr.launcher.ExperiencePolicy.get(connection) != 7) {
      throw new AssertionError("corrected configuration ignored");
    }
  }

  private static void verifyQuestObjectives(
      org.jfzr.data.Database db, java.sql.Connection connection, java.sql.Statement sql)
      throws Exception {
    db.applySchema();
    sql.execute("INSERT INTO account(id,login) VALUES(1,'fixture')");
    sql.execute(
        "INSERT INTO game_character(id,account_id,slot_index,name) VALUES(1,1,0,'Fixture')");
    sql.execute(
        "INSERT INTO character_quest(character_id,quest_id,state) VALUES(1,'fixture','ACCEPTED')");
    var dao = new org.jfzr.data.dao.QuestDao(db);
    var put =
        Class.forName("org.jfzr.data.dao.QuestObjectiveStore")
            .getDeclaredMethod(
                "insertObjectives",
                org.jfzr.data.dao.QuestDao.class,
                java.sql.Connection.class,
                long.class,
                String.class,
                List.class,
                boolean.class);
    put.setAccessible(true);
    var valid = List.of(new org.jfzr.data.dao.QuestDao.Objective("kills", "a", 3, 3, "stage"));
    put.invoke(null, dao, connection, 1L, "fixture", valid, false);
    put.invoke(null, dao, connection, 1L, "fixture", valid, false);
    try {
      put.invoke(
          null,
          dao,
          connection,
          1L,
          "fixture",
          List.of(new org.jfzr.data.dao.QuestDao.Objective("kills", "b", 0, 0, "stage")),
          false);
      throw new AssertionError("invalid objective silently discarded");
    } catch (java.lang.reflect.InvocationTargetException ex) {
      if (!(ex.getCause() instanceof java.sql.SQLException)) {
        throw ex;
      }
    }
    try (var localRows =
        sql.executeQuery("SELECT count(*),sum(required_count) FROM character_quest_objective")) {
      if (!localRows.next() || localRows.getInt(1) != 1 || localRows.getInt(2) != 3) {
        throw new AssertionError("objective duplicate semantics changed");
      }
    }
  }

  private static void verifyWardrobeReplacementAndEvidence(
      Path root, java.sql.Connection connection, java.sql.Statement sql) throws Exception {
    sql.execute(
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY "
            + "KEY,character_id,slot_index,tab,item_id,item_row_id,stack_count,equipped,item_serial)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id,slot,instance_id)");
    sql.execute("CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER,instance INTEGER)");
    sql.execute(
        "INSERT INTO "
            + "character_inventory(id,character_id,slot_index,tab,item_id,item_row_id,"
            + "stack_count,equipped,item_serial) "
            + "VALUES(11,1,0,0,'fixture-gear',10,1,1,11),(12,1,1,0,'fixture-gear',10,1,0,12)");
    sql.execute("INSERT INTO p3_worn(character_id,instance) VALUES(1,11)");
    var gear =
        Class.forName("org.jfzr.data.dao.EquipmentInstances").getDeclaredMethod(
            "replacementInstance",
            java.sql.Connection.class,
            long.class,
            String.class,
            String.class);
    gear.setAccessible(true);
    if (!gear.invoke(null, connection, 1L, "fixture-gear", "MAIN_WEAPON").equals(12L)) {
      throw new AssertionError("wardrobe-owned instance selected as replacement");
    }

    Path evidence = Files.createDirectory(root.resolve("logs"));
    Files.writeString(evidence.resolve("fixture.log"), "start\ncheck\ndone\n");
    var check =
        org.jfzr.data.ConsumableMigration.class.getDeclaredMethod(
            "adjacentEvidence", Path.class, String.class, String.class, String.class);
    check.setAccessible(true);
    if (!check.invoke(null, evidence, "fixture.log", "check", "done").equals(true)
        || !check.invoke(null, evidence, "fixture.log", "start", "done").equals(false)) {
      throw new AssertionError("adjacent local log evidence changed");
    }
  }

  private static void verifyMailboxSnapshotAndSkillAtomicity(
      org.jfzr.data.Database db, java.sql.Connection connection, java.sql.Statement sql)
      throws Exception {
    sql.execute("UPDATE game_character SET level=3 WHERE id=1");
    var mail = new org.jfzr.economy.MailService(db);
    if (mail.list(1).size() != 1) {
      throw new AssertionError("first milestone not delivered");
    }

    var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
    try (var held = new org.jfzr.feature.WriteTxn(connection)) {
      if (worker.submit(() -> mail.list(1)).get(2, java.util.concurrent.TimeUnit.SECONDS).size()
          != 1) {
        throw new AssertionError("existing mail could not be listed through read-only snapshot");
      }

    } finally {
      worker.shutdownNow();
    }
    sql.execute("CREATE TABLE Skill(row_id INTEGER PRIMARY KEY,Id TEXT,IsCatalapisSkill TEXT)");
    sql.execute("INSERT INTO Skill VALUES(1,'FixtureSkill','false')");
    sql.execute(
        "CREATE TABLE "
            + "character_protocol_skill(character_id,skill_id,catalapis_consume_count,PRIMARY"
            + " KEY(character_id,skill_id))");
    try {
      new org.jfzr.data.dao.SkillInstanceDao(db).value(1, "FixtureSkill", 1);
      throw new AssertionError("missing skill catalog was accepted");
    } catch (IllegalStateException expected) {
    }
    try (var rows2 = sql.executeQuery("SELECT count(*) FROM character_protocol_skill")) {
      if (!rows2.next() || rows2.getInt(1) != 0) {
        throw new AssertionError("partial skill identity was committed");
      }
    }
  }

  private static void verifyLocalControlLock(Path root) throws Exception {
    var local =
        Class.forName("org.jfzr.LocalControl").getDeclaredConstructor(String.class, Runnable.class);
    local.setAccessible(true);
    var state = root.resolve("state.json");
    try (var first = (AutoCloseable) local.newInstance(state.toString(), (Runnable) () -> {})) {
      try {
        local.newInstance(state.toString(), (Runnable) () -> {});
        throw new AssertionError("two owners for one control file");
      } catch (java.lang.reflect.InvocationTargetException ex) {
        if (!(ex.getCause() instanceof java.io.IOException)) {
          throw ex;
        }
      }
      if (!Files.isRegularFile(state)) {
        throw new AssertionError("first owner's control state was lost");
      }
    }
    try (var second = (AutoCloseable) local.newInstance(state.toString(), (Runnable) () -> {})) {
      if (!Files.isRegularFile(state)) {
        throw new AssertionError("control lock not reusable");
      }
    }
    verifyLocalControlAuthAndBackoff(root, local);
  }

  private static void verifyLocalControlAuthAndBackoff(
      Path root, java.lang.reflect.Constructor<?> local) throws Exception {
    var state = root.resolve("auth-state.json");
    var stopped = new java.util.concurrent.CountDownLatch(1);
    try (var control =
        (AutoCloseable) local.newInstance(state.toString(), (Runnable) stopped::countDown)) {
      String json = Files.readString(state, StandardCharsets.UTF_8);
      int port = Integer.parseInt(extractJsonField(json, "\"port\":(\\d+)"));
      String pid = extractJsonField(json, "\"pid\":(\\d+)");
      String token = extractJsonField(json, "\"token\":\"([0-9a-f]+)\"");
      String expectedOk = "OK " + pid;

      assertControlReply(port, "PING " + token + "\n", expectedOk, "valid PING LF");
      assertControlReply(port, "PING " + token + "\r\n", expectedOk, "valid PING CRLF");
      assertControlReply(port, "PING " + token + " \n", "DENIED", "trailing space rejected");
      assertControlReply(port, "A".repeat(300) + "\n", "DENIED", "oversized line rejected");
      assertControlReply(port, "PING " + token + "\n", expectedOk, "recovery before threshold");

      for (int i = 0; i < 3; i++) {
        assertControlReply(port, "PING badtoken\n", "DENIED", "invalid token attempt " + (i + 1));
      }
      assertControlReply(port, "PING badtoken\n", "DENIED", "cooldown rejects invalid PING");
      assertControlReply(port, "PING " + token + "\n", expectedOk, "valid PING bypasses cooldown");

      verifySlowConnectionIsolated(port, token, expectedOk);
      verifyLocalControlBackoffAndWarningThrottle(control, port, token, expectedOk);

      assertControlReply(port, "STOP " + token + "\n", expectedOk, "valid STOP after recovery");
      if (!stopped.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
        throw new AssertionError("STOP callback was not invoked");
      }
    }
  }

  private static void verifyLocalControlBackoffAndWarningThrottle(
      AutoCloseable control, int port, String token, String expectedOk) throws Exception {
    var warnings = new java.util.concurrent.CopyOnWriteArrayList<String>();
    var julLogger = java.util.logging.Logger.getLogger("org.jfzr.LocalControl");
    var handler =
        new java.util.logging.Handler() {
          @Override
          public void publish(java.util.logging.LogRecord record) {
            if (record != null
                && record.getLevel().intValue() >= java.util.logging.Level.WARNING.intValue()) {
              String message = record.getMessage();
              Object[] params = record.getParameters();
              warnings.add(
                  params != null && params.length > 0
                      ? java.text.MessageFormat.format(message, params)
                      : message);
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    julLogger.addHandler(handler);
    try {
      long backoffStart = System.nanoTime();
      for (int i = 0; i < 6; i++) {
        assertControlReply(
            port, "PING badtoken\n", "DENIED", "backoff invalid attempt " + (i + 1));
      }
      long sixAttemptsMs =
          java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - backoffStart);
      if (sixAttemptsMs < 500L) {
        throw new AssertionError(
            "expected bounded backoff delay for 6 invalid PINGs, took only "
                + sixAttemptsMs
                + "ms");
      }

      // Reach MAX_FAILURE_STREAK (8), then trigger a suppressed 9th failure inside the interval.
      for (int i = 6; i < 9; i++) {
        assertControlReply(
            port, "PING badtoken\n", "DENIED", "streak invalid attempt " + (i + 1));
      }
      int warningsBeforeInterval = warnings.size();
      if (warningsBeforeInterval < 6) {
        throw new AssertionError(
            "expected warnings for streaks 3..8, saw " + warningsBeforeInterval);
      }

      // Advance lastAlertNanos past alertSummaryIntervalNanos to verify periodic summary warning.
      var lastAlertField = control.getClass().getDeclaredField("lastAlertNanos");
      lastAlertField.setAccessible(true);
      var intervalField = control.getClass().getDeclaredField("alertSummaryIntervalNanos");
      intervalField.setAccessible(true);
      long warningInterval = intervalField.getLong(control);
      long previousLastAlert = lastAlertField.getLong(control);
      lastAlertField.setLong(control, previousLastAlert - warningInterval - 1_000_000L);

      assertControlReply(port, "PING badtoken\n", "DENIED", "periodic warning after interval");
      if (warnings.size() != warningsBeforeInterval + 1) {
        throw new AssertionError(
            "expected periodic warning after interval elapsed; before="
                + warningsBeforeInterval
                + ", after="
                + warnings.size());
      }
      String latestWarning = warnings.get(warnings.size() - 1);
      if (!latestWarning.contains("suppressed=1")) {
        throw new AssertionError("expected suppressed count in warning, got: " + latestWarning);
      }

      // Saturate backoff slots with concurrent bad PINGs while verifying valid PING is not starved.
      var badDone = new java.util.concurrent.CountDownLatch(3);
      var badErrors = new java.util.concurrent.CopyOnWriteArrayList<Throwable>();
      for (int i = 0; i < 3; i++) {
        Thread bad =
            new Thread(
                () -> {
                  try {
                    assertControlReply(port, "PING badtoken\n", "DENIED", "concurrent bad PING");
                  } catch (Throwable ex) {
                    badErrors.add(ex);
                  } finally {
                    badDone.countDown();
                  }
                },
                "local-control-bad-" + i);
        bad.setDaemon(true);
        bad.start();
      }
      Thread.sleep(100L);
      long validStart = System.nanoTime();
      assertControlReply(
          port, "PING " + token + "\n", expectedOk, "valid PING during concurrent backoff");
      long validMs =
          java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - validStart);
      if (validMs > 300L) {
        throw new AssertionError("valid PING was starved by backoff workers: " + validMs + "ms");
      }
      if (!badDone.await(3, java.util.concurrent.TimeUnit.SECONDS)) {
        throw new AssertionError("concurrent bad PING threads did not complete");
      }
      if (!badErrors.isEmpty()) {
        throw new AssertionError("concurrent bad PING failed", badErrors.get(0));
      }
    } finally {
      julLogger.removeHandler(handler);
    }
  }

  private static void verifySlowConnectionIsolated(int port, String token, String expectedOk)
      throws Exception {
    var slowConnected = new java.util.concurrent.CountDownLatch(1);
    var slowDone = new java.util.concurrent.CountDownLatch(1);
    var slowElapsedMs = new java.util.concurrent.atomic.AtomicLong(-1L);
    Thread slowClient =
        new Thread(
            () -> {
              long startNanos = System.nanoTime();
              try (var socket = new java.net.Socket("127.0.0.1", port)) {
                socket.setSoTimeout(2000);
                var out = socket.getOutputStream();
                out.write('P');
                out.flush();
                slowConnected.countDown();
                for (int i = 0; i < 12; i++) {
                  Thread.sleep(100L);
                  out.write('X');
                  out.flush();
                  if (socket.getInputStream().available() > 0) {
                    break;
                  }
                }
                socket.getInputStream().read();
              } catch (Exception expectedClose) {
                // Server enforces total read deadline and closes the slow connection.
              } finally {
                slowElapsedMs.set(
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                        System.nanoTime() - startNanos));
                slowDone.countDown();
              }
            },
            "local-control-slow-test");
    slowClient.setDaemon(true);
    slowClient.start();
    if (!slowConnected.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
      throw new AssertionError("slow test client did not connect");
    }
    long pingStart = System.nanoTime();
    assertControlReply(port, "PING " + token + "\n", expectedOk, "parallel PING during slow byte");
    long pingMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pingStart);
    if (pingMs > 300L) {
      throw new AssertionError("parallel PING was stalled by slow connection: " + pingMs + "ms");
    }
    if (!slowDone.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
      throw new AssertionError("slow connection was not closed within read deadline");
    }
    if (slowElapsedMs.get() > 1200L) {
      throw new AssertionError(
          "slow connection exceeded total read deadline: " + slowElapsedMs.get() + "ms");
    }
  }

  private static String extractJsonField(String json, String pattern) {
    var matcher = java.util.regex.Pattern.compile(pattern).matcher(json);
    if (!matcher.find()) {
      throw new AssertionError("missing control state field: " + pattern);
    }
    return matcher.group(1);
  }

  private static void assertControlReply(int port, String payload, String expected, String label)
      throws Exception {
    String reply = sendLocalControl(port, payload);
    if (!expected.equals(reply)) {
      throw new AssertionError(label + ": expected=" + expected + ", actual=" + reply);
    }
  }

  private static String sendLocalControl(int port, String payload) throws Exception {
    try (var socket = new java.net.Socket("127.0.0.1", port)) {
      socket.setSoTimeout(2000);
      var out = socket.getOutputStream();
      out.write(payload.getBytes(StandardCharsets.US_ASCII));
      out.flush();
      var reader =
          new java.io.BufferedReader(
              new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
      return reader.readLine();
    }
  }

  private static void verifyWardrobePalettesAndSqlScript(
      org.jfzr.data.Database db, java.sql.Statement sql) throws Exception {
    sql.execute("CREATE TABLE IF NOT EXISTS p3_dye(instance,channel,color)");
    sql.execute("INSERT INTO p3_dye VALUES(11,2,71),(11,0,35),(12,0,12)");
    var colors = org.jfzr.feature.AvatarDyes.palettes(db, List.of(11L, 12L, 13L, 11L));
    if (!colors.get(11L).equals(Map.of(0, 35, 2, 71))
        || !colors.get(12L).equals(Map.of(0, 12))
        || colors.containsKey(13L)) {
      throw new AssertionError("wardrobe palette crossed item boundaries");
    }

    var split = org.jfzr.data.Database.class.getDeclaredMethod("splitStatements", String.class);
    split.setAccessible(true);
    String script =
        "CREATE TABLE token_log(v TEXT); CREATE TEMP TRIGGER mark AFTER INSERT ON token_log "
            + "WHEN NEW.v='in' BEGIN INSERT INTO token_log VALUES('a;--b'); /* ; */ "
            + "INSERT INTO token_log VALUES(CASE WHEN 1 THEN 'after' ELSE 'x' END); END; -- two on one line\n"
            + "INSERT INTO token_log VALUES('in');";
    var statements = (List<?>) split.invoke(null, script);
    if (statements.size() != 3) {
      throw new AssertionError("trigger body split incorrectly");
    }

    for (Object st : statements) {
      sql.execute((String) st);
    }

    try (var rows = sql.executeQuery("SELECT group_concat(v,',') FROM token_log")) {
      if (!rows.next() || !"in,a;--b,after".equals(rows.getString(1))) {
        throw new AssertionError("SQL literal or trigger damaged");
      }
    }
  }

  private static void verifyCombatReservationAndDailyTimer() throws Exception {
    var room = new org.jfzr.protocol.StageCombatState();
    room.setCurrentSectorQuiet(null, "Sector03");
    int boss = 505701;
    room.setBossSerial(boss);
    if (room.reserveSettlement() != -1 || room.onMonsterDeath(null, boss + 1)) {
      throw new AssertionError("settlement opened without the recorded boss defeat");
    }
    if (!room.onMonsterDeath(null, boss) || !room.settlementDone()) {
      throw new AssertionError("recorded boss defeat did not open settlement");
    }

    long first = room.reserveSettlement();
    if (first < 0 || room.reserveSettlement() != -1) {
      throw new AssertionError("settlement reserved twice");
    }

    room.retrySettlement(first);
    long second = room.reserveSettlement();
    if (second <= first) {
      throw new AssertionError("failed preparation not reservable again");
    }

    room.retrySettlement(first);
    if (room.reserveSettlement() != -1) {
      throw new AssertionError("stale settlement callback revived current run");
    }

    var schedule = org.jfzr.feature.DailyTimer.class.getDeclaredMethod("schedule", Runnable.class);
    schedule.setAccessible(true);
    Runnable stop =
        (Runnable)
            schedule.invoke(
                null,
                (Runnable)
                    () -> {
                      throw new AssertionError("not the daily boundary");
                    });
    stop.run();
    stop.run();
  }

  private static void verifyCombatFeedbackScheduling() throws Exception {
    var loop = new io.netty.channel.embedded.EmbeddedChannel();
    var schedule =
        org.jfzr.combat.CombatFeedbackSync.class.getDeclaredMethod(
            "schedule",
            io.netty.util.concurrent.EventExecutor.class,
            java.util.function.BooleanSupplier.class,
            Runnable.class,
            Runnable.class);
    schedule.setAccessible(true);
    var done = new java.util.concurrent.atomic.AtomicInteger();
    try {
      schedule.invoke(
          null,
          loop.eventLoop(),
          (java.util.function.BooleanSupplier) () -> true,
          (Runnable)
              () -> {
                throw new IllegalStateException("test-only delivery exception");
              },
          (Runnable) done::incrementAndGet);
      loop.runScheduledPendingTasks();
      loop.runPendingTasks();
      if (done.get() != 1) {
        throw new AssertionError("periodic release missing after publish exception");
      }

      schedule.invoke(
          null,
          loop.eventLoop(),
          (java.util.function.BooleanSupplier) () -> false,
          (Runnable)
              () -> {
                throw new AssertionError("inactive channel delivered");
              },
          (Runnable) done::incrementAndGet);
      loop.runScheduledPendingTasks();
      loop.runPendingTasks();
      if (done.get() != 2) {
        throw new AssertionError("retired schedule not released");
      }

    } finally {
      loop.finishAndReleaseAll();
    }
  }

  private static void verifyOpcodeRegistry() throws Exception {
    try (var rows =
        new java.io.BufferedReader(
            new java.io.StringReader("1,A,C2S,verified\n1,B,S2C,unverified"))) {
      var names = OpcodeRegistry.parse(rows);
      if (!names.namesOf(1).equals(Set.of("A", "B"))
          || !names.nameOf(1).equals("B")
          || names.isVerified("B")) {
        throw new AssertionError("catalog alias metadata");
      }
    }
    try (var rows =
        new java.io.BufferedReader(new java.io.StringReader("1,A,S2C,verified\nnot-a-number,B"))) {
      try {
        OpcodeRegistry.parse(rows);
        throw new AssertionError("partial catalog escaped");
      } catch (java.io.IOException expected) {
      }
    }
    var catalog = OpcodeRegistry.load();
    if (catalog.all().keySet().stream().mapToInt(k -> catalog.namesOf(k).size()).sum()
        != catalog.size()) {
      throw new AssertionError("not every bundled name survived");
    }
  }

  private static int verifyLuaAndNestedValues(String resourceRoot) throws Exception {
    Class<?> calculator = Class.forName("org.jfzr.game.StatusFormulaSource");
    Method strip = calculator.getDeclaredMethod("stripComments", String.class);
    strip.setAccessible(true);
    String text = "actor:SetInt(\"MaxHp\", 10) -- comment\nlocal a='a\\\"--b'\n--[=[x\ny]=]\n";
    String result = (String) strip.invoke(null, text);
    if (result.length() != text.length()
        || result.contains("comment")
        || !result.contains("\"MaxHp\"")
        || !result.contains("a\\\"--b")) {
      throw new AssertionError("Lua scanner");
    }

    Path scripts = Path.of(resourceRoot, "Common/Script/Formula");
    int parsed = 0;
    for (Path script :
        Files.list(scripts).filter(inputPath -> inputPath.toString().endsWith(".lua")).toList()) {
      String input = new String(Files.readAllBytes(script), StandardCharsets.ISO_8859_1);
      String output = (String) strip.invoke(null, input);
      if (input.length() != output.length()) {
        throw new AssertionError(script);
      }

      parsed++;
    }
    Method set =
        RoleBusinessFrames.class.getDeclaredMethod("set", Map.class, String.class, Object.class);
    set.setAccessible(true);
    Map<String, Object> inner = new HashMap<>(Map.of("Value", 1L));
    Map<String, Object> outer = new HashMap<>(Map.of("Child", inner));
    set.invoke(null, outer, "Child.Value", 7L);
    if (!inner.get("Value").equals(7L) || outer.containsKey("Value")) {
      throw new AssertionError("nested scalar setter");
    }
    return parsed;
  }

  private static void verifyOwnedFrameCryptor() throws Exception {
    byte[] payload = new byte[4096];
    new Random(1).nextBytes(payload);
    var enc = SboxCryptor.forServerDownlink(0xF8F2F2F8);
    var dec = SboxCryptor.forClientUplink(0xF8F2F2F8);
    if (!Arrays.equals(
        payload, dec.decode(enc.encode(payload, 0, payload.length), 0, payload.length))) {
      throw new AssertionError("Sbox");
    }

    byte[] owned = FrameCodec.packetBuffer(21984, 0x1234, payload);
    byte[] originalWire = owned.clone();
    var encOld = SboxCryptor.forServerDownlink(721);
    var encNew = SboxCryptor.forServerDownlink(721);
    var decNew = SboxCryptor.forClientUplink(721);
    byte[] expectedBody = encOld.encode(owned, 4, owned.length - 4);
    encNew.encodeInPlace(owned, 4, owned.length - 4);
    if (!Arrays.equals(Arrays.copyOfRange(owned, 4, owned.length), expectedBody)
        || !Arrays.equals(Arrays.copyOfRange(owned, 0, 4), Arrays.copyOf(originalWire, 4))) {
      throw new AssertionError("owned frame encryption mismatch");
    }

    decNew.decodeInPlace(owned, 4, owned.length - 4);
    if (!Arrays.equals(owned, originalWire)
        || (owned[4] & 255) != 0x34
        || (owned[5] & 255) != 0x12) {
      throw new AssertionError("owned frame layout/round trip");
    }
  }

  private static void verifyTransferAndRoomIsolation() throws Exception {
    var tick = new java.util.concurrent.atomic.AtomicLong(100);
    var transfers =
        new org.jfzr.session.AccountRegistry(java.time.Duration.ofNanos(10), 2, tick::get);
    var first = transfers.issue("Local", "SyntheticA");
    var second = transfers.issue("Local", "SyntheticB");
    if (transfers.claim("Local", "SyntheticB", first)
        || !transfers.claim("Local", "SyntheticA", first)
        || transfers.claim("Local", "SyntheticA", first)) {
      throw new AssertionError("ticket ownership/single use");
    }

    tick.addAndGet(10);
    if (transfers.claim("Local", "SyntheticB", second)) {
      throw new AssertionError("expired ticket");
    }

    var sessions =
        java.util.stream.IntStream.range(0, 3)
            .mapToObj(
                i -> new org.jfzr.session.Session("qa" + i, null, org.jfzr.session.Stage.GAME))
            .toList();
    java.util.stream.IntStream.range(0, 3)
        .parallel()
        .forEach(
            i -> {
              var st = sessions.get(i).stageRoom().combat();
              st.setBossSerial(77 + i);
              st.setCurrentSectorQuiet(sessions.get(i), "Sector0" + (i + 1));
            });
    if (sessions.get(0).stageRoom() == sessions.get(1).stageRoom()) {
      throw new AssertionError("room alias");
    }

    sessions.get(0).leaveStageRoom();
    if (sessions.get(0).stageRoom().combat().bossSerial() != 0
        || sessions.get(1).stageRoom().combat().bossSerial() != 78
        || sessions.get(2).stageRoom().combat().bossSerial() != 79) {
      throw new AssertionError("release isolation");
    }
  }

  private static void verifyRunScoreAndBalance(String resourceRoot) throws Exception {
    var runMetrics = new org.jfzr.balance.RunMetrics();
    var weights = org.jfzr.balance.RunMetrics.Weights.load(Path.of(resourceRoot));
    runMetrics.kill(1);
    runMetrics.kill(100_000_000);
    runMetrics.hitTaken(true);
    var resultMetric = runMetrics.snapshot(weights);
    if (resultMetric.kills() != 2
        || resultMetric.deaths() != 1
        || resultMetric.score() != 110
        || !resultMetric.tier().equals("SS")) {
      throw new AssertionError("local scoring formula");
    }

    runMetrics.reset();
    if (runMetrics.snapshot(weights).score() != 0) {
      throw new AssertionError("new run counter reset");
    }

    var rules = org.jfzr.balance.SoloBalance.from(new java.util.Properties());
    if (rules.bonus("A", 1, true).cash() != 48
        || org.jfzr.balance.SoloBalance.VANILLA.bonus("SS", 150, true).gold() != 0
        || Math.abs(rules.equipment("AttackPower", 5, 100) - 115) > .00001) {
      throw new AssertionError("solo/vanilla separation");
    }

    enhancementPityAndRollback(rules);
  }

  private static void verifyConcurrentSchemas() throws Exception {
    var immutableSchemas = new java.util.HashMap<Integer, byte[]>();
    for (int op : NativeStructuredCodec.opcodes()) {
      immutableSchemas.put(
          op, NativeStructuredCodec.encode(op, NativeStructuredCodec.absentState(op)));
    }

    java.util.stream.IntStream.range(0, 4)
        .parallel()
        .forEach(
            i -> {
              for (int turn = 0; turn < 4; turn++) {
                for (var entry : immutableSchemas.entrySet()) {
                  int op = entry.getKey();
                  var body =
                      NativeStructuredCodec.encode(op, NativeStructuredCodec.absentState(op));
                  if (!Arrays.equals(body, entry.getValue())) {
                    throw new AssertionError("schema concurrency");
                  }

                  NativeStructuredCodec.decode(op, body);
                }
              }
            });
  }

  private static void verifyTutorialWire() throws Exception {
    // 0xD04F ToServer::TutorialSystem::SetTutorial wire layout (JFZR.exe 0x020D34A0):
    // PlayerId (wstring) + TutorialId (wstring) + optional 3-byte client uplink trailer.
    byte[] liveEmpty = HexFormat.of().parseHex("06006e6d1f758259a668615f00000100000011e975");
    var emptyReport = org.jfzr.game.TutorialProgressSync.parseReport(liveEmpty);
    if (emptyReport == null
        || !emptyReport.playerId().equals("\u6d6e\u751f\u5982\u68a6\u5f61")
        || !emptyReport.tutorialId().isEmpty()) {
      throw new AssertionError("0xD04F empty wstring decode");
    }
    byte[] validWithTrailer =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("\u6d6e\u751f\u5982\u68a6\u5f61"))
            .bytes(RoleListBuilder.wstr("Tutorial_NewSkillPopup"))
            .u8(0x11)
            .u8(0xAA)
            .u8(0x55)
            .toByteArray();
    var validReport = org.jfzr.game.TutorialProgressSync.parseReport(validWithTrailer);
    if (validReport == null
        || !validReport.playerId().equals("\u6d6e\u751f\u5982\u68a6\u5f61")
        || !validReport.tutorialId().equals("Tutorial_NewSkillPopup")) {
      throw new AssertionError("0xD04F valid report decode");
    }
    byte[] badTrailer = Arrays.copyOf(validWithTrailer, validWithTrailer.length + 1);
    if (org.jfzr.game.TutorialProgressSync.parseReport(badTrailer) != null) {
      throw new AssertionError("0xD04F trailing garbage must be rejected");
    }
    byte[] badNoNull =
        new PacketWriter().u16(1).u16(0x0041).bytes(RoleListBuilder.wstr("X")).toByteArray();
    if (org.jfzr.game.TutorialProgressSync.parseReport(badNoNull) != null) {
      throw new AssertionError("0xD04F missing terminator must be rejected");
    }
  }
}
