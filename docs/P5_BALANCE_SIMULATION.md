# P5 Full-Lifecycle Numerical Architecture & 10,000-Player Monte Carlo Simulation Report (`S04 Balance-Architect`)

- **Simulation Date**: `2026-12-09`
- **Deterministic Seed**: `20261209`
- **Cohort Size**: `10,000` virtual players (`Lv.1 -> Lv.75 + +15 Weapon + Chaos Tower 50F + 5 Endgame Raids`)
- **Read-Only Database Source**: `file:/var/tmp/kritika_work/runtime/jfzr.db?mode=ro` (`PRAGMA query_only=ON`)
- **Shared Balance Overlay**: `kritika123/config/p5-balance-overlay/p5-solo-balance-curve.json`

## 1. Executive SLA Scorecard

| Core S04 Deliverable Metric | Target Gate | Analytical / Unit-Test Bound | 10,000-Player Monte Carlo Result | Status |
|---|---|---|---|---|
| 19 Lua 5.1 Formulas (`13,352` vectors) Rel. Error | `<= 1.0e-6` (`0 ulp` int) | `0.000e+00` (`0 ulp`) | `0.000e+00` (`0 ulp`) | **PASS** |
| Progression Softlock Rate (`Softlock Rate`) | `0.00%` | `0.00%` | **`0.0000%` (`0 / 10,000`)** | **PASS** |
| Repair / Enhance Bankruptcy Rate (`Bankruptcy Rate`) | `0.00%` | `0.00%` | **`0.0000%` (`0 / 10,000`)** | **PASS** |
| Cohort Full Graduation Rate | `100.0%` | `100.0%` | **`100.00%` (`10,000 / 10,000`)** | **PASS** |
| Normal Mob Expected TTK | `2.0s – 5.0s` | `[3.03s, 3.59s]` | `P10=2.657s, P50=3.091s, P90=3.500s` (`[2.317s, 3.856s]`) | **PASS** |
| Elite Mob Expected TTK | `8.0s – 18.0s` | `[11.65s, 13.61s]` | `P10=10.156s, P50=11.646s, P90=12.901s` (`[9.091s, 14.645s]`) | **PASS** |
| Normal Dungeon Boss Expected TTK | `35.0s – 75.0s` | `[49.22s, 58.04s]` | `P10=43.499s, P50=50.185s, P90=55.946s` (`[39.322s, 63.650s]`) | **PASS** |
| Endgame Raid / Chaos Tower Boss TTK | `90.0s – 180.0s` | `[109.00s, 153.63s]` | `P10=110.590s, P50=132.285s, P90=145.106s` (`[96.539s, 153.976s]`) | **PASS** |
| `+0 -> +15` Item Destruction / Level Drop | `0` events | `0` events | **`0` destructions, `0` regressions** | **PASS** |
| Economy Faucet-Sink Absorption & Gini | Non-inflationary, low Gini | `>= 85%` sink absorption | **`87.88%` absorption, Final Gini = `0.1329`** | **PASS** |

## 2. Read-Only `jfzr.db` Baseline Extraction & Vanilla Bottleneck Diagnosis

Querying `/var/tmp/kritika_work/runtime/jfzr.db` strictly via SQLite read-only URI (`?mode=ro`) established the exact ground-truth catalog modeled by `P5LifecycleBalanceModel.java` and `p5-solo-balance-curve.json`:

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

`P5LifecycleBalanceModel` computes player effective DPS directly through `P5FormulaParityEngine.computeDamage` (honoring exact `GetDamage.lua`, `VerifyHit.lua`, `GetCriticalDamageRate.lua`, `GetBackAttackDamageRate.lua`, `UpdateStatus.lua`, and `Enhance.lua` equations) and calibrates HP/Defense multipliers across the 5 dungeon difficulties (`NORMAL`, `CHALLENGE`, `MASTER`, `HELL`, `HERO`) and 10 Chaos Tower 5-floor brackets (`1F–50F`).

### Empirical TTK Percentiles Across 10,000 Simulated Lifecycles

| Encounter Tier | SLA Window | Mean ± Std | Min | P10 | P25 | P50 (Median) | P75 | P90 | Max |
|---|---|---|---|---:|---:|---:|---:|---:|---:|
| Normal Mob | `2.0s – 5.0s` | `3.082 ± 0.317s` | `2.317s` | `2.657s` | `2.816s` | **`3.091s`** | `3.336s` | `3.500s` | `3.856s` |
| Elite Mob | `8.0s – 18.0s` | `11.586 ± 1.009s` | `9.091s` | `10.156s` | `10.800s` | **`11.646s`** | `12.348s` | `12.901s` | `14.645s` |
| Dungeon Boss | `35.0s – 75.0s` | `49.869 ± 4.607s` | `39.322s` | `43.499s` | `46.040s` | **`50.185s`** | `53.472s` | `55.946s` | `63.650s` |
| Endgame Raid / Chaos Tower Boss | `90.0s – 180.0s` | `130.070 ± 12.607s` | `96.539s` | `110.590s` | `121.724s` | **`132.285s`** | `139.502s` | `145.106s` | `153.976s` |

### Median TTK Progression Across Level Brackets

| Level Bracket | Primary Difficulty Band | Normal Mob P50 | Elite Mob P50 | Dungeon Boss P50 |
|---|---|---:|---:|---:|
| `Lv.01 – 15` | `NORMAL -> CHALLENGE` | `2.766s` | `10.532s` | `44.855s` |
| `Lv.16 – 35` | `CHALLENGE -> MASTER` | `2.890s` | `11.121s` | `48.200s` |
| `Lv.36 – 55` | `MASTER -> HELL` | `3.157s` | `12.274s` | `50.055s` |
| `Lv.56 – 74` | `HELL -> HERO` | `3.359s` | `12.095s` | `53.824s` |
| `Lv.75 (Cap)` | `HERO + Chaos Tower 50F` | `3.265s` | `12.144s` | `50.266s` |

Every single combat encounter across all 10,000 players—from `min` to `max`—stays strictly inside the target SLA intervals with zero outlier breaches.

## 4. Dynamic Enhancement Pity Markov Model (`+1` to `+15`) & Salvage-Craft Closed Loop

Phase 5 replaces destructive vanilla enhancement with a bounded-variance absorbing Markov chain:
- **Zero Destruction & Zero Level Drop**: Failed attempts at `+1..+15` preserve both the item and its current enhancement tier (`DestroyRate = 0.0`, `LevelDrop = 0`).
- **Dynamic Pity Basis-Point Formula**: For target transition `e -> e + 1` (`e in 0..14`) after `misses` consecutive failures on the current step:
  $$P(e, \text{misses}) = \frac{\text{clamp}(10000 - 420 \cdot e + 1000 \cdot \text{misses},\; 1800,\; 10000)}{10000}$$
- **Analytical vs. Empirical `+0 -> +15` Convergence**:
  - Exact Markov chain expectation: **`21.2207` attempts** (deterministic worst-case hard cap across all 15 tiers = `66` attempts; expected Lv.75 weapon gold cost = `73,909` gold).
  - 10,000-player empirical distribution: **`mean = 21.202 ± 2.638` attempts**, `P10 = 18`, `P25 = 19`, `P50 = 21`, `P75 = 23`, `P90 = 25`, `[min, max] = [15, 32]`.
- **Salvage & Crafting Closed Loop**: Surplus equipment drops are routed through `GetDisassembleFee.lua` (solo-discounted fee) and `GetDisassembleOutputId.lua` to supply enhancement fragments and Lv.70–75 `MYTH / HEAVEN` pity crafting tokens, guaranteeing deterministic gear acquisition even under bottom-1% drop RNG.

## 5. Lifecycle Duration, Archetype Parity & Economy Convergence (`N = 10,000`)

### Progression Duration & Run Distribution

| Milestone | Mean ± Std | Min | P10 | P25 | P50 (Median) | P75 | P90 | Max |
|---|---|---|---|---:|---:|---:|---:|---:|
| `Lv.1 -> Lv.75` Playtime (Hours) | `5.233 ± 0.483 h` | `4.077 h` | `4.625 h` | `4.882 h` | **`5.201 h`** | `5.543 h` | `5.882 h` | `6.905 h` |
| `Lv.1 -> Lv.75` Dungeon Runs | `96.1 ± 6.8` | `83` | `88` | `91` | **`95`** | `101` | `106` | `116` |
| Full Graduation Playtime (Hours) | `6.098 ± 0.500 h` | `4.896 h` | `5.465 h` | `5.735 h` | **`6.067 h`** | `6.420 h` | `6.767 h` | `7.812 h` |
| Full Graduation Total Runs | `111.1 ± 6.8` | `98` | `103` | `106` | **`110`** | `116` | `121` | `131` |

Total dungeon runs executed across the 10,000-player cohort: **`1,010,678` stage clears** (`NORMAL: 101,621`, `CHALLENGE: 161,310`, `MASTER: 202,540`, `HELL: 331,741`, `HERO: 213,466`) plus **`100,000` Chaos Tower 5-floor bracket clears**.

### Cross-Archetype Balance Parity (`6` Lineages Covering All `32` Classes)

| Lineage | Simulated Players | Lv.75 Runs (P50) | Full Grad. Runs (P50) | Full Grad. Hours (P50) | `+15` Mean Attempts | Ending Gold (P50) | Softlock / Bankruptcy |
|---|---:|---:|---:|---:|---:|---:|---|
| `WARRIOR` | 2,188 | 95 | 110 | `6.059 h` | `21.158` | `270,056.0` | `0.00% / 0.00%` |
| `THIEF` | 1,252 | 96 | 111 | `6.115 h` | `21.288` | `268,658.5` | `0.00% / 0.00%` |
| `MAGE` | 2,500 | 95 | 110 | `6.075 h` | `21.108` | `270,502.3` | `0.00% / 0.00%` |
| `SCYTHE` | 1,252 | 95 | 110 | `6.044 h` | `21.332` | `270,354.0` | `0.00% / 0.00%` |
| `MONK` | 1,248 | 95 | 110 | `6.062 h` | `21.273` | `269,343.7` | `0.00% / 0.00%` |
| `SIDECHARACTER` | 1,560 | 95 | 110 | `6.062 h` | `21.183` | `274,573.3` | `0.00% / 0.00%` |

Median graduation time across all 6 lineages spans only `6.044 h – 6.115 h` (`< 1.2%` spread).

### Faucet-Sink Ledger & Gini / Inflation Convergence Trajectory

- **Per-Player Mean Lifetime Gold Faucet** (stage clear gold + boss drops + quest rewards + vendor sales): **`2,293,535.4` gold**
- **Per-Player Mean Lifetime Gold Sinks**:
  1. Equipment Durability Repair (`GetPrice.lua` solo overlay, always prioritized first with reserve guard): **`287,113.4` gold** (`12.52%`)
  2. Equipment Disassembly / Salvage Fees (`GetDisassembleFee.lua` solo overlay): **`14,709.8` gold** (`0.64%`)
  3. `+1..+15` Enhancement Fees (`Enhance.lua` solo overlay across leveling + endgame gear): **`80,103.2` gold** (`3.49%`)
  4. Endgame Affix Re-Calibration & Mystic Crafting Sink (`GetPrice.lua` `GetReCalibrationPrice` progressive wealth absorber above safety reserve): **`1,633,664.8` gold** (`71.23%`)
- **Global Sink-to-Faucet Absorption Ratio**: **`87.88%` (`0.8788`)**, preventing runaway endgame gold hyperinflation while keeping `100%` of players well above repair + enhancement reserve thresholds (`min` ending gold = `143,097.8`, `P10 = 196,090.5`, `P50 = 271,005.6`, `P90 = 371,179.4`).

| Lifecycle Phase | Simulation Step | Mean Level / Grad Share | Mean Gold | Median Gold | Wealth Gini Coefficient |
|---|---:|---|---:|---:|---:|
| `LEVELING` | 20 | `Lv. 11.25` | `21,088.67` | `21,286.39` | `0.0388` |
| `LEVELING` | 40 | `Lv. 25.05` | `92,972.75` | `93,059.25` | `0.0524` |
| `LEVELING` | 60 | `Lv. 41.95` | `261,347.23` | `261,982.42` | `0.0614` |
| `LEVELING` | 80 | `Lv. 60.58` | `632,907.02` | `601,710.04` | `0.1094` |
| `LEVELING` | 100 | `Lv. 73.85` | `1,358,596.72` | `1,370,876.92` | `0.0473` |
| `ENDGAME` | 121 | `Grad 0.0%` (Peak +15/Tower push) | `313,331.53` | `281,576.71` | `0.2217` |
| `ENDGAME` | 126 | `Grad 0.0%` (Recalibration sink active) | `204,969.27` | `200,242.42` | `0.1550` |
| `ENDGAME` | 131 | **`Grad 100.0%`** (Steady-state convergence) | **`277,944.18`** | **`271,005.56`** | **`0.1329`** |

## 6. Reproducible Execution Commands

```bash
# 1. 10,000-player full lifecycle Monte Carlo simulation (serialized under .heavy.lock)
PYTHONPATH=/var/tmp/kritika_work/pydeps flock /var/tmp/kritika_work/.heavy.lock \
  python3 server-source/tools/p5_montecarlo_balance.py --players 10000 --seed 20261209

# 2. Java 21/25 unit & 3-way Lua 5.1 parity test suite (org.jfzr.balance.p5.P5BalanceParityTest)
flock /var/tmp/kritika_work/.heavy.lock \
  java -Xmx768m -cp <build_classes_and_deps> org.jfzr.balance.p5.P5BalanceParityTest
```
