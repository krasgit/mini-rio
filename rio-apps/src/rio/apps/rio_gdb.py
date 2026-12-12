"""gdb helper for the Rio debugger.

Loaded with gdb's ``-x .../rio_gdb.py``.  It reads the Kava runtime's
object layout directly from the debuggee's memory and exposes three convenience
functions that MI can evaluate:

    $rio_info((void*)p)    -> base64("class\\x01kind\\x01rendered")
    $rio_fields((void*)p)  -> base64(rows), rows are name\\x01type\\x01kind\\x01
                              value\\x01ptr\\x01class\\x01offset separated by \\x02
    $rio_class((void*)p)   -> base64(class name)

The base64 wrapper keeps control characters and quotes out of gdb's C-string
escaping (MI would otherwise mangle them and truncate long strings).
Everything is read-only: no Java code is executed, so inspecting an object can
never run a user ``toString()``, allocate, lock, or move the GC.
"""

import base64
import json
import re
import struct

import gdb

MAGIC = 0x4B4156414D4F4431
ARRAY_FLAG = 1
REF_FLAG = 2
MAX_RENDER_ELEMENTS = 24
MAX_FIELD_ELEMENTS = 200


def _enc(text):
    return base64.b64encode((text or "").encode("utf-8")).decode("ascii")


def _demangle_array(mangled):
    """arr_java_lang_String_a_b -> java.lang.String[] (Symbols.mangle inverse)."""
    out = []
    i = 0
    while i < len(mangled):
        c = mangled[i]
        if c == "_" and i + 1 < len(mangled):
            n = mangled[i + 1]
            m = {"a": "[", "b": "]", "t": "$", "n": "<", "m": ">",
                 "u": "_", "c": ":", "p": "(", "q": ")", "z": ";"}.get(n)
            if m is not None:
                out.append(m)
                i += 2
                continue
            out.append(".")
            i += 1
            continue
        out.append(c)
        i += 1
    return "".join(out)


def _scalar_text(base, raw):
    b = base.replace("[]", "")
    if "boolean" in b:
        return "true" if raw[0] else "false"
    signed = not any(t in b for t in ("char", "byte"))
    return str(int.from_bytes(raw, "little", signed=signed))


class _State(object):
    def __init__(self):
        self.modules = None
        self.by_classobj = None
        self.by_name = None

    def inf(self):
        return gdb.selected_inferior()

    def read(self, addr, n):
        if not addr or n <= 0:
            return None
        try:
            return bytes(self.inf().read_memory(addr, n))
        except Exception:
            return None

    def u64(self, addr):
        b = self.read(addr, 8)
        return int.from_bytes(b, "little") if b and len(b) == 8 else 0

    def s64(self, addr):
        b = self.read(addr, 8)
        return int.from_bytes(b, "little", signed=True) if b and len(b) == 8 else 0

    def u32(self, addr):
        b = self.read(addr, 4)
        return int.from_bytes(b, "little") if b and len(b) == 4 else 0

    def cstr(self, addr, limit=400):
        if not addr:
            return ""
        out = bytearray()
        for i in range(limit):
            b = self.read(addr + i, 1)
            if not b or b == b"\x00":
                break
            out.extend(b)
        return out.decode("utf-8", "replace")

    # ---------------------------------------------------------- descriptors

    def scan(self):
        if self.modules is not None:
            return
        modules = []
        try:
            text = gdb.execute("info variables mini_kava_module_v1", to_string=True)
        except Exception:
            text = ""
        for m in re.finditer(r"0x([0-9a-fA-F]+)\s+mini_kava_module_v1", text or ""):
            addr = int(m.group(1), 16)
            if self.u64(addr) == MAGIC and addr not in modules:
                modules.append(addr)
        by_classobj = {}
        by_name = {}
        for mod in modules:
            classes = self.u64(mod + 56)
            count = self.u32(mod + 64)
            if not classes or count > 100000:
                continue
            for i in range(count):
                desc = self.u64(classes + 8 * i)
                if not desc:
                    continue
                name = self.cstr(self.u64(desc))
                if not name or name in by_name:
                    continue
                info = {
                    "addr": desc,
                    "name": name,
                    "super": self.cstr(self.u64(desc + 8)),
                    "class_object": self.u64(desc + 32),
                    "instance_size": self.u64(desc + 56),
                    "fields": self.u64(desc + 104),
                    "field_count": self.u32(desc + 112),
                }
                by_name[name] = info
                if info["class_object"]:
                    by_classobj[info["class_object"]] = info
        self.modules = modules
        self.by_classobj = by_classobj
        self.by_name = by_name

    def desc_for(self, cls):
        self.scan()
        return self.by_classobj.get(cls) if cls else None

    def desc_named(self, name):
        self.scan()
        return self.by_name.get(name) if name else None

    def typemap(self, cls):
        tm = self.u64(cls + 40) if cls else 0
        if not tm:
            return None
        return {"flags": self.u64(tm), "elemsize": self.u64(tm + 8)}

    def array_type(self, cls):
        try:
            text = gdb.execute("info symbol 0x%x" % cls, to_string=True) or ""
        except Exception:
            return ""
        sym = text.strip().split(" ")[0] if text.strip() else ""
        if sym == "mini_array_class_runtime_bytes":
            return "byte[]"
        if sym == "mini_array_class_runtime_strings":
            return "java.lang.String[]"
        m = re.match(r"arr_(\S+)", sym)
        return _demangle_array(m.group(1)) if m else ""

    def fields(self, desc):
        out = []
        if not desc:
            return out
        fields = desc["fields"]
        for i in range(min(desc["field_count"], 4096)):
            f = self.u64(fields + 8 * i)
            if not f:
                continue
            out.append({
                "name": self.cstr(self.u64(f)),
                "type": self.cstr(self.u64(f + 8)),
                "flags": self.u32(f + 16),
                "offset": self.s64(f + 24),
            })
        return out

    def class_name(self, obj):
        if not obj:
            return ""
        desc = self.desc_for(self.u64(obj))
        if desc:
            return desc["name"]
        return self.array_type(self.u64(obj))

    # ------------------------------------------------------------- rendering

    def render_string(self, obj):
        desc = self.desc_for(self.u64(obj))
        if not desc or desc["name"] != "java.lang.String":
            return None
        value = 0
        for f in self.fields(desc):
            if f["offset"] >= 0 and f["name"] == "value":
                value = self.u64(obj + f["offset"])
                break
        if not value:
            return '""'
        n = self.u64(value + 16)
        if n > 100000:
            n = 100000
        raw = self.read(value + 24, int(n)) or b""
        text = raw.decode("utf-8", "replace")
        if len(text) > 120:
            text = text[:117] + "..."
        return json.dumps(text, ensure_ascii=False)

    def render_array(self, obj):
        cls = self.u64(obj)
        tm = self.typemap(cls)
        if not tm or not (tm["flags"] & ARRAY_FLAG):
            return None
        n = self.u64(obj + 16)
        if n > 100000:
            return None
        es = int(tm["elemsize"]) or 8
        ref = bool(tm["flags"] & REF_FLAG)
        atype = self.array_type(cls)
        base = atype[:-2] if atype.endswith("[]") else "array"
        shown = min(int(n), MAX_RENDER_ELEMENTS)
        parts = []
        for i in range(shown):
            addr = obj + 24 + i * es
            if ref:
                p = self.u64(addr)
                parts.append(self.render_object(p) if p else "null")
            else:
                raw = self.read(addr, es)
                parts.append(_scalar_text(base, raw) if raw else "?")
        more = "" if shown >= n else ", ..."
        return "%s[%d] {%s%s}" % (base, n, ", ".join(parts), more)

    def render_object(self, obj):
        if not obj:
            return "null"
        cls = self.u64(obj)
        if not cls:
            return "0x%x" % obj
        if self.desc_for(cls) and self.desc_for(cls)["name"] == "java.lang.String":
            return self.render_string(obj)
        tm = self.typemap(cls)
        if tm and (tm["flags"] & ARRAY_FLAG):
            return self.render_array(obj) or ("0x%x" % obj)
        desc = self.desc_for(cls)
        if desc:
            name = desc["name"]
            extra = ""
            if name.endswith(("Integer", "Long", "Short", "Byte")):
                for f in self.fields(desc):
                    if f["offset"] >= 0 and f["name"] in ("value", "valueInt", "valueLong"):
                        extra = " (" + str(self.s64(obj + f["offset"])) + ")"
                        break
            return "%s@0x%x%s" % (name, obj, extra)
        atype = self.array_type(cls)
        if atype:
            return self.render_array(obj) or ("0x%x" % obj)
        return "0x%x" % obj

    def info(self, obj):
        if not obj:
            return ("", "null", "null")
        cls = self.u64(obj)
        if not cls:
            return ("", "0x%x" % obj, "unknown")
        desc = self.desc_for(cls)
        if desc and desc["name"] == "java.lang.String":
            return (desc["name"], self.render_string(obj), "string")
        tm = self.typemap(cls)
        if tm and (tm["flags"] & ARRAY_FLAG):
            return (self.array_type(cls), self.render_array(obj), "array")
        if desc:
            return (desc["name"], self.render_object(obj), "object")
        atype = self.array_type(cls)
        if atype:
            return (atype, self.render_array(obj), "array")
        return ("", "0x%x" % obj, "unknown")

    def fields_blob(self, obj):
        if not obj:
            return ""
        cls = self.u64(obj)
        desc = self.desc_for(cls)
        tm = self.typemap(cls)
        rows = []
        if tm and (tm["flags"] & ARRAY_FLAG):
            atype = self.array_type(cls)
            base = atype[:-2] if atype.endswith("[]") else "array"
            es = int(tm["elemsize"]) or 8
            ref = bool(tm["flags"] & REF_FLAG)
            n = self.u64(obj + 16)
            for i in range(min(int(n), MAX_FIELD_ELEMENTS)):
                addr = obj + 24 + i * es
                off = 24 + i * es
                p = self.u64(addr) if ref else 0
                if ref:
                    value = self.render_object(p) if p else "null"
                    rows.append("\u0001".join([
                        "[%d]" % i, base, "obj", value,
                        ("0x%x" % p) if p else "", self.class_name(p) if p else "",
                        str(off)]))
                else:
                    raw = self.read(addr, es)
                    rows.append("\u0001".join([
                        "[%d]" % i, base, "prim",
                        _scalar_text(base, raw) if raw else "?", "", "", str(off)]))
            return "\u0002".join(rows)
        if not desc or desc["name"] == "java.lang.String":
            return ""
        chain = []
        cur = desc
        seen = set()
        while cur and cur["name"] not in seen:
            seen.add(cur["name"])
            chain.append(cur)
            cur = self.desc_named(cur["super"]) if cur["super"] else None
        for d in reversed(chain):
            for f in self.fields(d):
                if f["offset"] < 0:
                    continue
                name = f["name"]
                ftype = f["type"]
                addr = obj + f["offset"]
                is_ref = ftype.startswith("[") or ftype.startswith("L")
                if is_ref:
                    p = self.u64(addr)
                    value = self.render_object(p) if p else "null"
                    rows.append("\u0001".join([
                        name, ftype, "obj", value,
                        ("0x%x" % p) if p else "", self.class_name(p) if p else "",
                        str(f["offset"])]))
                else:
                    value = _field_scalar(self, addr, ftype)
                    rows.append("\u0001".join([
                        name, ftype, "prim", value, "", "", str(f["offset"])]))
        return "\u0002".join(rows)


def _field_scalar(state, addr, ftype):
    sizes = {"Z": 1, "B": 1, "C": 2, "S": 2, "I": 4, "J": 8, "F": 4, "D": 8}
    n = sizes.get(ftype)
    if n is None:
        return ""
    raw = state.read(addr, n)
    if raw is None:
        return "?"
    if ftype == "Z":
        return "true" if raw[0] else "false"
    if ftype == "F":
        return repr(struct.unpack("<f", raw)[0])
    if ftype == "D":
        return repr(struct.unpack("<d", raw)[0])
    signed = ftype in ("B", "S", "I", "J")
    return str(int.from_bytes(raw, "little", signed=signed))


_state = _State()


class _Info(gdb.Function):
    def __init__(self):
        super(_Info, self).__init__("rio_info")

    def invoke(self, ptr):
        try:
            value = int(ptr)
        except Exception:
            return _enc("")
        try:
            name, rendered, kind = _state.info(value)
            return _enc("\u0001".join([name or "", kind or "", rendered or ""]))
        except Exception as e:
            return _enc("\u0001\u0001[rio error: %s]" % e)


class _Fields(gdb.Function):
    def __init__(self):
        super(_Fields, self).__init__("rio_fields")

    def invoke(self, ptr):
        try:
            value = int(ptr)
        except Exception:
            return _enc("")
        try:
            return _enc(_state.fields_blob(value))
        except Exception as e:
            return _enc("[rio error: %s]" % e)


class _Class(gdb.Function):
    def __init__(self):
        super(_Class, self).__init__("rio_class")

    def invoke(self, ptr):
        try:
            value = int(ptr)
        except Exception:
            return _enc("")
        try:
            return _enc(_state.class_name(value))
        except Exception:
            return _enc("")


_Info()
_Fields()
_Class()
