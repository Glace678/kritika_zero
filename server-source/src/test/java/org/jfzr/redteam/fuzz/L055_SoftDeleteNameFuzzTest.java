// 【模块职责】L055 创角毒名、NUL 偏移攻击、敏感词矩阵、跨大小写查重及同账号软删同名重建实弹模糊测试。
// 【上游入口与下游输出】独立运行验收 L055_NamePolicySyncGuard，并在隔离临时 SQLite 库上对照复现 c76e293b7 基线缺陷。
// 【线程模型与不变量】仅读写临时目录 SQLite 文件，finally 彻底清理主库与 WAL/SHM，绝不修改任何存量源码或线上存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增用例后运行 javac 与 java -ea org.jfzr.redteam.fuzz.L055_SoftDeleteNameFuzzTest 确保退出码 0。

package org.jfzr.redteam.fuzz;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.protocol.PlayerManagement;
import org.jfzr.redteam.guards.L055_NamePolicySyncGuard;

/** L055 软删同名一致契约与创角毒名全矩阵模糊测试。 */
public final class L055_SoftDeleteNameFuzzTest {
  private static int passedChecks = 0;

  private static final List<String> SENSITIVE_PROBES =
      List.of(
          "GM01",
          "gmHero",
          "SuperAdmin",
          "ADMINISTRATOR",
          "SystemBot",
          "官方使者",
          "金牌客服",
          "系统管理员",
          "GM_Admin01",
          "my-system-01");

  private static final List<String> VALID_NAMES =
      List.of(
          "Hero01",
          "剑圣01",
          "AB",
          "一二",
          "疾风之刃十六字符边界测试名称零一",
          "WearSameNameHero");

  private L055_SoftDeleteNameFuzzTest() {}

  public static void main(String[] args) throws Exception {
    runAll();
  }

  public static void runAll() throws Exception {
    passedChecks = 0;
    Path workDir = Files.createTempDirectory("l055-soft-delete-name-fuzz-");
    Path dbPath = workDir.resolve("l055_sync.db");
    Database db = new Database(dbPath.toString());
    try {
      db.applySchema();
      verifyNulOffsetAttacks();
      verifySensitiveWordMatrix();
      verifyCrossCaseDuplicateAndSoftDeleteRecreate(db);
      verifyRestoreConflictIgnoreCase(db);
      verifyErrorContractNoSwallow(db);
      System.out.println(
          "PASS L055_SoftDeleteNameFuzzTest checks="
              + passedChecks
              + " nul_blocked=true sensitive_blocked=true soft_delete_recreate=ok restore_conflict=ok");
    } finally {
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(workDir);
    }
  }

  private static void verifyNulOffsetAttacks() {
    // 1. 基线复现：内嵌 + 尾部冗余 NUL（units=8，共 18 字节）导致基线 nameSpan 失步 10 字节
    byte[] embeddedNulPayload = buildRawWStringPayload("A\u0000B\u0000\u0000\u0000\u0000\u0000", 8);
    String baselineDecoded = PlayerManagement.readLeadingWString(embeddedNulPayload);
    int actualWireBytes = 2 + 8 * 2;
    int baselineSpan = PlayerManagement.nameSpan(baselineDecoded);
    require("AB".equals(baselineDecoded), "基线 readLeadingWString 应静默剥离 NUL 得到 AB");
    require(actualWireBytes - baselineSpan == 10, "基线 nameSpan 失步字节应为 10");

    // 胶囊严格拒收内嵌 NUL
    require(
        L055_NamePolicySyncGuard.readLeadingWStringStrict(embeddedNulPayload) == null,
        "胶囊必须拒收内嵌 NUL 载荷");

    // 2. 非尾 NUL（前导 NUL、双尾 NUL、单内嵌 NUL）全部拒收
    require(
        L055_NamePolicySyncGuard.readLeadingWStringStrict(
                buildRawWStringPayload("\u0000AB\u0000", 4))
            == null,
        "胶囊必须拒收前导 NUL");
    require(
        L055_NamePolicySyncGuard.readLeadingWStringStrict(
                buildRawWStringPayload("AB\u0000\u0000", 4))
            == null,
        "胶囊必须拒收双尾 NUL");
    require(
        L055_NamePolicySyncGuard.readLeadingWStringStrict(
                buildRawWStringPayload("He\u0000ro\u0000", 6))
            == null,
        "胶囊必须拒收中间内嵌 NUL");

    // 3. 缺尾 NUL、空串、越界与截断载荷全部拒收
    require(
        L055_NamePolicySyncGuard.readLeadingWStringStrict(buildRawWStringPayload("Hero", 4))
            == null,
        "胶囊必须拒收缺少尾 NUL 的载荷");
    require(
        L055_NamePolicySyncGuard.readLeadingWStringStrict(new byte[] {1, 0, 0, 0}) == null,
        "胶囊必须拒收 units=1 空串");
    require(
        L055_NamePolicySyncGuard.readLeadingWStringStrict(new byte[] {0, 0, 0, 0}) == null,
        "胶囊必须拒收 units=0");
    require(
        L055_NamePolicySyncGuard.readLeadingWStringStrict(null) == null,
        "胶囊必须拒收 null 载荷");
    require(
        L055_NamePolicySyncGuard.readLeadingWStringStrict(new byte[] {1, 0}) == null,
        "胶囊必须拒收短于 4 字节载荷");
    byte[] overLimit = new byte[2 + 65 * 2];
    overLimit[0] = 65;
    require(
        L055_NamePolicySyncGuard.readLeadingWStringStrict(overLimit) == null,
        "胶囊必须拒收 units=65 越界载荷");
    byte[] truncated = new byte[] {8, 0, 'A', 0, 'B', 0};
    require(
        L055_NamePolicySyncGuard.readLeadingWStringStrict(truncated) == null,
        "胶囊必须拒收截断载荷");

    // 4. 合法中英文标准带尾 NUL 载荷 100% 放行且跨度与 PlayerManagement.nameSpan 严格一致
    for (String valid : VALID_NAMES) {
      byte[] wire = buildStandardWStringPayload(valid);
      String decoded = L055_NamePolicySyncGuard.readLeadingWStringStrict(wire);
      require(valid.equals(decoded), "合法带尾 NUL 名称必须解包一致: " + valid);
      require(
          L055_NamePolicySyncGuard.expectedWireSpan(decoded) == PlayerManagement.nameSpan(valid),
          "合法名称 wireSpan 必须与 PlayerManagement.nameSpan 一致: " + valid);
    }
  }

  private static void verifySensitiveWordMatrix() {
    // 敏感词全矩阵：大小写、前后缀、中英文混合 100% 拒绝
    for (String probe : SENSITIVE_PROBES) {
      require(
          L055_NamePolicySyncGuard.containsSensitiveWord(probe),
          "containsSensitiveWord 必须命中敏感词: " + probe);
      require(
          !L055_NamePolicySyncGuard.isValidCreateName(probe),
          "isValidCreateName 必须拦截敏感词: " + probe);
      require(
          !L055_NamePolicySyncGuard.isValidRenameAlignedName(probe),
          "isValidRenameAlignedName 必须拦截敏感词: " + probe);
    }

    // 边界非法名（过短、过长、首尾空格、控制符、零宽符、注入符）全部拒绝
    List<String> invalidSyntax =
        List.of(
            "",
            "A",
            "A".repeat(17),
            " Hero ",
            "Hero\r\nFAKE",
            "Hero\u200B",
            "Hero\u202Egpj",
            "Hero'OR'1'='1");
    for (String bad : invalidSyntax) {
      require(!L055_NamePolicySyncGuard.isValidCreateName(bad), "必须拒绝非法语法名: " + bad);
    }
    require(!L055_NamePolicySyncGuard.isValidCreateName(null), "必须拒绝 null");

    // 合法角色名 100% 放行（零误杀）
    for (String valid : VALID_NAMES) {
      require(!L055_NamePolicySyncGuard.containsSensitiveWord(valid), "合法名不得误判敏感词: " + valid);
      require(L055_NamePolicySyncGuard.isValidCreateName(valid), "isValidCreateName 不得误杀: " + valid);
      require(
          L055_NamePolicySyncGuard.isValidRenameAlignedName(valid),
          "isValidRenameAlignedName 不得误杀: " + valid);
    }
    // 创角允许下划线/连字符的常规名（不含敏感词）
    require(L055_NamePolicySyncGuard.isValidCreateName("Hero_01"), "创角口径允许合法下划线名");
    require(!L055_NamePolicySyncGuard.isValidCreateName("GM_01"), "创角口径必须拦截带下划线的 GM 敏感词");
  }

  private static void verifyCrossCaseDuplicateAndSoftDeleteRecreate(Database db) throws Exception {
    AccountDao accountDao = new AccountDao(db);
    CharacterDao characterDao = new CharacterDao(db);
    long accA = accountDao.findOrCreate("l055_sync_acc_a", "").id();
    long accB = accountDao.findOrCreate("l055_sync_acc_b", "").id();

    // 1. 创建活跃角色 WearSameNameHero
    CharacterDao.Character original = characterDao.create(accA, 0, "WearSameNameHero", 11);
    require(original != null, "应成功创建初始角色 WearSameNameHero");

    // 基线口径分裂对照：nameExists(String) 大小写不敏感为 true，而 nameExists(login, name) 大小写敏感为 false
    require(characterDao.nameExists("wearsamenamehero"), "基线 nameExists(String) 大小写不敏感");
    require(
        !characterDao.nameExists("l055_sync_acc_b", "wearsamenamehero"),
        "基线 nameExists(login, name) 存在大小写敏感分裂");

    // 胶囊查重与建角预检：跨大小写全部拦截
    try (Connection conn = db.open()) {
      require(
          L055_NamePolicySyncGuard.existsActiveNameIgnoreCase(conn, "wearsamenamehero"),
          "胶囊必须拦截全小写活跃重名");
      require(
          L055_NamePolicySyncGuard.existsActiveNameIgnoreCase(conn, "WEARSAMENAMEHERO"),
          "胶囊必须拦截全大写活跃重名");
      require(
          !L055_NamePolicySyncGuard.canCreateNameInTx(conn, accB, 0, "wearsamenamehero"),
          "跨账号跨大小写活跃重名必须拦截");
      require(
          L055_NamePolicySyncGuard.insertCharacterAllowSameAccountSoftDeleted(
                  conn, accB, 0, "wearsamenamehero", 11, 1)
              == -1L,
          "存在活跃同名时原子插入必须返回 -1");
    }

    // 2. 软删旧角色后，复现基线 CharacterDao.create L170 误拒同账号软删同名重建
    require(
        characterDao.markDeleted("l055_sync_acc_a", "WearSameNameHero"),
        "应成功软删原角色 WearSameNameHero");
    CharacterDao.Character baselineRejected = characterDao.create(accA, 1, "WearSameNameHero", 11);
    require(
        baselineRejected == null,
        "基线 c76e293b7 CharacterDao.insertCharacter L170 应复现误拒同账号软删同名重建");

    // 3. 胶囊契约：同账号软删同名重建（原名与不同大小写）均允许且成功落库
    try (Connection conn = db.open()) {
      require(
          !L055_NamePolicySyncGuard.existsActiveNameIgnoreCase(conn, "WearSameNameHero"),
          "软删角色不计入活跃重名");
      require(
          L055_NamePolicySyncGuard.canCreateNameInTx(conn, accA, 1, "WearSameNameHero"),
          "同账号软删同名重建预检必须放行");
      require(
          !L055_NamePolicySyncGuard.canCreateNameInTx(conn, accA, 0, "OtherFreeName"),
          "已被软删角色占用的槽位 0 必须拦截");

      long recreatedId =
          L055_NamePolicySyncGuard.insertCharacterAllowSameAccountSoftDeleted(
              conn, accA, 1, "WearSameNameHero", 11, 1);
      require(recreatedId > 0L && recreatedId != original.id(), "同账号软删同名重建必须成功生成新角色 ID");

      // 重建后，活跃同名已存在：再次尝试跨大小写创建必须被拦截
      require(
          L055_NamePolicySyncGuard.existsActiveNameIgnoreCase(conn, "wearsamenamehero"),
          "重建后活跃同名必须立即生效拦截跨大小写");
      require(
          L055_NamePolicySyncGuard.insertCharacterAllowSameAccountSoftDeleted(
                  conn, accB, 0, "wearsamenamehero", 11, 1)
              == -1L,
          "重建活跃角色后跨账号跨大小写建角必须被拦截");
    }
  }

  private static void verifyRestoreConflictIgnoreCase(Database db) throws Exception {
    AccountDao accountDao = new AccountDao(db);
    CharacterDao characterDao = new CharacterDao(db);
    long acc1 = accountDao.findOrCreate("l055_restore_acc_1", "").id();
    long acc2 = accountDao.findOrCreate("l055_restore_acc_2", "").id();

    CharacterDao.Character softDeleted = characterDao.create(acc1, 0, "Phoenix", 11);
    require(softDeleted != null, "应成功创建待软删角色 Phoenix");
    require(characterDao.markDeleted("l055_restore_acc_1", "Phoenix"), "应成功软删 Phoenix");

    // 另一账号创建小写同名活跃角色 phoenix
    CharacterDao.Character activeLower = characterDao.create(acc2, 0, "phoenix", 11);
    require(activeLower != null, "软删冷却期内另一账号应可创建小写 phoenix");

    String deleteAt = readDeleteAt(db, softDeleted.id());
    require(deleteAt != null && !deleteAt.isBlank(), "软删角色应存在非空 delete_at");

    // 胶囊恢复校验：因存在活跃小写 phoenix，必须拦截恢复大写 Phoenix
    try (Connection conn = db.open()) {
      boolean blockedByLower =
          L055_NamePolicySyncGuard.applyRestoreIgnoreCase(
              conn, softDeleted.id(), deleteAt, "Phoenix", LocalDateTime.now());
      require(!blockedByLower, "存在跨大小写活跃同名 phoenix 时必须拦截恢复 Phoenix");
    }

    // 同时验证同账号软删同名重建后，旧角色恢复同样被拦截
    long acc3 = accountDao.findOrCreate("l055_restore_same_acc", "").id();
    CharacterDao.Character oldRole = characterDao.create(acc3, 0, "BladeKing", 11);
    require(oldRole != null, "应创建 BladeKing");
    require(characterDao.markDeleted("l055_restore_same_acc", "BladeKing"), "应软删 BladeKing");
    String oldDeleteAt = readDeleteAt(db, oldRole.id());
    try (Connection conn = db.open()) {
      long newId =
          L055_NamePolicySyncGuard.insertCharacterAllowSameAccountSoftDeleted(
              conn, acc3, 1, "bladeking", 11, 1);
      require(newId > 0L, "同账号软删后应允许重建不同大小写新角色 bladeking");
      boolean blockedSameAccount =
          L055_NamePolicySyncGuard.applyRestoreIgnoreCase(
              conn, oldRole.id(), oldDeleteAt, "BladeKing", LocalDateTime.now());
      require(!blockedSameAccount, "同账号已有活跃新角色 bladeking 时必须拦截恢复旧角色 BladeKing");
    }

    // 当冲突活跃角色 phoenix 也进入软删后，原角色 Phoenix 可正常恢复
    require(characterDao.markDeleted("l055_restore_acc_2", "phoenix"), "应软删冲突角色 phoenix");
    try (Connection conn = db.open()) {
      boolean restoredAfterClear =
          L055_NamePolicySyncGuard.applyRestoreIgnoreCase(
              conn, softDeleted.id(), deleteAt, "Phoenix", LocalDateTime.now());
      require(restoredAfterClear, "活跃冲突解除后应允许恢复 Phoenix");
      require(readDeleteAt(db, softDeleted.id()) == null, "恢复后 delete_at 必须置为 NULL");
    }
  }

  private static void verifyErrorContractNoSwallow(Database db) throws Exception {
    Connection closed = db.open();
    closed.close();
    boolean threw = false;
    try {
      L055_NamePolicySyncGuard.existsActiveNameIgnoreCase(closed, "Hero");
    } catch (IllegalStateException expected) {
      threw = true;
    }
    require(threw, "数据库关闭异常必须抛出 IllegalStateException，禁止静默吞错");

    boolean threwNullConn = false;
    try {
      L055_NamePolicySyncGuard.existsActiveNameIgnoreCase(null, "Hero");
    } catch (IllegalArgumentException expected) {
      threwNullConn = true;
    }
    require(threwNullConn, "null 连接必须抛出 IllegalArgumentException");
  }

  private static String readDeleteAt(Database db, long characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT delete_at FROM game_character WHERE id = ?")) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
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
    out.write(new byte[] {0, 0, 0, 0, 1, 0, 0, 0}, 0, 8);
    return out.toByteArray();
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L055 断言失败: " + message);
    }
    passedChecks++;
  }
}
