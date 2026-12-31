# L025 Expansion Wiring Guide: 迷宫积分饱和累加与空 Buff 池边界守卫

本扩展位于零冲突包 `org.jfzr.expansion.l025.L025MazeMathGuard`，不直接修改核心文件。次日合并接线时按以下单行替换即可完成接入。

## 1. `PartyDungeonSync.java` 积分饱和累加接线

引入：

```java
import org.jfzr.expansion.l025.L025MazeMathGuard;
```

### 1.1 `advanceMazeStage` (`server-source/src/main/java/org/jfzr/party/PartyDungeonSync.java:L376`)

原代码：

```java
int nextPoints = Math.min(rules.maximumPoints(), ms.confirmedPoints + gainedPoints);
```

替换为：

```java
int nextPoints = L025MazeMathGuard.saturatingAddPoints(ms.confirmedPoints, gainedPoints, rules.maximumPoints());
```

### 1.2 `settleMazeRun` (`server-source/src/main/java/org/jfzr/party/PartyDungeonSync.java:L490`)

原代码：

```java
ms.confirmedPoints = Math.min(rules.maximumPoints(), ms.confirmedPoints + clearBonus);
```

替换为：

```java
ms.confirmedPoints = L025MazeMathGuard.saturatingAddPoints(ms.confirmedPoints, clearBonus, rules.maximumPoints());
```

## 2. 空 Buff 池安全抽取接线

### 2.1 调用侧单行替换（推荐，`PartyDungeonSync.java:L386`）

原代码：

```java
List<String> drawnBuffs = collectDrawnBuffs(rules.drawGroup(random));
```

替换为：

```java
List<String> drawnBuffs = collectDrawnBuffs(L025MazeMathGuard.safeDrawGroup(rules, random));
```

### 2.2 规则内部守卫（`server-source/src/main/java/org/jfzr/world/stage/ParallelMazeRules.java:L130`）

若需在 `ParallelMazeRules.drawBuffs` 内部直接兜底，可在 `L130` 顶部条件补充 `buffs.isEmpty()`：

```java
if (buffs.isEmpty() || rank.buffChance() <= 0 || random.nextDouble() >= rank.buffChance()) {
  return List.of();
}
```

## 3. 验证命令

```bash
cd server-source
JAVA_TOOL_OPTIONS=-Xmx2g python3 build.py
javac --release 21 -encoding UTF-8 -cp build/server.jar -d build/test-classes \
  src/test/java/org/jfzr/expansion/L025MazeMathGuardTest.java
java -Xmx256m -cp build/test-classes:build/server.jar org.jfzr.expansion.L025MazeMathGuardTest
```
