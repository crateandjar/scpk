//! Non-blocking maintenance of scpk's flat, private JVM caches.
//! Never recurse or follow an entry symlink when selecting files for removal.

use std::fs::{self, File, OpenOptions};
use std::io;
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

use scpk_fs::fs_util;
use serde::Serialize;

#[derive(Default, Debug, Serialize)]
pub struct Cleanup {
    pub files: usize,
    pub bytes: u64,
    pub skipped: usize,
}

impl Cleanup {
    /// Recheck the generation under its publication lock, also for previews.
    pub(crate) fn remove(&mut self, entry: &Entry, dry_run: bool) -> io::Result<bool> {
        if !entry.current()? {
            self.skipped += 1;
            return Ok(false);
        }
        if !dry_run && let Err(error) = fs::remove_file(&entry.path) {
            // Another cleaner can win after the metadata check. Windows may
            // also refuse deletion while a JVM still has the file open.
            if !gone_or_busy(&error) {
                return Err(error);
            }
            self.skipped += 1;
            return Ok(false);
        }
        self.files += 1;
        self.bytes += entry.len;
        Ok(true)
    }
}

fn gone_or_busy(error: &io::Error) -> bool {
    // ERROR_SHARING_VIOLATION and ERROR_LOCK_VIOLATION.
    error.kind() == io::ErrorKind::NotFound || (cfg!(windows) && matches!(error.raw_os_error(), Some(32 | 33)))
}

pub(crate) struct Entry {
    pub path: PathBuf,
    pub len: u64,
    pub modified: SystemTime,
}

impl Entry {
    pub fn read(path: PathBuf) -> io::Result<Option<Self>> {
        match path.symlink_metadata() {
            Ok(meta) if meta.is_file() => Ok(Some(Self { path, len: meta.len(), modified: meta.modified()? })),
            Ok(_) => Ok(None),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(e),
        }
    }

    pub fn current(&self) -> io::Result<bool> {
        Ok(Self::read(self.path.clone())?.is_some_and(|e| e.len == self.len && e.modified == self.modified))
    }

    pub fn old(&self, age: Duration) -> bool {
        self.modified.elapsed().is_ok_and(|elapsed| elapsed > age)
    }
}

pub(crate) fn entries(dir: &Path) -> io::Result<Vec<Entry>> {
    let mut files = Vec::new();
    let list = match fs::read_dir(dir) {
        Ok(list) => list,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(files),
        Err(e) => return Err(e),
    };
    for item in list {
        if let Some(entry) = Entry::read(item?.path())? {
            files.push(entry);
        }
    }
    Ok(files)
}

pub(crate) fn hex_key(key: &str, len: usize) -> bool {
    key.len() == len && key.bytes().all(|c| matches!(c, b'0'..=b'9' | b'a'..=b'f'))
}

/// Take the same fcntl lock as publication. A preview must never create a missing
/// lock file. Only unlink locks created here, while still holding the lock.
pub(crate) struct PublicationLock<'a> {
    _file: Option<File>,
    pub created: Option<&'a Path>,
}

impl Drop for PublicationLock<'_> {
    fn drop(&mut self) {
        if let Some(path) = self.created {
            let _ = fs::remove_file(path);
        }
    }
}

pub(crate) fn publication_lock(path: &Path, dry_run: bool) -> io::Result<Option<PublicationLock<'_>>> {
    publication_lock_with(path, dry_run, fs_util::try_lock)
}

pub(crate) fn publication_lock_with(
    path: &Path,
    dry_run: bool,
    try_lock: impl FnOnce(&File) -> io::Result<bool>,
) -> io::Result<Option<PublicationLock<'_>>> {
    let mut opts = OpenOptions::new();
    opts.read(true).write(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.custom_flags(libc::O_NOFOLLOW);
    }
    let (file, created) = match path.symlink_metadata() {
        Ok(meta) if meta.is_file() => match opts.open(path) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
            other => (other?, None),
        },
        Ok(_) => return Ok(None),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            if dry_run {
                return Ok(Some(PublicationLock { _file: None, created: None }));
            }
            match opts.create_new(true).open(path) {
                Ok(file) => (file, Some(path)),
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => return Ok(None),
                Err(e) => return Err(e),
            }
        }
        Err(e) => return Err(e),
    };
    match try_lock(&file) {
        Ok(true) if fs_util::is_current(&file, path) => Ok(Some(PublicationLock { _file: Some(file), created })),
        Ok(_) => Ok(None),
        Err(e) if unsupported_lock(&e) => {
            // Roll back only our own creation, never a contended or replaced lock.
            if created.is_some() && fs_util::is_current(&file, path) {
                fs::remove_file(path)?;
            }
            Ok(None)
        }
        Err(e) => Err(e),
    }
}

/// Readers hold a shared lock on the payload itself, independent of the short
/// publication lock. This also protects a JVM started by another scpk process.
pub(crate) fn reader(path: &Path) -> io::Result<File> {
    reader_with(path, File::try_lock_shared)
}

fn reader_with(path: &Path, lock: impl FnOnce(&File) -> Result<(), fs::TryLockError>) -> io::Result<File> {
    let file = File::open(path)?;
    // A filesystem without advisory locks can still serve cached files.
    // Contention means a cleaner owns the file, so the caller must retry.
    match lock(&file) {
        Ok(()) => {}
        Err(fs::TryLockError::Error(e)) if unsupported_lock(&e) => {}
        Err(e) => return Err(e.into()),
    }
    // Cleanup may have unlinked this generation between open and lock.
    if !fs_util::is_current(&file, path) {
        return Err(io::ErrorKind::NotFound.into());
    }
    Ok(file)
}

fn unsupported_lock(error: &io::Error) -> bool {
    #[cfg(unix)]
    if matches!(error.raw_os_error(), Some(libc::ENOSYS | libc::ENOLCK | libc::EOPNOTSUPP)) {
        return true;
    }
    error.kind() == io::ErrorKind::Unsupported
}

pub(crate) fn exclusive(path: &Path) -> io::Result<Option<File>> {
    let mut opts = File::options();
    opts.read(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let file = match opts.open(path) {
        Err(e) if gone_or_busy(&e) => return Ok(None),
        other => other?,
    };
    match file.try_lock() {
        Ok(()) => Ok(Some(file)),
        Err(fs::TryLockError::WouldBlock) => Ok(None),
        Err(fs::TryLockError::Error(e)) if unsupported_lock(&e) => Ok(None),
        Err(fs::TryLockError::Error(e)) => Err(e),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shared_readers_tolerate_unsupported_locks_but_respect_cleaners() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path().join("payload");
        let unsupported = |_: &File| Err(fs::TryLockError::Error(io::ErrorKind::Unsupported.into()));
        assert_eq!(reader_with(&path, unsupported).unwrap_err().kind(), io::ErrorKind::NotFound);
        fs::write(&path, b"data").unwrap();
        assert_eq!(reader_with(&path, unsupported).unwrap().metadata().unwrap().len(), 4);
        let busy = reader_with(&path, |_| Err(fs::TryLockError::WouldBlock));
        assert_eq!(busy.unwrap_err().kind(), io::ErrorKind::WouldBlock);
        let _held = reader(&path).unwrap();
        assert!(exclusive(&path).unwrap().is_none());
    }

    #[test]
    fn unsupported_publication_lock_only_rolls_back_its_own_creation() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path().join("helper.jar.lock");
        let unsupported = |_: &File| Err(io::ErrorKind::Unsupported.into());
        assert!(publication_lock_with(&path, false, unsupported).unwrap().is_none());
        assert!(!path.exists());
        fs::write(&path, b"existing").unwrap();
        assert!(publication_lock_with(&path, false, unsupported).unwrap().is_none());
        assert_eq!(fs::read(path).unwrap(), b"existing");
    }

    #[test]
    fn concurrent_removal_is_skipped_without_hiding_permission_errors() {
        assert!(gone_or_busy(&io::ErrorKind::NotFound.into()));
        assert!(!gone_or_busy(&io::ErrorKind::PermissionDenied.into()));
        assert_eq!(gone_or_busy(&io::Error::from_raw_os_error(32)), cfg!(windows));
    }
}
