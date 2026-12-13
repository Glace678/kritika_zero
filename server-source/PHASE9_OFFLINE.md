# P9 offline opt-in

Build the normal Java 21 source distribution first. Stop any existing launchers before switching modes.

    python server-source/build.py
    powershell -NoProfile -File server-source/manage-server.ps1 Start -Eco -Phase9 -Guard -NavFile "D:\P9\water_zones_nav.json"

* `-Eco`: smaller heap, SerialGC and lower network concurrency. Measure peak use with your private save.
* `-Phase9`: enables the opt-in 12-request dispatch path and solo risk tuning where RaidInfo_CN lists a stage.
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

The input wire table uses unnamed fields and placeholder nested_struct/vector descriptions. Only fixed known
field widths are routed on the optional path. Fishing Prepare, Catch, Cancel, CancelPrepare exercise the local
reward transaction, not a verified native StartFishing exchange. Packet results for unnamed fields are provisional.
An empty native map has no fishable coordinates. No unproven opaque layouts or artificial successful acknowledgements
for other operations are emitted. Check all optional protocol behavior on a throwaway character before any real use.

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

Run python server-source/test.py --skip-probes; also compile and execute the three standalone test classes:
Phase8PlayabilityRegression, PhysicsAuthorityRegressionTest and Phase9EndgameAndWaterRegression with the new server
JAR and app/lib/* on the classpath. Tests use temporary databases, not production saves. An intentionally truncated
DB and corrupted manifest test recovery; this is not a physical power-loss certification. The 83 unique mapped
stage rules exercise scaling; shared-pad occupancy/share helpers are available to future scripted encounters but not
a claim that every existing multi-player mechanic can be cleared solo.
