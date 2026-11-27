# PhotoSync – two-way photo sync: Windows ⇄ Google Drive ⇄ Android

Two small apps you own: one for Windows and one for your Samsung phone. Both
keep **one Google Drive folder** (default `PhotoSync/Camera`) in sync with a
local folder, in both directions, in the background.

```
 Windows folder  ⇄  Google Drive: PhotoSync/Camera  ⇄  Phone: DCIM/Camera
```

## How it decides what to do (SHA-256)

Each run, the app computes the **SHA-256** fingerprint of every local file and reads the SHA-256
that Google Drive already stores for every file in the Drive folder, so nothing has to be
downloaded just to compare. It also remembers each file's fingerprint from **the last time it was
in sync**. That memory is how it can tell "you deleted it here" apart from "it's new over there".

| Phone/PC | Drive | Last sync | Result |
|---|---|---|---|
| same SHA-256 | same SHA-256 | – | nothing to do (never copied twice) |
| changed | unchanged | known | upload |
| unchanged | changed | known | download |
| changed | changed | known | **keep both**: yours is renamed `name (conflict DEVICE date).jpg` |
| present | missing | known, unchanged | it was deleted elsewhere → delete here (to trash) |
| missing | present | known, unchanged | you deleted it → delete on Drive (to Drive trash) |
| new | – | – | upload / download |
| renamed or moved | | | detected by identical content → renamed on the other side, **no re-upload** |

Every upload and download is checked afterwards, and a file that doesn't match is not saved.
If Drive ever leaves out a file's SHA-256, that one file is compared by MD5 instead, which
Drive always provides. Hashing only happens for new or changed files. Unchanged files are
recognised by size and date from a cache.

## Safety nets

- Nothing is erased outright. On Windows, deleted files go to the **Recycle Bin**. On the phone, they go to
  `Internal storage/PhotoSync-Trash/<date>/` (hidden from Gallery). On Drive, they go to **Drive Trash** (kept 30 days).
- **Mass-delete guard:** if one run would delete more than 20 files *and* more than 25 % of
  everything, it stops and asks. This protects you if a folder is emptied by mistake or an SD card isn't mounted.
- **Preview** on both apps shows exactly what the first sync would do before anything changes.

---

## Step 1 – Google Cloud setup (once, about 10 minutes)

Both apps need permission to use *your* Google Drive. You create that permission yourself in Google Cloud, at no cost.

1. Go to <https://console.cloud.google.com/>, then **Select project → New project**, and name it `PhotoSync`.
2. **APIs & Services → Library**, search **Google Drive API**, and click **Enable**.
3. **APIs & Services → OAuth consent screen** (Google Auth Platform):
   - User type **External**. App name `PhotoSync`. Use your email for the support and developer contact.
   - **Audience → Test users:** add your Gmail address.
   - Then press **Publish app** (status "In production"). In "Testing" status Google signs the
     Windows app out every 7 days. You don't need verification. When you sign in you'll see
     "Google hasn't verified this app". Choose **Advanced → Go to PhotoSync**, which is normal for a personal app.
4. **Clients → Create client → Desktop app**, name `PhotoSync Windows`. **Download the JSON** and keep it handy.
5. The **Android** client comes in step 2.4, once you have its SHA-1.

## Step 2 – Signing key for the phone app (once)

Google only lets the phone app sign in if it's always signed with the same key.
GitHub makes and keeps that key for you.

1. In this repository open **Actions → Create signing key → Run workflow**.
2. When it finishes (about 1 minute), open **Releases** on the repository's main page. You'll see a draft
   called **Signing key - delete after use**. Download `signing-key.zip` from it and unzip it.
   It contains 3 text files and a backup of the key.
3. **Settings → Secrets and variables → Actions → New repository secret**. Add two secrets:
   - `PHOTOSYNC_KEYSTORE_BASE64` = contents of `1-PHOTOSYNC_KEYSTORE_BASE64.txt`
   - `PHOTOSYNC_KEYSTORE_PASSWORD` = contents of `2-PHOTOSYNC_KEYSTORE_PASSWORD.txt`
4. In Google Cloud: **Clients → Create client → Android**, name `PhotoSync Android`:
   - Package name: `dev.photosync.app`
   - SHA-1: contents of `3-SHA1-for-Google-Cloud.txt`
5. Store `photosync-BACKUP.jks` and the password somewhere safe, such as a password manager.
   Then **delete the draft release** and the downloaded files from your Downloads folder.

## Step 3 – Download the apps

Open **Releases** on the right side of the repository page. **Latest build (main)** always has the
newest version. Download:
- `PhotoSync-Windows.zip`
- `PhotoSync.apk`

> Anything built **before** you added the secrets in step 2 uses a throwaway key, and its phone
> sign-in won't work. Re-run the newest **Build** (Actions → Build → Re-run all jobs), or ask for a new release.

## Step 4 – Windows

1. Unzip `PhotoSync-Windows.zip` to a permanent place, for example `C:\PhotoSync`. Startup runs it from there.
2. Double-click **`photosync.exe`**. If Windows SmartScreen warns about an unknown app, choose
   **More info → Run anyway**. The app is yours and isn't code-signed.
3. It asks for:
   - the Google JSON from step 1.4 (drag it into the window),
   - the PC folder to sync, for example `D:\Photos\Phone`, and the Drive folder (keep `PhotoSync/Camera`).
   Then a browser opens to sign in. After that you see a preview, and you answer **Y** to start background sync.
4. From then on it runs hidden, starts at every login, and syncs every 5 minutes.

Commands, run in a terminal in that folder:

| Command | What it does |
|---|---|
| `photosync status` | Settings, whether background sync is running, and the last log lines |
| `photosync sync` | Sync immediately |
| `photosync sync --dry-run` | Show what would change, without changing anything |
| `photosync setup` | Change folders or sign in again |
| `photosync uninstall` | Stop background sync and remove it from startup (photos untouched) |
| `photosync install` | Turn background sync back on |

The log and settings are in `%LOCALAPPDATA%\PhotoSync\`. To change the interval, edit `interval_minutes` in `config.json`.

> Don't choose a PC folder inside the "Google Drive for desktop" folder. PhotoSync talks to Drive itself,
> and two sync tools on one folder will fight.

## Step 5 – Android (Samsung)

1. Copy `PhotoSync.apk` to the phone (or download it there from the Release page) and open it.
   Allow **Install unknown apps** for your browser or file manager when the phone asks.
2. In the app, in order:
   1. **Allow access to all files.** This lets the app add and remove photos in DCIM.
   2. **Sign in to Google Drive.** Pick your account and allow access.
   3. Check the folders: phone `…/DCIM/Camera` and Drive `PhotoSync/Camera`, the same Drive folder as the PC.
   4. **Preview first sync** and read the log at the bottom.
   5. **Save and turn on background sync.**
3. **Important on Samsung:** go to **Settings → Apps → PhotoSync → Battery → Unrestricted**,
   or Samsung may stop the background sync.
4. To update later, install the newer `PhotoSync.apk` over the old one. Settings are kept.

The phone syncs about every **15 minutes**, the shortest interval Android allows for background work.
By default it syncs only on Wi-Fi. Tap **Sync now** any time.

## First sync – recommended order

1. Set up the **phone first** and let it fill the empty Drive folder.
2. Then set up the PC with an **empty** PC folder. It downloads everything.
3. If both sides already have the same photos, that's fine too. Identical files are just recorded, not copied.
   Files with the same name but different content become "conflict" pairs (both kept), so check the preview first.

## Good to know

- Deleting in Samsung Gallery moves the photo to Gallery's own trash. PhotoSync sees it's gone and
  removes it on Drive and the PC (into their trash bins).
- Google Photos is separate. Files in this Drive folder don't appear in Google Photos, and Google Photos
  backup on the phone keeps working as before.
- A big first sync may take several rounds on the phone. Progress is saved after every file,
  so an interruption never loses work.
- The same photo saved under **two different names** is two files to any sync tool. A duplicate
  finder such as Czkawka can clean those up.

## What's in this repository

```
windows/              cli.py + photosync/ (engine, Drive client, local folder, state). Python, no extra packages.
windows/tests/        sync simulations, run on every build
android/              Android project (Java). The sync rules in app/src/main/java/dev/photosync/app/core/Sync.java
                      match windows/photosync/engine.py one-to-one.
.github/workflows/    build.yml (tests + .exe + .apk + Releases), create-signing-key.yml
```

To make a new release, push a tag: `git tag v1.0.1 && git push origin v1.0.1`.
