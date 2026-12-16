# 练习手柄：从当前静态定义生成职业目录

这是一个离线测试导出器，不监听服务或读取角色。它不是角色可学、已学习或准许施放技能的凭证。

## 从源构建

在服务端仓库根执行，要求 JDK 21、Python 3.10+。下例是 Linux；Windows 上 Java
classpath 分隔符应为分号。先把 `RESOURCE` 指向只读的静态 Resource 目录；`STATIC`
必须是独立制作、无玩家数据、没有 WAL/SHM/journal 的静态快照。不要拿在线库或原始存档代替它。

```sh
set -eu
umask 077
: "${RESOURCE:?specify static Resource root}"
: "${STATIC:?specify static-only snapshot}"
work=$(mktemp -d ./pad-catalog.XXXXXXXX)
mkdir "$work/classes"
(cd server-source && python3 -B build.py)
cp="server-source/build/server.jar:app/lib/*"
javac -encoding UTF-8 -cp "$cp" -d "$work/classes" tools/zenith_pad/*.java
java -cp "$work/classes:$cp" org.jfzr.combat.PracticePadCatalogTest
python3 -B tools/test_zenith_pad_catalog_evidence.py
java -cp "$work/classes:$cp" org.jfzr.combat.PracticePadCatalog "$RESOURCE" > "$work/catalog.json"
python3 -B tools/zenith_pad_catalog_evidence.py --static "$STATIC" --catalog "$work/catalog.json"
sha256sum "$work/catalog.json"
```

确认最后的 JSON 中 `matches` 为真，才能把刚才生成的目录与独立保存的 SHA-256 交给客户端
`cross_platform_runtimes/linux/PRACTICE.md`。不要传输数据库。静态源变化时要从两端重新核验，
不能把随意改过的文件和它自己的哈希当作新基线。

## 为什么要从两侧计算

* Java 从 Class/Skill XML 取 32 个职业和 `SkillCast.load` 可解析的 ACTIVE 攻击。
  类型必须精确匹配单一归属或允许职业列表。不吞未知表、相互冲突的声明、重复或碰撞的活动技能键。
  目录顺序先按职业数值，再按标识的 Java 字符串顺序。输出完整 32 位无符号标识，不采用旧的短键。
* Python 只允许读取 ClassInfo、Skill、class_skill 三张静态表中的白名单列；
  分别重建数值合法性、按 UTF-16 代码单元算键、校验职业关系和顺序。跨表多余/缺失、顺序颠倒、
  截短、布尔冒充整数、未知元数据均不能当作一致。
* 数据集版本会改变技能与页数；不能在代码里填上某次实测的数量。未能找到原始定义、某职业缺项、
  或独立检查未过时先看 `differences` 与关系计数，不要用其他职业的数据补齐。

## 逐帧对账

在客户端仓库按配套说明录制虚拟手柄轨迹，使用这里的服务端构建产物作离线练习裁判。
练习层只有通用动作位，比较的是输入映射、拒绝空位、每帧规范化状态和结束帧，不是在线协议或技能伤害。
`formal_acceptance` 固定为 false；无论静态目录支持多少职业都不能据此报告实机达标。
