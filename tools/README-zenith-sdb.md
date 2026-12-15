# 静态 SDB 复查

只用 Python 3.11+ 标准库。峰值 RSS 仅 Linux 采集，其他平台记为 null。在本地对明确授权的静态素材目录运行；它必须含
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
  字符键、组合键候选、未知键、空表和已知键失配。它不重建原文件布局，不验证 XML 往返。
- 只接受直接素材库，最多积攒 4 MiB 编码行；遇到单条超限或未知表形状明确失败。
  额外的 ClassId、NULL 与空字符串保持区别。实际演算含多码位 UTF-16 反例。
- `--require-formal`：容器或已知键出错为 1；已测部分正常而完整门禁未满足为 2。
  当前候选不能出正式通过，未供应权威原归档成员清单及完整业务键合同。
- 交叉见证不以哈希相同作结论：同时检查 DBList.xml 指向的相同动作索引和两表独立解出的
  (ClassId, 首字段)；额外给出 XML 已明确声明所有者别名的交集。无同对者仍未知。
  同对并不证明指令体、事件调用、战斗命中或协议业务。
