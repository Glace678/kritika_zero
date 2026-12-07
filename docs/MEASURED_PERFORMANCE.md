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
