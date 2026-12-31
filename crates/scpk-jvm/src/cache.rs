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
        if !dry_run {
            fs::remove_file(&entry.path)?;
        }
        self.files += 1;
        self.bytes += entry.len;
        Ok(true)
    }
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
    key.len() == len && key.bytes().all(|c| c.is_ascii_hexdigit())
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
    Ok(fs_util::lock_opened(file, path)?.map(|file| PublicationLock { _file: Some(file), created }))
}

/// Readers hold a shared lock on the payload itself, independent of the short
/// publication lock. This also protects a JVM started by another scpk process.
pub(crate) fn reader(path: &Path) -> io::Result<File> {
    let file = File::open(path)?;
    file.try_lock_shared()?;
    // Cleanup may have unlinked this generation between open and lock.
    if !fs_util::is_current(&file, path) {
        return Err(io::ErrorKind::NotFound.into());
    }
    Ok(file)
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
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        other => other?,
    };
    match file.try_lock() {
        Ok(()) => Ok(Some(file)),
        Err(fs::TryLockError::WouldBlock) => Ok(None),
        Err(fs::TryLockError::Error(e)) => Err(e),
    }
}
