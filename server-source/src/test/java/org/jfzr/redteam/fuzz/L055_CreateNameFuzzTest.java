// 【模块职责】L055 创角命名与内嵌 NUL 解包实弹模糊测试套件：对照复现基线穿透并验证防御胶囊 100% 拦截与合法名零误杀。
// 【上游入口与下游输出】可独立运行或由 CharacterCreateDeleteFuzzTest 调用；在隔离临时 SQLite 库上验证 PlayerManagement、CharacterDao 与 L055_CreateNameGuard。
// 【线程模型与不变量】仅读写临时目录 SQLite 文件，finally 彻底清理主库与 WAL/SHM，绝不触碰真实存档或存量源码。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增毒名或边界用例时同步核验基线对照输出与胶囊 100% 拦截率。

package org.jfzr.redteam.fuzz;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.protocol.PlayerManagement;
import org.jfzr.redteam.guards.L055_CreateNameGuard;
import org.jfzr.redteam.guards.L055_CreateNameGuard.DecodedName;

/** L055 实弹毒名渗透与防御胶囊验收测试。 */
public final class L055_CreateNameFuzzTest {
  private record ToxicProbe(String id, String label, String name) {}

  private static final List<ToxicProbe> G1_TOXIC_NAMES =
      List.of(
          new ToxicProbe("G1-01", "SQL单引号", "Hero'OR'1'='1"),
          new ToxicProbe("G1-02", "SQL双引号", "Hero\"DROP"),
          new ToxicProbe("G1-03", "CRLF换行注入", "Hero\r\nFAKE_LOG"),
          new ToxicProbe("G1-04", "ANSI颜色转义", "Hero\u001B[31mRed"),
          new ToxicProbe("G1-05", "Unicode_RTL覆写", "Hero\u202Egpj"),
          new ToxicProbe("G1-06", "纯零宽字符", "\u200B\u200C\uFEFF"),
          new ToxicProbe("G1-07", "零宽仿冒后缀", "Hero\u200B"),
          new ToxicProbe("G1-08", "首尾空格", " Hero "),
          new ToxicProbe("G1-09", "32字符超长名", "A".repeat(32)),
          new ToxicProbe("G1-10", "GM敏感词", "GM_Admin01"));

  private static final List<String> VALID_NAMES =
      List.of(
          "剑圣01",
          "HeroA1",
          "AB",
          "一二",
          "疾风之刃十六字符边界测试名称零一",
          "AbcDefGhiJklMn01");

  private L055_CreateNameFuzzTest() {}

  public static void main(String[] args) throws Exception {
    runAll();
  }

  public static void runAll() throws Exception {
    Path workDir = Files.createTempDirectory("l055-create-name-fuzz-");
    Path dbPath = workDir.resolve("l055_fuzz.db");
    Database db = new Database(dbPath.toString());
    try {
      db.applySchema();
      verifyG1ToxicNamesAndEmbeddedNul(db);
      verifyG3CaseCollision(db);
      verifyLogSanitization();
      verifyNpcBlacklistAndSensitiveWords();
      verifyValidBoundaryNames();
      verifyMalformedWirePayloads();
      verifyErrorContractNoSwallow(db);
      System.out.println(
          "L055_CREATE_NAME_FUZZ_OK: G1=11/11_blocked, G3=1/1_blocked, valid="
              + VALID_NAMES.size()
              + "/"
              + VALID_NAMES.size()
              + "_allowed, log_sanitized=true, error_contract=strict");
    } finally {
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(workDir);
    }
  }

  private static void verifyG1ToxicNamesAndEmbeddedNul(Database db) {
    AccountDao accountDao = new AccountDao(db);
    CharacterDao characterDao = new CharacterDao(db);
    int baselinePenetrated = 0;
    int guardBlocked = 0;

    for (int i = 0; i < G1_TOXIC_NAMES.size(); i++) {
      ToxicProbe probe = G1_TOXIC_NAMES.get(i);
      long accountId = accountDao.findOrCreate("l055_g1_" + i, "").id();
      boolean baselinePassesBlank = probe.name() != null && !probe.name().isBlank();
      CharacterDao.Character persisted =
          characterDao.create(accountId, 0, probe.name(), 1);
      if (baselinePassesBlank && persisted != null) {
        baselinePenetrated++;
      }
      boolean allowedByGuard = L055_CreateNameGuard.validateCreateName(probe.name());
      if (!allowedByGuard) {
        guardBlocked++;
      }
      System.out.println(
          "[G1] "
              + probe.id()
              + " ("
              + probe.label()
              + "): baseline_persisted="
              + (persisted != null)
              + " guard_blocked="
              + (!allowedByGuard)
              + " safe_log="
              + L055_CreateNameGuard.sanitizeForLog(probe.name()));
      require(persisted != null, "基线对照应复现毒名落库穿透: " + probe.id());
      require(!allowedByGuard, "防御胶囊必须拦截毒名: " + probe.id());
    }

    // G1-11: 内嵌 NUL 失步探针（units=8，共 18 字节，含内嵌与冗余 NUL）
    byte[] embeddedNulPayload = buildRawWStringPayload("A\u0000B\u0000\u0000\u0000\u0000\u0000", 8);
    String baselineDecoded = PlayerManagement.readLeadingWString(embeddedNulPayload);
    int actualWireBytes = 2 + 8 * 2;
    int baselineSpan = PlayerManagement.nameSpan(baselineDecoded);
    int desyncBytes = actualWireBytes - baselineSpan;
    require("AB".equals(baselineDecoded), "基线 readLeadingWString 应静默剥离 NUL 得到 AB");
    require(desyncBytes == 10, "基线 nameSpan 失步字节数应为 10，实际=" + desyncBytes);
    baselinePenetrated++;

    DecodedName strictDecoded = L055_CreateNameGuard.decodeStrictLeadingWString(embeddedNulPayload);
    require(strictDecoded == null, "防御胶囊必须拒绝含内嵌 NUL 的失步报文");
    guardBlocked++;
    System.out.println(
        "[G1] G1-11 (内嵌NUL失步): baseline_decoded="
            + baselineDecoded
            + " actualWireBytes="
            + actualWireBytes
            + " baselineSpan="
            + baselineSpan
            + " desyncBytes="
            + desyncBytes
            + " guard_blocked=true");

    require(baselinePenetrated == 11, "G1 基线对照穿透数应为 11，实际=" + baselinePenetrated);
    require(guardBlocked == 11, "G1 防御胶囊拦截数应为 11，实际=" + guardBlocked);
  }

  private static void verifyG3CaseCollision(Database db) throws Exception {
    AccountDao accountDao = new AccountDao(db);
    CharacterDao characterDao = new CharacterDao(db);
    long acc1 = accountDao.findOrCreate("l055_g3_a", "").id();
    long acc2 = accountDao.findOrCreate("l055_g3_b", "").id();

    CharacterDao.Character first = characterDao.create(acc1, 0, "Hero", 1);
    require(first != null, "应成功插入基准活跃角色 Hero");

    boolean baselineExistsLower = characterDao.nameExists("hero");
    require(!baselineExistsLower, "基线 CharacterDao.nameExists 应对 hero 返回 false（大小写敏感）");

    try (Connection conn = db.open()) {
      boolean guardBlocksLower = L055_CreateNameGuard.existsActiveNameIgnoreCase(conn, "hero");
      boolean guardBlocksUpper = L055_CreateNameGuard.existsActiveNameIgnoreCase(conn, "HERO");
      boolean guardBlocksMixed = L055_CreateNameGuard.existsActiveNameIgnoreCase(conn, "hErO");
      boolean guardAllowsOther = !L055_CreateNameGuard.existsActiveNameIgnoreCase(conn, "OtherHero");
      require(guardBlocksLower, "existsActiveNameIgnoreCase 必须拦下 hero 碰撞 Hero");
      require(guardBlocksUpper, "existsActiveNameIgnoreCase 必须拦下 HERO 碰撞 Hero");
      require(guardBlocksMixed, "existsActiveNameIgnoreCase 必须拦下 hErO 碰撞 Hero");
      require(guardAllowsOther, "existsActiveNameIgnoreCase 不得误杀未占用名称 OtherHero");
    }

    // 基线复现：允许小写 hero 穿透落库
    CharacterDao.Character collision = characterDao.create(acc2, 0, "hero", 1);
    require(collision != null, "基线对照应复现 hero 与 Hero 同为活跃角色穿透落库");

    // 验证软删除角色不计入活跃碰撞
    long acc3 = accountDao.findOrCreate("l055_g3_deleted", "").id();
    CharacterDao.Character deleted = characterDao.create(acc3, 0, "GhostHero", 1);
    require(deleted != null, "应成功插入待软删除角色 GhostHero");
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("UPDATE game_character SET delete_at = '2026-01-01T00:00:00' WHERE id = ?")) {
      ps.setLong(1, deleted.id());
      ps.executeUpdate();
      require(
          !L055_CreateNameGuard.existsActiveNameIgnoreCase(conn, "ghosthero"),
          "已标记 delete_at 的角色不应阻塞同名新建");
    }

    System.out.println(
        "[G3] G3-01 (大小写碰撞 Hero vs hero): baseline_nameExists_hero="
            + baselineExistsLower
            + " baseline_collision_persisted="
            + (collision != null)
            + " guard_blocked=true");
  }

  private static void verifyLogSanitization() {
    String raw = "Hero\r\nFAKE_LOG\u001B[31m";
    String sanitized = L055_CreateNameGuard.sanitizeForLog(raw);
    require(!sanitized.contains("\r"), "转义日志不得包含原始 CR");
    require(!sanitized.contains("\n"), "转义日志不得包含原始 LF");
    require(!sanitized.contains("\u001B"), "转义日志不得包含原始 ESC");
    require(
        "Hero\\r\\nFAKE_LOG\\u001B[31m".equals(sanitized),
        "日志转义输出不符合预期: " + sanitized);

    String bidiRaw = "Hero\u202E\u200B\tEnd";
    String bidiSanitized = L055_CreateNameGuard.sanitizeForLog(bidiRaw);
    require(!bidiSanitized.contains("\u202E"), "转义日志不得包含原始 RTL 控制符");
    require(!bidiSanitized.contains("\u200B"), "转义日志不得包含原始零宽字符");
    require(!bidiSanitized.contains("\t"), "转义日志不得包含原始 TAB");
    require("<null>".equals(L055_CreateNameGuard.sanitizeForLog(null)), "null 日志转义应返回 <null>");
  }

  private static void verifyNpcBlacklistAndSensitiveWords() {
    require(!L055_CreateNameGuard.validateCreateName("gmHero"), "应拒绝大小写混合敏感词 gmHero");
    require(!L055_CreateNameGuard.validateCreateName("官方使者"), "应拒绝中文敏感词 官方使者");
    require(!L055_CreateNameGuard.validateCreateName("A"), "应拒绝 1 字符过短名");
    require(!L055_CreateNameGuard.validateCreateName(""), "应拒绝空串");
    require(!L055_CreateNameGuard.validateCreateName(null), "应拒绝 null");

    Set<String> npcBlacklist = Set.of("艾琳", "Klara");
    require(!L055_CreateNameGuard.validateCreateName("艾琳", npcBlacklist), "应拒绝命中 NPC 黑名单的中文名");
    require(!L055_CreateNameGuard.validateCreateName("klara", npcBlacklist), "应忽略大小写拒绝 NPC 黑名单");
    require(L055_CreateNameGuard.validateCreateName("剑圣01", npcBlacklist), "未命中 NPC 黑名单的合法名应放行");
  }

  private static void verifyValidBoundaryNames() {
    for (String valid : VALID_NAMES) {
      require(L055_CreateNameGuard.validateCreateName(valid), "合法原版角色名不得误杀: " + valid);
      byte[] wire = buildStandardWStringPayload(valid);
      DecodedName decoded = L055_CreateNameGuard.decodeStrictLeadingWString(wire);
      int expectedSpan = 2 + (valid.length() + 1) * 2;
      require(decoded != null, "合法带尾 NUL 报文必须解包成功: " + valid);
      require(valid.equals(decoded.value()), "解包结果必须与原名一致: " + valid);
      require(
          decoded.wireSpan() == expectedSpan,
          "wireSpan 必须等于 2 + (len + 1) * 2，期望=" + expectedSpan + " 实际=" + decoded.wireSpan());
      require(
          decoded.wireSpan() == PlayerManagement.nameSpan(valid),
          "合法报文 wireSpan 必须与原 PlayerManagement.nameSpan 一致");
    }
  }

  private static void verifyMalformedWirePayloads() {
    require(L055_CreateNameGuard.decodeStrictLeadingWString(null) == null, "null 报文应返回 null");
    require(
        L055_CreateNameGuard.decodeStrictLeadingWString(new byte[] {1, 0}) == null,
        "短于 4 字节报文应返回 null");
    // 缺少尾 NUL
    byte[] noTailNul = buildRawWStringPayload("Hero", 4);
    require(
        L055_CreateNameGuard.decodeStrictLeadingWString(noTailNul) == null,
        "缺少尾 NUL 的报文应返回 null");
    // units = 0
    require(
        L055_CreateNameGuard.decodeStrictLeadingWString(new byte[] {0, 0, 0, 0}) == null,
        "units=0 应返回 null");
    // units = 1（仅尾 NUL，空名）
    require(
        L055_CreateNameGuard.decodeStrictLeadingWString(new byte[] {1, 0, 0, 0}) == null,
        "units=1 空名应返回 null");
    // units = 65（超过 64 上限）
    byte[] tooManyUnits = new byte[2 + 65 * 2];
    tooManyUnits[0] = 65;
    require(
        L055_CreateNameGuard.decodeStrictLeadingWString(tooManyUnits) == null,
        "units=65 超限应返回 null");
    // 截断报文
    byte[] truncated = new byte[] {8, 0, 'A', 0, 'B', 0};
    require(
        L055_CreateNameGuard.decodeStrictLeadingWString(truncated) == null,
        "截断报文应返回 null");
  }

  private static void verifyErrorContractNoSwallow(Database db) throws Exception {
    Connection closedConn = db.open();
    closedConn.close();
    boolean threwIllegalState = false;
    try {
      L055_CreateNameGuard.existsActiveNameIgnoreCase(closedConn, "Hero");
    } catch (IllegalStateException expected) {
      threwIllegalState = true;
    }
    require(threwIllegalState, "数据库异常必须按契约抛出 IllegalStateException，禁止静默吞错返回 false");
  }

  private static byte[] buildStandardWStringPayload(String name) {
    return buildRawWStringPayload(name + "\u0000", name.length() + 1);
  }

  private static byte[] buildRawWStringPayload(String rawChars, int units) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(units & 0xFF);
    out.write((units >>> 8) & 0xFF);
    byte[] utf16 = rawChars.getBytes(StandardCharsets.UTF_16LE);
    out.write(utf16, 0, utf16.length);
    // 追加 8 字节占位（模拟性别 u32 + 职业 u32 载荷）
    out.write(new byte[] {0, 0, 0, 0, 1, 0, 0, 0}, 0, 8);
    return out.toByteArray();
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L055 断言失败: " + message);
    }
  }
}
