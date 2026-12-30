# L018 人工合并挂载说明（总路由 2 行注册片段）

本模块遵循 200 路零冲突写锁规范，未修改任何存量共享 `.java` 文件。次日人工合并时，只需在服务端启动与清扇区影片查询处挂载以下 2 行代码：

```java
// 1. 服务端启动（Bootstrap / GameContext 初始化阶段）：强制装配 XML/SDB 双源并记录 Difference 审计摘要
org.jfzr.expansion.l018.L018CinematicVariantDispatcher.installShared(org.jfzr.expansion.l018.L018CinematicVariantDispatcher.load(gameContext.database(), xmlRoot, sdbDir));

// 2. 清扇区影片路径查询（QuestSceneSync.moviePathForSectorClear）：复用已校验共享缓存，拒绝未核验剧本
return org.jfzr.expansion.l018.L018CinematicVariantDispatcher.moviePathForSectorClear(gameContext, characterId, stageId, sectorId, difficulty);
```

## 行为契约

- 启动阶段通过 `QuestCinematics.xml(xmlRoot)`、`QuestCinematics.binary(sdbDir)` 与 `QuestCinematics.compare(xml, binary)` 完成双源一致性核对并输出 `Difference` 审计日志。
- 运行时 `resolve(...)` 与 `moviePathForSectorClear(...)` 严格要求 `QuestSceneIndex.status(xmlLines, binaryLines) == Status.MATCHED`，绝不因 `null` 短路放行未核验剧本。
- 变体解析严格遵循三级优先级：`进阶转职 classCode` → `基础职业 baseClassCode`（支持显式传入或从 `ClassInfo.ActionListId` 自动查询）→ `Line` 默认台词/肖像/语音/说话人/气泡/动画。
