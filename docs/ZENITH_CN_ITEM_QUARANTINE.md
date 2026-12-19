# Private native import of reviewed CN item sources

The offline utility takes an approved private owner-manifest hash and original `Resource`
directory, verifies the exact DBList → ItemList → Item XML references, and cross-checks
the two manifest source stamps against the pinned, known-empty reviewed seed. It reads
the seed only to compare identities. It never copies its rows into the output nor opens
a player save. Missing, duplicate or changed source paths are refused. No input bytes
are rewritten: the four inspected XMLs are linked in a new mode-0700 same-volume directory
for `ServerEntry --import-sdb`. The old import entry and normal Bootstrap are unchanged.

Run metadata-only `--check-only` first. For a single local JVM use the same command without
that switch, a reviewed JDK21 `java`, a matching first-party `--jar-sha256` and a previously
nonexistent `--work` directory outside the project and all inputs. The script checks
actual native SQLite source stamps, item identifiers with full multiplicities, checkpoint
cleanup, integrity and zero player rows before writing the private evidence receipt. The
result/database are for inspection only; never set `db.path` to this evidence database.

The two-file owner sample contains 2,398 + 4,778 source rows and three uniquely attributed
Lv.75 quest-reward definitions. The original raw records are preserved even when identical:
there are five source-local duplicate IDs, one with differing definitions, plus two names
also present in the old approved catalog. This produces `quarantined_original_duplicates`
with `deployment_allowed=false`, not an installable increment. No row is picked as a winner,
no XML is normalized, and no conflict-clean subset is published. Even a collision-free run
is `isolated_verified_only`: progression, real character turn-in, rewards and other private
owner files are not covered by this test.
