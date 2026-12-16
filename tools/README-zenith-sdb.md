# 静态 SDB 复查

静态表按 Python 3.11+ 标准库核验。归档流核验另需 Python 的 `zstandard`（实测 0.25.0）。峰值 RSS 仅 Linux 采集，其他平台记为 null。在本地对明确授权的静态素材目录运行；它必须含
`Sdb/` 的 137 个库和并列的 `Preload.db`，不要指向服务端存档目录。
下面的环境变量由操作者设置为有权读取的静态目录，`WORK` 为独立新建输出目录。
不启动服务器，不连接线上库，不会在素材目录落盘。

```sh
cd tools
python3 -B -m unittest test_zenith_sdb_gate.py
python3 -B zenith_sdb_inventory.py --static-root "$STATIC_SDB" --output "$WORK/inventory.json"
for n in 01 02 03; do
  rc=0
  python3 -B zenith_sdb_gate.py --static-root "$STATIC_SDB" \
    --inventory "$WORK/inventory.json" --output "$WORK/run-$n.json" --require-formal || rc=$?
  printf '%s\n' "$rc" >"$WORK/run-$n.exit"
done
python3 -B zenith_sdb_verify_repeats.py "$WORK"
python3 -B zenith_sdb_action_witness.py --static-root "$STATIC_SDB" \
  --xml-root "$STATIC_XML" --output "$WORK/action-witness.json"
```

- 清单锁定本地文件 SHA、长度及列名、声明类型、主键序号，不能用作原归档清单。
- 主工具分别记录 SQLite 完整性、原件 SHA、内存逐值逐存储类型往返、整数槽、真实
  字符键、组合键、未知键、空表和已知键失配。它不重建原文件布局，不验证 XML 往返。
- 只接受直接素材库，最多积攒 4 MiB 编码行；遇到单条超限或未知表形状明确失败。
  额外的 ClassId、NULL 与空字符串保持区别。实际演算含多码位 UTF-16 反例。
- `--require-formal`：容器或已知键出错为 1；已测部分正常而完整门禁未满足为 2。
  本地清单工具不能单独认证压缩包；下面的第二步核对整包。即使归档一致，未知键仍阻止正式通过。
- 交叉见证不以哈希相同作结论：同时检查 DBList.xml 指向的相同动作索引和两表独立解出的
  (ClassId, 首字段)；额外给出 XML 已明确声明所有者别名的交集。无同对者仍未知。
  同对并不证明指令体、事件调用、战斗命中或协议业务。

## 第二步：复核原包，别漏掉 10 个无后缀的 SQLite 文件

先完成上述三轮检查。把 `STATIC_SDB` 设为解包副本的
`kritika_test/resource/Common/Database`，保留上层的物品名文件。原压缩包与工作区分离。
`SOURCE_SHA256` 来自独立的上游原件清单，不能拿刚收到的文件自算摘要充数。

```sh
python3 -B test_zenith_sdb_archive.py
python3 -B zenith_sdb_archive.py --archive "$ARCHIVE" --archive-sha256 "$SOURCE_SHA256" \
  --static-root "$STATIC_SDB" --runs "$WORK" --output "$WORK/archive.json" --require-formal
```

这版原包有 148 个普通文件。138 个扩展名为 .db 的库含 140 表、212,601 行；
另外 5 个 ItemName 与 5 个 ItemDictionary 文件本身也是 SQLite。
后者共 805 表、45,960 行，5 个字典为空。名称表的文本主键和分类编号不会拿去凑 SDBM 分子。
整包按存储类型往返共 258,561 行；这里只核对 SQL 值和列类型，不声称页布局、XML 或业务等价。

## 读懂行级证据

- 先核实身份，再以每个 UTF-16 码元更新 32 位 SDBM，比较 SQLite 有符号整数。
  第一字符串、大端序或忽略 ClassId 都不是通用规则。
  ItemList 用两字节前缀；图鉴键在变长页表之后。不同书可共享第一页。
- 装备品级、部位、类别按指定顺序串接。装备与钓鱼表只对已观察的 ASCII 小写规则记账。
  显式空类别必须含字符串长度及终止符，截断不算空值。难度加人数使用十进制人数。
- ActionCommandList 的 3,023 条逐字段解析和重编码后再验 ClassId 与首字段的组合键。
  每行含两组数组；各组的两种记录分别计数。两组实测 9,712 / 18,230 与 70 / 366，计 28,378 个记录；
  有效载荷合计 3,211,102 字节，其余必须严格为规范零填充。
  验过的是字段与哈希，不是控制意图。另查 ActionList 同主键且同所有者和动作名 2,928 对，
  剩余 95 个没有这种对应关系，不能宣称动作可用或自动生成缺失动作。
- 有明确文本键规则的行 212,392，覆盖 130 张非空表。另有职业数字槽 32 条；
  DropRuleInfos 174 条、IdlePreloadingList 2 条、OverrideCommandList 1 条的业务键来源未证。
  6 张空 SDB 表不能按满覆盖算。已知键错误与未知键分开报告。
- 本地 XML 与静态库不是同一份快照。图鉴 ID、部分活动对象不同；
  不能用 XML 数目强行补齐静态行，也不能把语种版本差异自动写回原件。
