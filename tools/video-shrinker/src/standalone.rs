//! SMBSyncShrinker.exe – the program the setup installs. Windows starts it with --background at sign-in (no window);
//! opening it shows what it's doing.
#![windows_subsystem = "windows"]

use video_shrinker::*;

#[cfg(windows)]
mod ui {
    use windows_sys::Win32::System::Console::{AttachConsole, ATTACH_PARENT_PROCESS};
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        MessageBoxW, MB_ICONERROR, MB_ICONINFORMATION, MB_OK,
    };

    fn wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(Some(0)).collect()
    }
    fn boxed(text: &str, flags: u32) -> i32 {
        let (t, c) = (wide(text), wide("SMB Sync video shrinker"));
        unsafe { MessageBoxW(std::ptr::null_mut(), t.as_ptr(), c.as_ptr(), flags) }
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
    match args.get(1).map(String::as_str) {
        Some("--background") => std::process::exit(cli(&args, false)),
        // Asked by the setup wizard; the answer goes to the named file, in the encoding ini files use.
        Some("--setup-check") => {
            let text: Vec<u8> = [0xFF, 0xFE].into_iter().chain(setup_check().encode_utf16().flat_map(u16::to_le_bytes)).collect();
            let ok = args.get(2).is_some_and(|f| std::fs::write(f, text).is_ok());
            std::process::exit(if ok { 0 } else { 1 });
        }
        Some(_) => {
            ui::attach_console();
            std::process::exit(cli(&args, true));
        }
        None => {}
    }
    // Opened from the Start menu or by double-clicking: say what it's doing, and start it if it isn't running.
    let cfg = default_config();
    if other_running() {
        ui::info(&format!("Running in the background.\n\n{}", watching_text(&cfg)));
    } else if let Err(e) = has_nvenc(&cfg) {
        ui::error(&format!("Videos can't be shrunk yet.\n\n{e}"));
    } else if start_background() {
        ui::info(&format!("Started. It keeps running in the background.\n\n{}", watching_text(&cfg)));
    } else {
        ui::error("It couldn't be started. The reason is in shrinker-error.txt, next to the program.");
    }
}
