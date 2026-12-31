package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.jfzr.expansion.l001.PacketDriftCrossValidator;
import org.jfzr.expansion.l001.SecurityHashWhitelist;
import org.jfzr.expansion.l001.SecurityHashWhitelist.UnknownDllPolicy;
import org.jfzr.expansion.l001.SecurityHashWhitelist.UnknownResourcePolicy;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Decision;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Grade;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Policy;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.Signal.Kind;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * 独立验证套件：覆盖 PacketDriftCrossValidator (0x38F0 / 0xD9D9) 与 SecurityHashWhitelist (0x35DF / 0xA14C)。
 */
public final class L001DriftAndWhitelistTest {
  private static final String MD5_VALID_A = "0123456789abcdef0123456789abcdef";
  private static final String MD5_VALID_B = "fedcba9876543210fedcba9876543210";
  private static final String MD5_TAMPERED = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
  private static final String SHA256_VALID =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final String SHA256_TAMPERED =
      "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";

  private static int assertions;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("断言失败: " + label);
    }
    assertions++;
  }

  private static void simulateRx(Session session, int frames, int bytesPerFrame) {
    for (int i = 0; i < frames; i++) {
      session.countRxFrame();
      session.countRx(bytesPerFrame);
    }
  }

  private static void testNormalPeriodicFluctuationZeroFalsePositive() {
    var validator = new PacketDriftCrossValidator();
    var session = new Session("l001-normal", null, Stage.GAME);
    long baseMs = session.connectedAt().toEpochMilli() + 10_000L;

    simulateRx(session, 50, 64);
    check(
        validator.onPacketSendStatistics(session, baseMs, 50, 5_000L) == Signal.OK,
        "首次采样应建立基线并返回 OK");

    // 正常小幅波动：客户端上报 100 帧，服务端实收 94 帧（差值 6 <= allowedDropMargin 16）
    simulateRx(session, 94, 64);
    check(
        validator.onPacketSendStatistics(session, baseMs + 10_000L, 150, 10_500L) == Signal.OK,
        "轻微网络抖动丢包 6 帧应零误报");

    // 正常小幅超收：客户端上报 100 帧，服务端实收 115 帧（比例 1.15 <= speedhackRatio 1.8）
    simulateRx(session, 115, 64);
    check(
        validator.onPacketSendStatistics(session, baseMs + 20_000L, 250, 10_200L) == Signal.OK,
        "轻微在途帧超收应零误报");

    // 正常少量丢包 0xD9D9：丢包 4 <= allowedDiscardedMargin 10
    check(
        validator.onDiscardedPackets(session, baseMs + 25_000L, 4) == Signal.OK,
        "正常少量丢包应零误报");
  }

  private static void testWarmupAndSequenceRollback() {
    var validator = new PacketDriftCrossValidator();
    var session = new Session("l001-warmup-seq", null, Stage.GAME);
    long connectedMs = session.connectedAt().toEpochMilli();

    // 建连预热窗口内（< 5000ms）即使出现剧烈帧差也不误报
    simulateRx(session, 10, 64);
    check(
        validator.onPacketSendStatistics(session, connectedMs + 1_000L, 10, 1_000L) == Signal.OK,
        "预热首次采样 OK");
    simulateRx(session, 120, 64);
    check(
        validator.onPacketSendStatistics(session, connectedMs + 3_000L, 20, 2_000L) == Signal.OK,
        "建连预热期内不应误报漂移");

    // 预热期结束后，客户端累计计数倒退 -> 触发 SEQUENCE 篡改告警
    simulateRx(session, 10, 64);
    Signal rollback = validator.onPacketSendStatistics(session, connectedMs + 15_000L, 15, 10_000L);
    check(!rollback.allowedEvent(), "计数倒退应被拒绝");
    check(rollback.kind() == Kind.SEQUENCE, "计数倒退应命中 Signal.Kind.SEQUENCE");

    // 同会话 ID 新建 Session（合法连接重置）后不应误报 SEQUENCE
    var reconnected = new Session("l001-warmup-seq", null, Stage.GAME);
    long reconnectMs = reconnected.connectedAt().toEpochMilli() + 10_000L;
    simulateRx(reconnected, 5, 64);
    check(
        validator.onPacketSendStatistics(reconnected, reconnectMs, 5, 5_000L) == Signal.OK,
        "合法重连后重置基线应返回 OK");
  }

  private static void testSpeedhackHitsClock() {
    var validator = new PacketDriftCrossValidator();
    var session = new Session("l001-speedhack", null, Stage.GAME);
    long baseMs = session.connectedAt().toEpochMilli() + 10_000L;

    simulateRx(session, 20, 64);
    check(
        validator.onPacketSendStatistics(session, baseMs, 20, 5_000L) == Signal.OK,
        "变速齿轮基线建立");

    // 场景 A：服务端实收 220 帧，客户端仅上报增量 50 帧（4.4x > 1.8x）
    simulateRx(session, 220, 64);
    Signal frameSpeedhack =
        validator.onPacketSendStatistics(session, baseMs + 10_000L, 70, 10_000L);
    check(!frameSpeedhack.allowedEvent(), "实收远超上报应触发告警");
    check(frameSpeedhack.kind() == Kind.CLOCK, "实收远超上报应命中 CLOCK");

    // 场景 B：帧数一致但客户端上报周期 20000ms 远超服务端单调间隔 10000ms（2.0x > 1.5x）
    simulateRx(session, 50, 64);
    Signal clockSpeedhack =
        validator.onPacketSendStatistics(session, baseMs + 20_000L, 120, 20_000L);
    check(!clockSpeedhack.allowedEvent(), "客户端周期加速应触发告警");
    check(clockSpeedhack.kind() == Kind.CLOCK, "客户端周期加速应命中 CLOCK");
  }

  private static void testPacketInterceptHitsRate() {
    var validator = new PacketDriftCrossValidator();
    var session = new Session("l001-intercept", null, Stage.GAME);
    long baseMs = session.connectedAt().toEpochMilli() + 10_000L;

    simulateRx(session, 30, 64);
    check(
        validator.onPacketSendStatistics(session, baseMs, 30, 5_000L) == Signal.OK,
        "封包拦截基线建立");

    // 客户端上报增量 100 帧，服务端仅实收 30 帧（差值 70 > 16 且丢包比 70% > 35%）
    simulateRx(session, 30, 64);
    Signal intercept = validator.onPacketSendStatistics(session, baseMs + 10_000L, 130, 10_000L);
    check(!intercept.allowedEvent(), "上报远超实收应触发告警");
    check(intercept.kind() == Kind.RATE, "封包拦截应命中 RATE");
  }

  private static void testDiscardedPacketsRiskAccumulation() {
    var validator = new PacketDriftCrossValidator();
    var engine = new FairPlayEnforcementEngine(Policy.standard());
    var session = new Session("l001-discarded", null, Stage.GAME);
    long baseMs = session.connectedAt().toEpochMilli() + 10_000L;

    simulateRx(session, 40, 64);
    Signal first = validator.onDiscardedPackets(session, baseMs, 30);
    check(!first.allowedEvent() && first.kind() == Kind.RATE, "高丢包率 30/70 应命中 RATE");
    Decision d1 = engine.assess(1001L, baseMs, first);
    check(d1.score() >= 45.0 && d1.grade() == Grade.OBSERVE, "首次异常丢包累计风险分进入 OBSERVE");

    simulateRx(session, 30, 64);
    Signal second = validator.onDiscardedPackets(session, baseMs + 2_000L, 40);
    check(!second.allowedEvent() && second.kind() == Kind.RATE, "二次高丢包率应命中 RATE");
    Decision d2 = engine.assess(1001L, baseMs + 2_000L, second);
    check(d2.score() > d1.score() && d2.grade() == Grade.QUARANTINE, "连续异常丢包累计风险分升至 QUARANTINE");
  }

  private static void testWhitelistTamperAndUnknownDllPolicies() throws Exception {
    Path tempConfig = Files.createTempFile("l001-whitelist-", ".conf");
    try {
      String content =
          "# L001 白名单测试配置\n"
              + "resource|Data\\Table\\SkillInfo.xml|"
              + MD5_VALID_A.toUpperCase()
              + ","
              + MD5_VALID_B
              + "\n"
              + "dll|Bin/Win32/GameCore.dll|"
              + SHA256_VALID
              + "\n"
              + "dll|d3d9.dll|"
              + MD5_VALID_A
              + "\n";
      Files.writeString(tempConfig, content, StandardCharsets.UTF_8);

      SecurityHashWhitelist quarantineList =
          SecurityHashWhitelist.loadFromFile(tempConfig, UnknownDllPolicy.QUARANTINE);

      // 1. 规范化路径与大小写后命中白名单 -> OK
      check(
          quarantineList.verifyResourceHash("data//table\\SKILLINFO.XML", MD5_VALID_A) == Signal.OK,
          "资源路径分隔符与大小写规范化后应命中白名单");
      check(
          quarantineList.verifyResourceHash("./data/table/skillinfo.xml", MD5_VALID_B.toUpperCase())
              == Signal.OK,
          "资源多版本合法哈希应命中白名单");
      check(
          quarantineList.verifyDllHash("BIN\\WIN32\\gamecore.dll", SHA256_VALID.toUpperCase())
              == Signal.OK,
          "DLL 完整路径应命中白名单");
      check(
          quarantineList.verifyDllHash("C:\\Windows\\System32\\D3D9.DLL", MD5_VALID_A) == Signal.OK,
          "受保护 DLL 模块名匹配应命中白名单");

      // 2. 资源解包改表 -> hard=true 直达 AUTO_SUSPEND
      Signal resourceTamper =
          quarantineList.verifyResourceHash("data/table/skillinfo.xml", MD5_TAMPERED);
      check(!resourceTamper.allowedEvent() && resourceTamper.hard(), "资源篡改应返回 hard=true");
      Decision resDecision =
          new FairPlayEnforcementEngine(Policy.standard()).assess(2001L, 1_000L, resourceTamper);
      check(resDecision.grade() == Grade.AUTO_SUSPEND, "资源篡改应直达 AUTO_SUSPEND");

      // 3. 受保护 DLL 劫持 -> hard=true 直达 AUTO_SUSPEND
      Signal dllHijack = quarantineList.verifyDllHash("bin/win32/gamecore.dll", SHA256_TAMPERED);
      check(!dllHijack.allowedEvent() && dllHijack.hard(), "DLL 劫持应返回 hard=true");
      Decision dllDecision =
          new FairPlayEnforcementEngine(Policy.standard()).assess(2002L, 1_000L, dllHijack);
      check(dllDecision.grade() == Grade.AUTO_SUSPEND, "DLL 劫持应直达 AUTO_SUSPEND");

      // 4. 未知未签名 DLL（注入外挂模块）-> QUARANTINE 策略
      Signal unknownQuarantine =
          quarantineList.verifyDllHash("C:\\Temp\\cheat_inject.dll", MD5_TAMPERED);
      check(!unknownQuarantine.allowedEvent() && !unknownQuarantine.hard(), "未知 DLL 隔离策略不应 hard");
      Decision quarantineDecision =
          new FairPlayEnforcementEngine(Policy.standard()).assess(2003L, 1_000L, unknownQuarantine);
      check(quarantineDecision.grade() == Grade.QUARANTINE, "未知 DLL 隔离策略应命中 QUARANTINE");

      // 5. 未知未签名 DLL -> AUTO_SUSPEND 策略
      SecurityHashWhitelist suspendList =
          SecurityHashWhitelist.loadFromFile(tempConfig, UnknownDllPolicy.AUTO_SUSPEND);
      Signal unknownSuspend =
          suspendList.verifyDllHash("C:\\Temp\\cheat_inject.dll", MD5_TAMPERED);
      check(!unknownSuspend.allowedEvent() && unknownSuspend.hard(), "未知 DLL 封禁策略应 hard=true");
      Decision suspendDecision =
          new FairPlayEnforcementEngine(Policy.standard()).assess(2004L, 1_000L, unknownSuspend);
      check(suspendDecision.grade() == Grade.AUTO_SUSPEND, "未知 DLL 封禁策略应命中 AUTO_SUSPEND");

      // 6. 运行时快照深度不可变校验
      Map<String, Set<String>> resSnap = quarantineList.resourceSnapshot();
      boolean mapImmutable = false;
      try {
        resSnap.put("hack.xml", Set.of(MD5_VALID_A));
      } catch (UnsupportedOperationException expected) {
        mapImmutable = true;
      }
      check(mapImmutable, "资源快照 Map 必须不可变");

      boolean setImmutable = false;
      try {
        resSnap.get("data/table/skillinfo.xml").add(MD5_TAMPERED);
      } catch (UnsupportedOperationException expected) {
        setImmutable = true;
      }
      check(setImmutable, "资源快照内部 Set 必须不可变");
    } finally {
      Files.deleteIfExists(tempConfig);
    }
  }

  private static void testPathNormalizationEscapeAndUnarmedMode() {
    SecurityHashWhitelist whitelist =
        SecurityHashWhitelist.builder().addResourceHash("data/skill.pak", MD5_VALID_A).build();
    check(whitelist.isArmed(), "配置资源哈希后白名单应处于已武装状态");

    // 1. 等价相对路径配篡改哈希必须命中 RESOURCE (hard=true)
    for (String alias : new String[] {"data/./skill.pak", "data/x/../skill.pak", "data/skill.pak/"}) {
      Signal tamper = whitelist.verifyResourceHash(alias, MD5_TAMPERED);
      check(!tamper.allowedEvent() && tamper.kind() == Kind.RESOURCE && tamper.hard(),
          "等价路径篡改哈希必须触发 RESOURCE hard=true: " + alias);
      check(
          whitelist.verifyResourceHash(alias, MD5_VALID_A) == Signal.OK,
          "等价路径配合法哈希应返回 OK: " + alias);
    }

    // 2. 根目录逃逸与含 NUL/控制字符路径必须返回高危篡改信号而非 OK
    for (String malicious :
        new String[] {"../skill.pak", "data/../../skill.pak", "data/\0skill.pak", "data/skill.pak\0", "data/skill\n.pak"}) {
      Signal blocked = whitelist.verifyResourceHash(malicious, MD5_VALID_A);
      check(!blocked.allowedEvent() && blocked.kind() == Kind.RESOURCE && blocked.hard(),
          "非法逃逸或控制字符路径必须阻断: " + malicious);
    }

    // 3. 未武装空表安全模式不误封正常 DLL，但仍拦截逃逸/控制字符路径
    SecurityHashWhitelist unarmed = SecurityHashWhitelist.emptyUnarmed();
    check(!unarmed.isArmed(), "emptyUnarmed 应返回未武装状态");
    check(
        unarmed.verifyDllHash("C:\\Windows\\System32\\d3d9.dll", MD5_TAMPERED) == Signal.OK,
        "未武装空表下正常 DLL 不应误判 QUARANTINE");
    Signal unarmedEscape = unarmed.verifyDllHash("../evil.dll", MD5_VALID_A);
    check(!unarmedEscape.allowedEvent() && unarmedEscape.hard(), "未武装空表下逃逸 DLL 路径仍必须拦截");

    // 4. 未知资源策略支持 OBSERVE 与 QUARANTINE
    SecurityHashWhitelist observeList =
        SecurityHashWhitelist.builder()
            .addResourceHash("data/skill.pak", MD5_VALID_A)
            .unknownResourcePolicy(UnknownResourcePolicy.OBSERVE)
            .build();
    Signal unknownObs = observeList.verifyResourceHash("data/new_event.pak", MD5_VALID_A);
    check(!unknownObs.allowedEvent() && unknownObs.kind() == Kind.RESOURCE && !unknownObs.hard(),
        "OBSERVE 策略下未知资源应返回非 hard RESOURCE 信号");

    SecurityHashWhitelist quarantineResList =
        SecurityHashWhitelist.builder()
            .addResourceHash("data/skill.pak", MD5_VALID_A)
            .unknownResourcePolicy(UnknownResourcePolicy.QUARANTINE)
            .build();
    Signal unknownQuar = quarantineResList.verifyResourceHash("data/new_event.pak", MD5_VALID_A);
    check(!unknownQuar.allowedEvent() && unknownQuar.weight() == 85 && !unknownQuar.hard(),
        "QUARANTINE 策略下未知资源应返回 85 权重隔离信号");
  }

  private static void testOverflowSplitBypassAndWarmupRollback() {
    var validator = new PacketDriftCrossValidator();

    // 1. 丢包计数溢出构造：deltaServerFrames=10, discardedCount=Long.MAX_VALUE-5 必须命中 RATE
    var overflowSession = new Session("l001-overflow", null, Stage.GAME);
    long overflowBaseMs = overflowSession.connectedAt().toEpochMilli() + 10_000L;
    simulateRx(overflowSession, 10, 64);
    Signal overflowSig =
        validator.onDiscardedPackets(overflowSession, overflowBaseMs, Long.MAX_VALUE - 5L);
    check(!overflowSig.allowedEvent() && overflowSig.kind() == Kind.RATE,
        "discardedCount=Long.MAX_VALUE-5 不得溢出变负放行，应命中 RATE");

    // 2. 900ms 拆分变速报包：连续 3 次间隔 900ms 上报 1800ms（总 2700ms / 上报 5400ms）触发 CLOCK
    var splitClockSession = new Session("l001-split-clock", null, Stage.GAME);
    long clockBaseMs = splitClockSession.connectedAt().toEpochMilli() + 10_000L;
    simulateRx(splitClockSession, 20, 64);
    check(
        validator.onPacketSendStatistics(splitClockSession, clockBaseMs, 20, 1_000L) == Signal.OK,
        "拆分时钟基线建立");
    boolean hitClock = false;
    for (int i = 1; i <= 3; i++) {
      simulateRx(splitClockSession, 10, 64);
      Signal sig =
          validator.onPacketSendStatistics(
              splitClockSession, clockBaseMs + i * 900L, 20L + i * 10L, 1_800L);
      if (!sig.allowedEvent() && sig.kind() == Kind.CLOCK) {
        hitClock = true;
      }
    }
    check(hitClock, "连续 3 次 900ms 间隔上报 1800ms 必须累计触发 CLOCK");

    // 3. 小额丢包拆分：10s 窗口内连续 4 次每次上报 8 个丢包（<=10，累计 32 且丢包率 > 0.25）触发 RATE
    var splitDiscardSession = new Session("l001-split-discard", null, Stage.GAME);
    long discardBaseMs = splitDiscardSession.connectedAt().toEpochMilli() + 10_000L;
    boolean hitSplitDiscard = false;
    for (int i = 0; i < 4; i++) {
      simulateRx(splitDiscardSession, 10, 64);
      Signal sig = validator.onDiscardedPackets(splitDiscardSession, discardBaseMs + i * 1_000L, 8L);
      if (!sig.allowedEvent() && sig.kind() == Kind.RATE) {
        hitSplitDiscard = true;
      }
    }
    check(hitSplitDiscard, "窗口内连续 4 次小额丢包 8 累计 32 必须触发 RATE");

    // 4. 预热期时钟回拨：nowServerMs < connectedMs 仍处于预热保护态，不误报
    var rollbackSession = new Session("l001-warmup-rollback", null, Stage.GAME);
    long connectedMs = rollbackSession.connectedAt().toEpochMilli();
    simulateRx(rollbackSession, 200, 64);
    check(
        validator.onPacketSendStatistics(rollbackSession, Math.max(0L, connectedMs - 500L), 10, 5_000L)
            == Signal.OK,
        "nowServerMs < connectedMs 时发包统计应保持预热保护");
    check(
        validator.onDiscardedPackets(rollbackSession, Math.max(0L, connectedMs - 200L), 100L)
            == Signal.OK,
        "nowServerMs < connectedMs 时丢包统计应保持预热保护");
  }

  public static void main(String[] args) throws Exception {
    testNormalPeriodicFluctuationZeroFalsePositive();
    testWarmupAndSequenceRollback();
    testSpeedhackHitsClock();
    testPacketInterceptHitsRate();
    testDiscardedPacketsRiskAccumulation();
    testWhitelistTamperAndUnknownDllPolicies();
    testPathNormalizationEscapeAndUnarmedMode();
    testOverflowSplitBypassAndWarmupRollback();
    System.out.println("L001DriftAndWhitelistTest PASSED (" + assertions + " assertions)");
  }
}
