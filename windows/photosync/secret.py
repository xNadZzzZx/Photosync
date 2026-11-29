"""Store the NAS password encrypted with Windows DPAPI: only your Windows
account on this PC can decrypt it. (On other systems, for tests, it is only
base64-encoded.)"""
from __future__ import annotations
import base64
import sys


def protect(text: str) -> str:
    data = text.encode("utf-8")
    if sys.platform == "win32":
        return "dpapi:" + base64.b64encode(_crypt(data, True)).decode()
    return "b64:" + base64.b64encode(data).decode()


def unprotect(blob: str) -> str:
    kind, _, b = blob.partition(":")
    data = base64.b64decode(b)
    if kind == "dpapi":
        return _crypt(data, False).decode("utf-8")
    return data.decode("utf-8")


def _crypt(data: bytes, encrypt: bool) -> bytes:
    import ctypes
    from ctypes import wintypes

    class BLOB(ctypes.Structure):
        _fields_ = [("cbData", wintypes.DWORD), ("pbData", ctypes.POINTER(ctypes.c_char))]

    buf = ctypes.create_string_buffer(data, len(data))
    inp, out = BLOB(len(data), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char))), BLOB()
    fn = ctypes.windll.crypt32.CryptProtectData if encrypt else ctypes.windll.crypt32.CryptUnprotectData
    args = (ctypes.byref(inp), None if not encrypt else "PhotoSync", None, None, None, 0x1, ctypes.byref(out))
    if not fn(*args):
        raise OSError("Windows could not " + ("encrypt" if encrypt else "decrypt") + " the NAS password")
    try:
        return ctypes.string_at(out.pbData, out.cbData)
    finally:
        ctypes.windll.kernel32.LocalFree(out.pbData)
