# 独立任务前置拓扑快照

它是离线排查入口，不是任务导入或授奖的授权来源。XML 与 QuestList 在同一版本号下仍可能不一致。
用同轮源码编译的服务端 JAR，指定原 Resource、原静态 Sdb，以及来自独立清单的三份 SHA-256：

```sh
umask 077
java -cp 'server.jar:app/lib/*' org.jfzr.world.quest.QuestCatalogInspector \
  export-topology "$RESOURCE" "$STATIC_SDB" "$QUEST_SHA" "$DIALOG_SHA" "$MISSION_SHA" "$WORK/quest.sqlite"
java -cp 'server.jar:app/lib/*' org.jfzr.world.quest.QuestCatalogInspector \
  query-topology "$WORK/quest.sqlite" 'Ep02Stage01_003_MONK_Uh'
```

导出目标必须是原件目录之外的全新文件，已存在时拒绝覆盖。查询只读打开生成的文件，
不必访问原件；先确认应用和格式版本。Windows 请将类路径分隔符改为分号。
这是静态派生数据，库文件留在私有隔离区，不随公开仓库分发。

- `source_file`：源文件名称与 SHA-256。
- `quest`：XML/SDB 是否收录、XML 图结构是否可达、仅在双来源都有时提供前置集合是否一致。
  二进制级别仅供诊断，结构可达不代表真实角色可接取。
- `requirement`：存储两方 AND/OR 关系；XML 为规范化集合，二进制顺序保持原样。
  指向缺失任务的边保留，不自行补任务或条件。

此入口不复制奖励值、完成条件、场景对白或角色数据，不替换游戏启用规则。
用 `QuestTopologyStoreRegression` 在另一 JVM 按相同五个源参数和生成文件路径逐行核验。
不将此结果计作 QuestList 正式全字段入库、全任务可通关或该圣柱验收通过。
