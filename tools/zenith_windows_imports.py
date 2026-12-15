# 【模块职责】只读复核启动器、GM 和原生扩展的 PE32 头及 XP 静态导入白名单。
# 【上游入口与下游输出】门禁传入编译产物；同时读取二进制字段和 i686 objdump 导入表，返回每个名称及拒绝原因。
# 【线程模型与不变量】不运行被测文件；未知、序号、延迟导入一律拒绝，静态检查不能替代 Windows 实机。
# 【安全修改指南（供人类与轻量 AI 阅读）】加 API 前核对目标系统的 SDK，再把调用和反例一起加入 test_zenith_windows.py。

import hashlib
import re
import struct
import subprocess


KERNEL32 = """
CloseHandle CreateEventA CreateSemaphoreA DeleteCriticalSection DuplicateHandle EnterCriticalSection
FormatMessageA FreeLibrary GetCurrentProcess GetCurrentProcessId GetCurrentThread GetCurrentThreadId
GetHandleInformation GetLastError GetModuleHandleA GetModuleHandleW GetProcAddress GetProcessAffinityMask
GetSystemTimeAsFileTime GetThreadContext GetThreadPriority GetTickCount InitializeCriticalSection
IsDBCSLeadByteEx IsDebuggerPresent LeaveCriticalSection LoadLibraryA LoadLibraryW LocalFree
MultiByteToWideChar OpenProcess OutputDebugStringA QueryPerformanceCounter QueryPerformanceFrequency
RaiseException ReleaseSemaphore ResetEvent ResumeThread SetEvent SetLastError SetProcessAffinityMask
SetThreadContext SetThreadPriority Sleep SuspendThread TlsAlloc TlsGetValue TlsSetValue
TryEnterCriticalSection VirtualProtect VirtualQuery WaitForMultipleObjects WaitForSingleObject
WideCharToMultiByte
"""
MSVCRT = """
__mb_cur_max __setusermatherr _amsg_exit _beginthreadex _endthreadex _errno _hypot _initterm _iob
_lock _setjmp3 _unlock _vsnprintf abort atoi calloc exit fprintf fputc fputs free fwrite getenv ldexp
localeconv longjmp malloc memchr memcmp memcpy memmove memset printf realloc setlocale strchr strcmp
strerror strlen strncmp strtoul tan vfprintf wcslen _strdup _read
"""
REVIEWED = {
    "kernel32.dll": frozenset(KERNEL32.split()),
    "msvcrt.dll": frozenset(MSVCRT.split()),
    "mscoree.dll": frozenset(["_CorExeMain"]),
}


def must(condition, reason):
    if not condition:
        raise ValueError(reason)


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
    return dict(system=system, subsystem=target, x86=True)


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
    modules = import_table(runs.stdout.decode("utf-8"))
    must(image == binary.read_bytes(), "binary changed during inspection")
    result["sha256"] = hashlib.sha256(image).hexdigest()
    result["post_xp_imports"] = unknown(modules, managed)
    result["static_imports"] = modules
    return result
