"""Google Drive access with only the Python standard library.

Sign-in uses the OAuth "installed app" flow with PKCE: a browser opens, you
approve, and Google redirects back to a temporary server on 127.0.0.1.
Drive already stores a sha256Checksum (and md5Checksum) for every uploaded
file, so the remote side never has to be downloaded just to compare it.
"""
from __future__ import annotations
import base64
import hashlib
import http.server
import json
import os
import secrets
import time
import urllib.error
import urllib.parse
import urllib.request
import webbrowser
from datetime import datetime, timezone

from .engine import Entry
from .safe_paths import relative, segment

SCOPE = "https://www.googleapis.com/auth/drive"
AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
TOKEN_URL = "https://oauth2.googleapis.com/token"
API = "https://www.googleapis.com/drive/v3"
UPLOAD_API = "https://www.googleapis.com/upload/drive/v3"
FOLDER = "application/vnd.google-apps.folder"
FIELDS = "id,name,mimeType,md5Checksum,sha256Checksum,size,modifiedTime"


class DriveError(Exception):
    pass


# ------------------------------------------------------------------ auth
class Auth:
    def __init__(self, client_secret_path: str, token_path: str):
        with open(client_secret_path, encoding="utf-8") as f:
            data = json.load(f)
        c = data.get("installed") or data.get("web")
        if not c:
            raise DriveError("client_secret.json must be a 'Desktop app' OAuth client")
        self.client_id, self.client_secret = c["client_id"], c.get("client_secret", "")
        self.token_path = token_path
        self.token = None
        if os.path.exists(token_path):
            with open(token_path, encoding="utf-8") as f:
                self.token = json.load(f)

    def sign_in(self):
        verifier = secrets.token_urlsafe(64)
        challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
        state = secrets.token_urlsafe(16)
        result = {}

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                q = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
                if q.get("state", [None])[0] == state:
                    result.update({k: v[0] for k, v in q.items()})
                self.send_response(200)
                self.send_header("Content-Type", "text/html")
                self.end_headers()
                self.wfile.write(b"<h2>PhotoSync is signed in. You can close this tab.</h2>")

            def log_message(self, *a):
                pass

        srv = http.server.HTTPServer(("127.0.0.1", 0), Handler)
        redirect = f"http://127.0.0.1:{srv.server_port}"
        url = AUTH_URL + "?" + urllib.parse.urlencode({
            "client_id": self.client_id, "redirect_uri": redirect, "response_type": "code",
            "scope": SCOPE, "code_challenge": challenge, "code_challenge_method": "S256",
            "state": state, "access_type": "offline", "prompt": "consent"})
        print("Opening your browser to sign in to Google Drive...\nIf it doesn't open, visit:\n" + url)
        webbrowser.open(url)
        srv.timeout = 300
        deadline = time.time() + 300
        while "code" not in result and "error" not in result and time.time() < deadline:
            srv.handle_request()
        srv.server_close()
        if "code" not in result:
            raise DriveError("Sign-in was not completed: " + result.get("error", "timed out"))
        tok = _post_form(TOKEN_URL, {
            "code": result["code"], "client_id": self.client_id, "client_secret": self.client_secret,
            "redirect_uri": redirect, "grant_type": "authorization_code", "code_verifier": verifier})
        self._save(tok)

    def _save(self, tok):
        old = self.token or {}
        tok.setdefault("refresh_token", old.get("refresh_token"))
        tok["expires_at"] = time.time() + int(tok.get("expires_in", 3600)) - 60
        self.token = tok
        with open(self.token_path, "w", encoding="utf-8") as f:
            json.dump(tok, f)

    def access_token(self) -> str:
        if not self.token or not self.token.get("refresh_token"):
            raise DriveError("Not signed in. Run:  photosync setup")
        if time.time() >= self.token.get("expires_at", 0):
            self._save(_post_form(TOKEN_URL, {
                "client_id": self.client_id, "client_secret": self.client_secret,
                "refresh_token": self.token["refresh_token"], "grant_type": "refresh_token"}))
        return self.token["access_token"]


def _post_form(url, fields):
    req = urllib.request.Request(url, urllib.parse.urlencode(fields).encode(), method="POST")
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return json.load(r)
    except urllib.error.HTTPError as e:
        raise DriveError(f"Google sign-in error {e.code}: {e.read().decode(errors='replace')}")


def _rfc3339(ts: float) -> str:
    return datetime.fromtimestamp(ts, timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"


def _parse_time(s: str) -> float:
    if not s:
        return 0.0
    return datetime.strptime(s.replace("Z", "+0000"), "%Y-%m-%dT%H:%M:%S.%f%z").timestamp()


def _entry(f) -> Entry:
    h = f.get("sha256Checksum") or "md5:" + f["md5Checksum"]
    return Entry(h, int(f.get("size", 0)), _parse_time(f.get("modifiedTime")), f["id"], md5=f.get("md5Checksum"))


# ------------------------------------------------------------------ drive
class Drive:
    def __init__(self, auth: Auth, folder_path: str):
        self.auth = auth
        self.folder_path = folder_path.strip("/")
        self.root_id = None
        self.folders: dict[str, str] = {}   # rel dir ("" = root) -> folder id
        self.entries: dict[str, Entry] = {}

    # --- http helpers
    def _req(self, method, url, body=None, headers=None, raw=False, retries=4):
        for attempt in range(retries + 1):
            h = {"Authorization": "Bearer " + self.auth.access_token()}
            h.update(headers or {})
            data = body
            if isinstance(body, (dict, list)):
                data = json.dumps(body).encode()
                h["Content-Type"] = "application/json; charset=UTF-8"
            req = urllib.request.Request(url, data=data, headers=h, method=method)
            try:
                r = urllib.request.urlopen(req, timeout=120)
                if raw:
                    return r
                with r:
                    txt = r.read()
                    return json.loads(txt) if txt else {}
            except urllib.error.HTTPError as e:
                msg = e.read().decode(errors="replace")
                if e.code in (429, 500, 502, 503, 504) or (e.code == 403 and "rateLimit" in msg):
                    if attempt < retries:
                        time.sleep(2 ** attempt)
                        continue
                if e.code == 401 and attempt < retries:
                    self.auth.token["expires_at"] = 0
                    continue
                raise DriveError(f"Drive error {e.code} on {method}: {msg[:300]}")
            except (urllib.error.URLError, TimeoutError, ConnectionError) as e:
                if attempt < retries:
                    time.sleep(2 ** attempt)
                    continue
                raise DriveError(f"Network error: {e}")

    def _children(self, folder_id):
        q = f"'{folder_id}' in parents and trashed = false"
        token = None
        while True:
            params = {"q": q, "fields": f"nextPageToken,files({FIELDS})", "pageSize": 1000,
                      "spaces": "drive"}
            if token:
                params["pageToken"] = token
            res = self._req("GET", API + "/files?" + urllib.parse.urlencode(params))
            yield from res.get("files", [])
            token = res.get("nextPageToken")
            if not token:
                return

    def _create_folder(self, name, parent):
        return self._req("POST", API + "/files?fields=id",
                         {"name": name, "mimeType": FOLDER, "parents": [parent]})["id"]

    def _resolve_root(self):
        fid = "root"
        for part in [p for p in self.folder_path.split("/") if p]:
            found = [c for c in self._children(fid) if c["mimeType"] == FOLDER and c["name"] == part]
            fid = found[0]["id"] if found else self._create_folder(part, fid)
        self.root_id = fid

    # --- Remote interface used by the engine
    def list_all(self) -> dict:
        if not self.root_id:
            self._resolve_root()
        self.folders = {"": self.root_id}
        self.entries = {}
        stack = [""]
        while stack:
            rel_dir = stack.pop()
            for f in self._children(self.folders[rel_dir]):
                if f["mimeType"] == FOLDER or f.get("md5Checksum"):
                    segment(f["name"])
                rel = f"{rel_dir}/{f['name']}" if rel_dir else f["name"]
                if f["mimeType"] == FOLDER:
                    self.folders[rel] = f["id"]
                    stack.append(rel)
                elif f.get("md5Checksum") and not f["name"].startswith("."):
                    e = _entry(f)
                    old = self.entries.get(rel)
                    if old is None or e.mtime > old.mtime:   # duplicate names: keep newest
                        self.entries[rel] = e
        return self.entries

    def entry(self, rel):
        return self.entries[rel]

    def _folder_for(self, rel) -> str:
        d = rel.rsplit("/", 1)[0] if "/" in rel else ""
        if d not in self.folders:
            parent = self._folder_for(d)
            self.folders[d] = self._create_folder(d.rsplit("/", 1)[-1], parent)
        return self.folders[d]

    def upload(self, local_path, rel, mtime) -> Entry:
        relative(rel)
        name = rel.rsplit("/", 1)[-1]
        meta = {"modifiedTime": _rfc3339(mtime)} if mtime else {}
        existing = self.entries.get(rel)
        if existing:
            url = f"{UPLOAD_API}/files/{existing.id}?uploadType=resumable&fields={FIELDS}"
            method = "PATCH"
        else:
            url = f"{UPLOAD_API}/files?uploadType=resumable&fields={FIELDS}"
            method = "POST"
            meta.update({"name": name, "parents": [self._folder_for(rel)]})
        size = os.path.getsize(local_path)
        r = self._req(method, url, meta, {"X-Upload-Content-Length": str(size)}, raw=True)
        session = r.headers["Location"]
        r.close()
        with open(local_path, "rb") as f:
            res = self._put_file(session, f, size)
        e = _entry(res)
        self.entries[rel] = e
        return e

    def _put_file(self, session, f, size):
        req = urllib.request.Request(session, data=f, method="PUT",
                                     headers={"Content-Length": str(size)})
        try:
            with urllib.request.urlopen(req, timeout=600) as r:
                return json.load(r)
        except urllib.error.HTTPError as e:
            raise DriveError(f"Upload failed {e.code}: {e.read().decode(errors='replace')[:300]}")

    def download(self, entry: Entry, tmp_path):
        r = self._req("GET", f"{API}/files/{entry.id}?alt=media", raw=True)
        with r, open(tmp_path, "wb") as out:
            while True:
                chunk = r.read(1024 * 1024)
                if not chunk:
                    break
                out.write(chunk)

    def trash(self, rel):
        relative(rel)
        e = self.entries.pop(rel)
        self._req("PATCH", f"{API}/files/{e.id}?fields=id", {"trashed": True})

    def move(self, src, dst):
        relative(src); relative(dst)
        e = self.entries[src]
        info = self._req("GET", f"{API}/files/{e.id}?fields=parents")
        new_parent = self._folder_for(dst)
        params = {"addParents": new_parent, "removeParents": ",".join(info.get("parents", [])), "fields": "id"}
        self._req("PATCH", f"{API}/files/{e.id}?" + urllib.parse.urlencode(params),
                  {"name": dst.rsplit("/", 1)[-1]})
        self.entries[dst] = self.entries.pop(src)
