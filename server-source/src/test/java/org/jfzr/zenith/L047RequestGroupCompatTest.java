// 【模块职责】验证 RequestGroup.Compatibility 的参数校验、domain 归属留存、统一安全闸门、审计日志与异常隔离。
// 【上游入口与下游输出】独立临时 SQLite + EmbeddedChannel + Logback ListAppender → RequestGroup / P4FeatureRouter / EconomyPacketRouter。
// 【线程模型与不变量】单 JVM 隔离夹具，验证默认拒绝、选角前 0x80EA 放行、跨场景拦截与异常脱敏不中断调用链。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 RequestGroup 契约或场景策略后必须重跑本专项测试。
package org.jfzr.zenith;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.feature.P4FeatureRouter;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.RequestGroup;
import org.jfzr.gateway.RequestGroup.ScenePolicy;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Scope;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class L047RequestGroupCompatTest {
  private static final int OP_OPTION_QUERY = 0x80EA;
  private static final int OP_OPTION_UPDATE = 0xF969;
  private static final int OP_MAIL_LIST = 0xF150;
  private static final int OP_MAIL_READ = 0x9CCC;
  private static final int OP_BANK_INIT = 0xE8DF;
  private static final int OP_REPAIR = 0xD1E1;
  private static final int OP_UNKNOWN = 0xBEEF;

  private L047RequestGroupCompatTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l047-request-group-compat-");
    Path resourceRoot = prepareMinimalResources(work);
    System.setProperty("jfzr.resource.root", resourceRoot.toString());
    System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
    System.setProperty("jfzr.frame.mode", "framed");

    Logger logger = (Logger) LoggerFactory.getLogger(RequestGroup.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      verifyBindValidationAndMetadata();
      verifyNullAndNullDatabaseFailClosed(appender);
      verifyRuntimeSecurityGatesAndIsolation(work, appender);
      verifyRealRoutersCompatibility(work, appender);
    } finally {
      logger.detachAppender(appender);
      appender.stop();
    }
    System.out.println("L047_REQUEST_GROUP_COMPAT PASS");
  }

  private static void verifyBindValidationAndMetadata() {
    var compat = new RequestGroup.Compatibility();
    RequestGroup.Request noop = (ctx, s, p) -> true;

    expectIllegalArg(() -> compat.bind(null, Scope.ALL, noop, 0x1001), "null domain");
    expectIllegalArg(() -> compat.bind("   ", Scope.ALL, noop, 0x1001), "blank domain");
    expectIllegalArg(() -> compat.bind("character.mail", null, noop, 0x1001), "null scope");
    expectIllegalArg(() -> compat.bind("character.mail", Scope.VANILLA, noop, 0x1001), "vanilla scope");
    expectIllegalArg(() -> compat.bind("character.mail", Scope.ENDGAME, noop, 0x1001), "endgame scope");
    expectIllegalArg(() -> compat.bind("character.mail", Scope.ALL, null, 0x1001), "null action");
    expectIllegalArg(() -> compat.bind("character.mail", Scope.ALL, noop, (int[]) null), "null codes");
    expectIllegalArg(() -> compat.bind("character.mail", Scope.ALL, noop), "empty codes");
    expectIllegalArg(() -> compat.bind("character.mail", Scope.ALL, noop, -1), "negative opcode");
    expectIllegalArg(() -> compat.bind("character.mail", Scope.ALL, noop, 65536), "overflow opcode");
    expectIllegalArg(
        () -> compat.bind("character.mail", Scope.ALL, noop, 0x1002, 65536),
        "partial overflow must fail atomically");
    require(compat.domainOf(0x1002, true) == null, "failed bind must not leave partial slot");

    expectIllegalState(
        () -> compat.bind("character.mail", Scope.ALL, noop, 0x1003, 0x1003),
        "duplicate opcode in single bind");
    require(compat.domainOf(0x1003, true) == null, "duplicate in single bind must be atomic");

    compat.bind("character.mail", Scope.ALL, noop, OP_MAIL_LIST);
    compat.bind("character.bank", Scope.SOLO, noop, OP_BANK_INIT);
    compat.bind("economy.order", Scope.SOLO, noop, OP_REPAIR);
    compat.bind("unregistered.custom", Scope.ALL, noop, 0x2222);

    expectIllegalState(
        () -> compat.bind("character.mail", Scope.ALL, noop, OP_MAIL_LIST),
        "duplicate across binds");

    require("character.mail".equals(compat.domainOf(OP_MAIL_LIST, false)), "retain mail domain");
    require(compat.policyOf(OP_MAIL_LIST, false) == ScenePolicy.ANY, "mail policy must be ANY");
    require(compat.domainOf(OP_BANK_INIT, false) == null, "solo bank hidden when solo disabled");
    require("character.bank".equals(compat.domainOf(OP_BANK_INIT, true)), "retain bank domain");
    require(compat.policyOf(OP_BANK_INIT, true) == ScenePolicy.TOWN_ONLY, "bank policy TOWN_ONLY");
    require(compat.policyOf(OP_REPAIR, true) == ScenePolicy.TOWN_ONLY, "order policy TOWN_ONLY");
    require(compat.policyOf(0x2222, true) == ScenePolicy.DENY_ALL, "unknown domain DENY_ALL");
  }

  private static void verifyNullAndNullDatabaseFailClosed(ListAppender<ILoggingEvent> appender)
      throws Exception {
    var compat = new RequestGroup.Compatibility();
    AtomicInteger calls = new AtomicInteger();
    compat.bind("character.bank", Scope.SOLO, (c, s, p) -> {
      calls.incrementAndGet();
      return true;
    }, OP_BANK_INIT);
    compat.bind("character.mail", Scope.ALL, (c, s, p) -> {
      calls.incrementAndGet();
      return true;
    }, OP_MAIL_LIST);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("l047-null-db", channel, Stage.GAME);
      session.account("l047_null_db");
      session.characterId(101);
      session.villageEntry(true);
      GameContext nullDbCtx = constructStubContext(null);

      require(!compat.run(null, session, new Packet(OP_BANK_INIT, new byte[0])), "null context");
      require(!compat.run(nullDbCtx, null, new Packet(OP_BANK_INIT, new byte[0])), "null session");
      require(!compat.run(nullDbCtx, session, null), "null packet");
      require(!compat.run(nullDbCtx, session, new Packet(-1, new byte[0])), "negative op");
      require(!compat.run(nullDbCtx, session, new Packet(65536, new byte[0])), "overflow op");

      long restrictedBefore = compat.restrictedHits();
      require(
          !compat.run(nullDbCtx, session, new Packet(OP_BANK_INIT, new byte[0])),
          "null database must fail-closed to solo=false without NPE");
      require(compat.restrictedHits() == restrictedBefore + 1, "restrictedHits incremented");

      long deniedBefore = compat.deniedHits();
      require(
          !compat.run(nullDbCtx, session, new Packet(OP_MAIL_LIST, new byte[0])),
          "null sessions on Scope.ALL must fail-closed without NPE");
      require(compat.deniedHits() == deniedBefore + 1, "deniedHits incremented for null sessions");
      require(
          hasMessage(appender.list, "not_active_account_owner", "0xF150"),
          "null sessions fail-closed must audit not_active_account_owner");

      require(calls.get() == 0, "null/fail-closed checks must never invoke handler");
      require(
          hasMessage(appender.list, "rejected solo-disabled opcode", "0xE8DF"),
          "solo-disabled audit log must include opcodeHex");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyRuntimeSecurityGatesAndIsolation(
      Path work, ListAppender<ILoggingEvent> appender) throws Exception {
    try (GameContext soloCtx = openContext(work.resolve("solo.sqlite"), true);
        GameContext vanillaCtx = openContext(work.resolve("vanilla.sqlite"), false)) {
      CharacterDao.Character actor = seedActor(soloCtx.database(), "l047_hero");
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        verifyUnknownAndSoloDisabled(vanillaCtx, channel, actor, appender);
        verifySessionCharacterLoadingAndSceneGates(soloCtx, channel, actor, appender);
        verifyAlignedMainChainSecurityGates(soloCtx, channel, actor, appender);
        verifyExceptionIsolationAndErrorPropagation(soloCtx, channel, actor, appender);
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void verifyUnknownAndSoloDisabled(
      GameContext vanillaCtx,
      EmbeddedChannel channel,
      CharacterDao.Character actor,
      ListAppender<ILoggingEvent> appender) {
    var compat = new RequestGroup.Compatibility();
    AtomicInteger calls = new AtomicInteger();
    compat.bind("economy.order", Scope.SOLO, (c, s, p) -> {
      calls.incrementAndGet();
      return true;
    }, OP_REPAIR);

    Session session = selectedTownSession(channel, actor);
    appender.list.clear();
    require(!compat.run(vanillaCtx, session, new Packet(OP_UNKNOWN, new byte[0])), "unknown op");
    require(compat.unregisteredHits() == 1L, "unregisteredHits must increment");
    require(
        hasMessage(appender.list, "rejected unregistered opcode", "0xBEEF"),
        "unregistered audit must contain opcodeHex");

    require(!compat.run(vanillaCtx, session, new Packet(OP_REPAIR, new byte[0])), "solo disabled");
    require(compat.restrictedHits() == 1L, "restrictedHits must increment");
    require(
        hasMessage(appender.list, "rejected solo-disabled opcode", "0xD1E1"),
        "solo-disabled audit must contain opcodeHex");
    require(calls.get() == 0, "handler must not run for unknown or disabled solo opcodes");
  }

  private static void verifySessionCharacterLoadingAndSceneGates(
      GameContext soloCtx,
      EmbeddedChannel channel,
      CharacterDao.Character actor,
      ListAppender<ILoggingEvent> appender) {
    var compat = new RequestGroup.Compatibility();
    AtomicInteger calls = new AtomicInteger();
    RequestGroup.Request counter = (c, s, p) -> {
      calls.incrementAndGet();
      return true;
    };
    compat.bind("gateway.settings", Scope.ALL, counter, OP_OPTION_QUERY, OP_OPTION_UPDATE);
    compat.bind("character.mail", Scope.ALL, counter, OP_MAIL_LIST, OP_MAIL_READ);
    compat.bind("character.bank", Scope.SOLO, counter, OP_BANK_INIT);
    compat.bind("economy.order", Scope.SOLO, counter, OP_REPAIR);
    compat.bind("unregistered.domain", Scope.ALL, counter, 0x3333);

    Session preChar = new Session("l047-prechar", channel, Stage.GAME);
    preChar.account("l047_hero");
    soloCtx.sessions().claimAccountOwnership(preChar);
    require(
        compat.run(soloCtx, preChar, new Packet(OP_OPTION_QUERY, new byte[0])),
        "0x80EA must be allowed before character selection");
    require(calls.get() == 1, "0x80EA handler must execute");
    require(
        !compat.run(soloCtx, preChar, new Packet(OP_OPTION_UPDATE, new byte[0])),
        "0xF969 must require character");
    require(
        !compat.run(soloCtx, preChar, new Packet(OP_MAIL_LIST, new byte[0])),
        "mail must require character");

    Session session = selectedTownSession(channel, actor);
    soloCtx.sessions().claimAccountOwnership(session);
    require(session.gate().open("sector_load"), "loading gate must open");
    require(!compat.run(soloCtx, session, new Packet(OP_REPAIR, new byte[0])), "loading gate deny");
    require(hasMessage(appender.list, "loading_gate_open", "0xD1E1"), "loading gate audited");
    session.gate().close(session, null, "load_done");

    // Dungeon, town, DENY_ALL, and revoked session checks.
    verifySceneAndRevocationGates(soloCtx, compat, session, calls, appender);
  }

  private static void verifySceneAndRevocationGates(
      GameContext soloCtx,
      RequestGroup.Compatibility compat,
      Session session,
      AtomicInteger calls,
      ListAppender<ILoggingEvent> appender) {
    session.villageEntry(false);
    session.dungeonRunId("run-l047-1");
    require(!compat.run(soloCtx, session, new Packet(OP_BANK_INIT, new byte[0])), "bank in dungeon");
    require(!compat.run(soloCtx, session, new Packet(OP_REPAIR, new byte[0])), "order in dungeon");
    require(compat.run(soloCtx, session, new Packet(OP_MAIL_LIST, new byte[0])), "mail in dungeon");
    require(compat.run(soloCtx, session, new Packet(OP_MAIL_READ, new byte[0])), "read in dungeon");

    session.villageEntry(true);
    session.dungeonRunId(null);
    require(compat.run(soloCtx, session, new Packet(OP_BANK_INIT, new byte[0])), "bank in town");
    require(compat.run(soloCtx, session, new Packet(OP_REPAIR, new byte[0])), "order in town");
    require(!compat.run(soloCtx, session, new Packet(0x3333, new byte[0])), "DENY_ALL domain");

    session.revoke();
    require(!compat.run(soloCtx, session, new Packet(OP_OPTION_QUERY, new byte[0])), "revoked 0x80EA");
    require(!compat.run(soloCtx, session, new Packet(OP_REPAIR, new byte[0])), "revoked order");
    require(hasMessage(appender.list, "session_revoked", "0x80EA"), "revoked session audited");
    require(calls.get() == 5, "unexpected handler invocation count: " + calls.get());
  }

  private static void verifyExceptionIsolationAndErrorPropagation(
      GameContext soloCtx,
      EmbeddedChannel channel,
      CharacterDao.Character actor,
      ListAppender<ILoggingEvent> appender) {
    var compat = new RequestGroup.Compatibility();
    AtomicInteger healthyCalls = new AtomicInteger();
    compat.bind("economy.order", Scope.SOLO, (c, s, p) -> {
      throw new RuntimeException("secret-internal-sql-token");
    }, OP_REPAIR);
    compat.bind("character.mail", Scope.ALL, (c, s, p) -> {
      healthyCalls.incrementAndGet();
      return true;
    }, OP_MAIL_LIST);
    compat.bind("character.visibility", Scope.ALL, (c, s, p) -> {
      throw new AssertionError("fatal-vm-check");
    }, 0x78A0);

    Session session = selectedTownSession(channel, actor);
    soloCtx.sessions().claimAccountOwnership(session);
    appender.list.clear();
    require(
        !compat.run(soloCtx, session, new Packet(OP_REPAIR, new byte[0])),
        "RuntimeException must be isolated and return false");
    require(compat.executionFailureHits() == 1L, "executionFailureHits must increment");
    boolean sawSanitizedError = false;
    for (ILoggingEvent event : appender.list) {
      String msg = event.getFormattedMessage();
      require(!msg.contains("secret-internal-sql-token"), "internal exception message leaked");
      if (msg.contains("isolated handler failure") && msg.contains("RuntimeException")) {
        require(event.getThrowableProxy() == null, "exception object / stack trace must not leak");
        sawSanitizedError = true;
      }
    }
    require(sawSanitizedError, "expected sanitized isolation error log");

    require(
        compat.run(soloCtx, session, new Packet(OP_MAIL_LIST, new byte[0])),
        "subsequent valid packet must succeed after isolated RuntimeException");
    require(healthyCalls.get() == 1, "subsequent valid handler must execute");

    boolean errorPropagated = false;
    try {
      compat.run(soloCtx, session, new Packet(0x78A0, new byte[0]));
    } catch (AssertionError expected) {
      errorPropagated = "fatal-vm-check".equals(expected.getMessage());
    }
    require(errorPropagated, "java.lang.Error must not be swallowed");
  }

  private static void verifyAlignedMainChainSecurityGates(
      GameContext soloCtx,
      EmbeddedChannel channel,
      CharacterDao.Character actor,
      ListAppender<ILoggingEvent> appender)
      throws Exception {
    var compat = new RequestGroup.Compatibility();
    AtomicInteger calls = new AtomicInteger();
    RequestGroup.Request counter = (c, s, p) -> {
      calls.incrementAndGet();
      return true;
    };
    final int opAllowedDuringLoading = 0xD102;
    compat.bind("gateway.settings", Scope.ALL, counter, OP_OPTION_QUERY, OP_OPTION_UPDATE);
    compat.bind("character.mail", Scope.ALL, counter, OP_MAIL_LIST, opAllowedDuringLoading);
    compat.bind("economy.order", Scope.SOLO, counter, OP_REPAIR);

    // 1. Unbound session and displaced old owner (isRevoked == false, isActiveAccountOwner == false)
    appender.list.clear();
    Session unbound = selectedTownSession(channel, actor);
    unbound.account("l047_unbound");
    require(!compat.run(soloCtx, unbound, new Packet(OP_MAIL_LIST, new byte[0])), "unbound denied");
    require(hasMessage(appender.list, "not_active_account_owner", "0xF150"), "unbound audited");

    appender.list.clear();
    Session oldOwner = selectedTownSession(channel, actor);
    oldOwner.account("l047_displaced");
    soloCtx.sessions().claimAccountOwnership(oldOwner);
    Session newOwner = selectedTownSession(channel, actor);
    newOwner.account("l047_displaced");
    soloCtx.sessions().claimAccountOwnership(newOwner);
    require(!oldOwner.isRevoked(), "displaced old owner must not be revoked");
    require(!soloCtx.sessions().isActiveAccountOwner(oldOwner), "old owner lost ownership");
    require(!compat.run(soloCtx, oldOwner, new Packet(OP_MAIL_LIST, new byte[0])), "displaced denied");
    require(hasMessage(appender.list, "not_active_account_owner", "0xF150"), "displaced audited");

    // 2. shutdownRequested(true)
    appender.list.clear();
    Session shuttingDown = selectedTownSession(channel, actor);
    shuttingDown.account("l047_shutdown");
    soloCtx.sessions().claimAccountOwnership(shuttingDown);
    shuttingDown.shutdownRequested(true);
    require(
        !compat.run(soloCtx, shuttingDown, new Packet(OP_MAIL_LIST, new byte[0])),
        "shutdownRequested must be denied");
    require(
        hasMessage(appender.list, "session_shutdown_requested", "0xF150"),
        "shutdownRequested audited");

    // 3. LoadingGate overflowed() even when isOpen() == false and opcode in isAllowedDuringLoading
    appender.list.clear();
    Session overflowed = selectedTownSession(channel, actor);
    overflowed.account("l047_overflow");
    soloCtx.sessions().claimAccountOwnership(overflowed);
    triggerLoadingGateOverflow(overflowed.gate());
    require(!overflowed.gate().isOpen() && overflowed.gate().overflowed(), "gate must be overflowed & closed");
    require(
        !compat.run(soloCtx, overflowed, new Packet(opAllowedDuringLoading, new byte[0])),
        "overflowed gate must deny even loading-allowed opcode");
    require(
        hasMessage(appender.list, "loading_gate_overflowed", "0xD102"),
        "loading_gate_overflowed audited");

    // 4. LoadingGate expired() even when isOpen() == false and opcode in isAllowedDuringLoading
    appender.list.clear();
    Session expired = selectedTownSession(channel, actor);
    expired.account("l047_expired");
    soloCtx.sessions().claimAccountOwnership(expired);
    triggerLoadingGateExpiration(expired.gate());
    require(
        !compat.run(soloCtx, expired, new Packet(opAllowedDuringLoading, new byte[0])),
        "expired gate must deny on first expiration check");
    require(!expired.gate().isOpen() && expired.gate().expired(), "gate must be expired & closed");
    require(
        !compat.run(soloCtx, expired, new Packet(opAllowedDuringLoading, new byte[0])),
        "expired gate must remain denied when closed");
    require(
        hasMessage(appender.list, "loading_gate_expired", "0xD102"),
        "loading_gate_expired audited");

    // 5. secondPasswordRequired && !secondPasswordAuthenticated: deny 0xF150/0xF969, allow 0x80EA
    appender.list.clear();
    Session unauthed2fa = selectedTownSession(channel, actor);
    unauthed2fa.account("l047_2fa");
    soloCtx.sessions().claimAccountOwnership(unauthed2fa);
    unauthed2fa.secondPasswordRequired(true);
    unauthed2fa.secondPasswordAuthenticated(false);
    require(
        !compat.run(soloCtx, unauthed2fa, new Packet(OP_MAIL_LIST, new byte[0])),
        "0xF150 must be denied before second password");
    require(
        hasMessage(appender.list, "second_password_required", "0xF150"),
        "second_password_required audited for 0xF150");
    require(
        !compat.run(soloCtx, unauthed2fa, new Packet(OP_OPTION_UPDATE, new byte[0])),
        "0xF969 must be denied before second password");
    require(
        compat.run(soloCtx, unauthed2fa, new Packet(OP_OPTION_QUERY, new byte[0])),
        "0x80EA in gateway.settings must be allowed before second password");
    require(calls.get() == 1, "only 0x80EA should have executed handler, got " + calls.get());
  }

  private static void verifyRealRoutersCompatibility(
      Path work, ListAppender<ILoggingEvent> appender) throws Exception {
    try (GameContext soloCtx = openContext(work.resolve("routers.sqlite"), true)) {
      CharacterDao.Character actor = seedActor(soloCtx.database(), "l047_router");
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session preChar = new Session("l047-router-prechar", channel, Stage.GAME);
        preChar.account("l047_router");
        soloCtx.sessions().claimAccountOwnership(preChar);
        require(
            P4FeatureRouter.handle(soloCtx, preChar, new Packet(OP_OPTION_QUERY, new byte[0])),
            "P4FeatureRouter must still allow pre-character 0x80EA");
        require(
            !P4FeatureRouter.handle(soloCtx, preChar, new Packet(OP_OPTION_UPDATE, new byte[0])),
            "P4FeatureRouter must block pre-character 0xF969");

        // Second password checks through P4FeatureRouter
        appender.list.clear();
        Session twoFaSession = selectedTownSession(channel, actor);
        twoFaSession.account("l047_router_2fa");
        soloCtx.sessions().claimAccountOwnership(twoFaSession);
        twoFaSession.secondPasswordRequired(true);
        twoFaSession.secondPasswordAuthenticated(false);
        require(
            !P4FeatureRouter.handle(soloCtx, twoFaSession, new Packet(OP_OPTION_UPDATE, new byte[0])),
            "P4FeatureRouter must block 0xF969 before second password");
        require(
            hasMessage(appender.list, "second_password_required", "0xF969"),
            "P4FeatureRouter 0xF969 second_password_required audited");
        require(
            P4FeatureRouter.handle(soloCtx, twoFaSession, new Packet(OP_OPTION_QUERY, new byte[0])),
            "P4FeatureRouter must allow 0x80EA before second password");

        // shutdownRequested through P4FeatureRouter
        appender.list.clear();
        Session shutdownSession = selectedTownSession(channel, actor);
        shutdownSession.account("l047_router_shutdown");
        soloCtx.sessions().claimAccountOwnership(shutdownSession);
        shutdownSession.shutdownRequested(true);
        require(
            !P4FeatureRouter.handle(soloCtx, shutdownSession, new Packet(OP_OPTION_UPDATE, new byte[0])),
            "P4FeatureRouter must block shutdownRequested session");
        require(
            hasMessage(appender.list, "session_shutdown_requested", "0xF969"),
            "P4FeatureRouter shutdownRequested audited");

        // LoadingGate overflowed & expired through P4FeatureRouter
        appender.list.clear();
        Session overflowSession = selectedTownSession(channel, actor);
        overflowSession.account("l047_router_overflow");
        soloCtx.sessions().claimAccountOwnership(overflowSession);
        triggerLoadingGateOverflow(overflowSession.gate());
        require(
            !P4FeatureRouter.handle(soloCtx, overflowSession, new Packet(OP_OPTION_UPDATE, new byte[0])),
            "P4FeatureRouter must block overflowed loading gate");
        require(
            hasMessage(appender.list, "loading_gate_overflowed", "0xF969"),
            "P4FeatureRouter overflow audited");

        appender.list.clear();
        Session expiredSession = selectedTownSession(channel, actor);
        expiredSession.account("l047_router_expired");
        soloCtx.sessions().claimAccountOwnership(expiredSession);
        triggerLoadingGateExpiration(expiredSession.gate());
        require(
            !P4FeatureRouter.handle(soloCtx, expiredSession, new Packet(OP_OPTION_UPDATE, new byte[0])),
            "P4FeatureRouter must block expired loading gate");
        require(
            hasMessage(appender.list, "loading_gate_expired", "0xF969"),
            "P4FeatureRouter expired audited");

        Session dungeonSession = selectedTownSession(channel, actor);
        dungeonSession.account("l047_router_dungeon");
        soloCtx.sessions().claimAccountOwnership(dungeonSession);
        dungeonSession.villageEntry(false);
        dungeonSession.dungeonRunId("run-dungeon-9");
        require(
            !EconomyPacketRouter.tryHandle(
                soloCtx, dungeonSession, new Packet(OP_BANK_INIT, new byte[0])),
            "EconomyPacketRouter must block bank in dungeon");
        require(
            !EconomyPacketRouter.tryHandle(
                soloCtx, dungeonSession, new Packet(OP_REPAIR, new byte[] {0})),
            "EconomyPacketRouter must block order in dungeon");
        require(
            EconomyPacketRouter.tryHandle(
                soloCtx, dungeonSession, new Packet(OP_MAIL_LIST, new byte[0])),
            "EconomyPacketRouter must allow mail list in dungeon");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void triggerLoadingGateOverflow(LoadingGate gate) {
    require(gate.open("l047_overflow"), "loading gate must open before overflow");
    int gatedOp = LoadingGate.GATED_OPS.iterator().next();
    byte[] oversized = new byte[(int) LoadingGate.MAX_BUFFERED_BYTES + 1];
    require(gate.intercept(gatedOp, oversized), "oversized frame must trigger overflow");
  }

  private static void triggerLoadingGateExpiration(LoadingGate gate) throws Exception {
    require(gate.open("l047_expire"), "loading gate must open before expiration");
    Field openedAtField = LoadingGate.class.getDeclaredField("openedAt");
    openedAtField.setAccessible(true);
    openedAtField.setLong(gate, System.currentTimeMillis() - LoadingGate.TIMEOUT_MS - 1000L);
  }

  private static Session selectedTownSession(
      EmbeddedChannel channel, CharacterDao.Character actor) {
    Session session = new Session("l047-town", channel, Stage.GAME);
    session.account("l047_hero");
    session.selectCharacter(actor);
    session.villageEntry(true);
    session.combatPlayerHp(100.0);
    return session;
  }

  private static GameContext openContext(Path dbPath, boolean soloEnabled) throws Exception {
    Files.deleteIfExists(dbPath);
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("singleplayer.rebalance.enabled", Boolean.toString(soloEnabled));
    ServerConfig config = ServerConfig.load();
    require(config.soloBalance().enabled() == soloEnabled, "soloBalance enabled mismatch");
    Database db = new Database(config.databasePath(), config.soloBalance());
    try {
      db.applySchema();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } catch (Exception failure) {
      db.close();
      throw failure;
    }
  }

  private static GameContext constructStubContext(Database db) throws Exception {
    if (db == null) {
      var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
      unsafeField.setAccessible(true);
      var unsafe = (sun.misc.Unsafe) unsafeField.get(null);
      return (GameContext) unsafe.allocateInstance(GameContext.class);
    }
    ServerConfig config = ServerConfig.load();
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static CharacterDao.Character seedActor(Database db, String login) {
    var account = new AccountDao(db).findOrCreate(login, "");
    var actor = new CharacterDao(db).create(account.id(), 0, login + "_char", 1);
    require(actor != null && actor.id() > 0, "failed to seed actor");
    return actor;
  }

  private static Path prepareMinimalResources(Path work) throws Exception {
    Path resourceRoot = work.resolve("resource");
    Path formula = resourceRoot.resolve("Common/Script/Formula/ScoreFomula.lua");
    Files.createDirectories(formula.getParent());
    Files.writeString(
        formula,
        "function CalculateScore(avgChainkill, avgMultikill)\n"
            + "  return avgChainkill * 1.0 + avgMultikill * 1.0\n"
            + "end\n",
        StandardCharsets.ISO_8859_1);
    return resourceRoot;
  }

  private static boolean hasMessage(List<ILoggingEvent> events, String partA, String partB) {
    for (ILoggingEvent event : events) {
      String msg = event.getFormattedMessage();
      if (msg != null && msg.contains(partA) && msg.contains(partB)) {
        return true;
      }
    }
    return false;
  }

  private static void expectIllegalArg(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage() != null && !expected.getMessage().isBlank(), label);
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static void expectIllegalState(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      require(expected.getMessage() != null && !expected.getMessage().isBlank(), label);
      return;
    }
    throw new AssertionError("Expected IllegalStateException for: " + label);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
