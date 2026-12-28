"""Synology NAS access through the File Station Web API (the same API that the
DS file app and File Station use), with the Python standard library only.

Connection: the home address (if set) is tried first because it is fast,
then QuickConnect (https://<ID>.quickconnect.to), which works from anywhere.
Deletes go through File Station, so they land in the shared folder's
Recycle Bin when that is turned on in DSM.

The NAS keeps no checksums, so the MD5 of a NAS file is computed by the NAS
itself (a File Station MD5 task, no download) and cached by size + mtime.
"""
from __future__ import annotations
import hashlib
import json
import os
import socket
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

from .engine import Entry
from .safe_paths import relative, segment, child
from .device_activity import DIRECTORY, valid_id, clean_record, source_for
from . import album_styles

QC_URL = "https://{}.quickconnect.to"          # last resort only (a web page, works for browsers)
QC_GLOBAL = "https://global.quickconnect.to/Serv.php"
QC_SCHEME = "https"                             # tests use http
APIS = {  # api -> version we use (lowered to what the NAS offers)
    "SYNO.API.Auth": 6, "SYNO.FileStation.List": 2, "SYNO.FileStation.CreateFolder": 2,
    "SYNO.FileStation.Upload": 2, "SYNO.FileStation.Download": 2, "SYNO.FileStation.Delete": 2,
    "SYNO.FileStation.CopyMove": 3, "SYNO.FileStation.Rename": 2, "SYNO.FileStation.MD5": 2,
}
AUTH_ERRORS = {
    400: "wrong NAS user name or password", 401: "this NAS account is disabled",
    402: "this NAS user has no permission to use File Station", 403: "2-step verification code needed",
    404: "2-step verification code is wrong", 406: "this NAS account must set up 2-step verification first",
    407: "this device's IP is blocked by the NAS", 408: "the NAS password has expired and must be changed",
}
FS_ERRORS = {
    105: "no permission", 119: "session expired", 400: "invalid parameter", 401: "unknown error of file operation",
    407: "operation not permitted", 408: "no such file or folder", 414: "file already exists",
    415: "disk quota exceeded", 416: "no space left on the NAS",
}
SESSION_LOST = {106, 107, 119}


def _local_md5(path):
    h = hashlib.md5()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


class NasError(Exception):
    def __init__(self, msg, code=None):
        super().__init__(msg)
        self.code = code


class IncompleteNasInfo(NasError):
    """The NAS did not provide enough information to verify a file."""


class NeedOtp(NasError):
    pass


class Nas:
    def __init__(self, quickconnect_id: str, lan_url: str, user: str, password: str,
                 folder: str, state=None, device_id: str = None, otp: str = None):
        self.candidates = []
        self.qc_id = None
        if lan_url:
            self.candidates.append((lan_url.rstrip("/"), 4))
        if quickconnect_id:
            qc = quickconnect_id.strip()
            if "://" in qc:
                self.candidates.append((qc.rstrip("/"), 30))
            else:
                self.qc_id = qc.split(".")[0]      # "zgamer" or "zgamer.quickconnect.to"
        if not self.candidates and not self.qc_id:
            raise NasError("No NAS address set")
        self.user, self.password, self.otp = user, password, otp
        self.device_id = device_id
        self.folder = "/" + relative(folder.strip("/"))
        self.state = state            # TargetState: caches NAS MD5s
        self.base = None
        self.apis = {}
        self.sid = None
        self.via = None
        self.entries: dict[str, Entry] = {}
        self.activity_id = None
        self.activity_name = ""
        self.activity_events = {}

    # ------------------------------------------------------------------ connection
    # ------------------------------------------------------------------ QuickConnect
    def _serv(self, url, body, timeout=10):
        req = urllib.request.Request(url, json.dumps(body).encode(), method="POST",
                                     headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.load(r)

    def _pingpong(self, base, server_id, timeout=4):
        """Is this address really our NAS? (the NAS answers with the MD5 of its server ID)"""
        try:
            with urllib.request.urlopen(f"{base}/webman/pingpong.cgi?action=cors&quickconnect=true", timeout=timeout) as r:
                d = json.load(r)
            import hashlib
            return d.get("success") and d.get("ezid") == hashlib.md5(server_id.encode()).hexdigest()
        except Exception:
            return False

    def quickconnect_addresses(self):
        """Asks QuickConnect where the NAS can be reached, like Synology's own apps do:
        home-network names first, then the direct internet address, then the relay."""
        body = {"version": 1, "command": "get_server_info", "stop_when_error": False,
                "stop_when_success": False, "id": "dsm_portal_https", "serverID": self.qc_id, "is_gofile": False}
        url, info = QC_GLOBAL, None
        for _ in range(3):
            res = self._serv(url, [body])
            info = res[0] if isinstance(res, list) else res
            if info.get("server") or not info.get("sites"):
                break
            url = f"https://{info['sites'][0]}/Serv.php"       # this QuickConnect region knows our NAS
        if not info or not info.get("server"):
            raise NasError(f"QuickConnect doesn't know the ID '{self.qc_id}' (errno {info.get('errno') if info else '?'})")
        server, service, smart = info["server"], info.get("service", {}), info.get("smartdns") or {}
        sid = server.get("serverID", "")
        port, ext = service.get("port", 5001), service.get("ext_port") or service.get("port", 5001)
        out = []
        for h in smart.get("lan", []) or []:
            out.append((f"{QC_SCHEME}://{h}:{port}", 3))
        if smart.get("host"):
            out.append((f"{QC_SCHEME}://{smart['host']}:{ext}", 6))
        for k in ("fqdn", "ddns"):
            v = server.get(k)
            if v and v != "NULL":
                out.append((f"{QC_SCHEME}://{v}:{ext}", 6))
        good = [(u, t) for u, t in out if self._pingpong(u, sid, t)]
        if good:
            return good
        # relay through Synology's servers (slower, but works anywhere)
        control = info.get("env", {}).get("control_host")
        if control:
            try:
                t = self._serv(f"https://{control}/Serv.php" if QC_SCHEME == "https" else url,
                               [dict(body, command="request_tunnel", stop_when_success=True)], timeout=30)
                t = t[0] if isinstance(t, list) else t
                svc = t.get("service", {})
                host = svc.get("relay_dn") or svc.get("relay_ip")
                if host and svc.get("relay_port"):
                    return [(f"{QC_SCHEME}://{host}:{svc['relay_port']}", 30)]
            except Exception:
                pass
        return []

    def connect(self):
        errors = []
        candidates = list(self.candidates)
        if self.qc_id:
            try:
                candidates += self.quickconnect_addresses()
            except Exception as e:
                errors.append(f"QuickConnect: {e}")
        for url, timeout in candidates:
            try:
                q = urllib.parse.urlencode({"api": "SYNO.API.Info", "version": 1, "method": "query",
                                            "query": ",".join(APIS)})
                with urllib.request.urlopen(f"{url}/webapi/query.cgi?{q}", timeout=timeout) as r:
                    final = r.geturl()          # QuickConnect redirects to its relay host
                    info = json.load(r)
                if not info.get("success"):
                    raise NasError("not a Synology NAS")
                self.base = final.split("/webapi/")[0]
                self.apis = info["data"]
                self.via = url
                break
            except (OSError, ValueError, NasError) as e:
                errors.append(f"{url}: {e}")
        else:
            raise NasError("Cannot reach the NAS. " + " | ".join(errors))
        missing = [a for a in APIS if a not in self.apis]
        if missing:
            raise NasError("The NAS does not offer " + ", ".join(missing) + " (is File Station enabled?)")
        self._login()
        return self

    def _login(self):
        p = {"account": self.user, "passwd": self.password, "session": "FileStation", "format": "sid",
             "enable_device_token": "yes", "device_name": "PhotoSync-" + socket.gethostname()}
        if self.device_id:
            p["device_id"] = self.device_id
        if self.otp:
            p["otp_code"] = self.otp
        res = self._raw("SYNO.API.Auth", "login", p)
        if not res.get("success"):
            code = res.get("error", {}).get("code")
            msg = AUTH_ERRORS.get(code, f"NAS login failed (error {code})")
            raise (NeedOtp if code in (403, 404) else NasError)(msg, code)
        self.sid = res["data"]["sid"]
        if res["data"].get("did"):
            self.device_id = res["data"]["did"]   # remembered: no 2-step code next time
        self.otp = None

    def logout(self):
        if self.sid:
            try:
                self.save_index()
            except Exception:
                pass
            try:
                self.publish_activity()
            except Exception:
                pass  # advisory activity must not change synchronization outcomes
            try:
                self._raw("SYNO.API.Auth", "logout", {"session": "FileStation"})
            except Exception:
                pass
            self.sid = None

    def _url(self, api):
        return f"{self.base}/webapi/{self.apis[api]['path']}"

    def _form(self, api, method, params):
        v = min(APIS[api], int(self.apis[api]["maxVersion"]))
        d = {"api": api, "version": v, "method": method}
        d.update(params)
        if self.sid:
            d["_sid"] = self.sid
        return d

    def _raw(self, api, method, params, raw=False, timeout=120):
        """POST (keeps passwords and paths out of URLs)."""
        body = urllib.parse.urlencode(self._form(api, method, params)).encode()
        req = urllib.request.Request(self._url(api), body, method="POST",
                                     headers={"Content-Type": "application/x-www-form-urlencoded"})
        for attempt in range(4):
            try:
                r = urllib.request.urlopen(req, timeout=timeout)
                if raw:
                    return r
                with r:
                    return json.load(r)
            except (urllib.error.URLError, TimeoutError, ConnectionError) as e:
                if attempt == 3:
                    raise NasError(f"Network error talking to the NAS: {e}")
                time.sleep(2 ** attempt)

    def _call(self, api, method, params, retry=True):
        res = self._raw(api, method, params)
        if res.get("success"):
            return res.get("data", {})
        code = res.get("error", {}).get("code")
        if code in SESSION_LOST and retry:
            self._login()
            return self._call(api, method, params, retry=False)
        raise NasError(f"NAS {api.split('.')[-1]}.{method}: {FS_ERRORS.get(code, 'error')} ({code})", code)

    def _task(self, api, params, status_key="finished", timeout=600):
        """Start a File Station background task and wait for it."""
        tid = self._call(api, "start", params)["taskid"]
        t0, delay = time.time(), 0.2
        try:
            while True:
                st = self._call(api, "status", {"taskid": tid})
                if st.get(status_key):
                    return st
                if time.time() - t0 > (120 if api.endswith(".MD5") else timeout):
                    # an MD5 the NAS hasn't finished in 2 minutes is treated like a lost one
                    raise NasError(f"NAS task {api} timed out", 599 if api.endswith(".MD5") else None)
                time.sleep(delay)
                delay = min(delay * 1.5, 2)
        finally:
            try:                      # tidy up: DSM keeps finished tasks around until they're stopped
                self._call(api, "stop", {"taskid": tid})
            except (NasError, OSError):
                pass

    # ------------------------------------------------------------------ helpers
    def _abs(self, rel):
        return f"{self.folder}/{relative(rel)}" if rel else self.folder

    def _mkdirs(self, nas_dir):
        parent, name = nas_dir.rsplit("/", 1)
        self._call("SYNO.FileStation.CreateFolder", "create",
                   {"folder_path": json.dumps([parent or "/"]), "name": json.dumps([name]), "force_parent": "true"})

    def _list_dir(self, nas_dir):
        offset, out, names, expected_total = 0, [], set(), None
        while True:
            d = self._call("SYNO.FileStation.List", "list",
                           {"folder_path": nas_dir, "additional": json.dumps(["size", "time"]),
                            "offset": offset, "limit": 1000})
            try:
                files, total = d["files"], int(d["total"])
                if not isinstance(files, list) or total < 0 or int(d.get("offset", offset)) != offset:
                    raise ValueError("Invalid listing")
                if expected_total is not None and total != expected_total:
                    raise ValueError("Directory changed while listing")
                expected_total = total
                for f in files:
                    name = f["name"]
                    if not isinstance(name, str) or not name or name in names or f.get("error"):
                        raise ValueError("Incomplete or repeated entry")
                    names.add(name)
                if offset+len(files)>total or (not files and offset<total):
                    raise ValueError("Incomplete listing")
            except (KeyError, TypeError, ValueError, AttributeError) as e:
                raise NasError("Could not verify complete NAS directory listing: "+nas_dir) from e
            out += files
            offset += len(files)
            if offset == total:
                return out

    def md5_of(self, nas_path, fallback=None, tries=3):
        """MD5 worked out by the NAS. If the NAS keeps losing the task (error 599), use fallback()
        or, without one, download the file and work it out here."""
        for i in range(tries if getattr(self, "_lost599", 0) < 3 else 0):
            try:
                m = self._task("SYNO.FileStation.MD5", {"file_path": nas_path})["md5"].lower()
                self._lost599 = 0
                return m
            except NasError as e:
                if e.code != 599:
                    raise
                if i < tries - 1:
                    time.sleep(1 + i)
                else:
                    self._lost599 = getattr(self, "_lost599", 0) + 1
        return fallback() if fallback else self._md5_by_download(nas_path)

    def _md5_by_download(self, nas_path):
        return self._stream_digest(nas_path, hashlib.md5())

    def file_sha256(self, rel, size):
        """Read a duplicate candidate without storing it or updating the shared index."""
        return self._stream_digest(self._abs(rel), hashlib.sha256(), size)

    def _stream_digest(self, nas_path, h, expected_size=None):
        r = self._raw("SYNO.FileStation.Download", "download",
                      {"path": json.dumps([nas_path]), "mode": "download"}, raw=True, timeout=900)
        received = 0
        with r:
            if "json" in (r.headers.get("Content-Type") or ""):
                raise NasError("NAS could not read the file for verification", 599)
            for b in iter(lambda: r.read(1 << 20), b""):
                h.update(b)
                received += len(b)
        if expected_size is not None and received != expected_size:
            raise NasError("File changed size or download was incomplete")
        return h.hexdigest()

    def _info(self, nas_path):
        d = self._call("SYNO.FileStation.List", "getinfo",
                       {"path": json.dumps([nas_path]), "additional": json.dumps(["size", "time"])})
        try:
            files=d["files"]
            if not isinstance(files,list) or len(files)!=1 or not isinstance(files[0],dict):
                raise ValueError("Unexpected getinfo reply")
            f=files[0]
            if f.get("error"):
                code=int(f["error"]["code"])
                raise NasError(f"NAS getinfo failed ({code})", code)
            if f.get("isdir"):
                raise NasError("Expected a file, found a folder: " + nas_path)
            if f.get("path",nas_path)!=nas_path:
                raise ValueError("NAS returned a different path")
            size,mtime=int(f["additional"]["size"]),int(f["additional"]["time"]["mtime"])
            if size<0:
                raise ValueError("Invalid size")
            return size,mtime
        except (KeyError, IndexError, TypeError, ValueError, AttributeError) as e:
            raise IncompleteNasInfo("NAS file information incomplete: "+nas_path) from e

    def _confirm_absent(self, rel):
        # Some DSM versions return a getinfo row without 'additional' for a
        # missing file. Never interpret that alone as proof of deletion.
        # Independently confirm absence in a complete parent listing.
        absolute=self._abs(rel)
        parent,name=absolute.rsplit("/",1)
        while True:
            try:
                rows=self._list_dir(parent)
            except NasError as e:
                if e.code != 408 or parent == self.folder or not parent.startswith(self.folder+"/"):
                    raise
                parent,name=parent.rsplit("/",1)
                continue
            if any(row["name"].casefold()==name.casefold() for row in rows):
                raise NasError("Cannot verify absence; NAS path or parent still exists: "+rel)
            return

    def assert_current(self, rel, expected):
        """Verify remote bytes without trusting the shared index or local cache."""
        absolute = self._abs(rel)
        try:
            before = self._info(absolute)
        except IncompleteNasInfo:
            if expected is not None:
                raise
            self._confirm_absent(rel)
            return
        except NasError as e:
            if e.code == 408 and expected is None:
                return
            if e.code == 408 and self.state:
                self.state.forget_remote(rel)
            raise
        if expected is None:
            raise NasError("NAS path appeared since scan: " + rel)
        actual = self.md5_of(absolute)
        after = self._info(absolute)
        if before != after or len(actual) != 32:
            raise NasError("NAS file changed during verification: " + rel)
        if self.state:
            self.state.cache_remote_md5(rel, *after, actual)
        if expected.size != after[0] or int(expected.mtime) != after[1] or expected.md5 != actual:
            self.entries[rel] = Entry("md5:" + actual, after[0], float(after[1]), absolute, md5=actual)
            self._index_changed = True
            raise NasError("NAS file changed since scan: " + rel)

    # ------------------------------------------------------------------ Remote interface
    def inventory(self, create=False):
        if not self.sid:
            self.connect()
        try:
            self._list_dir(self.folder)
        except NasError as e:
            if not create or e.code != 408:
                raise
            self._mkdirs(self.folder)
        found = []            # (rel, size, mtime)
        stack = [""]
        while stack:
            rel_dir = stack.pop()
            for f in self._list_dir(self._abs(rel_dir)):
                name = f["name"]
                rel = child(rel_dir, name)
                if name.startswith(".") or name.startswith("#") or name == "@eaDir":
                    continue        # hidden files, #recycle, Synology thumbnails
                if f.get("isdir"):
                    stack.append(rel)
                else:
                    a = f.get("additional", {})
                    found.append((rel, int(a.get("size", 0)), int(a.get("time", {}).get("mtime", 0))))
        return found

    def list_all(self) -> dict:
        found = self.inventory(create=True)
        md5s = {}
        idx = None
        for x in found:
            if self.migration_mode:
                continue
            m = self.state.remote_md5(*x) if self.state else None
            if not m:
                if idx is None:
                    idx = self._load_index()        # only fetched when something is unknown
                k = idx.get(x[0])
                if k and len(k) >= 3 and str(k[0]) == str(x[1]) and str(k[1]) == str(x[2]):
                    m = k[2]
                    if self.state:
                        self.state.cache_remote_md5(*x, m)
            if m:
                md5s[x] = m
        if idx is not None and self.state:
            self.state.commit()
        known = self.known
        todo = [x for x in found if x not in md5s and (known is None or x[0] in known)]
        if todo or len(md5s) < len(found) or not Nas._wrote_index:
            self._index_changed = True
        if todo:
            for x in todo:                      # one at a time: parallel MD5 tasks make DSM lose some (599)
                m = self.md5_of(self._abs(x[0]))
                md5s[x] = m
                if self.state:
                    self.state.cache_remote_md5(*x, m)
            if self.state:
                self.state.commit()
        self.entries = {}
        for x in found:
            rel, size, mtime = x
            if x in md5s:
                self.entries[rel] = Entry("md5:" + md5s[x], size, float(mtime), self._abs(rel), md5=md5s[x])
            else:   # new to this device: no need to ask the NAS; the fingerprint is worked out while downloading
                self.entries[rel] = Entry(f"pending:{size}:{mtime}:{rel}", size, float(mtime), self._abs(rel))
        return dict(self.entries)

    def entry(self, rel):
        return self.entries[rel]

    def upload(self, local_path, rel, mtime) -> Entry:
        nas_path = self._abs(rel)
        nas_dir, name = nas_path.rsplit("/", 1)
        before = os.stat(local_path)
        size = before.st_size
        expected = _local_md5(local_path)

        def unchanged():
            current = os.stat(local_path)
            return (before.st_dev, before.st_ino, before.st_size, before.st_mtime_ns, before.st_ctime_ns) == (
                current.st_dev, current.st_ino, current.st_size, current.st_mtime_ns, current.st_ctime_ns)

        if not unchanged():
            raise NasError(f"Local file changed while preparing upload: {rel}")
        previous = self.entries.get(rel)
        if self.migration_mode and previous is not None:
            raise NasError(f"Migration cannot overwrite {rel}")
        if previous is not None:
            self.assert_current(rel, previous)
        # Invalidate the old fingerprint before writing. A failed transfer may have changed the NAS.
        if self.state:
            self.state.forget_remote(rel)
        self.entries.pop(rel, None)
        self._index_changed = True
        self._raw_upload(local_path, nas_dir, name, mtime, overwrite=previous is not None)
        nsize, nmtime = self._info(nas_path)
        if nsize != size:
            raise NasError(f"Upload to NAS incomplete ({nsize} of {size} bytes)")
        # Check the actual remote bytes, never the source file alone.
        md5 = self.md5_of(nas_path)
        if md5 != expected or self._info(nas_path) != (nsize, nmtime) or not unchanged():
            raise NasError(f"NAS upload verification failed: {rel}")
        if self.state:
            self.state.cache_remote_md5(rel, nsize, nmtime, md5)
        e = Entry("md5:" + md5, nsize, float(nmtime), nas_path, md5=md5)
        self.entries[rel] = e
        self._index_changed = True
        return e

    def _raw_upload(self, local_path, nas_dir, name, mtime, overwrite=True):
        fields = {"path": nas_dir, "create_parents": "true", "overwrite": "true" if overwrite else "false"}
        if mtime:
            fields["mtime"] = str(int(mtime * 1000))
        form = self._form("SYNO.FileStation.Upload", "upload", {})
        boundary = "----PhotoSync" + uuid.uuid4().hex
        head = b""
        for k, v in {**form, **fields}.items():
            if k == "_sid":
                continue
            head += (f"--{boundary}\r\nContent-Disposition: form-data; name=\"{k}\"\r\n\r\n{v}\r\n").encode()
        fname = name.replace('"', "%22")
        head += (f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{fname}\"\r\n"
                 "Content-Type: application/octet-stream\r\n\r\n").encode()
        tail = f"\r\n--{boundary}--\r\n".encode()
        size = os.path.getsize(local_path)
        url = self._url("SYNO.FileStation.Upload") + "?" + urllib.parse.urlencode({"_sid": self.sid})
        with open(local_path, "rb") as f:
            body = _Concat([head, f, tail], len(head) + size + len(tail))
            req = urllib.request.Request(url, body, method="POST", headers={
                "Content-Type": f"multipart/form-data; boundary={boundary}",
                "Content-Length": str(body.length)})
            try:
                with urllib.request.urlopen(req, timeout=900) as r:
                    res = json.load(r)
            except (urllib.error.URLError, TimeoutError, ConnectionError) as e:
                raise NasError(f"Upload to NAS failed: {e}")
        if not res.get("success"):
            code = res.get("error", {}).get("code")
            if code in SESSION_LOST:
                self._login()
                return self._raw_upload(local_path, nas_dir, name, mtime, overwrite=overwrite)
            raise NasError(f"Upload to NAS failed: {FS_ERRORS.get(code, 'error')} ({code})", code)

    # ------------------------------------------------------------------ shared fingerprint list
    migration_mode = False
    known = None        # paths this device has or synced before: only those need a fingerprint before planning
    INDEX = ".photosync-index.json"
    _index_changed = False
    _wrote_index = False

    _tomb = None        # rel -> [size, md5, unix time] of files deleted (into the NAS Recycle Bin)

    def _read_index(self):
        try:
            r = self._raw("SYNO.FileStation.Download", "download",
                          {"path": json.dumps([self._abs(self.INDEX)]), "mode": "download"}, raw=True, timeout=120)
            with r:
                if "json" in (r.headers.get("Content-Type") or ""):
                    return {}
                return json.load(r) or {}
        except Exception:
            return {}

    def _load_index(self):
        """Size, time and MD5 of every file, written by the devices after each sync (empty if missing)."""
        idx = self._read_index()
        if self._tomb is None:
            self._tomb = dict(idx.get("deleted", {}) or {})
        return idx.get("files", {}) or {}

    def deleted_md5s(self):
        """Fingerprints of files deleted recently by any device (still in the NAS Recycle Bin)."""
        if self._tomb is None:
            self._load_index()
        return {v[1] for v in self._tomb.values() if len(v) >= 2 and v[1]}

    def save_index(self):
        """Writes the fingerprint list so a new device needn't ask the NAS for every MD5."""
        if not self._index_changed:
            return
        files = {rel: [str(e.size), str(int(e.mtime)), e.md5] for rel, e in self.entries.items() if e.md5}
        deleted = dict(self._read_index().get("deleted", {}) or {})     # keep other devices' notes
        deleted.update(self._tomb or {})
        old = time.time() - 180 * 86400
        deleted = {k: v for k, v in deleted.items()
                   if k not in self.entries and len(v) >= 3 and float(v[2]) > old}
        import tempfile
        fd, tmp = tempfile.mkstemp(suffix=".json")
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                json.dump({"v": 1, "by": socket.gethostname(), "files": files, "deleted": deleted}, f)
            self._raw_upload(tmp, self.folder, self.INDEX, 0)
            self._index_changed = False
            Nas._wrote_index = True
        finally:
            os.unlink(tmp)

    def enable_activity(self, identity, name):
        if valid_id(identity):
            self.activity_id = identity
            self.activity_name = str(name)[:100]

    def _read_activity_file(self, identity):
        if not valid_id(identity):
            raise ValueError("Invalid device identity")
        path = self._abs(DIRECTORY + "/" + identity + ".json")
        r = self._raw("SYNO.FileStation.Download", "download",
                      {"path": json.dumps([path]), "mode": "download"}, raw=True, timeout=120)
        with r:
            data = r.read(8 * 1024 * 1024 + 1)
        if len(data) > 8 * 1024 * 1024:
            raise NasError("Device activity record too large")
        raw = json.loads(data)
        if isinstance(raw, dict) and raw.get("success") is False:
            code = raw.get("error", {}).get("code")
            if code == 408:
                return None
            raise NasError("Cannot read device activity", code)
        record = clean_record(raw, identity)
        if record is None:
            raise NasError("Invalid device activity record")
        return record

    def read_activity(self):
        if not self.sid:
            self.connect()
        try:
            rows = self._list_dir(self._abs(DIRECTORY))
        except NasError as e:
            if e.code == 408:
                return []
            raise
        records = []
        for f in rows:
            name = f.get("name", "")
            if f.get("isdir") or not name.endswith(".json") or not valid_id(name[:-5]):
                continue
            record = self._read_activity_file(name[:-5])
            if record is not None:
                records.append(record)
        return records

    def deletion_sources(self, actions, local):
        if not any(a.kind == "delete_local" for a in actions):
            return {}
        try:
            records = self.read_activity()
            if not records:
                return {}
            notes = self._read_index().get("deleted", {}) or {}
            return {a.path: source_for(a.path, local.get(a.path), notes, records)
                    for a in actions if a.kind == "delete_local"}
        except Exception:
            return {}  # never infer identity or alter a plan on an unavailable record

    def publish_activity(self):
        if not self.activity_id:
            return
        import tempfile
        identity = self.activity_id
        existing = self._read_activity_file(identity)
        events = dict(existing["deleted"]) if existing else {}
        events.update(self.activity_events)
        record = clean_record({"v": 1, "id": identity, "name": self.activity_name,
                               "platform": "Windows", "seen": int(time.time()),
                               "deleted": events}, identity)
        fd, tmp = tempfile.mkstemp(suffix=".json")
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                json.dump(record, f, ensure_ascii=True)
            self._raw_upload(tmp, self._abs(DIRECTORY), identity + ".json", 0)
            self.activity_events.clear()
        finally:
            os.unlink(tmp)

    def read_album_style_records(self):
        if not self.sid:
            self.connect()
        try:
            rows = self._list_dir(self._abs(album_styles.DIRECTORY))
        except NasError as e:
            if e.code == 408:
                return {}
            raise
        records = {}
        total = 0
        for f in rows:
            name = f.get("name", "")
            if f.get("isdir") or not name.endswith(".json") or not valid_id(name[:-5]):
                continue
            if len(records) >= album_styles.MAX_DEVICES:
                raise NasError("Too many album appearance records")
            path = self._abs(album_styles.DIRECTORY + "/" + name)
            r = self._raw("SYNO.FileStation.Download", "download",
                          {"path": json.dumps([path]), "mode": "download"}, raw=True, timeout=120)
            with r:
                data = r.read(album_styles.MAX_BYTES + 1)
            total += len(data)
            if len(data) > album_styles.MAX_BYTES or total > 32 * 1024 * 1024:
                raise NasError("Album appearance metadata exceeds the size limit")
            raw = json.loads(data)
            if isinstance(raw, dict) and raw.get("success") is False:
                raise NasError("Could not read album appearance", raw.get("error", {}).get("code"))
            records[name[:-5]] = album_styles.validate_record(raw, name[:-5])
        return records

    def write_album_style_record(self, record):
        import tempfile
        identity = record.get("id")
        record = album_styles.validate_record(record, identity)
        data = json.dumps(record, ensure_ascii=True, separators=(",", ":")).encode("utf-8")
        if len(data) > album_styles.MAX_BYTES:
            raise NasError("Album appearance metadata exceeds the size limit")
        fd, tmp = tempfile.mkstemp(suffix=".json")
        try:
            with os.fdopen(fd, "wb") as f:
                f.write(data)
            self._raw_upload(tmp, self._abs(album_styles.DIRECTORY), identity + ".json", 0)
        finally:
            os.unlink(tmp)

    def download(self, entry: Entry, tmp_path):
        r = self._raw("SYNO.FileStation.Download", "download",
                      {"path": json.dumps([entry.id]), "mode": "download"}, raw=True, timeout=900)
        with r:
            if "json" in (r.headers.get("Content-Type") or ""):
                res = json.load(r)
                raise NasError(f"Download from NAS failed ({res.get('error', {}).get('code')})")
            h = hashlib.md5()
            with open(tmp_path, "wb") as out:
                while True:
                    chunk = r.read(1024 * 1024)
                    if not chunk:
                        break
                    h.update(chunk)
                    out.write(chunk)
        if os.path.getsize(tmp_path) != entry.size:
            raise NasError("Download from NAS incomplete")
        md5 = h.hexdigest()
        if md5 != self.md5_of(entry.id) or (entry.md5 and md5 != entry.md5):
            raise NasError("NAS download checksum mismatch")
        if entry.md5 is None:
            rel = entry.id[len(self.folder) + 1:]
            if self.state:
                self.state.cache_remote_md5(rel, entry.size, int(entry.mtime), md5)
                self.state.commit()
            self.entries[rel] = Entry("md5:" + md5, entry.size, entry.mtime, entry.id, md5=md5)
            self._index_changed = True

    def trash(self, rel):
        e = self.entries[rel]
        if self._tomb is None:
            self._load_index()
        self.assert_current(rel, e)
        self._task("SYNO.FileStation.Delete", {"path": json.dumps([e.id]), "recursive": "false"})
        del self.entries[rel]
        self._index_changed = True
        if e.md5:                       # record only a successful deletion
            self._tomb[rel] = [str(e.size), e.md5, str(int(time.time()))]
            if self.activity_id:
                self.activity_events[rel] = list(self._tomb[rel])
        if self.state:
            self.state.forget_remote(rel)

    def move(self, src, dst):
        e = self.entries[src]
        self._index_changed = True
        src_dir, src_name = e.id.rsplit("/", 1)
        dst_path = self._abs(dst)
        dst_dir, dst_name = dst_path.rsplit("/", 1)
        if dst in self.entries:
            raise NasError("NAS move destination already existed: " + dst)
        self.assert_current(dst, None)
        self.assert_current(src, e)
        cur = e.id
        if dst_dir != src_dir:
            self._mkdirs(dst_dir)
            self._task("SYNO.FileStation.CopyMove", {"path": json.dumps([cur]), "dest_folder_path": dst_dir,
                                                      "overwrite": "false", "remove_src": "true"})
            cur = f"{dst_dir}/{src_name}"
        if dst_name != src_name:
            self.assert_current(dst, None)
            self._call("SYNO.FileStation.Rename", "rename", {"path": json.dumps([cur]), "name": json.dumps([dst_name])})
        size, mtime = self._info(dst_path)
        if self.state:
            self.state.forget_remote(src)
            self.state.cache_remote_md5(dst, size, mtime, e.md5)
        self.entries[dst] = Entry(e.hash, size, float(mtime), dst_path, md5=e.md5)
        del self.entries[src]


class _Concat:
    """File-like object that streams bytes + a file + bytes, for uploads."""

    def __init__(self, parts, length):
        self.parts, self.length, self.i = parts, length, 0

    def read(self, n=-1):
        out = b""
        while self.i < len(self.parts) and (n < 0 or len(out) < n):
            p = self.parts[self.i]
            if isinstance(p, bytes):
                take = p if n < 0 else p[: n - len(out)]
                out += take
                self.parts[self.i] = p[len(take):]
                if not self.parts[self.i]:
                    self.i += 1
            else:
                chunk = p.read(-1 if n < 0 else n - len(out))
                if not chunk:
                    self.i += 1
                out += chunk
        return out
