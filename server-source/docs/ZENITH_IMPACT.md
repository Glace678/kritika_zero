# P14：单机六区结算的启用、验证与边界

默认仍走旧版公式。仅在隔离测试服显式添加 JVM 参数
`-Djfzr.p14.zenithDamage=true`，并保持 `singleplayer.rebalance.enabled` 和
`singleplayer.rebalance.phase4.enabled` 均开启，新建副本时才启用新结算。
撤掉参数并重新启动该测试服即可回退。不要修改正式客户端或真实存档。

## 一次命中经过哪些代码

1. `StageCombatState` 按房间绑定开关，读取已有破韧状态。新分支不再重复乘破韧加成。
2. `DamageFormulaEngine.roll` 只对玩家击中怪物调用 `ZenithImpact`，原有怪物攻击路径不变。
3. `PlayerStatusCalculator.zenithPower` 使用角色现有面板。有独立、正值的物攻和魔攻时，
   主值加副值的 15%；否则沿用已有 AttackPower。先乘百分比，再加阶位和固定附加。
4. 有效攻击、技能倍率、护甲、暴击、元素、战术分别可查。守势和减伤在乘积后应用，
   最后向下取整；非有限或超出双精度整数范围的结果不入账。
5. 穿透半效值暂取施招等级对应的原表 RequiredArmorList（总纲未给独立的半效表）。
   没有 PenetrationRating 时按无穿透计算。不能仅因技能或职业名称推断浮空、反击等状态。

## 复跑

使用 JDK 21、Python 3.11+、原版 Lua 5.1 和本次完整服务端构建的 JAR。
环境变量均为本地绝对路径：SERVER 与 CLIENT 指向两份代码根目录，RESOURCE 是原版
Resource 目录，LUA 是 Lua 5.1 可执行文件，OUT 指向两个仓库外的空白工作目录。
CATALOG 仅用只读静态投影，CATALOG_SHA256 必须来自已核实的静态数据清单。

```sh
python3 -B "$CLIENT/tools/verify-overlay-parity.py" --self-test
python3 -B "$CLIENT/tools/verify-overlay-parity.py" --zenith-impact \
  --server-repo "$SERVER" --server-jar "$JAR" --resource-root "$RESOURCE" \
  --lua "$LUA" --output "$OUT/impact"
python3 -B "$SERVER/server-source/tools/zenith_shop_network.py" \
  --catalogue "$CATALOG" --sha256 "$CATALOG_SHA256" --jar "$JAR" \
  --lib "$SERVER/app/lib" --output "$OUT/stock"
```

战斗检查独立运行三组各一万种子，记录输入、Java 与 Lua 输出、各因子最大误差及文件摘要。
每组覆盖 1–70 级和 64 个布尔组合。两端分别对照 Python 独立计算，再直接比较；
每个浮点指标误差必须小于 1e-9，整数伤害及暴击标志必须完全相同。

固定商店检查按供货行、堆叠数量和可售标志构造直接金币往返价格图。
不把没有价格、不可出售、非金币、合成或分解记录当作零成本边。
此项不覆盖制作、分解和跨玩家市场组成的长链。

## 尚未证明

`ZenithImpact.lua` 是显式运行的数学对照模块，未修改原版脚本，也不意味着原生客户端已接线。
离线向量不能证明真实面板生产了全部可选分量、每个职业均可触发全部战斗状态、
18 属性链完整、所有经济路径闭环，或任何整体验收门禁通过。
