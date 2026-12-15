# 【模块职责】对实际 PE32 构建产物做只读复核，另用内存头部反例证明错误不能蒙混通过。
# 【上游入口与下游输出】输入原生桥、Launcher、GM 的路径；校验静态导入后输出三个二进制诊断摘要。
# 【线程模型与不变量】只在内存副本中修改版本号和位数；不启动 Windows 进程，不触碰安装路径。
# 【安全修改指南（供人类与轻量 AI 阅读）】工具链升级后运行 python tools/test_zenith_windows.py --bridge ... --launcher ... --gm ...。

import argparse
import json
from pathlib import Path
import struct

from zenith_windows_imports import headers, import_table, inspect, must, unknown


def should_reject(check, *args):
    try:
        check(*args)
    except ValueError:
        return
    raise AssertionError("negative control accepted")


def header_controls(data, managed):
    offset, = struct.unpack_from("<I", data, 60)
    for pos, change in [(4, 0x8664), (24, 0x20b), (64, 6), (72, 6), (224, 1)]:
        changed = bytearray(data)
        struct.pack_into("<H", changed, offset + pos, change)
        should_reject(headers, changed, managed)
    for end in [0, 2, 62, offset + 4, offset + 56]:
        should_reject(headers, data[:end], managed)


def table_controls():
    intro = "file format pei-i386\nThe Import Tables\n"
    should_reject(import_table, intro)
    intro += "DLL Name: KERNEL32.dll\n"
    should_reject(import_table, intro + "00007120   0000   <none>   <none>\n")
    table = import_table(intro + "00007120  <none>  0002  GetTickCount64\n")
    must(unknown(table, False) == ["kernel32.dll!GetTickCount64"], "Vista-only API")
    must(unknown({"other.dll": ["GetTickCount"]}, False), "wrong DLL")
    must(unknown({"kernel32.dll": ["Sleep"]}, True), "native mismatch")
    must(not unknown({"kernel32.dll": ["Sleep"]}, False), "known XP import")


def main():
    parser = argparse.ArgumentParser()
    for name in ("launcher", "gm", "bridge"):
        parser.add_argument("--" + name, type=Path, required=True)
    modules = vars(parser.parse_args())
    receipts = {}
    table_controls()
    for name, path in modules.items():
        managed = name != "bridge"
        receipts[name] = inspect(path, managed)
        header_controls(path.read_bytes(), managed)
    print(json.dumps(receipts, indent=2, sort_keys=True))
    return int(any(r["post_xp_imports"] for r in receipts.values()))


if __name__ == "__main__":
    raise SystemExit(main())
