# P9 offline opt-in

Build the normal Java 21 source distribution first. Stop any existing launchers before switching modes.

    python server-source/build.py
    powershell -NoProfile -File server-source/manage-server.ps1 Start -Eco -Phase9 -Guard -NavFile "D:\P9\water_zones_nav.json"

* `-Eco`: smaller heap, SerialGC and lower network concurrency. Measure peak use with your private save.
* `-Phase9`: enables the opt-in 57-request dispatch path and solo risk tuning where RaidInfo_CN lists a stage.
  Owned items are required before collection passives are unlocked. No synthetic team member serials.
* `-NavFile`: positional water sampling from a verified local map document. Empty zones do not permit fishing.
* `-Guard`: isolated single-server operation only. Stop other SQLite writers and take an independent backup first.
  WAL already used by Database. Backup starts one minute after boot and then every 30 minutes.
  Set JVM properties jfzr.p9.keep (2..64; default 5) and jfzr.p9.snapshotMinutes (5..1440).
  SQLite online backup writes a temporary consistent copy, then SHA-256 block sharing reduces retained space.
  Keep at least the size of two DB copies free in addition to retained chunks. Incremental vacuum is conditional
  on an existing INCREMENTAL database. There is no forced full vacuum of legacy saves.
  Recovery runs only before startup, not on permissions/BUSY errors; damaged originals move to .guard/damaged-*.
  Do not delete .guard. Stop all writers, preserve the current database and WAL family separately before manual recovery.
* Without the above switches, the launcher does not add these functions. Existing single-player and map logic remain
  the fallback. A rollback should restore the entire backed-up save family, not combine old and new WAL files.

## Validated boundary

Phase 9 R2 decodes the 57 registered Tier 2 requests with a field dictionary, explicit container types
and the original envelope check. See [typed receipts](P9_R2_TYPED_RECEIPTS.md) for scope and direct replies.
The test harness runs the dispatcher, exercises SQLite and independently reads the responses. It is not
evidence of 57 different Windows interface workflows or all asynchronous server pushes.

The local market accepts a subset of items, not arbitrary equipment. Cube draws use the local MIDDLE bands.
Raid assists only apply to enumerated stages. Server water samples do not edit the client's collision meshes.
Do not deploy layers that depend on measurements from another resource build.

## Local operations

Use a disposable install and a fresh, non-production database. Set all game listeners to 127.0.0.1.
Do not point any of these examples at a shared save, a live database or an Internet server.

    powershell -NoProfile -File server-source/manage-server.ps1 Start -Eco -Phase9 -Aoi -AdminPort 28080
    powershell -NoProfile -File server-source/manage-server.ps1 Status
    powershell -NoProfile -File server-source/manage-server.ps1 Stop

* The optional control plane is off without -AdminPort. Only the IPv4 loopback address is supported.
  Browse to http://127.0.0.1:28080/ on this computer, or use the companion Windows GM client.
  In an interactive terminal the startup script can generate a temporary admin password. Do not save it
  to the repository, paste it into a URL, expose the port through a tunnel or share the browser profile.
  Unattended launch requires a private process environment: P9_ADMIN_PASSWORD, P9_OPERATOR_PASSWORD or
  P9_VIEWER_PASSWORD. User names are admin, operator and viewer. Stop the server to invalidate its sessions.
* The packaged server permits diagnostics, not live character edits or account sanctions. The admin role
  controls visibility. SHA-256 replays audit history or verifies the blocks of a selected backup, not an online
  restore. The web app caches static resources only. No sensitive data is intended for offline storage.
* AdminConsoleLab is a test-only class which creates a new temporary fixture and is absent from server.jar.
  Its editing, mail, mute and restore exercises must remain separate from operational data. Fair play
  scores are evidence and recommendations, not an account or network ban list.
* -Aoi enables the optional town interest selector. WAL batching covers the opt-in paths, not every legacy
  DAO. Turn it off and remove the optional flags at the next cold start to compare behavior.

## Offline service entry

With the game and server stopped, use the same runtime and configuration on an isolated local single-player DB:

    java -Djfzr.config=config.properties -cp "server-source/build/server.jar;app/lib/*" org.jfzr.feature.Phase9Offline CHARACTER_ID COMMAND ...

Use ':' instead of ';' on Linux. Commands: list, count ITEM, buy OFFER_ID QTY UUID, redeem ITEM QTY,
explore TIER SLOT, return SLOT, sow OBJECT_ID, harvest 0, collect COLLECTION_ID,
unlock HASH, activate HASH CUBE, change HASH OPTION_HASH, save HASH, enhance TYPE.
A buy receipt is a newly chosen UUID that must be reused on retry. Purchases go to offline escrow.
Redeem grants standard inventory only if the item, capacity and ownership checks succeed. P9_Essence is local
currency, not a registered game item. Currency and account changes become visible at next sign-in.

## Regression

Use JDK 21 for source builds. Running the historical binary probes also needs a JVM that supports
their class version. Test with a disposable database in test-run, never the player database.

    python server-source/test.py --require-probes

In a fresh test output directory, compile the Phase9* test sources together, plus Phase8PlayabilityRegression,
PhysicsAuthorityRegressionTest, StagePreloadRegression, PrivateServerLoadTest, AdminConsoleLab,
AdminControlPlaneRegression and FairPlayValidatorRegression. Classpath: server-source/build/server.jar
and app/lib/*. Classpath separators: semicolon on Windows, colon on Linux. Pass a new temporary
directory via -Djava.io.tmpdir. Launch each independently with the test output first on the classpath.

* Phase9EndgameAndWaterRegression: set -Djfzr.p9.r2.nav to the generated water_zones_nav.json file and
  -Djfzr.p9.r2.sdb to the Resource directory. Without these two inputs the fallback fixture is not proof
  of the three measured maps and SDB costs. The recovery tests include an intentionally damaged fixture.
* StagePreloadRegression takes a read-only static catalog SQLite path. It checks sector lookup, not scene time.
* FairPlayValidatorRegression takes the Resource directory. PrivateServerLoadTest checks local sockets
  with actual SQLite commits. Server-side enqueue and full WAN latency are different metrics.
* tools/roundtwo_tcp.py and tools/phase9full.py require an isolated, account-free static catalog and
  the full local Resource directory. Run --help for options and use a fresh work directory for each.
  These tests are for local assets, ordinary play flows and synthetic identities only.
