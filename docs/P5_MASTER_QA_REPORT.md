# 《疾风之刃》五期全栈重构 — 服务端总控质量门禁与混沌故障注入终审报告（S10 Stage 2 Certified）

- **审计角色**：S10（`QA-Chaos-Gate` — 总控质量门禁、混沌故障注入与独立打假审计官）
- **终审日期**：2026-12-10（Windows 11 宿主合入 `origin/main` 与审查修复后全量实跑复核）
- **目标仓库**：`kritika_zero`（S01–S05 & S07 主干与 `origin/main` 全部合入并完成修复后的实盘终态）
- **门禁执行模式**：`--stage2-full --strict --with-chaos`（最高严苛等级，零豁免）
- **终审结论**：**`OVERALL_STATUS = PASS`（六大门禁全绿，含 18/18 黄金探针对拍与 4/4 混沌故障注入，`BLOCKER = 0`）**

## 一、Stage 2 终审门禁标准复现命令

```powershell
# Windows 11 (PowerShell 5.1) — 绑定内置 JDK 21 运行 18 项黄金探针与全量 6 大门禁
$env:JFZR_PROBE_JAVA = "<path-to-jdk21>\bin\java.exe"
python server-source/tools/p5_master_gate.py `
  --stage2-full --strict --with-chaos `
  --source-db data/jfzr.db --resource-root <path-to-Resource>
```

## 二、`p5_master_gate.py --stage2-full --strict --with-chaos` 六大门禁实测结果（Windows 11，总耗时 `46.29s`）

| 门禁模块 | Stage 2 严苛校验标准 | 实盘量化指标 | 耗时 | 终审判定 |
| :--- | :--- | :--- | :--- | :--- |
| **Gate 1**<br>Java 21 隔离全量编译 | 独立临时目录 `build.py` 零警告错误编译，全量 `.class` 校验 `magic=0xCAFEBABE` 且 `major=65`（Java 21） | `381` 个 Java 源文件编译产出 `788` 个 `.class`，`major=[65]` `100%` 校验通过，`server.jar = 6,483,531 B` | `8,547.8 ms` | **PASS** |
| **Gate 2**<br>18 项黄金探针 + 核心回归 + P5 分包测试 | 轻量 `test-only.db < 15 MiB`；18 项 `app/server.jar` 黄金探针对拍 + 10 项核心 Java 回归 + 3 项 Python 离线审计单测 + 4 大 P5 专属测试包（`protocol.p5`、`balance.p5`、`combat.p5`、`concurrency`）全部 100% 通过 | `test-only.db` 仅 `8.828 MiB`（`326` 表）；`GoldenProbes18`（`compare_recovery.py` **18/18 `equal=true`**）、`RecoveryRegression`、`Phase4LocalChecks`（4 项）、`ToughnessRegression`（`10,420` 断言）、`Phase4BalanceAndFeatureChecks`、`Phase4TransportRegression`、`Phase4PersistenceRegression`、`ReadLeaseCheck`、`test_audit_build.py`、`test_offline_audit_tools.py`、`test_phase4_e2e_suite.py`、`P5ProtocolTest`（`182` 断言）、`P5BalanceParityTest`、`P5CombatToughnessTest`（`70` 断言）、`ConcurrencyOptimizationTest` **全绿** | `29,433.9 ms` | **PASS** |
| **Gate 3**<br>协议目录与配置安全 | `frame_inventory.py` 零未分类路由、零未解析二次回调；`config.properties` 强制 `gateway.auto.advance=false` 与 `127.0.0.1` 回环绑定 | `744` 条调度帧（`140` 唯一 opcode）、`80` 条上行注册帧、`61` 个已验证原生接收器、`0` 未分类路由；`gateway.auto.advance=false`、`bind.address=127.0.0.1`、`frame.mode=framed` | `79.8 ms` | **PASS** |
| **Gate 4**<br>S01 巨石类行数与 `varN` 门禁 | `GameHandler.java <= 450` 行；`FeatureDb.java`、`StageCombatState.java` 及 `handler/domain/*`、`feature/store/*`、`protocol/combatstate/*` 全部拆分子类 `<= 450` 行；所有 P5 与 S01 重构类剥离注释/字符串后 `0` 个 `\bvar[0-9]+\b` | `GameHandler.java = 248` 行、`OpcodeDispatcher.java = 256` 行、`FeatureDb.java = 301` 行、`StageCombatState.java = 336` 行；24 个 S01 领域拆分子类最大 `393` 行（`s01_split_classes_over_450 = []`），P5/S01 包内 `var[0-9]+` 违规 **`0` 处** | `480.0 ms` | **PASS** |
| **Gate 5**<br>Git 提交红线与反造假扫描 | 拦截任何新增/修改 `> 10 MiB` 大文件、违禁二进制（放行未改动的基线 `app/server.jar` 与 `app/lib/*.jar`）、硬编码真实密钥及虚假 Windows/性能宣称 | 扫描工作树 `535` 个文件：`>10 MiB` 违规 `0` 个、违禁二进制 `0` 个、密钥命中 `0` 处、虚假性能宣称 `0` 处 | `466.3 ms` | **PASS** |
| **Gate 6**<br>四大场景真实混沌故障注入 | 复用 Gate 1 产物启动真实回环三端口 JVM（动态端口），轻量临时 WAL 库 `< 15 MiB`，实跑半包粘包、闪断重连、WAL 锁冲突、畸形越权四大混沌压测 | 临时库初始 `8.484 MiB`、压测峰值（含 `-wal`/`-shm`）**`12.182 MiB < 15 MiB`**（零克隆 866 MiB `jfzr.db`）；四大混沌场景 `4/4 PASS`，JVM 优雅停机 `rc=0`，临时目录 `100%` 清理（`temp_cleanup_verified = true`） | `7,276.6 ms` | **PASS** |

## 三、Stage 2 主干合入与修复后四大混沌场景详测数据（Windows 11）

| 混沌场景 | 故障注入规模 | 实盘观测结果（Windows 11 终态） | 耗时 | 结论 |
| :--- | :--- | :--- | :--- | :--- |
| **1. TCP 极端半包与 20 帧粘包** | 网关加密流 `115` 次 `1B` 逐字节 drip-feed；网关 `20` 帧（`236 B`）与游戏服 `20` 帧（`266 B`）单次 `sendall` 粘包；质数步长（`1,3,5,7,2,11,13 B`）跨 6B 帧头切分 `46` 块 | `FrameCodec` 与 `SboxCryptor` 流密码状态零错位（`cipher_desync_errors = 0`），全部握手、账号选项、频道切换与角色列表尾帧 100% 完整到达 | `466.11 ms` | **PASS** |
| **2. 高频中途闪断与重连风暴** | `126` 次 `SO_LINGER(1,0)` 强制 `RST` 冲击（`30` 次 `WhoAreYou` 3B 截断、`30` 次加密半帧截断、`30` 次登录批下行中途断连、`36` 次 12 线程并发冲击） | 风暴后连续 `5/5`（`100%`）正常全流程会话成功建连（延迟 `89.95 ~ 123.89 ms`）；Windows 宿主无 `/proc` 线程/FD 文件，诚实标注 `proc_fd_metrics_available=false`（`null`），Selector/EventLoop 零阻塞 | `1,985.33 ms` | **PASS** |
| **3. SQLite WAL 并发写冲突与回滚** | `6` 个外部线程高频 `BEGIN IMMEDIATE` 锁持有 + `18` 次人为异常中断 `ROLLBACK`，并发叠加 `4` 个真实 TCP 客户端进服与 `0xCC17` 多表建角 | 外部 `90/90` 笔事务精准提交，`18` 笔注入回滚脏数据残留 `0` 行，`observed_busy_retries = 0`、`tcp_deferred_snapshot_retries = 0`，`4/4` 个角色完整持久化，`PRAGMA integrity_check == "ok"` | `778.19 ms` | **PASS** |
| **4. 畸形超界负载与状态机越权** | 非法 `streamHash=0x1234`、`totalLength=2`、声明 60000 字符截断串 + `32 KiB` 随机噪点、未过 `0xB685` 直发 `0xE3BC/0xD20F`、伪造切换票据与**单次票据重放攻击**、未选角直发进图/命中/结算/穿戴、跨账号 `0x80EA/0xF969` 篡改 | 8 类恶意载荷与越权跳转 100% 被 `FrameCodec`、`AccountRegistry`、`GameHandler` 与 `P5DecodeGuard` 拦截拒绝（已修复 `_expect_remote_close` 超时不误判与 4C/4F 断言）；攻击后控制口 `PING` 正常，新会话 `104.67 ms` 正常进服 | `810.93 ms` | **PASS** |

## 四、专项深度抽检附加验证记录（Windows 11）

除总控门禁串联项外，在 Windows 11 宿主额外对服务端专项工具链执行了独立复现验证：
1. **S03 原生二进制协议逆向与模糊测试**：`python server-source/tools/p5_protocol_re_audit.py --self-check` → `SELF_CHECK_OK`（只读核验本机 `JFZR.exe` 与 `allmCommonDLL_NoOpt.dll` 中 12 C2S、14 S2C 与 5 个共享结构 VA）；`python server-source/tools/p5_protocol_fuzzer.py` → 实跑 `58,048` 帧（`56,000` 进程内 + `2,048` 真实 TCP 回环分帧），吞吐 `28,908 frames/s`，`0` 异常、`0` 路由错误。
2. **S04 万名玩家全生命周期蒙特卡洛仿真**：`python server-source/tools/p5_montecarlo_balance.py --players 10000 --seed 20261209` → 耗时 `0.283s`（只读 `jfzr.db?mode=ro`，去除了人为 AP 钳位与虚构 71.23% 洗炼回收，对齐 `NpcStatus.lua` 经验与真实槽位开销），卡死率 `0.00%`、破产率 `0.00%`、毕业率 `100.0%`（Lv.1→75 中位时长 `7.092 h`，全四档 TTK P10–P90 落入 SLA）。
3. **S07 跨仓多段韧性端到端验证**：`python server-source/tools/p5_combat_feel_e2e.py` → 全量构建 + `70` 项 Java 断言 + `32` 职业 `3,130` 动作扫描 `PASS`（Windows 宿主未安装原生 `lua5.1.exe`，工具诚实标注 `lua51_cli_available=false` 并保留 Java 桥接校验，临时构建目录自动清理完毕）。
