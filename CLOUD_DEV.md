# Cloud / Linux Headless Development Guide (`Glace678/kritika_zero`)

This repository contains the recoverable, buildable **JFZR / Kritika local server** (`server-source/`), its third-party dependencies (`app/lib/`), the original golden reference JAR (`app/server.jar`, SHA256 `71172101D3B7CBC3ED80F2CA027C09E87A8B3E0F1D29AA7926A08AD48F2B34DD`), and minimal runtime script/schema resources (`resource-minimal/`).

> **Important scope boundary**: Linux/headless environments cannot run the Windows `JFZR.exe` client. Headless builds, unit regressions, and TCP E2E tests verify server logic and SQLite persistence, **not** real-client rendering, UI/HUD (`Main.swf`), or gameplay feel. Never claim full real-client playability without Windows `JFZR.exe` verification.

## Directory Layout

- `server-source/` — Active server source (254 Java sources, `src/main/resources/`, `src/test/java/RecoveryRegression.java`, and `tools/`). Edit code **here only**.
- `app/lib/` — Runtime & compile dependencies (`sqlite-jdbc-3.46.0.0.jar` already bundles `Linux/x86_64/libsqlitejdbc.so`).
- `app/server.jar` — Original unmodified binary preserved strictly as a read-only reference for `tools/compare_recovery.py`. Do **not** put it on the compile classpath or overwrite it.
- `resource-minimal/` — Minimal subset (`DBList.xml`, `SpecialOfferCashShopInfo.xml`, 19 `Common/Script/Formula/*.lua`) so `test.py` works out of the box without the full 2.16 GB client `Resource` tree.
- `config.properties` — Local server config (`127.0.0.1:3333/3332/3331`, `gateway.auto.advance=false`). Keep `gateway.auto.advance=false`.

## Compiling on Debian / Linux

### Option 1: Full JDK 21+ (if `javac` is installed or portable JDK 21 is extracted)

```bash
export JAVA_HOME=/path/to/jdk-21
export PATH="$JAVA_HOME/bin:$PATH"
python3 server-source/build.py
python3 server-source/test.py
```

### Option 2: JRE-only Debian container (OpenJDK 21 `java` present, no `javac`)

`build.py` and `test.py` automatically fall back to **Eclipse ECJ** (`ecj.jar`) + Python `zipfile` when `javac` is not found:

```bash
# Download Eclipse ECJ (or point ECJ_JAR to an existing ecj-*.jar)
curl -L -o server-source/tools/ecj.jar \
  https://repo1.maven.org/maven2/org/eclipse/jdt/ecj/3.39.0/ecj-3.39.0.jar

python3 server-source/build.py
python3 server-source/test.py
```

> Note: `server-source/tools/ecj*.jar` is gitignored; do not commit it unless intentionally vendored.
> If your project working disk has limited free space, pass `--build-dir /path/to/scratch/build`.

## Running Full Headless TCP Gameplay E2E (Requires `jfzr.db` + Runtime `Resource` Subset)

Once you have a consistent SQLite snapshot of `jfzr.db` (866 MB) and the runtime `Resource` files (`Common/Script/Formula/*.lua`, `Common/Database/DBList.xml`, `SpecialOfferCashShopInfo.xml`, `GeneralInfo_CN.xml`, `FontConfig_zh-Hans.txt`, and the ~607 `StageInfo`/`Quest` XMLs checked by `StageLicenseRulesImporter`, ~110 MB unpacked) on a disk with >= 2 GiB free (e.g., `/scratch/`):

```bash
# Build into scratch or default build dir
python3 server-source/build.py --build-dir /scratch/build

# Run isolated TCP E2E on ports 4331-4333 (takes a clean SQLite backup into --work-dir)
python3 server-source/tools/gameplay_e2e.py \
  --jar /scratch/build/server.jar \
  --db /scratch/jfzr.db \
  --resource-root /scratch/Resource \
  --work-dir /scratch/e2e
```

## Non-Negotiable Rules

1. Never overwrite `app/server.jar` or commit `data/jfzr.db`, `server-source/run/control.json`, `logs/`, `build/`, or `test-run/`.
2. Never re-enable `gateway.auto.advance=true`.
3. Never revert `PlayerStatusCalculator.stripComments` (Lua quote/comment loop fix), `ServerFrameCatalog` suppression of empty `0xF5F6`, `TutorialProgressSync.parseReport` (`0xD04F`), `StageInfoDao.npcScale`, or `MonsterExperienceSync` `HOSTILE` guard.
4. Do not fake gameplay progression (no skipping tutorials, forced stage clears, auto-kill, or static replay masking missing logic).
5. `CombatHandler` currently holds static combat state (verified single-player only; multi-player concurrency refactor is a known TODO).
