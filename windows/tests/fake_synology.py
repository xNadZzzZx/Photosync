"""A small in-memory Synology File Station server for tests.

- /webapi/query.cgi, /webapi/entry.cgi with the File Station APIs PhotoSync uses
- /qc/<ID>/webapi/query.cgi redirects to the real base, like QuickConnect's relay
- user "photo" / password "secret"; with REQUIRE_OTP, code "123456" is needed once,
  after which the returned device id ("DEV1") is accepted instead
- deletes move files into /photo/#recycle, like a Recycle Bin
"""
import hashlib
import http.server
import json
import threading
import time
import urllib.parse

FILES = {}            # nas path -> {"data": bytes, "mtime": int}
DIRS = {"/photo"}
SESSIONS = set()
TASKS = {}
CFG = {"REQUIRE_OTP": False, "calls": 0, "md5_tasks": 0, "DIRECT_OK": True, "PORT": 0, "MD5_599": 0, "stops": 0, "CORRUPT_UPLOAD": False}
SERVER_ID = "SID-1234"


def reset():
    FILES.clear(); DIRS.clear(); DIRS.add("/photo"); SESSIONS.clear(); TASKS.clear()
    CFG.update(REQUIRE_OTP=False, calls=0, md5_tasks=0, DIRECT_OK=True, MD5_599=0, stops=0, CORRUPT_UPLOAD=False, INCOMPLETE_GETINFO=False, INCOMPLETE_LIST=False)


def _paths(v):
    v = v.strip()
    return json.loads(v) if v.startswith("[") else v.split(",")


def _mkdirs(p):
    parts = p.strip("/").split("/")
    for i in range(1, len(parts) + 1):
        DIRS.add("/" + "/".join(parts[:i]))


def _parse_multipart(body, ctype):
    boundary = ctype.split("boundary=")[1].encode()
    fields, file_data, filename = {}, None, None
    for part in body.split(b"--" + boundary):
        if b"\r\n\r\n" not in part:
            continue
        head, data = part.split(b"\r\n\r\n", 1)
        data = data[:-2] if data.endswith(b"\r\n") else data
        h = head.decode(errors="replace")
        name = h.split('name="')[1].split('"')[0]
        if 'filename="' in h:
            filename = urllib.parse.unquote(h.split('filename="')[1].split('"')[0])
            file_data = data
        else:
            fields[name] = data.decode()
    return fields, filename, file_data


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def reply(self, obj, code=200, headers=None):
        b = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def ok(self, data=None):
        self.reply({"success": True, "data": data or {}})

    def err(self, code):
        self.reply({"success": False, "error": {"code": code}})

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        if u.path == "/webman/pingpong.cgi":
            import hashlib
            ezid = hashlib.md5(SERVER_ID.encode()).hexdigest() if CFG["DIRECT_OK"] else "not-this-nas"
            CFG["DIRECT_OK"] = True if CFG.get("RELAY_ONCE") else CFG["DIRECT_OK"]
            return self.reply({"success": True, "ezid": ezid})
        if u.path.startswith("/qc/"):                      # QuickConnect relay redirect
            self.send_response(302)
            rest = u.path.split("/", 3)[3]                 # /qc/<ID>/<rest>
            self.send_header("Location", f"/relay/{rest}?{u.query}")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        self.handle_api(u.path, dict(urllib.parse.parse_qsl(u.query)))

    def do_POST(self):
        u = urllib.parse.urlparse(self.path)
        n = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(n)
        if u.path == "/Serv.php":                          # QuickConnect's directory
            req = json.loads(body)[0]
            port = self.server.server_port
            if req["serverID"] != "myid":
                return self.reply([{"command": req["command"], "errno": 4, "sites": []}])
            info = {"command": req["command"], "errno": 0, "env": {"control_host": f"127.0.0.1:{port}", "relay_region": "eu"},
                    "server": {"serverID": SERVER_ID, "ddns": "NULL", "fqdn": "NULL", "external": {"ip": "1.2.3.4"}},
                    "service": {"port": port, "ext_port": port},
                    "smartdns": {"host": "127.0.0.1", "lan": []}}
            if req["command"] == "request_tunnel":
                info["service"].update(relay_ip="127.0.0.1", relay_port=port)
            return self.reply([info])
        params = dict(urllib.parse.parse_qsl(u.query))
        ctype = self.headers.get("Content-Type", "")
        if ctype.startswith("multipart/form-data"):
            fields, fname, data = _parse_multipart(body, ctype)
            params.update(fields)
            params["__file"] = (fname, data)
        else:
            params.update(dict(urllib.parse.parse_qsl(body.decode())))
        self.handle_api(u.path, params)

    def handle_api(self, path, p):
        CFG["calls"] += 1
        path = path.replace("/relay", "", 1)
        if path == "/webapi/query.cgi":
            info = {a: {"path": "entry.cgi", "minVersion": 1, "maxVersion": 7} for a in p["query"].split(",")}
            return self.ok(info)
        if path != "/webapi/entry.cgi":
            return self.reply({}, 404)
        api, method = p.get("api"), p.get("method")
        if api == "SYNO.API.Auth":
            if method == "logout":
                SESSIONS.discard(p.get("_sid"))
                return self.ok()
            if p.get("account") != "photo" or p.get("passwd") != "secret":
                return self.err(400)
            did = None
            if CFG["REQUIRE_OTP"] and p.get("device_id") != "DEV1":
                if not p.get("otp_code"):
                    return self.err(403)
                if p["otp_code"] != "123456":
                    return self.err(404)
                did = "DEV1"
            sid = f"S{len(SESSIONS) + 1}{time.time_ns()}"
            SESSIONS.add(sid)
            return self.ok({"sid": sid, **({"did": did} if did else {})})
        if p.get("_sid") not in SESSIONS:
            return self.err(119)
        fn = getattr(self, api.split(".")[-1] + "_" + method, None)
        if not fn:
            return self.err(103)
        return fn(p)

    # --- File Station
    def List_list(self, p):
        d = p["folder_path"].rstrip("/")
        if d not in DIRS:
            return self.err(408)
        items = [{"name": x.rsplit("/", 1)[1], "path": x, "isdir": True} for x in sorted(DIRS) if x.rsplit("/", 1)[0] == d]
        items += [{"name": x.rsplit("/", 1)[1], "path": x, "isdir": False,
                   "additional": {"size": len(f["data"]), "time": {"mtime": f["mtime"]}}}
                  for x, f in sorted(FILES.items()) if x.rsplit("/", 1)[0] == d]
        off, lim = int(p.get("offset", 0)), int(p.get("limit", 1000))
        if CFG.get("INCOMPLETE_LIST"):
            return self.ok({"files": [], "total": 1, "offset": off})
        return self.ok({"files": items[off:off + lim], "total": len(items), "offset": off})

    def List_getinfo(self, p):
        out = []
        for x in _paths(p["path"]):
            if x in DIRS:
                out.append({"name": x.rsplit("/", 1)[1], "path": x, "isdir": True})
                continue
            if CFG.get("INCOMPLETE_GETINFO"):
                out.append({"path": x, "isdir": False})
                continue
            if x not in FILES:
                if x.endswith(("park ", "park")):
                    out.append({"path": x, "code": 408})
                else:
                    out.append({"path": x, "error": {"code": 408}})
                continue
            f = FILES[x]
            out.append({"name": x.rsplit("/", 1)[1], "path": x, "isdir": False,
                        "additional": {"size": len(f["data"]), "time": {"mtime": f["mtime"]}}})
        return self.ok({"files": out})

    def CreateFolder_create(self, p):
        for parent, name in zip(_paths(p["folder_path"]), _paths(p["name"])):
            _mkdirs(parent.rstrip("/") + "/" + name)
        return self.ok({"folders": []})

    def Upload_upload(self, p):
        fname, data = p["__file"]
        d = p["path"].rstrip("/")
        if d not in DIRS:
            if p.get("create_parents") != "true":
                return self.err(408)
            _mkdirs(d)
        path = d + "/" + fname
        if path in FILES and p.get("overwrite") not in ("true", "overwrite"):
            return self.err(414)
        mtime = int(p["mtime"]) // 1000 if p.get("mtime") else int(time.time())
        if (CFG["CORRUPT_UPLOAD"] or CFG.get("damage_upload")) and not fname.startswith(".") and data:
            data = bytes([data[0] ^ 1]) + data[1:]  # corrupt the contents without changing the length
        FILES[path] = {"data": data, "mtime": mtime}
        return self.ok()

    def Download_download(self, p):
        path = _paths(p["path"])[0]
        if path not in FILES:
            return self.err(408)
        data = FILES[path]["data"]
        if CFG.get("damage_download") and data:
            data = bytes([data[0] ^ 1]) + data[1:]
        byte_range = self.headers.get("Range")
        if byte_range and not CFG.get("damage_download"):
            first, last = map(int, byte_range[6:].split("-"))
            self.send_response(206)
            self.send_header("Content-Range", f"bytes {first}-{last}/{len(data)}")
            data = data[first:last+1]
        else:
            self.send_response(200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _start(self, result):
        tid = f"T{len(TASKS) + 1}"
        TASKS[tid] = result
        return self.ok({"taskid": tid})

    def _status(self, p):
        return self.ok(TASKS[p["taskid"]])

    def MD5_start(self, p):
        CFG["md5_tasks"] += 1
        f = FILES.get(p["file_path"])
        if not f:
            return self.err(408)
        return self._start({"finished": True, "md5": hashlib.md5(f["data"]).hexdigest()})

    def MD5_status(self, p):
        if CFG["MD5_599"]:                      # real DSM sometimes forgets the task: "no such task"
            CFG["MD5_599"] -= 1
            return self.err(599)
        return self._status(p)

    def _stop(self, p):
        CFG["stops"] += 1
        TASKS.pop(p["taskid"], None)
        return self.ok()

    MD5_stop = Delete_stop = CopyMove_stop = _stop

    def Delete_start(self, p):
        for x in _paths(p["path"]):
            f = FILES.pop(x)
            FILES["/photo/#recycle" + x[len("/photo"):]] = f
            _mkdirs(("/photo/#recycle" + x[len("/photo"):]).rsplit("/", 1)[0])
        return self._start({"finished": True})

    Delete_status = _status

    def CopyMove_start(self, p):
        dest = p["dest_folder_path"].rstrip("/")
        for x in _paths(p["path"]):
            new = dest + "/" + x.rsplit("/", 1)[1]
            if new in FILES and p.get("overwrite") != "true":
                return self.err(414)
            FILES[new] = FILES.pop(x) if p.get("remove_src") == "true" else dict(FILES[x])
        return self._start({"finished": True})

    CopyMove_status = _status

    def Rename_rename(self, p):
        for x, name in zip(_paths(p["path"]), _paths(p["name"])):
            dest = x.rsplit("/", 1)[0] + "/" + name
            if dest in FILES or dest in DIRS:
                return self.err(414)
            FILES[dest] = FILES.pop(x)
        return self.ok({"files": []})


def start():
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


if __name__ == "__main__":       # used by the Android client check
    import sys
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    if "--otp" in sys.argv:
        CFG["REQUIRE_OTP"] = True
    print(srv.server_port, flush=True)
    srv.serve_forever()
