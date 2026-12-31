// 【模块职责】维护账号共享图鉴层与角色独享纹章层双层被动缓存，以单调版本戳 CAS 杜绝切角串号与旧快照覆盖。
// 【上游入口与下游输出】只读委派 CollectionPassiveService 与 L013PassiveFingerprints，输出确定性合并面板属性。
// 【线程模型与不变量】线程安全 ConcurrentHashMap + compute 原子比对单调 epoch；所有缓存快照均不可变，合并函数无副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整缓存键、版本戳或合并逻辑后复跑 L013PassiveCacheIsolationTest。
package org.jfzr.expansion.l013;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.expansion.l013.L013PassiveFingerprints.CharacterSnapshotData;
import org.jfzr.feature.CollectionPassiveService;

/**
 * Dual-layer scoped passive bonus cache with monotonic epoch CAS commits:
 * <ul>
 *   <li>Account-shared collection layer: {@code (dbFile, resourceRoot, accountId, accountEpoch)}
 *   <li>Character-exclusive crest layer:
 *       {@code (dbFile, resourceRoot, accountId, characterId, charEpoch)}
 * </ul>
 */
public final class L013ScopedPassiveCache {
  private static final int MAX_EPOCH_RETRIES = 4;
  private static final L013ScopedPassiveCache SHARED = new L013ScopedPassiveCache();

  public record AccountLayerKey(Path dbFile, Path resourceRoot, long accountId) {}

  public record AccountLayerStamp(
      Path dbFile, Path resourceRoot, long accountId, long accountEpoch, long contentFingerprint) {}

  public record CharacterLayerKey(
      Path dbFile, Path resourceRoot, long accountId, long characterId) {}

  public record CharacterLayerStamp(
      Path dbFile,
      Path resourceRoot,
      long accountId,
      long characterId,
      long charEpoch,
      long contentFingerprint) {}

  public record ScopedBonusSnapshot(
      long accountId,
      long characterId,
      long accountEpoch,
      long charEpoch,
      Map<String, Double> accountLayer,
      Map<String, Double> characterLayer,
      Map<String, Double> merged) {}

  public record CacheMetrics(
      long accountHits,
      long accountMisses,
      long characterHits,
      long characterMisses,
      long staleWritesRejected) {}

  private record AccountEntry(AccountLayerStamp stamp, Map<String, Double> bonuses) {}

  private record CharacterEntry(CharacterLayerStamp stamp, Map<String, Double> bonuses) {}

  private record CharacterEpochKey(long accountId, long characterId) {}

  private final ConcurrentHashMap<AccountLayerKey, AccountEntry> accountCache =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<CharacterLayerKey, CharacterEntry> characterCache =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, AtomicLong> accountEpochs = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<CharacterEpochKey, AtomicLong> characterEpochs =
      new ConcurrentHashMap<>();

  private final AtomicLong accountHits = new AtomicLong();
  private final AtomicLong accountMisses = new AtomicLong();
  private final AtomicLong characterHits = new AtomicLong();
  private final AtomicLong characterMisses = new AtomicLong();
  private final AtomicLong staleWritesRejected = new AtomicLong();

  public L013ScopedPassiveCache() {}

  public static L013ScopedPassiveCache shared() {
    return SHARED;
  }

  public long accountEpoch(long accountId) {
    if (accountId <= 0) {
      return 0L;
    }
    AtomicLong ref = accountEpochs.get(accountId);
    return ref == null ? 0L : ref.get();
  }

  public long characterEpoch(long accountId, long characterId) {
    if (accountId <= 0 || characterId <= 0) {
      return 0L;
    }
    AtomicLong ref = characterEpochs.get(new CharacterEpochKey(accountId, characterId));
    return ref == null ? 0L : ref.get();
  }

  public CacheMetrics metrics() {
    return new CacheMetrics(
        accountHits.get(),
        accountMisses.get(),
        characterHits.get(),
        characterMisses.get(),
        staleWritesRejected.get());
  }

  public long onCollectionChanged(long accountId) {
    if (accountId <= 0) {
      return 0L;
    }
    long nextEpoch =
        accountEpochs.computeIfAbsent(accountId, ignored -> new AtomicLong()).incrementAndGet();
    accountCache.keySet().removeIf(key -> key.accountId() == accountId);
    CollectionPassiveService.invalidateAccount(accountId);
    return nextEpoch;
  }

  public long onCharacterCrestChanged(long accountId, long characterId) {
    if (accountId <= 0 || characterId <= 0) {
      return 0L;
    }
    CharacterEpochKey epochKey = new CharacterEpochKey(accountId, characterId);
    long nextEpoch =
        characterEpochs.computeIfAbsent(epochKey, ignored -> new AtomicLong()).incrementAndGet();
    characterCache
        .keySet()
        .removeIf(key -> key.accountId() == accountId && key.characterId() == characterId);
    return nextEpoch;
  }

  public void onCharacterSwitch(
      long accountId, long previousCharacterId, long nextCharacterId) {
    if (accountId <= 0) {
      return;
    }
    if (previousCharacterId > 0) {
      onCharacterCrestChanged(accountId, previousCharacterId);
    }
    if (nextCharacterId > 0 && nextCharacterId != previousCharacterId) {
      onCharacterCrestChanged(accountId, nextCharacterId);
    }
  }

  public void invalidateAll() {
    for (AtomicLong epoch : accountEpochs.values()) {
      epoch.incrementAndGet();
    }
    for (AtomicLong epoch : characterEpochs.values()) {
      epoch.incrementAndGet();
    }
    accountCache.clear();
    characterCache.clear();
    CollectionPassiveService.invalidateAll();
  }

  public Map<String, Double> resolveMergedBonuses(
      Database db, String resourceRoot, long characterId) {
    return resolveSnapshot(db, resourceRoot, characterId).merged();
  }

  public ScopedBonusSnapshot resolveSnapshot(Database db, String resourceRoot, long characterId) {
    if (db == null || characterId <= 0) {
      return new ScopedBonusSnapshot(0L, characterId, 0L, 0L, Map.of(), Map.of(), Map.of());
    }
    Path dbFile = db.file().toAbsolutePath().normalize();
    Path rootPath = normalizeRoot(resourceRoot);
    long accountId = L013PassiveFingerprints.resolveAccountId(db, characterId);
    if (accountId <= 0) {
      return new ScopedBonusSnapshot(0L, characterId, 0L, 0L, Map.of(), Map.of(), Map.of());
    }
    AccountEntry accountEntry =
        resolveAccountLayer(db, dbFile, resourceRoot, rootPath, accountId, characterId);
    CharacterEntry characterEntry =
        resolveCharacterLayer(db, dbFile, rootPath, accountId, characterId);
    L013CrestPassiveAggregator.markCrestAppliedInScope();
    Map<String, Double> merged = mergeLayers(accountEntry.bonuses(), characterEntry.bonuses());
    return new ScopedBonusSnapshot(
        accountId,
        characterId,
        accountEntry.stamp().accountEpoch(),
        characterEntry.stamp().charEpoch(),
        accountEntry.bonuses(),
        characterEntry.bonuses(),
        merged);
  }

  public boolean commitAccountSnapshot(
      AccountLayerStamp candidateStamp, Map<String, Double> bonuses) {
    Objects.requireNonNull(candidateStamp, "candidateStamp");
    Objects.requireNonNull(bonuses, "bonuses");
    if (candidateStamp.accountId() <= 0 || candidateStamp.accountEpoch() < 0) {
      return false;
    }
    AccountLayerKey key =
        new AccountLayerKey(
            candidateStamp.dbFile(), candidateStamp.resourceRoot(), candidateStamp.accountId());
    Map<String, Double> immutable = Map.copyOf(bonuses);
    AtomicBoolean accepted = new AtomicBoolean(false);
    accountCache.compute(
        key,
        (unused, existing) -> {
          if (isAccountStampStale(existing, candidateStamp)) {
            staleWritesRejected.incrementAndGet();
            return existing;
          }
          accepted.set(true);
          return new AccountEntry(candidateStamp, immutable);
        });
    return accepted.get();
  }

  public boolean commitCharacterSnapshot(
      CharacterLayerStamp candidateStamp, Map<String, Double> bonuses) {
    Objects.requireNonNull(candidateStamp, "candidateStamp");
    Objects.requireNonNull(bonuses, "bonuses");
    if (candidateStamp.accountId() <= 0
        || candidateStamp.characterId() <= 0
        || candidateStamp.charEpoch() < 0) {
      return false;
    }
    CharacterLayerKey key =
        new CharacterLayerKey(
            candidateStamp.dbFile(),
            candidateStamp.resourceRoot(),
            candidateStamp.accountId(),
            candidateStamp.characterId());
    Map<String, Double> immutable = Map.copyOf(bonuses);
    AtomicBoolean accepted = new AtomicBoolean(false);
    characterCache.compute(
        key,
        (unused, existing) -> {
          if (isCharacterStampStale(existing, candidateStamp)) {
            staleWritesRejected.incrementAndGet();
            return existing;
          }
          accepted.set(true);
          return new CharacterEntry(candidateStamp, immutable);
        });
    return accepted.get();
  }

  public static Map<String, Double> mergeLayers(
      Map<String, Double> accountLayer, Map<String, Double> characterLayer) {
    if ((accountLayer == null || accountLayer.isEmpty())
        && (characterLayer == null || characterLayer.isEmpty())) {
      return Map.of();
    }
    TreeMap<String, Double> totals = new TreeMap<>();
    accumulateLayer(totals, accountLayer);
    accumulateLayer(totals, characterLayer);
    return Collections.unmodifiableMap(new LinkedHashMap<>(totals));
  }

  private static void accumulateLayer(Map<String, Double> totals, Map<String, Double> layer) {
    if (layer == null || layer.isEmpty()) {
      return;
    }
    for (Map.Entry<String, Double> entry : layer.entrySet()) {
      String key = entry.getKey();
      Double value = entry.getValue();
      if (key == null || value == null || !Double.isFinite(value) || value == 0.0) {
        continue;
      }
      totals.merge(key, value, L013PassiveFingerprints::finiteSum);
    }
  }

  private AccountEntry resolveAccountLayer(
      Database db,
      Path dbFile,
      String resourceRoot,
      Path rootPath,
      long accountId,
      long characterId) {
    AccountLayerKey key = new AccountLayerKey(dbFile, rootPath, accountId);
    for (int attempt = 0; attempt < MAX_EPOCH_RETRIES; attempt++) {
      long epochBefore = accountEpoch(accountId);
      long fingerprint = L013PassiveFingerprints.readAccountFingerprint(db, accountId);
      AccountEntry cached = accountCache.get(key);
      if (matchesAccount(cached, epochBefore, fingerprint)) {
        accountHits.incrementAndGet();
        return cached;
      }
      accountMisses.incrementAndGet();
      Map<String, Double> computed = computeAccountLayerBonuses(db, resourceRoot, characterId);
      AccountLayerStamp stamp =
          new AccountLayerStamp(dbFile, rootPath, accountId, epochBefore, fingerprint);
      if (commitAccountSnapshot(stamp, computed)) {
        return new AccountEntry(stamp, computed);
      }
    }
    long finalEpoch = accountEpoch(accountId);
    long finalFingerprint = L013PassiveFingerprints.readAccountFingerprint(db, accountId);
    Map<String, Double> computed = computeAccountLayerBonuses(db, resourceRoot, characterId);
    AccountLayerStamp stamp =
        new AccountLayerStamp(dbFile, rootPath, accountId, finalEpoch, finalFingerprint);
    return new AccountEntry(stamp, computed);
  }

  private static Map<String, Double> computeAccountLayerBonuses(
      Database db, String resourceRoot, long characterId) {
    Map<String, Double> base =
        L013CrestPassiveAggregator.baseCollectionBonuses(db, resourceRoot, characterId);
    Map<String, Double> crest =
        L013CrestPassiveAggregator.crestAdvancementBonuses(db, characterId);
    return mergeLayers(base, crest);
  }

  private CharacterEntry resolveCharacterLayer(
      Database db, Path dbFile, Path rootPath, long accountId, long characterId) {
    CharacterLayerKey key = new CharacterLayerKey(dbFile, rootPath, accountId, characterId);
    for (int attempt = 0; attempt < MAX_EPOCH_RETRIES; attempt++) {
      long epochBefore = characterEpoch(accountId, characterId);
      CharacterSnapshotData fresh =
          L013PassiveFingerprints.readCharacterLayerData(db, accountId, characterId);
      CharacterEntry cached = characterCache.get(key);
      if (matchesCharacter(cached, epochBefore, fresh.fingerprint())) {
        characterHits.incrementAndGet();
        return cached;
      }
      characterMisses.incrementAndGet();
      CharacterLayerStamp stamp =
          new CharacterLayerStamp(
              dbFile, rootPath, accountId, characterId, epochBefore, fresh.fingerprint());
      if (commitCharacterSnapshot(stamp, fresh.bonuses())) {
        return new CharacterEntry(stamp, fresh.bonuses());
      }
    }
    long finalEpoch = characterEpoch(accountId, characterId);
    CharacterSnapshotData fresh =
        L013PassiveFingerprints.readCharacterLayerData(db, accountId, characterId);
    CharacterLayerStamp stamp =
        new CharacterLayerStamp(
            dbFile, rootPath, accountId, characterId, finalEpoch, fresh.fingerprint());
    return new CharacterEntry(stamp, fresh.bonuses());
  }

  private boolean isAccountStampStale(AccountEntry existing, AccountLayerStamp candidate) {
    long liveEpoch = accountEpoch(candidate.accountId());
    if (candidate.accountEpoch() < liveEpoch) {
      return true;
    }
    return existing != null && existing.stamp().accountEpoch() > candidate.accountEpoch();
  }

  private boolean isCharacterStampStale(CharacterEntry existing, CharacterLayerStamp candidate) {
    long liveEpoch = characterEpoch(candidate.accountId(), candidate.characterId());
    if (candidate.charEpoch() < liveEpoch) {
      return true;
    }
    return existing != null && existing.stamp().charEpoch() > candidate.charEpoch();
  }

  private static boolean matchesAccount(
      AccountEntry cached, long expectedEpoch, long fingerprint) {
    return cached != null
        && cached.stamp().accountEpoch() == expectedEpoch
        && cached.stamp().contentFingerprint() == fingerprint;
  }

  private static boolean matchesCharacter(
      CharacterEntry cached, long expectedEpoch, long fingerprint) {
    return cached != null
        && cached.stamp().charEpoch() == expectedEpoch
        && cached.stamp().contentFingerprint() == fingerprint;
  }

  private static Path normalizeRoot(String resourceRoot) {
    if (resourceRoot == null || resourceRoot.isBlank()) {
      return Path.of("");
    }
    return Path.of(resourceRoot).toAbsolutePath().normalize();
  }
}
