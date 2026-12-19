# 【模块职责】只读复核启动器、GM 和原生扩展的 PE32 头及 XP 静态导入白名单与原生导出契约。
# 【上游入口与下游输出】门禁传入编译产物；同时读取二进制字段和 i686 objdump 导入表，返回每个名称及拒绝原因。
# 【线程模型与不变量】不运行被测文件；未知、序号、延迟导入一律拒绝，静态检查不能替代 Windows 实机。
# 【安全修改指南（供人类与轻量 AI 阅读）】加 API 前核对目标系统的 SDK，导出变更对齐 zenith_bridge.def 与独立测试。

import hashlib
import re
import struct
import subprocess


# Both CreateSemaphoreW and TlsFree are documented for desktop Windows XP:
# https://learn.microsoft.com/windows/win32/api/synchapi/nf-synchapi-createsemaphorew
# https://learn.microsoft.com/windows/win32/api/processthreadsapi/nf-processthreadsapi-tlsfree
KERNEL32 = """
CloseHandle CreateEventA CreateSemaphoreA CreateSemaphoreW DeleteCriticalSection DuplicateHandle EnterCriticalSection
FormatMessageA FreeLibrary GetCurrentProcess GetCurrentProcessId GetCurrentThread GetCurrentThreadId
GetHandleInformation GetLastError GetModuleHandleA GetModuleHandleW GetProcAddress GetProcessAffinityMask
GetSystemTimeAsFileTime GetThreadContext GetThreadPriority GetTickCount InitializeCriticalSection
IsDBCSLeadByteEx IsDebuggerPresent LeaveCriticalSection LoadLibraryA LoadLibraryW LocalFree
MultiByteToWideChar OpenProcess OutputDebugStringA QueryPerformanceCounter QueryPerformanceFrequency
RaiseException ReleaseSemaphore ResetEvent ResumeThread SetEvent SetLastError SetProcessAffinityMask
SetThreadContext SetThreadPriority Sleep SuspendThread TlsAlloc TlsFree TlsGetValue TlsSetValue
TryEnterCriticalSection VirtualProtect VirtualQuery WaitForMultipleObjects WaitForSingleObject
WideCharToMultiByte
"""
# Exact XP SP3 system CRT exports are in this firsthand export-table capture:
# https://xpdll.nirsoft.net/msvcrt_dll.html (_close, _write; 7.0.2600.5512)
MSVCRT = """
__mb_cur_max __setusermatherr _amsg_exit _beginthreadex _endthreadex _errno _hypot _initterm _iob
_lock _setjmp3 _unlock _vsnprintf abort atoi calloc exit fprintf fputc fputs free fwrite getenv ldexp
localeconv longjmp malloc memchr memcmp memcpy memmove memset printf realloc setlocale strchr strcmp
strerror strlen strncmp strtoul tan vfprintf wcslen _strdup _read _close _write
"""
REVIEWED = {
    "kernel32.dll": frozenset(KERNEL32.split()),
    "msvcrt.dll": frozenset(MSVCRT.split()),
    "mscoree.dll": frozenset(["_CorExeMain"]),
}


# This is the server release contract, not a list inferred from the candidate DLL.
EXPECTED_EXPORTS = frozenset("""
kpu_register_v1 kpu_contact_step kpu_rotation_step kpu_water_step kpu_water_region
kpu_water_stride kpu_water_lanes kpu_duel_backends kpu_duel_create kpu_duel_step
kpu_duel_correct kpu_duel_history kpu_duel_release kpu_mesh_slice kpu_mesh_part
kpu_mesh_release kpu_blend kpu_ribbon kpu_camera_spring kpu_ribbon_keys kpu_hull_sweep
kpu_camera_create kpu_camera_cast kpu_camera_step kpu_camera_release kpu_camera_noise
kpu_camera_shot kpu_camera_sample kpu_camera_cut kpu_hud_relax kpu_hud_atlas kpu_hud_batch
kpu_fabric_create kpu_fabric_due kpu_fabric_advance kpu_fabric_read kpu_fabric_release
kpu_duel_record_bytes kpu_duel_record kpu_duel_clip kpu_duel_play
kpu_rig_create kpu_rig_step kpu_rig_release kpu_camera_step_ground_domain
""".split())


def must(condition, reason):
    if not condition:
        raise ValueError(reason)


def bridge_options(image, start):
    timestamp, = struct.unpack_from("<I", image, start - 16)
    options, = struct.unpack_from("<H", image, start + 70)
    must(timestamp == 0, "native build must omit its wall clock timestamp")
    must(options & 0x40, "missing DYNAMIC_BASE")
    must(options & 0x100, "missing NX_COMPAT")
    return dict(timestamp=timestamp, dynamic_base=True, nx_compat=True)


def export_counts(section):
    names = r"^\s*\[Name Pointer/Ordinal\] Table\s+([a-fA-F0-9]+)\s*$"
    entries = r"^\s*Export Address Table\s+([a-fA-F0-9]+)\s*$"
    prefix = section.split("Table Addresses", 1)[0]
    for pattern in (names, entries):
        matches = re.findall(pattern, prefix, re.MULTILINE)
        must(len(matches) == 1, "missing or ambiguous export count")
        must(int(matches[0], 16) == len(EXPECTED_EXPORTS), "unexpected export count")


def ordinal_rows(section):
    # GNU binutils includes an absolute ordinal and hint on newer toolchains.
    rows = {}
    for line in section.splitlines():
        if not line.strip().startswith("["):
            continue
        index = re.fullmatch(r"\s*\[\s*(\d+)\]\s+(?:\+base\[\s*(\d+)\]\s+)?(.+)", line)
        must(index is not None, "unknown ordinal listing")
        relative, absolute, content = index.groups()
        slot = int(relative)
        must(absolute is None or int(absolute) == slot + 1, "inconsistent ordinal")
        must(slot not in rows, "repeated export slot")
        rows[slot] = content.strip()
    must(set(rows) == set(range(len(EXPECTED_EXPORTS))), "incomplete ordinal table")
    return rows


def exported_names(text):
    must(text.count("The Export Tables") == 1, "missing or ambiguous export table")
    section = text.split("The Export Tables", 1)[1]
    export_counts(section)
    marker = "Export Address Table -- Ordinal Base 1"
    body = section.split(marker, 1)
    must(len(body) == 2, "missing export address table")
    sections = body[1].split("[Ordinal/Name Pointer] Table", 1)
    must(len(sections) == 2, "missing export names")
    for address in ordinal_rows(sections[0]).values():
        symbol = re.fullmatch(r"([a-fA-F0-9]+)\s+Export RVA", address)
        must(symbol is not None and int(symbol[1], 16) > 0, "invalid local entry")
    names = []
    for row in ordinal_rows(sections[1].split("\n\n", 1)[0]).values():
        label = re.fullmatch(r"(?:[a-fA-F0-9]{4}\s+)?(kpu_\w+)", row)
        must(label is not None, "unknown export row")
        names.append(label[1])
    must(set(names) == EXPECTED_EXPORTS, "native ABI surface changed")
    return sorted(names)


def headers(image, managed):
    must(image[:2] == b"MZ" and len(image) >= 64, "missing executable header")
    offset, = struct.unpack_from("<I", image, 60)
    start = offset + 24
    must(64 <= offset and start + 224 <= len(image), "short PE header")
    must(image[offset:offset + 4] == b"PE\0\0", "PE signature")
    machine, = struct.unpack_from("<H", image, offset + 4)
    size, flags = struct.unpack_from("<HH", image, offset + 20)
    must(size >= 224 and start + size <= len(image), "optional header")
    must(bool(flags & 0x2000) != managed, "wrong module type")
    magic, = struct.unpack_from("<H", image, start)
    must(machine == 0x14c and magic == 0x10b, "requires PE32 x86")
    system = struct.unpack_from("<HH", image, start + 40)
    target = struct.unpack_from("<HH", image, start + 48)
    must((4, 0) <= system <= (5, 1) and (4, 0) <= target <= (5, 1), "version")
    if managed:
        must(system == target == (4, 0), "launcher and GM must use version 4.0")
    count, = struct.unpack_from("<I", image, start + 92)
    must(count == 16 and size >= 96 + 8 * count, "directories")
    delays = struct.unpack_from("<II", image, start + 96 + 13 * 8)
    must(delays == (0, 0), "unexpected delay imports")
    clr = struct.unpack_from("<II", image, start + 96 + 14 * 8)
    must((clr[0] > 0 and clr[1] >= 72) == managed, "CLR mismatch")
    result = dict(system=system, subsystem=target, x86=True)
    if not managed:
        result["native_options"] = bridge_options(image, start)
    return result


def import_table(text):
    must("file format pei-i386" in text, "wrong architecture")
    start = text.index("The Import Tables")
    area = text[start:].split("The Export Tables", 1)[0]
    modules = {}
    current = None
    for line in area.splitlines():
        name = re.fullmatch(r"\s*DLL Name:\s*(\S+)\s*", line)
        if name:
            current = name.group(1).lower()
            must(current not in modules, "duplicate import descriptor")
            modules[current] = []
            continue
        cells = line.split()
        if current is None or not cells or not re.fullmatch("[a-fA-F0-9]{8}", cells[0]):
            continue
        if len(cells) == 6 and all(re.fullmatch("[a-fA-F0-9]{8}", value) for value in cells):
            current = None
            continue
        must(len(cells) == 4 and cells[1] == "<none>", "unresolved or ordinal import")
        modules[current].append(cells[3])
    must(modules and all(modules.values()), "missing static import table")
    return modules


def unknown(modules, managed):
    accepted = {"mscoree.dll"} if managed else {"kernel32.dll", "msvcrt.dll"}
    rejected = []
    for name, imports in modules.items():
        for symbol in imports:
            if name not in accepted or symbol not in REVIEWED[name]:
                rejected.append(name + "!" + symbol)
    return sorted(rejected)


def inspect(binary, managed, objdump="i686-w64-mingw32-objdump"):
    image = binary.read_bytes()
    result = headers(image, managed)
    args = [objdump, "-p", str(binary)]
    runs = subprocess.run(args, check=True, capture_output=True, timeout=20)
    listing = runs.stdout.decode("utf-8")
    modules = import_table(listing)
    if not managed:
        result["native_exports"] = exported_names(listing)
    must(image == binary.read_bytes(), "binary changed during inspection")
    result["sha256"] = hashlib.sha256(image).hexdigest()
    result["post_xp_imports"] = unknown(modules, managed)
    result["static_imports"] = modules
    return result
