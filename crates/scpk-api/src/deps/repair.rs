//! Offline lock evidence and guarded, in-memory dependency simulations.
use std::collections::{BTreeMap, BTreeSet};
use std::path::Path;
use std::sync::atomic::AtomicBool;
use std::time::{Duration, Instant};

use schemars::JsonSchema;
use scpk_model::{filter, graph::Graph, lockfile::Lockfile, workspace};
use scpk_resolve::install::{
    self, InstallError, InstallSummary,
    conflicts::{self, Context, Finding, Verdict},
};
use serde::Serialize;

use super::{DepsError, EditPlan, TargetedPin, UpdateChange, UpdateOptions, update::plan_pins};

#[derive(Debug, Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
pub struct ConflictReport {
    #[schemars(extend("const"=true))]
    pub ok: bool,
    #[schemars(extend("const"=1))]
    pub schema_version: u32,
    pub status: &'static str,
    pub findings: Vec<Finding>,
}

pub fn conflicts(start: &Path, filters: &[String]) -> Result<ConflictReport, DepsError> {
    let ws = workspace::load(start)?;
    let graph = Graph::build(&ws)?;
    let cwd = start.canonicalize().map_err(|e| DepsError::Usage(e.to_string()))?;
    let selected = filter::select(&ws, &graph, filters, &cwd)?;
    let (status, findings) = match Lockfile::read(&ws.root).map_err(InstallError::from)? {
        None => ("missing", vec![]),
        Some(lock) if !install::variant_inputs_current(&ws, &graph, &lock)? => ("stale", vec![]),
        Some(lock) => match conflicts::offline(&ws, &graph, &lock, &selected).map_err(InstallError::from)? {
            None => ("unavailable", vec![]),
            Some(findings) => ("current", findings),
        },
    };
    Ok(ConflictReport { ok: true, schema_version: 1, status, findings })
}

#[derive(Debug, Serialize, JsonSchema)]
pub struct ClasspathChange {
    #[serde(flatten)]
    pub context: Context,
    pub before: Vec<String>,
    pub after: Vec<String>,
}

#[derive(Debug, Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
pub struct RepairReport {
    #[schemars(extend("const"=true))]
    pub ok: bool,
    #[schemars(extend("const"=1))]
    pub schema_version: u32,
    pub changes: Vec<UpdateChange>,
    pub removed: Vec<Finding>,
    pub persistent: Vec<Finding>,
    pub introduced: Vec<Finding>,
    pub classpaths: Vec<ClasspathChange>,
    pub affected_variants: BTreeSet<String>,
    pub policy_passed: bool,
    pub confirmation: Option<String>,
    pub install: Option<InstallSummary>,
    pub warnings: Vec<String>,
}

// Node indices and parent versions can move across graphs. Match occurrences as a
// multiset within one resolution context, never across classpaths or systems.
fn identity(f: &Finding) -> [String; 6] {
    [
        f.variant.clone(),
        f.classpath.into(),
        f.system.clone(),
        f.request.module.clone(),
        f.request.requested.clone(),
        f.request.selected.clone(),
    ]
}

/// With no confirmation this is read-only apart from the shared artifact cache.
/// Recompute the complete comparison before acquiring the optimistic edit guard.
pub fn repair(
    start: &Path,
    pins: &[TargetedPin],
    confirmation: Option<&str>,
    cancel: Option<&AtomicBool>,
) -> Result<RepairReport, DepsError> {
    super::check_cancelled(cancel)?;
    let (ws, mut plan) = EditPlan::load(start)?;
    let graph = Graph::build(&ws)?;
    let mut warnings = ws.warnings.clone();
    let all = ws.variants().map(|v| v.id.clone()).collect();
    let changes = plan_pins(&ws, &mut plan, pins, &UpdateOptions::default(), &all, &mut warnings)?;
    if changes.is_empty() {
        return Err(DepsError::Usage("repair requires a changed pin".into()));
    }
    let proposed = plan.proposed(&ws)?;
    super::ownership::verify_versions(&ws, &proposed, &changes)?;
    let proposed_graph = Graph::build(&proposed)?;
    let previous = Lockfile::read(&ws.root).map_err(InstallError::from)?;
    let inputs = plan.guard_repair(previous.as_ref().map(|l| l.to_yaml()));
    let ctx = install::lock_context(&ws, &previous.unwrap_or_default(), false, false).ctx;
    let deadline = Instant::now() + Duration::from_secs(120);
    let before = conflicts::simulate(&ws, &graph, &ctx, cancel, deadline)?;
    let after = conflicts::simulate(&proposed, &proposed_graph, &ctx, cancel, deadline)?;
    plan.validate(&ws)?;
    super::check_cancelled(cancel)?;
    let fingerprint = scpk_fs::fs_util::sha256_hex(
        &serde_json::to_vec(&(&inputs, &changes, &before, &after)).expect("serializable resolution"),
    );
    let policy_passed = !after.findings.iter().any(Finding::blocks);
    let mut old = BTreeMap::new();
    for f in &before.findings {
        old.entry(identity(f)).or_insert_with(Vec::new).push(f);
    }
    let mut persistent = vec![];
    let mut introduced = vec![];
    for f in after.findings {
        if old.get_mut(&identity(&f)).and_then(Vec::pop).is_some() { persistent.push(f) } else { introduced.push(f) }
    }
    let removed: Vec<_> = old.into_values().flatten().cloned().collect();
    let mut affected_variants: BTreeSet<_> = changes.iter().flat_map(|c| c.variants.iter().cloned()).collect();
    let mut classpaths = vec![];
    let mut previous: BTreeMap<_, _> = before.classpaths.into_iter().collect();
    for (context, files) in after.classpaths {
        let prior = previous.remove(&context).ok_or_else(|| DepsError::Command("missing baseline classpath".into()))?;
        if prior != files {
            affected_variants.insert(context.variant.clone());
            classpaths.push(ClasspathChange { context, before: prior, after: files });
        }
    }
    if !previous.is_empty() {
        return Err(DepsError::Command("missing proposed classpath".into()));
    }
    let verified = policy_passed && !removed.is_empty() && introduced.iter().all(|f| f.verdict == Verdict::Compatible);
    let mut report = RepairReport {
        ok: true,
        schema_version: 1,
        changes,
        removed,
        persistent,
        introduced,
        classpaths,
        affected_variants,
        policy_passed,
        confirmation: verified.then_some(fingerprint),
        install: None,
        warnings,
    };
    if let Some(token) = confirmation {
        if Some(token) != report.confirmation.as_deref() {
            return Err(DepsError::Usage("stale or unverified repair; preview the current workspace again".into()));
        }
        let committed = plan.commit_versions(&ws, false, cancel, &report.changes)?;
        report.warnings.extend(committed.warnings);
        report.install = committed.install;
        report.confirmation = None;
    }
    Ok(report)
}
