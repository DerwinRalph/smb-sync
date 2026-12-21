// No console window: this is the copy started with Windows. Progress goes to output\.shrinker\shrinker.log.
#![windows_subsystem = "windows"]

fn main() {
    let args: Vec<String> = std::env::args().collect();
    std::process::exit(video_shrinker::cli(&args, false));
}
