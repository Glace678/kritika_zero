// 【模块职责】提供与生产 GameStartupData.openGameData 对齐的 L123 全量启动迁移隔离服务端夹具。
// 【上游入口与下游输出】供九阶段 E2E 与 L123FullMigrationFixtureContractTest 驱动同进程与子进程冷重启。
// 【线程模型与不变量】实例独占临时目录与空闲回环端口；每次启动强制执行四项迁移与必需表 fail-fast 守卫。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅测试层使用，禁止修改 src/main/；改后双 CWD 连跑自检测试 3 次。

package org.jfzr.contract;

import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;
import org.jfzr.balance.SoloQuality;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.*;
import org.jfzr.feature.FeatureSchema;
import org.jfzr.game.GameContext;

public final class L123FullMigrationServerFixture implements AutoCloseable {
  private static final Pattern PORT_PATTERN = Pattern.compile("\"port\":(\\d+)");
  private static final Pattern TOKEN_PATTERN = Pattern.compile("\"token\":\"([^\"]+)\"");
  private static final long DEFAULT_START_TIMEOUT_MS = 12_000L;
  private static final long DEFAULT_STOP_TIMEOUT_MS = 5_000L;
  private static final String XML_HEAD = "<?xml version=\"1.0\" encoding=\"utf-8\"?>";

  /** 阶段②-⑧必须存在的 9 张核心业务表（存量仅 applySchema 夹具缺失 9/9）。 */
  public static final List<String> REQUIRED_CORE_TABLES = List.of(
      "character_inventory", "character_equipment", "character_progression",
      "character_class_change", "quest_rule_definition", "character_stage_license",
      "character_fatigue", "game_guild", "character_cash_storage");

  /** 静态目录核心表，确保 ClassInfo/Quest/StageInfo/ItemInfo 可读。 */
  public static final List<String> REQUIRED_STATIC_TABLES = List.of(
      "ClassInfo", "Quest", "StageInfo", "ItemInfo");

  public record SubprocessRun(
      long pid, L123IsolatedServerFixture.Ports ports, int cycleIndex, Path logFile) {}

  public record StopResult(long pid, String stopReply, int exitCode, long walBytes) {}

  private final Path workDir, dbPath, controlFile, sourceResourceRoot, resourceRoot;
  private final long startTimeoutMs, stopTimeoutMs;
  private final Thread cleanupHook;
  private Process activeProcess;
  private SubprocessRun activeRun;
  private int cycleCounter;
  private boolean closed;

  public L123FullMigrationServerFixture() throws IOException { this(DEFAULT_START_TIMEOUT_MS, DEFAULT_STOP_TIMEOUT_MS); }

  public L123FullMigrationServerFixture(long startTimeoutMs, long stopTimeoutMs) throws IOException {
    this.workDir = Files.createTempDirectory("jfzr-l123-full-migration-");
    this.dbPath = workDir.resolve("l123-full-migration.db");
    this.controlFile = workDir.resolve("l123-full-control.json");
    this.sourceResourceRoot = resolveRepositoryResourceMinimal();
    this.resourceRoot = prepareIsolatedResources(sourceResourceRoot, workDir.resolve("resources"));
    this.startTimeoutMs = Math.max(1000L, startTimeoutMs);
    this.stopTimeoutMs = Math.max(1000L, stopTimeoutMs);
    this.cleanupHook = new Thread(this::emergencyCleanup, "l123-full-fixture-cleanup");
    Runtime.getRuntime().addShutdownHook(cleanupHook);
    bootstrapIsolatedDatabase();
  }

  private void bootstrapIsolatedDatabase() throws IOException {
    ServerConfig config = buildConfig();
    try (Database db = new Database(config.databasePath(), config.soloBalance())) {
      runFullStartupMigrations(db, config);
      assertRequiredTablesPresent(db);
    } catch (SQLException failure) {
      throw new IOException("初始化全量迁移数据库失败: " + failure.getMessage(), failure);
    }
  }

  public Path workDir() { return workDir; }
  public Path dbPath() { return dbPath; }
  public Path controlFile() { return controlFile; }
  public Path sourceResourceRoot() { return sourceResourceRoot; }
  public Path resourceRoot() { return resourceRoot; }
  public boolean hasActiveSubprocess() { return activeProcess != null && activeProcess.isAlive(); }

  public ServerConfig buildConfig() throws IOException {
    return L123IsolatedServerFixture.buildConfig(
        L123IsolatedServerFixture.allocateDistinctPorts(), dbPath, resourceRoot);
  }

  public GameContext openContext() throws Exception { return openContext(buildConfig()); }

  /** 镜像 GameStartupData.openGameData 初始化顺序并执行必需表 fail-fast 守卫。 */
  public static GameContext openContext(ServerConfig config) throws Exception {
    Database db = new Database(config.databasePath(), config.soloBalance());
    try {
      runFullStartupMigrations(db, config);
      assertRequiredTablesPresent(db);
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } catch (Throwable failure) {
      db.close();
      throw failure;
    }
  }

  public static void runFullStartupMigrations(Database db, ServerConfig config) throws SQLException {
    db.applySchema();
    seedStaticCatalogIfMissing(db);
    SoloQuality.activate(db);
    EquipmentMigration.apply(db, config.resourceRoot());
    GameplayMigration.apply(db, config.resourceRoot());
    FeatureSchema.apply(db, config.effectiveResourceRoot());
  }

  public static List<String> findMissingRequiredTables(Database db) throws SQLException { return findMissingTables(db, REQUIRED_CORE_TABLES); }

  public static void assertRequiredTablesPresent(Database db) throws SQLException {
    List<String> missingCore = findMissingTables(db, REQUIRED_CORE_TABLES);
    List<String> missingStatic = findMissingTables(db, REQUIRED_STATIC_TABLES);
    if (!missingCore.isEmpty() || !missingStatic.isEmpty()) {
      throw new IllegalStateException("启动后必需表守卫失败: missingRequiredTables="
          + missingCore.size() + " core=" + missingCore + " static=" + missingStatic);
    }
  }

  private static List<String> findMissingTables(Database db, List<String> expected) throws SQLException {
    Set<String> existing = new HashSet<>();
    try (Connection conn = db.open(); Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT name FROM sqlite_master WHERE type='table'")) {
      while (rs.next()) existing.add(rs.getString(1));
    }
    List<String> missing = new ArrayList<>();
    for (String table : expected) {
      if (!existing.contains(table)) missing.add(table);
    }
    return List.copyOf(missing);
  }

  /** 确定性解析仓库 resource-minimal 目录，兼容仓库根目录与 server-source 目录运行。 */
  public static Path resolveRepositoryResourceMinimal() {
    for (String prop : List.of("jfzr.test.resources", "jfzr.resourceRoot")) {
      String configured = System.getProperty(prop);
      if (configured != null && !configured.isBlank()) {
        Path candidate = Path.of(configured).toAbsolutePath().normalize();
        if (isValidResourceMinimal(candidate)) return candidate;
      }
    }
    Path cwd = Path.of("").toAbsolutePath().normalize();
    Path cursor = cwd;
    for (int depth = 0; depth < 6 && cursor != null; depth++, cursor = cursor.getParent()) {
      Path candidate = cursor.resolve("resource-minimal");
      if (isValidResourceMinimal(candidate)) return candidate;
    }
    throw new IllegalStateException("无法定位仓库 resource-minimal 目录，cwd=" + cwd);
  }

  private static boolean isValidResourceMinimal(Path dir) {
    return Files.isDirectory(dir)
        && Files.isRegularFile(dir.resolve("Common/Database/DBList.xml"))
        && Files.isRegularFile(dir.resolve("Common/Script/Formula/ScoreFomula.lua"));
  }

  public SubprocessRun startSubprocess() throws Exception {
    if (closed) throw new IllegalStateException("夹具已关闭，禁止重复启动子进程");
    if (activeProcess != null && activeProcess.isAlive()) {
      throw new IllegalStateException("已有活跃子进程，必须先完成串行停服");
    }
    L123IsolatedServerFixture.Ports ports = L123IsolatedServerFixture.allocateDistinctPorts();
    int cycle = ++cycleCounter;
    Path logFile = workDir.resolve("full-subprocess-cycle-" + cycle + ".log");
    Process process = launchSubprocess(ports, logFile);
    activeProcess = process;
    try {
      waitForControlReady(process, logFile);
      String pingReply = sendControlCommand(controlFile, "PING");
      if (pingReply == null || !pingReply.startsWith("OK ")) {
        throw new AssertionError("子进程 LocalControl PING 响应异常: " + pingReply);
      }
      activeRun = new SubprocessRun(process.pid(), ports, cycle, logFile);
      return activeRun;
    } catch (Throwable failure) {
      forceTerminateActive();
      throw failure;
    }
  }

  public StopResult stopSubprocess() throws Exception {
    if (activeProcess == null || activeRun == null) {
      throw new IllegalStateException("当前没有正在运行的子进程");
    }
    Process process = activeProcess;
    SubprocessRun run = activeRun;
    String reply = sendControlCommand(controlFile, "STOP");
    if (reply == null || !reply.startsWith("OK ")) {
      forceTerminateActive();
      throw new AssertionError("LocalControl STOP 响应异常: " + reply + tailLog(run.logFile()));
    }
    if (!process.waitFor(stopTimeoutMs, TimeUnit.MILLISECONDS)) {
      forceTerminateActive();
      throw new AssertionError("子进程优雅停服超时 (" + stopTimeoutMs + "ms)" + tailLog(run.logFile()));
    }
    int exitCode = process.exitValue();
    activeProcess = null;
    activeRun = null;
    if (exitCode != 0) throw new AssertionError("子进程非零退出码: " + exitCode + tailLog(run.logFile()));
    verifyPostStopCleanState(run.ports());
    return new StopResult(run.pid(), reply, exitCode, L123IsolatedServerFixture.walBytes(dbPath));
  }

  public SubprocessRun coldRestartSubprocess() throws Exception {
    if (activeProcess != null) stopSubprocess();
    return startSubprocess();
  }

  @Override
  public void close() {
    if (closed) return;
    closed = true;
    try {
      if (activeProcess != null && activeProcess.isAlive()) {
        try { stopSubprocess(); } catch (Exception fallback) { forceTerminateActive(); }
      }
    } finally {
      deleteTree(workDir);
      try {
        Runtime.getRuntime().removeShutdownHook(cleanupHook);
      } catch (IllegalStateException shuttingDown) {
        System.err.println("[L123FullFixture] JVM 正在关闭，跳过注销钩子");
      }
    }
  }

  private void emergencyCleanup() {
    forceTerminateActive();
    deleteTree(workDir);
  }

  private void forceTerminateActive() {
    Process process = activeProcess;
    activeProcess = null;
    activeRun = null;
    if (process == null) return;
    process.destroyForcibly();
    try { process.waitFor(2000L, TimeUnit.MILLISECONDS); }
    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
  }

  private Process launchSubprocess(L123IsolatedServerFixture.Ports ports, Path logFile)
      throws IOException {
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    ProcessBuilder pb = new ProcessBuilder(
        javaBin, "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-Xshare:auto", "-Xmx256m",
        "-Djava.security.egd=file:/dev/urandom", "-Djfzr.p9.eco=true", "-Djfzr.p9.adminPort=0",
        "-Djfzr.launcher.enabled=false", "-Djfzr.control.file=" + controlFile.toAbsolutePath(),
        "-cp", System.getProperty("java.class.path"), SubprocessHost.class.getName(),
        String.valueOf(ports.wsPort()), String.valueOf(ports.gwPort()),
        String.valueOf(ports.gamePort()), dbPath.toAbsolutePath().toString(),
        resourceRoot.toAbsolutePath().toString());
    pb.redirectErrorStream(true);
    pb.redirectOutput(logFile.toFile());
    return pb.start();
  }

  private void waitForControlReady(Process process, Path logFile) throws Exception {
    long deadline = System.currentTimeMillis() + startTimeoutMs;
    while (System.currentTimeMillis() < deadline) {
      if (!process.isAlive()) {
        throw new AssertionError("子进程启动提前退出，exitCode=" + process.exitValue() + tailLog(logFile));
      }
      if (Files.isRegularFile(controlFile)) return;
      Thread.sleep(10L);
    }
    throw new AssertionError("等待子进程就绪超时 (" + startTimeoutMs + "ms)" + tailLog(logFile));
  }

  private void verifyPostStopCleanState(L123IsolatedServerFixture.Ports ports) throws IOException {
    if (Files.exists(controlFile)) throw new AssertionError("停服后 control.json 未清理: " + controlFile);
    Path lockPath = controlFile.resolveSibling(controlFile.getFileName() + ".lock");
    if (!L123IsolatedServerFixture.canAcquireLock(lockPath)) {
      throw new AssertionError("停服后 LocalControl 文件锁未释放: " + lockPath);
    }
    if (L123IsolatedServerFixture.isPortAccepting(ports.wsPort())
        || L123IsolatedServerFixture.isPortAccepting(ports.gwPort())
        || L123IsolatedServerFixture.isPortAccepting(ports.gamePort())) {
      throw new AssertionError("停服后存在未释放监听端口: " + ports);
    }
    long remainingWal = L123IsolatedServerFixture.walBytes(dbPath);
    if (remainingWal != 0L) throw new AssertionError("停服后 WAL 未截断为 0 字节: walBytes=" + remainingWal);
  }

  private static String sendControlCommand(Path controlFile, String command) throws IOException {
    String json = Files.readString(controlFile, StandardCharsets.UTF_8);
    Matcher pm = PORT_PATTERN.matcher(json);
    Matcher tm = TOKEN_PATTERN.matcher(json);
    if (!pm.find() || !tm.find()) throw new IllegalStateException("无效的 control.json 内容: " + json);
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", Integer.parseInt(pm.group(1))), 2000);
      socket.setSoTimeout(2000);
      OutputStream out = socket.getOutputStream();
      out.write((command + " " + tm.group(1) + "\n").getBytes(StandardCharsets.US_ASCII));
      out.flush();
      return new BufferedReader(
          new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
    }
  }

  private static Path prepareIsolatedResources(Path source, Path target) throws IOException {
    copyTree(source, target);
    Files.createDirectories(target.resolve("Common/Database/Quest"));
    Files.createDirectories(target.resolve("Common/Database/Action/QuestNpc"));
    Map<String, String> files = new LinkedHashMap<>();
    addGameplayOverlayFiles(files);
    addLoginOverlayFiles(files);
    for (Map.Entry<String, String> entry : files.entrySet()) {
      Path file = target.resolve(entry.getKey());
      if (!Files.exists(file)) {
        Files.createDirectories(file.getParent());
        Files.writeString(file, entry.getValue(), StandardCharsets.UTF_8);
      }
    }
    return target;
  }

  private static void addGameplayOverlayFiles(Map<String, String> out) {
    Map.of("Common/Database/Title/TitleInfo_CN.xml", "TitleInfos", "Common/Database/VipInfo.xml", "VipInfos",
        "Common/Database/DirectPurchaseProductInfo.xml", "AvatarDyeInfos", "Common/Database/DropRuleInfos.xml", "ItemDropRuleInfos",
        "Common/Database/Item/Equipment_Random.xml", "ItemInfos", "Common/Database/Item/CategoryDropInfo_CN.xml", "CategoryDropInfos",
        "Common/Database/Rank/Ranks.xml", "Ranks", "Common/Database/NpcDropInfoList.xml", "NpcDropInfoList")
        .forEach((p, tag) -> out.put(p, XML_HEAD + "<allm><" + tag + "/></allm>\n"));
    out.put("Common/Database/FontConfig_zh-Hans.txt", "tr \"TEST_LOCALE_KEY\" = \"测试\"\ntr \"UiAs.Enum.QuestCategory.QuestCategory.MAIN\" = \"主线\"\ntr \"UiAs.Enum.QuestCategory.QuestCategory.GUIDE\" = \"引导\"\ntr \"L123.NoviceGuild.Name\" = \"新手公会\"\ntr \"L123.NoviceGuild.Master\" = \"引导官\"\ntr \"L123.NoviceGuild.NoticeTitle\" = \"欢迎\"\ntr \"L123.NoviceGuild.NoticeDesc\" = \"欢迎加入新手公会\"\n");
    out.put("Common/Database/GeneralInfo_CN.xml", XML_HEAD + "<allm><GeneralInfo><MaxLevel value=\"70\"/><MaxFatigue value=\"70\"/><MaxPackageOpenCount value=\"10\"/><QuickServiceNpcId value=\"Npc_QuickService\"/><StageLevelDiffExpRates><item><LevelDiffRange value=\"(-10,10)\"/><Slope value=\"0.0\"/><Intercept value=\"1.0\"/></item></StageLevelDiffExpRates><StageLevelDiffExpRateLimit value=\"(0.1,2.0)\"/><StageLevelDiffExpLimit value=\"(1,999999)\"/><DeadPlayerGetExpRate value=\"0.5\"/></GeneralInfo></allm>\n");
    out.put("Common/Database/ExpTable.xml", XML_HEAD + "<allm><ExpTable>" + buildExpItems(70) + "</ExpTable></allm>\n");
    out.put("Common/Database/QuestList.xml", XML_HEAD + "<allm><QuestList><item type=\"resource\" value=\"/Database/Quest/Quest_CN.xml\"/></QuestList></allm>\n");
    out.put("Common/Database/Quest/Quest_CN.xml", XML_HEAD + "<allm><Quests><item type=\"Apple::StaticDatabase::Quest\"><Id value=\"L123_MAIN_01\"/><Category value=\"MAIN\"/><Level value=\"1\"/><AcceptNpc value=\"Npc_Starter\"/><CompleteNpc value=\"Npc_Starter\"/></item><item type=\"Apple::StaticDatabase::Quest\"><Id value=\"L123_GUIDE_01\"/><Category value=\"GUIDE\"/><Level value=\"1\"/><AcceptNpc value=\"Npc_Starter\"/><CompleteNpc value=\"Npc_Starter\"/></item></Quests></allm>\n");
    out.put("Common/Database/QuestSetting.xml", XML_HEAD + "<allm><QuestSettingInfo><MaximumNumberOfAcceptedQuests value=\"30\"/></QuestSettingInfo></allm>\n");
    out.put("Common/Database/QuestRewardByLevel.xml", XML_HEAD + "<allm><Rewards><item><key value=\"1\"/><value><Exp value=\"100\"/><Gold value=\"50\"/></value></item></Rewards></allm>\n");
    out.put("Common/Database/Item/AvatarDyeColorInfo.xml", XML_HEAD + "<allm><AvatarDyeColorInfo><ColorInfoList><item><key value=\"0\"/><value value=\"(1.0,1.0,1.0,1.0)\"/></item></ColorInfoList></AvatarDyeColorInfo></allm>\n");
    out.put("Common/Database/Class/ClassInfo.xml", XML_HEAD + "<allm><ClassInfos><item type=\"Apple::StaticDatabase::ClassInfo\"><Id value=\"WARRIOR\"/><ClassType value=\"1\"/><DefaultQuickSlots/></item></ClassInfos></allm>\n");
    out.put("Common/Database/GuildInfo.xml", XML_HEAD + "<allm><GuildInfo><DefaultMaxGuildMember value=\"50\"/><CostToCreateGuild value=\"10000\"/><GuildCreatableLevel value=\"10\"/><MaxGuildIdLength value=\"24\"/><MaxPromotion value=\"200\"/><MaxApplicantCount value=\"50\"/><MaxNoticeTitle value=\"64\"/><MaxNoticeContent value=\"512\"/><MaxLevel value=\"2\"/><XpTable><item value=\"0\"/><item value=\"1000\"/></XpTable><ConnectionGainGuildXp value=\"10\"/><SpentFatigueGainGuildXp value=\"1\"/><SpGainPerLevelUp value=\"1\"/><Skills><item><Id value=\"Guild_Solo_Passive\"/></item></Skills><NoviceGuild><GuildId value=\"L123NoviceGuild\"/><MaxGuildMember value=\"100\"/><DefaultLevel value=\"1\"/><GuildName value=\"L123.NoviceGuild.Name\"/><GuildMasterName value=\"L123.NoviceGuild.Master\"/><NoticeTitle value=\"L123.NoviceGuild.NoticeTitle\"/><NoticeDesc value=\"L123.NoviceGuild.NoticeDesc\"/></NoviceGuild></GuildInfo></allm>\n");
  }

  private static void addLoginOverlayFiles(Map<String, String> out) {
    String hdr = "<Order value=\"1\"/><Id value=\"L123_EVT\"/><Name value=\"L123\"/><SubName value=\"\"/><Desc value=\"L123\"/><SecondDesc value=\"\"/><DateDesc value=\"\"/><Caution value=\"\"/><Image value=\"\"/><WebLink value=\"\"/><EventType value=\"NORMAL\"/><ShowUI value=\"false\"/><StartDateTime><Year value=\"2026\"/><Month value=\"1\"/><Date value=\"1\"/><Hour value=\"0\"/><Minute value=\"0\"/></StartDateTime><EndDateTime><Year value=\"2026\"/><Month value=\"12\"/><Date value=\"31\"/><Hour value=\"23\"/><Minute value=\"59\"/></EndDateTime>";
    out.put("Common/Database/EventInfo.xml", XML_HEAD + "<allm><EventInfos><item>" + hdr + "<NeedButtonPress value=\"false\"/><IsGMEvent value=\"false\"/><UseSpecialUI value=\"false\"/><SwfPath value=\"\"/><OnTimeNotice value=\"false\"/><IsRecommend value=\"false\"/><EventBannerShopNpcId value=\"\"/><EventBannerShopSaleDateDesc value=\"\"/><JumpCashShopTabType value=\"\"/><LevelRange value=\"(1,70)\"/><Class/><Count value=\"0\"/><MaxContinuousCount value=\"0\"/><SchoolAttendanceV2Index value=\"0\"/><ActivateCondition><Day/><Time><IsValid value=\"false\"/></Time><Class/><KeepConnection><IsValid value=\"false\"/><MaxDailyStackSeconds value=\"0\"/></KeepConnection><PcType value=\"ALL\"/><PcCafeCrms/><PortalType value=\"ALL\"/><IsReturnee value=\"false\"/><IsNewMember value=\"false\"/><IsPvpEvent value=\"false\"/><IsFatigueEvent value=\"false\"/><IsNomineeOnly value=\"false\"/><RepeatTerm value=\"NONE\"/><IsFirstCashCharge value=\"false\"/><IsMembership value=\"false\"/><Party><PartyMemberCount value=\"(1,4)\"/><ClassInPartyMember/></Party><WorldIdList/><Account value=\"false\"/></ActivateCondition><Effects/></item></EventInfos></allm>\n");
    out.put("Common/Database/PeriodEventInfo.xml", XML_HEAD + "<allm><PeriodEventInfos><item>" + hdr + "<SwfPath value=\"\"/><LevelRange value=\"(1,70)\"/><ActivateCondition><PeriodCondition><Type value=\"NONE\"/><NextSequencePeriod value=\"0\"/><Conditions/></PeriodCondition></ActivateCondition><Effects/></item></PeriodEventInfos></allm>\n");
    out.put("Common/Database/EventNoticeInfo.xml", XML_HEAD + "<allm><EventNoticeInfos><item><Id value=\"L123_NOTICE\"/><EventNoticeLevel value=\"1\"/><Desc value=\"L123\"/><DurationSecond value=\"60\"/><StartDateTime value=\"2026-01-01 00:00:00\"/><EndDateTime value=\"2026-12-31 23:59:59\"/><UIEffect><EventNoticeType value=\"NONE\"/><Id value=\"\"/></UIEffect><RepeatCondition><DayOfTheWeek/><StartTime><Hour value=\"0\"/><Minute value=\"0\"/></StartTime><EndTime><Hour value=\"23\"/><Minute value=\"59\"/></EndTime></RepeatCondition></item></EventNoticeInfos></allm>\n");
    out.put("Common/Database/PopStageInfo.xml", XML_HEAD + "<allm><PopStageInfos><item><Id value=\"Ep01Village01\"/><ConditionInfos/><StageType value=\"VILLAGE\"/><IsMainStage value=\"false\"/></item></PopStageInfos></allm>\n");
    out.put("Common/Database/NpcRenderInfo.xml", XML_HEAD + "<allm><NpcRenderInfos><item><Id value=\"Npc_Starter\"/><VisibleType value=\"ALWAYS\"/><ConditionInfos/></item></NpcRenderInfos></allm>\n");
    out.put("AppleMain/UI2/InputCommand.xml", XML_HEAD + "<commands><item id=\"MoveForward\"><defaultKey value=\"W\"/><func name=\"MoveForward\" state=\"PRESS\"/></item></commands>\n");
  }

  private static String buildExpItems(int maxLevel) {
    StringBuilder sb = new StringBuilder();
    for (int level = 1; level <= maxLevel; level++) sb.append("<item value=\"").append(level * 1000L).append("\"/>");
    return sb.toString();
  }

  private static void seedStaticCatalogIfMissing(Database db) throws SQLException {
    String[] ddl = {
        "CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY,Id TEXT,Category TEXT,Level TEXT,AcceptNpc TEXT,CompleteNpc TEXT,src_file TEXT)",
        "INSERT OR IGNORE INTO Quest(row_id,Id,Category,Level,AcceptNpc,CompleteNpc,src_file) VALUES(1,'L123_MAIN_01','MAIN','1','Npc_Starter','Npc_Starter','Quest/Quest_CN.xml'),(2,'L123_GUIDE_01','GUIDE','1','Npc_Starter','Npc_Starter','Quest/Quest_CN.xml')",
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType TEXT,ActionListId TEXT,IsCreateableClass TEXT,DefaultSkills TEXT,EquipCategories TEXT,DefaultStage TEXT,DefaultEquipment_key TEXT,DefaultEquipment_value_key TEXT,DefaultEquipment_value_value TEXT,src_file TEXT)",
        "INSERT OR IGNORE INTO ClassInfo(row_id,Id,ClassType,ActionListId,IsCreateableClass,DefaultSkills,EquipCategories,DefaultStage,src_file) VALUES(1,'WARRIOR','1','Warrior','true','','SWORD','Ep01Village01','Class/ClassInfo.xml')",
        "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,StageType TEXT,StartingSectorId TEXT,ClearExp TEXT,ClearGold TEXT,Level TEXT,RecommandLevel TEXT,StageClearRewardRule_Id TEXT,StageClearRewardRule_VipAdditionalRewardId TEXT,src_file TEXT)",
        "INSERT OR IGNORE INTO StageInfo(row_id,Id,StageType,StartingSectorId,ClearExp,ClearGold,Level,RecommandLevel) VALUES(1,'Ep01Village01','VILLAGE','Sector01','0','0','1','1')",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Name_cn TEXT,Grade TEXT,InventoryTab TEXT,MaxStackCount INTEGER,MaxPossessionLimit INTEGER,EquipInfo_EquipPart TEXT,EquipInfo_MaxDurability REAL,ItemLevel INTEGER,UsableInfo_UseEffect TEXT,src_file TEXT)",
        "INSERT OR IGNORE INTO ItemInfo(row_id,Id,Name_cn,Grade,InventoryTab,MaxStackCount,MaxPossessionLimit,EquipInfo_EquipPart,EquipInfo_MaxDurability,ItemLevel) VALUES(1,'L123_Starter_Sword','新手长剑','COMMON','EQUIP_TAB',1,0,'MAIN_WEAPON',100.0,1)",
        "CREATE TABLE IF NOT EXISTS CashOptionTable(row_id INTEGER PRIMARY KEY,Id TEXT,CashOptionId TEXT,Item_row_id INTEGER)",
        "CREATE TABLE IF NOT EXISTS ItemPackageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY,Id TEXT,Name_cn TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillType TEXT,SkillDetailInfo_SpToLearn TEXT,SkillDetailInfo_AutoLearnSkillLevel TEXT,SkillDetailInfo_MinLevelToLearn INTEGER,SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_MaxLevel INTEGER,SkillDetailInfo_LimitedLevel INTEGER,BeAwakenToLearn TEXT,IsAwakeningSkill TEXT,IsDeadlySkill TEXT,IsOvercome TEXT,SkillDetailInfo_AwakeningPointToLearn TEXT,SkillDetailInfo_TierAttackPowerToLearn TEXT,IsCatalapisSkill TEXT)",
        "CREATE TABLE IF NOT EXISTS NpcDropInfo(row_id INTEGER PRIMARY KEY,_parent_type TEXT,Id TEXT,src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS RaceInfo(row_id INTEGER PRIMARY KEY,_parent_type TEXT,Id TEXT,src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY,_parent_type TEXT,Id TEXT,ActionListId TEXT,Rank TEXT,src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,_ordinal TEXT,Id TEXT,SectorCenterPosition TEXT,SectorPath TEXT,IsBossSector TEXT,OverrideQuickServiceNpcPosition TEXT)",
        "CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY,_parent_type TEXT,_parent_row_id TEXT,NpcId TEXT)",
        "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Id TEXT,Key TEXT,StatusType TEXT,src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS InventoryExpandInfo(row_id INTEGER PRIMARY KEY,ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,OidProduct INTEGER,src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(row_id INTEGER PRIMARY KEY,ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS DirectPurchaseProductInfo(row_id INTEGER PRIMARY KEY,Id TEXT,OidProduct INTEGER,Price INTEGER,src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY,Id TEXT,StageClearBonus_ExpBonusRate TEXT,StageClearBonus_GoldBonusRate TEXT)",
        "CREATE TABLE IF NOT EXISTS StageRewardGoldElement(row_id INTEGER PRIMARY KEY,StageLevel INTEGER,ClearRank TEXT,GoldRange TEXT)"};
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (Statement stmt = conn.createStatement()) {
        for (String sql : ddl) stmt.execute(sql);
      }
      conn.commit();
    }
  }

  private static void copyTree(Path source, Path target) throws IOException {
    try (var stream = Files.walk(source)) {
      for (Path path : stream.toList()) {
        Path dest = target.resolve(source.relativize(path));
        if (Files.isDirectory(path)) Files.createDirectories(dest);
        else {
          Files.createDirectories(dest.getParent());
          Files.copy(path, dest, StandardCopyOption.REPLACE_EXISTING);
        }
      }
    }
  }

  private static String tailLog(Path logFile) {
    if (logFile == null || !Files.exists(logFile)) return "";
    try {
      String content = Files.readString(logFile, StandardCharsets.UTF_8);
      return "\n--- subprocess log ---\n" + content.substring(Math.max(0, content.length() - 1600));
    } catch (IOException f) { return "\n(无法读取子进程日志: " + f.getMessage() + ")"; }
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) return;
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try { Files.deleteIfExists(path); }
        catch (IOException f) { System.err.println("[L123FullFixture] 删除失败 " + path + ": " + f.getMessage()); }
      });
    } catch (IOException f) { System.err.println("[L123FullFixture] 清理临时目录失败: " + f.getMessage()); }
  }

  /** 子进程宿主入口：完整执行生产迁移顺序与必需表守卫，通过 LocalControl STOP 优雅退出。 */
  public static final class SubprocessHost {
    private SubprocessHost() {}

    public static void main(String[] args) throws Exception {
      if (args.length != 5) throw new IllegalArgumentException("需要 5 个参数: wsPort gwPort gamePort dbPath resRoot");
      L123IsolatedServerFixture.Ports ports = new L123IsolatedServerFixture.Ports(
          Integer.parseInt(args[0]), Integer.parseInt(args[1]), Integer.parseInt(args[2]));
      ServerConfig config =
          L123IsolatedServerFixture.buildConfig(ports, Path.of(args[3]), Path.of(args[4]));
      Class<?> runClass = Class.forName("org.jfzr.ServerListenerRun");
      Constructor<?> ctor = runClass.getDeclaredConstructor(ServerConfig.class, GameContext.class, AutoCloseable.class);
      ctor.setAccessible(true);
      Method startMethod = runClass.getDeclaredMethod("start", boolean.class, boolean.class, boolean.class, boolean.class, long.class);
      startMethod.setAccessible(true);
      Method awaitMethod = runClass.getDeclaredMethod("awaitShutdown");
      awaitMethod.setAccessible(true);
      try (GameContext context = openContext(config);
          AutoCloseable runtime = (AutoCloseable) ctor.newInstance(config, context, null)) {
        startMethod.invoke(runtime, false, false, false, false, 30L);
        awaitMethod.invoke(runtime);
      }
      System.exit(0);
    }
  }
}
