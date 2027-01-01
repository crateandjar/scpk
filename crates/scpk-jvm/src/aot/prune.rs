//! One eviction policy for automatic publication, manual pruning and previews.

use super::*;
use crate::cache::{Cleanup, Entry, entries, exclusive, hex_key, publication_lock};
use std::io;

#[derive(Clone, Copy, Debug, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Limits {
    pub max_bytes: u64,
    pub max_per_helper: usize,
    pub max_age_seconds: Option<u64>,
}

impl Default for Limits {
    fn default() -> Self {
        Self { max_bytes: DEFAULT_MAX_BYTES, max_per_helper: DEFAULT_MAX_PER_HELPER, max_age_seconds: None }
    }
}

impl std::fmt::Display for Limits {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{} bytes, {} archives per helper", self.max_bytes, self.max_per_helper)?;
        if let Some(seconds) = self.max_age_seconds {
            write!(f, ", max age {seconds}s")?;
        }
        Ok(())
    }
}

impl Limits {
    pub fn from_env(max_bytes: Option<u64>, max_age_seconds: Option<u64>) -> Result<Self, String> {
        fn read<T>(name: &str, parse: impl FnOnce(&str) -> Option<T>, hint: &str) -> Result<Option<T>, String> {
            let Some(value) = std::env::var_os(name).filter(|s| !s.is_empty()) else { return Ok(None) };
            value.to_str().and_then(parse).map(Some).ok_or_else(|| format!("{name} must be {hint}"))
        }
        Ok(Self {
            max_bytes: match max_bytes {
                Some(bytes) => bytes,
                None => {
                    read("SCPK_AOT_MAX_SIZE", parse_size, "bytes or a size like 256m")?.unwrap_or(DEFAULT_MAX_BYTES)
                }
            },
            max_per_helper: read("SCPK_AOT_MAX_PER_HELPER", |s| s.parse().ok(), "a non-negative integer")?
                .unwrap_or(DEFAULT_MAX_PER_HELPER),
            max_age_seconds: match max_age_seconds {
                Some(seconds) => Some(seconds),
                None => read("SCPK_AOT_MAX_AGE", parse_age, "an age like 30d, 12h, 10m or 60s")?,
            },
        })
    }
}

pub fn parse_size(s: &str) -> Option<u64> {
    crate::worker::parse_size_min(s, 0)
}

pub fn parse_age(s: &str) -> Option<u64> {
    let (number, unit) = s.split_at_checked(s.len().checked_sub(1)?)?;
    let multiplier = match unit {
        "d" => 86400,
        "h" => 3600,
        "m" => 60,
        "s" => 1,
        _ => return None,
    };
    number.parse::<u64>().ok()?.checked_mul(multiplier)
}

struct Archive {
    file: Entry,
    helper: String,
    last_used: SystemTime,
    attempted: bool,
}

/// Only the exact names we produce, including pre-rustier resolver archives.
fn managed(stem: &str) -> Option<&str> {
    let (helper, key) = stem.rsplit_once('-')?;
    (matches!(helper, "compile-worker" | "tool" | "resolver") && hex_key(key, KEY_LEN)).then_some(helper)
}

fn temporary(name: &str) -> Option<&str> {
    let (stem, suffix) = name.split_once(".aot.tmp-")?;
    let (pid, seq) = suffix.strip_suffix(".config").unwrap_or(suffix).split_once('-')?;
    pid.parse::<u32>().ok()?;
    seq.parse::<u64>().ok()?;
    managed(stem)?;
    Some(stem)
}

fn evict(archive: &Archive, dry_run: bool, report: &mut Cleanup) -> io::Result<bool> {
    let mut skip = || {
        report.skipped += 1;
        Ok(false)
    };
    let file = &archive.file;
    let path = file.path.with_extension("lock");
    let Some(_local) = InProcessGuard::try_acquire(&file.path) else { return skip() };
    let Some(publication) = publication_lock(&path, dry_run)? else { return skip() };
    let Some(_unused) = exclusive(&file.path)? else { return skip() };
    let lock = if publication.created.is_some() { None } else { Entry::read(path.clone())? };
    if lock.as_ref().is_some_and(|l| l.modified > archive.last_used) {
        return skip();
    }
    if !report.remove(file, dry_run)? {
        return Ok(false);
    }
    if let Some(lock) = lock {
        report.remove(&lock, dry_run)?;
    }
    Ok(true)
}

/// After publishing, never evict the new archive. Invalid settings must not
/// trigger unexpected automatic deletion or break an otherwise valid build.
pub(super) fn after_publish(path: &Path) {
    if let Some(dir) = path.parent()
        && let Ok(limits) = Limits::from_env(None, None)
        // The configured training directory can be a symlink or project-local.
        // Retain its original spelling for the keep path and in-process locks.
        && let Ok(resolved) = dir.canonicalize()
        && scpk_fs::cache::check_outside_read_only(
            &resolved,
            &scpk_fs::cache::cache_dir(),
            scpk_fs::cache::legacy_resolver_dir().as_deref(),
        ).is_ok()
    {
        let _ = prune(dir, Some(path), limits, false, false);
    }
}

pub fn prune(dir: &Path, keep: Option<&Path>, limits: Limits, clean: bool, dry_run: bool) -> io::Result<Cleanup> {
    let mut report = Cleanup::default();
    let mut archives = Vec::new();
    let mut counts = HashMap::new();
    let mut bytes = 0u64;
    for file in entries(dir)? {
        let Some(name) = file.path.file_name().and_then(OsStr::to_str) else { continue };
        if let Some(stem) = name.strip_suffix(".aot")
            && let Some(helper) = managed(stem)
        {
            let lock = Entry::read(file.path.with_extension("lock"))?;
            let last_used = lock.map_or(file.modified, |l| l.modified.max(file.modified));
            bytes = bytes.saturating_add(file.len);
            *counts.entry(helper.to_owned()).or_insert(0usize) += 1;
            archives.push(Archive { helper: helper.into(), file, last_used, attempted: false });
            continue;
        }
        let orphan = name.strip_suffix(".lock").filter(|s| managed(s).is_some());
        let Some(stem) = orphan.or_else(|| temporary(name)) else { continue };
        if !file.old(STALE_LEFTOVER_AGE) {
            continue;
        }
        let archive = dir.join(format!("{stem}.aot"));
        let lock = archive.with_extension("lock");
        if orphan.is_some() && archive.try_exists()? {
            continue;
        }
        let Some(_local) = InProcessGuard::try_acquire(&archive) else {
            report.skipped += 1;
            continue;
        };
        let Some(_publication) = publication_lock(&lock, dry_run)? else {
            report.skipped += 1;
            continue;
        };
        if orphan.is_none() || !archive.try_exists()? {
            report.remove(&file, dry_run)?;
        }
    }

    archives.sort_by(|a, b| a.last_used.cmp(&b.last_used).then_with(|| a.file.path.cmp(&b.file.path)));
    // First enforce age and per-helper caps, then spend the remaining byte
    // budget across helpers. A locked entry still counts toward both caps.
    for size_pass in [false, true] {
        for archive in &mut archives {
            if archive.attempted || keep == Some(&archive.file.path) {
                continue;
            }
            let count = counts.get_mut(&archive.helper).expect("counted archive");
            let expired = limits
                .max_age_seconds
                .is_some_and(|s| archive.last_used.elapsed().is_ok_and(|age| age > Duration::from_secs(s)));
            if size_pass {
                if bytes <= limits.max_bytes {
                    break;
                }
            } else if !clean && !expired && *count <= limits.max_per_helper {
                continue;
            }
            archive.attempted = true;
            if evict(archive, dry_run, &mut report)? {
                bytes = bytes.saturating_sub(archive.file.len);
                *count -= 1;
            }
        }
    }
    Ok(report)
}
