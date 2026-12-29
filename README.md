# PhotoSync – two-way photo sync: Windows ⇄ Google Drive + Synology NAS ⇄ Android

Two apps you own:
- **Android:** a gallery (Pictures, Albums, viewer, Recycle bin) with sync built in.
- **Windows:** a background sync program.

Both keep your photos in sync, in both directions and in the background, with
**Google Drive**, your **Synology NAS** (over QuickConnect), or both. Each one is optional.

```
            ┌──────────── Google Drive: PhotoSync/ ────────────┐
 Phone  ⇄  ┤                                                   ├  ⇄  Windows PC
 (DCIM,     └──── Synology NAS: /photo/PhotoSync/ (QuickConnect)┘      (one folder)
  Pictures)
```

On the phone, all of **DCIM** and **Pictures** are synced by default. Every folder inside them
is an **album** (Camera, Screenshots, WhatsApp Images…), and each album appears as a folder
everywhere else, e.g. `PhotoSync/DCIM/Camera`. You can add more phone folders in the app.

Each device syncs with Drive and with the NAS on its own, and keeps a separate sync history
for each. A change on any device reaches all the others. If Google ever blocks access or
is down, phone ⇄ NAS ⇄ PC keeps working.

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

Windows and Android check transfers before recording success. A failed upload may already have written data on the NAS. Keep the local original and investigate the error before deleting either copy.
If Drive ever leaves out a file's SHA-256, that one file is compared by MD5 instead, which
Drive always provides. Hashing only happens for new or changed files. Unchanged files are
recognised by size and date from a cache.

## Speed: the shared file list

PhotoSync uses the hidden `.photosync-index.json` on Synology to plan transfers when file sizes and modification times match. For each actual upload and download, Windows and Android compare the size and MD5 of the transferred file with a fresh checksum from DSM. If DSM repeatedly loses the checksum task, the app reads the NAS file again. This can take extra time and bandwidth. Android also rechecks the NAS copy against the local file before freeing up space.

### Check a library on Windows

Pause background sync, then choose **Sync & activity → Verify everything**. This checks the enabled PhotoSync and FoneSync libraries against Synology without updating sync history or changing library files. It bypasses cached fingerprints and lists missing files, differences, and read errors in Recent activity. It does not check Google Drive or Proton Drive directly.

The check also tries to decode supported local images and the first video stream of local videos. Unsupported formats can cause a warning even for healthy files. Audio, visual quality, and files available only on the NAS are not decoded. Review findings before resuming sync. Large libraries may take hours.

### Automatic media checks and sync alerts

After transfers, each app checks local photos and videos in batches. Files may already have reached other devices before a warning appears. Previews skip these checks. A warning means the app could not read or decode the file. Keep the original and try another viewer before deciding whether to restore a copy. The checks never repair or delete files.

- On Windows, open **Sync & activity → Health report** for each destination's last successful sync, pending checks and files to review. Windows decodes images and the first video stream. Each library gets up to 80 checks per pass, with a 30-second budget measured between files. One long video can take longer.
- On Android, open sync settings and the log for details. Android checks scaled images and samples video frames near the beginning, middle and end. Each library gets up to 50 checks per pass with a 15-second budget between files. Automatic storage cleanup waits for a current passing check before removing a local photo or video.

New content enters the queue automatically. Passing results are due for another check after 30 days and warnings after one day. Allow system notifications for background alerts. Unchanged warnings are limited to once per day. Alerts omit filenames.

These checks can miss damage, especially between sampled frames. They do not test audio, online-only files or the separate Synology to Proton Drive sync. Use **Verify everything** on Windows to compare files with Synology.

### Merging Samsung and OneDrive libraries

Migration mode is off by default. It affects both PhotoSync and FoneSync on the device where you enable it. It cannot change other devices or a separate Synology-to-Proton task.

1. Pause automatic sync on the devices you are importing. Keep the originals and download any OneDrive files that exist only in the cloud. Confirm all devices use the same NAS folders. Allow space for full downloads.
2. On Windows open **Settings → Folders → Migration** and save. On Android open **Sync and settings → Migration**. Enable **Merge PhotoSync and FoneSync without syncing deletions** before the next pass.
3. Preview and sync one device at a time. Missing files are copied back in either direction, including files an earlier sync marked deleted. The apps recheck local and Synology fingerprints. Different files at the same path are kept under separate names. Android skips automatic storage cleanup during migration.
4. On Windows pause background sync and open **Sync & activity → Review duplicates**. This read-only report compares nonempty files across the PC and enabled NAS libraries. It streams same-size candidates to calculate SHA-256, which can use considerable bandwidth. Identical mirrored paths count once. Hidden files, links and trash are skipped. Android's **Clean up → Exact copies** reviews local gallery files.
5. After every device has imported, run another pass and review conflicts and errors. Disable migration mode on each device before intentional deletions. Preview again before resuming normal two-way sync. A deletion can propagate to other devices once normal sync resumes.

## Home connections and diagnostics on Android

In **Sync and settings → Synology NAS**, enter the local IP with the DSM HTTPS port. A bare address uses port 5001. For a certificate issued to a DNS name, enter that trusted name in **Home HTTPS certificate name**. Use only a name you control and have verified for your NAS. The app connects to the IP and checks the certificate against that name. Tap **Connect to NAS** to test. The app tries the home address before QuickConnect discovery. Discovered LAN, direct and relay connections have separate labels.

Under **Advanced**, use **Save JSON file** or **Share log as JSON** to export recent event categories and the last connection and sync times. The report excludes raw log lines, filenames, URLs and credentials. Unclassified events appear as other. Review it before sharing.

## Checking Android transfers

**Sync and settings** shows PhotoSync and FoneSync separately. With automatic sync enabled, Android media changes queue a photo scan even during a document transfer. Android controls when work starts, including network and battery limits. **Sync now** requests both enabled libraries. Keep their folders separate on the phone and on each destination. FoneSync pauses if the folders overlap.

PhotoSync waits 60 seconds after a local file’s last modification before uploading it. An edit restarts the wait. With automatic sync enabled, Android queues a fresh check on the permitted network. If automatic sync is off, tap **Sync now** again after the wait. FoneSync runs independently.

In normal two-way sync, deleting a previously synced file removes the unchanged copy on the other side. The Synology-to-Proton task reconciles on its own schedule. Changes on both sides can preserve a conflict copy. Migration mode suppresses deletions and large batches can require review. Removing an album from the sync settings is different from deleting its contents.

The activity log shows the last completed upload and download per destination from this update onward. Previews and scans with no transfers leave those times unchanged. To test, take a photo while FoneSync is busy, check the PhotoSync NAS upload time, then open the new file in the corresponding NAS camera folder.

## FoneSync: any folders, any files

Besides photos, PhotoSync can keep **whole folders of any files** (Download, Documents, ESign, …) the same on the phone, the NAS and the PC, checked by fingerprint (SHA-256 / MD5) exactly like the photos, two-way, with the same safety nets (Recycle bins, shared file list, deleted-file notes, mass-delete pause).

1. In DSM create a shared folder **FoneSync** and give your NAS user (e.g. xPhotox) read/write.
2. Phone: Sync and settings → **FoneSync** → turn on **FoneSync on** → **+ Add folders** and tick the folders (e.g. Download, Documents - Download works too, even though Android's own picker refuses it). With **Same folders on every device** (on by default), every other phone or tablet automatically gets each folder that's in FoneSync on the NAS (created in its internal storage with the same name); a folder you remove on a device stays removed there. Each appears on the NAS as *FoneSync/Download*, *FoneSync/Documents*. It uses the NAS settings of the NAS card.
3. PC (optional): Settings → answer yes to FoneSync, pick a PC folder (default *FoneSync* in your user folder). The phone folders appear inside it.

Where to: the NAS (default), and optionally **Google Drive** (phone and PC: folder *FoneSync* there) and **Proton Drive** (PC, or the NAS itself - the phone can't talk to Proton directly yet, so phone folders reach Proton through the PC or NAS). Each place keeps its own sync history, separate from the photos.

**Proton from the NAS:** add a second Task Scheduler task with
`python3 /volume1/photo/photosync-nas.pyz /volume1/FoneSync --data /volume1/photo/.photosync-nas`
(`--data` reuses the Proton sign-in of the photo task). The whole FoneSync shared folder then syncs with *My files/FoneSync* on Proton; its status file is the hidden *.PhotoSync NAS - status.txt* inside FoneSync. Files deleted on the phone go to *FoneSync-Trash* on the phone (emptied after the Recycle bin's keep time), on the NAS to the FoneSync Recycle Bin, on the PC to PhotoSync's FoneSync trash. Downloads still in progress (.crdownload, .partial, .tmp) are skipped. A folder can't be in both the photo sync and FoneSync.

## Proton Drive (PC only)

The PC can also keep a copy in **Proton Drive**, as a third target next to Google Drive and the NAS. It uses Proton's official command-line tool:

1. Download the Windows version of **proton-drive.exe** from https://proton.me/download/drive/cli and leave it in Downloads.
2. Open PhotoSync → **4 Settings** → answer *yes* to "Sync with Proton Drive too?". PhotoSync finds the tool (and keeps a copy), your browser opens to sign in to Proton, then pick the folder (default *My files/PhotoSync*).

From then on it syncs two-way like the others: photos from your phones reach Proton through the PC, and anything you put in that Proton folder comes down to the PC (and from there to the NAS / phones). Deleted photos go to Proton's trash. Notes: the phone app can't talk to Proton directly yet (Proton hasn't opened that to other apps); each step starts the Proton tool, so the first big upload is slow; if Proton asks you to sign in again, run Settings once more.

## Proton Drive from the NAS itself (no PC, no Docker)

**PhotoSync-NAS-x.y.z.pyz** keeps the NAS folder in two-way sync with Proton Drive, so it works even when the PC is off. It runs on DSM 7's built-in Python; no Docker, no SSH.

1. Copy **PhotoSync-NAS-x.y.z.pyz** into your photo shared folder, next to the PhotoSync folder (e.g. `/photo/`), and rename it to **photosync-nas.pyz**.
2. DSM → **Control Panel → Task Scheduler → Create → Scheduled Task → User-defined script**.
   - General: name *PhotoSync Proton*, user: the same user the phones use (e.g. xPhotox) - then everything it creates has the right permissions.
   - Schedule: daily, **every 15 minutes** (or hourly).
   - Task Settings → Run command: `python3 /volume1/photo/photosync-nas.pyz /volume1/photo/PhotoSync` (adjust volume/share/folder).
3. Select the task → **Run**. Within a minute a file **PhotoSync NAS - status.txt** appears next to the PhotoSync folder (open it with File Station or from the PC). It contains a **sign-in link**: open it on your phone or PC and sign in to Proton (Proton's own page). Done.

From then on the status file shows the last result (e.g. *12 uploaded to Proton, 1 deleted on the NAS (in its Recycle Bin)*). Photos deleted on Proton go to the NAS Recycle Bin; photos deleted on the NAS go to Proton's trash. If very many would be deleted, it pauses and the status file tells you how to allow it (create an empty file *PhotoSync NAS - allow deletes.txt*).

Notes: it downloads Proton's official tool for your NAS's processor by itself (and checks Proton's published checksum). DSM has no keychain, so the Proton session is kept in a file inside the hidden `.photosync-nas` folder of that share - anyone who can open that share could read it. Once this runs, turn **off** Proton Drive in the PC app, so only one place syncs with Proton. If `python3` is missing (older DSM), install **Python 3.9** from Package Center.

## Adding a new device

When a phone or PC syncs for the first time and still has photos you already deleted on your other devices (they're in the NAS Recycle Bin), those go to the new device's Recycle bin instead of being uploaded again. Every device notes what it deletes in the shared list on the NAS (kept 180 days); only photos that match a deleted one exactly (same MD5) and don't exist anywhere else on the NAS are affected. Everything else on the new device is uploaded as usual. If there are very many, the mass-delete safety check pauses first and asks you to confirm.

## Safety nets

- Nothing is erased outright. On the NAS, deleted files go to the shared folder's **Recycle Bin**
  (turn it on, see step 1b) and are covered by your **Snapshots**. On Windows, deleted files go to the **Recycle Bin**. On the phone, they go to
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

## Step 1b – Synology NAS (optional, about 5 minutes)

In DSM (the NAS web page):
1. **Control Panel → External Access → QuickConnect:** turn it on and note your **QuickConnect ID**.
2. **Control Panel → Shared Folder:** pick or create the folder for photos (e.g. `photo`).
   **Edit → Enable Recycle Bin.** Set up **Snapshot Replication** on it too, if your model has it.
3. **Control Panel → User & Group → Create:** a user just for PhotoSync, e.g. `photosync`.
   Give it **Read/Write** on that shared folder only. Under **Applications**, allow **File Station**.
   If you use 2-step verification for that user, you enter the code once per device and the device is then remembered.
4. Optional but faster at home: note the NAS's home address, e.g. `http://192.168.1.20:5000`
   (Control Panel → Network). PhotoSync tries it first and uses QuickConnect when you're away.

The apps use the folder `/photo/PhotoSync` by default. Use the same folder on the PC and the phone.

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
- `PhotoSync-x.y.z.exe` for the PC (e.g. `PhotoSync-1.4.9.exe`)
- `PhotoSync-x.y.z.apk` for the phone

The version number in the file name also shows in the apps (phone: bottom of the side menu; PC: at the top of its window).

> Anything built **before** you added the secrets in step 2 uses a throwaway key, and its phone
> sign-in won't work. Re-run the newest **Build** (Actions → Build → Re-run all jobs), or ask for a new release.

## Step 4 – Windows

1. Download and run **PhotoSync-Setup-x.y.z.exe** from Releases. Choose the installation directory (including another drive), and optionally create a desktop shortcut. The installer is not code-signed.
2. Open PhotoSync. In **Folders**, select the local photo folder, optional FoneSync folder, and an empty application-data folder if you are setting up a new PC. These must be separate, non-overlapping locations. Existing settings and databases remain in their original data folder.
3. In **Synology NAS**, enable the NAS and use the same QuickConnect ID, account and remote folders as the phone and tablet. Enter the password and, if required, the 2-step code. In **Cloud accounts**, enable Google Drive or Proton only if wanted; select the Google desktop OAuth JSON or Proton executable if needed. Save settings.
4. On **Sync & activity**, click **Preview** and inspect the activity. Then click **Sync now**, or **Start background** with the Windows login option selected.
5. Before upgrades, pause background sync and close the app. To migrate from the older console edition, stop its background sync, close it, and rename the old executable in `%LOCALAPPDATA%\PhotoSync\bin` to `PhotoSync-old.exe` (do not delete settings or state). Then run the installer. The GUI will reuse the existing data. Do not run the old and new editions together.

The Windows uninstaller removes the installed application and its shortcuts, not the photo/document libraries or app data. To change the location of existing sync history or an existing library, a separate migration is needed; the GUI deliberately rejects these changes rather than interpreting an empty folder as a deletion.

CLI commands remain available from an existing terminal: `PhotoSync.exe sync`, `PhotoSync.exe sync --dry-run`, `PhotoSync.exe status`, and `PhotoSync.exe run`.

> Don't choose a PC folder inside another sync application's folder. Two sync engines acting on the same files can conflict.

### Windows synchronization progress

The **Sync & activity** screen shows separate PhotoSync and FoneSync progress: completed and pending changes, failed operations, uploaded/downloaded files and bytes, estimated remaining planned bytes, and counts already matching when each target was scanned. The sidebar shows the current target and file. Counts update after each completed file or operation, not during individual byte transfers; a target being scanned has no known total yet. The last pass remains visible when idle. Preview mode does not replace actual sync progress. Statistics are per target (the same file transferred to two targets counts twice), not a count of unique photos across devices.

### Windows gallery and FoneSync browser

The Windows desktop now uses Qt with the Android PhotoSync palette, docked rounded navigation, dark/light themes and gallery controls. Pictures, Videos, Favourites, Recently added, Imported, Albums and Screenshots open the same locally synchronized photo library. Search by file or album name, choose a date group, adjust thumbnail sizes, or open the viewer for full-screen photos, slideshow, details and video playback on supported Windows codecs. Favourites stay local to this PC; dates currently use file modification times. Unsupported formats can be opened with their normal Windows application.

Drag photos or videos from Windows File Explorer onto the gallery, or choose **Import**. Unless an album is open or a drop targets an album tile, files go into the existing `DCIM/Camera` folder. Choose **Albums → New album** to create and open a named folder under the existing `DCIM` root; drop into that album to import there. Empty new folders appear in the Windows album list, and their files synchronize when added. Empty folders by themselves are not synchronized by the file-based engine. **Imported** is a virtual Windows-only gallery view, ordered newest import first, independent of capture dates; it remembers successful imports across restarts without making extra photo copies or a separate Imported storage folder. It only lists matching files still present at their recorded paths. **Recently added** also includes files downloaded by synchronization.

Original files remain where they are, timestamps are preserved, identical files at the destination are skipped, and different files with the same name receive a numbered filename. The next enabled photo sync uploads the new copies normally; no extra NAS shared folder or account is created. Drop individual media files (multiple at once is supported), not directories or web links. The import operation uses the synchronization lock and stages each copy before publishing it, so an incomplete copy cannot be uploaded. If an active sync holds the lock, retry when it finishes. If Windows blocks dragging between processes with different privilege levels, open PhotoSync normally rather than as administrator, or use Import.

Right-click a photo to open it, open its containing folder, copy its path, toggle favourites, see details, or confirm a recoverable deletion. Right-click an album to open it, import into it, or open its folder; right-click empty gallery space for import, New album, Refresh and the PhotoSync recycle bin. Deleted media are moved to a hidden `.photosync-trash` recovery folder on the same local drive under the sync lock; the next sync handles the removal using existing safety rules. Album deletion and permanent purge are intentionally not offered in these menus. Windows uses the new PhotoSync icon for the window, executable, installer and shortcuts; pin the app via the Windows taskbar or Start menu. An old cached icon may require unpinning and repinning after upgrading.

**Album colours and icons:** choose a colour (including a custom colour), a built-in or typed emoji, and optionally an existing picture as the album cover in Windows. Choose these when creating a new album, or right-click an existing album and select **Album colour and icon**. Right-click a photo to use it as its album cover. Android's existing appearance editor shares the same metadata after upgrading both clients. Existing Android appearance settings are seeded when there is no shared record. The selected cover is a relative filename in the same album, not a second copy of the photo. The most recent recorded edit wins per album, with a deterministic device-ID tie break; a reset is also a shared edit. The hidden NAS directory `.photosync-album-styles` contains per-device appearance records; it is excluded from the ordinary media inventory and does not change the existing NAS fingerprint index or deletion rules. Metadata sync requires the same enabled photo NAS library and a real sync pass; preview never publishes it. Empty albums are still local until they contain synced photos, and a cover that isn't available locally falls back to the normal thumbnail. Older clients ignore shared appearance metadata.

Right-click a photo and select **Details**, or use Details in the viewer, for its local file information, resolution, megapixels, EXIF capture date, camera and lens, exposure settings, and GPS coordinates when recorded. Missing EXIF is explicitly distinguished from the gallery's estimated date. The details are read locally, without modifying the file or querying a location service; they can be copied to the clipboard. Video details currently show file properties rather than video codec metadata.

Windows gallery navigation uses coloured icon chips inspired by Android and a softer dark theme. Windows and Android photo grids have rounded thumbnail corners; original image files are unchanged. Drag a photo out of the Windows gallery to File Explorer or another app that accepts file drops to copy the original file (never move it). Existing albums remain in their current paths; new albums default to DCIM. In **Sync & activity**, choose **Export activity (.txt)** to save the current and rotated logs and the last preview. Logs may contain private filenames and paths; review before sharing. NAS getinfo replies without sufficient metadata are not treated as proof of deletion; a complete independent directory listing must confirm absence before a local removal can proceed.

The photo viewer supports mouse-wheel zoom, visible zoom in/out controls, drag-to-pan, fit-to-window and a 100% decoded-preview view. Images are decoded up to 6000 pixels on either side to limit memory use; open the original for larger full-resolution images.

In **Sync & activity**, choose **Review deletions** for large deletion plans. The dialog specifies how many files will be removed from Windows and the connected target. Review the paths and tick the acknowledgment before confirming. The exact deletion token and existing safety check are unchanged. Settings navigation stays available during a manual operation, while saving and editing remain disabled until it completes.

**Settings → Devices** reads the device records from the configured NAS libraries. Updated Windows and Android clients report a separate random installation ID, name/model, platform, last contact and recent successful NAS deletion records in the hidden `.photosync-devices` directory. No NAS authentication tokens are shared, and the original fingerprint index remains unchanged. Windows deletion reviews match the path, size, MD5 and timestamp of the deletion note to a device's reported record; ambiguous, missing, older or external deletions remain unknown. Attribution is advisory and identifies the reporting device, not necessarily the original human action. Records retain at most 10,000 recent deletion paths per device per library for up to 180 days; the registry is not an access-control list.

Open **FoneSync** in the sidebar for a detailed file list: name, date, type, size and folder. Filter by file type, folder, date or filename, sort by clicking column headers, and select an item for a read-only preview. PDF, images, text, CSV, basic DOCX/PPTX text and XLSX sheet-name previews are supported; other formats open externally. The browser does not index document contents or perform OCR. Browsing and previews do not modify files or sync history. The folder filter shows only the current level; choose a folder to reveal its immediate subfolders, and use **Up** to go back. Ctrl-click, Shift-click, Ctrl+A, or Select all shown select multiple files. In FoneSync, select one or more files and choose **Delete** to move it into the local FoneSync recycle bin (a hidden `.photosync-trash` subfolder on the same drive, excluded from synchronization). Confirm first: deleting a previously synchronized file can propagate to your other devices on the next sync. The original relative paths are preserved in a unique batch recovery folder. Every selection is checked before moving any file, and the entire batch holds one sync lock. If a move fails midway, the app stops and reports the number moved; untouched files remain in the library. Open the bin using **Recycle bin**; a copy can be recovered manually. The application never purges this bin automatically. Remote edits and unsynchronized files may reappear under the existing conflict rules. PDF previews are limited to 32 MB and do not keep the original PDF locked.

Windows is another device in the same shared library, not a new NAS album. The local photo and document folders may already contain files. The separate application-data folder holds only settings, logs and databases. On first setup, choosing a nonempty data parent offers a dedicated empty PhotoSyncData subfolder. Existing synchronization history stays in its current location. Before upgrades, pause background sync and close the application.

## Step 5 – Android (Samsung)

1. Copy `PhotoSync-x.y.z.apk` to the phone (or download it there from the Release page) and open it.
   Allow **Install unknown apps** for your browser or file manager when the phone asks.
2. Open **PhotoSync** and tap **Allow access**. It needs "All files access" to show, move and sync your photos.
3. Tap **⋮ → Sync and settings**:
   1. **Folders:** DCIM and Pictures are already there. **+ Add folder** adds any other folder.
   2. **Google Drive:** tick it and tap **Sign in to Google Drive** (or untick it to use only the NAS).
   3. **Synology NAS:** tick it, fill in QuickConnect ID, home address (optional), user, password,
      folder, then tap **Connect to NAS**. If it asks for a 2-step code, type it and tap Connect again.
   4. **Preview next sync** and read the log at the bottom.
   5. **Save and turn on background sync.**
4. **Important on Samsung:** go to **Settings → Apps → PhotoSync → Battery → Unrestricted**,
   or Samsung may stop the background sync.
5. To update later, install the newer `PhotoSync-x.y.z.apk` over the old one. Settings are kept.
   (This only works once the signing key from step 2 is set up; before that each build has a different key
   and Android refuses to install it over the old one. Uninstall the old app once, then install.)

### Using the gallery

- **☰** (top left) shows or hides the side menu: **Pictures, Videos, Favourites, Recent, Albums,
  Hidden albums, Recycle bin, Sync and settings**. At the bottom you see the sync status and the version.
  On a tablet the menu sits next to your photos; on a phone it slides over them.
- **Size:** pinch the grid, or **⋮ → View size…** (6 sizes, for pictures and albums separately; remembered).
- **Scroll bar:** appears on the right while scrolling and fades away. Drag it to jump; a bubble shows the date.
- **Albums:** one per folder. Long-press an album to **rename, hide or delete** it. **⋮ → Sort albums…**
- **🔍** searches file and album names.
- **Viewer:** swipe, pinch or double-tap to zoom, tap ▶ for videos. At the bottom: **♡ Favourite, Edit, Share,
  Delete, ⋮** (Details, Rotate, Rename, Move/Copy to album, Set as wallpaper, Open with, Slideshow).
- **Long-press** pictures to select several, then **All, Share, Move, Delete, ⋮** (Copy to album, Favourites).
  Photos that are in an album (not in the Camera folder) show a small ▣ in the corner.
- **⋮ → Sort pictures…** (date taken or added, newest or oldest first, name, size) and **⋮ → Group by…** (day,
  month, year). In Albums: **⋮ → Sort albums…** (newest/oldest first, name, most items).
- **⋮ → Slideshow** plays the current list; tap to stop.
- **⟳** syncs now. If **⋮** turns red, something needs attention; see Sync and settings.

### People and things (optional, on the device only)

Open **☰ → People → Turn on** (or the switch in Sync and settings). PhotoSync then looks through your photos in
the background, a batch at a time:
- **People:** faces are grouped by similarity. Tap a group and **Add name**. Long-press to rename, join two groups
  that are the same person ("Same person as…"), or hide a group.
- **Things:** each photo gets labels such as Dog, Cat, Beach, Car, Food, Flower. They are translated to Polish on
  the device (Google's offline translator, dictionary downloaded once over Wi-Fi), so "pies" and "dog" both work.
- **Places:** if the camera saved the position in the photo, Android looks up the place names (city, region, country,
  in Polish and English), so "Egypt", "Egipt" or "rzeszow" find those photos.
- **🔍 Search** finds things, people's names, places, files and albums, ignoring Polish letters (ż/z, ó/o…),
  and shows suggestions to tap.
- **Details** in the viewer list the place, people and things found.

Faces and things are found on the phone or tablet; nothing is uploaded, and none of it is synced to Drive, the NAS
or the PC. Only the photo's position is sent to Android's place-name service (to get "Rzeszów" from the numbers).
**Sync and settings → Delete all face and search data** removes it all.

### When it syncs

On the phone: about 30 seconds after a new photo or video appears, when you open the app (if the last sync was over 5 minutes ago), right after you move or delete something, and every 15 minutes anyway. ⟳ syncs straight away. While it syncs, the bottom of the side menu (and the notification) shows e.g. *NAS: uploading 12 of 340 · 1.2 GB of 4.8 GB*. Automatic syncs follow your Wi-Fi / mobile data / roaming settings.

### Online-only photos (save space on the phone)

For lower mobile data use, see [Synology streaming quality and converter setup](streaming/README.md).

In **Sync and settings → On this device**, the recommended preset keeps up to 30 days of recent photos and videos within a shared 20 GB target. It allows up to 10 GB of temporary viewing data and aims to leave 15 GB free. These limits are per phone. Pins, locked files, unsynced items and previews can take additional space. The reserve pauses original downloads when space is low.

Applying the preset enables **Free space after verified sync**. After a successful sync outside migration mode, eligible originals can be replaced by small previews once their copies on the configured photo destinations have been verified. A separate NAS-to-Proton job is outside these checks. If a preview is unavailable the app retries later. Migration leaves existing phone originals in place.

Browse previews in PhotoSync offline. Open an older photo to fetch it at full resolution. NAS videos stream in sections as you watch or seek. Temporary copies are evicted least recently used first and Android may clear them sooner. Use **Keep on device** before going offline and wait for the full file to download. Favourites can also be kept offline.

Freeing local space preserves the synced item. Using **Delete** on a synced item can remove it from other devices and destinations on the next two-way sync.

The NAS card also has **Name to show** (e.g. ZGamer), used in the status line instead of "NAS".

### Selecting many

Hold a picture, then keep your finger down and slide across others to select them all (slide back to unselect; hold near the top or bottom edge to scroll). Once you're selecting, a sideways swipe across pictures selects too, no hold needed; swiping up and down still scrolls. Starting on an already selected picture unselects instead. The circle next to a day ("Today") selects that whole day. While selecting, the bar at the bottom has Create (collage, GIF, PDF, ZIP), Share, Move, Delete and More; **All** and **Cancel** are at the top.

### Export to PDF or ZIP

Select pictures → ⋮ → **Export as PDF…** (one page per photo: fitted on A4 or a page the size of the photo; high / medium / small file) or **Export as ZIP** (the original files, strongest compression; note that photos and videos are already compressed, so a ZIP is only slightly smaller). Saved in Downloads/PhotoSync, then Share or Open. Online-only photos are downloaded first.

### Drawing (S Pen or finger)

In the viewer tap **Draw** (or Edit → *Draw*). Pick a colour, then Pen, Highlighter or Eraser, and the size. With the S Pen, pressing harder makes the pen line thicker. *Finger: off* makes only the S Pen draw, so a resting hand leaves no marks. ↶ Undo and Clear only touch your drawing, never the photo. Save keeps a copy (or replaces the original, which goes to the Recycle bin).

### Album colour and icon

Hold an album → **Colour and icon…** (or ⋮ inside the album): pick a colour, an emoji, or one of its pictures as the icon. The album tile gets the coloured frame and emoji, and every picture in that album shows the icon in its top-right badge, so you can tell in Pictures where each photo lives. In the viewer, ⋮ → *Use as album icon* does it in one tap. Kept on this device.

### Picture size and Recycle bin

On a tablet there's a size slider at the top right (left = smaller, right = bigger); on a phone, pinch the grid. The size is remembered on this device only and never synced. The Recycle bin keeps deleted items for 90 days by default; change it with ⏱ in the Recycle bin (30 days to 1 year, or until you empty it).

### Backup icon

A **green circle with ✓** in the bottom-left corner of a picture means it's uploaded and saved in the cloud (on every place you turned on: Google Drive and/or the NAS). A grey **↑** means it's waiting for the next sync. No icon means the picture isn't in a synced folder. The viewer shows the same as a green **☁ ✓ Saved** at the top; tap it for details.

### Clean up, Locked album, tags

- **Clean up** (side menu) looks for exact copies, look-alike shots taken close together, blurry and very dark photos, videos over 100 MB and screenshots. Tap a card to review. In copies and look-alikes the best one in each row is kept and the rest are ticked; tap a picture to change, hold it to view it big. Nothing is deleted until you press the button, and deleted items go to the Recycle bin (90 days unless you change it).
- **Locked album** (side menu, or ⋮ → *Move to Locked album* in the viewer or a selection) opens only with your fingerprint, face or screen lock and locks again a minute after you leave. Locked items don't appear in the gallery, search, People or other apps, and screenshots of them are blocked. Backup is on by default: they're kept in a `Locked` folder on Google Drive / the NAS / your PC (note: on the PC that folder is a normal folder). Turn it off with ⚙ in the Locked album; the copies elsewhere then go to their Recycle Bins.
- **Tags and notes**: viewer ⋮ → *Tags and note…*, or select several → ⋮ → *Add tag…*. Search finds tags and note text. They're shown in Details.
- **Screenshots** has its own entry in the side menu.

### Mobile data

In **Sync and settings → Background sync**: Wi-Fi only by default. **Also sync over mobile data** and
**Also while roaming abroad** are separate switches. **Sync now** always uses any connection.

Deleting in PhotoSync moves the photo to its Recycle bin, and the next sync removes it from
Drive, the NAS and the PC (into their recycle bins). Restoring brings it back everywhere.
Moving a photo to another album moves it everywhere without uploading it again.

The phone syncs about every **15 minutes**, the shortest interval Android allows for background work.
By default it syncs only on Wi-Fi.

## First sync – recommended order

1. Set up the **phone first** and let it fill the empty Drive/NAS folder.
   Do the first NAS sync **at home** with the home address set, because QuickConnect is much slower for a big first upload.
2. Then set up the PC with an **empty** PC folder. It downloads everything, in the same
   `DCIM/…` and `Pictures/…` folders as on the phone.
3. If both sides already have the same photos, that's fine too. Identical files are just recorded, not copied.
   Files with the same name but different content become "conflict" pairs (both kept), so check the preview first.

## Good to know

- On the PC, put new photos inside `DCIM\\…` or `Pictures\\…` (or another folder the phone syncs)
  if you want them on the phone too. Other PC folders are synced with Drive and the NAS, but the phone leaves them alone.
- The NAS computes fresh checksums for transfers. Unchanged files use cached fingerprints during normal scans.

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
windows/              cli.py + photosync/ (engine, Google Drive client, Synology client, local folder, state).
                      Python, no extra packages.
windows/tests/        sync simulations, a simulated Google Drive and a simulated Synology; run on every build
android/              Android project (Java): gallery/ (the gallery screens), DriveClient, NasClient, SyncWorker.
                      The sync rules in app/src/main/java/dev/photosync/app/core/Sync.java
                      match windows/photosync/engine.py one-to-one.
.github/workflows/    build.yml (tests + .exe + .apk + Releases), create-signing-key.yml
```

Open-source parts: FaceNet face model (weights from David Sandberg's facenet, MIT licence, via the deepface library,
MIT licence; built by `tools/make_facenet_tflite.py`), Google ML Kit image labeling and face detection, TensorFlow Lite.

To make a new release, push a tag: `git tag v1.0.1 && git push origin v1.0.1`.
