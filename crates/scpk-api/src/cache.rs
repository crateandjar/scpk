//! Machine cache management and workspace dependency transfers.

use std::collections::BTreeMap;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::time::Duration;

use scpk_build::toolchain;
use scpk_fs::cache;
use scpk_jvm::{aot, daemon, helpers};
use serde::Serialize;

use crate::{CommandError, ErrorKind};
pub use scpk_jvm::aot::{Limits, parse_age, parse_size};
pub use scpk_jvm::cache::Cleanup;

#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum Category {
    Aot,
    Helpers,
    Daemons,
    Artifacts,
    LegacyResolver,
}

impl Category {
    pub const MANAGED: [Self; 3] = [Self::Aot, Self::Helpers, Self::Daemons];

    pub fn name(self) -> &'static str {
        match self {
            Self::Aot => "aot",
            Self::Helpers => "helpers",
            Self::Daemons => "daemons",
            Self::Artifacts => "artifacts",
            Self::LegacyResolver => "legacyResolver",
        }
    }
}

pub type Roots = BTreeMap<Category, PathBuf>;

pub fn dirs() -> Result<Roots, CommandError> {
    let missing = || CommandError::new("cannot find the user cache directory, set SCPK_CACHE_DIR");
    Ok(BTreeMap::from([
        (Category::Aot, aot::cache_dir().ok_or_else(missing)?),
        (Category::Helpers, helpers::cache_dir().map_err(|e| CommandError::new(e.to_string()))?),
        (Category::Daemons, daemon::cache_dir().map_err(|e| CommandError::new(e.to_string()))?),
        (Category::Artifacts, cache::artifact_dir().map_err(|e| CommandError::new(e.to_string()))?),
        (Category::LegacyResolver, cache::legacy_resolver_dir().ok_or_else(missing)?),
    ]))
}

pub fn limits() -> Result<Limits, CommandError> {
    limits_with_overrides(None, None)
}

pub fn limits_with_overrides(max_bytes: Option<u64>, max_age_seconds: Option<u64>) -> Result<Limits, CommandError> {
    Limits::from_env(max_bytes, max_age_seconds)
        .map_err(|msg| CommandError { kind: ErrorKind::Config, ..CommandError::new(msg) })
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Usage {
    pub path: PathBuf,
    pub files: usize,
    pub bytes: u64,
    pub read_only: bool,
}

fn usage(category: Category, path: PathBuf) -> io::Result<Usage> {
    let read_only = !Category::MANAGED.contains(&category);
    let mut result = Usage { path: path.clone(), files: 0, bytes: 0, read_only };
    if !path.try_exists()? {
        return Ok(result);
    }
    if category == Category::Daemons && daemon::existing_dir().is_none() {
        return Err(io::Error::other("unsafe daemon directory"));
    }
    // Only the read-only caches contain nested trees. Never follow links below a root.
    let mut pending = vec![path];
    while let Some(dir) = pending.pop() {
        for item in fs::read_dir(dir)? {
            let item = item?;
            let meta = match item.metadata() {
                Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
                other => other?,
            };
            if meta.is_file() {
                result.files += 1;
                result.bytes += meta.len();
            } else if meta.is_dir() && read_only {
                pending.push(item.path());
            }
        }
    }
    Ok(result)
}

pub fn info(roots: &Roots) -> Result<BTreeMap<Category, Usage>, CommandError> {
    roots
        .iter()
        .map(|(&category, path)| {
            usage(category, path.clone())
                .map(|usage| (category, usage))
                .map_err(|e| CommandError::new(format!("{}: {e}", path.display())))
        })
        .collect()
}

pub struct Request {
    pub categories: Vec<Category>,
    pub clean: bool,
    pub dry_run: bool,
    pub older_than: Option<u64>,
    pub limits: Limits,
}

pub fn maintain(roots: &Roots, request: &Request) -> Result<BTreeMap<Category, Cleanup>, CommandError> {
    use Category::*;
    // Validate the whole selection before the first removal, including aliases
    // into either read-only cache.
    for category in &request.categories {
        if !Category::MANAGED.contains(category) {
            return Err(CommandError::usage(format!("{} is read-only", category.name())));
        }
        let path = &roots[category];
        cache::check_cleanup_root(path, &roots[&Artifacts], &roots[&LegacyResolver])
            .map_err(|e| CommandError::new(format!("{}: {e}", path.display())))?;
        if *category == Daemons && path.exists() && daemon::existing_dir().as_ref() != Some(path) {
            return Err(CommandError::new(format!("{}: unsafe daemon directory", path.display())));
        }
    }

    let mut report = BTreeMap::new();
    let age = |days: u64| (!request.clean).then(|| Duration::from_secs(request.older_than.unwrap_or(days * 86400)));
    for &category in &request.categories {
        let path = &roots[&category];
        let result = match category {
            Aot => aot::prune(path, None, request.limits, request.clean, request.dry_run),
            Helpers => helpers::prune(path, age(30), request.dry_run),
            Daemons => daemon::prune(path, age(7), request.dry_run),
            Artifacts | LegacyResolver => unreachable!("validated above"),
        };
        report.insert(category, result.map_err(|e| CommandError::new(format!("{}: {e}", path.display())))?);
    }
    Ok(report)
}

pub use scpk_resolve::install::snapshot::{Operation, Report};

/// Validate and project a single frozen workspace snapshot, without network
/// access or materializing the executable's separate helper runtime.
pub fn dependencies(start: &Path, system: Option<&str>, operation: Operation) -> Result<Report, crate::InstallError> {
    if let Some(system) = system {
        crate::check_system_name(system)?;
    }
    let ws = scpk_model::workspace::load(start)?;
    let graph = scpk_model::graph::Graph::build(&ws)?;
    crate::check_project_jdk(&ws, true)?;
    let installed = toolchain::ensure_without_restore(&ws, &graph, true, system)?;
    if let Some(runtime) = toolchain::install_options().runtime {
        installed.lock.check_runtime(runtime).map_err(scpk_resolve::install::InstallError::Resolve)?;
    }
    Ok(scpk_resolve::install::snapshot::run(&ws, &installed.lock, operation)?)
}
