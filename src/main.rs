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
    let custom = env::var("FILENAME").ok().filter(|s| !s.is_empty());
    if let Some(name) = &custom {
        if name.trim() != name
            || name.len() > 240
            || name == "."
            || name == ".."
            || name.contains(['/', '\\'])
            || name.chars().any(char::is_control)
            || name.ends_with(".aria2")
            || (ext.is_some() && name == "extracted")
            || local
            || lower.ends_with(".torrent")
            || url.starts_with("magnet:?")
        {
            return Err("invalid file name".into());
        }
    }
    let output = custom.or_else(|| ext.map(|suffix| format!("archive.{suffix}")));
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
    // No pre-existing path is assumed to belong to this job's extractor.
    let mut stage = None;
    if Path::new("pause").exists() {
        return Err("paused".into());
    }
    report("Connecting");
    let mut child = cmd.spawn()?;
    let mut input = child.stdin.take().unwrap();
    if descriptor.is_none() {
        writeln!(input, "{url}")?;
    }
    if let Some(name) = &output {
        writeln!(input, "  out={name}")?
    }
    drop(input);
    let log = child.stdout.take().unwrap();
    let status = thread::spawn(move || {
        let mut last = String::new();
        let mut snapshot = String::new();
        for line in io::BufReader::new(log).split(b'\n').map_while(|r| r.ok()) {
            let text = String::from_utf8_lossy(&line);
            if let Some(start) = text.rfind("[#") {
                if let Some(end) = text[start..].find(']') {
                    let msg = readable(&text[start..=start + end]);
                    if !msg.is_empty() && msg != last {
                        let amount = msg.split('·').next().unwrap_or_default().trim();
                        if amount.contains('/') && !amount.ends_with("/s") {
                            snapshot = amount.to_owned();
                        }
                        report(&msg);
                        last = msg;
                    }
                }
            }
        }
        snapshot
    });
    let finished = Arc::new(AtomicBool::new(false));
    let mut stream = None;
    let mut interrupted = false;
    let result = loop {
        if let Some(code) = child.try_wait()? {
            break code;
        }
        if Path::new("pause").exists() {
            interrupted = true;
            unsafe {
                libc::kill(child.id() as i32, libc::SIGTERM);
            }
            break child.wait()?;
        }
        if let Some(suffix) = ext.filter(|_| fresh && stream.is_none()) {
            if let Ok(file) = File::open(Path::new("payload").join(output.as_ref().unwrap())) {
                let owned = Arc::new(extract::Stage::create(Path::new("."))?);
                let worker_stage = owned.clone();
                stage = Some(owned);
                let reader = extract::Growing(file, finished.clone());
                stream = Some(thread::spawn(move || {
                    extract::unpack(reader, suffix, worker_stage.path())
                }));
            }
        }
        thread::sleep(Duration::from_millis(350));
    };
    finished.store(true, Ordering::Release);
    let snapshot = status.join().unwrap_or_default();
    let decoded = stream.map(|h| h.join().unwrap_or_else(|_| Err("extractor stopped".into())));
    // A torrent can finish its final piece before it stops announcing.
    // Preserve completed jobs when pause arrives during that window.
    if !result.success()
        || (interrupted
            && (!torrent
                || fs::read_dir("payload")?
                    .filter_map(|r| r.ok())
                    .any(|r| r.path().extension().is_some_and(|e| e == "aria2"))))
    {
        if !snapshot.is_empty() {
            let _ = fs::write("snapshot", snapshot);
        }
        if let Some(owned) = stage.take() {
            Arc::try_unwrap(owned).map_err(|_| "extractor still owns stage")?.retire()?;
        }
        if Path::new("pause").exists() {
            return Err("paused".into());
        }
        let message = match result.code() {
            Some(2) => "connection timed out",
            Some(3) => "file unavailable",
            Some(4) => "too many missing files",
            Some(5) => "connection too slow",
            Some(6) => "check your network or proxy",
            Some(7) => "unfinished transfer",
            Some(8) => "server does not support resume",
            Some(9) => "storage full",
            Some(10) => "invalid piece size",
            Some(11) => "already downloading",
            Some(12) => "torrent already downloading",
            Some(13) => "destination exists",
            Some(14) => "cannot rename download",
            Some(15..=18) => "check destination permissions and space",
            Some(19) => "cannot find server · check the address",
            Some(20) => "invalid Metalink document",
            Some(21) => "FTP request failed",
            Some(22) => "invalid server response",
            Some(23) => "too many redirects",
            Some(24) => "authentication required",
            Some(25) => "invalid torrent metadata",
            Some(26) => "invalid torrent file",
            Some(27) => "invalid magnet link",
            Some(28) => "invalid download options",
            Some(29) => "server temporarily unavailable",
            Some(30) => "invalid RPC request",
            Some(32) => "checksum mismatch",
            _ => return Err(format!("transfer error {}", result.code().unwrap_or(-1)).into()),
        };
        return Err(message.into());
    }
    let bytes = payload_size(
        Path::new("payload"),
        (torrent && !local) || url.starts_with("magnet:?"),
    )?;
    if let Some(suffix) = ext {
        let file = || File::open(Path::new("payload").join(output.as_ref().unwrap()));
        let (mut owned, first) = match decoded {
            Some(result) => (Arc::try_unwrap(stage.take().ok_or("missing extraction stage")?)
                .map_err(|_| "extractor still owns stage")?, result),
            None => {
                let owned = extract::Stage::create(Path::new("."))?;
                let result = extract::unpack(file()?, suffix, owned.path());
                (owned, result)
            }
        };
        match first {
            Ok(proof) => {
                if suffix == "zip" {
                    if let Err(error) = extract::validate_streamed_zip(file()?, proof) {
                        owned.retire()?;
                        return Err(error);
                    }
                }
            }
            Err(err) => {
                owned.retire()?;
                if suffix != "zip" || !extract::zip_requires_indexed(err.as_ref()) {
                    return Err(err);
                }
                owned = extract::Stage::create(Path::new("."))?;
                if let Err(e) = extract::indexed_zip(file()?, owned.path()) {
                    owned.retire()?;
                    return Err(e);
                }
            }
        }
        owned.publish(Path::new("payload/extracted"))?;
    }
    fs::write("done.tmp", bytes.to_string())?;
    fs::rename("done.tmp", "done")?;
    let _ = fs::remove_file("snapshot");
    Ok(())
}

fn payload_size(dir: &Path, skip_descriptor: bool) -> io::Result<u64> {
    let mut bytes = 0;
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let kind = entry.file_type()?;
        if kind.is_dir() {
            bytes += payload_size(&entry.path(), false)?;
        } else if kind.is_file()
            && !(skip_descriptor
                && entry
                    .path()
                    .extension()
                    .is_some_and(|s| s.eq_ignore_ascii_case("torrent")))
        {
            bytes += entry.metadata()?.len();
        }
    }
    Ok(bytes)
}

fn readable(raw: &str) -> String {
    // A connection attempt has no useful byte count. In particular, a failed
    // DNS lookup or an HTTP error must not overwrite a resumable snapshot.
    if raw
        .split_ascii_whitespace()
        .nth(1)
        .is_some_and(|n| n.starts_with("0B/0B"))
    {
        return String::new();
    }
    if raw.contains(" SEED(") {
        return "Finishing".to_owned();
    }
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn progress_distinguishes_transfer_and_torrent_shutdown() {
        assert_eq!(
            readable("[#abc123 7MiB/14MiB(50%) CN:4 SD:3 DL:2MiB UL:3KiB ETA:3s]"),
            "7MiB/14MiB  (50%)  ·  4 lanes  ·  2MiB/s  ·  3s left"
        );
        assert_eq!(readable("[#abc123 0B/0B CN:1 DL:0B]"), "");
        assert_eq!(readable("[#abc123 SEED(0.0) CN:0 SD:0]"), "Finishing");
    }

    #[test]
    fn size_skips_torrent_descriptor_and_counts_nested_files() -> io::Result<()> {
        let root = env::temp_dir().join(format!("mydl-size-{}", std::process::id()));
        fs::create_dir(&root)?;
        fs::create_dir(root.join("album"))?;
        fs::write(root.join("job.torrent"), b"descriptor")?;
        fs::write(root.join("album/one"), b"123")?;
        fs::write(root.join("album/two"), b"45")?;
        #[cfg(unix)]
        std::os::unix::fs::symlink("album", root.join("link"))?;
        assert_eq!(payload_size(&root, true)?, 5);
        assert_eq!(payload_size(&root, false)?, 15);
        fs::remove_dir_all(root)
    }
}
