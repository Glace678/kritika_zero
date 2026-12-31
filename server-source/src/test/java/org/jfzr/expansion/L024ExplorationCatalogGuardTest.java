package org.jfzr.expansion;

import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.jfzr.expansion.l024.L024EffectPathPolicy;
import org.jfzr.expansion.l024.L024ExplorationEffectGuard;
import org.jfzr.expansion.l024.L024ExplorationEffectGuard.DecisionCode;
import org.jfzr.expansion.l024.L024ExplorationEffectGuard.GuardDecision;
import org.jfzr.expansion.l024.L024SafeExplorationCatalogScanner;
import org.jfzr.feature.zenith.ExplorationEffectCatalogService;

public final class L024ExplorationCatalogGuardTest {
  private static final String FALLBACK = L024EffectPathPolicy.FALLBACK_EFFECT;

  public static void main(String[] args) throws Exception {
    Path workspace = Files.createTempDirectory("l024-guard-test-");
    try {
      Path fixtureRoot = buildFixtureTree(workspace);
      Path dbFile = buildUnlockDatabase(workspace);
      String roUri = "jdbc:sqlite:file:" + dbFile.toAbsolutePath().toString().replace('\\', '/') + "?mode=ro";

      L024SafeExplorationCatalogScanner.ScanCatalog catalog =
          L024SafeExplorationCatalogScanner.scan(fixtureRoot);
      verifyScannerZeroTrust(catalog, fixtureRoot);

      L024ExplorationEffectGuard guard = L024ExplorationEffectGuard.fromCatalog(catalog);
      try (Connection roConn = DriverManager.getConnection(roUri)) {
        verifyUnlockedPlayerEffectAllowed(guard, roConn);
        verifyMissingReferenceSafeFallbackZeroNpe(guard, roConn);
        verifyBossAndUnknownEffectsBlocked(guard, roConn);
        verifyUnunlockedCharacterBlocked(guard, roConn, workspace);
        verifyPathTraversalAndNoPathLeakage(guard, roConn, fixtureRoot.toRealPath());
        verifyCanonicalPathAndDirectorySpoofBlocked(guard, roConn);
        verifyInfixCamelTokensAndNoFalsePositive(workspace, guard, roConn);
        verifyDeniedSafeEffectThrowsAndAuthorizedEffect(guard, roConn);
      }
      verifyWideEncodingStageParsing(workspace);
      verifyIntermediateParentSymlinksBlocked(workspace);
      verifyOversizedStageXmlSkipped(workspace);
      verifyStrictUnlockedEqualsOneSemantics(workspace, guard);
      System.out.println("[PASS] L024ExplorationCatalogGuardTest: all assertions passed");
    } finally {
      deleteRecursively(workspace);
    }
  }

  private static Path buildFixtureTree(Path workspace) throws Exception {
    Path root = Files.createDirectories(workspace.resolve("resource-root"));
    Path effectDir = Files.createDirectories(root.resolve("AppleMain/Effect/Common"));
    Path bossEffectDir = Files.createDirectories(root.resolve("AppleMain/Effect/Boss"));
    Path stageDir = Files.createDirectories(root.resolve("Common/Database/Stage"));

    Files.writeString(effectDir.resolve("Harbor_Sigil.effectInfo"), "player-effect", StandardCharsets.UTF_8);
    Files.writeString(effectDir.resolve("Citadel_Beacon.effectInfo"), "player-effect", StandardCharsets.UTF_8);
    Files.writeString(bossEffectDir.resolve("Boss_OneShot.effectInfo"), "boss-effect", StandardCharsets.UTF_8);
    Files.writeString(effectDir.resolve("Monster_Invincible.effectInfo"), "mon-effect", StandardCharsets.UTF_8);

    Path externalDir = Files.createDirectories(workspace.resolve("outside-secret"));
    Path externalEffect = externalDir.resolve("Leaked_External.effectInfo");
    Files.writeString(externalEffect, "secret-outside", StandardCharsets.UTF_8);
    Path externalStage = externalDir.resolve("Leaked_Stage.xml");
    Files.writeString(
        externalStage,
        "<stage ref=\"Effect/Common/External_Leak_Missing.effectInfo\"/>",
        StandardCharsets.UTF_8);

    Files.createSymbolicLink(effectDir.resolve("Symlink_Escape.effectInfo"), externalEffect);
    Files.createSymbolicLink(stageDir.resolve("Symlink_Stage.xml"), externalStage);
    Files.createSymbolicLink(stageDir.resolve("Symlink_Dir_Escape"), externalDir);

    Files.writeString(
        stageDir.resolve("harbor_stage.xml"),
        """
        <stage
            ok="Effect/Common/Harbor_Sigil.effectInfo"
            missing="Effect/Common/Missing_Lantern.effectInfo"
            missingDup="Effect\\Common\\Missing_Lantern.effectInfo"
            boss="Effect/Boss/Boss_OneShot.effectInfo"
            traversal="../../etc/passwd.effectInfo"
            drive="C:\\Windows\\System32\\Evil.effectInfo"
            abs="/etc/shadow.effectInfo" />
        """,
        StandardCharsets.UTF_8);
    return root;
  }

  private static Path buildUnlockDatabase(Path workspace) throws Exception {
    Path dbFile = workspace.resolve("l024_unlock.db");
    String rwUrl = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    ExplorationEffectCatalogService legacy =
        ExplorationEffectCatalogService.scan(Files.createDirectories(workspace.resolve("empty-res")));
    try (Connection rwConn = DriverManager.getConnection(rwUrl)) {
      legacy.recordUnlockProgress(rwConn, 1001L, "zone:harbor:sigil_01", 3, 3, 1000L);
      legacy.recordUnlockProgress(rwConn, 1001L, "zone:harbor:missing_lantern", 1, 1, 2000L);
      legacy.recordUnlockProgress(rwConn, 1001L, "zone:harbor:fallback_default", 1, 1, 3000L);
      legacy.recordUnlockProgress(rwConn, 1002L, "zone:harbor:sigil_01", 1, 3, 4000L);
    }
    return dbFile;
  }

  private static void verifyScannerZeroTrust(
      L024SafeExplorationCatalogScanner.ScanCatalog catalog, Path fixtureRoot) {
    check(catalog.scannedStages() == 1,
        "Only real in-root stage XML should be scanned, got " + catalog.scannedStages());
    check(catalog.indexedPlayerEffects() == 2,
        "Only 2 player effects should be indexed (excluding boss/monster/symlink), got "
            + catalog.indexedPlayerEffects());
    check(catalog.playerAllowedEffectNames().contains("harbor_sigil.effectinfo"),
        "Harbor_Sigil must be in player whitelist");
    check(catalog.playerAllowedEffectNames().contains("citadel_beacon.effectinfo"),
        "Citadel_Beacon must be in player whitelist");
    check(!catalog.playerAllowedEffectNames().contains("boss_oneshot.effectinfo"),
        "Boss effect must be excluded from player whitelist");
    check(!catalog.playerAllowedEffectNames().contains("monster_invincible.effectinfo"),
        "Monster effect must be excluded from player whitelist");
    check(!catalog.playerAllowedEffectNames().contains("symlink_escape.effectinfo"),
        "Symlink effect escaping root must never be indexed");
    check(!catalog.playerAllowedEffectNames().contains("leaked_external.effectinfo"),
        "External symlink target must never be indexed");

    check(catalog.rejectedSymlinks() >= 3,
        "Expected >= 3 rejected symlinks (effect, stage, dir), got " + catalog.rejectedSymlinks());
    check(catalog.rejectedNonPlayerEffects() >= 3,
        "Expected >= 3 rejected non-player effects, got " + catalog.rejectedNonPlayerEffects());
    check(catalog.rejectedUnsafeRefs() >= 3,
        "Expected >= 3 rejected unsafe stage refs (traversal/drive/abs), got " + catalog.rejectedUnsafeRefs());

    List<String> missingRefs = catalog.bindings().stream()
        .map(ExplorationEffectCatalogService.FallbackBinding::missingRef)
        .toList();
    check(missingRefs.equals(List.of("Effect/Common/Missing_Lantern.effectInfo")),
        "Only sanitized player missing ref should appear in fallback bindings, got " + missingRefs);
    check(!catalog.fallbackByRef().containsKey("Effect/Common/External_Leak_Missing.effectInfo"),
        "External symlinked stage XML must never leak into fallback bindings");
    check(!catalog.fallbackByRef().toString().contains(fixtureRoot.toAbsolutePath().toString()),
        "Catalog must not expose host absolute root path");
  }

  private static void verifyUnlockedPlayerEffectAllowed(
      L024ExplorationEffectGuard guard, Connection roConn) {
    GuardDecision ok = guard.resolveForCharacter(
        roConn, 1001L, "zone:harbor:sigil_01", "Effect/Common/Harbor_Sigil.effectInfo");
    check(ok.allowed() && ok.code() == DecisionCode.ALLOWED_WHITELIST
        && "Effect/Common/Harbor_Sigil.effectInfo".equals(ok.resolvedEffect()),
        "Unlocked whitelisted player effect must be allowed: " + ok);

    GuardDecision winSlash = guard.resolveForCharacter(
        roConn, 1001L, "zone:harbor:sigil_01", "Effect\\Common\\Harbor_Sigil.effectInfo");
    check(winSlash.allowed() && winSlash.code() == DecisionCode.ALLOWED_WHITELIST
        && "Effect/Common/Harbor_Sigil.effectInfo".equals(winSlash.resolvedEffect()),
        "Windows backslash spelling should normalize and succeed: " + winSlash);
  }

  private static void verifyMissingReferenceSafeFallbackZeroNpe(
      L024ExplorationEffectGuard guard, Connection roConn) {
    GuardDecision missing = guard.resolveForCharacter(
        roConn, 1001L, "zone:harbor:missing_lantern", "Effect/Common/Missing_Lantern.effectInfo");
    check(missing.allowed() && missing.code() == DecisionCode.ALLOWED_SAFE_FALLBACK
        && FALLBACK.equals(missing.resolvedEffect()),
        "Known missing stage reference must safely resolve to FALLBACK_EFFECT: " + missing);

    GuardDecision nullRef = guard.resolveForCharacter(
        roConn, 1001L, "zone:harbor:fallback_default", null);
    check(nullRef.allowed() && nullRef.code() == DecisionCode.ALLOWED_SAFE_FALLBACK
        && FALLBACK.equals(nullRef.resolvedEffect()),
        "Null reference for unlocked character must return FALLBACK_EFFECT without NPE: " + nullRef);

    GuardDecision blankRef = guard.resolveForCharacter(
        roConn, 1001L, "zone:harbor:fallback_default", "   ");
    check(blankRef.allowed() && blankRef.code() == DecisionCode.ALLOWED_SAFE_FALLBACK
        && FALLBACK.equals(blankRef.resolvedEffect()),
        "Blank reference for unlocked character must return FALLBACK_EFFECT without NPE: " + blankRef);
  }

  private static void verifyBossAndUnknownEffectsBlocked(
      L024ExplorationEffectGuard guard, Connection roConn) {
    List<String> bossAndNonPlayer = List.of(
        "Effect/Boss/Boss_OneShot.effectInfo",
        "Effect/Common/Monster_Invincible.effectInfo",
        "Effect/Mon/Mon_DeathBeam.effectInfo",
        "Effect/NPC/Npc_GodShield.effectInfo",
        "Effect/GM/GM_KillAll.effectInfo",
        "Effect/Admin/Admin_Nuke.effectInfo");
    for (String ref : bossAndNonPlayer) {
      GuardDecision decision = guard.resolveForCharacter(roConn, 1001L, "zone:harbor:sigil_01", ref);
      check(!decision.allowed() && decision.code() == DecisionCode.DENIED_NON_PLAYER_EFFECT
          && decision.resolvedEffect() != null && decision.resolvedEffect().isEmpty(),
          "Non-player/Boss effect must be denied: " + ref + " -> " + decision);
    }

    List<String> unknownOrTypo = List.of(
        "Effect/Common/Unknown_Spoof_999.effectInfo",
        "Effect/Common/Harbor_Sigil_Typo.effectInfo",
        "Effect/Common/Leaked_External.effectInfo",
        "Effect/Common/Symlink_Escape.effectInfo");
    for (String ref : unknownOrTypo) {
      GuardDecision decision = guard.resolveForCharacter(roConn, 1001L, "zone:harbor:sigil_01", ref);
      check(!decision.allowed() && decision.code() == DecisionCode.DENIED_NOT_IN_WHITELIST
          && decision.resolvedEffect() != null && decision.resolvedEffect().isEmpty(),
          "Unknown/non-whitelisted effect must be denied: " + ref + " -> " + decision);
    }
  }

  private static void verifyUnunlockedCharacterBlocked(
      L024ExplorationEffectGuard guard, Connection roConn, Path workspace) throws Exception {
    GuardDecision partial = guard.resolveForCharacter(
        roConn, 1002L, "zone:harbor:sigil_01", "Effect/Common/Harbor_Sigil.effectInfo");
    check(!partial.allowed() && partial.code() == DecisionCode.DENIED_NOT_UNLOCKED,
        "Character with unlocked=0 partial progress must be denied: " + partial);

    GuardDecision noRow = guard.resolveForCharacter(
        roConn, 9999L, "zone:harbor:sigil_01", "Effect/Common/Harbor_Sigil.effectInfo");
    check(!noRow.allowed() && noRow.code() == DecisionCode.DENIED_NOT_UNLOCKED,
        "Character without unlock row must be denied: " + noRow);

    GuardDecision wrongEntry = guard.resolveForCharacter(
        roConn, 1001L, "zone:citadel:locked_entry", "Effect/Common/Harbor_Sigil.effectInfo");
    check(!wrongEntry.allowed() && wrongEntry.code() == DecisionCode.DENIED_NOT_UNLOCKED,
        "Unlocked character requesting locked entryKey must be denied: " + wrongEntry);

    GuardDecision lockedNullRef = guard.resolveForCharacter(
        roConn, 1002L, "zone:harbor:sigil_01", null);
    check(!lockedNullRef.allowed() && lockedNullRef.code() == DecisionCode.DENIED_NOT_UNLOCKED,
        "Un-unlocked character requesting null ref must still be denied: " + lockedNullRef);

    Path emptyDb = workspace.resolve("empty_ro.db");
    Files.createFile(emptyDb);
    String emptyRoUri = "jdbc:sqlite:file:" + emptyDb.toAbsolutePath().toString().replace('\\', '/') + "?mode=ro";
    try (Connection emptyRo = DriverManager.getConnection(emptyRoUri)) {
      GuardDecision missingTable = guard.resolveForCharacter(
          emptyRo, 1001L, "zone:harbor:sigil_01", "Effect/Common/Harbor_Sigil.effectInfo");
      check(!missingTable.allowed() && missingTable.code() == DecisionCode.DENIED_NOT_UNLOCKED,
          "Read-only DB without unlock table must fail closed with DENIED_NOT_UNLOCKED: " + missingTable);
    }
  }

  private static void verifyPathTraversalAndNoPathLeakage(
      L024ExplorationEffectGuard guard, Connection roConn, Path realRoot) {
    List<String> maliciousPaths = List.of(
        "../../etc/passwd",
        "../../etc/passwd.effectInfo",
        "../outside-secret/Leaked_External.effectInfo",
        "Effect/../Common/Harbor_Sigil.effectInfo",
        "Effect/./Common/Harbor_Sigil.effectInfo",
        "/etc/passwd.effectInfo",
        "\\etc\\passwd.effectInfo",
        "\\\\server\\share\\Harbor_Sigil.effectInfo",
        "C:\\Windows\\System32\\Harbor_Sigil.effectInfo",
        "C:/Effect/Common/Harbor_Sigil.effectInfo",
        "Effect/Common/Harbor_Sigil.effectInfo\0.txt",
        "Effect/Common/Harbor_Sigil.txt",
        ".effectInfo");
    String realRootText = realRoot.toString();
    for (String bad : maliciousPaths) {
      GuardDecision decision = guard.resolveForCharacter(roConn, 1001L, "zone:harbor:sigil_01", bad);
      check(!decision.allowed() && decision.code() == DecisionCode.DENIED_PATH_TRAVERSAL,
          "Malicious traversal/path input must be blocked: " + bad + " -> " + decision);
      check(decision.resolvedEffect() != null && decision.resolvedEffect().isEmpty(),
          "Denied decision must never return null resolvedEffect");
      check(!decision.reason().contains(realRootText),
          "Rejection reason must never leak server real filesystem path: " + decision.reason());
    }
  }

  private static void verifyWideEncodingStageParsing(Path workspace) throws Exception {
    Path wideRoot = Files.createDirectories(workspace.resolve("wide-root"));
    Path effects = Files.createDirectories(wideRoot.resolve("AppleMain/Effect"));
    Path stages = Files.createDirectories(wideRoot.resolve("Common/Database/Stage"));
    Files.writeString(effects.resolve("Present.effectInfo"), "ok", StandardCharsets.UTF_8);
    String xml = "\uFEFF<?xml version='1.0' encoding='UTF-16LE'?>"
        + "<r a='fx/Present.effectInfo' b='fx\\MissingWide.EFFECTINFO' c='../Escape.effectInfo'/>";
    Files.writeString(stages.resolve("wide.xml"), xml, StandardCharsets.UTF_16LE);

    var catalog = L024SafeExplorationCatalogScanner.scan(wideRoot);
    check(catalog.scannedStages() == 1 && catalog.indexedPlayerEffects() == 1,
        "Wide UTF-16LE stage scan counts mismatch: " + catalog);
    check(catalog.fallbackByRef().containsKey("fx/MissingWide.EFFECTINFO"),
        "Wide UTF-16LE missing player ref must be recorded");
    check(catalog.rejectedUnsafeRefs() == 1,
        "Wide UTF-16LE traversal ref must be rejected");
  }

  private static void verifyCanonicalPathAndDirectorySpoofBlocked(
      L024ExplorationEffectGuard guard, Connection roConn) {
    List<String> spoofedPaths = List.of(
        "EvilDir/FakeSub/Harbor_Sigil.effectInfo",
        "Harbor_Sigil.effectInfo");
    for (String spoof : spoofedPaths) {
      GuardDecision denied =
          guard.resolveForCharacter(roConn, 1001L, "zone:harbor:sigil_01", spoof);
      check(!denied.allowed() && denied.code() == DecisionCode.DENIED_NOT_IN_WHITELIST
          && denied.resolvedEffect() != null && denied.resolvedEffect().isEmpty(),
          "Bare filename or spoofed dir must be denied: " + spoof + " -> " + denied);
    }

    GuardDecision canonical = guard.resolveForCharacter(
        roConn, 1001L, "zone:harbor:sigil_01", "effect\\common\\harbor_sigil.effectinfo");
    check(canonical.allowed() && canonical.code() == DecisionCode.ALLOWED_WHITELIST
        && "Effect/Common/Harbor_Sigil.effectInfo".equals(canonical.resolvedEffect()),
        "Lowercase/backslash input must return exact canonical path from scan index: " + canonical);
  }

  private static void verifyInfixCamelTokensAndNoFalsePositive(
      Path workspace, L024ExplorationEffectGuard guard, Connection roConn) throws Exception {
    List<String> infixAndCamelBlocked = List.of(
        "Effect/Common/Stage01_Boss_OneShot.effectInfo",
        "Effect/Common/GmKillAll.effectInfo",
        "Effect/Common/GMKillAll.effectInfo",
        "Effect/Common/RaidBossAura.effectInfo",
        "Effect/Common/Player_Debug01.effectInfo",
        "Effect/Common/MyAdminTool.effectInfo");
    for (String ref : infixAndCamelBlocked) {
      GuardDecision decision =
          guard.resolveForCharacter(roConn, 1001L, "zone:harbor:sigil_01", ref);
      check(!decision.allowed() && decision.code() == DecisionCode.DENIED_NON_PLAYER_EFFECT
          && decision.resolvedEffect() != null && decision.resolvedEffect().isEmpty(),
          "Infix/camelCase non-player effect must be denied: " + ref + " -> " + decision);
    }

    Path safeRoot = Files.createDirectories(workspace.resolve("safe-token-root"));
    Path commonDir = Files.createDirectories(safeRoot.resolve("AppleMain/Effect/Common"));
    Files.writeString(commonDir.resolve("Monument_Aura.effectInfo"), "ok", StandardCharsets.UTF_8);
    Files.writeString(
        commonDir.resolve("Administer_Light.effectInfo"), "ok", StandardCharsets.UTF_8);
    L024ExplorationEffectGuard safeGuard = L024ExplorationEffectGuard.scanAndCreate(safeRoot);
    GuardDecision monument = safeGuard.resolveForCharacter(
        roConn, 1001L, "zone:harbor:sigil_01", "Effect/Common/Monument_Aura.effectInfo");
    check(monument.allowed() && monument.code() == DecisionCode.ALLOWED_WHITELIST
        && "Effect/Common/Monument_Aura.effectInfo".equals(monument.resolvedEffect()),
        "Monument_Aura must not be false-positived by mon token: " + monument);
    GuardDecision administer = safeGuard.resolveForCharacter(
        roConn, 1001L, "zone:harbor:sigil_01", "Effect/Common/Administer_Light.effectInfo");
    check(administer.allowed() && administer.code() == DecisionCode.ALLOWED_WHITELIST,
        "Administer_Light must not be false-positived by admin token: " + administer);
  }

  private static void verifyDeniedSafeEffectThrowsAndAuthorizedEffect(
      L024ExplorationEffectGuard guard, Connection roConn) {
    GuardDecision denied = guard.resolveForCharacter(
        roConn, 1001L, "zone:harbor:sigil_01", "EvilDir/FakeSub/Harbor_Sigil.effectInfo");
    check(denied.authorizedEffect().isEmpty(),
        "Denied decision authorizedEffect() must be Optional.empty()");
    boolean threw = false;
    try {
      denied.safeEffectOrFallback();
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, "Calling safeEffectOrFallback() on denied decision must throw IllegalStateException");

    GuardDecision allowed = guard.resolveForCharacter(
        roConn, 1001L, "zone:harbor:sigil_01", "Effect/Common/Harbor_Sigil.effectInfo");
    check(Optional.of("Effect/Common/Harbor_Sigil.effectInfo").equals(allowed.authorizedEffect()),
        "Allowed whitelist authorizedEffect() mismatch: " + allowed.authorizedEffect());

    GuardDecision fallback = guard.resolveForCharacter(
        roConn, 1001L, "zone:harbor:fallback_default", null);
    check(FALLBACK.equals(fallback.safeEffectOrFallback())
        && Optional.of(FALLBACK).equals(fallback.authorizedEffect()),
        "ALLOWED_SAFE_FALLBACK must return FALLBACK_EFFECT: " + fallback);
  }

  private static void verifyIntermediateParentSymlinksBlocked(Path workspace) throws Exception {
    Path outside = Files.createDirectories(workspace.resolve("outside-parent-target"));
    Path outsideEffect = Files.createDirectories(outside.resolve("Effect/Common"));
    Files.writeString(
        outsideEffect.resolve("Escaped_Parent.effectInfo"), "secret", StandardCharsets.UTF_8);
    Path outsideStage = Files.createDirectories(outside.resolve("Stage"));
    Files.writeString(
        outsideStage.resolve("escaped.xml"),
        "<stage ref=\"Effect/Common/Missing_Outside.effectInfo\"/>",
        StandardCharsets.UTF_8);

    Path appleSymlinkRoot = Files.createDirectories(workspace.resolve("symlink-applemain-root"));
    Files.createSymbolicLink(appleSymlinkRoot.resolve("AppleMain"), outside);
    var appleCatalog = L024SafeExplorationCatalogScanner.scan(appleSymlinkRoot);
    check(appleCatalog.rejectedSymlinks() > 0 && appleCatalog.indexedPlayerEffects() == 0,
        "Symlinked AppleMain parent must be rejected: " + appleCatalog);
    check(appleCatalog.playerAllowedEffectPaths().stream().noneMatch(p -> p.contains(".."))
        && appleCatalog.canonicalEffectByLowerPath().isEmpty(),
        "Symlinked AppleMain must never leak ../ paths: " + appleCatalog);

    Path dbSymlinkRoot = Files.createDirectories(workspace.resolve("symlink-database-root"));
    Path commonDir = Files.createDirectories(dbSymlinkRoot.resolve("Common"));
    Files.createSymbolicLink(commonDir.resolve("Database"), outside);
    var dbCatalog = L024SafeExplorationCatalogScanner.scan(dbSymlinkRoot);
    check(dbCatalog.rejectedSymlinks() > 0 && dbCatalog.scannedStages() == 0
        && dbCatalog.fallbackByRef().isEmpty(),
        "Symlinked Common/Database parent must be rejected: " + dbCatalog);
  }

  private static void verifyOversizedStageXmlSkipped(Path workspace) throws Exception {
    Path bigRoot = Files.createDirectories(workspace.resolve("oversized-stage-root"));
    Path stageDir = Files.createDirectories(bigRoot.resolve("Common/Database/Stage"));
    Path bigXml = stageDir.resolve("huge_stage.xml");
    try (RandomAccessFile raf = new RandomAccessFile(bigXml.toFile(), "rw")) {
      raf.setLength(L024SafeExplorationCatalogScanner.MAX_STAGE_FILE_BYTES + 1024L);
    }
    var catalog = L024SafeExplorationCatalogScanner.scan(bigRoot);
    check(catalog.rejectedUnsafeRefs() > 0 && catalog.missingRefs() == 0,
        "Stage XML exceeding 16 MiB must be skipped and increment rejectedUnsafeRefs: " + catalog);
  }

  private static void verifyStrictUnlockedEqualsOneSemantics(
      Path workspace, L024ExplorationEffectGuard catalogGuard) throws Exception {
    Path strictDb = workspace.resolve("l024_strict_unlock.db");
    String rwUrl = "jdbc:sqlite:" + strictDb.toAbsolutePath();
    String roUri =
        "jdbc:sqlite:file:" + strictDb.toAbsolutePath().toString().replace('\\', '/') + "?mode=ro";
    ExplorationEffectCatalogService legacy =
        ExplorationEffectCatalogService.scan(Files.createDirectories(workspace.resolve("empty-strict")));
    try (Connection rwConn = DriverManager.getConnection(rwUrl)) {
      legacy.ensureUnlockSchema(rwConn);
      String insertSql = "INSERT INTO p14_exploration_unlock"
          + " (character_id, entry_key, progress, target, unlocked, updated_at_ms)"
          + " VALUES (?, ?, 1, 1, ?, 1000)";
      try (PreparedStatement ps = rwConn.prepareStatement(insertSql)) {
        ps.setLong(1, 2001L);
        ps.setString(2, "zone:strict:val_two");
        ps.setInt(3, 2);
        ps.executeUpdate();
        ps.setLong(1, 2001L);
        ps.setString(2, "zone:strict:val_neg");
        ps.setInt(3, -1);
        ps.executeUpdate();
        ps.setLong(1, 2001L);
        ps.setString(2, "zone:strict:val_one");
        ps.setInt(3, 1);
        ps.executeUpdate();
      }
    }

    try (Connection roConn = DriverManager.getConnection(roUri)) {
      GuardDecision valTwo = catalogGuard.resolveForCharacter(
          roConn, 2001L, "zone:strict:val_two", "Effect/Common/Harbor_Sigil.effectInfo");
      check(!valTwo.allowed() && valTwo.code() == DecisionCode.DENIED_NOT_UNLOCKED,
          "unlocked=2 must be denied by resolveForCharacter: " + valTwo);

      GuardDecision valNeg = catalogGuard.resolveForCharacter(
          roConn, 2001L, "zone:strict:val_neg", "Effect/Common/Harbor_Sigil.effectInfo");
      check(!valNeg.allowed() && valNeg.code() == DecisionCode.DENIED_NOT_UNLOCKED,
          "unlocked=-1 must be denied by resolveForCharacter: " + valNeg);

      L024ExplorationEffectGuard cacheGuard = L024ExplorationEffectGuard.createUnlockCacheOnly();
      int synced = cacheGuard.syncFromDatabase(roConn, 2001L);
      check(synced == 1, "syncFromDatabase must only load rows with unlocked=1, got " + synced);
      check(cacheGuard.isUnlocked(2001L, "zone:strict:val_one"),
          "unlocked=1 row must be unlocked after syncFromDatabase");
      check(!cacheGuard.isUnlocked(2001L, "zone:strict:val_two")
          && !cacheGuard.isUnlocked(2001L, "zone:strict:val_neg"),
          "unlocked=2 and unlocked=-1 rows must remain locked after syncFromDatabase");
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    }
  }
}
