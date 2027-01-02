use crate::{report, Result};
use flate2::read::MultiGzDecoder;
use zip::{
    read::{ZipFile, ZipFileEntry},
    result::{ZipError, ZipResult},
    unstable::stream::{ZipStreamReader, ZipStreamVisitor},
    CompressionMethod, ZipArchive, ZipReadOptions,
};
use std::{
    collections::BTreeMap,
    ffi::{CStr, CString, OsStr},
    fs::{self, File, OpenOptions},
    io::{self, BufReader, Read, Seek, Write},
    os::{fd::AsRawFd, unix::{ffi::OsStrExt, fs::{MetadataExt, OpenOptionsExt}}},
    path::{Component, Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    time::Duration,
};

/// One private extraction directory, never a pre-existing job path.
pub struct Stage {
    path: PathBuf,
    parent: File,
    directory: File,
    retired: bool,
}
impl Stage {
    pub fn create(parent: &Path) -> Result<Self> {
        let parent_path = fs::canonicalize(parent)?;
        let parent = OpenOptions::new().read(true)
            .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&parent_path)?;
        let template = CString::new(parent_path.join("unpacking-XXXXXX").as_os_str().as_bytes())?;
        let mut bytes = template.into_bytes_with_nul();
        if unsafe { libc::mkdtemp(bytes.as_mut_ptr().cast()) }.is_null() {
            return Err(io::Error::last_os_error().into());
        }
        let name = CStr::from_bytes_with_nul(&bytes)?.to_bytes();
        let path = PathBuf::from(OsStr::from_bytes(name));
        // A failed identity admission leaves the new empty directory alone;
        // never guess that a pathname still belongs to this extraction.
        let directory = OpenOptions::new().read(true)
            .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&path)?;
        let info = directory.metadata()?;
        if info.uid() != unsafe { libc::geteuid() } || info.mode() & 0o077 != 0 {
            return Err("unsafe extraction directory ownership".into());
        }
        let stage = Self { path, parent, directory, retired: false };
        stage.require_current()?;
        Ok(stage)
    }
    pub fn path(&self) -> &Path { &self.path }
    fn same_directory(a: &fs::Metadata, b: &fs::Metadata) -> bool {
        a.is_dir() && b.is_dir() && (a.dev(), a.ino()) == (b.dev(), b.ino())
    }
    fn require_current(&self) -> Result<()> {
        if !Self::same_directory(&self.parent.metadata()?, &fs::symlink_metadata(self.path.parent().ok_or("missing extraction parent")?)?)
            || !Self::same_directory(&self.directory.metadata()?, &fs::symlink_metadata(&self.path)?) {
            return Err("extraction directory changed; left untouched".into());
        }
        Ok(())
    }
    fn remove(&mut self) -> Result<()> {
        if self.retired { return Ok(()); }
        self.retired = true; // Do not repeat a failed/ambiguous cleanup.
        self.require_current()?;
        fs::remove_dir_all(&self.path)?;
        Ok(())
    }
    pub fn retire(mut self) -> Result<()> { self.remove() }
    pub fn publish(mut self, destination: &Path) -> Result<()> {
        let target_parent_path = destination.parent().ok_or("missing extraction destination parent")?;
        let target_parent = OpenOptions::new().read(true)
            .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(target_parent_path)?;
        let source = CString::new(self.path.file_name().ok_or("missing extraction name")?.as_bytes())?;
        let target = CString::new(destination.file_name().ok_or("missing extraction destination")?.as_bytes())?;
        self.require_current()?;
        if !Self::same_directory(&target_parent.metadata()?, &fs::symlink_metadata(target_parent_path)?) {
            return Err("extraction destination parent changed; left untouched".into());
        }
        // A normal empty directory is still someone else's destination.
        // Use the held directory descriptors and never replace it.
        let rc = unsafe { libc::syscall(libc::SYS_renameat2,
            self.parent.as_raw_fd(), source.as_ptr(),
            target_parent.as_raw_fd(), target.as_ptr(), libc::RENAME_NOREPLACE) };
        if rc != 0 {
            let error = io::Error::last_os_error();
            if error.kind() == io::ErrorKind::AlreadyExists {
                return Err("extraction destination already exists; original archive retained".into());
            }
            return Err(error.into());
        }
        // A successful rename retired the old pathname. Never clean it again,
        // even if the destination is concurrently moved or replaced.
        self.retired = true;
        if !Self::same_directory(&target_parent.metadata()?, &fs::symlink_metadata(target_parent_path)?)
            || !Self::same_directory(&self.directory.metadata()?, &fs::symlink_metadata(destination)?) {
            return Err("extraction published but destination changed; left untouched".into());
        }
        Ok(())
    }
}
impl Drop for Stage {
    fn drop(&mut self) {
        if let Err(error) = self.remove() {
            let _ = writeln!(io::stderr(), "MyDL retained extraction stage: {error}");
        }
    }
}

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
    fn copy(&mut self, root: &Path, path: &Path, source: impl Read) -> Result<u64> {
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
        Ok(n)
    }
}
const MAX_ZIP_ENTRIES: usize = 10000;
const MAX_ZIP_NAME: usize = 4096;
const MAX_EXPANDED: u64 = 16 << 30;

#[derive(Debug, Eq, PartialEq)]
struct ZipMember {
    raw_name: Vec<u8>,
    path: PathBuf,
    size: u64,
    crc: u32,
    compression: CompressionMethod,
    directory: bool,
}
impl ZipMember {
    fn new(
        raw: &[u8], path: Option<PathBuf>, size: u64, crc: u32,
        compression: CompressionMethod, directory: bool, mode: Option<u32>, encrypted: bool,
    ) -> Result<Self> {
        let path = path.ok_or("unsafe ZIP name")?;
        if raw.is_empty() || raw.len() > MAX_ZIP_NAME || path.as_os_str().is_empty()
            || path.components().count() > 48
            || path.components().any(|c| !matches!(c, Component::Normal(_) | Component::CurDir))
            || path.to_string_lossy().contains(['\\', ':'])
        {
            return Err("unsafe ZIP name".into());
        }
        let path: PathBuf = path.components().filter(|c| matches!(c, Component::Normal(_))).collect();
        if path.as_os_str().is_empty() {
            return Err("unsafe ZIP name".into());
        }
        if encrypted || !matches!(compression, CompressionMethod::Stored | CompressionMethod::Deflated) {
            return Err("unsupported ZIP encryption or compression".into());
        }
        if let Some(mode) = mode {
            let kind = mode & libc::S_IFMT;
            if kind != 0 && kind != if directory { libc::S_IFDIR } else { libc::S_IFREG } {
                return Err("archive links and special files are disabled".into());
            }
        }
        if directory && (size != 0 || crc != 0) {
            return Err("invalid ZIP directory size or checksum".into());
        }
        Ok(Self { raw_name: raw.to_vec(), path, size, crc, compression, directory })
    }
    fn local<R: Read>(file: &ZipFile<'_, R>) -> Result<Self> {
        Self::new(file.name_raw(), file.enclosed_name(), file.size(), file.crc32(),
            file.compression(), file.is_dir(), file.unix_mode(), file.encrypted())
    }
    fn central(file: &ZipFileEntry<'_>) -> Result<Self> {
        Self::new(file.name_raw(), file.enclosed_name(), file.size(), file.crc32(),
            file.compression(), file.is_dir(), file.unix_mode(), file.encrypted())
    }
}

#[derive(Debug, Default, Eq, PartialEq)]
pub struct ZipRoster {
    members: BTreeMap<PathBuf, ZipMember>,
    bytes: u64,
    files: usize,
}
impl ZipRoster {
    fn insert(&mut self, member: ZipMember) -> Result<()> {
        if self.members.len() >= MAX_ZIP_ENTRIES || self.members.contains_key(&member.path) {
            return Err("ZIP entry limit or duplicate destination".into());
        }
        self.bytes = self.bytes.checked_add(member.size)
            .filter(|n| *n <= MAX_EXPANDED).ok_or("archive expansion limit")?;
        self.files += usize::from(!member.directory);
        self.members.insert(member.path.clone(), member);
        Ok(())
    }
    fn require_files(&self) -> Result<()> {
        if self.files == 0 { return Err("no regular files".into()); }
        Ok(())
    }
}

#[derive(Debug)]
pub enum UnpackProof { Other, Zip(ZipRoster) }

fn visitor_error(error: Box<dyn std::error::Error + Send + Sync>) -> ZipError {
    // Application policy or I/O failures can never trigger the format fallback.
    ZipError::Io(io::Error::other(error))
}
struct ZipVisitor<'a> {
    root: &'a Path,
    local: ZipRoster,
    central: ZipRoster,
    budget: Budget,
}
impl ZipStreamVisitor for ZipVisitor<'_> {
    fn visit_file<R: Read>(&mut self, file: &mut ZipFile<'_, R>) -> ZipResult<()> {
        let result = (|| -> Result<()> {
            let member = ZipMember::local(file)?;
            let directory = member.directory;
            let path = member.path.clone();
            let size = member.size;
            self.local.insert(member)?;
            if !directory && self.budget.copy(self.root, &path, file)? != size {
                return Err("ZIP decoded size mismatch".into());
            }
            Ok(())
        })();
        result.map_err(visitor_error)
    }
    fn visit_additional_metadata(&mut self, file: &ZipFileEntry<'_>) -> ZipResult<()> {
        (|| -> Result<()> { self.central.insert(ZipMember::central(file)?) })().map_err(visitor_error)
    }
}

fn stream_zip(reader: impl Read, root: &Path) -> Result<ZipRoster> {
    let mut visitor = ZipVisitor {
        root, local: ZipRoster::default(), central: ZipRoster::default(),
        budget: Budget { files: 0, bytes: MAX_EXPANDED },
    };
    ZipStreamReader::new(reader).enforce_header_consistency(true).visit(&mut visitor)?;
    visitor.local.require_files()?;
    if visitor.local != visitor.central { return Err("ZIP stream metadata mismatch".into()); }
    Ok(visitor.central)
}

/// The pinned library cannot stream an entry whose local header has no length.
/// No malformed/corrupt/header-inconsistent result or app policy failure can enter this fallback.
pub fn zip_requires_indexed(error: &(dyn std::error::Error + 'static)) -> bool {
    matches!(error.downcast_ref::<ZipError>(),
        Some(ZipError::UnsupportedArchive("The file length is not available in the local header")))
}

fn checked_zip_roster<R: Read + Seek>(archive: &mut ZipArchive<R>) -> Result<ZipRoster> {
    if archive.is_empty() || archive.len() > MAX_ZIP_ENTRIES {
        return Err("invalid ZIP entry count".into());
    }
    archive.validate_header_consistency()?;
    let mut roster = ZipRoster::default();
    for i in 0..archive.len() {
        roster.insert(ZipMember::central(&archive.by_index_data(i)?)?)?;
    }
    roster.require_files()?;
    Ok(roster)
}

/// The streamed stage is private until the completed seekable archive's
/// independently validated central roster exactly matches what was decoded.
pub fn validate_streamed_zip<R: Read + Seek>(reader: R, proof: UnpackProof) -> Result<()> {
    let UnpackProof::Zip(streamed) = proof else { return Err("missing ZIP stream proof".into()); };
    let mut archive = ZipArchive::new(reader)?;
    if checked_zip_roster(&mut archive)? != streamed {
        return Err("completed ZIP roster differs from streamed data".into());
    }
    Ok(())
}

pub fn unpack(r: impl Read, ext: &str, root: &Path) -> Result<UnpackProof> {
    let mut budget = Budget { files: 0, bytes: MAX_EXPANDED };
    let input = BufReader::with_capacity(128 * 1024, r);
    match ext {
        "zip" => return stream_zip(input, root).map(UnpackProof::Zip),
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
                budget.copy(root, Path::new("content"), stream)?;
                return Ok(UnpackProof::Other);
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
    Ok(UnpackProof::Other)
}
pub fn indexed_zip<R: Read + Seek>(file: R, root: &Path) -> Result<()> {
    let mut archive = ZipArchive::new(file)?;
    let roster = checked_zip_roster(&mut archive)?;
    let mut budget = Budget { files: 0, bytes: MAX_EXPANDED };
    for i in 0..archive.len() {
        let mut entry = archive.by_index_with_options(i, ZipReadOptions::new().enforce_header_consistency(true))?;
        let member = ZipMember::local(&entry)?;
        if roster.members.get(&member.path) != Some(&member) { return Err("ZIP entry metadata changed".into()); }
        if !member.directory && budget.copy(root, &member.path, &mut entry)? != member.size {
            return Err("ZIP decoded size mismatch".into());
        }
    }
    Ok(())
}

#[cfg(test)]
mod stage_tests {
    use super::*;
    use std::{env, process::{self, Command}};

    #[test]
    fn extraction_stage_preserves_fixed_name_and_publishes() -> Result<()> {
        let root = Stage::create(&env::temp_dir())?;
        let fixed = root.path().join("unpacking");
        fs::create_dir(&fixed)?;
        fs::write(fixed.join("untouched"), b"earlier data")?;
        let payload = root.path().join("payload");
        fs::create_dir(&payload)?;
        let stage = Stage::create(root.path())?;
        let old = stage.path().to_owned();
        assert_ne!(old, fixed);
        assert_eq!(fs::symlink_metadata(&old)?.mode() & 0o077, 0);
        fs::write(stage.path().join("result"), b"new data")?;
        stage.publish(&payload.join("extracted"))?;
        assert_eq!(fs::read(payload.join("extracted/result"))?, b"new data");
        assert_eq!(fs::read(fixed.join("untouched"))?, b"earlier data");
        assert!(!old.exists());
        root.retire()
    }

    #[test]
    fn extraction_stage_does_not_replace_empty_destination() -> Result<()> {
        let root = Stage::create(&env::temp_dir())?;
        let payload = root.path().join("payload");
        fs::create_dir(&payload)?;
        fs::write(payload.join("archive.zip"), b"original downloaded bytes")?;
        let target = payload.join("extracted");
        fs::create_dir(&target)?;
        let retained = File::open(&target)?;
        let stage = Stage::create(root.path())?;
        let old = stage.path().to_owned();
        fs::write(stage.path().join("candidate"), b"candidate")?;
        let error = stage.publish(&target).unwrap_err().to_string();
        assert!(error.contains("destination already exists"));
        assert!(Stage::same_directory(&retained.metadata()?, &fs::symlink_metadata(&target)?));
        assert_eq!(fs::read_dir(&target)?.count(), 0);
        assert_eq!(fs::read(payload.join("archive.zip"))?, b"original downloaded bytes");
        assert!(!old.exists());
        root.retire()
    }

    #[test]
    fn extraction_stage_refuses_symlink_destination_parent() -> Result<()> {
        let root = Stage::create(&env::temp_dir())?;
        let foreign = root.path().join("foreign");
        fs::create_dir(&foreign)?;
        fs::write(foreign.join("sentinel"), b"foreign")?;
        let payload = root.path().join("payload");
        std::os::unix::fs::symlink(&foreign, &payload)?;
        let stage = Stage::create(root.path())?;
        let old = stage.path().to_owned();
        fs::write(stage.path().join("candidate"), b"candidate")?;
        assert!(stage.publish(&payload.join("extracted")).is_err());
        assert!(!foreign.join("extracted").exists());
        assert_eq!(fs::read(foreign.join("sentinel"))?, b"foreign");
        assert!(!old.exists());
        root.retire()
    }

    #[test]
    fn extraction_stage_retire_refuses_replaced_name() -> Result<()> {
        let root = Stage::create(&env::temp_dir())?;
        let stage = Stage::create(root.path())?;
        let old = stage.path().to_owned();
        fs::write(old.join("original"), b"owned")?;
        let saved = root.path().join("saved-original");
        fs::rename(&old, &saved)?;
        fs::create_dir(&old)?;
        fs::write(old.join("replacement"), b"foreign")?;
        assert!(stage.retire().unwrap_err().to_string().contains("changed"));
        assert_eq!(fs::read(saved.join("original"))?, b"owned");
        assert_eq!(fs::read(old.join("replacement"))?, b"foreign");
        root.retire()
    }

    #[test]
    fn extraction_stage_interruption_child() -> Result<()> {
        if env::var_os("MYDL_TEST_EXTRACTION_INTERRUPTION").as_deref() != Some(OsStr::new("1")) { return Ok(()); }
        let stage = Stage::create(Path::new("."))?;
        fs::write(stage.path().join("partial"), b"interrupted bytes")?;
        process::exit(73);
    }

    #[test]
    fn extraction_stage_interruption_keeps_earlier_stage() -> Result<()> {
        let root = Stage::create(&env::temp_dir())?;
        let output = Command::new(env::current_exe()?)
            .current_dir(root.path())
            .env("MYDL_TEST_EXTRACTION_INTERRUPTION", "1")
            .args(["--exact", "extract::stage_tests::extraction_stage_interruption_child", "--nocapture"])
            .output()?;
        assert_eq!(output.status.code(), Some(73));
        let earlier: Vec<_> = fs::read_dir(root.path())?.collect::<io::Result<Vec<_>>>()?;
        assert_eq!(earlier.len(), 1);
        let earlier = earlier[0].path();
        assert_eq!(fs::read(earlier.join("partial"))?, b"interrupted bytes");
        let next = Stage::create(root.path())?;
        assert_ne!(next.path(), earlier);
        fs::write(next.path().join("new"), b"new bytes")?;
        next.retire()?;
        assert_eq!(fs::read(earlier.join("partial"))?, b"interrupted bytes");
        root.retire()
    }
}

#[cfg(test)]
mod strict_zip_tests {
    use super::*;
    use std::{env, io::Cursor};
    use zip::{write::SimpleFileOptions, ZipWriter};

    const CONTENT: &[u8] = b"small synthetic archive content";
    fn make_zip(compression: CompressionMethod) -> Result<Vec<u8>> {
        let mut writer = ZipWriter::new(Cursor::new(Vec::new()));
        let options = SimpleFileOptions::default().compression_method(compression);
        writer.add_directory("folder/", SimpleFileOptions::default())?;
        writer.start_file("folder/good.txt", options)?;
        writer.write_all(CONTENT)?;
        Ok(writer.finish()?.into_inner())
    }
    fn replace_header_name(bytes: &mut [u8], central: bool) {
        let signature = if central { b"PK\x01\x02" } else { b"PK\x03\x04" };
        let fixed = if central { 46 } else { 30 };
        let name = b"folder/good.txt";
        let start = bytes.windows(signature.len()).enumerate()
            .filter(|(_, window)| *window == signature)
            .map(|(i, _)| i + fixed)
            .find(|i| bytes.get(*i..*i + name.len()) == Some(name.as_slice())).unwrap();
        bytes[start..start + name.len()].copy_from_slice(b"folder/evil.txt");
    }
    fn assert_rejected_without_publication(bytes: &[u8]) -> Result<()> {
        let root = Stage::create(&env::temp_dir())?;
        let target = root.path().join("extracted");
        let streamed = Stage::create(root.path())?;
        let stage_path = streamed.path().to_owned();
        let error = match unpack(Cursor::new(bytes), "zip", streamed.path()) {
            Ok(proof) => validate_streamed_zip(Cursor::new(bytes), proof).unwrap_err(),
            Err(error) => error,
        };
        assert!(!zip_requires_indexed(error.as_ref()), "{error}");
        streamed.retire()?;
        assert!(!stage_path.exists());
        assert!(!target.exists());
        let indexed = Stage::create(root.path())?;
        assert!(indexed_zip(Cursor::new(bytes), indexed.path()).is_err());
        // Whole header/metadata validation occurs before indexed writes.
        assert_eq!(fs::read_dir(indexed.path())?.count(), 0);
        indexed.retire()?;
        assert!(!target.exists());
        root.retire()
    }

    #[test]
    fn zip_stored_and_deflated_strict_stream_and_indexed() -> Result<()> {
        for method in [CompressionMethod::Stored, CompressionMethod::Deflated] {
            let bytes = make_zip(method)?;
            let root = Stage::create(&env::temp_dir())?;
            let stage = Stage::create(root.path())?;
            let proof = unpack(Cursor::new(&bytes), "zip", stage.path())?;
            assert_eq!(fs::read(stage.path().join("folder/good.txt"))?, CONTENT);
            validate_streamed_zip(Cursor::new(&bytes), proof)?;
            let target = root.path().join("extracted");
            stage.publish(&target)?;
            assert_eq!(fs::read(target.join("folder/good.txt"))?, CONTENT);
            let indexed = Stage::create(root.path())?;
            indexed_zip(Cursor::new(&bytes), indexed.path())?;
            assert_eq!(fs::read(indexed.path().join("folder/good.txt"))?, CONTENT);
            indexed.retire()?;
            root.retire()?;
        }
        Ok(())
    }

    #[test]
    fn zip_dual_header_local_and_central_mismatch_fail_closed() -> Result<()> {
        for central in [false, true] {
            let mut bytes = make_zip(CompressionMethod::Stored)?;
            replace_header_name(&mut bytes, central);
            assert_rejected_without_publication(&bytes)?;
        }
        Ok(())
    }

    #[test]
    fn zip_completed_roster_and_terminal_directory_required() -> Result<()> {
        let bytes = make_zip(CompressionMethod::Deflated)?;
        let root = Stage::create(&env::temp_dir())?;
        let stage = Stage::create(root.path())?;
        let proof = unpack(Cursor::new(&bytes), "zip", stage.path())?;
        // A valid stream alone does not authorize publication of a truncated final file.
        let truncated = &bytes[..bytes.len() - 22];
        assert!(validate_streamed_zip(Cursor::new(truncated), proof).is_err());
        stage.retire()?;
        assert!(!root.path().join("extracted").exists());
        root.retire()?;
        assert_rejected_without_publication(truncated)
    }

    #[test]
    fn zip_data_descriptor_uses_only_strict_indexed_fallback() -> Result<()> {
        let mut writer = ZipWriter::new_stream(Vec::new());
        writer.start_file("good.txt",
            SimpleFileOptions::default().compression_method(CompressionMethod::Deflated))?;
        writer.write_all(CONTENT)?;
        let bytes = writer.finish()?.into_inner();
        let root = Stage::create(&env::temp_dir())?;
        let first = Stage::create(root.path())?;
        let error = unpack(Cursor::new(&bytes), "zip", first.path()).unwrap_err();
        assert!(zip_requires_indexed(error.as_ref()), "{error}");
        first.retire()?;
        let second = Stage::create(root.path())?;
        indexed_zip(Cursor::new(&bytes), second.path())?;
        assert_eq!(fs::read(second.path().join("good.txt"))?, CONTENT);
        second.retire()?;
        root.retire()
    }

    #[test]
    fn zip_duplicate_destination_and_symlink_fail_closed() -> Result<()> {
        let mut writer = ZipWriter::new(Cursor::new(Vec::new()));
        let options = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
        writer.start_file("folder/good.txt", options)?;
        writer.write_all(CONTENT)?;
        writer.start_file("folder/./good.txt", options)?;
        writer.write_all(CONTENT)?;
        let bytes = writer.finish()?.into_inner();
        assert_rejected_without_publication(&bytes)?;
        let mut writer = ZipWriter::new(Cursor::new(Vec::new()));
        writer.start_file("good.txt", options)?;
        writer.write_all(CONTENT)?;
        writer.add_symlink("link.txt", "good.txt", options)?;
        assert_rejected_without_publication(&writer.finish()?.into_inner())
    }

    #[test]
    fn zip_duplicate_raw_name_and_header_offset_fail_closed() -> Result<()> {
        let mut writer = ZipWriter::new(Cursor::new(Vec::new()));
        let options = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
        for name in ["one.txt", "two.txt"] {
            writer.start_file(name, options)?;
            writer.write_all(CONTENT)?;
        }
        let bytes = writer.finish()?.into_inner();
        let mut duplicate = bytes.clone();
        // Only synthetic equal-length header names are altered; no real filesystem path.
        for signature in [b"PK\x03\x04", b"PK\x01\x02"] {
            let fixed = if signature == b"PK\x03\x04" { 30 } else { 46 };
            let offset = duplicate.windows(4).enumerate().filter(|(_, w)| *w == signature)
                .map(|(i, _)| i + fixed)
                .find(|i| duplicate.get(*i..*i + 7) == Some(b"two.txt")).unwrap();
            duplicate[offset..offset + 7].copy_from_slice(b"one.txt");
        }
        assert_rejected_without_publication(&duplicate)?;
        let mut overlap = bytes;
        let second = overlap.windows(4).enumerate().filter(|(_, w)| *w == b"PK\x01\x02")
            .map(|(i, _)| i).nth(1).unwrap();
        // Point the second harmless central record at the first local header.
        overlap[second + 42..second + 46].copy_from_slice(&0u32.to_le_bytes());
        assert_rejected_without_publication(&overlap)
    }

    #[test]
    fn zip_policy_and_io_errors_never_admit_fallback() {
        for error in [
            ZipError::InvalidArchive("header mismatch".into()),
            ZipError::Io(io::Error::other("I/O error")),
            ZipError::UnsupportedArchive("other unsupported archive"),
        ] {
            assert!(!zip_requires_indexed(&error));
        }
    }
}
