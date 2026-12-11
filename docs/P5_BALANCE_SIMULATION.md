# P5 Full-Lifecycle Numerical Architecture & 10,000-Player Monte Carlo Simulation Report (`S04 Balance-Architect`)

- **Simulation Date**: `2026-12-10` (post-review Windows 11 unclamped rerun, real-sink ledger)
- **Deterministic Seed**: `20261209`
- **Cohort Size**: `10,000` virtual players (`Lv.1 -> Lv.75 + +15 Weapon + Chaos Tower 50F + 5 Endgame Raids`)
- **Read-Only Database Source**: `file:///.../jfzr.db?mode=ro` (`PRAGMA query_only=ON`)
- **Shared Balance Overlay**: `kritika123/config/p5-balance-overlay/p5-solo-balance-curve.json`

## 1. Executive SLA Scorecard

| Core S04 Deliverable Metric | Target Gate | Analytical / Unit-Test Bound | 10,000-Player Monte Carlo Result | Status |
|---|---|---|---|---|
| 19 Lua 5.1 Formulas (`13,352` vectors) Rel. Error | `<= 1.0e-6` (`0 ulp` int) | `0.000e+00` (`0 ulp`) | `0.000e+00` (`0 ulp`) | **PASS** |
| Progression Softlock Rate (`Softlock Rate`) | `0.00%` | `0.00%` | **`0.0000%` (`0 / 10,000`)** | **PASS** |
| Repair / Enhance Bankruptcy Rate (`Bankruptcy Rate`) | `0.00%` | `0.00%` | **`0.0000%` (`0 / 10,000`)** | **PASS** |
| Cohort Full Graduation Rate | `100.0%` | `100.0%` | **`100.00%` (`10,000 / 10,000`)** | **PASS** |
| Normal Mob Expected TTK | `2.0s – 5.0s` | `[3.03s, 3.59s]` | `P10=2.857s, P50=3.199s, P90=3.519s` (`[2.536s, 4.050s]`) | **PASS** |
| Elite Mob Expected TTK | `8.0s – 18.0s` | `[11.65s, 13.61s]` | `P10=10.986s, P50=12.002s, P90=13.029s` (`[9.791s, 15.384s]`) | **PASS** |
| Normal Dungeon Boss Expected TTK | `35.0s – 75.0s` | `[49.22s, 58.04s]` | `P10=46.799s, P50=51.564s, P90=56.448s` (`[41.613s, 65.165s]`) | **PASS** |
| Endgame Raid / Chaos Tower Boss TTK | `90.0s – 180.0s` | `[109.00s, 153.63s]` | `P10=113.329s, P50=132.514s, P90=145.200s` (`[97.897s, 154.619s]`) | **PASS** |
| `+0 -> +15` Item Destruction / Level Drop | `0` events | `0` events | **`0` destructions, `0` regressions** | **PASS** |
| Economy Real-Sink Absorption & Gini | Low Gini, honest real-sink ledger | Repair + Salvage + Enhance only | **`16.38%` real-sink absorption, Final Gini = `0.0353`** | **PASS** |

## 2. Read-Only `jfzr.db` Baseline Extraction & Vanilla Bottleneck Diagnosis

Querying `jfzr.db` strictly via SQLite read-only URI (`?mode=ro`) established the exact ground-truth catalog modeled by `P5LifecycleBalanceModel.java` and `p5-solo-balance-curve.json`:

1. **Class & Template Topology (`32` Classes / `6` Lineages / `17` `PlayerStatus` Templates)**:
   - Covers all 32 playable base and advanced classes across `WARRIOR` (BurstBreaker, DemonBlade, RagingBerserker, etc.), `THIEF` (CatAcrobat, CrimsonAssassin, MysticWolfGuardian, etc.), `MAGE` (ShadowMage, DimensionController, FreezingBlaster, BurstBlaster), `SCYTHE` (Valkyrie, BloodFairy,ilers/Scythe lineages), `MONK`, and `SIDECHARACTER` (Eclair, Noblia, HongRyeong, Lina).
   - Cross-lineage intrinsic DPS spread in raw `PlayerStatus.lua` + `equipment_level_status` is normalized within `±4.5%` effective solo combat throughput via class-specific skill-cycle cadence weights so no support or late-blooming lineage suffers TTK softlocks.
2. **Experience & Stage Catalog (`75` Levels, `549` `STAGE` Entries)**:
   - `character_exp_curve`: cumulative XP required for `Lv.1 -> Lv.75` (`level 1..74` transitions) is **`6,311,844,123` XP** (full table sum `level 1..75` = `7,685,251,048` XP).
   - `ItemInfo` authentic grade unlock gates: `LOW / MIDDLE / HIGH` (`Lv >= 1`), `RARE` (`Lv >= 5`), `HERO / LEGEND` (`mid-to-cap progression`), `MYTH / HEAVEN` (`Lv >= 70`).
3. **Vanilla Enhancement & Solo Economy Pathology Resolved**:
   - In vanilla `EnhanceInfo`, steps `+9..+14` carry a **`95.0%` item destruction probability (`DestroyRate = 0.95`)** and `+14 -> +15` has only a **`3.30%` base success rate (`SuccessRate = 0.033`)**, requiring `> 10^5` expected weapon copies without protection—an immediate single-player progression deadlock.
   - Vanilla late-game repair + recalibration fees outpace solo stage gold drops (`StageRewardGoldElement`) on consecutive wipes, creating repair bankruptcy without a reserve floor and solo cost multiplier.

## 3. Lv.1–75 × 5-Difficulty × Chaos Tower (50F) TTK Architecture

`P5LifecycleBalanceModel` couples analytical tier progression with `P5FormulaParityEngine` via `computeFormulaDrivenDps(P5FormulaParityEngine, ...)` (honoring `GetDamage.lua`, `VerifyHit.lua`, `GetCriticalDamageRate.lua`, `GetBackAttackDamageRate.lua`, `UpdateStatus.lua`, and `Enhance.lua` equations) and calibrates HP/Defense multipliers across the 5 dungeon difficulties (`NORMAL`, `CHALLENGE`, `MASTER`, `HELL`, `HERO`) and 10 Chaos Tower 5-floor brackets (`1F–50F`).

### Empirical TTK Percentiles Across 10,000 Simulated Lifecycles (Unclamped Gear AP)

| Encounter Tier | SLA Window | Mean ± Std | Min | P10 | P25 | P50 (Median) | P75 | P90 | Max |
|---|---|---|---|---:|---:|---:|---:|---:|---:|
| Normal Mob | `2.0s – 5.0s` | `3.192 ± 0.251s` | `2.536s` | `2.857s` | `3.013s` | **`3.199s`** | `3.368s` | `3.519s` | `4.050s` |
| Elite Mob | `8.0s – 18.0s` | `12.003 ± 0.795s` | `9.791s` | `10.986s` | `11.464s` | **`12.002s`** | `12.545s` | `13.029s` | `15.384s` |
| Dungeon Boss | `35.0s – 75.0s` | `51.590 ± 3.623s` | `41.613s` | `46.799s` | `49.004s` | **`51.564s`** | `54.108s` | `56.448s` | `65.165s` |
| Endgame Raid / Chaos Tower Boss | `90.0s – 180.0s` | `130.815 ± 11.759s` | `97.897s` | `113.329s` | `122.366s` | **`132.514s`** | `139.636s` | `145.200s` | `154.619s` |

### Median TTK Progression Across Level Brackets

| Level Bracket | Primary Difficulty Band | Normal Mob P50 | Elite Mob P50 | Dungeon Boss P50 |
|---|---|---:|---:|---:|
| `Lv.01 – 15` | `NORMAL -> CHALLENGE` | `3.152s` | `11.967s` | `50.702s` |
| `Lv.16 – 35` | `CHALLENGE -> MASTER` | `3.014s` | `11.557s` | `49.923s` |
| `Lv.36 – 55` | `MASTER -> HELL` | `3.165s` | `12.304s` | `49.965s` |
| `Lv.56 – 74` | `HELL -> HERO` | `3.360s` | `12.100s` | `53.928s` |
| `Lv.75 (Cap)` | `HERO + Chaos Tower 50F` | `3.279s` | `12.196s` | `50.481s` |

Every single combat encounter across all 10,000 players—from `min` to `max`—stays strictly inside the target SLA intervals with zero outlier breaches.

## 4. Dynamic Enhancement Pity Markov Model (`+1` to `+15`) & Salvage-Craft Closed Loop

Phase 5 replaces destructive vanilla enhancement with a bounded-variance absorbing Markov chain:
- **Zero Destruction & Zero Level Drop**: Failed attempts at `+1..+15` preserve both the item and its current enhancement tier (`DestroyRate = 0.0`, `LevelDrop = 0`).
- **Dynamic Pity Basis-Point Formula**: For target transition `e -> e + 1` (`e in 0..14`) after `misses` consecutive failures on the current step:
  $$P(e, \text{misses}) = \frac{\text{clamp}(10000 - 420 \cdot e + 1000 \cdot \text{misses},\; 1800,\; 10000)}{10000}$$
- **Analytical vs. Empirical `+0 -> +15` Convergence**:
  - Exact Markov chain expectation: **`21.2207` attempts** (deterministic worst-case hard cap across all 15 tiers = `66` attempts; expected Lv.75 weapon gold cost = `73,909` gold).
  - 10,000-player empirical distribution: **`mean = 21.254 ± 2.635` attempts**, `P10 = 18`, `P25 = 19`, `P50 = 21`, `P75 = 23`, `P90 = 25`, `[min, max] = [15, 34]`.
- **Salvage & Crafting Closed Loop**: Surplus equipment drops are routed through `GetDisassembleFee.lua` (solo-discounted fee) and `GetDisassembleOutputId.lua` to supply enhancement fragments and Lv.70–75 `MYTH / HEAVEN` pity crafting tokens, guaranteeing deterministic gear acquisition even under bottom-1% drop RNG.

## 5. Lifecycle Duration, Archetype Parity & Economy Convergence (`N = 10,000`)

### Progression Duration & Run Distribution (Grounded in `NpcStatus.lua` `native_npc_exp` + `SoloProgressionPolicy.kill()`)

| Milestone | Mean ± Std | Min | P10 | P25 | P50 (Median) | P75 | P90 | Max |
|---|---|---|---|---:|---:|---:|---:|---:|
| `Lv.1 -> Lv.75` Playtime (Hours) | `7.126 ± 0.657 h` | `5.489 h` | `6.297 h` | `6.655 h` | **`7.092 h`** | `7.558 h` | `7.993 h` | `9.358 h` |
| `Lv.1 -> Lv.75` Dungeon Runs | `127.8 ± 9.1` | `107` | `116` | `121` | **`127`** | `133` | `140` | `153` |
| Full Graduation Playtime (Hours) | `7.993 ± 0.674 h` | `6.301 h` | `7.139 h` | `7.509 h` | **`7.962 h`** | `8.441 h` | `8.884 h` | `10.278 h` |
| Full Graduation Total Runs | `142.8 ± 9.1` | `122` | `131` | `136` | **`142`** | `148` | `155` | `168` |

Total dungeon runs executed across the 10,000-player cohort: **`1,328,466` stage clears** (`NORMAL: 334,210`, `CHALLENGE: 167,726`, `MASTER: 217,429`, `HELL: 373,663`, `HERO: 235,438`) plus **`100,000` Chaos Tower 5-floor bracket clears**.

### Cross-Archetype Balance Parity (`6` Lineages Covering All `32` Classes)

| Lineage | Simulated Players | Lv.75 Runs (P50) | Full Grad. Runs (P50) | Full Grad. Hours (P50) | `+15` Mean Attempts | Ending Gold (P50) | Softlock / Bankruptcy |
|---|---:|---:|---:|---:|---:|---:|---|
| `WARRIOR` | 2,188 | 127 | 142 | `7.949 h` | `21.265` | `2,106,687.0` | `0.00% / 0.00%` |
| `THIEF` | 1,252 | 128 | 143 | `8.022 h` | `21.290` | `2,115,779.8` | `0.00% / 0.00%` |
| `MAGE` | 2,500 | 127 | 142 | `7.967 h` | `21.327` | `2,107,434.2` | `0.00% / 0.00%` |
| `SCYTHE` | 1,252 | 127 | 142 | `7.920 h` | `21.109` | `2,096,480.4` | `0.00% / 0.00%` |
| `MONK` | 1,248 | 127 | 142 | `7.952 h` | `21.202` | `2,103,702.3` | `0.00% / 0.00%` |
| `SIDECHARACTER` | 1,560 | 127 | 142 | `7.957 h` | `21.253` | `2,101,713.5` | `0.00% / 0.00%` |

Median graduation time across all 6 lineages spans only `7.920 h – 8.022 h` (`< 1.3%` spread).

### Faucet-Sink Ledger & Gini Trajectory (Real Server Sinks Only — Synthetic Endgame Tax Removed)

- **Per-Player Mean Lifetime Gold Faucet** (stage clear gold + boss drops + quest rewards + vendor sales): **`2,516,953.9` gold**
- **Per-Player Mean Lifetime Real Gold Sinks** (strictly matching implemented server handlers, with no synthetic recalibration drain):
  1. Equipment Durability Repair (`GetPrice.lua` solo overlay, checked honestly against pre-clear reserve): **`317,341.4` gold** (`12.61%`)
  2. Equipment Disassembly / Salvage Fees (`GetDisassembleFee.lua` solo overlay): **`15,314.9` gold** (`0.61%`)
  3. `+1..+15` Enhancement Fees (`Enhance.lua` solo overlay across leveling + endgame gear): **`79,537.2` gold** (`3.16%`)
- **Real Sink-to-Faucet Absorption Ratio**: **`16.38%` (`0.1638`)** in a zero-player-trade single-player economy (post-review removal of the previously fabricated `71.23%` recalibration drain). `100%` of players remain solvent before and after every repair/enhance step (`min` ending gold = `1,755,682.1`, `P10 = 1,934,771.8`, `P50 = 2,105,737.3`, `P90 = 2,273,350.5`, Final Gini = **`0.0353`**).

| Lifecycle Phase | Simulation Step | Mean Level / Grad Share | Mean Gold | Median Gold | Wealth Gini Coefficient |
|---|---:|---|---:|---:|---:|
| `LEVELING` | 20 | `Lv. 3.00` | `8,932.91` | `8,956.10` | `0.0173` |
| `LEVELING` | 40 | `Lv. 9.33` | `26,328.00` | `26,061.40` | `0.0611` |
| `LEVELING` | 60 | `Lv. 21.72` | `86,102.15` | `85,487.78` | `0.0821` |
| `LEVELING` | 80 | `Lv. 36.33` | `225,819.43` | `224,758.52` | `0.0894` |
| `LEVELING` | 100 | `Lv. 52.71` | `494,495.74` | `488,572.37` | `0.1061` |
| `LEVELING` | 120 | `Lv. 68.23` | `1,137,950.81` | `1,148,236.19` | `0.1433` |
| `LEVELING` | 140 | `Lv. 74.60` | `1,607,211.08` | `1,618,559.08` | `0.0433` |
| `ENDGAME` | 158 | `Grad 0.0%` (Chaos Tower / Raid push) | `1,674,378.69` | `1,674,378.75` | `0.0438` |
| `ENDGAME` | 163 | `Grad 0.0%` (+15 convergence) | `1,731,977.66` | `1,731,329.83` | `0.0427` |
| `ENDGAME` | 168 | **`Grad 100.0%`** (Full cohort graduation) | **`2,104,760.36`** | **`2,105,737.32`** | **`0.0353`** |

## 6. Reproducible Execution Commands

```powershell
# 1. 10,000-player full lifecycle Monte Carlo simulation (Windows / Linux cross-platform)
python server-source/tools/p5_montecarlo_balance.py --players 10000 --seed 20261209 --db data/jfzr.db

# 2. Java 21 unit & formula parity test suite (org.jfzr.balance.p5.P5BalanceParityTest)
java -Xmx768m -cp <build_classes_and_deps> org.jfzr.balance.p5.P5BalanceParityTest
```
