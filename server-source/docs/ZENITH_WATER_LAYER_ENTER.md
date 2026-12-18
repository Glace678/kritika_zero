# Same-map water entry follows the resolved physical layer

With the optional P10 fluid adapter, the patch identity is the map and the
navigation water surface elevation. A player can move from one wet surface
to a different one in the same map without an intervening accepted dry
position, for example down one step between shallow pools. Previously the
room classified this as movement within the same surface, so the prior
surface's step cadence could suppress the first foot contact on the new
surface. The accepted position was already correct.

The detection now recognizes the new surface elevation when the fluid
adapter is active. Adjacent cells at the same elevation still share their
step cadence; normal wet-to-dry transition is unchanged. With the fluid
adapter disabled, the prior P9 cadence is unchanged too. The change does not
alter accepted movement coordinates, movement validation, solver parameters,
fishing rules or any packet layout.

## Reproduce in an isolated room and stage

From the repository root with JDK 21, set `RESOURCE` to the path to an
authorized, read-only resource tree. The stage binding needs the existing
`NpcStatus.lua`, `RequiredValueTable.lua`, and `StageDifficultySettings.xml`
in their regular resource layout. No database or commercial executables are
needed. The test makes a temporary navigation fixture and a new SQLite
database containing only the selected synthetic stage and sector keys.

```sh
WORK="$(mktemp -d "$PWD/../water-layer-check.XXXXXX")"
export JAVA_TOOL_OPTIONS="-Xms256m -Xmx768m -Djava.io.tmpdir=$WORK"
python -B server-source/build.py --build-dir "$WORK/build"
mkdir "$WORK/classes"
CP="$WORK/classes:$WORK/build/server.jar:app/lib/*"
javac --release 21 -encoding UTF-8 -cp "$CP" -d "$WORK/classes" \
  server-source/src/test/java/WaterLayerMotionRegression.java
java -cp "$CP" WaterLayerMotionRegression "$WORK/fresh" "$RESOURCE"
```

The fixed-clock room control checks the first lower-layer contact inside the
old 390 ms cadence, same-height neighbor suppression, unchanged position,
valid lower-layer sample and dry exit. A second witness follows the actual
stage binding and its normal accepted motion entry, using only source
fixtures. Before the change both controls reach the lower position but get
no enter event. This is not a claim about a named original map, a native UI,
or the client rendering of the splash.
