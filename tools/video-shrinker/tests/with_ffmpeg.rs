//! End-to-end pass on generated videos. Needs ffmpeg/ffprobe on PATH and an NVIDIA GPU (hevc_nvenc);
//! skipped otherwise. Never touches real folders: everything lives in a fresh temp folder.

use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::time::{Duration, UNIX_EPOCH};
use video_shrinker::*;

fn have_nvenc() -> bool {
    Command::new("ffmpeg")
        .args(["-hide_banner", "-encoders"])
        .output()
        .map(|o| String::from_utf8_lossy(&o.stdout).contains("hevc_nvenc"))
        .unwrap_or(false)
}

/// 3 s of noisy test picture (noise keeps the bitrate realistic) with a tone, written by the GPU.
fn make(path: &Path, size: &str, codec: &str, bitrate: &str, extra: &[&str]) {
    fs::create_dir_all(path.parent().unwrap()).unwrap();
    let mut c = Command::new("ffmpeg");
    c.args(["-y", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i"])
        .arg(format!("testsrc2=size={size}:rate=30:duration=3,noise=alls=25:allf=t"))
        .args(["-f", "lavfi", "-i", "sine=frequency=440:duration=3", "-c:v", codec, "-b:v", bitrate, "-c:a", "aac"])
        .args(["-metadata", "creation_time=2026-08-19T10:00:00Z"])
        .args(extra)
        .arg(path);
    assert!(c.status().unwrap().success(), "making {}", path.display());
    let f = fs::OpenOptions::new().write(true).open(path).unwrap();
    f.set_modified(UNIX_EPOCH + Duration::from_secs(1_787_133_600)).unwrap(); // 2026-08-19
}

/// Everything in the backup folder except the app's own hidden .smbsync folder.
fn snapshot_originals(root: &Path) -> Vec<(String, String, u64)> {
    snapshot(root).into_iter().filter(|x| !x.0.starts_with(".smbsync")).collect()
}

fn snapshot(root: &Path) -> Vec<(String, String, u64)> {
    let mut v = Vec::new();
    fn walk(d: &Path, root: &Path, v: &mut Vec<(String, String, u64)>) {
        for e in fs::read_dir(d).unwrap().flatten() {
            let p = e.path();
            if p.is_dir() {
                walk(&p, root, v);
            } else {
                let m = fs::metadata(&p).unwrap();
                v.push((p.strip_prefix(root).unwrap().display().to_string(), sha256_file(&p).unwrap(), mtime_ms(&m)));
            }
        }
    }
    walk(root, root, &mut v);
    v.sort();
    v
}

#[test]
fn full_pass_on_generated_videos() {
    if !have_nvenc() {
        eprintln!("skipped: ffmpeg with hevc_nvenc not found");
        return;
    }
    let t: PathBuf = std::env::temp_dir().join(format!("shrinker-e2e-{}", std::process::id()));
    let _ = fs::remove_dir_all(&t);
    let src = t.join("Backup");
    let cam = src.join("Camera");
    make(&cam.join("4k.mp4"), "3840x2160", "hevc_nvenc", "60M", &[]);
    make(&cam.join("portrait-1080-h264.mp4"), "1080x1920", "h264_nvenc", "40M", &[]);
    // HLG like a Samsung HDR clip. hevc_nvenc ignores -color_trc, so the tags are set on the frames.
    make(&cam.join("hdr.mp4"), "3840x2160", "hevc_nvenc", "60M",
        &["-vf", "setparams=color_trc=arib-std-b67:color_primaries=bt2020:colorspace=bt2020nc", "-pix_fmt", "p010le"]);
    // PQ (HDR10) too, and BT.2020 with no HDR tag, which must be left alone.
    make(&cam.join("hdr-pq.mp4"), "2160x3840", "hevc_nvenc", "60M",
        &["-vf", "setparams=color_trc=smpte2084:color_primaries=bt2020:colorspace=bt2020nc", "-pix_fmt", "p010le"]);
    make(&cam.join("wide-untagged.mp4"), "3840x2160", "hevc_nvenc", "60M",
        &["-vf", "setparams=color_primaries=bt2020:colorspace=bt2020nc", "-pix_fmt", "p010le"]);
    make(&cam.join("slowmo.mp4"), "1920x1080", "hevc_nvenc", "40M",
        &["-metadata", "com.android.capture.fps=240.000000", "-movflags", "use_metadata_tags"]);
    make(&cam.join("small.mp4"), "1920x1080", "hevc_nvenc", "4M", &[]);
    make(&cam.join(".temp-arriving.mp4"), "1920x1080", "hevc_nvenc", "4M", &[]);
    fs::write(cam.join("photo.jpg"), b"not a video").unwrap();

    let cfg = parse_config("min_age_minutes = 0\n").unwrap();
    // The normal layout: copies and state in the hidden .smbsync folder inside the backup folder.
    let lay = layout(&src, None).unwrap();
    let (s, o, state_dir) = (lay.src.clone(), lay.copies.clone(), lay.state.clone());
    let before = snapshot_originals(&s);
    let mut log = |m: &str| println!("{m}");
    let stop = || false;

    // Dry run writes nothing.
    let dry = run_once(&mut Ctx { cfg: &cfg, src: s.clone(), out: o.clone(), log: &mut log, stop: &stop, state: state_dir.clone(), status: lay.status.clone(), settings: ShrinkSettings::default(), live: None }, true).unwrap();
    assert_eq!(dry.to_do.len(), 7);
    assert!(!manifest_path(&state_dir).exists());

    let live = live::Live::default();
    let sum = run_once(&mut Ctx { cfg: &cfg, src: s.clone(), out: o.clone(), log: &mut log, stop: &stop, state: state_dir.clone(), status: lay.status.clone(), settings: ShrinkSettings::default(), live: Some(&live) }, false).unwrap();
    assert_eq!((sum.shrunk, sum.kept, sum.failed), (4, 3, 0));
    // Live status after the pass: totals match the manifest, nothing in progress.
    let st = live.snapshot();
    assert_eq!((st.totals.shrunk, st.totals.kept, st.queue), (4, 3, 0));
    assert!(st.totals.copy_bytes < st.totals.original_bytes / 2);
    assert_eq!(st.pass_total, 7);

    // The originals are untouched, byte for byte, and nothing was added next to them.
    assert_eq!(snapshot_originals(&s), before);

    let m = load_manifest(&manifest_path(&state_dir));
    assert_eq!(m["Camera/4k.mp4"].status, "shrunk");
    assert_eq!(m["Camera/portrait-1080-h264.mp4"].status, "shrunk");
    assert_eq!(m["Camera/hdr.mp4"].status, "shrunk");
    assert_eq!(m["Camera/hdr-pq.mp4"].status, "shrunk");
    assert_eq!(m["Camera/wide-untagged.mp4"].reason, "BT.2020 colours without an HDR tag");
    assert_eq!(m["Camera/slowmo.mp4"].reason, "slow-motion video");
    assert_eq!(m["Camera/small.mp4"].reason, "already small");
    assert!(!m.contains_key("Camera/.temp-arriving.mp4"));
    assert_eq!(m["Camera/4k.mp4"].src_sha256, sha256_file(&cam.join("4k.mp4")).unwrap());

    for (name, w, h) in [("4k.mp4", 1920, 1080), ("portrait-1080-h264.mp4", 1080, 1920)] {
        let copy = o.join("Camera").join(name);
        let p = probe(&cfg, &copy).unwrap();
        assert_eq!((p.codec.as_str(), p.width, p.height), ("hevc", w, h), "{name}");
        assert!((p.duration - 3.0).abs() < 0.5);
        let orig = fs::metadata(cam.join(name)).unwrap();
        let cm = fs::metadata(&copy).unwrap();
        assert_eq!(mtime_ms(&cm), mtime_ms(&orig), "copy keeps the original's date");
        assert!(cm.len() < orig.len() * 8 / 10);
        assert_eq!(m[&format!("Camera/{name}")].out_sha256, sha256_file(&copy).unwrap());
        assert_eq!(p.transfer.is_empty() || p.transfer == "bt709", true, "SDR copy stays SDR: {}", p.transfer);
        // Audio copied, recording date kept.
        let meta = Command::new("ffprobe")
            .args(["-v", "error", "-show_entries", "format_tags=creation_time:stream=codec_type", "-of", "csv=p=0"])
            .arg(&copy)
            .output()
            .unwrap();
        let meta = String::from_utf8_lossy(&meta.stdout);
        assert!(meta.contains("audio"), "{meta}");
        assert!(meta.contains("2026-08-19T10:00:00"), "{meta}");
    }
    // HDR copies stay HDR: 10-bit, BT.2020, same transfer, at most 1080p.
    for (name, transfer, w, h) in [("hdr.mp4", HLG, 1920, 1080), ("hdr-pq.mp4", PQ, 1080, 1920)] {
        let q = probe(&cfg, &o.join("Camera").join(name)).unwrap();
        assert_eq!((q.width, q.height), (w, h), "{name}");
        assert_eq!((q.transfer.as_str(), q.primaries.as_str()), (transfer, "bt2020"), "{name}");
        assert_eq!(q.pix_fmt, "yuv420p10le", "{name}");
    }
    // No leftover temp files, and only the four copies were written.
    let outs: Vec<_> = snapshot(&o).into_iter().map(|x| x.0).collect();
    assert_eq!(outs.len(), 4, "{outs:?}");

    // Second pass: nothing to do.
    let again = run_once(&mut Ctx { cfg: &cfg, src: s.clone(), out: o.clone(), log: &mut log, stop: &stop, state: state_dir.clone(), status: lay.status.clone(), settings: ShrinkSettings::default(), live: None }, false).unwrap();
    assert_eq!((again.shrunk, again.kept, again.failed), (0, 0, 0));

    // The phone changes the settings: copies are remade to match (HDR becomes normal, 720p).
    let new = ShrinkSettings { target: 720, hdr: HdrMode::Normal, ..ShrinkSettings::default() };
    let redo = run_once(&mut Ctx { cfg: &cfg, src: s.clone(), out: o.clone(), log: &mut log, stop: &stop, state: state_dir.clone(), status: lay.status.clone(), settings: new.clone(), live: None }, false).unwrap();
    assert!(redo.shrunk >= 4, "{redo:?}");
    let q = probe(&cfg, &o.join("Camera").join("hdr.mp4")).unwrap();
    assert_eq!((q.width.min(q.height), q.pix_fmt.as_str()), (720, "yuv420p"));
    assert!(q.transfer != HLG && q.transfer != PQ, "{}", q.transfer);
    assert_eq!(load_manifest(&manifest_path(&state_dir))["Camera/hdr.mp4"].key, new.key());
    assert_eq!(snapshot_originals(&s), before); // still untouched

    // The phone swapped 4k.mp4 in: its copy is removed and never made again, even with new settings.
    fs::write(s.join(".smbsync").join("swapped.tsv"), "Camera/4k.mp4\t123\n").unwrap();
    let after_swap = ShrinkSettings { target: 1440, ..ShrinkSettings::default() };
    run_once(&mut Ctx { cfg: &cfg, src: s.clone(), out: o.clone(), log: &mut log, stop: &stop, state: state_dir.clone(), status: lay.status.clone(), settings: after_swap, live: None }, false).unwrap();
    assert!(!o.join("Camera").join("4k.mp4").exists());
    assert!(o.join("Camera").join("hdr.mp4").exists());
    assert_eq!(snapshot_originals(&s), before);

    // A second copy of the program can't run on the same folder.
    let l = lock(&state_dir).unwrap();
    assert!(lock(&state_dir).is_err());
    drop(l);

    fs::remove_dir_all(&t).unwrap();
}

#[test]
fn stop_cancels_the_video_being_made_and_leaves_nothing_half_done() {
    if !have_nvenc() {
        eprintln!("skipped: ffmpeg with hevc_nvenc not found");
        return;
    }
    let t: PathBuf = std::env::temp_dir().join(format!("shrinker-stop-{}", std::process::id()));
    let _ = fs::remove_dir_all(&t);
    let src = t.join("Backup");
    // Long enough that stopping lands in the middle of encoding.
    let long = src.join("Camera").join("long.mp4");
    fs::create_dir_all(long.parent().unwrap()).unwrap();
    let ok = Command::new("ffmpeg")
        .args(["-y", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc2=size=3840x2160:rate=30:duration=40,noise=alls=25:allf=t"])
        .args(["-c:v", "hevc_nvenc", "-b:v", "60M"])
        .arg(&long)
        .status()
        .unwrap();
    assert!(ok.success());
    let f = fs::OpenOptions::new().write(true).open(&long).unwrap();
    f.set_modified(UNIX_EPOCH + Duration::from_secs(1_787_133_600)).unwrap();
    drop(f);
    let before = snapshot(&src);

    let cfg = parse_config("min_age_minutes = 0\n").unwrap();
    let lay = layout(&src, None).unwrap();
    let started = std::time::Instant::now();
    // "Stop" arrives 3 s in, while ffmpeg is working.
    let stop = || started.elapsed() > Duration::from_secs(3);
    let mut log = |m: &str| println!("{m}");
    let sum = run_once(
        &mut Ctx {
            cfg: &cfg, src: lay.src.clone(), out: lay.copies.clone(), state: lay.state.clone(), status: lay.status.clone(),
            settings: ShrinkSettings::default(), log: &mut log, stop: &stop, live: None,
        },
        false,
    )
    .unwrap();
    assert!(started.elapsed() < Duration::from_secs(10), "stopped promptly ({:?})", started.elapsed());
    assert_eq!((sum.shrunk, sum.kept, sum.failed), (0, 0, 0));
    // No copy, no half-made file, nothing recorded: the next pass simply does it again.
    let leftovers: Vec<_> = fs::read_dir(lay.copies.join("Camera")).map(|d| d.flatten().map(|e| e.file_name()).collect()).unwrap_or_default();
    assert!(leftovers.is_empty(), "{leftovers:?}");
    assert!(!load_manifest(&manifest_path(&lay.state)).contains_key("Camera/long.mp4"));
    // The original is untouched.
    let after: Vec<_> = snapshot(&src).into_iter().filter(|x| !x.0.starts_with(".smbsync")).collect();
    assert_eq!(after, before);
    fs::remove_dir_all(&t).unwrap();
}

/// A .MOV whose sound an MP4 can't hold as it is (PCM), and which an older version failed on, gets another try.
#[test]
fn mov_that_failed_before_is_retried_and_keeps_its_sound() {
    if !have_nvenc() {
        eprintln!("skipped: ffmpeg with hevc_nvenc not found");
        return;
    }
    let t: PathBuf = std::env::temp_dir().join(format!("shrinker-mov-{}", std::process::id()));
    let _ = fs::remove_dir_all(&t);
    let src = t.join("Backup");
    let mov = src.join("Camera").join("IMG_1.MOV");
    make(&mov, "3840x2160", "hevc_nvenc", "60M", &["-c:a", "pcm_s16le"]);
    let cfg = parse_config("min_age_minutes = 0\n").unwrap();
    let lay = layout(&src, None).unwrap();
    fs::create_dir_all(&lay.state).unwrap();
    let m = fs::metadata(&mov).unwrap();
    let old = |ver: &str| format!(
        "{{\"rel\":\"Camera/IMG_1.MOV\",\"src_size\":{},\"src_mtime\":{},\"src_sha256\":\"x\",\"status\":\"failed\",\"reason\":\"ffmpeg\",\"at\":1{ver}}}\n",
        m.len(), mtime_ms(&m)
    );
    let mut log = |m: &str| println!("{m}");
    let stop = || false;
    let mut pass = || run_once(&mut Ctx { cfg: &cfg, src: lay.src.clone(), out: lay.copies.clone(), log: &mut log, stop: &stop, state: lay.state.clone(), status: lay.status.clone(), settings: ShrinkSettings::default(), live: None }, false).unwrap();
    // Failed with this same version: not tried over and over.
    fs::write(manifest_path(&lay.state), old(&format!(",\"ver\":{ENCODER_VERSION}"))).unwrap();
    assert_eq!(pass().shrunk, 0);
    // The phone's Retry: tried again once.
    fs::write(lay.src.join(".smbsync").join("retry.tsv"), "Camera/IMG_1.MOV\n").unwrap();
    assert_eq!(pass().shrunk, 1);
    // Failed with an older one: tried again.
    fs::write(manifest_path(&lay.state), old("")).unwrap();
    let sum = pass();
    assert_eq!((sum.shrunk, sum.failed), (1, 0));
    let q = probe(&cfg, &lay.copies.join("Camera").join("IMG_1.MOV")).unwrap();
    assert_eq!((q.width, q.audio), (1920, vec!["aac".to_string()]));
    fs::remove_dir_all(&t).unwrap();
}
