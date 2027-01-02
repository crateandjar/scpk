//! Select before installing. Keep the selection available to CI even when preparation
//! fails so it can remove stale reports and finish a single, file-annotated run.

use std::collections::BTreeSet;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};

use scpk_build::toolchain;
use scpk_model::filter;
use scpk_model::graph::Graph;
use scpk_model::lockfile::ProjectedLock;
use scpk_model::workspace::{self, Workspace};
use scpk_resolve::install::{InstallError as EngineError, Installed, RestoreSystems};

use crate::{InstallError, InstallReport, check_project_jdk};

#[derive(Clone, Copy, Debug)]
pub enum BuildRequest<'a> {
    Compile { tests: bool, frozen: bool },
    Package { frozen: bool, runtime: Option<&'a scpk_build::package::RuntimeOptions> },
    Test { preview: bool, frozen: bool },
    Ci,
}

impl BuildRequest<'_> {
    pub fn command(self) -> &'static str {
        match self {
            Self::Compile { .. } => "compile",
            Self::Package { .. } => "package",
            Self::Test { .. } => "test",
            Self::Ci => "ci",
        }
    }

    fn test_dep_notice(self, ws: &Workspace) -> Option<String> {
        match self {
            Self::Compile { tests: true, .. } | Self::Test { preview: false, .. } | Self::Ci => {
                workspace::test_dep_notice(ws)
            }
            _ => None,
        }
    }
}

#[derive(Debug)]
pub struct BuildPlan<'a> {
    request: BuildRequest<'a>,
    workspace: Workspace,
    graph: Graph,
    selected: BTreeSet<String>,
}

#[derive(Debug)]
pub struct PreparedBuild<'a> {
    pub workspace: &'a Workspace,
    pub graph: &'a Graph,
    pub selected: &'a BTreeSet<String>,
    pub lock: ProjectedLock,
    pub package_lock: Option<ProjectedLock>,
    pub install: InstallReport,
    /// Separate from explicit-install notes, which implicit installs don't display.
    pub test_dep_notice: Option<String>,
}

/// Selection and install failures retain diagnostics collected before the failure.
#[derive(Debug, thiserror::Error)]
#[error("{error}")]
pub struct PreparationError {
    #[source]
    pub error: InstallError,
    pub warnings: Vec<String>,
    pub test_dep_notice: Option<String>,
}

impl<'a> BuildPlan<'a> {
    pub fn select(start: &Path, selectors: &[String], request: BuildRequest<'a>) -> Result<Self, PreparationError> {
        let workspace = workspace::load(start).map_err(|error| PreparationError {
            error: error.into(),
            warnings: Vec::new(),
            test_dep_notice: None,
        })?;
        // A discovery warning may explain why the requested module wasn't found.
        let fail = |error| PreparationError {
            error,
            warnings: workspace.warnings.clone(),
            test_dep_notice: request.test_dep_notice(&workspace),
        };
        let graph = Graph::build(&workspace).map_err(|error| fail(error.into()))?;
        let selected = if let BuildRequest::Package { runtime: Some(runtime), .. } = request {
            if let Some(system) = &runtime.system {
                crate::check_system_name(system).map_err(fail)?;
            }
            let id = crate::query::select_single_variant(
                &workspace,
                &graph,
                runtime.target.clone(),
                selectors,
                start,
                "package",
            )
            .map_err(fail)?;
            BTreeSet::from([id])
        } else {
            let here = start
                .canonicalize()
                .map_err(|e| fail(InstallError::Usage(format!("cannot access {}: {e}", start.display()))))?;
            filter::select(&workspace, &graph, selectors, &here)
                .map_err(|e| fail(InstallError::Usage(e.to_string())))?
        };
        Ok(Self { request, workspace, graph, selected })
    }

    pub(crate) fn workspace(&self) -> &Workspace {
        &self.workspace
    }

    pub fn root(&self) -> &Path {
        &self.workspace.root
    }

    pub fn selected(&self) -> &BTreeSet<String> {
        &self.selected
    }

    /// Intersect a failed-case rerun with the original CLI filters.
    pub(crate) fn restrict(&mut self, target: &str) -> bool {
        self.selected.retain(|id| id == target);
        !self.selected.is_empty()
    }

    pub fn prepare(&self, cancelled: Option<&AtomicBool>) -> Result<PreparedBuild<'_>, PreparationError> {
        let request = self.request;
        let ws = &self.workspace;
        let frozen = match request {
            BuildRequest::Compile { frozen, .. }
            | BuildRequest::Package { frozen, .. }
            | BuildRequest::Test { frozen, .. } => frozen,
            BuildRequest::Ci => true,
        };
        let test_dep_notice = request.test_dep_notice(ws);
        let preview = matches!(request, BuildRequest::Test { preview: true, .. });
        let setup = ImplicitInstall::check(ws, frozen, cancelled, test_dep_notice.as_deref())?;
        let restore = match request {
            BuildRequest::Package { runtime: Some(runtime), .. } if let Some(system) = &runtime.system => {
                RestoreSystems::Package {
                    variant: self.selected.first().expect("selected single JVM variant").clone(),
                    system: system.clone(),
                }
            }
            _ => RestoreSystems::Host,
        };
        let (lock, package_lock, install) = setup.finish(&self.graph, preview, restore)?;
        Ok(PreparedBuild {
            workspace: ws,
            graph: &self.graph,
            selected: &self.selected,
            lock,
            package_lock,
            install,
            test_dep_notice,
        })
    }
}

/// Launch commands validate their single target after the project JDK check
/// and before any writes. Builds and launches share this installation policy.
pub(crate) struct ImplicitInstall<'a> {
    workspace: &'a Workspace,
    frozen: bool,
    cancelled: Option<&'a AtomicBool>,
    warnings: Vec<String>,
    test_dep_notice: Option<&'a str>,
}

impl<'a> ImplicitInstall<'a> {
    pub(crate) fn check(
        workspace: &'a Workspace,
        frozen: bool,
        cancelled: Option<&'a AtomicBool>,
        test_dep_notice: Option<&'a str>,
    ) -> Result<Self, PreparationError> {
        let frozen = frozen || scpk_fs::fs_util::in_ci();
        let mut setup = Self { workspace, frozen, cancelled, warnings: workspace.warnings.clone(), test_dep_notice };
        if cancelled.is_some_and(|flag| flag.load(Ordering::SeqCst)) {
            return Err(setup.failure(EngineError::Cancelled.into()));
        }
        let warning = check_project_jdk(workspace, frozen).map_err(|error| setup.failure(error))?;
        setup.warnings.extend(warning);
        Ok(setup)
    }

    pub(crate) fn failure(&self, error: InstallError) -> PreparationError {
        PreparationError {
            error,
            warnings: self.warnings.clone(),
            test_dep_notice: self.test_dep_notice.map(str::to_owned),
        }
    }

    pub(crate) fn finish(
        self,
        graph: &Graph,
        preview: bool,
        restore: RestoreSystems,
    ) -> Result<(ProjectedLock, Option<ProjectedLock>, InstallReport), PreparationError> {
        let Installed { lock, package_lock, mut summary, .. } =
            toolchain::ensure_build(self.workspace, graph, self.frozen, self.cancelled, restore)
                .map_err(|error| self.failure(error.into()))?;
        summary.warnings.splice(0..0, self.warnings);
        let install = InstallReport::finish(self.workspace, &lock, summary, !self.frozen && !preview);
        Ok((lock, package_lock, install))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn selection_and_cancellation_precede_install_side_effects() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        fs::write(root.join("scpk.yaml"), "name: app\nscala: none\nide: {metals: true}\n").unwrap();
        let request = BuildRequest::Compile { tests: false, frozen: false };
        let bad = BuildPlan::select(root, &["absent".into()], request).unwrap_err();
        assert!(matches!(bad.error, InstallError::Usage(_)), "{bad}");
        let plan = BuildPlan::select(root, &["app".into()], request).unwrap();
        assert!(plan.selected().contains("app@jvm"));
        let cancelled = std::sync::atomic::AtomicBool::new(true);
        let error = plan.prepare(Some(&cancelled)).unwrap_err();
        assert!(error.to_string().contains("cancelled"), "{error}");
        assert!(!root.join(".scpk").exists());
        assert!(!root.join("scpk-lock.yaml").exists());
        assert!(!root.join(".metals").exists());
    }
}
