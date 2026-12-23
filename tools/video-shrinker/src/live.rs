//! Live status for the phone: `.smbsync/status.json`, rewritten every 2 s while a video is being shrunk
//! (and once when that stops). The SMB Sync app reads it over the network to show the progress.

use serde::Serialize;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::Duration;

pub const STATUS_FILE: &str = "status.json";

#[derive(Debug, Clone, Default, Serialize)]
pub struct Totals {
    pub shrunk: usize,
    pub kept: usize,
    pub failed: usize,
    /// Size of the originals that have a copy, and of those copies.
    pub original_bytes: u64,
    pub copy_bytes: u64,
}

/// One finished video, for the phone's "Recent" list.
#[derive(Debug, Clone, Default, Serialize)]
pub struct Done {
    pub file: String,
    /// "shrunk", "keep" or "failed".
    pub result: String,
    pub from: u64,
    pub to: u64,
    /// Why it was kept or failed, in a few words.
    pub reason: String,
    pub at: u64,
}

/// One video in the current pass, for the phone's progress list.
#[derive(Debug, Clone, Default, Serialize, PartialEq)]
pub struct PassItem {
    pub file: String,
    /// "waiting", "working", "shrunk", "keep", "failed" or "later" (changed while working; retried next pass).
    pub state: String,
    pub from: u64,
    pub to: u64,
    pub reason: String,
}

/// The part of a pass worth showing: the last few finished videos, the one being worked on, the next few.
pub fn pass_window(items: &[PassItem], current: usize) -> Vec<PassItem> {
    let start = current.saturating_sub(4);
    let end = (current + 5).min(items.len());
    items[start.min(end)..end].to_vec()
}

#[derive(Debug, Clone, Default, Serialize)]
pub struct Status {
    pub version: u32,
    /// This program's own version, for the phone's shared log.
    pub app: String,
    /// When this was written (Unix ms). The phone treats an old value as "not running".
    pub updated: u64,
    /// "starting", "scanning", "encoding", "checking" or "idle".
    pub state: String,
    /// The video being worked on, relative to the backup folder.
    pub file: String,
    pub file_size: u64,
    pub file_seconds: f64,
    pub hdr: bool,
    /// Progress of the current video, 0–1, and how many times faster than real time it is encoding.
    pub progress: f64,
    pub speed: f64,
    pub eta_secs: u64,
    /// Videos left in this pass, counting the current one, and how many the pass started with.
    pub queue: usize,
    pub pass_total: usize,
    /// When the next look at the folder happens while idle (Unix ms).
    pub next_scan: u64,
    pub interval_minutes: u64,
    pub totals: Totals,
    /// The last few log lines, newest last.
    pub recent: Vec<String>,
    /// The last few finished videos in this folder, newest first.
    pub done: Vec<Done>,
    /// Around the current video of this pass (see [`pass_window`]), and how many of the pass are finished.
    pub pass: Vec<PassItem>,
    pub pass_done: usize,
}

/// One status file to keep up to date, with the totals of its own backup folder.
#[derive(Clone, Debug)]
pub struct Target {
    pub status: PathBuf,
    pub totals: Totals,
    pub done: Vec<Done>,
}

/// Shared between the worker and the thread that writes the files.
#[derive(Clone, Default)]
pub struct Live {
    status: Arc<Mutex<Status>>,
    targets: Arc<Mutex<Vec<Target>>>,
    /// The status file of the backup folder being worked on right now.
    current: Arc<Mutex<Option<PathBuf>>>,
}

impl Live {
    pub fn update(&self, f: impl FnOnce(&mut Status)) {
        if let Ok(mut s) = self.status.lock() {
            f(&mut s);
        }
    }
    pub fn snapshot(&self) -> Status {
        self.status.lock().map(|s| s.clone()).unwrap_or_default()
    }
    pub fn set_targets(&self, t: Vec<Target>) {
        *self.targets.lock().unwrap() = t;
    }
    pub fn set_current(&self, status: Option<&Path>) {
        *self.current.lock().unwrap() = status.map(|p| p.to_path_buf());
    }
    /// Adds a finished video to its folder's Recent list (kept to the last 8).
    pub fn finished(&self, status: &Path, d: Done) {
        if let Some(t) = self.targets.lock().unwrap().iter_mut().find(|t| t.status == status) {
            t.done.insert(0, d);
            t.done.truncate(8);
        }
    }

    pub fn set_totals(&self, status: &Path, totals: Totals) {
        if let Some(t) = self.targets.lock().unwrap().iter_mut().find(|t| t.status == status) {
            t.totals = totals.clone();
        }
        self.update(|s| s.totals = totals);
    }

    /// What each status file should say: the folder being worked on gets everything; the others just
    /// see an idle shrinker with their own totals.
    pub fn files(&self) -> Vec<(PathBuf, Status)> {
        let snap = self.snapshot();
        let cur = self.current.lock().unwrap().clone();
        self.targets
            .lock()
            .unwrap()
            .iter()
            .map(|t| {
                let mut s = snap.clone();
                s.totals = t.totals.clone();
                s.done = t.done.clone();
                if cur.as_deref() != Some(t.status.as_path()) && s.state != "idle" && s.state != "starting" {
                    s.state = "idle".into();
                    s.file.clear();
                    s.progress = 0.0;
                    s.queue = 0;
                }
                (t.status.clone(), s)
            })
            .collect()
    }
    pub fn line(&self, msg: &str) {
        self.update(|s| {
            s.recent.push(msg.to_string());
            let n = s.recent.len();
            if n > 6 {
                s.recent.drain(..n - 6);
            }
        });
    }
}

/// Writes the status files every 2 s while a video is being worked on, and once when that stops, so the
/// phone can hide its progress. Nothing is written while the shrinker is idle.
pub fn start_writer(live: Live) {
    std::thread::spawn(move || {
        let mut last_state = String::new();
        loop {
            let state = live.snapshot().state;
            let busy = state != "idle" && state != "starting";
            if busy || state != last_state {
                live.update(|s| {
                    s.updated = crate::now_ms();
                    s.version = 1;
                });
                for (path, status) in live.files() {
                    write_status(&path, &status);
                }
                last_state = state;
            }
            std::thread::sleep(Duration::from_secs(2));
        }
    });
}

/// Write then rename, so a reader never sees half a file.
pub fn write_status(path: &Path, status: &Status) {
    let mut status = status.clone();
    status.app = env!("CARGO_PKG_VERSION").into();
    let status = &status;
    static ONE_AT_A_TIME: Mutex<()> = Mutex::new(());
    let _one = ONE_AT_A_TIME.lock();
    let tmp = path.with_extension("json.tmp");
    if let Ok(json) = serde_json::to_vec_pretty(status) {
        if fs::write(&tmp, json).is_ok() {
            let _ = fs::rename(&tmp, path);
        }
    }
}

/// Reads ffmpeg's `-progress` lines: returns (seconds encoded so far, speed) when a block ends.
pub fn parse_progress_line(line: &str, out_secs: &mut f64, speed: &mut f64) -> bool {
    if let Some(v) = line.strip_prefix("out_time_us=") {
        if let Ok(us) = v.trim().parse::<i64>() {
            *out_secs = us.max(0) as f64 / 1e6;
        }
    } else if let Some(v) = line.strip_prefix("speed=") {
        *speed = v.trim().trim_end_matches('x').trim().parse().unwrap_or(0.0);
    } else if line.starts_with("progress=") {
        return true;
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ffmpeg_progress_lines() {
        let (mut t, mut sp) = (0.0, 0.0);
        assert!(!parse_progress_line("frame=120", &mut t, &mut sp));
        assert!(!parse_progress_line("out_time_us=4000000", &mut t, &mut sp));
        assert!(!parse_progress_line("speed=3.21x", &mut t, &mut sp));
        assert!(parse_progress_line("progress=continue", &mut t, &mut sp));
        assert_eq!((t, sp), (4.0, 3.21));
        parse_progress_line("out_time_us=N/A", &mut t, &mut sp);
        parse_progress_line("speed=N/A", &mut t, &mut sp);
        assert_eq!((t, sp), (4.0, 0.0));
    }

    #[test]
    fn each_folder_gets_its_own_totals_and_only_the_busy_one_sees_progress() {
        let l = Live::default();
        let (a, b) = (PathBuf::from("A/status.json"), PathBuf::from("B/status.json"));
        l.set_targets(vec![
            Target { status: a.clone(), totals: Totals::default(), done: vec![] },
            Target { status: b.clone(), totals: Totals::default(), done: vec![] },
        ]);
        l.finished(&b, Done { file: "Camera/y.mp4".into(), result: "shrunk".into(), from: 10, to: 2, ..Default::default() });
        l.set_totals(&b, Totals { shrunk: 7, ..Default::default() });
        l.set_current(Some(&a));
        l.update(|s| {
            s.state = "encoding".into();
            s.file = "Camera/x.mp4".into();
            s.progress = 0.5;
        });
        let f = l.files();
        assert_eq!((f[0].1.state.as_str(), f[0].1.file.as_str(), f[0].1.totals.shrunk), ("encoding", "Camera/x.mp4", 0));
        assert_eq!((f[1].1.state.as_str(), f[1].1.file.as_str(), f[1].1.totals.shrunk), ("idle", "", 7));
        assert_eq!((f[0].1.done.len(), f[1].1.done[0].file.as_str()), (0, "Camera/y.mp4"));
    }

    #[test]
    fn pass_window_around_current() {
        let items: Vec<PassItem> = (0..12).map(|i| PassItem { file: format!("v{i}"), ..Default::default() }).collect();
        let names = |v: Vec<PassItem>| v.into_iter().map(|p| p.file).collect::<Vec<_>>();
        assert_eq!(names(pass_window(&items, 0)), vec!["v0", "v1", "v2", "v3", "v4"]);
        assert_eq!(names(pass_window(&items, 6)), vec!["v2", "v3", "v4", "v5", "v6", "v7", "v8", "v9", "v10"]);
        assert_eq!(names(pass_window(&items, 11)), vec!["v7", "v8", "v9", "v10", "v11"]);
        assert!(pass_window(&[], 0).is_empty());
    }

    #[test]
    fn recent_lines_are_capped() {
        let l = Live::default();
        for i in 0..10 {
            l.line(&format!("line {i}"));
        }
        let s = l.snapshot();
        assert_eq!(s.recent.len(), 6);
        assert_eq!(s.recent.last().unwrap(), "line 9");
    }
}
