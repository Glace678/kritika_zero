// 【模块职责】复现 L071 团本区域白名单绕过漏洞并验证 L071_RaidRegionWhitelistGuard 全量拦截与放行契约。
// 【上游入口与下游输出】独立 main 入口驱动隔离临时 SQLite、RaidInstanceService 与 L071_RaidRegionWhitelistGuard。
// 【线程模型与不变量】单 JVM 串行执行；所有 SQLite 文件与临时 XML 目录均创建于 /tmp 并在 finally 自动清理，不污染工作目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后运行 java org.jfzr.redteam.fuzz.L071_RaidRegionBypassTest 验证全部断言。

package org.jfzr.redteam.fuzz;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.EntryPolicy;
import org.jfzr.pvp.RaidInstanceService.RaidActionResult;
import org.jfzr.redteam.guards.L071_RaidRegionWhitelistGuard;

/**
 * L071 实弹回归套件：复现 0x685A / createRaidWithPolicy 区域绕过，并断言接入白名单胶囊后的全量防御。
 */
public final class L071_RaidRegionBypassTest {
  private static final List<String> CANONICAL_REGIONS =
      List.of("RgRd01", "RgRd02", "RgRd03", "RgRd04", "RgRd05", "RgRd06", "RgRd07");

  private L071_RaidRegionBypassTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l071-raid-region-bypass-");
    try {
      reproduceBaselineBypass(tempDir);
      verifyCanonicalRegionsAllowed(tempDir);
      verifyCaseVariantsAndForgedSuffixBlocked(tempDir);
      verifyMalformedWhitespaceAndOversizedBlocked(tempDir);
      verifyWeeklyLockoutEnforcedWithGuard(tempDir);
      verifyXmlCatalogExtension(tempDir);
      System.out.println(
          "PASS: L071_RaidRegionBypassTest (baseline bypass reproduced + RgRd01..07 allowed"
              + " + case/forged/whitespace/oversized/lockout/xml blocked)");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  /**
   * 复现基线 HEAD 现状：Lv65 / 50k CP 且本周已通关 RgRd01 的角色在规范 RgRd01 被拦截，
   * 但传入异大小写 rgrd01 或伪造 RgRd07_custom 却绕过门槛与周锁成功建团落盘。
   */
  private static void reproduceBaselineBypass(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("baseline_bypass.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      initProfileTables(db);
      seedCharacter(db, 7101, 65, 50_000L);
      seedCharacter(db, 7102, 65, 50_000L);
      seedCharacter(db, 7103, 65, 50_000L);
      RaidInstanceService.configureEntryRequirement(dao, "RgRd01", 70, 100_000L);
      seedWeeklyLockout(db, 7101, "RgRd01");
      seedWeeklyLockout(db, 7102, "RgRd01");

      RaidActionResult canon =
          RaidInstanceService.createRaidWithPolicy(
              dao, 7101, 71010L, "Char7101", "CanonTest", "RgRd01", 3, EntryPolicy.STRICT);
      check(!canon.success(), "基线对照组：规范 RgRd01 必须拦截 Lv65/50kCP 角色");

      RaidActionResult lowerBypass =
          RaidInstanceService.createRaidWithPolicy(
              dao, 7101, 71010L, "Char7101", "LowerBypass", "rgrd01", 3, EntryPolicy.STRICT);
      check(lowerBypass.success() && lowerBypass.raidSerial() > 0,
          "基线复现：未接线时 rgrd01 绕过门槛与周锁建团成功");

      RaidActionResult forgedBypass =
          RaidInstanceService.createRaidWithPolicy(
              dao, 7102, 71020L, "Char7102", "ForgedBypass", "RgRd07_custom", 3, EntryPolicy.STRICT);
      check(forgedBypass.success() && forgedBypass.raidSerial() > 0,
          "基线复现：未接线时 RgRd07_custom 绕过门槛建团成功");

      Map<String, Object> opRes =
          dispatchCreateRaid(dao, 7103, "OpcodeBypass", "RgRd07_custom", true);
      check(Integer.valueOf(0).equals(opRes.get("Result")),
          "基线复现：未接线时 0x685A 透传 RgRd07_custom 绕过建团成功");
    }
  }

  /** 断言合法规范区域 RgRd01..RgRd07 在达标角色下 100% 通过白名单并成功建团。 */
  private static void verifyCanonicalRegionsAllowed(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("canonical_ok.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      initProfileTables(db);
      int baseCharId = 8100;
      for (int i = 0; i < CANONICAL_REGIONS.size(); i++) {
        String region = CANONICAL_REGIONS.get(i);
        int charId = baseCharId + i + 1;
        seedCharacter(db, charId, 70, 150_000L);
        RaidInstanceService.configureEntryRequirement(dao, region, 70, 100_000L);
        check(L071_RaidRegionWhitelistGuard.isAllowedRegion(region),
            "合法规范区域必须通过白名单: " + region);

        RaidActionResult res =
            guardedCreateRaid(dao, charId, charId * 10L, "Hero" + charId, "Legit", region);
        check(res.success() && res.raidSerial() > 0, "规范区域建团必须成功: " + region);
        check(
            scalarLong(
                    db,
                    "SELECT COUNT(*) FROM raid_instance WHERE raid_serial="
                        + res.raidSerial()
                        + " AND region_id='"
                        + region
                        + "'")
                == 1L,
            "落盘 region_id 必须为精确规范键: " + region);
      }
    }
  }

  /** 断言异大小写（rgrd01 等）与伪造后缀（RgRd07_custom 等）被严格模式 100% 拒绝且 0 落盘。 */
  private static void verifyCaseVariantsAndForgedSuffixBlocked(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("forged_blocked.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      initProfileTables(db);
      seedCharacter(db, 8201, 65, 50_000L);
      seedCharacter(db, 8202, 70, 150_000L);
      RaidInstanceService.configureEntryRequirement(dao, "RgRd01", 70, 100_000L);

      String[] rejectedInputs = {
        "rgrd01", "RGRD01", "rGrD01", "rgrd07", "RGRD07",
        "RgRd07_custom", "RgRd01_bypass", "RgRd01_v2", "RgRd00", "RgRd08", "UnknownRaid"
      };
      for (String raw : rejectedInputs) {
        check(!L071_RaidRegionWhitelistGuard.isAllowedRegion(raw),
            "严格模式必须拒绝异大小写或伪造区域: " + raw);
        check(L071_RaidRegionWhitelistGuard.resolveCanonicalRegion(raw) == null,
            "严格模式 resolveCanonicalRegion 必须返回 null: " + raw);

        RaidActionResult res = guardedCreateRaid(dao, 8202, 82020L, "Hero8202", "Spoof", raw);
        check(!res.success() && res.conditionResult() == RaidInstanceService.COND_INVALID_STATE,
            "接入胶囊后必须返回 COND_INVALID_STATE: " + raw);
      }

      // 显式归并模式（strictCase=false）仅将异大小写归一至权威主键，仍受高门槛拦截，绝不分裂主键
      String folded = L071_RaidRegionWhitelistGuard.resolveCanonicalRegion("rgrd01", null, false);
      check("RgRd01".equals(folded), "非严格归并模式应将 rgrd01 归一到 RgRd01");
      RaidActionResult foldedBlocked =
          RaidInstanceService.createRaidWithPolicy(
              dao, 8201, 82010L, "Low8201", "Folded", folded, 3, EntryPolicy.STRICT);
      check(!foldedBlocked.success()
          && foldedBlocked.conditionResult() == RaidInstanceService.COND_LEVEL_TOO_LOW,
          "归并后低等级角色仍受 RgRd01 高门槛拦截");
      check(L071_RaidRegionWhitelistGuard.resolveCanonicalRegion("RgRd07_custom", null, false) == null,
          "非严格归并模式对伪造后缀 RgRd07_custom 依然返回 null");
      check(countRaidInstances(db) == 0L,
          "拦截后 raid_instance 表必须保持 0 落盘");
    }
  }

  /** 断言空值、空白字符、超长字符串及非法/注入字符 100% 拒绝且 0 落盘。 */
  private static void verifyMalformedWhitespaceAndOversizedBlocked(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("malformed_blocked.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      initProfileTables(db);
      seedCharacter(db, 8301, 70, 150_000L);

      String oversized = "RgRd01_" + "A".repeat(40);
      String[] badInputs = {
        null, "", "   ", "\t\n", " RgRd01", "RgRd01 ", "RgRd01\t", "RgRd01\n",
        "RgRd 01", "RgRd01\0", "RgRd01' OR '1'='1", "../RgRd01", "RgRd01;DROP",
        "RgRd01-custom", "ＲｇＲｄ０１", oversized
      };
      for (String raw : badInputs) {
        check(!L071_RaidRegionWhitelistGuard.isAllowedRegion(raw),
            "非法/空白/超长区域名必须拒绝: " + raw);
        RaidActionResult res = guardedCreateRaid(dao, 8301, 83010L, "Hero8301", "Bad", raw);
        check(!res.success() && res.conditionResult() == RaidInstanceService.COND_INVALID_STATE,
            "非法区域名必须以 COND_INVALID_STATE 拒绝: " + raw);
      }
      check(countRaidInstances(db) == 0L,
          "非法输入拦截后 raid_instance 必须为 0 行");
    }
  }

  /** 断言已周锁角色（多人周锁表与单人周锁表）无法借异大小写或伪造后缀绕过周锁。 */
  private static void verifyWeeklyLockoutEnforcedWithGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("lockout_enforced.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      initProfileTables(db);
      seedCharacter(db, 8401, 70, 150_000L);
      RaidInstanceService.configureEntryRequirement(dao, "RgRd01", 70, 100_000L);
      seedWeeklyLockout(db, 8401, "RgRd01");

      RaidActionResult canonLocked =
          guardedCreateRaid(dao, 8401, 84010L, "Locked8401", "CanonLocked", "RgRd01");
      check(!canonLocked.success()
          && canonLocked.conditionResult() == RaidInstanceService.COND_MEMBER_LOCKED_OUT,
          "已周锁角色使用规范 RgRd01 必须触发 COND_MEMBER_LOCKED_OUT");

      RaidActionResult caseBypass =
          guardedCreateRaid(dao, 8401, 84010L, "Locked8401", "CaseLocked", "rgrd01");
      check(!caseBypass.success()
          && caseBypass.conditionResult() == RaidInstanceService.COND_INVALID_STATE,
          "已周锁角色使用 rgrd01 必须被白名单直接拒绝");

      RaidActionResult suffixBypass =
          guardedCreateRaid(dao, 8401, 84010L, "Locked8401", "SuffixLocked", "RgRd01_alt");
      check(!suffixBypass.success()
          && suffixBypass.conditionResult() == RaidInstanceService.COND_INVALID_STATE,
          "已周锁角色使用 RgRd01_alt 必须被白名单直接拒绝");

      check(countRaidInstances(db) == 0L,
          "已周锁角色任何尝试均不得在 raid_instance 落盘");
    }
  }

  /** 断言显式加载 SoloRaidDirector XML 目录时，合法扩展区域键放行且异大小写/伪造后缀仍拒绝。 */
  private static void verifyXmlCatalogExtension(Path tempDir) throws Exception {
    Path resourceRoot = tempDir.resolve("xml_res");
    Path xmlFile = resourceRoot.resolve("Common/Database/RaidInfo_CN.xml");
    Files.createDirectories(xmlFile.getParent());
    String xml =
        "<RaidInfo><RegionInfos><item>"
            + "<key value=\"RgRd08\"/>"
            + "<value><MaxMemberSize value=\"8\"/>"
            + "<StepInfos><item><key value=\"1\"/>"
            + "<value><ClearLimitSeconds value=\"2400\"/>"
            + "<StageInfos><item><key value=\"Stage_RgRd08_01\"/></item></StageInfos>"
            + "</value></item></StepInfos></value>"
            + "</item></RegionInfos></RaidInfo>";
    Files.writeString(xmlFile, xml, StandardCharsets.UTF_8);

    check(!L071_RaidRegionWhitelistGuard.isAllowedRegion("RgRd08", null),
        "无 XML 目录时 RgRd08 不在内置白名单内");
    check("RgRd08".equals(L071_RaidRegionWhitelistGuard.resolveCanonicalRegion("RgRd08", resourceRoot)),
        "加载 XML 目录后合法扩展键 RgRd08 必须放行");
    check(L071_RaidRegionWhitelistGuard.isAllowedRegion("RgRd08", resourceRoot),
        "isAllowedRegion 对已加载 XML 区域键必须返回 true");
    check(!L071_RaidRegionWhitelistGuard.isAllowedRegion("rgrd08", resourceRoot),
        "加载 XML 目录后异大小写 rgrd08 仍必须严格拒绝");
    check(!L071_RaidRegionWhitelistGuard.isAllowedRegion("RgRd08_custom", resourceRoot),
        "加载 XML 目录后伪造后缀 RgRd08_custom 仍必须严格拒绝");
  }

  private static RaidActionResult guardedCreateRaid(
      P12WaveStateDao dao, int leaderId, long accountId, String name, String title, String rawRegion) {
    String canonical = L071_RaidRegionWhitelistGuard.resolveCanonicalRegion(rawRegion);
    if (canonical == null) {
      return new RaidActionResult(
          false, 0, RaidInstanceService.COND_INVALID_STATE, "Unknown or non-canonical raid region");
    }
    SoloRaidDirector.RegionSpec spec = SoloRaidDirector.resolveRegionSpec(canonical);
    return RaidInstanceService.createRaidWithPolicy(
        dao, leaderId, accountId, name, title, spec.regionId(), spec.maxPhases(), EntryPolicy.STRICT);
  }

  private static Map<String, Object> dispatchCreateRaid(
      P12WaveStateDao dao, int charId, String title, String regionId, boolean isRecruit) {
    PacketWriter w = new PacketWriter();
    writeWideString(w, title);
    writeWideString(w, regionId);
    w.u8(isRecruit ? 1 : 0);
    Map<String, Object> overrides = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, charId, null, new Packet(RaidInstanceService.OP_CREATE_RAID, w.toByteArray()), overrides);
    return overrides;
  }

  private static void writeWideString(PacketWriter w, String value) {
    String safe = value == null ? "" : value;
    byte[] utf16 = safe.getBytes(StandardCharsets.UTF_16LE);
    w.u16(safe.length() + 1);
    w.bytes(utf16);
    w.u16(0);
  }

  private static void initProfileTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character (id INTEGER PRIMARY KEY, level INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS rank_combat_power ("
              + "character_id INTEGER PRIMARY KEY, combat_power INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS raid_weekly_lockout ("
              + "character_id INTEGER NOT NULL, region_id TEXT NOT NULL, week_key TEXT NOT NULL, "
              + "clear_count INTEGER NOT NULL DEFAULT 0, last_raid_serial INTEGER NOT NULL DEFAULT 0, "
              + "cleared_at INTEGER NOT NULL, PRIMARY KEY (character_id, region_id, week_key))");
    }
  }

  private static void seedCharacter(Database db, int charId, int level, long combatPower)
      throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement ps =
          conn.prepareStatement("INSERT OR REPLACE INTO game_character(id, level) VALUES(?, ?)")) {
        ps.setInt(1, charId);
        ps.setInt(2, level);
        ps.executeUpdate();
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT OR REPLACE INTO rank_combat_power(character_id, combat_power) VALUES(?, ?)")) {
        ps.setInt(1, charId);
        ps.setLong(2, combatPower);
        ps.executeUpdate();
      }
    }
  }

  private static void seedWeeklyLockout(Database db, int charId, String regionId) throws Exception {
    String weekKey = RaidInstanceService.weekKey(Instant.now());
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT OR REPLACE INTO raid_weekly_lockout("
                    + "character_id, region_id, week_key, clear_count, last_raid_serial, cleared_at) "
                    + "VALUES(?, ?, ?, 1, 99, ?)")) {
      ps.setInt(1, charId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      ps.setLong(4, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static long countRaidInstances(Database db) throws Exception {
    if (scalarLong(
            db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='raid_instance'")
        == 0L) {
      return 0L;
    }
    return scalarLong(db, "SELECT COUNT(*) FROM raid_instance");
  }

  private static long scalarLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ex) {
                  throw new IllegalStateException("Failed to clean temp path: " + p, ex);
                }
              });
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
