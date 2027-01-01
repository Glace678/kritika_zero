/* 【模块职责】扫描副本与特效资源目录，建立开放探索边界入口索引与缺失特效安全降级表。
 * 【上游入口与下游输出】只读扫描 Resource/Common/Database/Stage 与 Resource/AppleMain/Effect，输出不可变目录。
 * 【线程模型与不变量】加载后完全不可变、线程安全；绝不修改或删除原版资源文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅提供合法探索区域与特效回退元数据，禁止绕过服务端边界校验。
 */

package org.jfzr.feature.zenith;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.feature.WriteTxn;

public final class ExplorationEffectCatalogService {
  private static final AtomicLong SAVEPOINT_SEQ = new AtomicLong();
  private static final String SUFFIX = ".effectInfo";
  private static final Pattern EFFECT_REF =
      Pattern.compile("([A-Za-z0-9_./\\\\-]+\\.effectInfo)", Pattern.CASE_INSENSITIVE);
  private static final String FALLBACK_EFFECT = "Effect/Common/Zenith_SafeFallback_Aura.effectInfo";

  public record FallbackBinding(String stageFile, String missingRef, String fallbackEffect) {}

  public record CatalogSummary(
      int scannedStages, int indexedEffects, int missingRefs, List<FallbackBinding> bindings) {}

  public record UnlockProgress(
      long characterId,
      String entryKey,
      int progress,
      int target,
      boolean unlocked,
      long unlockedAtMs,
      long updatedAtMs) {}

  private final CatalogSummary summary;
  private final Map<String, String> fallbackByRef;

  private ExplorationEffectCatalogService(CatalogSummary summary, Map<String, String> fallbackByRef) {
    this.summary = summary;
    this.fallbackByRef = Map.copyOf(fallbackByRef);
  }

  public static ExplorationEffectCatalogService scan(Path resourceRoot) throws IOException {
    Set<String> existing = indexedEffects(resourceRoot.resolve("AppleMain").resolve("Effect"));
    List<FallbackBinding> bindings = new ArrayList<>();
    Map<String, String> fallback = new LinkedHashMap<>();
    Path stageRoot = resourceRoot.resolve("Common").resolve("Database").resolve("Stage");
    if (!Files.isDirectory(stageRoot)) {
      return new ExplorationEffectCatalogService(new CatalogSummary(0, existing.size(), 0, List.of()), fallback);
    }
    List<Path> stages;
    try (var walk = Files.find(stageRoot, 3, (path, attrs) ->
        path.toString().endsWith(".xml") && regularEntry(path, attrs))) {
      stages = walk.toList();
    }
    for (Path stage : stages) {
      addMissingBindings(stage, existing, fallback, bindings);
    }
    var summary = new CatalogSummary(stages.size(), existing.size(), bindings.size(), List.copyOf(bindings));
    return new ExplorationEffectCatalogService(summary, fallback);
  }

  private static Set<String> indexedEffects(Path root) throws IOException {
    Set<String> names = new LinkedHashSet<>();
    if (!Files.isDirectory(root)) {
      return names;
    }
    try (var walk = Files.find(root, 6, ExplorationEffectCatalogService::regularEntry)) {
      walk.map(path -> path.getFileName().toString().toLowerCase(Locale.ROOT))
          .filter(name -> name.endsWith(".effectinfo") || name.endsWith(".xml"))
          .forEach(names::add);
    }
    return names;
  }

  // The walker has already read ordinary file attributes. Links retain the previous
  // isRegularFile semantics; traversal still never follows directory links.
  private static boolean regularEntry(Path path, BasicFileAttributes attrs) {
    return attrs.isRegularFile() || (attrs.isSymbolicLink() && Files.isRegularFile(path));
  }

  private static Charset stageEncoding(byte[] raw) {
    if (raw.length < Integer.BYTES) {
      return StandardCharsets.ISO_8859_1;
    }
    // Check four-byte markers before their shared UTF-16 BOM or unmarked leading '<'.
    int first = ByteBuffer.wrap(raw).getInt();
    if (first == 0xfffe0000 || first == 0x3c000000) {
      return Charset.forName("UTF-32LE");
    }
    if (first == 0x0000feff || first == 0x0000003c) {
      return Charset.forName("UTF-32BE");
    }
    return switch (first >>> 16) {
      case 0xfffe, 0xfeff -> StandardCharsets.UTF_16;
      case 0x3c00 -> StandardCharsets.UTF_16LE;
      case 0x003c -> StandardCharsets.UTF_16BE;
      default -> StandardCharsets.ISO_8859_1; // ASCII effect paths in legacy one-byte text.
    };
  }

  // A valid effect reference contains an ASCII suffix. Probe only the physical ASCII byte
  // positions; a false positive merely invokes the unchanged text parser.
  private static boolean hasEffectSuffix(byte[] raw, Charset encoding) {
    int width = 1;
    int offset = 0;
    switch (encoding.name()) {
      case "UTF-16LE" -> width = 2;
      case "UTF-16BE" -> {
        width = 2;
        offset = 1;
      }
      case "UTF-16" -> {
        width = 2;
        offset = raw[0] == (byte) 0xff ? 0 : 1;
      }
      case "UTF-32LE" -> width = 4;
      case "UTF-32BE" -> {
        width = 4;
        offset = 3;
      }
      default -> { /* one byte, unchanged legacy interpretation */ }
    }
    String suffix = ".effectinfo";
    int limit = raw.length - (suffix.length() - 1) * width;
    for (int index = offset; index < limit; index += width) {
      if (raw[index] != '.') {
        continue;
      }
      int match = 1;
      while (match < suffix.length() && (raw[index + match * width] | 32) == suffix.charAt(match)) {
        match++;
      }
      if (match == suffix.length()) {
        return true;
      }
    }
    return false;
  }

  private static boolean pathChar(char letter) {
    return letter >= 'a' && letter <= 'z' || letter >= 'A' && letter <= 'Z'
        || letter >= '0' && letter <= '9' || "_./\\-".indexOf(letter) >= 0;
  }

  private static int nextEffectDot(String text, int from) {
    for (int dot = text.indexOf('.', from); dot >= 0; dot = text.indexOf('.', dot + 1)) {
      if (text.regionMatches(true, dot, SUFFIX, 0, SUFFIX.length())) {
        return dot;
      }
    }
    return -1;
  }

  private static void addMissingBindings(Path stage, Set<String> existing, Map<String, String> fallback,
      List<FallbackBinding> bindings) throws IOException {
    byte[] raw = Files.readAllBytes(stage);
    Charset encoding = stageEncoding(raw);
    if (!hasEffectSuffix(raw, encoding)) {
      return;
    }
    String content = new String(raw, encoding);
    Matcher match = EFFECT_REF.matcher(content);
    for (int dot = nextEffectDot(content, 0); dot >= 0; dot = nextEffectDot(content, dot + 1)) {
      int start = dot;
      while (start > 0 && pathChar(content.charAt(start - 1))) {
        start--;
      }
      // Keep the original greedy path grammar, but try it only at an actual path prefix.
      if (start < dot && match.region(start, content.length()).lookingAt()) {
        remember(stage, match.group(1), existing, fallback, bindings);
        dot = match.end() - 1;
      }
    }
  }

  private static void remember(Path stage, String reference, Set<String> existing,
      Map<String, String> fallback, List<FallbackBinding> bindings) {
    String path = reference.replace('\\', '/');
    String name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
    if (!existing.contains(name) && fallback.putIfAbsent(path, FALLBACK_EFFECT) == null) {
      bindings.add(new FallbackBinding(stage.getFileName().toString(), path, FALLBACK_EFFECT));
    }
  }

  public CatalogSummary summary() {
    return summary;
  }

  public String resolveEffectOrFallback(String requestedRef) {
    if (requestedRef == null || requestedRef.isBlank()) {
      return FALLBACK_EFFECT;
    }
    return fallbackByRef.getOrDefault(requestedRef.replace('\\', '/'), requestedRef);
  }

  public void ensureUnlockSchema(Connection conn) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_exploration_unlock ("
              + "character_id INTEGER NOT NULL, "
              + "entry_key TEXT NOT NULL, "
              + "progress INTEGER NOT NULL DEFAULT 0, "
              + "target INTEGER NOT NULL DEFAULT 1, "
              + "unlocked INTEGER NOT NULL DEFAULT 0, "
              + "unlocked_at_ms INTEGER NOT NULL DEFAULT 0, "
              + "updated_at_ms INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id, entry_key))");
    }
  }

  public UnlockProgress recordUnlockProgress(
      Connection conn, long characterId, String entryKey, int delta, int target, long nowMs)
      throws SQLException {
    if (characterId <= 0 || entryKey == null || entryKey.isBlank()
        || delta < 0 || target < 1 || nowMs < 0) {
      throw new IllegalArgumentException("Invalid exploration unlock progress parameters");
    }
    String key = entryKey.strip();
    return inWriteTxn(conn, () -> {
      ensureUnlockSchema(conn);
      return upsertUnlockProgress(conn, characterId, key, delta, target, nowMs);
    });
  }

  @FunctionalInterface
  private interface SqlAction<T> {
    T run() throws SQLException;
  }

  private <T> T inWriteTxn(Connection conn, SqlAction<T> action) throws SQLException {
    if (!conn.getAutoCommit()) {
      return runInSavepoint(conn, action);
    }
    WriteTxn tx = tryBeginWriteTxn(conn);
    if (tx == null) {
      return runInSavepoint(conn, action);
    }
    try (tx) {
      T result = action.run();
      tx.commit();
      return result;
    }
  }

  private static WriteTxn tryBeginWriteTxn(Connection conn) throws SQLException {
    try {
      return WriteTxn.withFiveSecondWait(conn);
    } catch (SQLException e) {
      if (isAlreadyInTransaction(e)) {
        return null;
      }
      throw e;
    }
  }

  private static boolean isAlreadyInTransaction(SQLException e) {
    String message = e.getMessage();
    return message != null
        && message.toLowerCase(Locale.ROOT)
            .contains("cannot start a transaction within a transaction");
  }

  private static <T> T runInSavepoint(Connection conn, SqlAction<T> action) throws SQLException {
    String savepoint = "exp_sp_" + SAVEPOINT_SEQ.incrementAndGet();
    execSql(conn, "SAVEPOINT " + savepoint);
    boolean committed = false;
    try {
      T result = action.run();
      execSql(conn, "RELEASE SAVEPOINT " + savepoint);
      committed = true;
      return result;
    } catch (Throwable t) {
      if (!committed) {
        rollbackAndReleaseSavepoint(conn, savepoint, t);
      }
      throw t;
    }
  }

  private static void rollbackAndReleaseSavepoint(
      Connection conn, String savepoint, Throwable primary) {
    try {
      execSql(conn, "ROLLBACK TO SAVEPOINT " + savepoint);
      execSql(conn, "RELEASE SAVEPOINT " + savepoint);
    } catch (SQLException rollbackError) {
      primary.addSuppressed(rollbackError);
    }
  }

  private static void execSql(Connection conn, String sql) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private UnlockProgress upsertUnlockProgress(
      Connection conn, long characterId, String key, int delta, int target, long nowMs)
      throws SQLException {
    int oldProgress = 0;
    int oldTarget = target;
    boolean oldUnlocked = false;
    long oldUnlockedAt = 0L;
    long oldUpdatedAt = 0L;
    try (var sel = conn.prepareStatement(
        "SELECT progress, target, unlocked, unlocked_at_ms, updated_at_ms "
            + "FROM p14_exploration_unlock WHERE character_id = ? AND entry_key = ?")) {
      sel.setLong(1, characterId);
      sel.setString(2, key);
      try (var rs = sel.executeQuery()) {
        if (rs.next()) {
          oldProgress = rs.getInt(1);
          oldTarget = rs.getInt(2);
          oldUnlocked = rs.getInt(3) != 0;
          oldUnlockedAt = rs.getLong(4);
          oldUpdatedAt = rs.getLong(5);
        }
      }
    }
    if (oldUnlocked) {
      return new UnlockProgress(
          characterId, key, oldProgress, oldTarget, true, oldUnlockedAt, oldUpdatedAt);
    }
    int effectiveTarget = Math.max(oldTarget, target);
    int newProgress = (int) Math.min(effectiveTarget, (long) oldProgress + delta);
    boolean unlocked = newProgress >= effectiveTarget;
    long unlockedAt = unlocked ? nowMs : 0L;
    try (var up = conn.prepareStatement(
        "INSERT INTO p14_exploration_unlock"
            + "(character_id,entry_key,progress,target,unlocked,unlocked_at_ms,updated_at_ms) "
            + "VALUES(?,?,?,?,?,?,?) ON CONFLICT(character_id,entry_key) DO UPDATE SET "
            + "progress=excluded.progress, target=excluded.target, unlocked=excluded.unlocked, "
            + "unlocked_at_ms=excluded.unlocked_at_ms, updated_at_ms=excluded.updated_at_ms")) {
      up.setLong(1, characterId);
      up.setString(2, key);
      up.setInt(3, newProgress);
      up.setInt(4, effectiveTarget);
      up.setInt(5, unlocked ? 1 : 0);
      up.setLong(6, unlockedAt);
      up.setLong(7, nowMs);
      up.executeUpdate();
    }
    return new UnlockProgress(characterId, key, newProgress, effectiveTarget, unlocked, unlockedAt, nowMs);
  }

  private static boolean hasUnlockTable(Connection conn) throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p14_exploration_unlock'")) {
      try (var rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public List<UnlockProgress> loadUnlockProgress(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0) {
      throw new IllegalArgumentException("Positive characterId required");
    }
    if (!hasUnlockTable(conn)) {
      return List.of();
    }
    List<UnlockProgress> out = new ArrayList<>();
    try (var ps = conn.prepareStatement(
        "SELECT entry_key, progress, target, unlocked, unlocked_at_ms, updated_at_ms "
            + "FROM p14_exploration_unlock WHERE character_id = ? ORDER BY entry_key ASC")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new UnlockProgress(
              characterId, rs.getString(1), rs.getInt(2), rs.getInt(3),
              rs.getInt(4) != 0, rs.getLong(5), rs.getLong(6)));
        }
      }
    }
    return List.copyOf(out);
  }

  public int countUnlocked(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0) {
      throw new IllegalArgumentException("Positive characterId required");
    }
    if (!hasUnlockTable(conn)) {
      return 0;
    }
    try (var ps = conn.prepareStatement(
        "SELECT COUNT(*) FROM p14_exploration_unlock WHERE character_id = ? AND unlocked = 1")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }
}
