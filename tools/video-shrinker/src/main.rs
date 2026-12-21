fn main() {
    let args: Vec<String> = std::env::args().collect();
    std::process::exit(video_shrinker::cli(&args, true));
}
