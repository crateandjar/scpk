//! Portable, offline transfer of one workspace lock projection. A snapshot
//! contains only payloads. Never accept paths, checksums or verdicts from it.

use std::collections::BTreeSet;
use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::path::{Component, Path, PathBuf};

use scpk_fs::{cache, fs_util};
use scpk_model::lockfile::{LOCK_FILE, ProjectedLock};
use scpk_model::workspace::Workspace;
use serde::Serialize;
use sha2::{Digest, Sha256};

use super::{InstallError, fetch, repositories};

const FORMAT: u32 = 1;
const TEMP_PREFIX: &str = ".scpk-snapshot-";
const TEMP_RANDOM: usize = 16;
const TEMP_SUFFIX: &str = ".part";

pub enum Operation {
    Plan,
    Export(PathBuf),
    Restore(PathBuf),
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Report {
    pub format_version: u32,
    pub system: String,
    pub fingerprint: String,
    pub files: usize,
    pub bytes: u64,
    pub missing: usize,
    pub invalid: usize,
    pub present: usize,
}

// The repository is a hint. Identity is independent of mirrors, credentials,
// cache paths, and the availability of any particular copy.
#[derive(Serialize)]
struct Pin<'a> {
    key: &'a str,
    sha256: String,
    size: u64,
}

fn fingerprint(format: u32, system: &str, pins: &[Pin<'_>]) -> String {
    fs_util::sha256_hex(&serde_json::to_vec(&(format, system, pins)).expect("lock pins serialize"))
}

impl Pin<'_> {
    fn filename(&self) -> String {
        // Stable across systems and unrelated lock edits, so a fallback
        // snapshot can supply the intersection with today's selection.
        let id = fs_util::sha256_hex(&serde_json::to_vec(self).expect("lock pin serializes"));
        format!("scpk-v{FORMAT}-{id}")
    }
}

pub fn run(ws: &Workspace, lock: &ProjectedLock, operation: Operation) -> Result<Report, InstallError> {
    // referenced_artifacts returns a sorted set, including all boot classpaths.
    let mut pins = Vec::new();
    for key in lock.referenced_artifacts() {
        let art =
            lock.artifact(key).ok_or_else(|| InstallError::Resolve(format!("{LOCK_FILE} has no entry for {key}")))?;
        if crate::resolver::maven::parts(key).is_none() {
            return Err(InstallError::Resolve(format!("{LOCK_FILE} has an invalid artifact key `{key}`")));
        }
        if art.sha256.len() != 64 || !art.sha256.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err(InstallError::Resolve(format!("{LOCK_FILE} has an invalid sha256 for {key}")));
        }
        pins.push(Pin { key, sha256: art.sha256.to_ascii_lowercase(), size: art.size });
    }
    let total = pins
        .iter()
        .try_fold(0u64, |sum, pin| sum.checked_add(pin.size))
        .ok_or_else(|| InstallError::Resolve(format!("{LOCK_FILE} artifact sizes overflow the byte count")))?;
    let mut report = Report {
        format_version: FORMAT,
        system: lock.system().to_owned(),
        fingerprint: fingerprint(FORMAT, lock.system(), &pins),
        files: 0,
        bytes: 0,
        missing: 0,
        invalid: 0,
        present: 0,
    };
    let (dir, export) = match operation {
        Operation::Plan => {
            report.files = pins.len();
            report.bytes = total;
            return Ok(report);
        }
        Operation::Export(dir) => (dir, true),
        Operation::Restore(dir) => (dir, false),
    };
    let failure = |e: io::Error| InstallError::Resolve(format!("{}: {e}", dir.display()));
    let root = cache::artifact_dir().map_err(failure)?;
    let (_export_lock, mut previous) = prepare(&dir, &root, export).map_err(failure)?;
    let (repos, _) = repositories(ws)?;
    let access = fetch::repo_access_map(&repos, None);
    for pin in pins {
        let art = lock.artifact(pin.key).expect("validated pin");
        let sources = fetch::locked_sources(pin.key, art, &repos, &access, &root)?;
        let path = dir.join(pin.filename());
        let error = |e: io::Error| InstallError::Resolve(format!("{}: {e}", pin.key));
        let outcome = if export {
            previous.remove(&path);
            export_file(&sources, &path, &pin, lock.system()).map_err(error)?
        } else {
            // Use the current workspace and machine settings, never a path
            // supplied by the incoming directory.
            restore(&path, &root, &sources[0].dest, &pin).map_err(error)?
        };
        match outcome {
            Outcome::Included => {
                report.files += 1;
                report.bytes += pin.size;
            }
            Outcome::Missing => report.missing += 1,
            Outcome::Invalid => report.invalid += 1,
            Outcome::Present => report.present += 1,
        }
    }
    // Only after every selected file was published. Never prune Coursier.
    for stale in previous {
        remove_stale(&stale).map_err(failure)?;
    }
    Ok(report)
}

fn export_file(sources: &[crate::fetch::FetchItem], path: &Path, pin: &Pin<'_>, system: &str) -> io::Result<Outcome> {
    // A fallback export can already contain most of the selected payloads.
    // Reuse only bytes that independently match the current lock.
    if unavailable(path, pin)?.is_none() && fs_util::sha256_file(path)? == pin.sha256 {
        return Ok(Outcome::Included);
    }
    for source in sources {
        if matches!(copy(&source.dest, path, pin, true)?, Outcome::Included) {
            return Ok(Outcome::Included);
        }
    }
    Err(io::Error::other(format!(
        "no verified cached copy for export\n  help: run `scpk install --frozen --verify --system {system}` first"
    )))
}

/// Resolve aliases before creating either root. Canonicalizing just the
/// existing paths misses a new directory nested inside the other cache.
fn resolved_root(path: &Path) -> io::Result<PathBuf> {
    let absolute = std::path::absolute(path)?;
    for parent in absolute.ancestors() {
        match parent.canonicalize() {
            Ok(resolved) => {
                let tail = absolute.strip_prefix(parent).expect("ancestor");
                if tail.components().any(|part| part == Component::ParentDir) {
                    return Err(io::Error::other("cannot resolve .. under a missing directory"));
                }
                return Ok(resolved.join(tail));
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(e),
        }
    }
    Err(io::Error::other("cannot resolve cache directory"))
}

// Protect the whole inventory, publication and pruning cycle, including
// when multiple workspaces use the same directory through different paths.
// Fail on contention to flag jobs that need separate upload directories.
#[cfg(not(windows))]
fn lock_export(dir: &Path) -> io::Result<File> {
    let lock = File::open(dir)?;
    lock.try_lock().map_err(|e| match e {
        fs::TryLockError::WouldBlock => io::Error::other("another export is using this directory"),
        fs::TryLockError::Error(e) => e,
    })?;
    Ok(lock)
}

#[cfg(windows)]
const EXPORT_LOCK: &str = ".scpk-export.lock";

#[cfg(windows)]
fn lock_export(dir: &Path) -> io::Result<File> {
    // Windows cannot lock a directory handle. Create exclusively and let
    // the OS remove the marker on close, including after a process crash.
    use std::os::windows::fs::OpenOptionsExt;
    const FILE_FLAG_DELETE_ON_CLOSE: u32 = 0x04000000;
    File::options().write(true).create_new(true).custom_flags(FILE_FLAG_DELETE_ON_CLOSE).open(dir.join(EXPORT_LOCK))
}

/// Accept an empty directory or a previous export. Refuse to mix arbitrary
/// files into an upload or recursively delete anything in a caller's directory.
fn prepare(dir: &Path, cache: &Path, export: bool) -> io::Result<(Option<File>, BTreeSet<PathBuf>)> {
    let mut previous = BTreeSet::new();
    let dir = dir.components().as_path();
    let resolved = resolved_root(dir)?;
    let cache = resolved_root(cache)?;
    if resolved.starts_with(&cache) || cache.starts_with(&resolved) {
        return Err(io::Error::other("transfer directory overlaps the shared Coursier cache"));
    }
    if export {
        fs::create_dir_all(dir)?;
    }
    match dir.symlink_metadata() {
        Err(e) if !export && e.kind() == io::ErrorKind::NotFound => return Ok((None, previous)),
        Err(e) => return Err(e),
        Ok(meta) if !meta.is_dir() => return Err(io::Error::other("expected a directory, refusing links")),
        _ => {}
    }
    let guard = export.then(|| lock_export(dir)).transpose()?;
    if export {
        let prefix = format!("scpk-v{FORMAT}-");
        for entry in fs::read_dir(dir)? {
            let entry = entry?;
            let name = entry.file_name();
            let name = name.to_str().unwrap_or_default();
            #[cfg(windows)]
            if name == EXPORT_LOCK {
                continue;
            }
            let payload = name
                .strip_prefix(&prefix)
                .is_some_and(|hash| hash.len() == 64 && hash.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')));
            let partial = name
                .strip_prefix(TEMP_PREFIX)
                .and_then(|s| s.strip_suffix(TEMP_SUFFIX))
                .is_some_and(|id| id.len() == TEMP_RANDOM && id.bytes().all(|b| b.is_ascii_alphanumeric()));
            if !entry.file_type()?.is_file() || !(payload || partial) {
                return Err(io::Error::other("use an empty directory or a previous scpk export"));
            }
            previous.insert(entry.path());
        }
    }
    Ok((guard, previous))
}

fn remove_stale(path: &Path) -> io::Result<()> {
    // Keep the lock through removal. A concurrent export may still be
    // writing a staging file, or may have just published it.
    let _guard = if path.extension().is_some_and(|ext| ext == "part") {
        let file = match File::open(path) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
            other => other?,
        };
        file.try_lock().map_err(io::Error::from)?;
        if !fs_util::is_current(&file, path) {
            return Ok(());
        }
        Some(file)
    } else {
        None
    };
    fs::remove_file(path)
}

enum Outcome {
    Included,
    Missing,
    Invalid,
    Present,
}

fn restore(source: &Path, root: &Path, dest: &Path, pin: &Pin<'_>) -> io::Result<Outcome> {
    if let Some(miss) = unavailable(source, pin)? {
        return Ok(miss);
    }
    // The configured cache root may itself be a link. Refuse redirects below
    // it before creating any descendants or opening the Coursier lock.
    let mut parent = root.to_owned();
    fs::create_dir_all(root)?;
    let unsafe_path = || io::Error::other(format!("unsafe cache path {}", dest.display()));
    let rel = dest.parent().and_then(|p| p.strip_prefix(root).ok()).ok_or_else(unsafe_path)?;
    for part in rel.components() {
        let Component::Normal(name) = part else { return Err(unsafe_path()) };
        parent.push(name);
        match fs::create_dir(&parent) {
            Ok(()) => {}
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists && parent.symlink_metadata()?.is_dir() => {}
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => return Err(unsafe_path()),
            Err(e) => return Err(e),
        }
    }
    let lock_path = fs_util::lock_path(dest);
    if [&lock_path, dest].iter().any(|p| p.symlink_metadata().is_ok_and(|m| !m.is_file())) {
        return Err(unsafe_path());
    }
    let lock = fs_util::acquire(&lock_path).map_err(io::Error::other)?;
    let result = (|| {
        if dest.try_exists()? && fs_util::sha256_file(dest)? == pin.sha256 {
            return Ok(Outcome::Present);
        }
        let outcome = copy(source, dest, pin, false)?;
        if matches!(outcome, Outcome::Included) {
            fs_util::remove_verdict(dest);
        }
        Ok(outcome)
    })();
    fs_util::release(lock, &lock_path);
    result
}

fn unavailable(source: &Path, pin: &Pin<'_>) -> io::Result<Option<Outcome>> {
    match source.symlink_metadata() {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(Some(Outcome::Missing)),
        Err(e) => Err(e),
        Ok(meta) if !meta.is_file() || meta.len() != pin.size => Ok(Some(Outcome::Invalid)),
        Ok(_) => Ok(None),
    }
}

/// Stream into a private sibling and verify the bytes actually copied. Never
/// publish a partial file or trust the size of a cache hit as proof of identity.
fn copy(source: &Path, dest: &Path, pin: &Pin<'_>, exporting: bool) -> io::Result<Outcome> {
    if let Some(miss) = unavailable(source, pin)? {
        return Ok(miss);
    }
    let mut input = File::open(source)?.take(pin.size);
    let mut tmp = tempfile::Builder::new()
        .prefix(TEMP_PREFIX)
        .rand_bytes(TEMP_RANDOM)
        .suffix(TEMP_SUFFIX)
        .tempfile_in(dest.parent().expect("payload parent"))?;
    if exporting {
        tmp.as_file().try_lock().map_err(io::Error::from)?;
    }
    let mut hash = Sha256::new();
    let mut buffer = vec![0u8; 65536];
    loop {
        let n = input.read(&mut buffer)?;
        if n == 0 {
            break;
        }
        tmp.write_all(&buffer[..n])?;
        hash.update(&buffer[..n]);
    }
    if tmp.as_file().metadata()?.len() != pin.size || fs_util::hex(&hash.finalize()) != pin.sha256 {
        return Ok(Outcome::Invalid);
    }
    tmp.persist(dest)?;
    Ok(Outcome::Included)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exports_exclude_other_writers_until_pruning_finishes() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path().join("snapshot");
        let cache = tmp.path().join("cache");
        let (guard, _) = prepare(&dir, &cache, true).unwrap();
        assert!(prepare(&dir.join("."), &cache, true).is_err());
        assert!(prepare(&tmp.path().join("other"), &cache, true).is_ok());
        drop(guard);
        assert!(prepare(&dir, &cache, true).is_ok());
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 0);
    }

    #[test]
    fn export_recognizes_only_abandoned_snapshot_temporaries() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path().join("snapshot");
        let cache = tmp.path().join("cache");
        fs::create_dir(&dir).unwrap();
        let part = dir.join(".scpk-snapshot-aBcD0123aBcD0123.part");
        let writer = File::create(&part).unwrap();
        writer.lock().unwrap();
        let (guard, previous) = prepare(&dir, &cache, true).unwrap();
        assert_eq!(previous.first(), Some(&part));
        assert!(remove_stale(&part).is_err());
        drop(writer);
        remove_stale(&part).unwrap();
        assert!(!part.exists());
        drop(guard);
        fs::write(dir.join(".tmp123456"), b"unrelated").unwrap();
        assert!(prepare(&dir, &cache, true).is_err());
    }

    #[test]
    fn fingerprint_includes_format_system_and_pin_identity() {
        let mut pins = [Pin { key: "g:a:1", sha256: "a".into(), size: 1 }];
        let original = fingerprint(1, "linux-x86_64", &pins);
        assert_ne!(original, fingerprint(2, "linux-x86_64", &pins));
        assert_ne!(original, fingerprint(1, "linux-aarch64", &pins));
        pins[0].sha256 = "b".into();
        assert_ne!(original, fingerprint(1, "linux-x86_64", &pins));
    }
}
