# L037 跨模块只读审计发现（Cross-Module Findings）

## 1. 发现摘要

- **位置**: `server-source/src/main/java/org/jfzr/physics/geometry/SahBvh.java:L325-L363`（`SahBvh.SweepSlabs.entryMultiAxis`）
- **引入提交**: `d9c60c5af9da80d3a32b6b551b220a1e9fde5a2c`（`fix(r4-wt-3): resolve post-merge braces, imports, and duplicate symbols`）
- **状态**: 只读发现（本轮严守 Loop L037 独占写锁边界，未修改 `SahBvh.java`、`LegacySweptScene.java`、`Bounds3.java` 或其他锁外文件）
- **现状缺陷分析**:
  - `SahBvh.SweepSlabs.configureSingleAxis()`（`SahBvh.java:L232-L242`）仅在 X/Y/Z 三个速度分量中**恰好有一个非零**时走未受损的 `entrySingleAxis(...)`（`L279-L298`）；所有 2D/3D 多轴位移以及零位移（`delta = Vec.ZERO`）均落入 `entryMultiAxis(...)`（`L325-L363`）。
  - 在 `entryMultiAxis(...)` 中，X 轴（`L329-L343`）与 Y 轴（`L344-L358`）裁剪使用局部变量 `entry` 与 `exit`，**未写入**成员变量 `axisEntry`/`axisExit`；随后 Z 轴调用 `clipAxis(...)`（`L359-L361`），而 `clipAxis`（`L300-L323`）直接读写成员变量 `axisEntry`/`axisExit`，最后 `L362` 返回未同步且未重置的陈旧 `axisEntry`。
  - 结果：在 `>= 16` 静态障碍房间中，`ServerPhysicsWorld`（`L88`）启用 `LegacySweptScene` BVH 后，3D 斜向移动与零位移查询会被错误裁剪或返回无效进入时间，导致直接穿墙且 `blocked()` 误报 `false`（17 障碍对照探针：标量路径拦停于 `z=1.7999m`、`hit=1`、`blocked()=true`；BVH 路径放行至 `z=5.0m`、`hit=-1`、`blocked()=false`）。

## 2. L037 锁内临时止血措施

- **已实施变更**: 在 `server-source/src/main/java/org/jfzr/physics/ServerPhysicsWorld.java` 的 `firstHit(Vec origin, Vec delta)` 中新增私有判定 `isSingleAxis(Vec delta)`，仅在 `indexedSolids != null && isSingleAxis(delta)` 时调用 `indexedSolids.first(origin, delta, HULL)`；对所有多轴位移（2D/3D 斜向）与零位移（`Vec.ZERO`）统一回退至已验证准确的标量权威实现 `SweptColliderCCD.first(origin, delta, HULL, solids)`。
- **性能护栏说明**: 单轴位移继续保留 BVH 宽相加速；多轴位移与零位移检测临时退回 `O(N)` 标量遍历。对于数十至百余静态盒的常规副本房间开销可控，但在超大房间（数千级静态障碍）场景下仍需几何/L038 责任人修复 `SahBvh` 后恢复多轴 BVH 并以 `Phase10GeometryBvhBench` 实测确认性能基线。
- **回滚约束**: 在 `SahBvh.entryMultiAxis` 根治合入前，禁止回滚 `ServerPhysicsWorld.firstHit` 的单轴限制，否则 3D 斜向穿墙漏洞将立即复现。

## 3. 受影响的锁外调用方清单

由于 L037 仅对 `ServerPhysicsWorld` 入口进行了锁内止血，以下直接或间接调用 `SahBvh` / `LegacySweptScene` 的锁外模块在 `SahBvh.entryMultiAxis` 修复前仍受影响：

1. `server-source/src/main/java/org/jfzr/physics/geometry/LegacySweptScene.java` — 直接封装 `SahBvh` 并对外暴露 `first(origin, delta, half, workspace)`。
2. `server-source/src/main/java/org/jfzr/physics/geometry/StaticConvexScene.java` — 直接使用 `SahBvh` 作为凸体宽相索引。
3. `server-source/src/main/java/org/jfzr/forensics/L117ObstaclePenetrationVerifier.java` — 穿墙取证校验器若经由 `LegacySweptScene`/`SahBvh` 执行多轴查询将受影响。
4. `server-source/src/main/java/org/jfzr/redteam/guards/L096_CombatHotpathCacheGuard.java` — 战斗热路径缓存护栏直接复用 `LegacySweptScene` 与线程本地 `SahBvh.Workspace` 执行 `firstHit`。

## 4. 复现方式与恢复多轴 BVH 的前置验收条件

### 4.1 已知外部回归失败复现（归属几何 / L038 责任人）

在 `server-source/` 目录构建 `build/server.jar` 后运行：

```bash
javac --release 21 -encoding UTF-8 -cp build/server.jar -d build/test-classes \
  src/test/java/Phase10GeometryLegacyRegression.java
java -cp build/test-classes:build/server.jar Phase10GeometryLegacyRegression
```

当前预期仍会在场景 0 查询 1 失败（`AssertionError: legacy mismatch: Hit[id=-6, t=0.22762244350414582, normal=Vec[x=1.0, y=0.0, z=0.0]] / null`），该失败直接测试锁外 `LegacySweptScene`/`SahBvh`，不属于 L037 写锁范围。

### 4.2 恢复 `ServerPhysicsWorld` 多轴 BVH 的前置条件

1. 几何 / L038 责任人在 `SahBvh.SweepSlabs.entryMultiAxis`（`SahBvh.java:L325-L363`）中统一 X/Y/Z 轴裁剪状态（统一使用局部变量或每轮显式初始化 `axisEntry = 0; axisExit = limit;` 并全三轴走 `clipAxis`），彻底消除陈旧 `axisEntry` 泄漏。
2. `Phase10GeometryLegacyRegression` 全量通过（退出码 `0`）。
3. `L037WallSlideAndBackoffTest`（含新增的 `>= 16` 障碍 3D 斜向撞墙、3D 拐角与零位移出生嵌入用例）、`PhysicsAuthorityRegressionTest`、`WaterPhysicsBoundaryRegressionTest` 全量通过。
4. 使用 `Phase10GeometryBvhBench` 在大场景下复测宽相性能基线无退化后，方可移除 `ServerPhysicsWorld.firstHit` 中的 `isSingleAxis(delta)` 回退条件。
