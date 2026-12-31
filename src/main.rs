mod extract;
use sha2::{Digest, Sha256};
use std::{
    env,
    fs::{self, File},
    io::{self, BufRead, Read, Write},
    path::Path,
    process::{Command, Stdio},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    thread,
    time::Duration,
};
type Result<T> = std::result::Result<T, Box<dyn std::error::Error + Send + Sync>>;
fn report(s: &str) {
    let _ = writeln!(io::stdout(), "{}", s);
}
fn main() {
    match run() {
        Ok(()) => report("Complete"),
        Err(e) => {
            report(&format!("Stopped · {e}"));
            std::process::exit(1)
        }
    }
}
fn run() -> Result<()> {
    let mut url = String::new();
    io::stdin().take(16385).read_to_string(&mut url)?;
    let url = url.trim();
    let local = url == "mydl:local.torrent" && Path::new("source.torrent").is_file();
    if url.len() > 16384
        || url.chars().any(|c| c.is_control() || c.is_whitespace())
        || !local
            && ![
                "http://", "https://", "ftp://", "sftp://", "magnet:?", "davs://", "dav://",
            ]
            .iter()
            .any(|s| url.starts_with(s))
    {
        return Err("invalid address".into());
    }
    let url = if let Some(rest) = url.strip_prefix("davs://") {
        format!("https://{rest}")
    } else if let Some(rest) = url.strip_prefix("dav://") {
        format!("http://{rest}")
    } else {
        url.to_owned()
    };
    let lane = env::var("LANES")
        .ok()
        .and_then(|s| s.parse::<u8>().ok())
        .unwrap_or(4)
        .clamp(1, 16);
    let cap = env::var("LIMIT_KIB")
        .ok()
        .and_then(|s| s.parse::<u32>().ok())
        .unwrap_or(0);
    let hash = format!("{:x}", Sha256::digest(url.as_bytes()));
    let lock = File::options()
        .create(true)
        .truncate(false)
        .write(true)
        .open(".lock")?;
    lock.try_lock().map_err(|_| "already running")?;
    if Path::new("done").exists() {
        return Err("already complete".into());
    }
    if Path::new("identity").exists() {
        if fs::read_to_string("identity")? != hash {
            return Err("job source changed".into());
        }
    } else {
        fs::write("identity", hash)?
    }
    fs::create_dir_all("payload")?;
    let lower = url.split(['?', '#']).next().unwrap().to_ascii_lowercase();
    let ext = [
        "tar.gz", "tar.xz", "tar.bz2", "tar.zst", "tgz", "txz", "tbz2", "tzst", "zip", "tar", "gz",
        "xz", "bz2", "zst",
    ]
    .into_iter()
    .find(|e| lower.ends_with(&format!(".{e}")))
    .filter(|_| env::var_os("UNPACK").is_some());
    let fresh = fs::read_dir("payload")?.next().is_none();
    let lanes = if ext.is_some() { 1 } else { lane };
    let mut cmd = Command::new(env::var_os("ARIA").unwrap_or_else(|| "aria2c".into()));
    cmd.args([
        "--no-conf",
        "--dir=payload",
        "--continue=true",
        "--auto-file-renaming=false",
        "--allow-overwrite=false",
        "--file-allocation=none",
        "--max-tries=5",
        "--retry-wait=2",
        "--timeout=35",
        "--connect-timeout=12",
        "--min-split-size=1M",
        "--seed-time=0",
        "--bt-save-metadata=true",
        "--bt-load-saved-metadata=true",
        "--enable-color=false",
        "--summary-interval=1",
        "--console-log-level=warn",
        "--download-result=hide",
        "--auto-save-interval=10",
        "--disk-cache=4M",
        "--max-concurrent-downloads=2",
        "--follow-torrent=false",
    ])
    .arg(format!("--max-connection-per-server={lanes}"))
    .arg(format!("--split={lanes}"))
    .arg(format!("--max-download-limit={cap}K"))
    .arg(format!("--stop-with-process={}", std::process::id()))
    .stdin(Stdio::piped())
    .stdout(Stdio::piped())
    .stderr(Stdio::null());
    if let Some(ca) = env::var_os("CA_FILE") {
        cmd.arg(format!("--ca-certificate={}", ca.to_string_lossy()));
    }
    if ext.is_some() {
        cmd.args(["--stream-piece-selector=inorder", "--disk-cache=0"]);
    }
    if !cfg!(target_os = "android") {
        cmd.arg("--follow-metalink=false");
    }
    let torrent = lower.ends_with(".torrent");
    // Retain the descriptor across restarts, including the window between
    // the final verified piece and publishing the finished payload.
    let descriptor = if local {
        Some(std::path::PathBuf::from("source.torrent"))
    } else if torrent {
        fs::read_dir("payload")?
            .filter_map(|e| e.ok())
            .map(|e| e.path())
            .find(|p| {
                p.is_file()
                    && p.extension()
                        .is_some_and(|s| s.eq_ignore_ascii_case("torrent"))
                    && !p.with_extension("torrent.aria2").exists()
            })
    } else {
        None
    };
    if let Some(path) = &descriptor {
        cmd.arg("--check-integrity=true")
            .arg(format!("--torrent-file={}", path.display()));
    } else {
        cmd.arg("--input-file=-");
        if torrent {
            cmd.arg("--follow-torrent=true");
        }
    }
    if let Ok(sum) = env::var("SHA256") {
        if sum.len() != 64 || !sum.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err("invalid checksum".into());
        }
        cmd.arg(format!("--checksum=sha-256={sum}"));
    }
    // Restrict protocol discovery to jobs that actually need BitTorrent.
    if !url.starts_with("magnet:?") && !lower.ends_with(".torrent") {
        cmd.args([
            "--enable-dht=false",
            "--enable-dht6=false",
            "--bt-enable-lpd=false",
        ]);
    }
    if cfg!(target_os = "android") {
        cmd.args(["--enable-dht6=false", "--bt-max-peers=24"]);
    }
    report("Connecting");
    let mut child = cmd.spawn()?;
    let mut input = child.stdin.take().unwrap();
    if descriptor.is_none() {
        writeln!(input, "{url}")?;
    }
    if let Some(suffix) = ext {
        writeln!(input, "  out=archive.{suffix}")?
    }
    drop(input);
    let log = child.stdout.take().unwrap();
    let status = thread::spawn(move || {
        let mut last = String::new();
        for line in io::BufReader::new(log).split(b'\n').map_while(|r| r.ok()) {
            let text = String::from_utf8_lossy(&line);
            if let Some(start) = text.rfind("[#") {
                if let Some(end) = text[start..].find(']') {
                    let msg = &text[start..=start + end];
                    if msg != last {
                        report(&readable(msg));
                        last = msg.to_owned();
                    }
                }
            }
        }
    });
    let finished = Arc::new(AtomicBool::new(false));
    let mut stream = None;
    let stage = Path::new("unpacking");
    if stage.exists() {
        fs::remove_dir_all(stage)?
    }
    let result = loop {
        if Path::new("pause").exists() {
            unsafe {
                libc::kill(child.id() as i32, libc::SIGTERM);
            }
            break child.wait()?;
        }
        if let Some(code) = child.try_wait()? {
            break code;
        }
        if let Some(suffix) = ext.filter(|_| fresh && stream.is_none()) {
            if let Ok(file) = File::open(format!("payload/archive.{suffix}")) {
                fs::create_dir(stage)?;
                let reader = extract::Growing(file, finished.clone());
                stream = Some(thread::spawn(move || {
                    extract::unpack(reader, suffix, stage)
                }));
            }
        }
        thread::sleep(Duration::from_millis(350));
    };
    finished.store(true, Ordering::Release);
    let _ = status.join();
    let decoded = stream.map(|h| h.join().unwrap_or_else(|_| Err("extractor stopped".into())));
    let interrupted = Path::new("pause").exists()
        && (!torrent
            || fs::read_dir("payload")?
                .filter_map(|r| r.ok())
                .any(|r| r.path().extension().is_some_and(|e| e == "aria2")));
    if !result.success() || interrupted {
        if stage.exists() {
            fs::remove_dir_all(stage)?
        }
        if Path::new("pause").exists() {
            return Err("paused".into());
        }
        let message = match result.code() {
            Some(2) => "connection timed out",
            Some(3) => "file unavailable",
            Some(6) => "network error",
            Some(7) => "unfinished transfer",
            Some(9) => "storage full",
            Some(13) => "destination exists",
            Some(19) => "authentication required",
            Some(24) => "access denied",
            Some(32) => "checksum mismatch",
            _ => return Err(format!("transfer error {}", result.code().unwrap_or(-1)).into()),
        };
        return Err(message.into());
    }
    if let Some(suffix) = ext {
        let file = || File::open(format!("payload/archive.{suffix}"));
        let first = match decoded {
            Some(r) => r,
            None => {
                fs::create_dir(stage)?;
                extract::unpack(file()?, suffix, stage)
            }
        };
        if let Err(err) = first {
            fs::remove_dir_all(stage)?;
            if suffix != "zip" {
                return Err(err);
            }
            fs::create_dir(stage)?;
            if let Err(e) = extract::indexed_zip(file()?, stage) {
                fs::remove_dir_all(stage)?;
                return Err(e);
            }
        }
        fs::rename(stage, "payload/extracted")?;
    }
    fs::write("done", "")?;
    Ok(())
}

fn readable(raw: &str) -> String {
    let mut fields = Vec::new();
    for token in raw
        .trim_matches(['[', ']'])
        .split_ascii_whitespace()
        .skip(1)
    {
        if let Some(speed) = token.strip_prefix("DL:") {
            fields.push(format!("{speed}/s"))
        } else if let Some(value) = token.strip_prefix("ETA:") {
            fields.push(format!("{value} left"))
        } else if let Some(n) = token.strip_prefix("CN:") {
            if n != "0" && n != "1" {
                fields.push(format!("{n} lanes"))
            }
        } else if !token.contains(':') {
            fields.push(token.replace('(', "  ("))
        }
    }
    fields.join("  ·  ")
}
