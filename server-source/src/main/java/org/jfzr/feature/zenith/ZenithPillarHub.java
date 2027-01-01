/* 【模块职责】统一托管 Phase 14 全部 23 座圣柱的服务端运行实例与只读健康状态快照。
 * 【上游入口与下游输出】由 GameContext 初始化并持有，向处理器及 AdminControlPlane(/api/view?view=zenith) 提供查询。
 * 【线程模型与不变量】所有子服务均为不可变或内部线程安全；缺失可选 XML 时优雅降级，绝不阻断开服。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅暴露只读状态投影，严禁通过此中枢执行写库或修改原版资源。
 */

package org.jfzr.feature.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Locale;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ZenithPillarHub {
  private enum ExplorationState {
    INITIALIZING,
    ACTIVE,
    FAILED
  }

  public enum NativeKernelMode {
    JAVA_AUTHORITATIVE_FALLBACK,
    NATIVE_ACTIVE,
    CIRCUIT_OPEN_FALLBACK
  }

  public record NativeKernelSnapshot(
      NativeKernelMode mode,
      int expectedAbiVersion,
      int detectedAbiVersion,
      String fallbackReason,
      int tripCount,
      String authoritativePath) {
    public boolean isJavaFallback() {
      return mode != NativeKernelMode.NATIVE_ACTIVE;
    }
  }

  public static final class NativePhysicsKernelGuard {
    public static final int DEFAULT_EXPECTED_ABI_VERSION = 1;
    public static final String JAVA_AUTHORITATIVE_PATH =
        "org.jfzr.physics.geometry+org.jfzr.physics.fluid";

    private final AtomicReference<NativeKernelSnapshot> state;

    public NativePhysicsKernelGuard() {
      this(DEFAULT_EXPECTED_ABI_VERSION);
    }

    public NativePhysicsKernelGuard(int expectedAbiVersion) {
      if (expectedAbiVersion <= 0) {
        throw new IllegalArgumentException("expectedAbiVersion must be positive");
      }
      this.state = new AtomicReference<>(new NativeKernelSnapshot(
          NativeKernelMode.JAVA_AUTHORITATIVE_FALLBACK,
          expectedAbiVersion,
          0,
          "native_library_not_loaded",
          0,
          JAVA_AUTHORITATIVE_PATH));
    }

    public NativeKernelSnapshot snapshot() {
      return state.get();
    }

    public boolean verifyNativeAbi(int expected, int actual) {
      boolean matched = expected > 0 && actual > 0 && expected == actual;
      state.updateAndGet(prev -> {
        if (matched) {
          return new NativeKernelSnapshot(
              NativeKernelMode.NATIVE_ACTIVE,
              expected,
              actual,
              "none",
              prev.tripCount(),
              "native_abi_v" + actual);
        }
        int retainedExpected = expected > 0 ? expected : prev.expectedAbiVersion();
        String reason = "abi_mismatch(expected=" + expected + ",actual=" + actual + ")";
        return new NativeKernelSnapshot(
            NativeKernelMode.CIRCUIT_OPEN_FALLBACK,
            retainedExpected,
            actual,
            reason,
            prev.tripCount() + 1,
            JAVA_AUTHORITATIVE_PATH);
      });
      return matched;
    }

    public NativeKernelSnapshot recordNativeFailure(String reason) {
      String safeReason = (reason == null || reason.isBlank()) ? "native_failure" : reason;
      return state.updateAndGet(prev -> new NativeKernelSnapshot(
          NativeKernelMode.CIRCUIT_OPEN_FALLBACK,
          prev.expectedAbiVersion(),
          prev.detectedAbiVersion(),
          safeReason,
          prev.tripCount() + 1,
          JAVA_AUTHORITATIVE_PATH));
    }

    public NativeKernelSnapshot recordNativeLinkageError(LinkageError error) {
      String detail = error == null ? "linkage_error" : "linkage_error:" + errorSummary(error);
      return recordNativeFailure(detail);
    }
  }

  /** Optional data-only hint table. A hint never opens a gate or approves movement. */
  public static org.jfzr.physics.StagePreloadHintService openStagePreloadHints(
      java.nio.file.Path table, String sha256) throws Exception {
    return org.jfzr.physics.StagePreloadHintService.load(table, sha256);
  }

  private static final Logger log = LoggerFactory.getLogger(ZenithPillarHub.class);
  private static final AtomicReference<ZenithPillarHub> ACTIVE_HUB = new AtomicReference<>();

  private final Path resourceRoot;
  private final Thread prewarmThread;
  private volatile boolean detached;
  private volatile ExplorationState explorationState = ExplorationState.INITIALIZING;
  private volatile ExplorationEffectCatalogService explorationCatalog;
  private volatile String explorationError;
  private final SpatialAoiGrid<Long> aoiGrid = new SpatialAoiGrid<>(24.0);
  private final EndlessRiftSessionService endlessRift = new EndlessRiftSessionService();
  private final TownWeatherClockService townWeather = new TownWeatherClockService();
  private final AltSquadCompanionService altSquad = new AltSquadCompanionService();
  private final BuildcraftSynergyService buildcraft = new BuildcraftSynergyService();
  private final DojoAndQolService dojoQol = new DojoAndQolService();
  private final TimeTravelBlackboxService blackbox = new TimeTravelBlackboxService(600);
  private final CrossLevelBalanceEngine crossLevel;
  private final BossAvatarEncounterService bossAvatar;
  private final ReturneeWishlistService returneeWishlist;
  private final Map<String, String> pillar21LoadErrors;
  private final StyleDirectorEngine styleDirector = new StyleDirectorEngine();
  private final NativePhysicsKernelGuard nativePhysicsGuard = new NativePhysicsKernelGuard();

  private ZenithPillarHub(Path resourceRoot, ExplorationEffectCatalogService explorationCatalog,
      CrossLevelBalanceEngine crossLevel, BossAvatarEncounterService bossAvatar,
      ReturneeWishlistService returneeWishlist, Map<String, String> pillar21LoadErrors) {
    this.resourceRoot = resourceRoot;
    this.explorationCatalog = explorationCatalog;
    if (explorationCatalog != null) {
      this.explorationState = ExplorationState.ACTIVE;
    }
    this.crossLevel = crossLevel;
    this.bossAvatar = bossAvatar;
    this.returneeWishlist = returneeWishlist;
    this.pillar21LoadErrors = Map.copyOf(pillar21LoadErrors);
    this.prewarmThread = new Thread(this::prewarmExplorationCatalog, "zenith-effect-index");
    this.prewarmThread.setDaemon(true);
  }

  public static ZenithPillarHub create(Path resourceRoot) {
    ZenithPillarHub hub = buildHub(resourceRoot);
    ZenithPillarHub previous = ACTIVE_HUB.getAndSet(hub);
    if (previous != null) {
      previous.detachIfActive();
    }
    hub.prewarmThread.start();
    return hub;
  }

  public static ZenithPillarHub createUnstarted(Path resourceRoot) {
    return buildHub(resourceRoot);
  }

  private static ZenithPillarHub buildHub(Path resourceRoot) {
    if (resourceRoot == null) {
      throw new IllegalArgumentException("resourceRoot must not be null");
    }
    Map<String, String> loadErrors = new LinkedHashMap<>();
    Path dbDir = resourceRoot.resolve("Common").resolve("Database");
    CrossLevelBalanceEngine cl = loadOptionalService(
        dbDir.resolve("StageCorrectSettingInfo.xml"), "crossLevel", "CrossLevel", loadErrors,
        () -> CrossLevelBalanceEngine.loadFromResourceRoot(resourceRoot));
    BossAvatarEncounterService ba = loadOptionalService(
        dbDir.resolve("RoleCombatInfo.xml"), "bossAvatar", "BossAvatar", loadErrors,
        () -> BossAvatarEncounterService.loadFromResourceRoot(resourceRoot));
    ReturneeWishlistService rw = loadOptionalService(
        dbDir.resolve("ReturneeInfo.xml"), "returnee", "ReturneeWishlist", loadErrors,
        () -> ReturneeWishlistService.loadFromResourceRoot(resourceRoot));
    return new ZenithPillarHub(resourceRoot, null, cl, ba, rw, loadErrors);
  }

  private static <T> T loadOptionalService(
      Path file, String key, String label, Map<String, String> loadErrors, Callable<T> loader) {
    if (!Files.isRegularFile(file)) {
      return null;
    }
    try {
      return loader.call();
    } catch (Exception | LinkageError e) {
      String summary = errorSummary(e);
      loadErrors.put(key, summary);
      log.warn("[zenith] {} load skipped: {}", label, summary);
      return null;
    }
  }

  public static List<Map<String, Object>> activeStatusRows() {
    ZenithPillarHub hub = ACTIVE_HUB.get();
    return hub == null ? List.of() : hub.pillarStatusRows();
  }

  public void detachIfActive() {
    this.detached = true;
    ACTIVE_HUB.compareAndSet(this, null);
    this.prewarmThread.interrupt();
  }

  public boolean isDetached() {
    return this.detached;
  }

  public NativePhysicsKernelGuard nativePhysicsGuard() {
    return this.nativePhysicsGuard;
  }

  public Map<String, String> pillar21LoadErrors() {
    return this.pillar21LoadErrors;
  }

  Thread prewarmThread() {
    return prewarmThread;
  }

  private void prewarmExplorationCatalog() {
    if (this.detached || Thread.currentThread().isInterrupted()) {
      return;
    }
    explorationCatalog();
  }

  public ExplorationEffectCatalogService explorationCatalog() {
    return resolveExplorationCatalog(
        () -> ExplorationEffectCatalogService.scan(this.resourceRoot));
  }

  public ExplorationEffectCatalogService resolveExplorationCatalog(
      Callable<ExplorationEffectCatalogService> scanner) {
    if (scanner == null) {
      throw new IllegalArgumentException("scanner must not be null");
    }
    if (this.detached) {
      return null;
    }
    ExplorationState state = this.explorationState;
    if (state == ExplorationState.ACTIVE) {
      return this.explorationCatalog;
    }
    if (state == ExplorationState.FAILED) {
      return null;
    }
    synchronized (this) {
      if (this.detached || Thread.currentThread().isInterrupted()) {
        return null;
      }
      if (this.explorationState == ExplorationState.ACTIVE) {
        return this.explorationCatalog;
      }
      if (this.explorationState == ExplorationState.FAILED) {
        return null;
      }
      try {
        ExplorationEffectCatalogService scanned = scanner.call();
        if (this.detached) {
          return null;
        }
        this.explorationCatalog = scanned;
        this.explorationState = ExplorationState.ACTIVE;
        return scanned;
      } catch (Exception | LinkageError e) {
        if (this.detached) {
          return null;
        }
        this.explorationError = errorSummary(e);
        this.explorationState = ExplorationState.FAILED;
        log.warn("[zenith] ExplorationEffectCatalog fallback: {}", this.explorationError);
        return null;
      }
    }
  }
  public SpatialAoiGrid<Long> aoiGrid() {
    return aoiGrid;
  }
  public EndlessRiftSessionService endlessRift() {
    return endlessRift;
  }
  public TownWeatherClockService townWeather() {
    return townWeather;
  }
  public AltSquadCompanionService altSquad() {
    return altSquad;
  }
  public BuildcraftSynergyService buildcraft() {
    return buildcraft;
  }
  /** 打开机主指定且独立核验的原表攻略目录；中枢不持有玩家收藏或装备。 */
  public static org.jfzr.feature.zenith.guides.StockBuildCatalog openRegisteredBuildBook(
      Path file, String digest) throws java.io.IOException, java.sql.SQLException {
    return new org.jfzr.feature.zenith.guides.StockBuildCatalog(file, digest);
  }
  public DojoAndQolService dojoQol() {
    return dojoQol;
  }
  public TimeTravelBlackboxService blackbox() {
    return blackbox;
  }
  public CrossLevelBalanceEngine crossLevel() {
    return crossLevel;
  }
  public BossAvatarEncounterService bossAvatar() {
    return bossAvatar;
  }
  public ReturneeWishlistService returneeWishlist() {
    return returneeWishlist;
  }
  public StyleDirectorEngine styleDirector() {
    return styleDirector;
  }

  public TownWeatherClockService.ZoneWeatherBuff townZoneBuff(String zoneId, long epochMillis) {
    return townWeather.queryZoneBuff(zoneId, epochMillis);
  }

  public TownWeatherClockService.ZoneWeatherBuff townZoneBuffNow(String zoneId) {
    return townWeather.queryZoneBuffNow(zoneId);
  }

  public List<Map<String, Object>> pillarStatusRows() {
    boolean isDetached = this.detached;
    TownWeatherClockService.TownAtmosphere atmo = townWeather.sampleNow();
    ExplorationState expState = this.explorationState;
    NativeKernelSnapshot nativeSnap = this.nativePhysicsGuard.snapshot();
    String managedStatus = isDetached ? "DETACHED" : "ACTIVE";
    String p1Detail = isDetached
        ? "ZenithPillarHub detached"
        : "ZenithPillarHub wired in GameContext";
    String expStatus = isDetached ? "DETACHED" : explorationStatus(expState);
    String expDetail = isDetached ? "detached" : explorationDetail(expState);
    String p21Status = isDetached ? "DETACHED" : pillar21Status();
    String p21Detail = pillar21Detail();
    String nativeStatus = isDetached ? "DETACHED" : nativeSnap.mode().name();
    List<Map<String, Object>> rows = new ArrayList<>(23);
    addRow(rows, "I", "Architecture & Maintainability", managedStatus, p1Detail);
    addRow(rows, "II", "Open Boundary & Effect Autofill", expStatus, expDetail);
    addRow(rows, "III", "Sub-second Streaming & Preload", managedStatus, "CHD+StagePreloadCache");
    addRow(rows, "IV", "240Hz Curl VFX & Hitstop", nativeStatus,
        nativePhysicsDetail("terrain_sparks.dll+hitstop", nativeSnap, isDetached));
    addRow(rows, "V", "Next-Gen Physics & Cloth", nativeStatus,
        nativePhysicsDetail("kritika_phys_next.dll+AVX2", nativeSnap, isDetached));
    addRow(rows, "VI", "HD Mesh Remaster & DQS", "CLIENT_PIPELINE", "Oct16+QEM8+DQS CLI");
    addRow(rows, "VII", "Optics Super-Res & Cel", "CLIENT_SHADER", "HLSL+TAA+Cel+Shadow");
    addRow(rows, "VIII", "Hardware MPC & Profiles", "CLIENT_RUNTIME", "MPC Frame Pacing Tuner");
    addRow(rows, "IX", "Cross-Platform Runtimes", managedStatus, "Win/Android/Linux/macOS");
    addRow(rows, "X", "AOI Network & FairPlay", managedStatus, "SpatialAoiGrid(24m)+FairPlay");
    addRow(rows, "XI", "Low-P2W Equilibrium Economy", managedStatus,
        "CareerMonteCarlo+EconomyWorkbench");
    addRow(rows, "XII", "Endless Rift WFC & Fisher AI", managedStatus, "RiftPreview+FisherPolicy");
    addRow(rows, "XIII", "Action Camera & Coulomb HUD", "CLIENT_NATIVE", "WhiskerArm+DualFocus+HUD");
    addRow(rows, "XIV", "568 Stages & World Boss", managedStatus,
        "UniversalStageCatalog+WorldBoss");
    addRow(rows, "XV", "Town Clock Weather & 16-Locale", managedStatus,
        "weather=" + atmo.weather() + ",locales=" + Locale.SUPPORTED_LOCALES.size());
    addRow(rows, "XVI", "Alt Squad, Mount Lean & Pet", managedStatus, "1-3 Alts+Banking+Magnet");
    addRow(rows, "XVII", "12D Buildcraft & Oklab Dye", managedStatus, "Stat-Appearance Decoupled");
    addRow(rows, "XVIII", "Dojo, Anti-Salvage & Restart", managedStatus,
        "Presets+VaultLock+DojoDPS");
    addRow(rows, "XIX", "3D Spatial Audio & Wet Town", "CLIENT_NATIVE", "zenith_audio_mixer.dll");
    addRow(rows, "XX", "Time-Travel Blackbox & Ghost", managedStatus,
        "600-frame Ring Rewind+Fork");
    addRow(rows, "XXI", "CrossLevel, BossAvatar & Returnee", p21Status, p21Detail);
    addRow(rows, "XXII", "Shannon Style Director & SDF", managedStatus,
        "D-SSS Entropy+SDF Telegraph");
    addRow(rows, "XXIII", "8K Photo Studio & 16-Lang UI", "CLIENT_STUDIO", "Tiled8K+StudioCamera");
    return List.copyOf(rows);
  }

  private String pillar21Detail() {
    String base = "crossLevel=" + (crossLevel != null) + ",bossAvatar=" + (bossAvatar != null)
        + ",returnee=" + (returneeWishlist != null);
    if (pillar21LoadErrors.isEmpty()) {
      return base;
    }
    return base + ",errors=" + pillar21LoadErrors;
  }

  private static String nativePhysicsDetail(
      String prefix, NativeKernelSnapshot snap, boolean isDetached) {
    String statePrefix = isDetached ? "detached | " : "";
    return statePrefix + prefix + " | mode=" + snap.mode().name() + ",abi="
        + snap.detectedAbiVersion() + "/" + snap.expectedAbiVersion() + ",trips="
        + snap.tripCount() + ",reason=" + snap.fallbackReason() + ",path="
        + snap.authoritativePath();
  }

  private static String errorSummary(Throwable error) {
    String message = error.getMessage();
    if (message == null || message.isBlank()) {
      return error.getClass().getSimpleName();
    }
    return message;
  }

  private static String explorationStatus(ExplorationState state) {
    return switch (state) {
      case ACTIVE -> "ACTIVE";
      case FAILED -> "FAILED";
      case INITIALIZING -> "INITIALIZING";
    };
  }

  private String explorationDetail(ExplorationState state) {
    if (state == ExplorationState.ACTIVE) {
      ExplorationEffectCatalogService expCat = this.explorationCatalog;
      return "stages=" + expCat.summary().scannedStages() + ",effects="
          + expCat.summary().indexedEffects() + ",missing=" + expCat.summary().missingRefs();
    }
    if (state == ExplorationState.FAILED) {
      return "scan_failed: " + this.explorationError;
    }
    return "indexing_async";
  }

  private String pillar21Status() {
    if (crossLevel != null && bossAvatar != null && returneeWishlist != null) {
      return "ACTIVE";
    }
    return "DEGRADED";
  }

  private static void addRow(
      List<Map<String, Object>> rows, String pillar, String name, String status, String detail) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("pillar", pillar);
    m.put("name", name);
    m.put("status", status);
    m.put("detail", detail);
    rows.add(m);
  }
}
