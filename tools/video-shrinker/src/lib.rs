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

/// State folder used with a custom `output` folder from a config file.
pub const STATE_DIR: &str = ".shrinker";
/// The phone's folder inside each photo backup folder: marker, 1080p copies, shrinker state, live status.
pub const APP_DIR: &str = ".smbsync";
/// Written by the phone into its backup folder on the PC; the shrinker only works on folders that have it.
pub const MARKER: &str = "backup.json";

// ------------------------------------------------------------------ config

#[derive(Debug, Clone)]
pub struct Config {
    /// Only for unusual setups. Normally empty: backup folders are found by their marker (see [`discover`]).
    pub source: Option<PathBuf>,
    /// Where copies go for `source`; empty = `source\.smbsync\1080p`.
    pub output: Option<PathBuf>,
    pub interval_minutes: u64,
    /// A file must be unchanged for this long before it is touched (it may still be arriving).
    pub min_age_secs: u64,
    /// A copy is kept only if it saves at least this fraction of the original's size.
    pub min_saving: f64,
    pub ffmpeg: String,
    pub ffprobe: String,
}

impl Default for Config {
    fn default() -> Self {
        parse_config("").unwrap()
    }
}

/// Reads `key = value` lines; `#` starts a comment. Every setting is optional.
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
    let path = |k: &str| m.get(k).filter(|v| !v.is_empty()).map(PathBuf::from);
    let num = |k: &str, d: f64| -> Result<f64, String> {
        m.get(k).map(|v| v.parse::<f64>().map_err(|_| format!("'{k}' must be a number"))).unwrap_or(Ok(d))
    };
    let cfg = Config {
        source: path("source"),
        output: path("output"),
        // Looking for new videos and marked folders is cheap; encoding only happens when there is something new.
        interval_minutes: num("interval_minutes", 1.0)?.max(1.0) as u64,
        min_age_secs: (num("min_age_minutes", 2.0)? * 60.0).max(0.0) as u64,
        min_saving: num("min_saving_percent", 20.0)?.clamp(0.0, 90.0) / 100.0,
        ffmpeg: m.get("ffmpeg").cloned().unwrap_or_else(|| "ffmpeg".into()),
        ffprobe: m.get("ffprobe").cloned().unwrap_or_else(|| "ffprobe".into()),
    };
    if cfg.output.is_some() && cfg.source.is_none() {
        return Err("'output' needs a 'source'".into());
    }
    Ok(cfg)
}

/// Where one backup folder's originals, copies and shrinker files are.
#[derive(Debug, Clone)]
pub struct Layout {
    pub src: PathBuf,
    /// The 1080p copies, mirroring the folders of `src`.
    pub copies: PathBuf,
    /// Manifest, log and lock.
    pub state: PathBuf,
    /// Live status read by the phone.
    pub status: PathBuf,
}

/// Works out (and creates) the folders for `src`. With no `output`, everything goes inside
/// `src\.smbsync`, which the phone finds on its own. Refuses setups where writing could touch originals.
pub fn layout(src: &Path, output: Option<&Path>) -> Result<Layout, String> {
    let src = fs::canonicalize(src).map_err(|e| format!("backup folder {}: {e}", src.display()))?;
    if !src.is_dir() {
        return Err(format!("{} is not a folder", src.display()));
    }
    let (copies, state, status) = match output {
        None => {
            let app = src.join(APP_DIR);
            (app.join("1080p"), app.join("shrinker"), app.join(live::STATUS_FILE))
        }
        Some(o) => (o.to_path_buf(), o.join(STATE_DIR), o.join(STATE_DIR).join(live::STATUS_FILE)),
    };
    for d in [&copies, &state] {
        fs::create_dir_all(d).map_err(|e| format!("can't create {}: {e}", d.display()))?;
    }
    let copies = fs::canonicalize(&copies).map_err(|e| format!("copies folder: {e}"))?;
    let state = fs::canonicalize(&state).map_err(|e| format!("state folder: {e}"))?;
    if copies == src || src.starts_with(&copies) {
        return Err(format!("copies folder {} can't be or contain the backup folder", copies.display()));
    }
    // Inside the backup folder is only allowed under a dot-folder: those are never scanned as originals,
    // never backed up by the phone and skipped by SMB Sync folder pairs.
    if let Ok(rel) = copies.strip_prefix(&src) {
        let first = rel.components().next().map(|c| c.as_os_str().to_string_lossy().to_string()).unwrap_or_default();
        if !first.starts_with('.') {
            return Err(format!("copies folder {} must be outside the backup folder or in a dot-folder", copies.display()));
        }
    }
    Ok(Layout { src, copies, state, status })
}

/// Paths of the folders this PC shares, from the registry (no admin rights needed).
pub fn shared_folders() -> Vec<PathBuf> {
    let out = hidden(Command::new("reg"))
        .args(["query", r"HKLM\SYSTEM\CurrentControlSet\Services\LanmanServer\Shares"])
        .output();
    out.map(|o| parse_share_paths(&String::from_utf8_lossy(&o.stdout))).unwrap_or_default()
}

pub fn parse_share_paths(reg_output: &str) -> Vec<PathBuf> {
    reg_output
        .lines()
        .filter_map(|l| {
            let rest = &l[l.find("Path=")? + 5..];
            Some(PathBuf::from(rest.split(r"\0").next().unwrap_or("").trim_end()))
        })
        .filter(|p| !p.as_os_str().is_empty())
        .collect()
}

/// Photo backup folders: folders (up to 4 levels inside a shared folder) where the phone left
/// `.smbsync\backup.json`. Nothing outside these is ever read.
pub fn discover(shares: &[PathBuf]) -> Vec<PathBuf> {
    fn walk(dir: &Path, depth: u32, out: &mut Vec<PathBuf>) {
        if dir.join(APP_DIR).join(MARKER).is_file() {
            out.push(dir.to_path_buf());
            return; // a backup folder's own subfolders are photos, not more backups
        }
        if depth == 0 {
            return;
        }
        let Ok(rd) = fs::read_dir(dir) else { return };
        for e in rd.flatten() {
            let name = e.file_name().to_string_lossy().to_string();
            let skip = name.starts_with('.') || name.starts_with('$') || name == "AppData" || name == "System Volume Information";
            if !skip && e.file_type().map(|t| t.is_dir()).unwrap_or(false) {
                walk(&e.path(), depth - 1, out);
            }
        }
    }
    let mut found = Vec::new();
    for s in shares {
        walk(s, 4, &mut found);
    }
    let mut canon: Vec<PathBuf> = found.into_iter().filter_map(|p| fs::canonicalize(p).ok()).collect();
    canon.sort();
    canon.dedup();
    canon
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
    /// Codec of each audio track, in order ("" if ffprobe doesn't know it).
    pub audio: Vec<String>,
    /// Which stream is the video (a cover picture can come first).
    pub video_index: Option<u64>,
    /// Frames per second as stored.
    pub fps: f64,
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
        audio: streams
            .iter()
            .filter(|s| s["codec_type"] == "audio")
            .map(|s| s["codec_name"].as_str().unwrap_or("").to_string())
            .collect(),
        video_index: vs["index"].as_u64(),
        fps: vs["avg_frame_rate"]
            .as_str()
            .and_then(|r| r.split_once('/'))
            .and_then(|(a, b)| Some(a.parse::<f64>().ok()? / b.parse::<f64>().ok()?))
            .filter(|f| f.is_finite())
            .unwrap_or(0.0),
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

/// How HDR videos are handled.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum HdrMode {
    /// 10-bit HDR copy with the same HDR tags.
    Keep,
    /// Ordinary (SDR, 8-bit BT.709) copy, tone-mapped.
    Normal,
    /// Leave HDR videos alone.
    Skip,
}

/// What to shrink and how, as chosen on the phone (stored in the folder's marker under "shrink").
#[derive(Debug, Clone, PartialEq)]
pub struct ShrinkSettings {
    /// Only videos bigger than this (0 = any size).
    pub min_size_mb: u64,
    /// Only videos whose short side is above this many pixels (0 = any).
    pub above: u32,
    /// Copies are at most this many pixels on the short side.
    pub target: u32,
    pub hdr: HdrMode,
    /// Shrink slow-motion (high frame rate) videos too.
    pub slow_motion: bool,
    /// NVENC constant quality: lower is better quality and bigger.
    pub cq: u32,
    /// A copy is kept only if it saves at least this fraction.
    pub min_saving: f64,
}

impl Default for ShrinkSettings {
    fn default() -> Self {
        ShrinkSettings { min_size_mb: 0, above: 0, target: 1080, hdr: HdrMode::Keep, slow_motion: false, cq: 28, min_saving: 0.2 }
    }
}

impl ShrinkSettings {
    /// From the marker's "shrink" object; anything missing or odd keeps its default.
    pub fn from_json(v: &serde_json::Value) -> Self {
        let d = ShrinkSettings::default();
        let o = &v["shrink"];
        let num = |k: &str| o[k].as_u64();
        ShrinkSettings {
            min_size_mb: num("minSizeMb").unwrap_or(d.min_size_mb),
            above: num("above").map(|x| x as u32).unwrap_or(d.above),
            target: num("target").map(|x| x as u32).filter(|t| [720, 1080, 1440].contains(t)).unwrap_or(d.target),
            hdr: match o["hdr"].as_str() {
                Some("normal") => HdrMode::Normal,
                Some("skip") => HdrMode::Skip,
                _ => HdrMode::Keep,
            },
            slow_motion: o["slowMotion"].as_bool().unwrap_or(d.slow_motion),
            cq: match o["quality"].as_str() {
                Some("smaller") => 32,
                Some("higher") => 24,
                _ => d.cq,
            },
            min_saving: num("minSavingPercent").map(|p| (p.min(90) as f64) / 100.0).unwrap_or(d.min_saving),
        }
    }

    /// The settings of a backup folder, from its marker.
    pub fn for_folder(src: &Path) -> Self {
        fs::read_to_string(src.join(APP_DIR).join(MARKER))
            .ok()
            .and_then(|t| serde_json::from_str::<serde_json::Value>(&t).ok())
            .map(|v| ShrinkSettings::from_json(&v))
            .unwrap_or_default()
    }

    /// Recorded with every result; a different key means the video is looked at again. The defaults give
    /// "" so results from before these settings existed still count.
    pub fn key(&self) -> String {
        if *self == ShrinkSettings::default() {
            return String::new();
        }
        format!(
            "s{}-a{}-t{}-h{:?}-m{}-q{}-v{}",
            self.min_size_mb, self.above, self.target, self.hdr, self.slow_motion, self.cq, (self.min_saving * 100.0).round()
        )
    }
}

/// How a copy is made.
#[derive(Debug, PartialEq, Clone)]
pub enum Mode {
    /// Ordinary video.
    Sdr,
    /// Stays HDR with this transfer (HLG or PQ).
    Hdr(String),
    /// HDR made into an ordinary video.
    ToSdr,
}

#[derive(Debug, PartialEq)]
pub enum Decision {
    Encode(Mode),
    Keep(String),
}

pub const HLG: &str = "arib-std-b67";
pub const PQ: &str = "smpte2084";

/// Whether to make a copy of a video of `size` bytes, following the folder's settings.
pub fn decide(p: &Probe, size: u64, s: &ShrinkSettings) -> Decision {
    // Samsung notes the capture rate; iPhones and others just store that many frames.
    if !s.slow_motion && (p.capture_fps.map_or(false, |f| f > 60.5) || p.fps > 65.0) {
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
    if hdr && s.hdr == HdrMode::Skip {
        return Decision::Keep("HDR video".into());
    }
    if s.min_size_mb > 0 && size < s.min_size_mb * 1_000_000 {
        return Decision::Keep(format!("smaller than {} MB", s.min_size_mb));
    }
    let short_side = p.width.min(p.height);
    if short_side < 200 {
        return Decision::Keep("already small".into()); // also below what the GPU can encode
    }
    if s.above > 0 && short_side <= s.above {
        return Decision::Keep(format!("not above {}p", s.above));
    }
    let to_sdr = hdr && s.hdr == HdrMode::Normal;
    if !to_sdr && short_side <= s.target && p.codec == "hevc" && p.bitrate.map_or(false, |b| b <= 12_000_000) {
        return Decision::Keep("already small".into());
    }
    Decision::Encode(if to_sdr {
        Mode::ToSdr
    } else if hdr {
        Mode::Hdr(t.to_string())
    } else {
        Mode::Sdr
    })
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
    /// The settings used ([`ShrinkSettings::key`]); empty = the defaults.
    #[serde(default)]
    pub key: String,
    /// [`ENCODER_VERSION`] when it was handled (0 = before that was recorded).
    #[serde(default)]
    pub ver: u32,
    /// For a failed video, which error the phone shows (see [`error_code`]).
    #[serde(default)]
    pub code: String,
}

/// The phone's error code for a failure: VID-01 audio that can't be kept, VID-02 damaged file,
/// VID-04 no space on this PC, VID-03 anything else.
pub fn error_code(reason: &str) -> &'static str {
    let r = reason.to_lowercase();
    let has = |w: &[&str]| w.iter().any(|x| r.contains(x));
    if has(&["no space left", "not enough space", "os error 112", "disk full"]) {
        "VID-04"
    } else if has(&["its sound"]) {
        "VID-01"
    } else if has(&["ffprobe failed", "invalid data found", "moov atom", "no video stream"]) {
        "VID-02"
    } else {
        "VID-03"
    }
}

pub fn manifest_path(state: &Path) -> PathBuf {
    state.join("manifest.jsonl")
}

/// Latest entry per file (the file is append-only; later lines win).
pub fn load_manifest(path: &Path) -> HashMap<String, Entry> {
    let mut m = HashMap::new();
    // A damaged line costs only itself, never the lines after it.
    for line in read_text(path).unwrap_or_default().lines() {
        if let Ok(e) = serde_json::from_str::<Entry>(line.trim_matches('\0')) {
            m.insert(e.rel.clone(), e);
        }
    }
    m
}

/// Reads a list; bytes damaged by a crash or a bad disk don't make the rest of it unreadable.
fn read_text(path: &Path) -> std::io::Result<String> {
    fs::read(path).map(|b| String::from_utf8_lossy(&b).into_owned())
}

pub fn append_manifest(path: &Path, e: &Entry) -> std::io::Result<()> {
    fs::create_dir_all(path.parent().unwrap())?;
    use std::io::{Seek, SeekFrom};
    let mut f = fs::OpenOptions::new().create(true).append(true).read(true).open(path)?;
    // If the last line was cut short, this one starts on its own line.
    let mut last = [b'\n'];
    if f.metadata()?.len() > 0 {
        f.seek(SeekFrom::End(-1))?;
        f.read_exact(&mut last)?;
    }
    let start = if last[0] == b'\n' { "" } else { "\n" };
    f.write_all(format!("{start}{}\n", serde_json::to_string(e).unwrap()).as_bytes())
}

// ------------------------------------------------------------------ encoding

/// Raised when the encoder learns to handle more videos: ones that failed before get another try.
pub const ENCODER_VERSION: u32 = 3;

/// Which audio tracks go into the copy, and how. Tracks an MP4 can hold are copied untouched, others (like
/// PCM) become AAC. Apple's spatial audio (`apple_apac`, an extra track next to the normal AAC one on
/// iPhones) can't be stored or converted, so it is left out; it stays in the original. An error if that
/// would leave a video that has sound without any. `convert` turns every track into AAC.
pub fn audio_args(audio: &[String], convert: bool) -> Result<Vec<String>, String> {
    let mut a: Vec<String> = Vec::new();
    let mut n = 0;
    for (i, codec) in audio.iter().enumerate() {
        let how: &[&str] = match codec.as_str() {
            "apple_apac" | "" | "unknown" | "none" => continue,
            "aac" | "mp3" | "ac3" | "eac3" | "alac" | "opus" | "flac" if !convert => &["copy"],
            _ => &["aac", "256k"],
        };
        a.extend(["-map".to_string(), format!("0:a:{i}"), format!("-c:a:{n}"), how[0].into()]);
        if let Some(rate) = how.get(1) {
            a.extend([format!("-b:a:{n}"), rate.to_string()]);
        }
        n += 1;
    }
    if n == 0 && !audio.is_empty() {
        return Err(format!("its sound ({}) can't be copied", audio.join(", ")));
    }
    Ok(a)
}

/// The command tested on the real library (see the plan): HEVC on the GPU, at most `target` pixels on the
/// short side, `audio` from [`audio_args`], metadata (date, GPS) kept. HDR copies are 10-bit Main10 with the
/// BT.2020 / HDR tags set on the frames (hevc_nvenc ignores -color_trc); ToSdr tone-maps to BT.709.
pub fn ffmpeg_args(input: &Path, output: &Path, gpu_decode: bool, mode: &Mode, target: u32, cq: u32, p: &Probe, audio: &[String]) -> Vec<String> {
    let mut a: Vec<String> = vec!["-y".into(), "-hide_banner".into(), "-loglevel".into(), "error".into()];
    if gpu_decode {
        a.extend(["-hwaccel".into(), "cuda".into()]);
    }
    a.extend(["-i".into(), input.to_string_lossy().into()]);
    let scale = format!("scale='if(gt(iw,ih),-2,min({target},iw))':'if(gt(iw,ih),min({target},ih),-2)'");
    let vf = match mode {
        Mode::Hdr(t) => format!("{scale},setparams=color_primaries=bt2020:color_trc={t}:colorspace=bt2020nc"),
        Mode::ToSdr => format!(
            "{scale},zscale=t=linear:npl=100,format=gbrpf32le,zscale=p=bt709,tonemap=tonemap=hable:desat=0,\
             zscale=t=bt709:m=bt709:r=tv,format=yuv420p"
        ),
        Mode::Sdr => scale,
    };
    let cq = cq.to_string();
    let video = p.video_index.map_or("0:v:0".to_string(), |i| format!("0:{i}"));
    for s in [
        "-map", &video, "-c:v", "hevc_nvenc", "-preset", "p5", "-rc", "vbr", "-cq", &cq, "-b:v", "0",
        "-maxrate", "12M", "-bufsize", "24M", "-vf", &vf,
    ] {
        a.push(s.into());
    }
    if matches!(mode, Mode::Hdr(_)) {
        a.extend(["-pix_fmt", "p010le", "-profile:v", "main10"].map(String::from));
    } else if matches!(mode, Mode::Sdr) {
        // 4:2:0 always: the GPU can't encode 4:2:2 or 4:4:4 (ProRes, some cameras). 10-bit stays 10-bit.
        if p.pix_fmt.contains("10") || p.pix_fmt.contains("12") {
            a.extend(["-pix_fmt", "p010le", "-profile:v", "main10"].map(String::from));
        } else {
            a.extend(["-pix_fmt", "yuv420p"].map(String::from));
        }
    }
    a.extend(audio.iter().cloned());
    // The copy takes the original's place and name, so an MKV stays an MKV; the others are all MP4-like.
    let mkv = output.extension().is_some_and(|e| e.eq_ignore_ascii_case("mkv"));
    let tail: &[&str] = if mkv {
        &["-map_metadata", "0", "-f", "matroska"]
    } else {
        &["-tag:v", "hvc1", "-map_metadata", "0", "-movflags", "+faststart", "-f", "mp4"]
    };
    a.extend(tail.iter().map(|s| s.to_string()));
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
    /// Where the copies go.
    pub out: PathBuf,
    /// Where the manifest goes.
    pub state: PathBuf,
    /// This folder's live status file.
    pub status: PathBuf,
    /// What to shrink and how (from the folder's marker).
    pub settings: ShrinkSettings,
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
    fn set_totals(&self, t: live::Totals) {
        if let Some(l) = self.live {
            l.set_totals(&self.status, t);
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
    let mpath = manifest_path(&ctx.state);
    let done = load_manifest(&mpath);
    let mut sum = Summary::default();
    let now = now_ms();
    ctx.set_totals(totals(&done));
    ctx.live(|s| s.state = "scanning".into());
    // Videos the phone has swapped for their copies: the copy is on the phone now, so it is removed here
    // and never made again (even if the settings change).
    let swapped = read_swapped(&ctx.src);
    let arrived = read_arrived(&ctx.src);
    let asked = if dry_run { Default::default() } else { take_retries(&ctx.src) };
    if !dry_run {
        hide_app_dir(&ctx.src);
        recycle_phone_deletes(&ctx.src, &mut *ctx.log);
    }
    if !dry_run {
        for rel in &swapped {
            let copy = ctx.out.join(rel.replace('/', std::path::MAIN_SEPARATOR_STR));
            if copy.is_file() {
                remove_in_output(&ctx.out, &copy);
                (ctx.log)(&format!("removed copy {rel} (now on the phone)"));
            }
        }
    }
    let mut todo = Vec::new();
    for f in find_videos(&ctx.src) {
        if swapped.contains(&f.rel) {
            continue;
        }
        if let Some(e) = done.get(&f.rel) {
            // A failed video is tried again after an update that can do more, when the phone asks for it, or
            // when there was no space (there may be now).
            let retry = e.status == "failed" && (e.ver < ENCODER_VERSION || asked.contains(&f.rel) || e.code == "VID-04");
            if !retry && e.src_size == f.size && e.src_mtime == f.mtime && e.key == ctx.settings.key() {
                continue; // already handled this exact version with these settings
            }
        }
        // A video the phone says it finished copying (same size) needs no waiting; others might still be arriving.
        let complete = arrived.get(&f.rel) == Some(&f.size);
        if !complete && now.saturating_sub(f.mtime) < ctx.cfg.min_age_secs * 1000 {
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
    let mut items: Vec<live::PassItem> = todo
        .iter()
        .map(|f| live::PassItem { file: f.rel.clone(), state: "waiting".into(), from: f.size, ..Default::default() })
        .collect();
    for (i, f) in todo.iter().enumerate() {
        if (ctx.stop)() {
            break;
        }
        items[i].state = "working".into();
        let window = live::pass_window(&items, i);
        ctx.live(|s| {
            s.pass = window;
            s.pass_done = i;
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
        let mut e = process(ctx, f);
        if let Some(e) = e.as_mut().filter(|e| e.status == "failed") {
            e.code = error_code(&e.reason).into();
        }
        match &e {
            Some(e) => {
                items[i].state = e.status.clone();
                items[i].to = e.out_size;
                items[i].reason = e.reason.clone();
            }
            None => items[i].state = "later".into(),
        }
        let window = live::pass_window(&items, i);
        ctx.live(|s| {
            s.pass = window;
            s.pass_done = i + 1;
        });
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
                ctx.set_totals(totals(&load_manifest(&mpath)));
                if let Some(l) = ctx.live {
                    l.finished(&ctx.status, live::Done {
                        file: e.rel.clone(), result: e.status.clone(), from: e.src_size, to: e.out_size,
                        reason: e.reason.clone(), at: e.at,
                    });
                }
            }
            None => sum.waiting += 1,
        }
    }
    ctx.live(|s| {
        s.pass.clear();
        s.pass_done = 0;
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
        // The first line is the cause; the later ones only follow from it.
        Err(err.lines().find(|l| !l.trim().is_empty()).unwrap_or("ffmpeg failed").to_string())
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
        key: ctx.settings.key(),
        ver: ENCODER_VERSION,
        code: String::new(),
    };
    let target = ctx.out.join(f.rel.replace('/', std::path::MAIN_SEPARATOR_STR));
    // A copy made earlier with other settings no longer counts.
    let drop_old_copy = |ctx: &Ctx| remove_in_output(&ctx.out, &target);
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
    let settings = ctx.settings.clone();
    let mode = match decide(&p, f.size, &settings) {
        Decision::Keep(why) => {
            drop_old_copy(ctx);
            entry.status = "keep".into();
            entry.reason = why;
            (ctx.log)(&format!("keep   {} ({})", f.rel, entry.reason));
            return Some(entry);
        }
        Decision::Encode(m) => m,
    };
    let hdr_label = match &mode {
        Mode::Hdr(_) => " HDR",
        Mode::ToSdr => " HDR->normal",
        Mode::Sdr => "",
    };

    // The usual way; then without the GPU for reading; then also converting the sound, for odd files.
    let tries = audio_args(&p.audio, false).and_then(|copy| Ok([(true, copy.clone()), (false, copy), (false, audio_args(&p.audio, true)?)]));
    let tries = match tries {
        Ok(t) => t,
        Err(e) => {
            entry.reason = e;
            (ctx.log)(&format!("failed {}: {}", f.rel, entry.reason));
            return Some(entry);
        }
    };
    let dir = target.parent().unwrap().to_path_buf();
    if let Err(e) = fs::create_dir_all(&dir) {
        entry.reason = format!("can't create {}: {e}", dir.display());
        return Some(entry);
    }
    let kind = if f.rel.to_lowercase().ends_with(".mkv") { "mkv" } else { "mp4" };
    let tmp = dir.join(format!(".{}.part.{kind}", target.file_name().unwrap().to_string_lossy()));
    let started = std::time::Instant::now();
    (ctx.log)(&format!(
        "encode {} ({}x{} {}{}, {:.1} MB)",
        f.rel, p.width, p.height, p.codec, hdr_label, f.size as f64 / 1e6
    ));

    ctx.live(|s| {
        s.state = "encoding".into();
        s.hdr = matches!(mode, Mode::Hdr(_));
        s.file_seconds = p.duration;
    });
    let mut err = String::new();
    let mut ok = false;
    for (gpu_decode, audio) in &tries {
        match run_ffmpeg(ctx, ffmpeg_args(&f.path, &tmp, *gpu_decode, &mode, settings.target, settings.cq, &p, audio), p.duration) {
            Ok(()) => {
                ok = true;
                break;
            }
            Err(e) if err.is_empty() => err = e, // the first is about the normal way
            Err(_) => {}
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
        let ten_bit = q.pix_fmt.contains("10");
        if q.codec != "hevc" {
            Err(format!("copy is {} not hevc", q.codec))
        } else if (q.duration - p.duration).abs() > tol {
            Err(format!("copy is {:.1}s long, original {:.1}s", q.duration, p.duration))
        } else if q.width.min(q.height) > settings.target {
            Err(format!("copy is {}x{}", q.width, q.height))
        } else {
            match &mode {
                Mode::Hdr(t) if q.transfer != *t || q.primaries != "bt2020" || !ten_bit => {
                    Err(format!("HDR copy lost its HDR ({} {} {})", q.pix_fmt, q.transfer, q.primaries))
                }
                Mode::ToSdr if ten_bit || q.transfer == HLG || q.transfer == PQ => {
                    Err(format!("normal copy is still HDR ({} {})", q.pix_fmt, q.transfer))
                }
                _ => Ok(q),
            }
        }
    });
    if let Err(e) = check {
        remove_in_output(&ctx.out, &tmp);
        drop_old_copy(ctx);
        entry.reason = e;
        (ctx.log)(&format!("failed {}: {}", f.rel, entry.reason));
        return Some(entry);
    }
    let out_size = fs::metadata(&tmp).map(|m| m.len()).unwrap_or(u64::MAX);
    if out_size as f64 > f.size as f64 * (1.0 - settings.min_saving) {
        remove_in_output(&ctx.out, &tmp);
        drop_old_copy(ctx);
        entry.status = "keep".into();
        entry.reason = format!("{}p copy would only save {:.0}%", settings.target, 100.0 - out_size as f64 * 100.0 / f.size as f64);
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

pub fn lock(dir: &Path) -> Result<Lock, String> {
    fs::create_dir_all(dir).map_err(|e| e.to_string())?;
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

    #[test]
    fn phone_deletes_go_back_home_then_to_the_recycle_bin() {
        let t = std::env::temp_dir().join(format!("shrinktest-recycle-{}", std::process::id()));
        let _ = fs::remove_dir_all(&t);
        let held = t.join(APP_DIR).join("deleted").join("Camera");
        fs::create_dir_all(&held).unwrap();
        fs::create_dir_all(t.join("Camera")).unwrap();
        fs::write(held.join("a.jpg"), "a").unwrap();
        fs::write(held.join("b.jpg"), "b").unwrap();
        fs::write(t.join("Camera").join("b.jpg"), "a new b").unwrap(); // something else took b's place
        fs::write(t.join("Camera").join("keep.jpg"), "k").unwrap();
        fs::write(
            t.join(APP_DIR).join("deleted.tsv"),
            ".smbsync/deleted/Camera/a.jpg\t1\tCamera/a.jpg\n.smbsync/deleted/Camera/b.jpg\t1\tCamera/b.jpg\nCamera/keep.jpg\t1\tCamera/keep.jpg\n",
        )
        .unwrap();
        let mut lines = Vec::new();
        // A stand-in bin that records what it got (so tests leave nothing in the real Recycle Bin).
        let got = std::cell::RefCell::new(Vec::new());
        let n = recycle_with(&t, &mut |m: &str| lines.push(m.to_string()), &|p: &Path| {
            got.borrow_mut().push(p.strip_prefix(&t).unwrap().to_string_lossy().replace('\\', "/"));
            fs::remove_file(p).is_ok()
        });
        assert_eq!(*got.borrow(), vec!["Camera/a.jpg".to_string(), ".smbsync/deleted/Camera/b.jpg".to_string()]);
        assert_eq!(n, 2, "{lines:?}");
        assert!(!t.join("Camera").join("a.jpg").exists());
        assert_eq!(fs::read_to_string(t.join("Camera").join("b.jpg")).unwrap(), "a new b");
        assert!(t.join("Camera").join("keep.jpg").exists(), "a line outside .smbsync/deleted is never acted on");
        assert!(!held.exists());
        assert_eq!(fs::read_to_string(t.join(APP_DIR).join("deleted.tsv")).unwrap(), "");
        fs::remove_dir_all(&t).unwrap();
    }

    #[test]
    fn shell_paths_drop_the_long_path_prefix() {
        let p = fs::canonicalize(std::env::temp_dir()).unwrap();
        let w = String::from_utf16(&shell_path(&p)).unwrap();
        assert!(!w.starts_with(r"\\?\") && w.chars().nth(1) == Some(':'), "{w}");
        assert!(has_recycle_bin(&p));
    }

    #[test]
    fn app_folder_is_hidden() {
        use windows_sys::Win32::Storage::FileSystem::{GetFileAttributesW, FILE_ATTRIBUTE_HIDDEN};
        let t = std::env::temp_dir().join(format!("shrinktest-hide-{}", std::process::id()));
        fs::create_dir_all(t.join(APP_DIR)).unwrap();
        assert!(hide_app_dir(&t));
        let mut w = shell_path(&t.join(APP_DIR));
        w.push(0);
        assert_ne!(unsafe { GetFileAttributesW(w.as_ptr()) } & FILE_ATTRIBUTE_HIDDEN, 0);
        assert!(hide_app_dir(&t)); // already hidden: fine
        assert!(!hide_app_dir(&t.join("none")));
        fs::remove_dir_all(&t).unwrap();
    }

    #[test]
    fn failures_get_a_code() {
        assert_eq!(error_code("its sound (apple_apac) can't be copied"), "VID-01");
        assert_eq!(error_code("ffprobe failed: moov atom not found"), "VID-02");
        assert_eq!(error_code("ffmpeg: Error writing trailer: No space left on device"), "VID-04");
        assert_eq!(error_code("can't create D:\\x: not enough space (os error 112)"), "VID-04");
        assert_eq!(error_code("copy is 1.0s long, original 9.0s"), "VID-03");
    }

    #[test]
    fn retries_are_read_once_and_logs_are_capped() {
        let t = std::env::temp_dir().join(format!("shrinktest-retry-{}", std::process::id()));
        fs::create_dir_all(t.join(APP_DIR)).unwrap();
        fs::write(t.join(APP_DIR).join("retry.tsv"), "Camera/a.mp4\n\nCamera/b.mp4\n").unwrap();
        assert_eq!(take_retries(&t).len(), 2);
        assert!(take_retries(&t).is_empty());
        let l = t.join("shrinker.log");
        fs::write(&l, vec![b'x'; 2_600_000]).unwrap();
        cap_log(&l);
        assert!(!l.exists() && t.join("shrinker.old.log").exists());
        fs::write(&l, "small").unwrap();
        cap_log(&l);
        assert!(l.exists());
        fs::remove_dir_all(&t).unwrap();
    }

    #[test]
    fn audio_tracks() {
        let f = |c: &[&str]| audio_args(&c.iter().map(|x| x.to_string()).collect::<Vec<_>>(), false).map(|a| a.join(" "));
        assert_eq!(f(&["aac"]).unwrap(), "-map 0:a:0 -c:a:0 copy");
        // iPhone: normal sound plus spatial audio, in either order.
        assert_eq!(f(&["aac", "apple_apac"]).unwrap(), "-map 0:a:0 -c:a:0 copy");
        assert_eq!(f(&["", "aac"]).unwrap(), "-map 0:a:1 -c:a:0 copy");
        assert_eq!(f(&["pcm_s16le"]).unwrap(), "-map 0:a:0 -c:a:0 aac -b:a:0 256k");
        assert_eq!(f(&[]).unwrap(), ""); // no sound to begin with
        assert!(f(&["apple_apac"]).is_err()); // never silently mute a video
        assert_eq!(audio_args(&["aac".into(), "apple_apac".into()], true).unwrap().join(" "), "-map 0:a:0 -c:a:0 aac -b:a:0 256k");
    }

    #[test]
    fn reads_arrived_list() {
        let t = std::env::temp_dir().join(format!("shrinktest-arrived-{}", std::process::id()));
        fs::create_dir_all(t.join(APP_DIR)).unwrap();
        fs::write(t.join(APP_DIR).join("arrived.tsv"), "Camera/a.mp4\t123\n../x.mp4\t5\nbad line\nCamera/b c.mp4\t9\n").unwrap();
        let a = read_arrived(&t);
        assert_eq!(a.len(), 2);
        assert_eq!(a.get("Camera/a.mp4"), Some(&123));
        assert_eq!(a.get("Camera/b c.mp4"), Some(&9));
        assert!(read_arrived(&t.join("none")).is_empty());
        fs::remove_dir_all(&t).unwrap();
    }

    #[test]
    fn config_defaults_and_errors() {
        let c = parse_config("# test\nsource = D:\\A\noutput = \"D:\\B\"\nmin_age_minutes = 0.5\n").unwrap();
        assert_eq!(c.source, Some(PathBuf::from("D:\\A")));
        assert_eq!(c.output, Some(PathBuf::from("D:\\B")));
        assert_eq!(c.min_age_secs, 30);
        assert_eq!(c.interval_minutes, 1);
        assert!((c.min_saving - 0.2).abs() < 1e-9);
        let d = Config::default(); // no config file at all is the normal case
        assert_eq!((d.source, d.output, d.min_age_secs), (None, None, 120));
        assert!(parse_config("output = x\n").is_err());
        assert_eq!(parse_config("\u{feff}source = a\n").unwrap().source, Some(PathBuf::from("a"))); // BOM
        assert!(parse_config("interval_minutes = soon\n").is_err());
    }

    #[test]
    fn ffmpeg_found_in_the_usual_places() {
        let t = std::env::temp_dir().join(format!("shrinktest-ff-{}", std::process::id()));
        let exe = if cfg!(windows) { "ffmpeg.exe" } else { "ffmpeg" };
        let local = t.join("Local");
        let gyan = local.join("Microsoft/WinGet/Packages/Gyan.FFmpeg_x/ffmpeg-9.0-full_build/bin");
        let other = local.join("Microsoft/WinGet/Packages/yt-dlp.FFmpeg_x/ffmpeg-n7-win64/bin");
        let on_path = t.join("tools");
        for d in [&gyan, &other, &on_path, &t.join("app")] {
            fs::create_dir_all(d).unwrap();
        }
        for d in [&gyan, &other, &on_path] {
            fs::write(d.join(exe), b"x").unwrap();
        }
        let path_env = std::env::join_paths([on_path.clone(), t.join("missing")]).unwrap().to_string_lossy().to_string();
        let found = ffmpeg_candidates(&t.join("app"), &path_env, Some(&local), None);
        // PATH first, then winget with Gyan's build before others; missing folders ignored.
        assert_eq!(found, vec![on_path.join(exe), gyan.join(exe), other.join(exe)]);
        fs::write(t.join("app").join(exe), b"x").unwrap(); // a copy next to the program wins
        assert_eq!(ffmpeg_candidates(&t.join("app"), &path_env, Some(&local), None)[0], t.join("app").join(exe));
        assert!(ffmpeg_candidates(&t.join("app"), "", None, None).len() >= 1);
        fs::remove_dir_all(&t).unwrap();
    }

    #[test]
    fn note_from_phone_is_noticed_and_points_at_its_backup() {
        let t = std::env::temp_dir().join(format!("shrinktest-note-{}", std::process::id()));
        let share = t.join("Share");
        fs::create_dir_all(share.join("Phone A").join(APP_DIR)).unwrap();
        fs::create_dir_all(share.join("Not a backup")).unwrap();
        fs::write(share.join("Phone A").join(APP_DIR).join(MARKER), "{}").unwrap();
        let stop = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
        let (mut _w, _tx, rx) = watch_for_requests(stop.clone()).unwrap();
        let mut known = Vec::new();
        assert_eq!(watch_shares(&mut _w, &mut known, &[share.clone()]), [share.clone()]);

        // A change inside the share's subfolders doesn't wake us; the note at the top does.
        fs::write(share.join("Phone A").join("IMG_1.jpg"), "x").unwrap();
        fs::write(share.join(REQUEST), "Phone A\n1797000000000\n").unwrap();
        let note = rx.recv_timeout(Duration::from_secs(5)).expect("Windows reported the note");
        assert_eq!(note.file_name().unwrap(), REQUEST);
        assert_eq!(requested_folder(&note).unwrap(), share.join("Phone A"));

        // Stop note: sets the flag at once.
        fs::write(share.join(STOP_NOTE), "stop\n").unwrap();
        let t0 = std::time::Instant::now();
        while !stop.load(std::sync::atomic::Ordering::SeqCst) && t0.elapsed() < Duration::from_secs(5) {
            std::thread::sleep(Duration::from_millis(50));
        }
        assert!(stop.load(std::sync::atomic::Ordering::SeqCst), "stop note noticed");

        // Notes that point outside the share, or at a folder without the phone's marker, are ignored.
        fs::write(share.join(REQUEST), "../elsewhere\n").unwrap();
        assert!(requested_folder(&share.join(REQUEST)).is_none());
        fs::write(share.join(REQUEST), "Not a backup\n").unwrap();
        assert!(requested_folder(&share.join(REQUEST)).is_none());
        fs::write(share.join(REQUEST), "\n").unwrap(); // the share itself, no marker there
        assert!(requested_folder(&share.join(REQUEST)).is_none());
        drop(_w);
        fs::remove_dir_all(&t).unwrap();
    }

    #[test]
    fn folders_shared_later_are_watched_too() {
        let t = std::env::temp_dir().join(format!("shrinktest-later-{}", std::process::id()));
        let (a, b) = (t.join("A"), t.join("B"));
        fs::create_dir_all(&a).unwrap();
        fs::create_dir_all(&b).unwrap();
        let (mut w, _tx, rx) = watch_for_requests(Default::default()).unwrap();
        let mut known = Vec::new();
        let wait = Duration::from_secs(5);
        let drain = || while rx.recv_timeout(Duration::from_millis(400)).is_ok() {};
        watch_shares(&mut w, &mut known, &[a.clone(), t.join("not there")]);
        assert_eq!(known, [a.clone()]);
        assert_eq!(watch_shares(&mut w, &mut known, &[a.clone(), b.clone()]), [b.clone()]);
        fs::write(b.join(REQUEST), "x").unwrap();
        assert_eq!(rx.recv_timeout(wait).unwrap(), b.join(REQUEST));
        drain();
        // The first folder is still watched; one no longer shared isn't, until it is shared again.
        fs::write(a.join(REQUEST), "x").unwrap();
        assert_eq!(rx.recv_timeout(wait).unwrap(), a.join(REQUEST));
        drain();
        assert!(watch_shares(&mut w, &mut known, &[a.clone()]).is_empty());
        fs::write(b.join(REQUEST), "y").unwrap();
        assert!(rx.recv_timeout(Duration::from_millis(800)).is_err());
        assert_eq!(watch_shares(&mut w, &mut known, &[a.clone(), b.clone()]), [b.clone()]);
        fs::write(b.join(REQUEST), "z").unwrap();
        assert_eq!(rx.recv_timeout(wait).unwrap(), b.join(REQUEST));
        drop(w);
        let _ = fs::remove_dir_all(&t);
    }

    #[test]
    fn registry_changes_are_noticed_each_time() {
        use windows_sys::Win32::System::Registry::HKEY_CURRENT_USER;
        let path = format!(r"Software\shrinktest-{}", std::process::id());
        let reg = |args: &[&str]| assert!(hidden(Command::new("reg")).args(args).output().unwrap().status.success());
        let full = format!(r"HKCU\{path}");
        reg(&["add", &full, "/f"]);
        let (tx, rx) = std::sync::mpsc::channel();
        let th = std::thread::spawn(move || {
            let mut n = 0;
            on_key_change(HKEY_CURRENT_USER, &path, || {
                n += 1;
                tx.send(n).unwrap();
                n < 2
            })
        });
        for n in 1..=2 {
            std::thread::sleep(Duration::from_millis(300));
            reg(&["add", &full, "/v", &format!("Share{n}"), "/d", "x", "/f"]);
            assert_eq!(rx.recv_timeout(Duration::from_secs(5)).unwrap(), n);
        }
        th.join().unwrap();
        reg(&["delete", &full, "/f"]);
        // The key Windows keeps its shares in can be watched without admin rights.
        use windows_sys::Win32::System::Registry::*;
        let name: Vec<u16> = r"SYSTEM\CurrentControlSet\Services\LanmanServer\Shares".encode_utf16().chain([0]).collect();
        let mut key: HKEY = std::ptr::null_mut();
        assert_eq!(unsafe { RegOpenKeyExW(HKEY_LOCAL_MACHINE, name.as_ptr(), 0, KEY_NOTIFY, &mut key) }, 0);
        unsafe { RegCloseKey(key) };
    }

    #[test]
    fn phone_switch_in_marker() {
        let t = std::env::temp_dir().join(format!("shrinktest-marker-{}", std::process::id()));
        fs::create_dir_all(t.join(APP_DIR)).unwrap();
        let m = t.join(APP_DIR).join(MARKER);
        fs::write(&m, r#"{"app":"SMB Sync","enabled":true}"#).unwrap();
        assert!(marker_enabled(&t));
        fs::write(&m, r#"{"app":"SMB Sync","enabled":false}"#).unwrap();
        assert!(!marker_enabled(&t));
        fs::write(&m, r#"{"app":"SMB Sync"}"#).unwrap(); // older marker without the switch
        assert!(marker_enabled(&t));
        fs::write(&m, r#"{"enabled":true,"shrinkVideos":false}"#).unwrap(); // backup on, shrinking off
        assert!(!marker_enabled(&t));
        fs::write(&m, r#"{"enabled":true,"shrinkVideos":true,"paused":true}"#).unwrap(); // Stop on the phone
        assert!(!marker_enabled(&t));
        fs::remove_dir_all(&t).unwrap();
    }

    #[test]
    fn layouts_never_put_copies_among_the_originals() {
        let t = std::env::temp_dir().join(format!("shrinktest-paths-{}", std::process::id()));
        let src = t.join("Backup");
        fs::create_dir_all(&src).unwrap();
        let l = layout(&src, None).unwrap(); // default: hidden .smbsync folder
        assert!(l.copies.ends_with(Path::new(".smbsync").join("1080p")));
        assert!(l.status.ends_with(Path::new(".smbsync").join("status.json")));
        assert!(layout(&src, Some(&src.join("1080p"))).is_err()); // visible folder inside the originals
        assert!(layout(&src, Some(&src)).is_err());
        assert!(layout(&src.join("missing"), None).is_err());
        fs::create_dir_all(src.join("inner")).unwrap();
        assert!(layout(&src.join("inner"), Some(&src)).is_err()); // copies folder contains the originals
        assert!(layout(&src, Some(&t.join("Backup 1080p"))).is_ok());
        fs::remove_dir_all(&t).unwrap();
    }

    #[test]
    fn shares_from_registry_and_marker_discovery() {
        let reg = "HKEY_LOCAL_MACHINE\\...\\Shares\r\n    Backup    REG_MULTI_SZ    CATimeout=0\\0CSCFlags=2048\\0Path=D:\\Photos and Videos\\Backup\\0Permissions=860\\0Type=0\r\n    Users    REG_MULTI_SZ    Path=C:\\Users\\0Type=0\r\n";
        assert_eq!(parse_share_paths(reg), vec![PathBuf::from("D:\\Photos and Videos\\Backup"), PathBuf::from("C:\\Users")]);

        let t = std::env::temp_dir().join(format!("shrinktest-disc-{}", std::process::id()));
        let share = t.join("Share");
        for d in ["Phone A/.smbsync", "Phone A/Camera/.smbsync", "Other/x/Phone B/.smbsync", "Plain/Camera", ".hidden/P/.smbsync"] {
            fs::create_dir_all(share.join(d)).unwrap();
        }
        fs::write(share.join("Phone A/.smbsync/backup.json"), "{}").unwrap();
        fs::write(share.join("Phone A/Camera/.smbsync/backup.json"), "{}").unwrap(); // inside a backup: ignored
        fs::write(share.join("Other/x/Phone B/.smbsync/backup.json"), "{}").unwrap();
        fs::write(share.join(".hidden/P/.smbsync/backup.json"), "{}").unwrap();
        let mut found: Vec<String> = discover(&[share.clone()])
            .iter()
            .map(|p| p.file_name().unwrap().to_string_lossy().to_string())
            .collect();
        found.sort();
        assert_eq!(found, vec!["Phone A", "Phone B"]);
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
        let d = ShrinkSettings::default();
        let mb = 1_000_000u64;
        assert_eq!(decide(&p(3840, 2160, "hevc", "bt709", Some("30.000000"), 50_000_000), 40 * mb, &d), Decision::Encode(Mode::Sdr));
        assert_eq!(decide(&p(1080, 1920, "h264", "bt709", None, 17_000_000), 40 * mb, &d), Decision::Encode(Mode::Sdr)); // 1080p H.264 still shrinks a lot
        assert_eq!(decide(&p(3840, 2160, "hevc", HLG, None, 50_000_000), 40 * mb, &d), Decision::Encode(Mode::Hdr(HLG.into())));
        assert_eq!(decide(&p(3840, 2160, "hevc", PQ, None, 50_000_000), 40 * mb, &d), Decision::Encode(Mode::Hdr(PQ.into())));
        assert!(matches!(decide(&p(1920, 1080, "hevc", HLG, None, 8_000_000), 9 * mb, &d), Decision::Keep(_))); // small HDR stays
        assert!(matches!(decide(&p(3840, 2160, "hevc", HLG, Some("120.000000"), 50_000_000), 40 * mb, &d), Decision::Keep(_))); // HDR slow-mo
        let mut iphone_slowmo = p(3840, 2160, "hevc", HLG, None, 50_000_000);
        iphone_slowmo.fps = 119.9;
        assert_eq!(decide(&iphone_slowmo, 40 * mb, &d), Decision::Keep("slow-motion video".into()));
        assert_eq!(decide(&p(128, 96, "mpeg4", "", None, 900_000), mb, &d), Decision::Keep("already small".into()));
        let mut wide = p(3840, 2160, "hevc", "", None, 50_000_000);
        wide.primaries = "bt2020".into();
        assert!(matches!(decide(&wide, 40 * mb, &d), Decision::Keep(_))); // BT.2020 without a transfer tag
        assert!(matches!(decide(&p(1920, 1080, "hevc", "bt709", Some("240.000000"), 40_000_000), 40 * mb, &d), Decision::Keep(_))); // slow-mo
        assert!(matches!(decide(&p(1920, 1080, "hevc", "bt709", None, 8_000_000), 9 * mb, &d), Decision::Keep(_))); // already small
        let q = p(2160, 3840, "hevc", "bt709", Some("60.000000"), 1);
        assert_eq!((q.width, q.height, q.capture_fps, q.duration), (2160, 3840, Some(60.0), 12.5));
    }

    #[test]
    fn decisions_follow_the_phone_settings() {
        let p = |w, h, c, t, f, b| parse_probe(&probe_json(w, h, c, t, f, b)).unwrap();
        let mb = 1_000_000u64;
        let uhd = p(3840, 2160, "hevc", "bt709", None, 50_000_000);
        let hdr = p(3840, 2160, "hevc", HLG, None, 50_000_000);
        let fhd_small = p(1920, 1080, "hevc", "bt709", None, 8_000_000);
        let slow = p(1920, 1080, "hevc", "bt709", Some("240.000000"), 40_000_000);
        let s = |f: fn(&mut ShrinkSettings)| {
            let mut x = ShrinkSettings::default();
            f(&mut x);
            x
        };
        // Size filter.
        assert_eq!(decide(&uhd, 40 * mb, &s(|x| x.min_size_mb = 50)), Decision::Keep("smaller than 50 MB".into()));
        assert_eq!(decide(&uhd, 60 * mb, &s(|x| x.min_size_mb = 50)), Decision::Encode(Mode::Sdr));
        // Only above a resolution.
        assert_eq!(decide(&uhd, 60 * mb, &s(|x| x.above = 2160)), Decision::Keep("not above 2160p".into()));
        assert_eq!(decide(&uhd, 60 * mb, &s(|x| x.above = 1440)), Decision::Encode(Mode::Sdr));
        // Shrinking to 720p makes small 1080p videos worth doing.
        assert_eq!(decide(&fhd_small, 9 * mb, &s(|x| x.target = 720)), Decision::Encode(Mode::Sdr));
        // HDR choices.
        assert_eq!(decide(&hdr, 60 * mb, &s(|x| x.hdr = HdrMode::Normal)), Decision::Encode(Mode::ToSdr));
        assert_eq!(decide(&hdr, 60 * mb, &s(|x| x.hdr = HdrMode::Skip)), Decision::Keep("HDR video".into()));
        // Slow motion on request.
        assert_eq!(decide(&slow, 40 * mb, &s(|x| x.slow_motion = true)), Decision::Encode(Mode::Sdr));
    }

    #[test]
    fn settings_from_the_phone_marker() {
        let v: serde_json::Value = serde_json::from_str(
            r#"{"enabled":true,"shrink":{"minSizeMb":50,"above":1080,"target":720,"hdr":"normal","slowMotion":true,"quality":"higher","minSavingPercent":30}}"#,
        )
        .unwrap();
        let s = ShrinkSettings::from_json(&v);
        assert_eq!(
            s,
            ShrinkSettings { min_size_mb: 50, above: 1080, target: 720, hdr: HdrMode::Normal, slow_motion: true, cq: 24, min_saving: 0.3 }
        );
        assert!(!s.key().is_empty());
        // Older markers, odd values: defaults, and the defaults keep the old (empty) key.
        let old: serde_json::Value = serde_json::from_str(r#"{"enabled":true,"shrink":{"target":999}}"#).unwrap();
        assert_eq!(ShrinkSettings::from_json(&old), ShrinkSettings::default());
        assert_eq!(ShrinkSettings::default().key(), "");
    }

    #[test]
    fn manifest_round_trip_latest_wins() {
        let t = std::env::temp_dir().join(format!("shrinktest-man-{}", std::process::id()));
        let m = manifest_path(&t);
        let mut e = Entry {
            rel: "Camera/a.mp4".into(), src_size: 10, src_mtime: 5, src_sha256: "ab".into(), status: "failed".into(),
            out_size: 0, out_sha256: String::new(), reason: "x".into(), at: 1, key: String::new(), ver: 0, code: String::new(),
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
    fn a_damaged_list_line_costs_only_itself() {
        let d = std::env::temp_dir().join(format!("shrinktest-damaged-{}", std::process::id()));
        let p = d.join("manifest.jsonl");
        let e = |rel: &str| serde_json::from_str::<Entry>(&format!(r#"{{"rel":"{rel}","src_size":1,"src_mtime":1,"src_sha256":"","status":"shrunk","at":1}}"#)).unwrap();
        append_manifest(&p, &e("a.mp4")).unwrap();
        fs::OpenOptions::new().append(true).open(&p).unwrap().write_all(b"\xff\xfe\0 damaged\n{\"rel\":\"cut sho").unwrap();
        append_manifest(&p, &e("b.mp4")).unwrap();
        append_manifest(&p, &e("c.mp4")).unwrap();
        let m = load_manifest(&p);
        fs::create_dir_all(d.join(APP_DIR)).unwrap();
        fs::write(d.join(APP_DIR).join("swapped.tsv"), b"x.mp4\t1\n\xff\t2\ny.mp4\t3\n").unwrap();
        let s = read_swapped(&d);
        let _ = fs::remove_dir_all(&d);
        let mut have: Vec<_> = m.keys().cloned().collect();
        have.sort();
        assert_eq!(have, ["a.mp4", "b.mp4", "c.mp4"]);
        assert!(s.contains("x.mp4") && s.contains("y.mp4"));
    }

    #[test]
    fn ffmpeg_command_matches_the_tested_one() {
        let aac = audio_args(&["aac".to_string()], false).unwrap();
        let p = Probe::default();
        let a = ffmpeg_args(Path::new("in.mp4"), Path::new("out.mp4"), true, &Mode::Sdr, 1080, 28, &p, &aac).join(" ");
        assert!(a.contains("-hwaccel cuda -i in.mp4"));
        assert!(a.contains("-c:v hevc_nvenc -preset p5 -rc vbr -cq 28 -b:v 0 -maxrate 12M -bufsize 24M"));
        assert!(a.contains("min(1080,iw)"));
        assert!(a.contains("-map 0:a:0 -c:a:0 copy -tag:v hvc1 -map_metadata 0 -movflags +faststart"));
        assert!(!a.contains("use_metadata_tags")); // writes the date twice
        assert!(a.ends_with("out.mp4"));
        assert!(!ffmpeg_args(Path::new("i"), Path::new("o"), false, &Mode::Sdr, 1080, 28, &p, &aac).join(" ").contains("hwaccel"));
        assert!(!a.contains("p010le"));
        let h = ffmpeg_args(Path::new("i"), Path::new("o"), true, &Mode::Hdr(HLG.into()), 1080, 28, &p, &aac).join(" ");
        assert!(h.contains(",setparams=color_primaries=bt2020:color_trc=arib-std-b67:colorspace=bt2020nc"));
        assert!(h.contains("-pix_fmt p010le -profile:v main10"));
        let n = ffmpeg_args(Path::new("i"), Path::new("o"), true, &Mode::ToSdr, 720, 24, &p, &aac).join(" ");
        assert!(n.contains("min(720,iw)") && n.contains("tonemap=tonemap=hable") && n.contains("-cq 24"));
        assert!(!n.contains("p010le"));
        // Another stream order, 10-bit 4:2:2, and an MKV.
        let q = Probe { video_index: Some(2), pix_fmt: "yuv422p10le".into(), ..Default::default() };
        let m = ffmpeg_args(Path::new("i.mkv"), Path::new("o.mkv"), false, &Mode::Sdr, 1080, 28, &q, &aac).join(" ");
        assert!(m.contains("-map 0:2 -c:v") && m.contains("-pix_fmt p010le") && m.ends_with("-f matroska o.mkv") && !m.contains("hvc1"), "{m}");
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

  shrinker              keep watching (looks for new videos every minute)
  shrinker --once       one pass, then exit
  shrinker --dry-run    list what a pass would do, write nothing

No setup is needed: it works on every photo backup folder the SMB Sync app has set up on this PC's
shared folders (they contain .smbsync\\backup.json). Copies go to <backup folder>\\.smbsync\\1080p.

Optional shrinker.ini next to the program (all lines optional):
  interval_minutes = 1
  min_age_minutes = 2
  min_saving_percent = 20
  ffmpeg = C:\\path\\to\\ffmpeg.exe
  ffprobe = C:\\path\\to\\ffprobe.exe
  source = D:\\Some folder        (only to name one folder by hand instead)
  output = D:\\Some other folder  (copies for that source; default <source>\\.smbsync\\1080p)";

pub const EXE_NAME: &str = "SMBSyncShrinker.exe";

fn exe_dir() -> PathBuf {
    std::env::current_exe().ok().and_then(|p| p.parent().map(|d| d.to_path_buf())).unwrap_or_else(|| ".".into())
}

/// The photo backup folders to work on this pass.
fn backup_folders(cfg: &Config) -> Result<Vec<Layout>, String> {
    if let Some(src) = &cfg.source {
        return layout(src, cfg.output.as_deref()).map(|l| vec![l]);
    }
    let mut v = Vec::new();
    for src in discover(&shared_folders()) {
        if !marker_enabled(&src) {
            continue; // switched off on the phone
        }
        match layout(&src, None) {
            Ok(l) => v.push(l),
            Err(e) => eprintln!("skipping {}: {e}", src.display()),
        }
    }
    Ok(v)
}

/// The phone's two switches, mirrored in its marker: `"enabled"` (photo backup) and `"shrinkVideos"`.
/// Copies are made only while both are on; a missing value counts as on.
pub fn marker_enabled(src: &Path) -> bool {
    fs::read_to_string(src.join(APP_DIR).join(MARKER))
        .ok()
        .and_then(|t| serde_json::from_str::<serde_json::Value>(&t).ok())
        .map(|v| {
            v["enabled"].as_bool().unwrap_or(true)
                && v["shrinkVideos"].as_bool().unwrap_or(true)
                && !v["paused"].as_bool().unwrap_or(false) // Stop on the phone
        })
        .unwrap_or(true)
}

/// Places ffmpeg is usually installed on Windows, best first: next to this program, on PATH, winget
/// (its shortcut folder and its package folders, Gyan's build first), Chocolatey, Scoop, C:\ffmpeg.
pub fn ffmpeg_candidates(exe_dir: &Path, path_env: &str, local_app_data: Option<&Path>, user_profile: Option<&Path>) -> Vec<PathBuf> {
    let name = if cfg!(windows) { "ffmpeg.exe" } else { "ffmpeg" };
    let mut v = vec![exe_dir.join(name)];
    v.extend(std::env::split_paths(path_env).map(|d| d.join(name)));
    if let Some(l) = local_app_data {
        let winget = l.join("Microsoft").join("WinGet");
        v.push(winget.join("Links").join(name));
        // Packages\<id>\<ffmpeg-x.y-full_build>\bin\ffmpeg.exe; the version folder changes on upgrade.
        if let Ok(rd) = fs::read_dir(winget.join("Packages")) {
            let mut pkgs: Vec<PathBuf> = rd.flatten().map(|e| e.path()).filter(|p| p.to_string_lossy().to_lowercase().contains("ffmpeg")).collect();
            pkgs.sort_by_key(|p| !p.to_string_lossy().contains("Gyan"));
            for pkg in pkgs {
                if let Ok(rd) = fs::read_dir(&pkg) {
                    for e in rd.flatten() {
                        v.push(e.path().join("bin").join(name));
                        v.push(e.path().join(name));
                    }
                }
            }
        }
    }
    v.push(PathBuf::from(r"C:\ProgramData\chocolatey\bin").join(name));
    if let Some(u) = user_profile {
        v.push(u.join("scoop").join("shims").join(name));
    }
    v.push(PathBuf::from(r"C:\ffmpeg\bin").join(name));
    let mut seen = std::collections::HashSet::new();
    v.into_iter().filter(|p| p.is_file() && seen.insert(p.clone())).collect()
}

fn encoders_ok(ffmpeg: &Path) -> bool {
    hidden(Command::new(ffmpeg))
        .args(["-hide_banner", "-encoders"])
        .output()
        .map(|o| String::from_utf8_lossy(&o.stdout).contains("hevc_nvenc"))
        .unwrap_or(false)
}

/// The ffmpeg to use: the first one found that has the NVIDIA HEVC encoder, else the first one found.
/// Returns (ffmpeg, ffprobe) with ffprobe from the same folder when it is there.
pub fn find_ffmpeg() -> Option<(PathBuf, PathBuf)> {
    let found = ffmpeg_candidates(
        &exe_dir(),
        &std::env::var("PATH").unwrap_or_default(),
        std::env::var_os("LOCALAPPDATA").map(PathBuf::from).as_deref(),
        std::env::var_os("USERPROFILE").map(PathBuf::from).as_deref(),
    );
    let best = found.iter().find(|p| encoders_ok(p)).or(found.first())?.clone();
    let probe = best.with_file_name(if cfg!(windows) { "ffprobe.exe" } else { "ffprobe" });
    Some((best.clone(), if probe.is_file() { probe } else { PathBuf::from("ffprobe") }))
}

/// Unless the config names them, use the ffmpeg found by [`find_ffmpeg`] (looked up at every start, so a
/// winget upgrade that moves it doesn't break anything).
fn tools(cfg: &mut Config) {
    if cfg.ffmpeg == "ffmpeg" {
        if let Some((f, p)) = find_ffmpeg() {
            cfg.ffmpeg = f.display().to_string();
            if cfg.ffprobe == "ffprobe" {
                cfg.ffprobe = p.display().to_string();
            }
        }
    }
}

pub const FFMPEG_MANUAL: &str = "Install ffmpeg by hand:\n  1. Download \"ffmpeg-release-full.7z\" from https://www.gyan.dev/ffmpeg/builds/\n  \
    2. Extract it and copy ffmpeg.exe and ffprobe.exe from its bin folder to C:\\ffmpeg\\bin\n  3. Start this again.\n\nOr run the setup again and tick \"Install ffmpeg\".";

pub fn has_nvenc(cfg: &Config) -> Result<(), String> {
    let o = hidden(Command::new(&cfg.ffmpeg)).args(["-hide_banner", "-encoders"]).output().map_err(|_| {
        format!("ffmpeg isn't installed.\n\n{FFMPEG_MANUAL}")
    })?;
    if String::from_utf8_lossy(&o.stdout).contains("hevc_nvenc") {
        Ok(())
    } else {
        Err("This PC's ffmpeg can't use an NVIDIA graphics card for HEVC (hevc_nvenc). An NVIDIA card and a full ffmpeg build are needed.".into())
    }
}

pub fn watching_text(cfg: &Config) -> String {
    let found = backup_folders(cfg).unwrap_or_default();
    if found.is_empty() {
        "No photo backups yet. On your phone, in SMB Sync, turn on Photo backup – it's found automatically.".into()
    } else {
        let mut s = "Making 1080p video copies for:".to_string();
        for l in &found {
            s += &format!("\n  {}", l.src.display().to_string().trim_start_matches(r"\\?\"));
        }
        s
    }
}

/// The settings to use when started without --config: shrinker.ini next to the program if there is one.
pub fn default_config() -> Config {
    let mut cfg = fs::read_to_string(exe_dir().join("shrinker.ini"))
        .ok()
        .and_then(|t| parse_config(&t).ok())
        .unwrap_or_default();
    tools(&mut cfg);
    cfg
}

/// Whether another copy of the standalone program is running (not counting this one).
pub fn other_running() -> bool {
    let out = hidden(Command::new("tasklist"))
        .args(["/FO", "CSV", "/NH", "/FI"])
        .arg(format!("IMAGENAME eq {EXE_NAME}"))
        .output();
    let me = std::process::id().to_string();
    out.map(|o| {
        String::from_utf8_lossy(&o.stdout)
            .lines()
            .filter(|l| l.contains(EXE_NAME))
            .any(|l| l.split(',').nth(1).map(|p| p.trim_matches('"') != me).unwrap_or(false))
    })
    .unwrap_or(false)
}

/// Starts this program again in the background and says whether it stayed up (it stops at once if ffmpeg is missing).
pub fn start_background() -> bool {
    let Ok(me) = std::env::current_exe() else { return false };
    let Ok(mut c) = hidden(Command::new(me)).arg("--background").spawn() else { return false };
    std::thread::sleep(Duration::from_millis(2500));
    matches!(c.try_wait(), Ok(None))
}

/// What the setup wizard shows about this PC, as an ini file: the ffmpeg that would be used ("" = none), whether
/// it can use the graphics card, whether there is an NVIDIA encoder at all, and the photo backups found.
pub fn setup_check() -> String {
    let cfg = default_config();
    let found = find_ffmpeg().map(|f| f.0);
    let gpu = std::env::var_os("SystemRoot").is_some_and(|w| Path::new(&w).join("System32").join("nvEncodeAPI64.dll").is_file());
    let folders = backup_folders(&cfg).unwrap_or_default();
    let mut s = format!(
        "[pc]\r\nffmpeg={}\r\nusable={}\r\nnvidia={}\r\nfolders={}\r\n",
        found.as_ref().map(|p| p.display().to_string()).unwrap_or_default(),
        found.as_ref().is_some_and(|p| encoders_ok(p)) as u8, gpu as u8, folders.len()
    );
    for (i, l) in folders.iter().enumerate() {
        s += &format!("folder{}={}\r\n", i + 1, l.src.display().to_string().trim_start_matches(r"\\?\"));
    }
    s
}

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
            "--background" => {}
            _ => {
                if console {
                    println!("{USAGE}");
                }
                return if a == "--help" || a == "-h" { 0 } else { 2 };
            }
        }
    }
    let err_file = exe_dir().join("shrinker-error.txt");
    let fail = |msg: String| {
        if console {
            eprintln!("error: {msg}");
        }
        // Without a console the only place to report is a file next to the program.
        let _ = fs::write(&err_file, format!("{} {msg}\n", stamp()));
        1
    };
    // The config file is optional; a missing default one is fine, a missing named one is not.
    let path = config.clone().unwrap_or_else(|| exe_dir().join("shrinker.ini"));
    let cfg = match fs::read_to_string(&path) {
        Ok(t) => match parse_config(&t) {
            Ok(c) => c,
            Err(e) => return fail(format!("{}: {e}", path.display())),
        },
        Err(_) if config.is_none() => Config::default(),
        Err(e) => return fail(format!("can't read {}: {e}", path.display())),
    };
    let mut cfg = cfg;
    tools(&mut cfg);
    // One shrinker per PC (a dry run writes nothing, so it may run next to it).
    let _instance = if dry {
        None
    } else {
        match lock(&std::env::temp_dir().join("smbsync-shrinker")) {
            Ok(l) => Some(l),
            Err(e) => return fail(e),
        }
    };
    if let Err(e) = has_nvenc(&cfg) {
        return fail(e);
    }
    if console && (once || dry) {
        println!("{} using {}", stamp(), cfg.ffmpeg);
    }
    let _ = fs::remove_file(&err_file);

    let live = live::Live::default();
    live.update(|s| {
        s.state = "starting".into();
        s.interval_minutes = cfg.interval_minutes;
    });
    if !dry {
        live::start_writer(live.clone());
    }
    let plain = |p: &Path| p.display().to_string().trim_start_matches(r"\\?\").to_string();
    // Set by a phone's "stop" note (see watch_for_requests); cleared by its next "shrink now" note.
    let stop_flag = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
    let stop = || stop_flag.load(std::sync::atomic::Ordering::SeqCst);
    let mut known: Vec<Layout> = Vec::new();

    // Works through the given backup folders, one after another.
    // Returns the folders that still have videos too new to touch, so they get another pass soon.
    let run = |folders: &[Layout], known: &mut Vec<Layout>| -> Vec<Layout> {
        let mut again = Vec::new();
        for l in folders {
            if !known.iter().any(|k| k.src == l.src) {
                known.push(l.clone());
            }
        }
        live.set_targets(
            known
                .iter()
                .map(|l| {
                    let m = load_manifest(&manifest_path(&l.state));
                    live::Target { status: l.status.clone(), totals: totals(&m), done: vec![] }
                })
                .collect(),
        );
        for l in folders {
            let _folder_lock = if dry {
                None
            } else {
                let Ok(lk) = lock(&l.state) else { continue };
                Some(lk)
            };
            let log_path = l.state.join("shrinker.log");
            cap_log(&log_path);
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
            if once || dry {
                log(&format!("pass over {}{}", plain(&l.src), if dry { " (dry run)" } else { "" }));
            }
            live.set_current(Some(&l.status));
            let res = {
                let mut ctx = Ctx {
                    cfg: &cfg, src: l.src.clone(), out: l.copies.clone(), state: l.state.clone(), status: l.status.clone(),
                    settings: ShrinkSettings::for_folder(&l.src), log: &mut log, stop: &stop, live: Some(&live),
                };
                run_once(&mut ctx, dry)
            };
            live.set_current(None);
            match res {
                Ok(s) if dry => {
                    for r in &s.to_do {
                        log(&format!("would process {r}"));
                    }
                    log(&format!("dry run: {} to process, {} still arriving", s.to_do.len(), s.waiting));
                }
                Ok(s) => {
                    if s.waiting > 0 {
                        again.push(l.clone());
                    }
                    if s.shrunk + s.kept + s.failed > 0 || once {
                        log(&format!(
                            "pass done: {} shrunk (saved {:.1} MB), {} kept as is, {} failed, {} waiting",
                            s.shrunk, s.saved_bytes as f64 / 1e6, s.kept, s.failed, s.waiting
                        ));
                    }
                }
                Err(e) => log(&format!("pass failed: {e}")),
            }
        }
        live.update(|s| {
            s.state = "idle".into();
            s.next_scan = 0;
        });
        again
    };

    // A named source folder (unusual setups) keeps the old way: look every interval_minutes.
    if cfg.source.is_some() {
        loop {
            match backup_folders(&cfg) {
                Ok(f) => {
                    run(&f, &mut known);
                }
                Err(e) => return fail(e),
            }
            if once || dry {
                return 0;
            }
            std::thread::sleep(Duration::from_secs(cfg.interval_minutes * 60));
        }
    }

    // Normal setup: start listening first (so nothing is missed), then one pass over every backup folder,
    // then sleep until a phone leaves a "shrink now" note in a shared folder.
    let mut watcher = None;
    let mut rx = None;
    if !once && !dry {
        match watch_for_requests(stop_flag.clone()) {
            Ok((w, tx, r)) => {
                let w = std::sync::Arc::new(std::sync::Mutex::new(w));
                follow_shares(w.clone(), tx);
                watcher = Some(w);
                rx = Some(r);
            }
            Err(e) => return fail(e),
        }
    }
    let mut retry = match backup_folders(&cfg) {
        Ok(f) => {
            if f.is_empty() && console {
                println!("{} no photo backup folders found on this PC's shared folders yet", stamp());
            }
            run(&f, &mut known)
        }
        Err(e) => return fail(e),
    };
    if once || dry {
        if once {
            for (p, s) in live.files() {
                live::write_status(&p, &s);
            }
        }
        return 0;
    }
    let _keep = watcher;
    let Some(rx) = rx else { return 0 };
    // Videos that were too new get another pass once they are old enough (a few tries, then the next note).
    let wait_again = Duration::from_secs(cfg.min_age_secs.max(30) + 5);
    let mut tries = 0;
    loop {
        // Blocks until a note arrives (or, with videos still too new, until they are old enough).
        let first = if retry.is_empty() || tries >= 10 {
            tries = 0;
            retry.clear();
            match rx.recv() {
                Ok(p) => Some(p),
                Err(_) => return 0,
            }
        } else {
            match rx.recv_timeout(wait_again) {
                Ok(p) => Some(p),
                Err(std::sync::mpsc::RecvTimeoutError::Timeout) => None,
                Err(_) => return 0,
            }
        };
        let mut notes = Vec::new();
        if let Some(first) = first {
            stop_flag.store(false, std::sync::atomic::Ordering::SeqCst); // a new request ends a stop
            tries = 0;
            notes.push(first);
            // Then waits a moment for the phone to finish writing.
            while let Ok(p) = rx.recv_timeout(Duration::from_secs(2)) {
                notes.push(p);
            }
        } else {
            tries += 1;
        }
        let mut folders: Vec<Layout> = Vec::new();
        for l in retry.drain(..) {
            if marker_enabled(&l.src) && !folders.iter().any(|f| f.src == l.src) {
                folders.push(l);
            }
        }
        for note in notes {
            if let Some(src) = requested_folder(&note) {
                if marker_enabled(&src) {
                    if let Ok(l) = layout(&src, None) {
                        if !folders.iter().any(|f| f.src == l.src) {
                            folders.push(l);
                        }
                    }
                } else if src.join(APP_DIR).join(MARKER).is_file() {
                    // Shrinking is off here, but deletes from the phone still go to the Recycle Bin.
                    if let Ok(l) = layout(&src, None) {
                        hide_app_dir(&l.src);
                        let lp = l.state.join("shrinker.log");
                        recycle_phone_deletes(&l.src, &mut |m: &str| {
                            if let Ok(mut f) = fs::OpenOptions::new().create(true).append(true).open(&lp) {
                                let _ = writeln!(f, "{} {m}", stamp());
                            }
                        });
                    }
                }
            }
        }
        // Answer at once, and again when done, even if there was nothing to do: a phone that hears nothing
        // tells its user this app isn't running.
        for l in &folders {
            let mut s = live.snapshot();
            s.state = "scanning".into();
            s.updated = now_ms();
            s.version = 1;
            live::write_status(&l.status, &s);
        }
        retry = run(&folders, &mut known);
        live.update(|s| s.updated = now_ms());
        for (path, s) in live.files() {
            if folders.iter().any(|l| l.status == path) {
                live::write_status(&path, &s);
            }
        }
    }
}

/// Listens for notes at the top of the folders given to [`watch_shares`] (not their subfolders, so ordinary
/// changes elsewhere never wake us). Keep the returned watcher alive for as long as notes should arrive.
/// A "stop" note (`.smbsync-stop`) sets `stop` at once, which cancels the video being made.
pub fn watch_for_requests(
    stop: std::sync::Arc<std::sync::atomic::AtomicBool>,
) -> Result<(notify::RecommendedWatcher, std::sync::mpsc::Sender<PathBuf>, std::sync::mpsc::Receiver<PathBuf>), String> {
    let (tx, rx) = std::sync::mpsc::channel::<PathBuf>();
    let out = tx.clone();
    let w = notify::recommended_watcher(move |res: notify::Result<notify::Event>| {
        if let Ok(ev) = res {
            for p in ev.paths {
                if p.file_name().map_or(false, |n| n == REQUEST) {
                    let _ = tx.send(p);
                } else if p.file_name().map_or(false, |n| n == STOP_NOTE) {
                    stop.store(true, std::sync::atomic::Ordering::SeqCst);
                }
            }
        }
    })
    .map_err(|e| format!("can't watch the shared folders: {e}"))?;
    Ok((w, out, rx))
}

/// Makes [w] watch exactly the folders shared now. `known` holds those watched already. Returns the new ones.
pub fn watch_shares(w: &mut notify::RecommendedWatcher, known: &mut Vec<PathBuf>, shares: &[PathBuf]) -> Vec<PathBuf> {
    use notify::Watcher;
    known.retain(|k| shares.contains(k) || {
        let _ = w.unwatch(k);
        false
    });
    let mut new = Vec::new();
    for s in shares {
        if !known.contains(s) && w.watch(s, notify::RecursiveMode::NonRecursive).is_ok() {
            known.push(s.clone());
            new.push(s.clone());
        }
    }
    new
}

/// Watches the shared folders, and also those shared later: Windows says when its list of shares changes, so
/// this costs nothing in between. A note a phone already left in a newly shared folder is passed on.
fn follow_shares(w: std::sync::Arc<std::sync::Mutex<notify::RecommendedWatcher>>, tx: std::sync::mpsc::Sender<PathBuf>) {
    use windows_sys::Win32::System::Registry::HKEY_LOCAL_MACHINE;
    let mut known = Vec::new();
    watch_shares(&mut w.lock().unwrap(), &mut known, &shared_folders());
    std::thread::spawn(move || {
        on_key_change(HKEY_LOCAL_MACHINE, r"SYSTEM\CurrentControlSet\Services\LanmanServer\Shares", || {
            // Looked at twice, in case Windows was still writing.
            for wait in [1, 4] {
                std::thread::sleep(Duration::from_secs(wait));
                for s in watch_shares(&mut w.lock().unwrap(), &mut known, &shared_folders()) {
                    let note = s.join(REQUEST);
                    if note.is_file() {
                        let _ = tx.send(note);
                    }
                }
            }
            true
        });
    });
}

/// Calls `f` each time a registry key (or one below it) changes, until `f` returns false. Blocks.
fn on_key_change(root: windows_sys::Win32::System::Registry::HKEY, path: &str, mut f: impl FnMut() -> bool) {
    use windows_sys::Win32::System::Registry::*;
    let name: Vec<u16> = path.encode_utf16().chain([0]).collect();
    let mut key: HKEY = std::ptr::null_mut();
    unsafe {
        if RegOpenKeyExW(root, name.as_ptr(), 0, KEY_NOTIFY, &mut key) != 0 {
            return;
        }
        while RegNotifyChangeKeyValue(key, 1, REG_NOTIFY_CHANGE_NAME | REG_NOTIFY_CHANGE_LAST_SET, std::ptr::null_mut(), 0) == 0 && f() {}
        RegCloseKey(key);
    }
}

/// The videos a phone has swapped for their small copies, from `<backup>\.smbsync\swapped.tsv`
/// (one "rel<TAB>copy size" line each, written by the phone).
pub fn read_swapped(src: &Path) -> std::collections::HashSet<String> {
    read_text(&src.join(APP_DIR).join("swapped.tsv"))
        .map(|t| {
            t.lines()
                .filter_map(|l| l.split('\t').next())
                .map(|r| r.trim().to_string())
                .filter(|r| !r.is_empty() && !r.split('/').any(|p| p == ".."))
                .collect()
        })
        .unwrap_or_default()
}

/// Failed videos the phone's Retry button asked for (`.smbsync\retry.tsv`, one path per line). Read once: the
/// file is removed, so a video that fails again isn't tried over and over.
pub fn take_retries(src: &Path) -> std::collections::HashSet<String> {
    let f = src.join(APP_DIR).join("retry.tsv");
    let Ok(t) = read_text(&f) else { return Default::default() };
    let _ = fs::remove_file(&f);
    t.lines().map(|l| l.trim().to_string()).filter(|l| !l.is_empty()).collect()
}

/// Keeps a log at a sensible size: past 2.5 MB it becomes `shrinker.old.log` and a new one starts.
pub fn cap_log(log: &Path) {
    if fs::metadata(log).map(|m| m.len() > 2_500_000).unwrap_or(false) {
        let _ = fs::rename(log, log.with_extension("old.log"));
    }
}

/// Files deleted on the phone: the phone moves them into `<backup>\.smbsync\deleted` (listed in `deleted.tsv`
/// as "held path<TAB>time<TAB>original path"). Each is put back where it was and sent to the Windows Recycle
/// Bin from there, so "Restore" puts it back in its own folder. Not on drives without a Recycle Bin (USB,
/// network): those stay in `.smbsync\deleted`, which the phone empties later. Returns how many were recycled.
pub fn recycle_phone_deletes(src: &Path, log: &mut dyn FnMut(&str)) -> usize {
    if !has_recycle_bin(src) {
        return 0;
    }
    recycle_with(src, log, &to_recycle_bin)
}

fn recycle_with(src: &Path, log: &mut dyn FnMut(&str), bin: &dyn Fn(&Path) -> bool) -> usize {
    let list = src.join(APP_DIR).join("deleted.tsv");
    let Ok(text) = read_text(&list) else { return 0 };
    if text.trim().is_empty() {
        return 0;
    }
    let safe = |r: &str| !r.is_empty() && !r.split('/').any(|p| p == ".." || p.is_empty());
    let mut keep = Vec::new();
    let mut n = 0;
    for line in text.lines().filter(|l| !l.trim().is_empty()) {
        let p: Vec<&str> = line.split('\t').collect();
        let (held, orig) = (p[0].trim(), p.get(2).map(|s| s.trim()).unwrap_or(""));
        if !safe(held) || !held.starts_with(".smbsync/deleted/") {
            continue; // not ours: forget the line, touch nothing
        }
        let held_path = src.join(held.replace('/', std::path::MAIN_SEPARATOR_STR));
        if !held_path.is_file() {
            continue; // already gone
        }
        let orig_path = if safe(orig) { Some(src.join(orig.replace('/', std::path::MAIN_SEPARATOR_STR))) } else { None };
        // Back to its own folder first (unless something else is there now), then to the Recycle Bin.
        let from = match &orig_path {
            Some(o) if !o.exists() && o.parent().is_some_and(|d| d.is_dir()) && fs::rename(&held_path, o).is_ok() => o.clone(),
            _ => held_path.clone(),
        };
        if bin(&from) {
            n += 1;
            log(&format!("recycled {} (deleted on the phone)", if from == held_path { held } else { orig }));
        } else {
            if from != held_path {
                let _ = fs::rename(&from, &held_path);
            }
            keep.push(line.to_string());
        }
    }
    let _ = if keep.is_empty() { fs::write(&list, "") } else { fs::write(&list, keep.join("\n") + "\n") };
    remove_empty_dirs(&src.join(APP_DIR).join("deleted"));
    n
}

/// Marks `<backup>\.smbsync` hidden, so photo apps on the PC don't show the 1080p copies or deleted files.
/// (A leading dot hides a folder on the phone, not on Windows.) Returns whether it is hidden now.
pub fn hide_app_dir(src: &Path) -> bool {
    use windows_sys::Win32::Storage::FileSystem::{GetFileAttributesW, SetFileAttributesW, FILE_ATTRIBUTE_HIDDEN};
    let dir = src.join(APP_DIR);
    if !dir.is_dir() {
        return false;
    }
    let mut w = shell_path(&dir);
    w.push(0);
    unsafe {
        let a = GetFileAttributesW(w.as_ptr());
        if a == u32::MAX {
            return false;
        }
        a & FILE_ATTRIBUTE_HIDDEN != 0 || SetFileAttributesW(w.as_ptr(), a | FILE_ATTRIBUTE_HIDDEN) != 0
    }
}

fn remove_empty_dirs(dir: &Path) {
    if let Ok(rd) = fs::read_dir(dir) {
        for e in rd.flatten() {
            if e.path().is_dir() {
                remove_empty_dirs(&e.path());
                let _ = fs::remove_dir(e.path());
            }
        }
    }
}

/// Windows path without the `\\?\` prefix (the shell's file functions don't take it).
fn shell_path(p: &Path) -> Vec<u16> {
    use std::os::windows::ffi::OsStrExt;
    let s = p.as_os_str().to_string_lossy();
    let s = s.strip_prefix(r"\\?\").unwrap_or(&s);
    std::ffi::OsStr::new(s).encode_wide().collect()
}

/// Only local fixed drives have a Recycle Bin; elsewhere "recycle" would delete for good.
fn has_recycle_bin(p: &Path) -> bool {
    let root: Vec<u16> = shell_path(p).into_iter().take(3).chain([0]).collect();
    unsafe { windows_sys::Win32::Storage::FileSystem::GetDriveTypeW(root.as_ptr()) == 3 } // DRIVE_FIXED
}

fn to_recycle_bin(p: &Path) -> bool {
    use windows_sys::Win32::UI::Shell::*;
    let mut from = shell_path(p);
    from.extend([0, 0]); // the list ends with two NULs
    let mut op = SHFILEOPSTRUCTW {
        hwnd: std::ptr::null_mut(),
        wFunc: FO_DELETE,
        pFrom: from.as_ptr(),
        pTo: std::ptr::null(),
        fFlags: (FOF_ALLOWUNDO | FOF_NOCONFIRMATION | FOF_SILENT | FOF_NOERRORUI) as u16,
        fAnyOperationsAborted: 0,
        hNameMappings: std::ptr::null_mut(),
        lpszProgressTitle: std::ptr::null(),
    };
    let r = unsafe { SHFileOperationW(&mut op) };
    r == 0 && op.fAnyOperationsAborted == 0 && !p.exists()
}

/// Files the phone has just finished copying in, from `<backup>\.smbsync\arrived.tsv`
/// ("rel<TAB>size" lines, written by the phone after each backup).
pub fn read_arrived(src: &Path) -> std::collections::HashMap<String, u64> {
    read_text(&src.join(APP_DIR).join("arrived.tsv"))
        .map(|t| {
            t.lines()
                .filter_map(|l| {
                    let (r, n) = l.split_once('\t')?;
                    let r = r.trim();
                    if r.is_empty() || r.split('/').any(|p| p == "..") {
                        return None;
                    }
                    Some((r.to_string(), n.trim().parse().ok()?))
                })
                .collect()
        })
        .unwrap_or_default()
}

/// The note a phone leaves at the top of a shared folder after a backup: its first line is the backup
/// folder inside that share ('/' separated, empty = the share itself).
pub const REQUEST: &str = ".smbsync-request";
/// The note a phone leaves when Stop is tapped: the video being made is cancelled and the shrinker waits.
pub const STOP_NOTE: &str = ".smbsync-stop";

/// The backup folder a note asks for, if it really is one (has the phone's marker) and stays inside the share.
pub fn requested_folder(note: &Path) -> Option<PathBuf> {
    let text = fs::read_to_string(note).ok()?;
    let rel = text.lines().next().unwrap_or("").trim().trim_matches('/');
    if rel.split('/').any(|p| p == ".." || p.contains(':')) {
        return None;
    }
    let mut dir = note.parent()?.to_path_buf();
    for part in rel.split('/').filter(|p| !p.is_empty()) {
        dir.push(part);
    }
    dir.join(APP_DIR).join(MARKER).is_file().then_some(dir)
}
