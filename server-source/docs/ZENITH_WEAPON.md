# 主武器荣誉段：维护和复验

## 改动点与可见边界

这是对攻击面板的一项可选调整，不改成长表、技能系数、穿戴报文、属性编码或强化的成功概率。
在单机模式和四期平衡档都生效、装备强化系数大于零时，还须给服务端 JVM 设置
`-Djfzr.p14.zenithDamage=true`。取消该开关、关闭单机或该平衡档就回到普通公式。
同一快照的缓存键包含荣誉步数，不能跨开关复用高档结果。

1. 从 `PlayerStatusCalculator` 的装备快照找唯一主武器。没有攻击贡献时不改变面板，
   同一高阶角色出现两个主武器槽时拒绝有歧义的快照。
2. 普通等级照旧。+13、+14、+15 的主武器攻击先按 +12 算一次，其余槽和非攻击词条用各自真实等级。
   含非武器来源的整张攻击表只进入一次 `ZenithWeaponCurve`。不得同时再加旧的三段主武器线性增益。
   兼容旧档 +16 至 +20 时，额外等级仍按普通增量处理，不增加第 4 个荣誉乘区。
3. 每步以当前数值的 102.5% 为目标。若最近整数在 102.2% 到 102.8% 闭区间中，直接写这个整数。
   否则在原生攻击整数通道写向下取整值 A，把剩余部分借现有百分比通道表达：
   `新加成率 = 旧加成率 + (1 + 旧加成率) × (精确攻击 - A) / A`。
   例如 139 增 3 点只有约 2.158%，增 4 点约 2.878%，两者都不合格。整数写 142，旧加成率为零时，
   加成率为 0.475 / 142。这样攻击与加成率的乘积是 142.475，不需要伪造 142.475 点整数攻击。
4. 仅在原生属性边界内补差。达到已有数值上限不能继续突破；固定伤害、等级攻击、
   暴击、技能倍率、敌方减伤和城镇综合战力不是这项百分比承诺的对象。
   不要用整数栏一个数字、带固定附加值的最终伤害或整合战力替代上述乘积。

## 必须独立跑的两层

从服务端仓库根执行。只使用不含账号、角色、物品、技能记录的静态种子，文件名必须是
`static-only.db`。JAR 要与源码同批构建，资源目录只读。所有输出路径必须不存在。

```sh
python3 server-source/tools/zenith_weapon_panel.py --jar "$JAR" --seed "$SEED" \
    --resources "$RESOURCE" --trial 14036 --output "$PANEL"
python3 server-source/tools/zenith_weapon_panel.py --jar "$JAR" --seed "$SEED" \
    --resources "$RESOURCE" --display "$RESULT/display.tsv" --output "$TOWN"
python3 server-source/tools/zenith_weapon_panel.py --jar "$JAR" --seed "$SEED" \
    --resources "$RESOURCE" --display "$RESULT/display.tsv" --legacy --output "$TOWN_LEGACY"
```

- 模板层由 Java 在独立新目录创建副本，核验空种子、级别、角色模板、初始装备、失败保持原实例、
  每级面板、编码往返和关闭开关。每轮 32 × 16 行；96 个上段增量同时保留整数覆盖率与有效覆盖率。
  另用一万组输入与十进制参考逐级对照。直接调用穿戴服务不代表客户端有合法的直接穿戴强化请求。
- 本机环回登录临时角色，进入教学关后回城，卸下武器，以背包请求强化后穿回，
  实读 0x221A 的攻击和加成率，再重登核实。两条路径独立覆盖，没有模拟第 32 个职业的登录解锁。
  `display.tsv` 的来源见 [强化事务和 Lua 对账](ZENITH_FORGE.md)。
- 这些检查并非 Win11 原生客户端画面、流光表现或所有装备组合验收。不得仅凭此标注整柱完成。

## 十万件逐笔回放

在服务器仓库根执行，CLIENT 为同批客户端仓库。严格使用相同的两份源树、服务端构建、Lua 5.1
和编译器版本。优先分批跑，每批 1,000 件。区间是左闭右开；示例只生成第一批。

```sh
python3 "$CLIENT/tools/zenith_forge_campaign.py" --server-repo "$PWD" --server-jar "$JAR" \
    --lua "$LUA51" --output "$CAMPAIGN" --range 0 1
ZENITH_BATCH="$CAMPAIGN/batch-000.zip" ZENITH_BATCH_SHA256="$RECORDED_SHA256" \
    ZENITH_DISPLAY="$RESULT/display.tsv" python3 "$CLIENT/tools/test_zenith_forge_campaign.py" -v
```

从第一批输出日志取得独立保存的摘要。验收时不得用现算的摘要代替预先留存的值。
逐批核对完整的 100 份结果，缺号、哈希不同、种子变化、少最后一步、扣款漂移或最大连败列变化均不得通过。
开始抽样前固定种子窗口，无限次独立几何分布是对照组，不拿模拟的无损结论代替真实服务的物品检查。
最终运行同一命令，以 `--summarize` 替换 `--range 0 1`。没有全部结果时工具不会生成通过报告。
