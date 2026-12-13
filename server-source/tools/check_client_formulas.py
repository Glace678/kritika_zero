"""Compare independently authored client Lua files with live Java balance functions.

The Python backend is a small, fail-closed interpreter for the dialect used by
the two overlay files, not a general Lua VM. It has no Python eval, file or
network functions. Unknown syntax produces a source-located error.
"""

import argparse
import ast
import ctypes as C
import ctypes.util
import hashlib
import math
import operator
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from collections import ChainMap
from gameplay_e2e import ROOT, find_java

FILES = ("Enhance.lua", "GetPrice.lua")
GRADES = (
    "LOW",
    "MIDDLE",
    "HIGH",
    "RARE",
    "RARE1",
    "RARE2",
    "RARE3",
    "LEGENDARY",
    "MYTH",
    "HEAVEN",
    "HiGH",
    "Low",
)
CATEGORIES = ("COMMON", "CONSUME", "MATERIAL", "EQUIPMENT", "WEAPON", "ARMOR", "ACCESSORY", "UNKNOWN")
VECTOR_COUNT = 17781

_TOKEN = re.compile(
    r"""--[^\n]*|\s+|[A-Za-z_]\w*|\d+(?:\.\d+)?"""
    r"""|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'"""
    r"""|~=|==|<=|>=|//|[+\-*/%^=,;:()[\]{}.<>]""",
    re.ASCII,
)
_ID = re.compile(r"[A-Za-z_]\w*\Z", re.ASCII)
_BINARY = {
    "or": 1,
    "and": 2,
    "==": 3,
    "~=": 3,
    "<": 3,
    "<=": 3,
    ">": 3,
    ">=": 3,
    "+": 4,
    "-": 4,
    "*": 5,
    "/": 5,
    "//": 5,
    "%": 5,
    "^": 7,
}


class FormulaSyntaxError(ValueError):
    pass


class Parser:
    def __init__(self, text, name):
        self.name, self.text = name, text
        self.tokens = []
        pos = 0
        while pos < len(text):
            m = _TOKEN.match(text, pos)
            if not m:
                raise FormulaSyntaxError(
                    f"{name}:{text.count(chr(10), 0, pos) + 1}: unexpected character"
                )
            token = m.group()
            if not token.isspace() and not token.startswith("--"):
                self.tokens.append((token, pos))
            pos = m.end()
        self.tokens.append(("<eof>", len(text)))
        self.at = 0

    @property
    def token(self):
        return self.tokens[self.at][0]

    def fail(self, message):
        line = self.text.count("\n", 0, self.tokens[self.at][1]) + 1
        raise FormulaSyntaxError(f"{self.name}:{line}: {message}; got {self.token!r}")

    def take(self, expected=None):
        t = self.token
        if expected is not None and expected != t:
            self.fail(f"expected {expected!r}")
        if t == "<eof>":
            self.fail("unexpected end of input")
        self.at += 1
        return t

    def accept(self, token):
        if self.token != token:
            return False
        self.take()
        return True

    def identifier(self):
        if not _ID.fullmatch(self.token) or self.token in (
            "and",
            "or",
            "not",
            "local",
            "function",
            "return",
            "end",
            "true",
            "false",
            "nil",
        ):
            self.fail("expected identifier")
        return self.take()

    def arguments(self, parse):
        self.take("(")
        args = []
        if self.token != ")":
            args.append(parse())
            while self.accept(","):
                args.append(parse())
        self.take(")")
        return tuple(args)

    def table_literal(self):
        pairs = []
        while self.token != "}":
            key = self.identifier()
            self.take("=")
            pairs.append((key, self.expression()))
            if not (self.accept(",") or self.accept(";")):
                break
        self.take("}")
        return ("table", tuple(pairs))

    def primary(self):
        token = self.token
        if token in ("not", "-", "+"):
            self.take()
            return ("unary", token, self.expression(6))
        if self.accept("("):
            node = self.expression()
            self.take(")")
            return node
        if self.accept("{"):
            return self.table_literal()
        if token in ("true", "false", "nil"):
            self.take()
            return ("value", {"true": True, "false": False, "nil": None}[token])
        if token[0].isdigit():
            self.take()
            return ("value", float(token) if "." in token else int(token))
        if token[0] in "\"'":
            self.take()
            return ("value", ast.literal_eval(token))
        return ("var", self.identifier())

    def expression(self, prec=0):
        node = self.primary()
        while True:
            suffix = self.postfix(node)
            if suffix is not None:
                node = suffix
                continue
            power = _BINARY.get(self.token, -1)
            if power < prec:
                return node
            operation = self.take()
            threshold = power + (0 if operation == "^" else 1)
            node = ("binary", operation, node, self.expression(threshold))

    def postfix(self, node):
        if self.accept("."):
            return ("index", node, ("value", self.identifier()))
        if self.accept("["):
            index = self.expression()
            self.take("]")
            return ("index", node, index)
        if self.accept(":"):
            return ("method", node, self.identifier(), self.arguments(self.expression))
        if self.token == "(":
            return ("call", node, self.arguments(self.expression))
        return None

    def statement(self, terminator):
        local = self.accept("local")
        if self.accept("function"):
            name = self.identifier()
            arguments = self.arguments(self.identifier)
            inner = self.statements("end")
            self.take("end")
            return ("function", local, name, arguments, inner)
        if local:
            name = self.identifier()
            self.take("=")
            return ("let", name, self.expression())
        if self.accept("return"):
            value = self.expression()
            self.accept(";")
            if self.token != terminator:
                self.fail("unexpected statement after return")
            return ("return", value)
        self.fail("unsupported statement")

    def statements(self, terminator="<eof>"):
        body = []
        while self.token != terminator:
            if not self.accept(";"):
                body.append(self.statement(terminator))
        return tuple(body)


def truth(value):
    return value is not None and value is not False


def number(value):
    if value is None or isinstance(value, bool):
        return None
    try:
        if isinstance(value, str) and any((c in value.lower() for c in ".e")):
            return float(value)
        else:
            if isinstance(value, str):
                return int(value)
            else:
                return value
    except ValueError:
        return None


def tostring(value):
    if value is None:
        return "nil"
    if value is True:
        return "true"
    if value is False:
        return "false"
    return str(value)


_OP = {
    "+": operator.add,
    "-": operator.sub,
    "*": operator.mul,
    "/": operator.truediv,
    "//": operator.floordiv,
    "^": operator.pow,
    "%": operator.mod,
    "<": operator.lt,
    ">": operator.gt,
    "<=": operator.le,
    ">=": operator.ge,
    "==": operator.eq,
    "~=": operator.ne,
}


class MiniLua:
    def __init__(self, sources):
        self.globals = {
            "math": {"max": max, "min": min, "floor": math.floor},
            "string": {"upper": str.upper},
            "tonumber": number,
            "tostring": tostring,
        }
        self.depth = 0
        for name, text in sources:
            self.block(Parser(text, name).statements(), ChainMap({}, self.globals))

    def expr(self, n, env):
        op = n[0]
        if op == "value":
            return n[1]
        if op == "var":
            return env.get(n[1])
        if op == "table":
            return {k: self.expr(v, env) for k, v in n[1]}
        if op == "index":
            return self.expr(n[1], env).get(self.expr(n[2], env))
        if op in ("call", "method"):
            obj = self.expr(n[1], env)
            f = obj if op == "call" else obj[n[2]]
            args = [self.expr(v, env) for v in n[-1]]
            if not callable(f):
                raise ValueError("Formula attempted to call a non-function")
            return f(*args) if op == "call" else f(obj, *args)
        if op == "unary":
            v = self.expr(n[2], env)
            if n[1] == "not":
                return not truth(v)
            else:
                if n[1] == "-":
                    return -v
                else:
                    return +v
        l = self.expr(n[2], env)
        if n[1] == "or":
            return l if truth(l) else self.expr(n[3], env)
        if n[1] == "and":
            return self.expr(n[3], env) if truth(l) else l
        return _OP[n[1]](l, self.expr(n[3], env))

    def closure(self, params, body, lexical):
        def run(*args):
            if self.depth >= 64:
                raise ValueError("Local formula recursion limit")
            self.depth += 1
            try:
                return self.block(
                    body,
                    lexical.new_child(
                        {p: args[i] if i < len(args) else None for i, p in enumerate(params)}
                    ),
                )
            finally:
                self.depth -= 1

        return run

    def block(self, body, env):
        for s in body:
            if s[0] == "let":
                env.maps[0][s[1]] = self.expr(s[2], env)
            elif s[0] == "function":
                (_, local, name, params, sub) = s
                (env.maps[0] if local else self.globals)[name] = self.closure(params, sub, env)
            elif s[0] == "return":
                return self.expr(s[1], env)


def python_vectors(sources):
    funcs = MiniLua(sources).globals

    def values():
        for lv in range(1, 151):
            for e in range(21):
                yield funcs["GetEnhanceFee"]({"GetLevel": lambda _: lv, "GetEnhanceLevel": lambda _: e})
        for miss in range(11):
            for e in range(21):
                yield funcs["SoloEnhanceChanceBasisPoints"](e, miss)
        for lv in range(1, 151):
            for g in GRADES:
                for c in CATEGORIES:
                    yield funcs["GetSellPrice"](lv, g, c)

    return "".join(f"{x}\n" for x in values()).encode("ascii")


def native_lib():
    candidates = [ctypes.util.find_library("lua5.4"), ctypes.util.find_library("lua54")]
    if os.name == "nt":
        candidates += ["lua54.dll", "lua5.4.dll"]
    else:
        if sys.platform == "darwin":
            candidates += ["liblua5.4.dylib", "liblua.5.4.dylib"]
        else:
            candidates += ["liblua5.4.so.0", "liblua5.4.so"]
    for path in dict.fromkeys(filter(None, candidates)):
        try:
            lib = C.CDLL(path)
            version = lib.lua_version
            version.restype = C.c_double
            version.argtypes = [C.c_void_p]
            if version(None) == 504.0:
                return lib
        except (OSError, AttributeError):
            continue
    return None


def native_vectors(lib, sources):
    ptr = C.c_void_p

    def sig(name, result, *args):
        f = getattr(lib, name)
        f.restype = result
        f.argtypes = list(args)
        return f

    new = sig("luaL_newstate", ptr)
    openlibs = sig("luaL_openlibs", None, ptr)
    close = sig("lua_close", None, ptr)
    load = sig("luaL_loadbufferx", C.c_int, ptr, C.c_char_p, C.c_size_t, C.c_char_p, C.c_char_p)
    call = sig("lua_pcallk", C.c_int, ptr, C.c_int, C.c_int, C.c_int, C.c_ssize_t, ptr)
    tostr = sig("lua_tolstring", ptr, ptr, C.c_int, C.POINTER(C.c_size_t))
    # Separate chunks preserve each file's Lua-local scope and shared globals.
    vectors = """local out={}
for lv=1,150 do for e=0,20 do out[#out+1]=GetEnhanceFee({GetLevel=function()return lv end,GetEnhanceLevel=function()return e end}) end end
for miss=0,10 do for e=0,20 do out[#out+1]=SoloEnhanceChanceBasisPoints(e,miss) end end
for lv=1,150 do for _,g in ipairs({GRADES}) do for _,c in ipairs({CATEGORIES}) do out[#out+1]=GetSellPrice(lv,g,c) end end end
return table.concat(out,'\\n')..'\\n'""".replace("GRADES", ",".join(repr(g) for g in GRADES)).replace(
        "CATEGORIES", ",".join(repr(c) for c in CATEGORIES)
    )
    L = new()
    if not L:
        raise MemoryError("Cannot allocate Lua state")
    try:
        openlibs(L)
        restricted = "io=nil;os=nil;debug=nil;package=nil;require=nil;load=nil;loadfile=nil;dofile=nil;"
        for name, src in [("setup", restricted), *sources, ("vectors", vectors)]:
            code = src.encode("utf-8")
            rc = load(L, code, len(code), ("@" + name).encode(), b"t") or call(
                L, 0, int(name == "vectors"), 0, 0, None
            )
            if rc or name == "vectors":
                size = C.c_size_t()
                address = tostr(L, -1, C.byref(size))
                data = C.string_at(address, size.value) if address else b""
                if rc:
                    raise ValueError(f"Lua evaluation failed ({name}): {data[:160]!r}")
                return data
    finally:
        close(L)


def verify(jar, overlay, backend="auto"):
    if backend not in ("auto", "native", "python"):
        raise ValueError("Unknown Lua backend")
    root = Path(overlay) / "Resource/Common/Script/Formula"
    sources = [(name, (root / name).read_text(encoding="utf-8-sig")) for name in FILES]
    lib = None if backend == "python" else native_lib()
    if backend == "native" and lib is None:
        raise RuntimeError("Lua 5.4 shared library not found")
    data = python_vectors(sources) if lib is None else native_vectors(lib, sources)
    with tempfile.TemporaryDirectory() as tmp:
        src = str(ROOT / "src/test/java/BalanceVectors.java")
        java = find_java()
        if javac := shutil.which("javac"):
            cmd = [javac, "-J-Xms256m", "-J-Xmx768m", "--release", "21", "-cp", str(jar), "-d", tmp, src]
        else:
            cmd = [
                java,
                "-Xms256m",
                "-Xmx768m",
                "-jar",
                os.environ["ECJ_JAR"],
                "-21",
                "-cp",
                str(jar),
                "-d",
                tmp,
                src,
            ]
        subprocess.run(cmd, check=True, capture_output=True)
        expected = subprocess.check_output(
            [java, "-Xms256m", "-Xmx768m", "-cp", os.pathsep.join([str(jar), tmp]), "BalanceVectors"]
        ).replace(b"\r\n", b"\n")
    count = len(expected.splitlines())
    if count != VECTOR_COUNT:
        raise AssertionError(f"Expected {VECTOR_COUNT} Java outputs, got {count}")
    if data != expected:
        actual, want = data.splitlines(), expected.splitlines()
        idx = next((i for i, (a, b) in enumerate(zip(actual, want)) if a != b), min(len(actual), count))
        raise AssertionError(f"Client/server mismatch at vector {idx + 1}")
    return {
        "vectors": count,
        "sha256": hashlib.sha256(data).hexdigest(),
        "backend": "python" if lib is None else "native",
    }


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--jar", required=True, type=Path)
    p.add_argument("--overlay", required=True, type=Path)
    p.add_argument("--backend", choices=("auto", "python", "native"), default="auto")
    a = p.parse_args()
    print(verify(a.jar, a.overlay, a.backend))
