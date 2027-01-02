//! A single, host-projected import. This path must never run IDE writers or generators.
use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::path::{Path, PathBuf};

use crate::project::{self, ProjectError};
use crate::{CommandError, InstallError, compile_error};
use indexmap::IndexMap;
use schemars::JsonSchema;
use scpk_build::sources::{SourcesOptions, is_jar, sources_jars, sources_module};
use scpk_build::toolchain::{Toolchain, compiler_options};
use scpk_fs::fs_util::{sha256_file, sha256_hex, without_verbatim_prefix};
use scpk_ide::ide::idea::{self, LINK_MARKER_CONTENTS};
use scpk_model::lockfile::{ClasspathEntry, ClasspathKind, LOCK_FILE};
use scpk_model::out_layout::VariantOut;
use scpk_model::workspace::{self, Scope};
use serde::Serialize;

#[derive(Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
pub struct Model {
    #[schemars(extend("const" = 1))]
    schema_version: u32,
    cli_version: String,
    snapshot: String,
    capabilities: Vec<String>,
    automatic_idea_xml: bool,
    root: PathBuf,
    system: String,
    java_home: Option<PathBuf>,
    jdk: Option<String>,
    manifests: BTreeSet<PathBuf>,
    module_globs: Vec<String>,
    lock_digest: String,
    source_dirs: Vec<PathBuf>,
    variants: Vec<Target>,
    edges: Vec<Edge>,
    modules: Vec<Module>,
    libraries: BTreeMap<String, Library>,
    sdks: BTreeMap<String, Sdk>,
    warnings: Vec<String>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    findings: Vec<scpk_resolve::install::conflicts::Finding>,
}

#[derive(Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
struct Target {
    id: String,
    module: String,
    platform: String,
    scala: Option<String>,
    primary: bool,
    test_dirs: Vec<PathBuf>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    main_dirs: Vec<PathBuf>,
    has_tests: bool,
    has_boms: bool,
    main_class: Option<String>,
}

#[derive(Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
struct Edge {
    from: String,
    to: String,
    scope: Scope,
    target_test: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    declaration: Option<Declaration>,
}

#[derive(Serialize, JsonSchema)]
struct Declaration {
    file: PathBuf,
    keys: Vec<String>,
}

#[derive(Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
struct Module {
    name: String,
    dir: String,
    variant: String,
    scala: Option<String>,
    release: Option<String>,
    scalac: Vec<String>,
    plugins: Vec<PathBuf>,
    javac: Vec<String>,
    sources: Vec<PathBuf>,
    resources: Vec<PathBuf>,
    test_sources: Vec<PathBuf>,
    test_resources: Vec<PathBuf>,
    generated: Vec<PathBuf>,
    excludes: Vec<PathBuf>,
    outputs: [PathBuf; 2],
    ide_outputs: [PathBuf; 2],
    classpaths: BTreeMap<String, Vec<ClasspathEntry>>,
    libraries: IndexMap<String, String>,
    siblings: IndexMap<String, String>,
}

#[derive(Serialize, JsonSchema)]
struct Library {
    binaries: Vec<PathBuf>,
    sources: Option<PathBuf>,
}

#[derive(Serialize, JsonSchema)]
struct Sdk {
    compiler: Vec<PathBuf>,
    bridge: Option<PathBuf>,
}

fn set_link(root: &Path, linked: bool) -> Result<(), CommandError> {
    let path = idea::link_marker(root);
    let failed = |e| CommandError::new(format!("cannot update {}: {e}", path.display()));
    if root.join(".scpk").is_symlink() {
        return Err(CommandError::new(format!("refusing to follow a symlinked .scpk directory at {}", root.display())));
    }
    match fs::symlink_metadata(&path) {
        Ok(meta) => {
            if !meta.is_file()
                || meta.len() != LINK_MARKER_CONTENTS.len() as u64
                || fs::read(&path).map_err(failed)? != LINK_MARKER_CONTENTS.as_bytes()
            {
                return Err(CommandError::new(format!("unrecognized IntelliJ link marker at {}", path.display())));
            }
            if !linked {
                fs::remove_file(&path).map_err(failed)?;
            }
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            if linked {
                // Never replace a file that appeared between the check and creation.
                scpk_fs::journal::Writer::default()
                    .write(&path, LINK_MARKER_CONTENTS)
                    .map_err(|e| CommandError::new(e.0))?;
            }
        }
        Err(e) => return Err(failed(e)),
    }
    Ok(())
}

fn link_root(start: &Path) -> Result<PathBuf, CommandError> {
    let (root, _) = workspace::find_root(start)?;
    if start.canonicalize().map_err(|e| CommandError::new(e.to_string()))? != root {
        return Err(CommandError::usage(format!("link IntelliJ from the workspace root at {}", root.display())));
    }
    Ok(root)
}

/// Record ownership only after IDEA has accepted the resolved snapshot.
pub fn link(start: &Path) -> Result<(), CommandError> {
    set_link(&link_root(start)?, true)
}

pub fn unlink(start: &Path) -> Result<(), CommandError> {
    // A branch switch may remove all manifests while leaving the checkout marker in place.
    if idea::link_marker(start).try_exists().map_err(|e| CommandError::new(e.to_string()))? {
        return set_link(start, false);
    }
    let (root, _) = workspace::find_root(start)?;
    set_link(&root, false)
}

fn ide_paths(paths: Vec<PathBuf>) -> Vec<PathBuf> {
    paths.into_iter().map(without_verbatim_prefix).collect()
}

pub fn model(start: &Path, frozen: bool, link: bool) -> Result<Model, CommandError> {
    // Reject a nested link before import can update the lock or download artifacts.
    let requested_root = link.then(|| link_root(start)).transpose()?;
    let current = project::prepare_import(start, frozen, true, &|_| {}).map_err(|error| match error {
        ProjectError::Config(e) => CommandError::from(e),
        ProjectError::Install(e) => CommandError::from(e),
        ProjectError::Toolchain(e) => compile_error(*e),
        ProjectError::UnknownTarget(_) => CommandError::new(error.to_string()),
    })?;
    let ws = &current.workspace;
    let installed = current.installed;
    let tc = Toolchain::new(ws, &installed.lock).map_err(compile_error)?;
    let mut warnings = ws.warnings.clone();
    warnings.extend(installed.summary.warnings);
    let primaries = ws.modules.iter().map(|m| (m.name.as_str(), m.primary_variant())).collect();
    let mut modules = vec![];
    let mut claimed = BTreeMap::new();
    let mut libraries = BTreeMap::new();
    let mut sdks = BTreeMap::new();
    let mut keys = BTreeSet::new();
    let mut manifests = BTreeSet::from([PathBuf::from(ws.settings_file())]);
    manifests.extend(ws.config.include.keys().map(PathBuf::from));
    for m in &ws.modules {
        manifests.insert(workspace::module_file(m));
        let v = m.primary_variant();
        if m.variants.len() > 1 {
            warnings.push(format!(
                "{} indexes and builds {} by default. Select other variants explicitly in scpk.",
                m.name, v.id
            ));
        }
        idea::claim_content_roots(&ws.root, v, &ws.root.join(&m.dir), &mut claimed, &mut warnings);
        let deps = idea::dependencies(&tc, v, &primaries, &mut warnings).map_err(InstallError::from)?;
        let opts = compiler_options(&tc, v, false).map_err(compile_error)?;
        let scala = v.scala.as_ref().map(|s| s.full.clone());
        if let Some(s) = &v.scala
            && !sdks.contains_key(&s.full)
        {
            let compiler = tc.boot(&format!("scala-compiler@{}", s.full)).map_err(compile_error)?;
            let bridge = if s.binary == "3" {
                tc.boot(&scpk_resolve::install::bridge_boot(&s.full)).map_err(compile_error)?.into_iter().next()
            } else {
                None
            };
            sdks.insert(
                s.full.clone(),
                Sdk { compiler: ide_paths(compiler), bridge: bridge.map(without_verbatim_prefix) },
            );
        }
        let lock =
            tc.lock.variant(&v.id).ok_or_else(|| CommandError::new(format!("missing locked variant {}", v.id)))?;
        let mut classpaths = BTreeMap::new();
        let mut versions = BTreeMap::<_, BTreeSet<_>>::new();
        for kind in ClasspathKind::ALL {
            let entries = kind.entries(lock);
            for entry in &entries {
                if let ClasspathEntry::Artifact(k) = entry
                    && is_jar(k)
                {
                    keys.insert(k.clone());
                    if let Some(gav) = sources_module(k)
                        && let Some((ga, version)) = gav.rsplit_once(':')
                    {
                        versions.entry(ga.to_owned()).or_default().insert(version.to_owned());
                    }
                }
            }
            classpaths.insert(kind.name().to_owned(), entries.into_iter().cloned().collect());
        }
        for (ga, selected) in versions {
            if selected.len() > 1 {
                warnings.push(format!("{}: {ga} resolves to {} across classpaths. IDEA indexes them together. Use scpk for the exact build classpath.", v.id, selected.into_iter().collect::<Vec<_>>().join(", ")));
            }
        }
        let scoped = |(name, scope): (String, Option<&str>)| (name, scope.unwrap_or("COMPILE").to_owned());
        let mut jars: IndexMap<_, _> = deps.libraries.into_iter().map(scoped).collect();
        for (id, paths, scope) in deps.module_libraries {
            let name = format!("scpk: {id} (scpk output)");
            libraries.insert(name.clone(), Library { binaries: ide_paths(paths), sources: None });
            jars.insert(name, scope.unwrap_or("COMPILE").to_owned());
        }
        let out = VariantOut::new(&ws.root, &v.id);
        let ide = VariantOut::from_dir(ws.root.join(".scpk").join("idea-out").join(&v.id));
        modules.push(Module {
            name: m.name.clone(),
            dir: m.dir.clone(),
            variant: v.id.clone(),
            scala,
            scalac: idea::profile_params(&opts),
            javac: idea::additional_javac_options(&opts).to_vec(),
            release: opts.release,
            plugins: ide_paths(opts.plugins),
            sources: v.all_sources(),
            test_sources: v.all_test_sources(),
            resources: v.all_resources(),
            test_resources: v.all_test_resources(),
            generated: v.generators.iter().map(|g| g.output_dir.clone()).collect(),
            excludes: if m.dir == "." { idea::root_excludes(ws).map(PathBuf::from).collect() } else { vec![] },
            outputs: [out.classes(), out.test_classes()].map(without_verbatim_prefix),
            ide_outputs: [ide.classes(), ide.test_classes()].map(without_verbatim_prefix),
            classpaths,
            libraries: jars,
            siblings: deps.modules.into_iter().map(scoped).collect(),
        });
    }
    let (sources, _) = sources_jars(&tc, &keys, SourcesOptions { fetch: false, refresh: false }, &mut warnings);
    for key in keys {
        let path = tc.file(&key).map_err(InstallError::from)?;
        libraries.insert(
            idea::library_name(&key),
            Library {
                binaries: vec![without_verbatim_prefix(path)],
                sources: sources_module(&key).and_then(|k| sources.get(&k).cloned()).map(without_verbatim_prefix),
            },
        );
    }
    let mut observed = std::collections::HashMap::new();
    let variants = ws
        .variants()
        .map(|v| Target {
            id: v.id.clone(),
            module: v.module.clone(),
            platform: v.platform.to_string(),
            scala: v.scala.as_ref().map(|s| s.full.clone()),
            primary: primaries[v.module.as_str()].id == v.id,
            has_tests: project::has_test_target(ws, v, &mut observed),
            has_boms: !v.boms.is_empty(),
            test_dirs: v.all_test_sources(),
            main_dirs: v.all_sources(),
            main_class: v.main_class.clone(),
        })
        .collect();
    let targets: BTreeMap<_, _> = ws.variants().map(|v| (v.id.as_str(), v.module.as_str())).collect();
    let origins: BTreeMap<_, _> = ws
        .variants()
        .flat_map(|v| {
            v.workspace_dependencies.iter().filter_map(move |dep| {
                Some(((v.id.as_str(), dep.scope, dep.module.as_str()), dep.declaration.as_ref()?))
            })
        })
        .collect();
    let edges = current
        .graph
        .edges
        .into_iter()
        .map(|e| Edge {
            declaration: origins.get(&(e.from.as_str(), e.scope, targets[e.to.as_str()])).map(|source| {
                let mut keys: Vec<_> = source.path().into_iter().map(str::to_owned).collect();
                keys.push(targets[e.to.as_str()].to_owned());
                Declaration { file: source.file.clone(), keys }
            }),
            from: e.from,
            to: e.to,
            scope: e.scope,
            target_test: e.target_test,
        })
        .collect();
    let mut result = Model {
        schema_version: 1,
        cli_version: env!("CARGO_PKG_VERSION").into(),
        snapshot: String::new(),
        capabilities: ["compile", "compile-tests", "test", "run", "package", "config", "frozen", "events-v1"]
            .map(String::from)
            .into(),
        automatic_idea_xml: ws.config.ide.as_ref().and_then(|ide| ide.idea).unwrap_or(false),
        root: without_verbatim_prefix(ws.root.clone()),
        system: tc.lock.system().to_owned(),
        java_home: scpk_jvm::jdk::java_home().map(without_verbatim_prefix),
        jdk: idea::project_jdk(&tc),
        manifests,
        module_globs: ws.config.modules.clone(),
        lock_digest: sha256_file(&ws.root.join(LOCK_FILE))
            .map_err(|e| CommandError::new(format!("cannot read {LOCK_FILE}: {e}")).in_file(LOCK_FILE))?,
        source_dirs: ide_paths(project::source_dir_paths(ws)),
        variants,
        edges,
        modules,
        libraries,
        sdks,
        warnings,
        findings: installed.summary.findings,
    };
    result.snapshot = sha256_hex(&serde_json::to_vec(&result).map_err(|e| CommandError::new(e.to_string()))?);
    if let Some(root) = requested_root {
        if ws.root != root {
            return Err(CommandError::new("workspace root changed during import, retry linking"));
        }
        set_link(&root, true)?;
    }
    Ok(result)
}
