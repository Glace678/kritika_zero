# 【模块职责】对实际 PE32 构建产物做只读复核，另用内存头部反例证明错误不能蒙混通过。
# 【上游入口与下游输出】输入原生桥、Launcher、GM 的路径；校验静态导入后输出三个二进制诊断摘要。
# 【线程模型与不变量】只在内存副本中修改版本、位数和物理桥符号表；不启动 Windows 进程，不触碰安装路径。
# 【安全修改指南（供人类与轻量 AI 阅读）】工具链升级后运行 python tools/test_zenith_windows.py --bridge ... --launcher ... --gm ...。

import argparse
import json
from pathlib import Path
import struct
import subprocess

from zenith_windows_imports import EXPECTED_EXPORTS, exported_names, headers, import_table, inspect, must, unknown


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


def native_controls(path, receipt):
    data = path.read_bytes()
    offset, = struct.unpack_from("<I", data, 60)
    for pos, change in [(8, 1), (94, 0x100), (94, 0x40)]:
        changed = bytearray(data)
        struct.pack_into("<H", changed, offset + pos, change)
        should_reject(headers, changed, False)
    command = ["i686-w64-mingw32-objdump", "-p", str(path)]
    result = subprocess.run(command, check=True, capture_output=True, timeout=20)
    text = result.stdout.decode("utf-8")
    names = exported_names(text)
    must(names == receipt["native_exports"] and set(names) == EXPECTED_EXPORTS, "unexpected bridge exports")
    must(path.read_bytes() == data, "bridge changed during controls")
    for token in ("kpu_water_region", "kpu_duel_clip", "kpu_rig_create", "kpu_register_v1"):
        must(text.count(token) == 1, "missing test symbol")
        should_reject(exported_names, text.replace(token, "kpu_water_step"))
    name = "kpu_camera_step_ground_domain"
    must(text.count(name) == 1, "missing ground-domain camera entry")
    should_reject(exported_names, text.replace(name, "kpu_camera_step_other_domain"))
    should_reject(exported_names, text.replace("kpu_mesh_part", "kpu_mesh_part@4"))
    should_reject(exported_names, text.replace("Export RVA", "Forwarder RVA", 1))
    should_reject(exported_names, text.split("[Ordinal/Name Pointer]", 1)[0])
    should_reject(exported_names, text + text)


def table_controls():
    intro = "file format pei-i386\nThe Import Tables\n"
    should_reject(import_table, intro)
    intro += "DLL Name: KERNEL32.dll\n"
    should_reject(import_table, intro + "00007120   0000   <none>   <none>\n")
    table = import_table(intro + "00007120  <none>  0002  GetTickCount64\n")
    must(unknown(table, False) == ["kernel32.dll!GetTickCount64"], "Vista-only API")
    must(unknown({"other.dll": ["GetTickCount"]}, False), "wrong DLL")
    must(unknown({"kernel32.dll": ["Sleep"]}, True), "native mismatch")
    must(not unknown({"kernel32.dll": ["Sleep", "CreateSemaphoreW", "TlsFree"]}, False), "known XP imports")
    must(not unknown({"msvcrt.dll": ["_read", "_close", "_write"]}, False), "known XP CRT exports")
    modern = {"kernel32.dll": ["TlsFree", "GetThreadId", "CreateSemaphoreW"]}
    must(unknown(modern, False) == ["kernel32.dll!GetThreadId"], "Vista thread import was accepted")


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
    native_controls(modules["bridge"], receipts["bridge"])
    print(json.dumps(receipts, indent=2, sort_keys=True))
    return int(any(r["post_xp_imports"] for r in receipts.values()))


if __name__ == "__main__":
    raise SystemExit(main())
