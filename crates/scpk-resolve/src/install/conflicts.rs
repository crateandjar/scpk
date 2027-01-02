//! Interpret a single Rustier graph identically during install, offline and in repair previews.
//! Node and edge indices are always local to one variant, classpath and system.
use super::*;
use rustier::core::SelectionSource;
use rustier::lock::{LockedResolution, ManagementOrigin, PathLimits, Request, Requester};
use rustier::{Module, ModuleName, Organization};
use schemars::JsonSchema;
use scpk_model::config::VersionConflictPolicy;
use scpk_model::workspace::{Dependency, Variant, owner::VersionTarget};

#[derive(Clone, Debug, PartialEq, Eq, Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
pub struct Owner {
    pub id: String,
    pub coord: String,
    pub current: String,
    pub file: String,
    pub path: Vec<String>,
    pub variant: String,
    pub scope: &'static str,
}

fn owner(ws: &Workspace, v: &Variant, dep: &Dependency) -> Owner {
    let target = VersionTarget::of(ws, v, dep);
    Owner {
        id: target.id(&dep.coord),
        coord: dep.coord.to_string(),
        current: dep.version.clone(),
        file: scpk_model::diag::slash_path(&target.file),
        path: target.path,
        variant: v.id.clone(),
        scope: dep.declaration.scope,
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
pub struct Step {
    pub module: String,
    pub declared: String,
    pub requested: String,
    pub selected: String,
    pub parent: Option<usize>,
    /// Index within the parent, or within the root list for a direct request.
    pub index: usize,
    pub node: usize,
    pub management: Option<String>,
    pub managed_version: Option<String>,
    pub owner: Option<Owner>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
pub enum Verdict {
    Compatible,
    Incompatible,
    Unknown,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
pub struct Finding {
    pub variant: String,
    pub classpath: &'static str,
    pub system: String,
    pub request: Step,
    pub scheme: Option<String>,
    pub scheme_source: &'static str,
    pub verdict: Verdict,
    pub policy: VersionConflictPolicy,
    pub severity: &'static str,
    pub force: Option<&'static str>,
    /// Competing root paths. If truncated, the losing edge may appear only in request.
    pub paths: Vec<Vec<Step>>,
    pub truncated: bool,
}

impl Finding {
    pub fn blocks(&self) -> bool {
        self.severity == "error"
    }
}

struct Origins<'a> {
    ws: &'a Workspace,
    roots: Vec<Option<(&'a Variant, &'a Dependency)>>,
    boms: Vec<(&'a Variant, &'a Dependency)>,
}

impl<'a> Origins<'a> {
    fn new(ws: &'a Workspace, graph: &Graph, v: &'a Variant, kind: Option<ClasspathKind>) -> Self {
        let (mut roots, boms) = match kind {
            Some(k) => (plan::classpath_roots(ws, graph, v, k), plan::classpath_boms(ws, graph, v, k)),
            None => (v.compiler_plugins.iter().map(|d| (v, d)).collect(), v.boms.iter().map(|d| (v, d)).collect()),
        };
        // Same order as the classpath request, including the injected Scala library.
        roots.sort_by_key(|(_, dep)| !dep.transitive);
        let injected = (kind.is_some() && v.scala.is_some()).then_some(None);
        Self { ws, roots: injected.into_iter().chain(roots.into_iter().map(Some)).collect(), boms }
    }

    fn step(&self, r: Request<'_>) -> Step {
        let (parent, index) = match r.requester {
            Requester::Root(i) => (None, i),
            Requester::Dependency { parent, child_index } => (Some(parent.0), child_index),
        };
        let m = &r.selection.module;
        let mut editable = if parent.is_none() {
            self.roots
                .get(index)
                .copied()
                .flatten()
                .filter(|(v, d)| {
                    !d.is_bom_managed()
                        && d.coord.org == m.organization
                        && plan::artifact_name(v, &d.coord) == m.name
                        && d.version == r.edge.declared_version
                })
                .map(|(v, d)| owner(self.ws, v, d))
        } else {
            None
        };
        let management = r.edge.management.as_ref().map(|mg| match &mg.origin {
            ManagementOrigin::GlobalBom(b) | ManagementOrigin::RootBom(b) => {
                let name = format!("{}:{}:{}", b.module.organization, b.module.name, b.constraint);
                if matches!(mg.origin, ManagementOrigin::GlobalBom(_)) {
                    editable = self
                        .boms
                        .iter()
                        .find(|(v, d)| plan::bom_string(v, d) == name)
                        .map(|(v, d)| owner(self.ws, v, d));
                }
                format!("BOM {name}")
            }
            ManagementOrigin::Project => "project".into(),
            ManagementOrigin::InheritedOverride => "inherited override".into(),
            _ => "unknown".into(),
        });
        Step {
            module: format!("{}:{}", m.organization, m.name),
            declared: r.edge.declared_version.clone(),
            requested: r.edge.requested_version.clone(),
            selected: r.selection.version.clone(),
            parent,
            index,
            node: r.edge.target.0,
            management,
            managed_version: r.edge.management.as_ref().map(|mg| mg.constraint.clone()),
            owner: editable,
        }
    }
}

pub(super) fn findings(
    ws: &Workspace,
    graph: &Graph,
    id: &str,
    kind: Option<ClasspathKind>,
    system: &str,
    resolution: &LockedResolution,
) -> Vec<Finding> {
    let mut result = Vec::new();
    let Some(v) = ws.variant(id) else { return result };
    let origins = std::cell::LazyCell::new(|| Origins::new(ws, graph, v, kind));
    let policy = ws.config.policy.version_conflicts.unwrap_or_default();
    let mut paths = BTreeMap::new();
    for r in resolution.evictions() {
        let request = origins.step(r);
        let (scheme, scheme_source) =
            crate::resolver::scheme(r.selection.version_scheme.as_deref(), r.edge.requested_version_scheme.as_deref());
        let verdict = match scheme.as_deref().and_then(crate::resolver::parse_version_scheme) {
            None => Verdict::Unknown,
            Some(rule) if rule.is_compatible(&request.requested, &request.selected) => Verdict::Compatible,
            Some(_) => Verdict::Incompatible,
        };
        let force = match r.selection.source {
            SelectionSource::ConfiguredForce
                if plan::workspace_forced_overrides(ws, v)
                    .contains(&format!("{}:{}", request.module, request.selected)) =>
            {
                Some("override")
            }
            SelectionSource::ConfiguredForce => Some("Scala toolchain"),
            SelectionSource::Rule => Some("resolver rule"),
            _ => None,
        };
        let severity = if verdict != Verdict::Incompatible || r.selection.source == SelectionSource::ConfiguredForce {
            "info"
        } else {
            match policy {
                VersionConflictPolicy::Error => "error",
                VersionConflictPolicy::Warn => "warning",
                VersionConflictPolicy::Off => "info",
            }
        };
        let (routes, truncated) = paths.entry(r.target.selection.0).or_insert_with(|| {
            let m = &r.selection.module;
            let module = Module::new(Organization::new(&m.organization), ModuleName::new(&m.name));
            let explanation = resolution.explain(&module, PathLimits { max_paths: 32, max_steps: 4096 });
            let routes = explanation
                .paths
                .into_iter()
                .map(|path| path.into_iter().map(|edge| origins.step(edge)).collect::<Vec<_>>())
                .collect::<Vec<_>>();
            (routes, explanation.omitted > 0 || explanation.step_limit_hit)
        });
        // Simple paths exclude back edges. Keep the losing occurrence even in a cycle.
        let missing =
            !routes.iter().filter_map(|p| p.last()).any(|e| e.parent == request.parent && e.index == request.index);
        result.push(Finding {
            variant: id.into(),
            classpath: kind.map_or("plugins", ClasspathKind::name),
            system: system.into(),
            request,
            scheme,
            scheme_source,
            verdict,
            policy,
            severity,
            force,
            paths: routes.clone(),
            truncated: *truncated || missing,
        });
    }
    result
}

pub fn offline(
    ws: &Workspace,
    graph: &Graph,
    lock: &Lockfile,
    selected: &BTreeSet<String>,
) -> Result<Option<Vec<Finding>>, LockError> {
    let mut out = vec![];
    let mut names = BTreeMap::new();
    for id in selected {
        for kind in ClasspathKind::ALL {
            names.insert(lock_graph::classpath(id, kind), (id, Some(kind)));
        }
        names.insert(lock_graph::plugins(id), (id, None));
    }
    let index = Index::inspect(lock, |_, name, system, fetch| {
        if let Some((id, kind)) = names.get(name) {
            out.extend(findings(ws, graph, id, *kind, system, fetch.resolution()));
        }
    })?;
    sort(&mut out);
    Ok(index.map(|_| out))
}

pub(super) fn sort(out: &mut [Finding]) {
    out.sort_by(|a, b| {
        (&a.variant, a.classpath, &a.system, &a.request.module, &a.request.requested).cmp(&(
            &b.variant,
            b.classpath,
            &b.system,
            &b.request.module,
            &b.request.requested,
        ))
    });
}

#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Serialize, JsonSchema)]
pub struct Context {
    pub variant: String,
    pub classpath: &'static str,
    pub system: String,
}

#[derive(Debug, Serialize)]
pub struct Simulation {
    pub findings: Vec<Finding>,
    pub classpaths: Vec<(Context, Vec<String>)>,
}

/// Resolve application requests without taking a writer guard, installing helpers, restoring
/// the lock or enforcing version conflicts. Enforcement is part of each finding instead.
pub fn simulate(
    ws: &Workspace,
    graph: &Graph,
    ctx: &LockContext,
    cancel: Option<&AtomicBool>,
    deadline: Instant,
) -> Result<Simulation, InstallError> {
    let budget = crate::resolver::Budget { cancel, deadline };
    budget.check()?;
    reject_unsupported_platforms(ws)?;
    let (repos, machine) = repositories(ws)?;
    let cache = cache::cache_dir();
    let mut requests = vec![];
    for v in ws.variants() {
        for kind in ClasspathKind::ALL {
            requests.push((&v.id, Some(kind), classpath_request(ws, graph, v, kind, &ctx.jdk)));
        }
        if !v.compiler_plugins.is_empty() {
            requests.push((&v.id, None, plugin_request(ws, v, &ctx.jdk)));
        }
    }
    let labels = requests
        .iter()
        .map(|(id, kind, r)| (r.clone(), format!("{} of {id}", kind.map_or("plugins", ClasspathKind::name))))
        .collect::<Vec<_>>();
    let results = resolve_requests(
        crate::resolver::ResolverContext::new(machine, &repos, &cache),
        &requests.iter().map(|(_, _, r)| r).collect::<Vec<_>>(),
        &labels,
        ctx,
        crate::resolver::Capture::Fetch,
        Some(budget),
        scpk_model::release_age::ReleaseAge::parse(&ws.config.policy).map_err(|d| InstallError::Workspace(d.into()))?,
    )?;
    let mut out = Simulation { findings: vec![], classpaths: vec![] };
    for (id, kind, req) in &requests {
        budget.check()?;
        let res = &results[req];
        let native = native_notes(req, &res.resolution, &ctx.systems);
        if !native.errors.is_empty() {
            return Err(InstallError::Resolve(native.errors.join("\n")));
        }
        for system in &ctx.systems {
            let fetch = res
                .evidence
                .get(system)
                .ok_or_else(|| InstallError::Resolve(format!("missing resolution evidence for {id} on {system}")))?;
            out.findings.extend(findings(ws, graph, id, *kind, system, fetch.resolution()));
            let files = match &res.resolution {
                Resolution::Merged(entries) => entries
                    .iter()
                    .filter(|(_, s)| s.as_ref().is_none_or(|ss| ss.contains(system)))
                    .map(|(a, _)| a.key.clone())
                    .collect(),
                Resolution::BySystem(by) => by[system].iter().map(|a| a.key.clone()).collect(),
            };
            out.classpaths.push((
                Context {
                    variant: id.to_string(),
                    classpath: kind.map_or("plugins", ClasspathKind::name),
                    system: system.clone(),
                },
                files,
            ));
        }
    }
    sort(&mut out.findings);
    budget.check()?;
    Ok(out)
}
