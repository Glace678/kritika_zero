# Loopback paired measurement

| metric | before | after |
|---|---:|---:|
| cold_process_ready_ms | 17904.383 | 4256.35 |
| hot_process_ready_ms | 17842.515 | 3409.28 |
| login/p50_ms | 824.994 | 807.768 |
| login/p95_ms | 940.982 | 950.707 |
| select/p50_ms | 575.882 | 432.371 |
| select/p95_ms | 602.391 | 510.338 |
| select/p99_ms | 602.391 | 510.338 |
| hit/p50_ms | 7.986 | 7.975 |
| hit/p95_ms | 35.123 | 22.011 |
| hit/p99_ms | 100.492 | 102.766 |
| hit_ops_per_s_including_full_journeys | 1.466 | 4.96 |
| load_first_sector/p50_ms | 5578.711 | 6230.032 |
| pickup/p50_ms | 20.836 | 16.71 |
| pickup/p99_ms | 37.822 | 87.225 |
| town_equip_and_unequip_cycle/p50_ms | 302.225 | 236.957 |
| town_equip_and_unequip_cycle/p99_ms | 405.573 | 275.044 |
| jvm_rss_kib | 440472 | 757052 |
| server_errors | False | False |
| failed_journeys | ['TimeoutError'] | [] |

## Scope
Cold means the first JVM on a fresh private DB clone; hot is a second JVM on the same clone. No OS page-cache flush. Same host, sequential runs by version, two clients, three journeys each. Coarse samples are not confidence intervals. If the baseline timed out, its successful requests alone are reported in percentiles; do not claim a precise causal throughput multiplier. One process RSS is not an allocation rate.

The localized quest-category initializer has a separately verified result: 3,210 game rows, 16 distinct categories and 292,721 locale rows. All 16 output labels were identical. Old SQL: 9228.607 ms; distinct-category rewrite: 45.789 ms.


## Track 4 / pinned base d078b9a, paired loopback measurement (2026-12-07)

Both jars were compiled from source (same host, Java 21; only the original binary probes use Java 25), JVM -Xms256m -Xmx768m. Independently cloned original catalog, identical synthetic accounts and workload configuration, two clients × three full journeys × twelve ordinary hits per client per journey. Original benchmark script unchanged. Before and after each had zero failed journeys and zero server errors. The two quiet-time waits are included in this table.

| Metric (ms) | Before n | Before P50 / P95 / P99 | After n | After P50 / P95 / P99 |
|---|---:|---|---:|---|
|load_first_sector|6|4489.433 / 5103.712 / 5103.712|6|2399.502 / 3812.035 / 3812.035|
|login|6|528.229 / 602.439 / 602.439|6|176.019 / 253.855 / 253.855|
|select|6|288.808 / 393.016 / 393.016|6|97.957 / 140.789 / 140.789|
|hit|72|5.194 / 12.145 / 29.125|72|5.402 / 12.019 / 194.803|
|pickup|2|12.74 / 47.752 / 47.752|1|12.77 / 12.77 / 12.77|
|town_equip_and_unequip_cycle|6|161.251 / 190.002 / 190.002|6|51.236 / 173.649 / 173.649|

| Other metric | Before | After |
|---|---:|---:|
|cold_process_ready_ms|3135.095|3800.174|
|hot_process_ready_ms|2415.543|3094.68|
|jvm_rss_kib|742144|591340|
|hit_ops_per_s_including_full_journeys|4.139|7.182|

* The **matched** original full-stage median improved 46.6%, from 4489.433 to 2399.502 ms. The 60% objective was not met in this controlled pair. Do not compare this after value to the earlier experiment's 6230.032 ms and credit the larger difference to this change. Under the original script two `drain()` quiet windows each wait at least 750 ms; a strict sub-1500 ms original score is impossible without changing what is measured.
* Separate positive-path test, not a substitute or cross-version comparison: over 19 real trials the no-drain request/acknowledgement handshake median was 1070.484 ms (range 677.768–1756.181 ms). This tests server/loopback message exchange, not graphics or UI rendering.
* Cold/hot startup slowed in this pair; ordinary-hit P99 also regressed (29.125 to 194.803 ms), while hit P50 and P95 were close. RSS decreased (742144 to 591340 KiB). The reported RSS is a process snapshot, not a peak or heap allocation rate. The original benchmark picked only 2 versus 1 natural drop this run; those displayed pickup tails, by themselves, cannot establish P99 improvement.
* JFR from the separate baseline diagnosis found repeated SQLite native prepare/open work alongside NPC-definition XML decoding. The actual gateway/server timeline also shows an eligibility phase touching 2,107 quest definitions, and account/actor/guild snapshot work. In one representative first process, quest eligibility after the loaded request took 666 ms. Quest parsing and its full-table invitation loop are in other files, outside Track 4 ownership. On the loaded catalog the old Sector lookup began at the global `Sector.Id` index (e.g. every Sector01), then read candidate parents. The new join starts at indexed `StageInfo.Id`, then narrows the specific parent and sector ID before reading the sector data. The static boss-id cache and sector-plan deduplication do not cache mutable player/room data.
* True original build baseline and measured current jar SHA-256 are **420f3d1d1ac75bf9f6d8a1a2bbeb2c7dead64083ca3d5277599610df56f8b823** and **8a47d557dc4011d5d8c01569e097ecfcce18b9b61e4907a4c117e5295966fd38**. Golden probes: 18/18 matched including expected TA exit 1. Game E2E: 286 ordinary hits, four gates, two settlements, 14 observed pickups; concurrent regression: three roles, 510 ordinary hits, four settlements. All gates exited 0, with zero server errors in loopback suites.

### Supplemental real-pickup sample (same host, same two jars)

The one-dungeon pickup count above is insufficient for P99. We therefore ran `track4_promotion_and_perf_e2e.py --sample-pickups 100` independently against each jar, using a fresh private clone and a fresh synthetic character for each complete tutorial journey. The client waited for actual ground-drop visibility, used ordinary pickup requests and checked the matching success response; no items or responses were manufactured. Timings are end-to-end, nearest-rank percentiles. Both versions returned exit 0 with zero server errors. The data creation, reference build, settings and workload were shared; the naturally awarded drops and number of journeys were not identical.

| Version | Completed journeys | Genuine pickups | P50 ms | P95 ms | P99 ms | Max ms |
|---|---:|---:|---:|---:|---:|---:|
| before | 25 | 102 | 12.113 | 39.660 | 101.394 | 110.882 |
| after | 23 | 101 | 12.539 | 28.903 | 69.929 | 102.051 |

Observed pickup P99 fell **31.0%**, while pickup P50 rose slightly (12.113 → 12.539 ms). A finite sample close to 100 puts P99 around the second-slowest observation. This is an improvement in this sample, not a latency guarantee or a substitute for repeated runs. This extra measurement does not change the negative original benchmark results for hit P99 and startup, or the unmet 60% sector target.

For the original paired 72-hit sample, pairing the server's **logged inbound read** with its matching **outbound emit** per connection gave maxima of 8 ms before and 5 ms after (1 ms log precision), while the actual client RTT P99 rose 29.125 → 194.803 ms. Time before the inbound application log and after the send log is not captured by that pairing. The observations do not establish the cause of the end-to-end regression.

## Phase 3 Track 4: separate no-quiet-drain experiment

Pinned base: `3f2a92796166dda5b103bc8a07f8c73a019f7ccb`. One sequential loopback client, 40 fresh-role handshakes, 5 distinct live hostile targets per run (200 native ProjectileHit requests). Time the first sector from sending FE97 to receipt of 15F7, excluding the quiet drain; time each hit to its matching E776. RSS is sampled after each five-hit round from the server JVM, not the Python client. Percentiles are nearest-rank milliseconds. This is not directly comparable to the older load_first_sector measurement that includes quiet waits.

| Same-host run | Handshake P50 / P95 / P99 (ms) | Hit P50 / P95 / P99 (ms) | Last / maximum sampled JVM RSS (KiB) |
|---|---:|---:|---:|
| Exact base, 40 / 200 | 1750.372 / 2836.597 / 3500.894 | 16.632 / 1008.821 / 1568.066 | 486224 / 490940 |
| Candidate, 40 / 200 | 1046.857 / 1425.952 / 1487.007 | 9.202 / 179.697 / 238.979 | 484616 / 484616 |

The candidate's hit P99 fell 84.8%; full no-drain handshake P50 improved **40.19%, not 60%** (P99 improved 57.5%). The old publication's 46.6% was a different benchmark; do not add/combine those percentages. This same-host pair shares the OS with other tracks. Sampled RSS is not a JVM-wide absolute high-water mark.

To locate the remaining wall time, we measured four disjoint server timestamp intervals per run in those same 40 rounds. Medians in milliseconds: FE97 receive → 9F65 send **1070 → 378**, 9F65 send → 8D5C receive **46 → 9**, 8D5C receive → full pending-quest registration log **499 → 513.5**, registration → 15F7 send **119.5 → 107**. Segment medians need not sum to the full client median. The first substep exceeded 60% improvement; the full handshake did not. The remaining cost includes walking/parsing up to 2,107 quest definitions; this track does not own QuestRuntimeDao, QuestRulesDao or GameHandler and does not skip quest registration, fabricate acknowledgements or change gateway.auto.advance.

Run the same script on both JARs; supply the baseline report with `--baseline-report`, and use `--require-targets` to make either unmet quantitative target fail. The ordinary functional gate also reports both target booleans rather than redefining success when a percentage is missed.

A later, heavily contended unpinned candidate repeat (again 40/200) measured handshake 2612.321 / 5289.314 / 7043.676 ms and hit 34.449 / 628.425 / 859.161 ms, last/max sampled RSS 449036 / 456784 KiB. This is **not** substituted for the earlier uniform pair, nor omitted because the handshake was slower. In its separate functional segment a draft of the test sent 0x2AC8 without its IsNeedOtherPlayerInfo byte; the log gate correctly failed. The verified layout is a native PlayerId string followed by one bool8. The corrected test drains prior guild broadcasts before issuing that exact query.

## Release verification: consecutive, equal-affinity pair

The primary final-candidate replication uses the identical Python harness and OS CPU affinity (logical CPUs 6–8) for processes in **both** legs, on the same shared 9-CPU host. The unchanged baseline ran first, immediately followed by the candidate; no overlapping Track 4 suite. The first role’s first measured sector request is included on each fresh seed clone. JVM boot, account creation and login precede the timed request and are not included. Other tracks share the machine, CPU affinity does not reserve cores, and no operating-system page-cache flush was attempted. The real role/target counts and no-drain endpoints are identical. Do not mix this pair with either the earlier experiment or the quiet-drain benchmark.

| Release pair, each n=40 handshakes / 200 hits | Handshake P50 / P95 / P99 (ms) | Hit P50 / P95 / P99 (ms) | Last / max sampled JVM RSS (KiB) |
|---|---|---|---|
| Exact baseline | 6751.798 / 12542.730 / 18498.973 | 100.156 / 4652.200 / 7060.564 | 428144 / 536668 |
| Final candidate | 4867.592 / 8069.376 / 8841.563 | 14.022 / 878.748 / 1352.794 | 423228 / 545864 |

Full handshake P50 **improved by 27.91%**; strictly greater than 60%: **NOT MET**. End-to-end hit P99 **improved by 80.84%**; no regression: **PASS**. These are sample percentiles, not an exclusive-host latency guarantee. Compiled offline JAR SHA-256: baseline `bde6f20b0d3c810ede2ceac5beb0289d652ae69f9c59961e1c6fd9b817839d58`; candidate `3743c3daca465598b9c09a012c7741ed94f0c9c5a927bd68f6c9bcde850e3e07`. No JAR is committed.
