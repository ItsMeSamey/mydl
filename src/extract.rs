use crate::{report, Result};
use flate2::read::MultiGzDecoder;
use std::{
    fs::{self, File},
    io::{self, BufReader, Read, Write},
    path::{Component, Path},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    time::Duration,
};

// Only follow a fresh, single, ordered transfer without preallocation. A
// resumed transfer may have holes and must be decoded from the final file.
pub struct Growing(pub File, pub Arc<AtomicBool>);
impl Read for Growing {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        loop {
            let n = self.0.read(buf)?;
            if n != 0 || buf.is_empty() {
                return Ok(n);
            }
            if self.1.load(Ordering::Acquire) {
                return self.0.read(buf);
            }
            std::thread::sleep(Duration::from_millis(250));
        }
    }
}
struct Budget {
    files: u32,
    bytes: u64,
}
impl Budget {
    fn copy(&mut self, root: &Path, path: &Path, source: impl Read) -> Result<()> {
        if path.as_os_str().is_empty()
            || path.components().count() > 48
            || path
                .components()
                .any(|c| !matches!(c, Component::Normal(_) | Component::CurDir))
            || path.to_string_lossy().contains(['\\', ':'])
        {
            return Err("unsafe archive name".into());
        }
        self.files += 1;
        if self.files > 10000 {
            return Err("archive file limit".into());
        }
        let dest = root.join(path);
        fs::create_dir_all(dest.parent().ok_or("invalid path")?)?;
        let mut out = File::create_new(dest)?;
        let n = io::copy(&mut source.take(self.bytes + 1), &mut out)?;
        self.bytes = self.bytes.checked_sub(n).ok_or("archive expansion limit")?;
        out.flush()?;
        if self.files == 1 {
            report("Extracted 1 file")
        } else if self.files.is_multiple_of(100) {
            report(&format!("Extracted {} files", self.files))
        }
        Ok(())
    }
}
pub fn unpack(r: impl Read, ext: &str, root: &Path) -> Result<()> {
    let mut budget = Budget {
        files: 0,
        bytes: 16 << 30,
    };
    let mut input = BufReader::with_capacity(128 * 1024, r);
    match ext {
        "zip" => {
            while let Some(mut entry) = zip::read::read_zipfile_from_stream(&mut input)? {
                if entry.is_dir() {
                    continue;
                }
                let path = entry.enclosed_name().ok_or("unsafe ZIP name")?.to_owned();
                budget.copy(root, &path, &mut entry)?;
            }
        }
        kind => {
            let stream: Box<dyn Read + '_> = match kind {
                "tar" => Box::new(input),
                "tgz" | "tar.gz" | "gz" => Box::new(MultiGzDecoder::new(input)),
                "tbz2" | "tar.bz2" | "bz2" => Box::new(bzip2::read::MultiBzDecoder::new(input)),
                "txz" | "tar.xz" | "xz" => {
                    Box::new(lzma_rust2::XzReader::new_mem_limit(input, true, 65536))
                }
                "tzst" | "tar.zst" | "zst" => Box::new(
                    ruzstd::decoding::StreamingDecoder::new(input)
                        .map_err(|_| "invalid zstd header")?,
                ),
                _ => return Err("unsupported archive".into()),
            };
            if !kind.starts_with('t') {
                return budget.copy(root, Path::new("content"), stream);
            }
            let mut archive = tar::Archive::new(stream);
            for (index, entry) in archive.entries()?.enumerate() {
                if index >= 10000 {
                    return Err("archive entry limit".into());
                }
                let mut e = entry?;
                if e.header().entry_type().is_dir() {
                    continue;
                }
                if !e.header().entry_type().is_file() {
                    return Err("archive links and special files are disabled".into());
                }
                let path = e.path()?.into_owned();
                budget.copy(root, &path, &mut e)?;
            }
        }
    }
    if budget.files == 0 {
        return Err("no regular files".into());
    }
    Ok(())
}
pub fn indexed_zip(file: File, root: &Path) -> Result<()> {
    let mut archive = zip::ZipArchive::new(file)?;
    if archive.is_empty() || archive.len() > 10000 {
        return Err("invalid ZIP entry count".into());
    }
    let mut budget = Budget {
        files: 0,
        bytes: 16 << 30,
    };
    for i in 0..archive.len() {
        let mut e = archive.by_index(i)?;
        if e.is_dir() {
            continue;
        }
        let path = e.enclosed_name().ok_or("unsafe ZIP name")?.to_owned();
        budget.copy(root, &path, &mut e)?;
    }
    Ok(())
}
