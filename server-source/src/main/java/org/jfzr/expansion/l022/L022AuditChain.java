// 【模块职责】维护有界环形 SHA-256 哈希链审计日志，防篡改记录 GM 天气预览操作与越权拒绝事件。
// 【上游入口与下游输出】由 L022GmWeatherPreviewController 追加事件，供 L022WeatherObservabilityView 只读导出与完整性校验。
// 【线程模型与不变量】内部锁串行化追加与快照，最大容量恒为 256 条；窗口内相邻条目的 prevHash 与序号严格连续。
// 【安全修改指南】不得破坏 length-prefixed 哈希拼接格式或放宽容量上限；修改后运行 L022GmPreviewRbacTest。
package org.jfzr.expansion.l022;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class L022AuditChain {
  public static final int MAX_ENTRIES = 256;
  public static final String GENESIS_HASH = "0".repeat(64);

  public record AuditEntry(
      long sequence,
      long epochMs,
      String actorId,
      String roleName,
      boolean fromPlayerChannel,
      String action,
      String outcome,
      int statusCode,
      String detail,
      String prevHash,
      String entryHash) {
    public Map<String, Object> toReadOnlyMap() {
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("sequence", sequence);
      map.put("epochMs", epochMs);
      map.put("actorId", actorId);
      map.put("roleName", roleName);
      map.put("fromPlayerChannel", fromPlayerChannel);
      map.put("action", action);
      map.put("outcome", outcome);
      map.put("statusCode", statusCode);
      map.put("detail", detail);
      map.put("prevHash", prevHash);
      map.put("entryHash", entryHash);
      return Collections.unmodifiableMap(map);
    }
  }

  private final Object lock = new Object();
  private final ArrayDeque<AuditEntry> ring = new ArrayDeque<>(MAX_ENTRIES);
  private long nextSequence = 1L;
  private String lastHash = GENESIS_HASH;

  public AuditEntry append(
      long epochMs,
      String actorId,
      String roleName,
      boolean fromPlayerChannel,
      String action,
      String outcome,
      int statusCode,
      String detail) {
    String safeActor = sanitize(actorId, "anonymous", 64);
    String safeRole = sanitize(roleName, "NONE", 32);
    String safeAction = sanitize(action, "UNKNOWN", 32);
    String safeOutcome = sanitize(outcome, "UNKNOWN", 32);
    String safeDetail = sanitize(detail, "", 240);

    synchronized (lock) {
      long seq = nextSequence++;
      String prev = lastHash;
      String hash =
          computeEntryHash(
              seq, epochMs, safeActor, safeRole, fromPlayerChannel, safeAction, safeOutcome,
              statusCode, safeDetail, prev);
      AuditEntry entry =
          new AuditEntry(
              seq, epochMs, safeActor, safeRole, fromPlayerChannel, safeAction, safeOutcome,
              statusCode, safeDetail, prev, hash);
      if (ring.size() >= MAX_ENTRIES) {
        ring.pollFirst();
      }
      ring.addLast(entry);
      lastHash = hash;
      return entry;
    }
  }

  public List<AuditEntry> snapshotEntries() {
    synchronized (lock) {
      return List.copyOf(ring);
    }
  }

  public List<Map<String, Object>> exportReadOnlyMaps() {
    List<AuditEntry> entries = snapshotEntries();
    List<Map<String, Object>> out = new ArrayList<>(entries.size());
    for (AuditEntry entry : entries) {
      out.add(entry.toReadOnlyMap());
    }
    return Collections.unmodifiableList(out);
  }

  public int size() {
    synchronized (lock) {
      return ring.size();
    }
  }

  public long totalRecordedCount() {
    synchronized (lock) {
      return nextSequence - 1L;
    }
  }

  public boolean verifyChain() {
    return verifyEntries(snapshotEntries());
  }

  public static boolean verifyEntries(List<AuditEntry> entries) {
    if (entries == null) {
      return false;
    }
    if (entries.isEmpty()) {
      return true;
    }
    AuditEntry previous = null;
    for (AuditEntry entry : entries) {
      if (!isSingleEntryValid(entry, previous)) {
        return false;
      }
      previous = entry;
    }
    return true;
  }

  private static boolean isSingleEntryValid(AuditEntry entry, AuditEntry previous) {
    if (entry == null) {
      return false;
    }
    if (previous == null) {
      if (entry.sequence() == 1L && !GENESIS_HASH.equals(entry.prevHash())) {
        return false;
      }
    } else if (entry.sequence() != previous.sequence() + 1L
        || !previous.entryHash().equals(entry.prevHash())) {
      return false;
    }
    String expected =
        computeEntryHash(
            entry.sequence(),
            entry.epochMs(),
            entry.actorId(),
            entry.roleName(),
            entry.fromPlayerChannel(),
            entry.action(),
            entry.outcome(),
            entry.statusCode(),
            entry.detail(),
            entry.prevHash());
    return expected.equals(entry.entryHash());
  }

  private static String computeEntryHash(
      long sequence,
      long epochMs,
      String actorId,
      String roleName,
      boolean fromPlayerChannel,
      String action,
      String outcome,
      int statusCode,
      String detail,
      String prevHash) {
    StringBuilder payload = new StringBuilder(256);
    appendField(payload, Long.toString(sequence));
    appendField(payload, Long.toString(epochMs));
    appendField(payload, actorId);
    appendField(payload, roleName);
    appendField(payload, Boolean.toString(fromPlayerChannel));
    appendField(payload, action);
    appendField(payload, outcome);
    appendField(payload, Integer.toString(statusCode));
    appendField(payload, detail);
    appendField(payload, prevHash);
    return sha256Hex(payload.toString());
  }

  private static void appendField(StringBuilder sb, String value) {
    String safe = value == null ? "" : value;
    sb.append(safe.length()).append(':').append(safe).append('|');
  }

  private static String sha256Hex(String input) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] bytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder(bytes.length * 2);
      for (byte b : bytes) {
        hex.append(Character.forDigit((b >> 4) & 0xF, 16));
        hex.append(Character.forDigit(b & 0xF, 16));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException err) {
      throw new IllegalStateException("SHA-256 unavailable in JVM", err);
    }
  }

  private static String sanitize(String raw, String fallback, int maxLen) {
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    String cleaned = raw.strip().replace('\r', ' ').replace('\n', ' ');
    if (cleaned.length() > maxLen) {
      return cleaned.substring(0, maxLen);
    }
    return cleaned;
  }
}
