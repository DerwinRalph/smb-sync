//! SMBSyncShrinker.exe – the one file a user downloads. Double-click to install, double-click again to see
//! what it's doing or to uninstall. Windows starts it with --background at login (no window).
#![windows_subsystem = "windows"]

use video_shrinker::*;

#[cfg(windows)]
mod ui {
    use windows_sys::Win32::System::Console::{AttachConsole, ATTACH_PARENT_PROCESS};
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        MessageBoxW, IDYES, MB_ICONERROR, MB_ICONINFORMATION, MB_ICONQUESTION, MB_OK, MB_YESNO,
    };

    fn wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(Some(0)).collect()
    }
    fn boxed(text: &str, flags: u32) -> i32 {
        let (t, c) = (wide(text), wide("SMB Sync video shrinker"));
        unsafe { MessageBoxW(std::ptr::null_mut(), t.as_ptr(), c.as_ptr(), flags) }
    }
    pub fn ask(text: &str) -> bool {
        boxed(text, MB_YESNO | MB_ICONQUESTION) == IDYES
    }
    pub fn info(text: &str) {
        boxed(text, MB_OK | MB_ICONINFORMATION);
    }
    pub fn error(text: &str) {
        boxed(text, MB_OK | MB_ICONERROR);
    }
    /// When run from a terminal with options, print there.
    pub fn attach_console() {
        unsafe {
            AttachConsole(ATTACH_PARENT_PROCESS);
        }
    }
}

#[cfg(not(windows))]
mod ui {
    pub fn ask(t: &str) -> bool {
        println!("{t}");
        false
    }
    pub fn info(t: &str) {
        println!("{t}");
    }
    pub fn error(t: &str) {
        eprintln!("{t}");
    }
    pub fn attach_console() {}
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() > 1 {
        match args[1].as_str() {
            "--background" => std::process::exit(cli(&args, false)),
            // From Settings → Apps → Uninstall.
            "--uninstall" => {
                ui::info(&uninstall());
                return;
            }
            _ => {
                ui::attach_console();
                std::process::exit(cli(&args, true));
            }
        }
    }

    // Double-clicked.
    let cfg = default_config();
    // Double-clicking a different (e.g. newer) copy than the installed one offers to update it.
    let me = std::env::current_exe().ok().and_then(|p| std::fs::canonicalize(p).ok());
    let installed = std::fs::canonicalize(install_dir().join(EXE_NAME)).ok();
    if is_installed() && me.is_some() && me != installed {
        let same = match (&me, &installed) {
            (Some(a), Some(b)) => std::fs::read(a).ok() == std::fs::read(b).ok(),
            _ => false,
        };
        if !same && ui::ask("The video shrinker is already installed.\n\nUpdate it to this version? Its copies and progress are kept.") {
            match install(&cfg) {
                Ok(_) => ui::info(&format!("Updated and restarted.\n\n{}", watching_text(&cfg))),
                Err(e) => ui::error(&e),
            }
            return;
        }
    }
    if is_installed() {
        let mut state = "is installed and running".to_string();
        if !other_running() {
            state = if start_installed() { "is installed; it wasn't running, so it has been started".into() } else { "is installed but couldn't be started".into() };
        }
        let text = format!("The video shrinker {state}.\n\n{}\n\nUninstall it?", watching_text(&cfg));
        if ui::ask(&text) {
            ui::info(&uninstall());
        }
        return;
    }
    if !install_steps_ffmpeg() {
        return;
    }
    let cfg = default_config(); // picks up a freshly installed ffmpeg
    let text = "Install the SMB Sync video shrinker?\n\n\
        It runs quietly in the background, starts with Windows, and makes small 1080p copies of the videos \
        your phone backs up with SMB Sync. Your original videos are never changed.\n\n\
        Nothing else to set up: it finds your phone's backup folder by itself.";
    if ui::ask(text) {
        match install(&cfg) {
            Ok(m) => ui::info(&m),
            Err(e) => ui::error(&e),
        }
    }
}

/// Makes sure ffmpeg is there before installing: if it's missing, offers to install it with winget.
/// Returns false if the user said no or it couldn't be installed.
fn install_steps_ffmpeg() -> bool {
    if find_ffmpeg().is_some() {
        return true;
    }
    let text = "The video shrinker needs ffmpeg (free video tool, about 100 MB), and it isn't installed.\n\n\
        Install it now? This runs \"winget install Gyan.FFmpeg\" in a window and accepts winget's source and \
        package terms. It takes a minute or two.";
    if !ui::ask(text) {
        ui::info(&format!("The shrinker wasn't installed.\n\n{FFMPEG_MANUAL}"));
        return false;
    }
    match install_ffmpeg() {
        Ok((f, _)) => {
            ui::info(&format!("ffmpeg is installed:\n{}", f.display()));
            true
        }
        Err(e) => {
            ui::error(&e);
            false
        }
    }
}
