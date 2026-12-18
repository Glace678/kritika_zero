# Phase 14: Raid list query is read-only

## Confirmed production path

With P12 waves enabled, `0xA177 RequestRaidList` resolves to the GameHandler
binary fallback in solo mode. The note in ClientUplinkTable is not a guard
for routes present in `p12_wire_schemas.tsv`. In the old path, Wave 3
upserted an in-memory party plus a SQLite roster row and a persistent hit
counter even for this query. The party roster compatibility record is not
an authoritative source of real raid members.

The new route intercepts only `0xA177` before resolving a DAO or opening the
SQLite batch engine. It preserves the existing `0x6AC6` reply byte-for-byte:
a false IsSuccess boolean, array tag 37753/type 14652/count zero, and both
page fields zero. This is the previous unavailable response, not a claim
that the live server has no raids. No player identities, rank values,
rewards, or fabricated group members are sent.

`0x5785` (join requests) and `0xF20B` (raid summary) remain unchanged:
the layouts are known but the native failure enum and UI effects of
alternative replies are not established. No claim is made about live
client rendering or about authenticated players' actual raid memberships.

## Reproduce

Use JDK 21 and a workspace with enough disk space:

```sh
WORK="$(mktemp -d "$PWD/../raid-list-check.XXXXXX")"
export JAVA_TOOL_OPTIONS="-Xms256m -Xmx768m -Djava.io.tmpdir=$WORK"
python -B server-source/build.py --build-dir "$WORK/build"
mkdir "$WORK/tests"
CP="$WORK/tests:$WORK/build/server.jar:app/lib/*"
javac --release 21 -encoding UTF-8 -cp "$CP" -d "$WORK/tests" \
  server-source/src/test/java/org/jfzr/handler/RaidListReadOnlyRegression.java
java -cp "$CP" org.jfzr.handler.RaidListReadOnlyRegression "$WORK/fresh.db"
```

The fixture verifies the production route resolution and shared P12 dispatch
through a local Netty event loop plus an isolated account database. It does
not use a game client or authenticate against a deployed server. To reproduce
the old-side control, substitute the pre-fix server jar in the classpath,
use a second fresh SQLite path, and append the argument `baseline`.
