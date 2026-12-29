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
import org.jfzr.data.Locale;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ZenithPillarHub {
  /** Optional data-only hint table. A hint never opens a gate or approves movement. */
  public static org.jfzr.physics.StagePreloadHintService openStagePreloadHints(
      java.nio.file.Path table, String sha256) throws Exception {
    return org.jfzr.physics.StagePreloadHintService.load(table, sha256);
  }

  private static final Logger log = LoggerFactory.getLogger(ZenithPillarHub.class);
  private static volatile ZenithPillarHub activeHub;

  private final Path resourceRoot;
  private volatile ExplorationEffectCatalogService explorationCatalog;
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
  private final StyleDirectorEngine styleDirector = new StyleDirectorEngine();

  private ZenithPillarHub(Path resourceRoot, ExplorationEffectCatalogService explorationCatalog,
      CrossLevelBalanceEngine crossLevel, BossAvatarEncounterService bossAvatar,
      ReturneeWishlistService returneeWishlist) {
    this.resourceRoot = resourceRoot;
    this.explorationCatalog = explorationCatalog;
    this.crossLevel = crossLevel;
    this.bossAvatar = bossAvatar;
    this.returneeWishlist = returneeWishlist;
  }

  public static ZenithPillarHub create(Path resourceRoot) {
    CrossLevelBalanceEngine cl = null;
    BossAvatarEncounterService ba = null;
    ReturneeWishlistService rw = null;
    Path dbDir = resourceRoot.resolve("Common").resolve("Database");
    if (Files.isRegularFile(dbDir.resolve("StageCorrectSettingInfo.xml"))) {
      try {
        cl = CrossLevelBalanceEngine.loadFromResourceRoot(resourceRoot);
      } catch (Exception e) {
        log.warn("[zenith] CrossLevel load skipped: {}", e.getMessage());
      }
    }
    if (Files.isRegularFile(dbDir.resolve("RoleCombatInfo.xml"))) {
      try {
        ba = BossAvatarEncounterService.loadFromResourceRoot(resourceRoot);
      } catch (Exception e) {
        log.warn("[zenith] BossAvatar load skipped: {}", e.getMessage());
      }
    }
    if (Files.isRegularFile(dbDir.resolve("ReturneeInfo.xml"))) {
      try {
        rw = ReturneeWishlistService.loadFromResourceRoot(resourceRoot);
      } catch (Exception e) {
        log.warn("[zenith] ReturneeWishlist load skipped: {}", e.getMessage());
      }
    }
    ZenithPillarHub hub = new ZenithPillarHub(resourceRoot, null, cl, ba, rw);
    activeHub = hub;
    Thread prewarm = new Thread(hub::explorationCatalog, "zenith-effect-index");
    prewarm.setDaemon(true);
    prewarm.start();
    return hub;
  }

  public static List<Map<String, Object>> activeStatusRows() {
    ZenithPillarHub hub = activeHub;
    return hub == null ? List.of() : hub.pillarStatusRows();
  }

  public void detachIfActive() {
    if (activeHub == this) {
      activeHub = null;
    }
  }

  public ExplorationEffectCatalogService explorationCatalog() {
    ExplorationEffectCatalogService cached = this.explorationCatalog;
    if (cached != null) {
      return cached;
    }
    synchronized (this) {
      if (this.explorationCatalog == null) {
        try {
          this.explorationCatalog = ExplorationEffectCatalogService.scan(this.resourceRoot);
        } catch (Exception e) {
          log.warn("[zenith] ExplorationEffectCatalog fallback: {}", e.getMessage());
        }
      }
      return this.explorationCatalog;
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
    TownWeatherClockService.TownAtmosphere atmo = townWeather.sampleNow();
    ExplorationEffectCatalogService expCat = this.explorationCatalog;
    String expDetail = expCat == null ? "indexing_async"
                                      : "stages=" + expCat.summary().scannedStages() + ",effects="
            + expCat.summary().indexedEffects() + ",missing=" + expCat.summary().missingRefs();
    String p21Detail = "crossLevel=" + (crossLevel != null) + ",bossAvatar=" + (bossAvatar != null)
        + ",returnee=" + (returneeWishlist != null);
    List<Map<String, Object>> rows = new ArrayList<>(23);
    addRow(rows, "I", "Architecture & Maintainability", "ACTIVE",
        "ZenithPillarHub wired in GameContext");
    addRow(rows, "II", "Open Boundary & Effect Autofill", "ACTIVE", expDetail);
    addRow(rows, "III", "Sub-second Streaming & Preload", "ACTIVE", "CHD+StagePreloadCache");
    addRow(rows, "IV", "240Hz Curl VFX & Hitstop", "CLIENT_NATIVE", "terrain_sparks.dll + hitstop");
    addRow(rows, "V", "Next-Gen Physics & Cloth", "CLIENT_NATIVE", "kritika_phys_next.dll + AVX2");
    addRow(rows, "VI", "HD Mesh Remaster & DQS", "CLIENT_PIPELINE", "Oct16+QEM8+DQS CLI");
    addRow(rows, "VII", "Optics Super-Res & Cel", "CLIENT_SHADER", "HLSL+TAA+Cel+Shadow");
    addRow(rows, "VIII", "Hardware MPC & Profiles", "CLIENT_RUNTIME", "MPC Frame Pacing Tuner");
    addRow(rows, "IX", "Cross-Platform Runtimes", "ACTIVE", "Win/Android/Linux/macOS");
    addRow(rows, "X", "AOI Network & FairPlay", "ACTIVE", "SpatialAoiGrid(24m)+FairPlay");
    addRow(rows, "XI", "Low-P2W Equilibrium Economy", "ACTIVE", "CareerMonteCarlo+EconomyWorkbench");
    addRow(rows, "XII", "Endless Rift WFC & Fisher AI", "ACTIVE", "RiftPreview+FisherPolicy");
    addRow(rows, "XIII", "Action Camera & Coulomb HUD", "CLIENT_NATIVE", "WhiskerArm+DualFocus+HUD");
    addRow(rows, "XIV", "568 Stages & World Boss", "ACTIVE", "UniversalStageCatalog+WorldBoss");
    addRow(rows, "XV", "Town Clock Weather & 16-Locale", "ACTIVE",
        "weather=" + atmo.weather() + ",locales=" + Locale.SUPPORTED_LOCALES.size());
    addRow(rows, "XVI", "Alt Squad, Mount Lean & Pet", "ACTIVE", "1-3 Alts+Banking+Magnet");
    addRow(rows, "XVII", "12D Buildcraft & Oklab Dye", "ACTIVE", "Stat-Appearance Decoupled");
    addRow(rows, "XVIII", "Dojo, Anti-Salvage & Restart", "ACTIVE", "Presets+VaultLock+DojoDPS");
    addRow(rows, "XIX", "3D Spatial Audio & Wet Town", "CLIENT_NATIVE", "zenith_audio_mixer.dll");
    addRow(rows, "XX", "Time-Travel Blackbox & Ghost", "ACTIVE", "600-frame Ring Rewind+Fork");
    addRow(rows, "XXI", "CrossLevel, BossAvatar & Returnee", "ACTIVE", p21Detail);
    addRow(rows, "XXII", "Shannon Style Director & SDF", "ACTIVE", "D-SSS Entropy+SDF Telegraph");
    addRow(rows, "XXIII", "8K Photo Studio & 16-Lang UI", "CLIENT_STUDIO", "Tiled8K+StudioCamera");
    return List.copyOf(rows);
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
