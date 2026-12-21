//! Live status for the phone: `output/.shrinker/status.json`, rewritten every couple of seconds with what
//! the shrinker is doing and how busy the PC is. The SMB Sync app reads it over the network.

use serde::Serialize;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

pub const STATUS_FILE: &str = "status.json";

#[derive(Debug, Clone, Default, Serialize)]
pub struct PcStats {
    /// Whole-PC CPU use, 0–100.
    pub cpu: f32,
    pub ram_used: u64,
    pub ram_total: u64,
    /// GPU load and its video-encoder load, 0–100 (None if nvidia-smi is not available).
    pub gpu: Option<f32>,
    pub gpu_encoder: Option<f32>,
    pub gpu_mem_used: Option<u64>,
    pub gpu_mem_total: Option<u64>,
    /// Read and write speed of the drive holding the output folder, bytes per second.
    pub disk_read_bps: u64,
    pub disk_write_bps: u64,
    /// Free space on that drive.
    pub disk_free: u64,
    pub disk_total: u64,
}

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

#[derive(Debug, Clone, Default, Serialize)]
pub struct Status {
    pub version: u32,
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
    pub pc: PcStats,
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

/// Reads PC load. Kept between calls because CPU and disk speeds are measured as a difference.
pub struct Sampler {
    sys: Option<sysinfo::System>,
    disks: Option<sysinfo::Disks>,
    out: PathBuf,
    last: Instant,
    gpu_at: Option<Instant>,
    gpu: (Option<f32>, Option<f32>, Option<u64>, Option<u64>),
}

impl Sampler {
    pub fn new(out: &Path) -> Self {
        let mut sys = sysinfo::System::new().ok();
        if let Some(s) = sys.as_mut() {
            s.refresh_cpu_usage();
            s.refresh_memory();
        }
        Sampler {
            sys,
            disks: sysinfo::Disks::new_with_refreshed_list().ok(),
            out: out.to_path_buf(),
            last: Instant::now(),
            gpu_at: None,
            gpu: (None, None, None, None),
        }
    }

    /// `busy` asks for GPU figures every time; when idle they are refreshed at most once a minute.
    pub fn sample(&mut self, busy: bool) -> PcStats {
        let mut p = PcStats::default();
        let secs = self.last.elapsed().as_secs_f64().max(0.001);
        self.last = Instant::now();
        if let Some(s) = self.sys.as_mut() {
            s.refresh_cpu_usage();
            s.refresh_memory();
            p.cpu = s.global_cpu_usage();
            p.ram_used = s.used_memory();
            p.ram_total = s.total_memory();
        }
        if let Some(d) = self.disks.as_mut() {
            d.refresh(false);
            // The disk whose mount point is the longest prefix of the output folder.
            let out = self.out.display().to_string().trim_start_matches(r"\\?\").to_lowercase();
            if let Some(disk) = d
                .iter()
                .filter(|k| out.starts_with(&k.mount_point().display().to_string().to_lowercase()))
                .max_by_key(|k| k.mount_point().as_os_str().len())
            {
                let u = disk.usage();
                p.disk_read_bps = (u.read_bytes as f64 / secs) as u64;
                p.disk_write_bps = (u.written_bytes as f64 / secs) as u64;
                p.disk_free = disk.available_space();
                p.disk_total = disk.total_space();
            }
        }
        let due = match self.gpu_at {
            None => true,
            Some(t) => busy || t.elapsed() > Duration::from_secs(60),
        };
        if due {
            self.gpu = nvidia_smi();
            self.gpu_at = Some(Instant::now());
        }
        (p.gpu, p.gpu_encoder, p.gpu_mem_used, p.gpu_mem_total) = self.gpu;
        p
    }
}

/// GPU load, encoder load and memory (bytes) from nvidia-smi, which comes with the NVIDIA driver.
fn nvidia_smi() -> (Option<f32>, Option<f32>, Option<u64>, Option<u64>) {
    let out = crate::hidden(Command::new("nvidia-smi"))
        .args(["--query-gpu=utilization.gpu,utilization.encoder,memory.used,memory.total", "--format=csv,noheader,nounits"])
        .output();
    let Ok(o) = out else { return (None, None, None, None) };
    parse_nvidia_smi(&String::from_utf8_lossy(&o.stdout))
}

pub fn parse_nvidia_smi(text: &str) -> (Option<f32>, Option<f32>, Option<u64>, Option<u64>) {
    let line = text.lines().next().unwrap_or("");
    let v: Vec<&str> = line.split(',').map(|s| s.trim()).collect();
    let f = |i: usize| v.get(i).and_then(|s| s.parse::<f32>().ok());
    let mib = |i: usize| f(i).map(|m| (m as u64) * 1024 * 1024);
    (f(0), f(1), mib(2), mib(3))
}

/// Writes the status files every 2 s while working and every 10 s while idle, until the program exits.
/// `disk_of` picks which drive's free space and activity to report.
pub fn start_writer(live: Live, disk_of: PathBuf) {
    std::thread::spawn(move || {
        let mut sampler = Sampler::new(&disk_of);
        loop {
            let busy = live.snapshot().state != "idle";
            let pc = sampler.sample(busy);
            live.update(|s| {
                s.pc = pc;
                s.updated = crate::now_ms();
                s.version = 1;
            });
            for (path, status) in live.files() {
                write_status(&path, &status);
            }
            std::thread::sleep(Duration::from_secs(if busy { 2 } else { 10 }));
        }
    });
}

/// Write then rename, so a reader never sees half a file.
pub fn write_status(path: &Path, status: &Status) {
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
    fn nvidia_smi_output() {
        let (g, e, used, total) = parse_nvidia_smi("64, 38, 1234, 6144\n");
        assert_eq!((g, e), (Some(64.0), Some(38.0)));
        assert_eq!(used, Some(1234 * 1024 * 1024));
        assert_eq!(total, Some(6144 * 1024 * 1024));
        assert_eq!(parse_nvidia_smi(""), (None, None, None, None));
        assert_eq!(parse_nvidia_smi("[N/A], [N/A], 10, 20").0, None);
    }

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
