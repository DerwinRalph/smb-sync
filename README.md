# SMB Sync

Android app that backs up a phone's photos and videos to a PC and keeps folders in sync with shared
folders on a PC over SMB (Windows file sharing), in the spirit of FolderSync. Version 2.4.2.

The app has three tabs: **Photos**, **Folders** and **Settings**.

## Photo backup

- Copies new photos and videos from a phone folder (DCIM by default) to a PC folder, at full quality. Runs every few
  minutes, hours or days, at a set time, soon after new photos (Android watches, the app doesn't keep running), or only
  when started; on Wi-Fi only or while charging if you choose. **Back up now** waits for photos saved seconds ago.
- Never overwrites: a different file with the same name on the PC is kept, the new one becomes `name (2).ext`.
- Names Windows can't store (ending in a space or dot, `CON.jpg`) are kept under a safe name on the PC.
- **Shrink videos** (needs the PC app in `tools/video-shrinker`): after a backup the phone asks the PC to make
  1080p HEVC copies of big videos (HDR kept), shows the progress, then swaps each video on the phone for its
  copy to free space. A video is swapped only when its SHA-256 matches the PC's original, the original is
  still on the PC, and the downloaded copy matches the PC's copy. The phone's original goes to the app's trash
  first. **Stop** cancels the PC's work until **Resume**. Settings choose what to shrink, the quality, and how
  old a video must be before it is swapped.
- **Sync deletions** (optional): a photo deleted on the phone goes to the PC's Recycle Bin, and one deleted on
  the PC goes to the app's trash on the phone. Nothing is deleted when a side can't be read or the other copy
  changed. If many files go at once (20 or more, and over half), or the PC folder has none of them left, nothing is
  deleted until you confirm.
- If the app is closed while it replaces a video, the next backup repairs it.
- Shrunk videos keep what the camera wrote (model, lens, location, time zone): it is taken from the original and put
  into the small copy. **Restore video info** in Settings does the same for
  videos swapped before that existed.
- **Last backed up** shows the files of the most recent backup that copied anything.
- iPhone videos shrink too; their extra spatial-audio track stays only in the original on the PC.
- Moving or renaming a shrunk video on the phone moves its original on the PC the same way (all files, in both
  directions, with Sync deletions on). If it isn't clear which file it was, the original stays where it is.
- After a reinstall the PC's list tells the app which videos are small copies, so they aren't backed up again.
- A folder pair can't use the photo backup's PC folder, whichever share leads to it. A second phone using the same
  folder is noticed: its photos are copied, but nothing is shrunk or deleted until you choose the phone.
- **Recheck** every N days compares every file with the PC again (off while Sync deletions is on).

The app's files on the PC live in a hidden `.smbsync` folder inside the backup folder.

## Problems and log

- Anything wrong shows on the Photos tab or on the folder pair's own card, with a count on the tab icon: the file,
  a short error and what to do. Tap for the details and **Retry**, **Copy details** or **Ignore**. A problem
  disappears once a run no longer has it. Every error has a fixed code (`Err` in `Problems.kt`).
- The log lists each run by step: sent, shrunk, replaced, deleted, skipped and failed. It keeps 30 days.
- **Share log** makes one text file with the phone's and the PC app's logs, versions and settings, without sign-in details.

## Folder sync

- Any number of folder pairs, each with its own settings
- Direction per pair: two-way, phone → PC only, or PC → phone only
- Optional syncing of deletions, with a safety stop if one side suddenly looks empty
- Conflict handling: keep both, newer wins, phone wins, PC wins, or skip
- Schedule: manual, repeat every N minutes/hours/days, or at a set time on chosen weekdays
- Wi-Fi-only and charging-only options
- Exclude folders or name patterns per pair
- Find PCs on the network, browse shares and folders, create folders; pairs follow the saved PC's address and sign-in
- If the PC gets a new address, it is found by its name and offered
- Live transfer stats and a per-pair log

## Build

Open in Android Studio, or from the project root:

```
gradlew assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

Every build is signed with one stable key, so updates install over each other. Put its path in
`local.properties` (kept out of git):

```
smbsync.keystore=D\:/path/to/smbsync.keystore
```

Without it, Android's own debug key is used. `-PtestApp` builds a side-by-side copy with a `.test` suffix.

## Tests

```
gradlew testDebugUnitTest
```

This runs the sync, photo backup, video swap and delete-sync tests. Tests against a real SMB server are skipped unless
`SMB_TEST_HOST` is set; see `tools/smb-test-server/README.md`.

## Code

Everything is in `app/src/main/java/com/example/smbsync/`:

| File | What it holds |
|---|---|
| `SyncEngine.kt` | The sync rules (no Android dependencies) |
| `Smb.kt` | SMB client wrapper around smbj |
| `SyncWorker.kt` | Background runs and scheduling (WorkManager) |
| `Discovery.kt` | Network scan for PCs with file sharing on |
| `Model.kt` | Folder-pair and photo backup settings, storage, log |
| `MainActivity.kt` | The three tabs and permissions |
| `PhotosTab.kt`, `FoldersTab.kt`, `PairScreen.kt`, `SettingsTab.kt`, `LogScreen.kt` | The screens (Jetpack Compose) |
| `Ui.kt`, `Pickers.kt` | Shared rows, cards, icons and dialogs; folder, share and PC pickers |
| `Problems.kt` | Error codes, what is wrong right now, and how a run is logged |
| `PhotoBackup.kt` | Photo backup (copy only) and the notes it leaves for the PC app |
| `Moves.kt` | Following moved files, the PC's list of shrunk videos, folders that must not overlap |
| `VideoSwap.kt` | Swapping videos for the PC's small copies, with checks and the app's trash |
| `DeleteSync.kt` | Sync deletions for photo backup |
| `ShrinkerCard.kt` | The PC app's progress on the Photos tab |

The PC side is `tools/video-shrinker` (Rust): see its README.
