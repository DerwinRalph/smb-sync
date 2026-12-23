# Video shrinker (the SMB Sync PC app)

Watches the photo backup folders on the PC and makes **1080p HEVC copies** of videos in a **separate**
folder, using the NVIDIA GPU (`hevc_nvenc`). The originals are only ever read. The phone then swaps its big
videos for these copies; the originals stay on the PC. It also sends files deleted on the phone to the
Windows Recycle Bin.

## What it does with each video

| Video | Result |
|---|---|
| 4K, 1440p, or 1080p at a high bitrate | 1080p HEVC copy (kept only if it is at least 20 % smaller) |
| HDR (HLG or PQ) | 1080p **10-bit HDR** copy (Main10, same HDR tags); checked to still be HDR before it is kept |
| BT.2020 colours without an HDR tag | left as it is |
| Slow motion (captured or stored above 60 fps) | left as it is |
| ProRes, 4:2:2 and other camera formats | 1080p HEVC like the rest (10-bit stays 10-bit); an MKV stays an MKV |
| Damaged, cut off or empty files | reported as damaged; the original is kept |
| Already 1080p HEVC at 12 Mbit/s or less | left as it is |
| Names starting with a dot (Samsung `.temp-…`, `.trashed-…`) | ignored |
| Changed in the last 2 minutes (still arriving) | waits, then gets another pass once old enough |
| Listed by the phone as just copied (`.smbsync\arrived.tsv`) | no wait: the phone finished copying it |

Copies keep the original's date, recording time, GPS and audio. Sound an MP4 can't hold (PCM) becomes AAC; the extra
spatial-audio track of iPhone videos is left out (the normal track is kept). A video that failed is tried again
once a newer version of this app can handle more. Each copy is checked (HEVC, same length,
at most 1080p) before it gets its real name.

`output\.shrinker\manifest.jsonl` has one line per video: the original's size, time and **SHA-256**, the
result, and the copy's size and SHA-256. The phone uses it to prove its file is the same original before
swapping. `output\.shrinker\shrinker.log` is the activity log.

A failed video's line also has a `code` the phone turns into its error message: VID-01 audio that can't be kept,
VID-02 damaged file, VID-03 conversion failed, VID-04 no space on the PC. The phone's **Retry** leaves
`.smbsync\retry.tsv` (paths of failed videos to try again), which is read once. The log is capped: past 2.5 MB it
becomes `shrinker.old.log`.

`status.json` is rewritten every 2 s while a video is being shrunk (and once when that stops); the SMB Sync
app shows that progress on the Photos tab. Nothing is written while idle.

The table above is the default. The phone's **Settings → Shrink videos** can change it per backup folder
(sent in the marker's `"shrink"` object): only videos bigger than N MB, only above a resolution, shrink to
720p/1080p/1440p, HDR kept / converted to normal (tone-mapped with zscale) / skipped, slow motion on or off,
quality (cq 32 / 28 / 24) and the minimum saving. Results remember the settings they were made with; when the
settings change, the affected videos are looked at again and their copies remade or removed.

Copies the phone has swapped in (`.smbsync\swapped.tsv`) are deleted here and never made again.
A `.smbsync-stop` note cancels the video being made (the half-made copy is removed); the phone's marker
says `"paused": true` until **Resume**.

## Safety

- Refuses to start if the output folder is inside the source folder, or the other way round.
- Never changes a photo or video in the source folder. The only exceptions are files the phone deleted with
  **Sync deletions** on: the phone moves them into `.smbsync\deleted` and lists them in `deleted.tsv`; this app
  puts each back where it was and sends it to the Recycle Bin from there (so Restore works). On drives with
  no Recycle Bin (USB, network) they stay in `.smbsync\deleted`, and the phone deletes them after the days set.
- Marks `.smbsync` hidden, so Windows Photos doesn't show the copies.
- It can only delete its own files (copies, half-made files) inside the output folder.
- Only one copy runs per output folder (lock file).
- ffmpeg runs at below-normal priority, one video at a time.

## For users: the setup

`SMBSyncShrinkerSetup.exe` is all a user needs (plus an NVIDIA GPU). It checks the PC first (graphics card, ffmpeg,
photo backups found), lets you choose the folder, whether it starts with Windows, and, if ffmpeg is missing, whether to
install it (`winget install Gyan.FFmpeg`). No administrator rights. Running a newer setup updates in place and keeps
the choices; it also replaces versions before 2.4, which installed themselves.

1. In the SMB Sync app, turn on **Photo backup**. Its first backup leaves `.smbsync\backup.json` in the PC folder.
2. On the PC, run the setup. The app has no window; its Start menu entry shows what it is doing. Uninstall it from
   **Settings → Apps**; that also offers to remove ffmpeg if the setup installed it. Backups are never touched.
3. Nothing to configure: when it starts it looks through this PC's shared folders (4 levels deep) for backup
   folders with that marker, and skips any the phone has switched off (`"enabled": false`). After that it sleeps until a phone
   leaves a `.smbsync-request` note at the top of a shared folder (written after each backup that copied
   files); Windows reports the note at once and only that backup folder is processed. Folders shared later
   are noticed without a restart. Nothing runs on a timer.

Copies go to `<backup folder>\.smbsync\1080p\`, the live status to `<backup folder>\.smbsync\status.json`.
ffmpeg is found wherever it usually lives (next to the program, PATH, winget, Chocolatey, Scoop, `C:\ffmpeg\bin`),
preferring a build with `hevc_nvenc`.

## Build and run

```powershell
.\installer\build.ps1     # the program and dist\SMBSyncShrinkerSetup.exe; needs Rust and Inno Setup 6.7
cargo build --release     # only the program
```

Make `shrinker.ini` next to the program (or pass `--config FILE`):

```ini
source = D:\Photos\Backup
output = D:\Photos\Backup 1080p
interval_minutes = 1
min_age_minutes = 2
min_saving_percent = 20
```

```powershell
.\target\release\shrinker.exe --dry-run   # list what it would do, write nothing
.\target\release\shrinker.exe --once      # one pass, then exit
.\target\release\shrinker.exe             # keep watching
```

`SMBSyncShrinker.exe` is the same program without a console window; started with options from a terminal
(`--once`, `--dry-run`) it prints there. Startup problems go to `shrinker-error.txt` next to it.

## Tests

```powershell
cargo test --release
```

The end-to-end test generates its own videos with ffmpeg in a temp folder (needs an NVIDIA GPU).
