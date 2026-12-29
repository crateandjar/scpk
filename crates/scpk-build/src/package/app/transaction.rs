//! A destination can be shared by builds in different workspaces. Serialize
//! staging, publication and recovery independently of the workspace lock.

use std::fs::{self, File};
use std::io;
use std::path::{Path, PathBuf};

use scpk_fs::fs_util;
use tempfile::{Builder, TempDir};

use crate::package::{APP_LOCK_FILE, APP_TRANSACTION_PREFIX};

const MARKER: &str = ".scpk-owner";

pub(super) struct Transaction {
    root: PathBuf,
    dir: TempDir,
    // Keep the lock file in place: unlinking it could strand a waiter on the
    // old inode while a new writer takes a lock on a different file.
    _lock: File,
}

impl Transaction {
    pub(super) fn begin(destination: &Path) -> io::Result<Self> {
        let root = destination.canonicalize()?;
        let parent = root.parent().ok_or_else(|| io::Error::other("cannot package at filesystem root"))?;
        let lock = lock(&root)?;
        let dir = staging_dir(&root, parent, |from, to| fs::rename(from, to))?;
        Ok(Self { root, dir, _lock: lock })
    }

    pub(super) fn path(&self) -> &Path {
        self.dir.path()
    }

    pub(super) fn preserve(&mut self) {
        self.dir.disable_cleanup(true);
    }

    // Only a successful publication (including an up-to-date check) proves
    // that backups left by earlier interrupted attempts are no longer needed.
    pub(super) fn finish(self) {
        // Publication is committed. A busy backup or unreadable parent must
        // not suppress the artifact report or prevent other cleanup attempts.
        drop(self.dir);
        cleanup(&self.root, &self.root);
        let parent = self.root.parent().expect("validated application parent");
        cleanup(&self.root, parent);
    }
}

fn lock(root: &Path) -> io::Result<File> {
    let path = root.join(APP_LOCK_FILE);
    if path.is_symlink() || (path.try_exists()? && !path.is_file()) {
        return Err(io::Error::other(format!("expected a regular lock file at {}", path.display())));
    }
    let file = File::options().create(true).truncate(false).read(true).write(true).open(path)?;
    match file.try_lock() {
        Ok(()) => {}
        Err(fs::TryLockError::WouldBlock) => {
            scpk_fs::notify_lock_wait(&format!(
                "waiting for another scpk package command to finish writing to {}…",
                root.display()
            ));
            file.lock()?;
        }
        Err(fs::TryLockError::Error(e)) => return Err(e),
    }
    Ok(file)
}

// Probe an actual rename, since separate bind mounts can report the same
// device number. Both ends are private so the probe cannot overwrite user files.
fn staging_dir(root: &Path, parent: &Path, rename: impl FnOnce(&Path, &Path) -> io::Result<()>) -> io::Result<TempDir> {
    let create = |location: &Path| -> io::Result<TempDir> {
        let dir = Builder::new().prefix(APP_TRANSACTION_PREFIX).tempdir_in(location)?;
        fs::write(dir.path().join(MARKER), marker(root, dir.path()))?;
        Ok(dir)
    };
    let inside = create(root)?;
    if let Ok(sibling) = create(parent) {
        let probe = inside.path().join("probe");
        File::create_new(&probe)?;
        if rename(&probe, &sibling.path().join("probe")).is_ok() {
            return Ok(sibling);
        }
        fs::remove_file(probe)?;
    }
    Ok(inside)
}

fn marker(root: &Path, dir: &Path) -> String {
    // Internal staging travels with the distribution. Siblings share a
    // parent with other destinations and must identify the locked root.
    let id = if dir.parent() == Some(root) {
        "internal".to_owned()
    } else {
        fs_util::sha256_hex(root.as_os_str().as_encoded_bytes())
    };
    format!("scpk app v1\n{id}\n{}", dir.file_name().unwrap().to_string_lossy())
}

fn cleanup(root: &Path, location: &Path) {
    let Ok(entries) = fs::read_dir(location) else { return };
    for entry in entries.flatten() {
        if !entry.file_name().to_str().is_some_and(|n| n.starts_with(APP_TRANSACTION_PREFIX))
            || !entry.file_type().is_ok_and(|t| t.is_dir())
        {
            continue;
        }
        let path = entry.path();
        let owner = path.join(MARKER);
        let expected = marker(root, &path);
        if path != root
            && fs::symlink_metadata(&owner).is_ok_and(|m| m.is_file() && m.len() == expected.len() as u64)
            && fs::read(&owner).is_ok_and(|bytes| bytes == expected.as_bytes())
        {
            let _ = fs::remove_dir_all(path);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn destination_lock_reports_contention_once_and_resumes() {
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path();
        let holder = lock(root).unwrap();
        let (tx, rx) = std::sync::mpsc::channel();
        std::thread::scope(|scope| {
            let waiter = scope.spawn(move || {
                scpk_fs::with_lock_wait_listener(
                    move |msg| tx.send(msg.to_owned()).unwrap(),
                    || {
                        drop(lock(root).unwrap());
                        // Reacquiring an uncontended lock must be silent.
                        drop(lock(root).unwrap());
                    },
                );
            });
            let notice = rx.recv_timeout(std::time::Duration::from_secs(10));
            drop(holder);
            waiter.join().unwrap();
            assert_eq!(
                notice.unwrap(),
                format!("waiting for another scpk package command to finish writing to {}…", root.display())
            );
            assert!(rx.try_recv().is_err());
        });
    }

    #[test]
    fn fallback_and_recovery_are_scoped_to_the_locked_destination() {
        let tmp = tempfile::tempdir().unwrap();
        let parent = tmp.path().canonicalize().unwrap();
        let root = parent.join("dist");
        let other = parent.join("other");
        fs::create_dir(&root).unwrap();
        fs::create_dir(&other).unwrap();

        let active = Transaction::begin(&other).unwrap();
        let mut old = Transaction::begin(&root).unwrap();
        assert_eq!(old.path().parent(), Some(parent.as_path()));
        let contender = File::options().read(true).write(true).open(root.join(APP_LOCK_FILE)).unwrap();
        assert!(matches!(contender.try_lock(), Err(fs::TryLockError::WouldBlock)));
        drop(contender);
        let backup = old.path().join("backup");
        fs::create_dir(&backup).unwrap();
        fs::write(backup.join("0"), "last good output").unwrap();
        old.preserve();
        drop(old);

        let internal = staging_dir(&root, &parent, |_, _| Err(io::ErrorKind::CrossesDevices.into())).unwrap().keep();
        assert_eq!(internal.parent(), Some(root.as_path()));
        let unmarked = parent.join(".scpk-app-txn-unrelated");
        fs::create_dir(&unmarked).unwrap();
        let copied = root.join(".scpk-app-txn-copy");
        fs::create_dir(&copied).unwrap();
        fs::copy(internal.join(MARKER), copied.join(MARKER)).unwrap();

        // A failed retry drops only its own scratch files.
        drop(Transaction::begin(&root).unwrap());
        assert_eq!(fs::read(backup.join("0")).unwrap(), b"last good output");
        assert!(internal.exists());
        Transaction::begin(&root).unwrap().finish();
        assert!(!backup.exists());
        assert!(!internal.exists());
        assert!(unmarked.is_dir() && copied.is_dir() && active.path().is_dir());
    }

    #[test]
    fn moved_output_recovers_internal_staging_without_touching_nested_builds() {
        let tmp = tempfile::tempdir().unwrap();
        let parent = tmp.path().canonicalize().unwrap();
        let root = parent.join("dist");
        fs::create_dir(&root).unwrap();
        let old = staging_dir(&root, &parent, |_, _| Err(io::ErrorKind::CrossesDevices.into())).unwrap().keep();
        let moved = parent.join("moved");
        fs::rename(root, &moved).unwrap();
        let stale = moved.join(old.file_name().unwrap());
        assert!(stale.exists());
        let nested = moved.join("nested");
        fs::create_dir(&nested).unwrap();
        let active = Transaction::begin(&nested).unwrap();
        assert_eq!(active.path().parent(), Some(moved.as_path()));
        Transaction::begin(&moved).unwrap().finish();
        assert!(!stale.exists());
        assert!(active.path().exists());
    }

    #[cfg(unix)]
    #[test]
    fn recovery_never_follows_symlinks() {
        use std::os::unix::fs::symlink;
        let tmp = tempfile::tempdir().unwrap();
        let root = tmp.path().canonicalize().unwrap().join("dist");
        fs::create_dir(&root).unwrap();
        let outside = tmp.path().join("outside");
        fs::create_dir(&outside).unwrap();
        let link = root.join(".scpk-app-txn-link");
        let file = outside.join(MARKER);
        fs::write(&file, marker(&root, &link)).unwrap();
        symlink(&outside, &link).unwrap();
        Transaction::begin(&root).unwrap().finish();
        assert!(link.is_symlink() && file.exists());

        let fake = root.join(".scpk-app-txn-fake");
        fs::create_dir(&fake).unwrap();
        fs::write(&file, marker(&root, &fake)).unwrap();
        symlink(&file, fake.join(MARKER)).unwrap();
        Transaction::begin(&root).unwrap().finish();
        assert!(fake.exists());
    }
}
