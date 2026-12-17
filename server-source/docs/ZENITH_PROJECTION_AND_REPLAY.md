# 缺行补录与独立复核

## 从哪里开始查

装备界面缺一件物品时，先在隔离副本对照 `ItemInfo.row_id` 和 `item_detail.equip_id`。
只比较最大和最小行号会漏掉中间插入的装备。回归样例的两个端点是 5 和 70，中途新添第 20 行。
启动迁移现在只补齐缺少的投影。不覆盖手改属性，不删除缓存中其他行，也不把同一行的新属性当作缺行。

1. `EquipmentMigration.synchronizeItemDetails` 先检查主键、物品标识、装备部位列。
   没有可靠的列则不导入。用反连接筛出确实缺失的条目，保持调用者的事务边界。
2. `EquipmentActionMigration` 在升级旧槽位表前查实际列名，已存在时不重复改表。
   创建可选性能索引失败时，`GameplayMigration` 留下索引名和 SQLite 错误码，并继续尝试其他表。
   这只对可选索引成立。不能用同样的处理吞掉装备投影的写入失败。
3. `SdbImporter` 释放导入语句时保留最初失败和后续异常。改动连接租期时还要复验
   `ReadLeaseCheck`，检查旧句柄失效、参数清除、写入连接退役和关闭后的句柄数。

## 如何复现

从服务端仓库根目录执行，使用 JDK 21、新编的服务端 JAR 和尚不存在的隔离目录。
下述命令按 Linux 类路径编写；Windows 类路径分隔符是分号。不要给出玩家库路径。

```sh
set -eu
mkdir "$OUT"
mkdir "$OUT/classes" "$OUT/fixture"
CP="$JAR:$PWD/app/lib/*"
TEST=server-source/src/test/java/org/jfzr/data
javac -encoding UTF-8 -cp "$CP" -d "$OUT/classes" \
    "$TEST/ZenithEquipmentProjectionCheck.java" "$TEST/sdb/ZenithSdbLifetimeCheck.java"
CP="$OUT/classes:$CP"
java -ea -cp "$CP" org.jfzr.data.ZenithEquipmentProjectionCheck "$OUT/fixture"
java -ea -cp "$CP" org.jfzr.data.sdb.ZenithSdbLifetimeCheck "$OUT/fixture"
java -ea -cp "$CP" org.jfzr.feature.ReadLeaseCheck "$OUT/fixture/read.db"
```

每轮用新目录。测试有意构造一个无法创建的可选索引：第一次应建成 2 个，修好输入重试后建成 4 个。
SDB 探针应给出 1/1/2/2 条及两个保留下来的关闭异常。不得把诊断样本的失败路径计为线上故障。

## 哪些证据不能互相替代

- `tools/zenith_locale_crosscheck.py` 只接受锁定摘要的静态资源、只读数据库目录及离线候选词典。
  它复核 XML 的语言字段和 SDB 的词条投影。诊断恢复的 XML 另列，字符串出现不等于字段可达，
  查表命中也不能证明屏幕正确显示。具体调用见客户端 `docs/ZENITH_LOCALE_AND_FORGE.md`。
- `ZenithForgeTranscript` 是仅供回放的测试入口，由客户端核验工具按源码摘要单独编译。
  它按批号和种子重算逐次抽取、品质等级及消耗，检查所有者、顺序和结束位置。
  改动测试入口后必须连同客户端固定摘要、负例一起核对，不能只改摘要让旧轨迹通过。
- 迁移探针、回放、开关两种状态的 TCP 旅程是三组不同证据。任何一组都不能代替完整客户端实机验收。
