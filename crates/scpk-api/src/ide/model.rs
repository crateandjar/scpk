//! A single, host-projected import. This path must never run IDE writers or generators.
use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::path::{Path, PathBuf};

use crate::{CommandError, InstallError, compile_error};
use indexmap::IndexMap;
use schemars::JsonSchema;
use scpk_build::sources::{SourcesOptions, is_jar, sources_jars, sources_module};
use scpk_build::toolchain::{self, Toolchain, compiler_options};
use scpk_fs::fs_util::{in_ci, sha256_hex, without_verbatim_prefix};
use scpk_ide::ide::idea;
use scpk_model::graph::Graph;
use scpk_model::lockfile::{ClasspathEntry, ClasspathKind};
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
    root: PathBuf,
    system: String,
    java_home: Option<PathBuf>,
    jdk: Option<String>,
    manifests: BTreeSet<PathBuf>,
    module_globs: Vec<String>,
    lock_stamp: Option<(u64, u64)>,
    variants: Vec<Target>,
    edges: Vec<Edge>,
    modules: Vec<Module>,
    libraries: BTreeMap<String, Library>,
    sdks: BTreeMap<String, Sdk>,
    warnings: Vec<String>,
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
    has_tests: bool,
    main_class: Option<String>,
}

#[derive(Serialize, JsonSchema)]
#[serde(rename_all = "camelCase")]
struct Edge {
    from: String,
    to: String,
    scope: Scope,
    target_test: bool,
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

const MARKER: &[u8] = b"scpk IntelliJ plugin v1\n";

fn set_link(root: &Path, linked: bool) -> Result<(), CommandError> {
    let path = idea::link_marker(root);
    let failed = |e| CommandError::new(format!("cannot update {}: {e}", path.display()));
    let exists = match fs::read(&path) {
        Ok(bytes) if bytes == MARKER => true,
        Ok(_) => return Err(CommandError::new(format!("unrecognized IntelliJ link marker at {}", path.display()))),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => false,
        Err(e) => return Err(failed(e)),
    };
    if linked == exists {
        return Ok(());
    }
    if linked {
        fs::create_dir_all(root.join(".scpk")).map_err(failed)?;
        scpk_fs::fs_util::atomic_write(&path, MARKER).map_err(failed)
    } else {
        fs::remove_file(&path).map_err(failed)
    }
}

pub fn unlink(start: &Path) -> Result<(), CommandError> {
    let (root, _) = workspace::find_root(start)?;
    set_link(&root, false)
}

fn ide_paths(paths: Vec<PathBuf>) -> Vec<PathBuf> {
    paths.into_iter().map(without_verbatim_prefix).collect()
}

pub fn model(start: &Path, frozen: bool, link: bool) -> Result<Model, CommandError> {
    let ws = workspace::load(start)?;
    let graph = Graph::build(&ws)?;
    let mut options = toolchain::install_options();
    options.frozen = frozen || in_ci();
    let current = toolchain::install_current(ws, graph, options).map_err(InstallError::from)?;
    let ws = &current.workspace;
    let installed = current.installed;
    let tc = Toolchain::new(ws, &installed.lock).map_err(compile_error)?;
    let mut warnings = ws.warnings.clone();
    warnings.extend(installed.summary.warnings);
    let primaries = ws.modules.iter().map(|m| (m.name.as_str(), m.primary_variant())).collect();
    let mut modules = vec![];
    let mut libraries = BTreeMap::new();
    let mut sdks = BTreeMap::new();
    let mut keys = BTreeSet::new();
    let mut manifests = BTreeSet::from([PathBuf::from(ws.settings_file())]);
    manifests.extend(ws.config.include.keys().map(PathBuf::from));
    for m in &ws.modules {
        manifests.insert(workspace::module_file(m));
        let v = m.primary_variant();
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
        for kind in ClasspathKind::ALL {
            let entries = kind.entries(lock);
            for entry in &entries {
                if let ClasspathEntry::Artifact(k) = entry
                    && is_jar(k)
                {
                    keys.insert(k.clone());
                }
            }
            classpaths.insert(kind.name().to_owned(), entries.into_iter().cloned().collect());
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
            excludes: if m.dir == "." { ws.ide_root_excludes().iter().map(PathBuf::from).collect() } else { vec![] },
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
    let variants = ws
        .variants()
        .map(|v| Target {
            id: v.id.clone(),
            module: v.module.clone(),
            platform: v.platform.to_string(),
            scala: v.scala.as_ref().map(|s| s.full.clone()),
            primary: primaries[v.module.as_str()].id == v.id,
            has_tests: v.has_test_source_generator() || v.test_sources.iter().any(|d| ws.root.join(d).is_dir()),
            test_dirs: v.test_sources.clone(),
            main_class: v.main_class.clone(),
        })
        .collect();
    let edges = current
        .graph
        .edges
        .into_iter()
        .map(|e| Edge { from: e.from, to: e.to, scope: e.scope, target_test: e.target_test })
        .collect();
    let mut result = Model {
        schema_version: 1,
        cli_version: env!("CARGO_PKG_VERSION").into(),
        snapshot: String::new(),
        root: without_verbatim_prefix(ws.root.clone()),
        system: tc.lock.system().to_owned(),
        java_home: scpk_jvm::jdk::java_home().map(without_verbatim_prefix),
        jdk: idea::project_jdk(&tc),
        manifests,
        module_globs: ws.config.modules.clone(),
        lock_stamp: installed
            .lock_stamp
            .and_then(|(mtime, len)| Some((mtime.duration_since(std::time::UNIX_EPOCH).ok()?.as_millis() as u64, len))),
        variants,
        edges,
        modules,
        libraries,
        sdks,
        warnings,
    };
    result.snapshot = sha256_hex(&serde_json::to_vec(&result).map_err(|e| CommandError::new(e.to_string()))?);
    if link {
        set_link(&ws.root, true)?;
    }
    Ok(result)
}
