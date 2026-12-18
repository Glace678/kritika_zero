# Phase 14 returnee exit observations (not eligibility)

The observer is off by default. It must be explicitly enabled with
`-Djfzr.p14.observeReturneeExit=true` in a framed server with
`singleplayer.rebalance.enabled=true`. It does not update the login panel,
grant rewards, switch models of fatigue, or implement GV-126. The optional
`p14_returnee_exit_observation` table is a diagnostic record only.

Gateway-authenticated login and successful game-channel claim queue account
observations. Only a game select that resolved an owned character and finished
its select path can cause an eventual exit timestamp. The last observed
authenticated connection must close. Re-entry invalidates the timestamp,
and forced shutdown does not count as a player's exit. A unique ID limits
each observer instance's history; a new instance does not consume old
timestamps. Each instance uses its own configured Database handle.
Running more than one observer against the same database can overwrite the
shared diagnostic row; no cross-instance or cross-restart proof is claimed.
There is no qualification reader, and older/disabled processes do not mark
observations. Neither queue rejection nor SQL failure permits any reward.

All lookup, account reconciliation, and SQL writes performed by this observer
run on one bounded worker. The Gateway's existing account DAO call is
unchanged, as are existing select/transfer reads. The new callback only queues
events; its caller does not execute the observer's SQL.

## Reproduce on fresh fixtures

From the repository root, with JDK 21 visible, run:

```sh
WORK="$(mktemp -d "$PWD/../returnee-check.XXXXXX")"
export JAVA_TOOL_OPTIONS="-Xms256m -Xmx768m -Djava.io.tmpdir=$WORK"
python -B server-source/build.py --build-dir "$WORK/build"
mkdir "$WORK/testclasses"
CP="$WORK/testclasses:$WORK/build/server.jar:app/lib/*"
javac --release 21 -encoding UTF-8 -cp "$CP" -d "$WORK/testclasses" \
  server-source/src/test/java/org/jfzr/game/ReturneeExitObserverRegression.java \
  server-source/src/test/java/org/jfzr/game/ReturneeSqlThreadWitness.java
for n in 1 2 3; do
  java -cp "$CP" org.jfzr.game.ReturneeExitObserverRegression "$WORK/exit-$n.db"
  java -cp "$CP" org.jfzr.game.ReturneeSqlThreadWitness "$WORK/worker-$n.db"
done
```

The regressions create only anonymous test records in fresh SQLite files.
The worker test holds a real SQLite write lease and compares enqueue time to
SQL visibility after release. These are observer/DAO tests, not proof of a
complete live client login. A bootstrap cold attempt with an empty
resource-minimal database was blocked by the existing Quest migration (no
Quest table); it was not bypassed with invented game data.
