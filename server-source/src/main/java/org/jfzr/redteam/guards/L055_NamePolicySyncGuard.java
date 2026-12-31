// 【模块职责】提供零冲突创角宽字符串严格解包、敏感词统一校验及大小写一致活跃查重与软删同名重建防御胶囊。
// 【上游入口与下游输出】供次日最小接线由 PlayerManagement、CharacterLifecycle 与 CharacterDao 委托调用；仅依赖 JDK 21 与 JDBC Connection。
// 【线程模型与不变量】纯无状态静态方法，不自开事务、不吞异常；保证放行宽串无 NUL 失步、敏感词与改名同源、同账号软删同名可重建且恢复时拦截跨大小写重名。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 与 L055_SoftDeleteNameFuzzTest 验证全矩阵断言。

package org.jfzr.redteam.guards;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Set;

/**
 * 创角毒名与软删同名一致契约防御胶囊（L055）。
 *
 * <p>独立零冲突交付，不修改存量生产类与 Astra 禁区文件，用于统一以下四处契约：
 *
 * <ol>
 *   <li>严格宽字符串解包：拒收内嵌 NUL、非尾 NUL 与缺失尾 NUL，消除 {@code nameSpan} 偏移失步。
 *   <li>统一敏感词表：与 {@code P12TownRenameGivenNameService.BAD_WORDS} 完全对齐。
 *   <li>大小写一致活跃查重：仅过滤活跃角色（{@code delete_at IS NULL OR trim(delete_at) = ''}），恢复同账号软删同名重建契约。
 *   <li>大小写一致恢复冲突校验：防止软删角色恢复时与活跃角色发生跨大小写重名碰撞。
 * </ol>
 */
public final class L055_NamePolicySyncGuard {
  public static final int MIN_NAME_LENGTH = 2;
  public static final int MAX_NAME_LENGTH = 16;
  public static final int MIN_WIRE_UNITS = 1;
  public static final int MAX_WIRE_UNITS = 64;

  /** 活跃角色软删谓词：仅当 delete_at 为 NULL 或空白串时视为活跃。 */
  public static final String ACTIVE_DELETE_AT_PREDICATE =
      "(delete_at IS NULL OR trim(delete_at) = '')";

  /** 与 P12TownRenameGivenNameService.BAD_WORDS 保持完全一致的敏感词集合。 */
  private static final Set<String> BAD_WORDS =
      Set.of("gm", "admin", "administrator", "system", "官方", "客服", "管理员", "系统");

  private static final String EXISTS_ACTIVE_NAME_IGNORE_CASE_SQL =
      "SELECT 1 FROM game_character WHERE LOWER(name) = LOWER(?) AND "
          + ACTIVE_DELETE_AT_PREDICATE
          + " LIMIT 1";

  private static final String EXISTS_SLOT_SQL =
      "SELECT 1 FROM game_character WHERE account_id = ? AND slot_index = ? LIMIT 1";

  private static final String INSERT_CHARACTER_SYNC_SQL =
      "INSERT INTO game_character("
          + "account_id,slot_index,name,class_id,level,exp,gold,dia,created_at,updated_at,"
          + "part_head,part_upper,part_lower,part_hand,part_foot,part_face,part_eye,"
          + "color_head,color_upper,color_lower,color_hand,color_foot,color_face,color_eye"
          + ") SELECT ?,?,?,?,?,0,0,0,?,?,0,0,0,0,0,0,0,0,0,0,0,0,0,0 "
          + "WHERE NOT EXISTS("
          + "SELECT 1 FROM game_character WHERE (account_id=? AND slot_index=?) "
          + "OR (LOWER(name)=LOWER(?) AND (delete_at IS NULL OR trim(delete_at) = ''))"
          + ") RETURNING id";

  private static final String APPLY_RESTORE_IGNORE_CASE_SQL =
      "UPDATE game_character SET delete_at = NULL, updated_at = ? "
          + "WHERE id = ? AND delete_at = ? "
          + "AND NOT EXISTS (SELECT 1 FROM game_character active "
          + "WHERE LOWER(active.name) = LOWER(?) "
          + "AND (active.delete_at IS NULL OR trim(active.delete_at) = ''))";

  private L055_NamePolicySyncGuard() {}

  /** 返回只读敏感词集合（与 P12TownRenameGivenNameService.BAD_WORDS 对齐）。 */
  public static Set<String> sensitiveWords() {
    return BAD_WORDS;
  }

  /**
   * 严格解析创角报文头部 UTF-16LE 宽字符串，拒收内嵌 NUL、非尾 NUL 与缺尾 NUL。
   *
   * <p>放行结果恒满足 {@code expectedWireSpan(result) == 2 + units * 2}，从根源消除 {@code nameSpan} 偏移错位。
   *
   * @param payload 原始报文体
   * @return 合法非空字符串；畸形、空串或含内嵌/非尾 NUL 时返回 {@code null}
   */
  public static String readLeadingWStringStrict(byte[] payload) {
    if (payload == null || payload.length < 4) {
      return null;
    }
    int units = (payload[0] & 0xFF) | ((payload[1] & 0xFF) << 8);
    if (units < MIN_WIRE_UNITS || units > MAX_WIRE_UNITS) {
      return null;
    }
    int wireSpan = 2 + units * 2;
    if (wireSpan > payload.length) {
      return null;
    }
    if (payload[wireSpan - 2] != 0 || payload[wireSpan - 1] != 0) {
      return null;
    }
    if (units == 1) {
      return null;
    }
    String value = new String(payload, 2, (units - 1) * 2, StandardCharsets.UTF_16LE);
    if (value.indexOf('\u0000') >= 0) {
      return null;
    }
    return value;
  }

  /** 返回与 {@code PlayerManagement.nameSpan} 一致的期望线缆跨度（字节）。 */
  public static int expectedWireSpan(String name) {
    if (name == null) {
      return 2;
    }
    return 2 + (name.length() + 1) * 2;
  }

  /** 判断名称是否命中敏感词（大小写不敏感子串匹配，与 P12TownRenameGivenNameService 一致）。 */
  public static boolean containsSensitiveWord(String name) {
    if (name == null || name.isEmpty()) {
      return false;
    }
    String lower = name.toLowerCase(Locale.ROOT);
    for (String bad : BAD_WORDS) {
      if (lower.contains(bad)) {
        return true;
      }
    }
    return false;
  }

  /**
   * 校验创角名称：在 {@code CharacterLifecycle.isValidCharacterName} 字符集与长度规则基础上叠加敏感词拦截。
   *
   * @param name 待校验角色名
   * @return 合法且不含敏感词返回 {@code true}，否则返回 {@code false}
   */
  public static boolean isValidCreateName(String name) {
    if (name == null || name.isEmpty() || !name.equals(name.trim())) {
      return false;
    }
    int codePoints = name.codePointCount(0, name.length());
    if (codePoints < MIN_NAME_LENGTH || codePoints > MAX_NAME_LENGTH) {
      return false;
    }
    if (!allAllowedCreateCodePoints(name)) {
      return false;
    }
    return !containsSensitiveWord(name);
  }

  /**
   * 校验改名对齐口径的角色名（严格匹配 {@code P12TownRenameGivenNameService.isValidName}：2-16 字符、中英数字与敏感词）。
   *
   * @param name 待校验角色名
   * @return 合法返回 {@code true}，否则返回 {@code false}
   */
  public static boolean isValidRenameAlignedName(String name) {
    if (name == null || name.length() < MIN_NAME_LENGTH || name.length() > MAX_NAME_LENGTH) {
      return false;
    }
    for (int i = 0; i < name.length(); i++) {
      if (!isRenameAllowedChar(name.charAt(i))) {
        return false;
      }
    }
    return !containsSensitiveWord(name);
  }

  /**
   * 大小写不敏感活跃角色查重辅助：仅检测未软删（{@code delete_at IS NULL OR trim(delete_at) = ''}）角色。
   *
   * <p>同账号或跨账号的软删角色均不阻塞新角色创建；数据库异常按 {@code CharacterDao.nameExists} 契约抛 {@link
   * IllegalStateException}。
   *
   * @param conn SQLite 连接
   * @param name 角色名
   * @return 存在同名活跃角色（忽略大小写）返回 {@code true}，否则返回 {@code false}
   */
  public static boolean existsActiveNameIgnoreCase(Connection conn, String name) {
    requireConnection(conn);
    if (name == null || name.isBlank()) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(EXISTS_ACTIVE_NAME_IGNORE_CASE_SQL)) {
      ps.setString(1, name);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("大小写不敏感活跃角色查重失败: " + name, failure);
    }
  }

  /**
   * 在事务连接中预检创角是否允许：校验目标槽位空闲且全局无活跃同名（忽略大小写），显式允许同账号软删同名重建。
   *
   * @param conn 事务连接
   * @param accountId 账号 ID
   * @param slotIndex 目标槽位
   * @param name 目标角色名
   * @return 允许创建返回 {@code true}，存在槽位或活跃同名冲突返回 {@code false}
   */
  public static boolean canCreateNameInTx(
      Connection conn, long accountId, int slotIndex, String name) throws SQLException {
    requireConnection(conn);
    if (slotIndex < 0 || name == null || name.isBlank()) {
      return false;
    }
    if (slotOccupied(conn, accountId, slotIndex)) {
      return false;
    }
    return !existsActiveNameIgnoreCaseRaw(conn, name);
  }

  /**
   * 执行去除 {@code CharacterDao:L170} 误拦截条件后的原子创角 SQL：仅拦截槽位占用与活跃同名（忽略大小写），允许同账号软删同名重建。
   *
   * @param conn 事务连接
   * @param accountId 账号 ID
   * @param slotIndex 目标槽位
   * @param name 角色名
   * @param classId 职业 ID
   * @param level 初始等级
   * @return 插入成功返回新角色 ID（{@code > 0}），冲突被拒返回 {@code -1L}
   */
  public static long insertCharacterAllowSameAccountSoftDeleted(
      Connection conn, long accountId, int slotIndex, String name, int classId, int level)
      throws SQLException {
    requireConnection(conn);
    if (slotIndex < 0 || name == null || name.isBlank()) {
      return -1L;
    }
    String now = DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(LocalDateTime.now());
    try (PreparedStatement ps = conn.prepareStatement(INSERT_CHARACTER_SYNC_SQL)) {
      ps.setLong(1, accountId);
      ps.setInt(2, slotIndex);
      ps.setString(3, name);
      ps.setInt(4, classId);
      ps.setInt(5, Math.max(1, level));
      ps.setString(6, now);
      ps.setString(7, now);
      ps.setLong(8, accountId);
      ps.setInt(9, slotIndex);
      ps.setString(10, name);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getLong(1) : -1L;
      }
    }
  }

  /**
   * 大小写一致的软删恢复 SQL 辅助（对齐 {@code CharacterDao.restoreById}）：若存在任意活跃同名（忽略大小写）则拒绝恢复。
   *
   * @param conn 事务连接
   * @param characterId 待恢复角色 ID
   * @param expectedDeleteAt 期望的 {@code delete_at} 快照值（CAS 防并发）
   * @param characterName 角色名
   * @param now 当前时间
   * @return 恢复成功返回 {@code true}，存在活跃同名冲突或状态变化返回 {@code false}
   */
  public static boolean applyRestoreIgnoreCase(
      Connection conn,
      long characterId,
      String expectedDeleteAt,
      String characterName,
      LocalDateTime now)
      throws SQLException {
    requireConnection(conn);
    if (characterId <= 0L
        || expectedDeleteAt == null
        || expectedDeleteAt.isBlank()
        || characterName == null
        || characterName.isBlank()
        || now == null) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(APPLY_RESTORE_IGNORE_CASE_SQL)) {
      ps.setString(1, DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(now));
      ps.setLong(2, characterId);
      ps.setString(3, expectedDeleteAt);
      ps.setString(4, characterName);
      return ps.executeUpdate() > 0;
    }
  }

  private static boolean slotOccupied(Connection conn, long accountId, int slotIndex)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(EXISTS_SLOT_SQL)) {
      ps.setLong(1, accountId);
      ps.setInt(2, slotIndex);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean existsActiveNameIgnoreCaseRaw(Connection conn, String name)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(EXISTS_ACTIVE_NAME_IGNORE_CASE_SQL)) {
      ps.setString(1, name);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean allAllowedCreateCodePoints(String name) {
    for (int i = 0; i < name.length(); ) {
      int cp = name.codePointAt(i);
      if (!isAllowedCreateCodePoint(cp)) {
        return false;
      }
      i += Character.charCount(cp);
    }
    return true;
  }

  private static boolean isAllowedCreateCodePoint(int cp) {
    if (Character.isISOControl(cp)) {
      return false;
    }
    if (cp == '_' || cp == '-') {
      return true;
    }
    int type = Character.getType(cp);
    if (type == Character.FORMAT
        || type == Character.SURROGATE
        || type == Character.PRIVATE_USE
        || type == Character.UNASSIGNED) {
      return false;
    }
    return Character.isLetter(cp) || type == Character.DECIMAL_DIGIT_NUMBER;
  }

  private static boolean isRenameAllowedChar(char ch) {
    boolean digit = ch >= '0' && ch <= '9';
    boolean latin = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
    boolean cjk = ch >= '\u4E00' && ch <= '\u9FFF';
    return digit || latin || cjk;
  }

  private static void requireConnection(Connection conn) {
    if (conn == null) {
      throw new IllegalArgumentException("数据库连接不能为空");
    }
  }
}
