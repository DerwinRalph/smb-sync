//! Video shrinker for SMB Sync photo backup (step 3 of docs/PHOTO_BACKUP_PLAN.md).
//!
//! Reads videos from the backup folder (`source`) and writes 1080p HEVC copies to a separate folder
//! (`output`), mirroring the folder layout. The originals are only ever read. Every result is recorded
//! in `output/.shrinker/manifest.jsonl` together with the original's size, time and SHA-256, so the phone
//! can later prove its file is the same before swapping it for the smaller copy.

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fs;
use std::io::{BufRead, Read, Write};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

pub mod live;

pub const STATE_DIR: &str = ".shrinker";

// ------------------------------------------------------------------ config

#[derive(Debug, Clone)]
pub struct Config {
    pub source: PathBuf,
    pub output: PathBuf,
    pub interval_minutes: u64,
    /// A file must be unchanged for this long before it is touched (it may still be arriving).
    pub min_age_secs: u64,
    /// A copy is kept only if it saves at least this fraction of the original's size.
    pub min_saving: f64,
    pub ffmpeg: String,
    pub ffprobe: String,
}

/// Reads `key = value` lines; `#` starts a comment.
pub fn parse_config(text: &str) -> Result<Config, String> {
    let mut m = HashMap::new();
    // Notepad and Windows PowerShell may start the file with a byte-order mark.
    let text = text.trim_start_matches('\u{feff}');
    for (i, line) in text.lines().enumerate() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let (k, v) = line.split_once('=').ok_or(format!("line {}: expected key = value", i + 1))?;
        m.insert(k.trim().to_lowercase(), v.trim().trim_matches('"').to_string());
    }
    let need = |k: &str| m.get(k).filter(|v| !v.is_empty()).cloned().ok_or(format!("missing '{k}' in config"));
    let num = |k: &str, d: f64| -> Result<f64, String> {
        m.get(k).map(|v| v.parse::<f64>().map_err(|_| format!("'{k}' must be a number"))).unwrap_or(Ok(d))
    };
    Ok(Config {
        source: PathBuf::from(need("source")?),
        output: PathBuf::from(need("output")?),
        interval_minutes: num("interval_minutes", 10.0)?.max(1.0) as u64,
        min_age_secs: (num("min_age_minutes", 2.0)? * 60.0).max(0.0) as u64,
        min_saving: num("min_saving_percent", 20.0)?.clamp(0.0, 90.0) / 100.0,
        ffmpeg: m.get("ffmpeg").cloned().unwrap_or_else(|| "ffmpeg".into()),
        ffprobe: m.get("ffprobe").cloned().unwrap_or_else(|| "ffprobe".into()),
    })
}

/// Refuses setups where writing to `output` could touch the originals.
pub fn check_paths(cfg: &Config) -> Result<(PathBuf, PathBuf), String> {
    let src = fs::canonicalize(&cfg.source).map_err(|e| format!("source folder {}: {e}", cfg.source.display()))?;
    if !src.is_dir() {
        return Err(format!("source {} is not a folder", src.display()));
    }
    fs::create_dir_all(&cfg.output).map_err(|e| format!("can't create output folder {}: {e}", cfg.output.display()))?;
    let out = fs::canonicalize(&cfg.output).map_err(|e| format!("output folder: {e}"))?;
    if out == src || out.starts_with(&src) || src.starts_with(&out) {
        return Err(format!(
            "output folder {} must be outside the source folder {} (and not contain it)",
            out.display(),
            src.display()
        ));
    }
    Ok((src, out))
}

// ------------------------------------------------------------------ files

pub fn is_video(name: &str) -> bool {
    let ext = name.rsplit_once('.').map(|(_, e)| e.to_lowercase()).unwrap_or_default();
    matches!(ext.as_str(), "mp4" | "mov" | "m4v" | "3gp" | "mkv")
}

pub fn mtime_ms(meta: &fs::Metadata) -> u64 {
    meta.modified().ok().and_then(|t| t.duration_since(UNIX_EPOCH).ok()).map(|d| d.as_millis() as u64).unwrap_or(0)
}

#[derive(Debug, Clone)]
pub struct Found {
    pub rel: String,
    pub path: PathBuf,
    pub size: u64,
    pub mtime: u64,
}

/// Videos under `root`, skipping dot-files and dot-folders (Samsung ".temp-…", ".trashed-…").
pub fn find_videos(root: &Path) -> Vec<Found> {
    let mut out = Vec::new();
    fn walk(dir: &Path, rel: &str, out: &mut Vec<Found>) {
        let Ok(rd) = fs::read_dir(dir) else { return };
        let mut kids: Vec<_> = rd.flatten().collect();
        kids.sort_by_key(|e| e.file_name());
        for e in kids {
            let name = e.file_name().to_string_lossy().to_string();
            if name.starts_with('.') {
                continue;
            }
            let r = if rel.is_empty() { name.clone() } else { format!("{rel}/{name}") };
            let Ok(meta) = e.metadata() else { continue };
            if meta.is_dir() {
                walk(&e.path(), &r, out);
            } else if meta.is_file() && is_video(&name) {
                out.push(Found { rel: r, path: e.path(), size: meta.len(), mtime: mtime_ms(&meta) });
            }
        }
    }
    walk(root, "", &mut out);
    out
}

pub fn sha256_file(path: &Path) -> std::io::Result<String> {
    let mut f = fs::File::open(path)?;
    let mut h = Sha256::new();
    let mut buf = vec![0u8; 1 << 20];
    loop {
        let n = f.read(&mut buf)?;
        if n == 0 {
            break;
        }
        h.update(&buf[..n]);
    }
    Ok(h.finalize().iter().map(|b| format!("{b:02x}")).collect())
}

// ------------------------------------------------------------------ probing

#[derive(Debug, Clone, Default)]
pub struct Probe {
    pub width: u32,
    pub height: u32,
    pub codec: String,
    pub transfer: String,
    pub primaries: String,
    pub pix_fmt: String,
    pub capture_fps: Option<f64>,
    pub duration: f64,
    pub bitrate: Option<u64>,
}

pub fn parse_probe(json: &str) -> Result<Probe, String> {
    let v: serde_json::Value = serde_json::from_str(json).map_err(|e| format!("bad ffprobe output: {e}"))?;
    let streams = v["streams"].as_array().cloned().unwrap_or_default();
    let vs = streams
        .iter()
        .find(|s| s["codec_type"] == "video" && s["disposition"]["attached_pic"].as_i64().unwrap_or(0) == 0)
        .ok_or("no video stream")?;
    let fmt = &v["format"];
    let tag = |k: &str| fmt["tags"][k].as_str().map(|s| s.to_string());
    Ok(Probe {
        width: vs["width"].as_u64().unwrap_or(0) as u32,
        height: vs["height"].as_u64().unwrap_or(0) as u32,
        codec: vs["codec_name"].as_str().unwrap_or("").to_string(),
        transfer: vs["color_transfer"].as_str().unwrap_or("").to_string(),
        primaries: vs["color_primaries"].as_str().unwrap_or("").to_string(),
        pix_fmt: vs["pix_fmt"].as_str().unwrap_or("").to_string(),
        capture_fps: tag("com.android.capture.fps").and_then(|s| s.parse().ok()),
        duration: fmt["duration"].as_str().and_then(|s| s.parse().ok()).unwrap_or(0.0),
        bitrate: fmt["bit_rate"].as_str().and_then(|s| s.parse().ok()),
    })
}

pub fn probe(cfg: &Config, path: &Path) -> Result<Probe, String> {
    let out = hidden(Command::new(&cfg.ffprobe))
        .args(["-v", "error", "-print_format", "json", "-show_streams", "-show_format"])
        .arg(path)
        .output()
        .map_err(|e| format!("can't run ffprobe: {e}"))?;
    if !out.status.success() {
        return Err(format!("ffprobe failed: {}", String::from_utf8_lossy(&out.stderr).trim()));
    }
    parse_probe(&String::from_utf8_lossy(&out.stdout))
}

#[derive(Debug, PartialEq)]
pub enum Decision {
    /// Make a 1080p copy. `Some(transfer)` for HDR: the copy stays 10-bit HDR with that transfer.
    Encode(Option<String>),
    Keep(String),
}

pub const HLG: &str = "arib-std-b67";
pub const PQ: &str = "smpte2084";

/// Which videos get a 1080p copy. HDR (HLG or PQ) gets a 10-bit HDR copy; slow motion is left alone, and
/// so are videos that are already small or whose colours can't be told for sure.
pub fn decide(p: &Probe) -> Decision {
    if p.capture_fps.map_or(false, |f| f > 60.5) {
        return Decision::Keep("slow-motion video".into());
    }
    if p.width == 0 || p.height == 0 || p.duration <= 0.0 {
        return Decision::Keep("could not read the video's size or length".into());
    }
    let t = p.transfer.as_str();
    let hdr = t == HLG || t == PQ;
    if !hdr && p.primaries == "bt2020" {
        // Wide colours with no HDR tag: unclear how to keep the look, so leave it alone.
        return Decision::Keep("BT.2020 colours without an HDR tag".into());
    }
    let short_side = p.width.min(p.height);
    if short_side <= 1080 && p.codec == "hevc" && p.bitrate.map_or(false, |b| b <= 12_000_000) {
        return Decision::Keep("already 1080p HEVC".into());
    }
    Decision::Encode(if hdr { Some(t.to_string()) } else { None })
}

// ------------------------------------------------------------------ manifest

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Entry {
    /// Path relative to the source (and output) folder, '/' separated.
    pub rel: String,
    pub src_size: u64,
    pub src_mtime: u64,
    pub src_sha256: String,
    /// "shrunk" (a copy is in the output folder), "keep" (left as it is) or "failed".
    pub status: String,
    #[serde(default)]
    pub out_size: u64,
    #[serde(default)]
    pub out_sha256: String,
    #[serde(default)]
    pub reason: String,
    pub at: u64,
}

pub fn manifest_path(out: &Path) -> PathBuf {
    out.join(STATE_DIR).join("manifest.jsonl")
}

/// Latest entry per file (the file is append-only; later lines win).
pub fn load_manifest(path: &Path) -> HashMap<String, Entry> {
    let mut m = HashMap::new();
    if let Ok(f) = fs::File::open(path) {
        for line in std::io::BufReader::new(f).lines().map_while(Result::ok) {
            if let Ok(e) = serde_json::from_str::<Entry>(&line) {
                m.insert(e.rel.clone(), e);
            }
        }
    }
    m
}

pub fn append_manifest(path: &Path, e: &Entry) -> std::io::Result<()> {
    fs::create_dir_all(path.parent().unwrap())?;
    let mut f = fs::OpenOptions::new().create(true).append(true).open(path)?;
    writeln!(f, "{}", serde_json::to_string(e).unwrap())
}

// ------------------------------------------------------------------ encoding

/// The command tested on the real library (see the plan): HEVC on the GPU, at most 1080p on the short
/// side, audio copied untouched, metadata (date, GPS) kept. With `hdr` (the source's transfer, HLG or PQ)
/// the copy is 10-bit Main10 with the BT.2020 / HDR tags set on the frames (hevc_nvenc ignores -color_trc).
pub fn ffmpeg_args(input: &Path, output: &Path, gpu_decode: bool, hdr: Option<&str>) -> Vec<String> {
    let mut a: Vec<String> = vec!["-y".into(), "-hide_banner".into(), "-loglevel".into(), "error".into()];
    if gpu_decode {
        a.extend(["-hwaccel".into(), "cuda".into()]);
    }
    a.extend(["-i".into(), input.to_string_lossy().into()]);
    let scale = "scale='if(gt(iw,ih),-2,min(1080,iw))':'if(gt(iw,ih),min(1080,ih),-2)'";
    let vf = match hdr {
        Some(t) => format!("{scale},setparams=color_primaries=bt2020:color_trc={t}:colorspace=bt2020nc"),
        None => scale.to_string(),
    };
    for s in [
        "-map", "0:v:0", "-map", "0:a?", "-c:v", "hevc_nvenc", "-preset", "p5", "-rc", "vbr", "-cq", "28", "-b:v", "0",
        "-maxrate", "12M", "-bufsize", "24M", "-vf", &vf,
    ] {
        a.push(s.into());
    }
    if hdr.is_some() {
        a.extend(["-pix_fmt", "p010le", "-profile:v", "main10"].map(String::from));
    }
    for s in ["-tag:v", "hvc1", "-c:a", "copy", "-map_metadata", "0", "-movflags", "+faststart", "-f", "mp4"] {
        a.push(s.into());
    }
    a.push(output.to_string_lossy().into());
    a
}

#[cfg(windows)]
pub(crate) fn hidden(mut c: Command) -> Command {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    const BELOW_NORMAL_PRIORITY_CLASS: u32 = 0x0000_4000;
    c.creation_flags(CREATE_NO_WINDOW | BELOW_NORMAL_PRIORITY_CLASS);
    c
}

#[cfg(not(windows))]
pub(crate) fn hidden(c: Command) -> Command {
    c
}

pub(crate) fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

/// Deletes a file only if it lives inside the output folder. The originals can never be removed here.
fn remove_in_output(out: &Path, p: &Path) {
    if p.starts_with(out) {
        let _ = fs::remove_file(p);
    }
}

pub struct Ctx<'a> {
    pub cfg: &'a Config,
    pub src: PathBuf,
    pub out: PathBuf,
    pub log: &'a mut dyn FnMut(&str),
    pub stop: &'a dyn Fn() -> bool,
    /// Live status for the phone; `None` in tests that don't need it.
    pub live: Option<&'a live::Live>,
}

impl Ctx<'_> {
    fn live(&self, f: impl FnOnce(&mut live::Status)) {
        if let Some(l) = self.live {
            l.update(f);
        }
    }
}

/// Counts and sizes over everything in the manifest, for the phone's "saved so far".
pub fn totals(m: &HashMap<String, Entry>) -> live::Totals {
    let mut t = live::Totals::default();
    for e in m.values() {
        match e.status.as_str() {
            "shrunk" => {
                t.shrunk += 1;
                t.original_bytes += e.src_size;
                t.copy_bytes += e.out_size;
            }
            "keep" => t.kept += 1,
            _ => t.failed += 1,
        }
    }
    t
}

/// What a pass would do or did.
#[derive(Debug, Default)]
pub struct Summary {
    pub shrunk: usize,
    pub kept: usize,
    pub failed: usize,
    pub waiting: usize,
    pub to_do: Vec<String>,
    pub saved_bytes: u64,
}

/// One pass over the source folder. With `dry_run` nothing is written; the list of videos that would be
/// processed is returned in `to_do`.
pub fn run_once(ctx: &mut Ctx, dry_run: bool) -> Result<Summary, String> {
    let mpath = manifest_path(&ctx.out);
    let done = load_manifest(&mpath);
    let mut sum = Summary::default();
    let now = now_ms();
    ctx.live(|s| {
        s.state = "scanning".into();
        s.totals = totals(&done);
    });
    let mut todo = Vec::new();
    for f in find_videos(&ctx.src) {
        if let Some(e) = done.get(&f.rel) {
            if e.src_size == f.size && e.src_mtime == f.mtime {
                continue; // already handled this exact version
            }
        }
        if now.saturating_sub(f.mtime) < ctx.cfg.min_age_secs * 1000 {
            sum.waiting += 1;
            continue;
        }
        todo.push(f);
    }
    if dry_run {
        sum.to_do = todo.into_iter().map(|f| f.rel).collect();
        return Ok(sum);
    }
    let total = todo.len();
    for (i, f) in todo.iter().enumerate() {
        if (ctx.stop)() {
            break;
        }
        ctx.live(|s| {
            s.queue = total - i;
            s.pass_total = total;
            s.state = "checking".into();
            s.file = f.rel.clone();
            s.file_size = f.size;
            s.progress = 0.0;
            s.speed = 0.0;
            s.eta_secs = 0;
            s.hdr = false;
            s.file_seconds = 0.0;
        });
        let e = process(ctx, f);
        match e {
            Some(e) => {
                match e.status.as_str() {
                    "shrunk" => {
                        sum.shrunk += 1;
                        sum.saved_bytes += e.src_size.saturating_sub(e.out_size);
                    }
                    "keep" => sum.kept += 1,
                    _ => sum.failed += 1,
                }
                append_manifest(&mpath, &e).map_err(|err| format!("can't write manifest: {err}"))?;
                let t = totals(&load_manifest(&mpath));
                ctx.live(|s| s.totals = t);
            }
            None => sum.waiting += 1,
        }
    }
    ctx.live(|s| {
        s.queue = 0;
        s.file.clear();
        s.file_size = 0;
        s.file_seconds = 0.0;
        s.progress = 0.0;
        s.speed = 0.0;
        s.eta_secs = 0;
        s.hdr = false;
    });
    Ok(sum)
}

/// Runs ffmpeg, reporting progress from its `-progress` output. Returns the last error line on failure.
fn run_ffmpeg(ctx: &mut Ctx, args: Vec<String>, seconds: f64) -> Result<(), String> {
    use std::io::BufReader;
    use std::process::Stdio;
    let mut full = vec!["-nostats".to_string(), "-progress".into(), "pipe:1".into()];
    full.extend(args);
    let mut child = hidden(Command::new(&ctx.cfg.ffmpeg))
        .args(&full)
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|e| format!("can't run ffmpeg: {e}"))?;
    let stderr = child.stderr.take().unwrap();
    let err_reader = std::thread::spawn(move || {
        let mut s = String::new();
        let _ = BufReader::new(stderr).read_to_string(&mut s);
        s
    });
    let (mut done_secs, mut speed) = (0.0, 0.0);
    for line in BufReader::new(child.stdout.take().unwrap()).lines().map_while(Result::ok) {
        if live::parse_progress_line(&line, &mut done_secs, &mut speed) {
            let frac = if seconds > 0.0 { (done_secs / seconds).clamp(0.0, 1.0) } else { 0.0 };
            let eta = if speed > 0.0 { ((seconds - done_secs).max(0.0) / speed) as u64 } else { 0 };
            ctx.live(|s| {
                s.progress = frac;
                s.speed = speed;
                s.eta_secs = eta;
            });
        }
        if (ctx.stop)() {
            let _ = child.kill();
            break;
        }
    }
    let status = child.wait().map_err(|e| e.to_string())?;
    let err = err_reader.join().unwrap_or_default();
    if status.success() {
        Ok(())
    } else {
        Err(err.lines().last().unwrap_or("ffmpeg failed").to_string())
    }
}

/// Handles one video. `None` means "not now" (it changed while we worked, or we were stopped).
fn process(ctx: &mut Ctx, f: &Found) -> Option<Entry> {
    let mut entry = Entry {
        rel: f.rel.clone(),
        src_size: f.size,
        src_mtime: f.mtime,
        src_sha256: String::new(),
        status: "failed".into(),
        out_size: 0,
        out_sha256: String::new(),
        reason: String::new(),
        at: now_ms(),
    };
    let unchanged = || fs::metadata(&f.path).map(|m| m.len() == f.size && mtime_ms(&m) == f.mtime).unwrap_or(false);

    entry.src_sha256 = match sha256_file(&f.path) {
        Ok(h) => h,
        Err(e) => {
            (ctx.log)(&format!("skip {}: can't read it yet ({e})", f.rel));
            return None;
        }
    };
    if !unchanged() {
        return None;
    }
    let p = match probe(ctx.cfg, &f.path) {
        Ok(p) => p,
        Err(e) => {
            entry.reason = e;
            (ctx.log)(&format!("failed {}: {}", f.rel, entry.reason));
            return Some(entry);
        }
    };
    let hdr = match decide(&p) {
        Decision::Keep(why) => {
            entry.status = "keep".into();
            entry.reason = why;
            (ctx.log)(&format!("keep   {} ({})", f.rel, entry.reason));
            return Some(entry);
        }
        Decision::Encode(hdr) => hdr,
    };

    let target = ctx.out.join(f.rel.replace('/', std::path::MAIN_SEPARATOR_STR));
    let dir = target.parent().unwrap().to_path_buf();
    if let Err(e) = fs::create_dir_all(&dir) {
        entry.reason = format!("can't create {}: {e}", dir.display());
        return Some(entry);
    }
    let tmp = dir.join(format!(".{}.part.mp4", target.file_name().unwrap().to_string_lossy()));
    let started = std::time::Instant::now();
    (ctx.log)(&format!(
        "encode {} ({}x{} {}{}, {:.1} MB)",
        f.rel, p.width, p.height, p.codec, if hdr.is_some() { " HDR" } else { "" }, f.size as f64 / 1e6
    ));

    ctx.live(|s| {
        s.state = "encoding".into();
        s.hdr = hdr.is_some();
        s.file_seconds = p.duration;
    });
    let mut err = String::new();
    let mut ok = false;
    for gpu_decode in [true, false] {
        match run_ffmpeg(ctx, ffmpeg_args(&f.path, &tmp, gpu_decode, hdr.as_deref()), p.duration) {
            Ok(()) => {
                ok = true;
                break;
            }
            Err(e) => err = e,
        }
        if (ctx.stop)() {
            break;
        }
    }
    ctx.live(|s| {
        s.state = "checking".into();
        s.progress = 1.0;
    });
    if (ctx.stop)() {
        remove_in_output(&ctx.out, &tmp);
        return None;
    }
    if !ok {
        remove_in_output(&ctx.out, &tmp);
        entry.reason = format!("ffmpeg: {err}");
        (ctx.log)(&format!("failed {}: {}", f.rel, entry.reason));
        return Some(entry);
    }

    // Check the copy before trusting it.
    let check = probe(ctx.cfg, &tmp).and_then(|q| {
        let tol = (p.duration * 0.02).max(1.0);
        if q.codec != "hevc" {
            Err(format!("copy is {} not hevc", q.codec))
        } else if let Some(t) = &hdr {
            if q.transfer != *t || q.primaries != "bt2020" || !q.pix_fmt.contains("10") {
                Err(format!("HDR copy lost its HDR ({} {} {})", q.pix_fmt, q.transfer, q.primaries))
            } else if (q.duration - p.duration).abs() > tol {
                Err(format!("copy is {:.1}s long, original {:.1}s", q.duration, p.duration))
            } else if q.width.min(q.height) > 1080 {
                Err(format!("copy is {}x{}", q.width, q.height))
            } else {
                Ok(q)
            }
        } else if (q.duration - p.duration).abs() > tol {
            Err(format!("copy is {:.1}s long, original {:.1}s", q.duration, p.duration))
        } else if q.width.min(q.height) > 1080 {
            Err(format!("copy is {}x{}", q.width, q.height))
        } else {
            Ok(q)
        }
    });
    if let Err(e) = check {
        remove_in_output(&ctx.out, &tmp);
        entry.reason = e;
        (ctx.log)(&format!("failed {}: {}", f.rel, entry.reason));
        return Some(entry);
    }
    let out_size = fs::metadata(&tmp).map(|m| m.len()).unwrap_or(u64::MAX);
    if out_size as f64 > f.size as f64 * (1.0 - ctx.cfg.min_saving) {
        remove_in_output(&ctx.out, &tmp);
        entry.status = "keep".into();
        entry.reason = format!("1080p copy would only save {:.0}%", 100.0 - out_size as f64 * 100.0 / f.size as f64);
        (ctx.log)(&format!("keep   {} ({})", f.rel, entry.reason));
        return Some(entry);
    }
    if !unchanged() {
        remove_in_output(&ctx.out, &tmp);
        (ctx.log)(&format!("skip {}: it changed while encoding; will retry", f.rel));
        return None;
    }
    // Give the copy the original's date so galleries sort it in the same place.
    if let Ok(fh) = fs::OpenOptions::new().write(true).open(&tmp) {
        let _ = fh.set_modified(UNIX_EPOCH + Duration::from_millis(f.mtime));
    }
    let out_sha = sha256_file(&tmp).unwrap_or_default();
    if let Err(e) = fs::rename(&tmp, &target) {
        remove_in_output(&ctx.out, &tmp);
        entry.reason = format!("can't save {}: {e}", target.display());
        return Some(entry);
    }
    entry.status = "shrunk".into();
    entry.out_size = out_size;
    entry.out_sha256 = out_sha;
    entry.at = now_ms();
    (ctx.log)(&format!(
        "shrunk {}: {:.1} MB -> {:.1} MB in {:.0}s",
        f.rel,
        f.size as f64 / 1e6,
        out_size as f64 / 1e6,
        started.elapsed().as_secs_f64()
    ));
    Some(entry)
}

// ------------------------------------------------------------------ single instance

/// Holds an exclusive lock file for as long as it lives, so two copies never work on the same folder.
pub struct Lock(#[allow(dead_code)] fs::File);

pub fn lock(out: &Path) -> Result<Lock, String> {
    let dir = out.join(STATE_DIR);
    fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
    let mut o = fs::OpenOptions::new();
    o.create(true).write(true);
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        o.share_mode(0);
    }
    o.open(dir.join("lock")).map(Lock).map_err(|_| "another copy of the shrinker is already running".into())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cfg(src: &Path, out: &Path) -> Config {
        parse_config(&format!("source = {}\noutput = {}\n", src.display(), out.display())).unwrap()
    }

    #[test]
    fn config_defaults_and_errors() {
        let c = parse_config("# test\nsource = D:\\A\noutput = \"D:\\B\"\nmin_age_minutes = 0.5\n").unwrap();
        assert_eq!(c.source, PathBuf::from("D:\\A"));
        assert_eq!(c.output, PathBuf::from("D:\\B"));
        assert_eq!(c.min_age_secs, 30);
        assert_eq!(c.interval_minutes, 10);
        assert!((c.min_saving - 0.2).abs() < 1e-9);
        assert!(parse_config("source = x\n").is_err());
        assert_eq!(parse_config("\u{feff}source = a\noutput = b\n").unwrap().source, PathBuf::from("a")); // BOM
        assert!(parse_config("source = x\noutput = y\ninterval_minutes = soon\n").is_err());
    }

    #[test]
    fn output_inside_source_is_refused() {
        let t = std::env::temp_dir().join(format!("shrinktest-paths-{}", std::process::id()));
        let src = t.join("Backup");
        fs::create_dir_all(&src).unwrap();
        assert!(check_paths(&cfg(&src, &src.join("1080p"))).is_err());
        assert!(check_paths(&cfg(&src, &src)).is_err());
        assert!(check_paths(&cfg(&src.join("x"), &t)).is_err()); // missing source
        fs::create_dir_all(src.join("inner")).unwrap();
        assert!(check_paths(&cfg(&src.join("inner"), &src)).is_err()); // output contains source
        assert!(check_paths(&cfg(&src, &t.join("Backup 1080p"))).is_ok());
        fs::remove_dir_all(&t).unwrap();
    }

    #[test]
    fn finds_videos_skipping_hidden_and_temp() {
        let t = std::env::temp_dir().join(format!("shrinktest-find-{}", std::process::id()));
        fs::create_dir_all(t.join("Camera")).unwrap();
        fs::create_dir_all(t.join(".trash")).unwrap();
        for n in ["Camera/a.mp4", "Camera/B.MOV", "Camera/c.jpg", "Camera/.temp-d.mp4", ".trash/e.mp4", "f.mkv"] {
            fs::write(t.join(n), b"x").unwrap();
        }
        let names: Vec<_> = find_videos(&t).into_iter().map(|f| f.rel).collect();
        assert_eq!(names, vec!["Camera/B.MOV", "Camera/a.mp4", "f.mkv"]);
        fs::remove_dir_all(&t).unwrap();
    }

    fn probe_json(w: u32, h: u32, codec: &str, transfer: &str, fps_tag: Option<&str>, br: u64) -> String {
        let tags = fps_tag.map(|f| format!(r#","tags":{{"com.android.capture.fps":"{f}"}}"#)).unwrap_or_default();
        format!(
            r#"{{"streams":[{{"codec_type":"audio","codec_name":"aac"}},{{"codec_type":"video","codec_name":"{codec}","width":{w},"height":{h},"color_transfer":"{transfer}","disposition":{{"attached_pic":0}}}}],
               "format":{{"duration":"12.5","bit_rate":"{br}"{tags}}}}}"#
        )
    }

    #[test]
    fn decisions() {
        let p = |w, h, c, t, f, b| parse_probe(&probe_json(w, h, c, t, f, b)).unwrap();
        assert_eq!(decide(&p(3840, 2160, "hevc", "bt709", Some("30.000000"), 50_000_000)), Decision::Encode(None));
        assert_eq!(decide(&p(1080, 1920, "h264", "bt709", None, 17_000_000)), Decision::Encode(None)); // 1080p H.264 still shrinks a lot
        assert_eq!(decide(&p(3840, 2160, "hevc", HLG, None, 50_000_000)), Decision::Encode(Some(HLG.into()))); // HLG HDR
        assert_eq!(decide(&p(3840, 2160, "hevc", PQ, None, 50_000_000)), Decision::Encode(Some(PQ.into()))); // PQ HDR
        assert!(matches!(decide(&p(1920, 1080, "hevc", HLG, None, 8_000_000)), Decision::Keep(_))); // small HDR stays
        assert!(matches!(decide(&p(3840, 2160, "hevc", HLG, Some("120.000000"), 50_000_000)), Decision::Keep(_))); // HDR slow-mo
        let mut wide = p(3840, 2160, "hevc", "", None, 50_000_000);
        wide.primaries = "bt2020".into();
        assert!(matches!(decide(&wide), Decision::Keep(_))); // BT.2020 without a transfer tag
        assert!(matches!(decide(&p(1920, 1080, "hevc", "bt709", Some("240.000000"), 40_000_000)), Decision::Keep(_))); // slow-mo
        assert!(matches!(decide(&p(1920, 1080, "hevc", "bt709", None, 8_000_000)), Decision::Keep(_))); // already small
        let q = p(2160, 3840, "hevc", "bt709", Some("60.000000"), 1);
        assert_eq!((q.width, q.height, q.capture_fps, q.duration), (2160, 3840, Some(60.0), 12.5));
    }

    #[test]
    fn manifest_round_trip_latest_wins() {
        let t = std::env::temp_dir().join(format!("shrinktest-man-{}", std::process::id()));
        let m = manifest_path(&t);
        let mut e = Entry {
            rel: "Camera/a.mp4".into(), src_size: 10, src_mtime: 5, src_sha256: "ab".into(), status: "failed".into(),
            out_size: 0, out_sha256: String::new(), reason: "x".into(), at: 1,
        };
        append_manifest(&m, &e).unwrap();
        e.status = "shrunk".into();
        e.out_size = 3;
        append_manifest(&m, &e).unwrap();
        let got = load_manifest(&m);
        assert_eq!(got.len(), 1);
        assert_eq!(got["Camera/a.mp4"], e);
        fs::remove_dir_all(&t).unwrap();
    }

    #[test]
    fn ffmpeg_command_matches_the_tested_one() {
        let a = ffmpeg_args(Path::new("in.mp4"), Path::new("out.mp4"), true, None).join(" ");
        assert!(a.contains("-hwaccel cuda -i in.mp4"));
        assert!(a.contains("-c:v hevc_nvenc -preset p5 -rc vbr -cq 28 -b:v 0 -maxrate 12M -bufsize 24M"));
        assert!(a.contains("-c:a copy -map_metadata 0 -movflags +faststart"));
        assert!(!a.contains("use_metadata_tags")); // writes the date twice
        assert!(a.ends_with("out.mp4"));
        assert!(!ffmpeg_args(Path::new("i"), Path::new("o"), false, None).join(" ").contains("hwaccel"));
        assert!(!a.contains("p010le"));
        let h = ffmpeg_args(Path::new("i"), Path::new("o"), true, Some(HLG)).join(" ");
        assert!(h.contains(",setparams=color_primaries=bt2020:color_trc=arib-std-b67:colorspace=bt2020nc"));
        assert!(h.contains("-pix_fmt p010le -profile:v main10"));
    }
}

// ------------------------------------------------------------------ program

fn stamp() -> String {
    // UTC "YYYY-MM-DD HH:MM:SS" without extra crates (civil-from-days).
    let s = now_ms() / 1000;
    let (days, rem) = ((s / 86_400) as i64, s % 86_400);
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = yoe + era * 400 + if m <= 2 { 1 } else { 0 };
    format!("{y:04}-{m:02}-{d:02} {:02}:{:02}:{:02} UTC", rem / 3600, rem % 3600 / 60, rem % 60)
}

const USAGE: &str = "video-shrinker: makes 1080p copies of backed-up videos. Never changes the originals.

  shrinker [--config FILE] [--once | --dry-run]

  (no option)  keep watching: one pass every interval_minutes
  --once       one pass, then exit
  --dry-run    list the videos a pass would process, write nothing

The config file defaults to shrinker.ini next to the program. Example:
  source = D:\\Photos and Videos\\Backup
  output = D:\\Photos and Videos\\Backup 1080p
  interval_minutes = 10
  min_age_minutes = 2
  min_saving_percent = 20";

/// Shared by the console and background programs. Returns the process exit code.
pub fn cli(args: &[String], console: bool) -> i32 {
    let mut config: Option<PathBuf> = None;
    let (mut once, mut dry) = (false, false);
    let mut it = args.iter().skip(1);
    while let Some(a) = it.next() {
        match a.as_str() {
            "--config" => config = it.next().map(PathBuf::from),
            "--once" => once = true,
            "--dry-run" => dry = true,
            _ => {
                if console {
                    println!("{USAGE}");
                }
                return if a == "--help" || a == "-h" { 0 } else { 2 };
            }
        }
    }
    let config = config.unwrap_or_else(|| {
        std::env::current_exe().ok().and_then(|p| p.parent().map(|d| d.join("shrinker.ini"))).unwrap_or_else(|| "shrinker.ini".into())
    });
    let fail = |msg: String| {
        if console {
            eprintln!("error: {msg}");
        }
        // Without a console the only place to report is a file next to the program.
        let _ = fs::write(config.with_file_name("shrinker-error.txt"), format!("{} {msg}\n", stamp()));
        1
    };
    let text = match fs::read_to_string(&config) {
        Ok(t) => t,
        Err(e) => return fail(format!("can't read config {}: {e}\n\n{USAGE}", config.display())),
    };
    let cfg = match parse_config(&text) {
        Ok(c) => c,
        Err(e) => return fail(e),
    };
    let (src, out) = match check_paths(&cfg) {
        Ok(p) => p,
        Err(e) => return fail(e),
    };
    let _lock = match lock(&out) {
        Ok(l) => l,
        Err(e) => return fail(e),
    };
    let log_path = out.join(STATE_DIR).join("shrinker.log");
    let live = live::Live::default();
    live.update(|s| {
        s.state = "starting".into();
        s.interval_minutes = cfg.interval_minutes;
        s.totals = totals(&load_manifest(&manifest_path(&out)));
    });
    if !dry {
        live::start_writer(live.clone(), out.clone());
    }
    let mut log = |msg: &str| {
        live.line(msg);
        let line = format!("{} {msg}", stamp());
        if console {
            println!("{line}");
        }
        if let Ok(mut f) = fs::OpenOptions::new().create(true).append(true).open(&log_path) {
            let _ = writeln!(f, "{line}");
        }
    };
    let plain = |p: &Path| p.display().to_string().trim_start_matches(r"\\?\").to_string();
    log(&format!("start: {} -> {}{}", plain(&src), plain(&out), if dry { " (dry run)" } else { "" }));
    let stop = || false;
    loop {
        let res = {
            let mut ctx = Ctx { cfg: &cfg, src: src.clone(), out: out.clone(), log: &mut log, stop: &stop, live: Some(&live) };
            run_once(&mut ctx, dry)
        };
        match res {
            Ok(s) if dry => {
                for r in &s.to_do {
                    log(&format!("would process {r}"));
                }
                log(&format!("dry run: {} to process, {} still arriving", s.to_do.len(), s.waiting));
            }
            Ok(s) => {
                if s.shrunk + s.kept + s.failed > 0 || once {
                    log(&format!(
                        "pass done: {} shrunk (saved {:.1} MB), {} kept as is, {} failed, {} waiting",
                        s.shrunk, s.saved_bytes as f64 / 1e6, s.kept, s.failed, s.waiting
                    ));
                }
            }
            Err(e) => log(&format!("pass failed: {e}")),
        }
        if once || dry {
            // Let the phone see the final state of a one-off pass.
            live.update(|s| {
                s.state = "idle".into();
                s.next_scan = 0;
            });
            if once {
                std::thread::sleep(Duration::from_secs(3));
            }
            return 0;
        }
        let wait = Duration::from_secs(cfg.interval_minutes * 60);
        live.update(|s| {
            s.state = "idle".into();
            s.next_scan = now_ms() + wait.as_millis() as u64;
        });
        std::thread::sleep(wait);
    }
}
