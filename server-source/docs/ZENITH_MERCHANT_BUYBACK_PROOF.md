# 商人出售与回购：实例、库存帧和读回比对

这是城镇商人回购，不是分解后的保险箱。用经核实的空玩家静态种子和原版
Resource，在隔离目录执行普通出售、一次回购并重开数据库。合成角色与装备不写入原件；
原版资源目录不变。完整服务器启动缺失 CN 掉落表时，测试与任务回归一样只隔离该启动依赖，
仍调用真实 GameHandler 和原生协议编解码器；不是网络登录或真机验收。

从服务端仓库根运行（均为绝对路径；WORK 在源码、资源、原始种子目录之外）：

```sh
classes="$(mktemp -d "$WORK/sale-classes-XXXXXX")"
proof="$(mktemp -d "$WORK/quest-normal-proof-XXXXXX")"
tests=server-source/src/test/java/org/jfzr/world/quest
cp="$JAR:$PWD/app/lib/*"
javac --release 21 -encoding UTF-8 -cp "$cp" -d "$classes" \
  "$tests/QuestNormalPrerequisiteRegression.java" \
  "$tests/MerchantRepurchaseWireRegression.java"
(cd "$proof" && java -Xms256m -Xmx768m -cp "$classes:$cp" \
  org.jfzr.world.quest.MerchantRepurchaseWireRegression "$EMPTY_STATIC_SEED" "$RESOURCE")
```

用原始村庄数据定位商人。从 0xBE87 出售请求到 0x1561 预览，再以 0xBF00
正常回购，实际提交并发布 0xED8C 库存帧。合成 +13 传奇装备的两个独立状态值和一个
强化加成在数据库持久化，并在编解码中表现为状态字典与强化字典；比较卖前编码、
商人预览、回购库存帧和重开后的原生物品。正向测试不触发重复领取。

回购服务只保留 16 条售出记录。装备的两个词条在这条路径只出现在聚合 Status，原生
IdentifiedOptions 仍是空数组；宝石字段为空，没有伪造镶嵌。DisassemblyJournal 记录
原 UID 核销、材料入账与金币费用，不保存可恢复的完整物品；当前没有可调用分解赎回入口。
这次验证不满足 GV-107 的 64 格、拆后赎回、镶宝和全字节等价要求。

## 字节稳定性

原版生产编码对同一封存测试库在 6 个独立 JVM 中产生 4 种 473 字节串。
属性名称与值相同，变化来自 Status 映射的遍历顺序。库存属性读取保留已经建立的
属性键顺序，商人预览和 ED8C 发送前改写共用该顺序；不改变属性值、金额或协议布局。
回归明确检查预览、恢复库存与重读采用这一顺序；不能将历史预览字节视为新排序格式。
