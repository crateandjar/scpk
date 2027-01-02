//! Inventory and explicit reuse for checkouts created outside scpk.
use super::*;
use WorktreeError::{Command, Usage};
use schemars::JsonSchema;
use scpk_model::out_layout::OutLayout;
use std::sync::atomic::AtomicBool;

#[derive(Debug, Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
pub struct Inventory {
    #[schemars(extend("const" = 1))]
    pub schema_version: u32,
    pub current: PathBuf,
    pub worktrees: Vec<Checkout>,
}

#[derive(Debug, Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
pub struct Checkout {
    pub path: PathBuf,
    pub branch: Option<String>,
    pub head: Option<String>,
    pub stale: bool,
    pub seeded_from: Option<PathBuf>,
    pub mode: Option<SeedMode>,
}

fn registered(path: &Path, common: &Path) -> bool {
    path.is_dir()
        && git_toplevel(path).is_ok_and(|root| root == path)
        && git_common_dir(path).is_ok_and(|dir| dir == common)
}

pub fn list(start: &Path) -> Result<Inventory, WorktreeError> {
    let current = git_toplevel(start)?;
    let common = git_common_dir(start)?;
    let mut worktrees = vec![];
    for wt in git_worktrees(start)?.into_iter().filter(|wt| !wt.bare) {
        let path = canonical_clean(&wt.path).unwrap_or(wt.path);
        let stale = wt.prunable || !registered(&path, &common);
        let file = metadata_dir(&common).join(metadata_file_name(&path));
        let metadata = (!stale)
            .then(|| fs::read(file).ok())
            .flatten()
            .and_then(|bytes| serde_json::from_slice::<WorktreeMetadata>(&bytes).ok())
            .filter(|meta| meta.worktree == path);
        worktrees.push(Checkout {
            path,
            branch: wt.branch,
            head: wt.head,
            stale,
            mode: metadata.as_ref().map(|m| m.mode),
            seeded_from: metadata.and_then(|m| m.seeded_from),
        });
    }
    Ok(Inventory { schema_version: 1, current, worktrees })
}

#[derive(Debug, Copy, Clone, Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
pub enum Outcome {
    Seeded,
    NoOutputs,
    AlreadyBuilt,
    SourceBusy,
    DestinationBusy,
}

#[derive(Debug, Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
pub struct SeedResult {
    #[schemars(extend("const" = 1))]
    pub schema_version: u32,
    pub worktree: PathBuf,
    pub workspace: PathBuf,
    pub outcome: Outcome,
    pub seed: SeedReport,
}

impl SeedResult {
    pub fn message(&self) -> String {
        match self.outcome {
            Outcome::Seeded => format!(
                "Seeded {} files ({}) from {}",
                self.seed.files,
                self.seed.mode,
                self.seed.source.as_deref().unwrap_or(Path::new("?")).display()
            ),
            Outcome::NoOutputs => "No portable outputs found in sibling worktrees.".into(),
            Outcome::AlreadyBuilt => "Destination already contains outputs. Nothing changed.".into(),
            Outcome::SourceBusy => "Source workspace busy. Retry after the build finishes.".into(),
            Outcome::DestinationBusy => "Destination workspace busy. Retry after the build finishes.".into(),
        }
    }
}

fn failure(e: io::Error) -> WorktreeError {
    Command(format!("seeding build outputs: {e}"))
}

fn check_layout(root: &Path) -> Result<(), WorktreeError> {
    // Do not follow a checked-in symlink to another checkout (or a foreign lock).
    for path in [root.join(OutLayout::SCPK_DIR), OutLayout::root(root), OutLayout::lock_file(root)] {
        match fs::symlink_metadata(&path) {
            Ok(meta) if meta.is_symlink() => return Err(Usage(format!("refusing symlink {}", path.display()))),
            Err(err) if err.kind() != io::ErrorKind::NotFound => return Err(failure(err)),
            _ => {}
        }
    }
    Ok(())
}

fn workspace_at(path: &Path) -> bool {
    canonical_clean(path).is_ok_and(|p| p == path)
        && scpk_model::workspace::find_root(path).is_ok_and(|(p, _)| fs_util::without_verbatim_prefix(p) == path)
}

fn try_build_lock(root: &Path) -> Result<Option<fs::File>, WorktreeError> {
    // One attempt only. Two checkouts can simultaneously request each other's outputs.
    crate::compile::workspace_lock_unless(root, &AtomicBool::new(true)).map_err(|e| Command(e.to_string()))
}

pub fn seed(start: &Path, from: Option<&Path>, require_root: bool) -> Result<SeedResult, WorktreeError> {
    let current = git_toplevel(start)?;
    let common = git_common_dir(start)?;
    let (root, _) = scpk_model::workspace::find_root(start).map_err(|e| Usage(e.to_string()))?;
    let root = fs_util::without_verbatim_prefix(root);
    if require_root && canonical_clean(start).map_err(failure)? != root {
        return Err(Usage(format!("expected the workspace root at {}", start.display())));
    }
    let rel =
        root.strip_prefix(&current).map_err(|_| Usage("workspace must be inside the current Git checkout".into()))?;
    let existing = git_worktrees(start)?;
    let live = |path: &Path| {
        existing.iter().any(|wt| !wt.bare && !wt.prunable && canonical_clean(&wt.path).is_ok_and(|p| p == path))
    };
    if !live(&current) || !registered(&current, &common) {
        return Err(Usage("not a registered Git checkout".into()));
    }
    check_layout(&root)?;
    let eligible = |path: &Path| {
        let ws = path.join(rel);
        registered(path, &common)
            && workspace_at(&ws)
            && git_toplevel(&ws).is_ok_and(|p| p == path)
            && check_layout(&ws).is_ok()
    };
    let explicit = from
        .map(|path| {
            let path = canonical_clean(&start.join(path)).map_err(|e| Usage(format!("invalid --from: {e}")))?;
            if path == current || !live(&path) || !eligible(&path) {
                return Err(Usage(
                    "--from must be a different registered sibling checkout with the same workspace path".into(),
                ));
            }
            Ok(path)
        })
        .transpose()?;
    let mut report = SeedResult {
        schema_version: 1,
        worktree: current.clone(),
        workspace: root.clone(),
        outcome: Outcome::NoOutputs,
        seed: SeedReport { mode: SeedMode::None, source: explicit.clone(), files: 0 },
    };
    let dst = OutLayout::root(&root);
    let Some(_destination) = try_build_lock(&root)? else {
        report.outcome = Outcome::DestinationBusy;
        return Ok(report);
    };
    for entry in fs::read_dir(&dst).map_err(failure)? {
        if entry.map_err(failure)?.file_name() != OutLayout::LOCK_FILE {
            report.outcome = Outcome::AlreadyBuilt;
            return Ok(report);
        }
    }
    let source = match explicit {
        Some(src) => src,
        None => {
            let head = git_output(&current, &["rev-parse", "HEAD"])?;
            let Some((src, _)) = nearest_source(&current, head.trim(), &current, rel, &existing, |path, out| {
                eligible(path) && has_seedable_files(out, out, true)
            }) else {
                return Ok(report);
            };
            src
        }
    };
    report.seed.source = Some(source.clone());
    let src = source.join(rel);
    let out = OutLayout::root(&src);
    if !out.try_exists().map_err(failure)? {
        return Ok(report);
    }
    let Some(_source) = try_build_lock(&src)? else {
        report.outcome = Outcome::SourceBusy;
        return Ok(report);
    };
    if !eligible(&source) || !registered(&current, &common) {
        return Err(Usage("checkout changed during seeding".into()));
    }
    let staging =
        tempfile::Builder::new().prefix(".out-seed-").tempdir_in(root.join(OutLayout::SCPK_DIR)).map_err(failure)?;
    let ready = staging.path().join("ready");
    let (mode, files) = cow::clone_outputs(&out, &ready, true)?;
    if files == 0 {
        return Ok(report);
    }
    publish(&ready, &dst)?;
    report.outcome = Outcome::Seeded;
    report.seed.mode = mode;
    report.seed.files = files;
    record_metadata(&common, &current, &report.seed);
    Ok(report)
}

// Keep out/.lock in place for builds already waiting on that inode. Stage every
// variant first and roll back just the entries we published on a rename error.
fn publish(ready: &Path, dst: &Path) -> Result<(), WorktreeError> {
    let names = fs::read_dir(ready)
        .map_err(failure)?
        .map(|e| e.map(|e| e.file_name()))
        .collect::<io::Result<Vec<_>>>()
        .map_err(failure)?;
    for (index, name) in names.iter().enumerate() {
        if let Err(err) = fs::rename(ready.join(name), dst.join(name)) {
            for prior in &names[..index] {
                fs::rename(dst.join(prior), ready.join(prior))
                    .map_err(|e| Command(format!("{err}; rollback failed: {e}")))?;
            }
            return Err(failure(err));
        }
    }
    Ok(())
}
