//! JVM artifacts. Plan destinations before installing, then read the compiler's
//! synchronized classes and generated source roots under the build session's output lock.

use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::time::Instant;

use scpk_fs::fs_util;
use scpk_model::lockfile::{ClasspathEntry, ClasspathKind};
use scpk_model::out_layout::{OutLayout, VariantOut};
use scpk_model::platform::Platform;
use scpk_model::workspace::{Variant, Workspace};
pub(crate) use scpk_package::{APP_LOCK_FILE, APP_TRANSACTION_PREFIX};
use scpk_package::{
    Application, ArchiveNameError, Implementation, Jar, RuntimeEntry, assembly, owned_jar, valid_main_class,
};
pub use scpk_package::{Archive, ArchiveFormat, AssemblyOptions};
use serde::{Deserialize, Serialize};

use crate::compile::source_files;
use crate::report::{ErrorKind, Event, Reporter, RunError, TaskStatus};
use crate::toolchain::Toolchain;

#[derive(Debug, Default)]
pub struct RuntimeOptions {
    pub assembly: Option<AssemblyOptions>,
    pub archive: Option<ArchiveFormat>,
    pub target: Option<String>,
    pub system: Option<String>,
}

#[derive(Debug, Default)]
pub struct Options {
    pub runtime: Option<RuntimeOptions>,
    pub sources: bool,
    pub main: Option<String>,
    pub output: Option<PathBuf>,
    pub output_dir: Option<PathBuf>,
}

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Kind {
    Jar,
    Sources,
    App,
    Archive,
    Assembly,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Distribution {
    // Pre-v1 run logs lack the version and module. They decode as unversioned.
    #[serde(default)]
    pub schema_version: u32,
    #[serde(default)]
    pub module: String,
    pub version: Option<String>,
    #[serde(flatten)]
    pub layout: scpk_package::Distribution,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Artifact {
    pub variant: String,
    pub kind: Kind,
    pub path: PathBuf,
    pub size: u64,
    pub sha256: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub distribution: Option<Distribution>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub archive: Option<Archive>,
}

pub struct Plan<'a> {
    ws: &'a Workspace,
    jobs: Vec<Job<'a>>,
    assembly: Option<assembly::Rules>,
}

struct Job<'a> {
    implementation: Implementation<'a>,
    variant: &'a Variant,
    out: VariantOut,
    binary: PathBuf,
    sources: Option<PathBuf>,
    managed: bool,
    main: Option<String>,
    app: bool,
    archive: Option<Archive>,
}

impl<'a> Plan<'a> {
    pub fn new(start: &Path, ws: &'a Workspace, selected: &BTreeSet<String>, opts: &Options) -> Result<Self, RunError> {
        let assembly = opts
            .runtime
            .as_ref()
            .and_then(|r| r.assembly.as_ref())
            .map(assembly::Rules::new)
            .transpose()
            .map_err(RunError::usage)?;
        let app = opts.runtime.is_some() && assembly.is_none();
        let format = opts.runtime.as_ref().and_then(|r| r.archive);
        if format.is_some() && !app {
            return Err(RunError::usage("--archive requires --app"));
        }
        if assembly.is_some() && (selected.len() != 1 || opts.sources) {
            return Err(RunError::usage("--assembly requires one JVM variant and cannot be combined with --sources"));
        }
        if app && (selected.len() != 1 || opts.sources) {
            return Err(RunError::usage("--app requires one JVM variant and cannot be combined with --sources"));
        }
        if app && opts.output.is_some() && format.is_none() {
            return Err(RunError::usage("--app requires --archive to use --output. Use --output-dir for a directory"));
        }
        if opts.output.is_some() {
            if opts.output_dir.is_some() {
                return Err(RunError::usage("--output and --output-dir are mutually exclusive"));
            }
            if selected.len() != 1 || opts.sources {
                return Err(RunError::usage(
                    "--output requires a single JAR without --sources. Use --output-dir for multiple JARs",
                ));
            }
        }
        let mut jobs = Vec::new();
        let mut destinations = BTreeMap::new();
        for id in selected {
            let v = ws.variant(id).ok_or_else(|| RunError::usage(format!("unknown variant {id}")))?;
            if v.platform != Platform::Jvm {
                return Err(RunError::usage(format!("{id}: package supports JVM variants only")));
            }
            let out = VariantOut::new(&ws.root, id);
            if app && format.is_none() {
                scpk_package::validate_launcher_name(&v.module).map_err(config_error)?;
            }
            let archive = format
                .map(|format| {
                    let system = opts
                        .runtime
                        .as_ref()
                        .and_then(|r| r.system.as_deref())
                        .unwrap_or(&scpk_jvm::jdk::host().system);
                    Archive::new(&v.module, v.version.as_deref(), format, system).map_err(|e| match e {
                        ArchiveNameError::Application(message) => config_error(message),
                        ArchiveNameError::System(message) => RunError::usage(message),
                    })
                })
                .transpose()?;
            let dir = match &opts.output_dir {
                Some(path) => start.join(path),
                None if app && archive.is_none() => out.app_dir(),
                None if assembly.is_some() => out.package_dir().join("assembly"),
                None => out.package_dir(),
            };
            let stem = jar_stem(v)?;
            let binary = match &opts.output {
                Some(path) => start.join(path),
                None if let Some(archive) = &archive => dir.join(archive.filename()),
                None if app => dir.join("app.jar"),
                None if assembly.is_some() => dir.join(format!("{stem}-assembly.jar")),
                None => dir.join(format!("{stem}.jar")),
            };
            let sources = opts.sources.then(|| dir.join(format!("{stem}-sources.jar")));
            for path in std::iter::once(&binary).chain(&sources) {
                let key =
                    path.to_str().ok_or_else(|| RunError::usage("package output paths must be UTF-8"))?.to_lowercase();
                if let Some(other) = destinations.insert(key, id) {
                    return Err(RunError::usage(format!(
                        "{other} and {id} both produce {}. Use separate output directories",
                        path.display()
                    )));
                }
                if path.file_name().is_none() || path.is_dir() || path.is_symlink() {
                    return Err(RunError::usage(format!("expected a regular output file at {}", path.display())));
                }
            }
            let main = if app {
                Some(crate::testing::required_main_class(v, opts.main.as_deref()).map_err(RunError::usage)?)
            } else {
                opts.main.as_deref().or(v.main_class.as_deref())
            };
            if main.is_some_and(|name| !valid_main_class(name)) {
                return Err(if opts.main.is_some() {
                    RunError::usage("--main requires a nonempty class name without whitespace or control characters")
                } else {
                    config_error(format!("{id}: invalid mainClass in scpk.yaml"))
                });
            }
            let managed = opts.output.is_none() && opts.output_dir.is_none();
            jobs.push(Job {
                implementation: implementation(v)?,
                variant: v,
                out,
                binary,
                sources,
                managed,
                main: main.map(str::to_owned),
                app,
                archive,
            });
        }
        Ok(Self { ws, jobs, assembly })
    }

    pub fn write(self, tc: &Toolchain, reporter: &Reporter) -> Result<(), RunError> {
        // All overrides share a destination directory. Check it once, after
        // compilation has materialized any generated resources and before writing.
        if let Some(first) = self.jobs.first().filter(|job| !job.managed) {
            check_output_dir(self.ws, &first.binary, first.app && first.archive.is_none())
                .map_err(|e| RunError::new(e.to_string()))?;
        }
        for job in self.jobs {
            let task = format!("{}#package", job.variant.id);
            reporter.emit(Event::TaskStart { task: task.clone() });
            let now = Instant::now();
            let result = job.run(tc, self.assembly.as_ref(), reporter);
            let status = match &result {
                Ok(true) => TaskStatus::Ok,
                Ok(false) => TaskStatus::UpToDate,
                Err(_) => TaskStatus::Failed,
            };
            reporter.emit(Event::TaskEnd {
                task,
                status,
                duration_ms: now.elapsed().as_millis() as u64,
                message: result.as_ref().err().map(|e| e.message.clone()),
                compiled_sources: None,
                reasons: Vec::new(),
            });
            result.map_err(|mut e| {
                e.message = format!("packaging {}: {}", job.variant.id, e.message);
                e
            })?;
        }
        Ok(())
    }
}

// Both runtime package formats use exactly the projected classpath order.
fn runtime_entries<'a>(
    tc: &'a Toolchain,
    id: &str,
    assembly: Option<Implementation<'a>>,
) -> Result<Vec<RuntimeEntry<'a>>, RunError> {
    let locked = tc.lock.variant(id).ok_or_else(|| RunError::new(format!("missing {id} in lockfile")))?;
    ClasspathKind::Runtime
        .entries(locked)
        .into_iter()
        .map(|entry| match entry {
            ClasspathEntry::Module { module, test: false } => {
                let variant = tc.ws.variant(module).ok_or_else(|| RunError::new(format!("unknown module {module}")))?;
                let classes = VariantOut::new(&tc.ws.root, module).classes();
                // Assembly inputs share the selected module's manifest. Only a
                // distribution creates a separate JAR for the dependency.
                let (name, metadata) = match assembly {
                    Some(output) => (variant.id.clone(), output),
                    None => (format!("{}.jar", jar_stem(variant)?), implementation(variant)?),
                };
                Ok(RuntimeEntry::Classes { name, dir: classes, implementation: metadata })
            }
            ClasspathEntry::Module { test: true, .. } => {
                Err(RunError::new("unexpected test classes on runtime classpath"))
            }
            ClasspathEntry::Artifact(key) => {
                // ZIP-based types such as AAR have different classpath semantics.
                if assembly.is_some() && !crate::sources::is_jar(key) {
                    return Err(RunError::new(format!(
                        "cannot assemble {key}: --assembly requires runtime dependencies in JAR format"
                    )));
                }
                let source = tc.file(key).map_err(|e| RunError::new(e.to_string()))?;
                let pin = tc.lock.artifact(key).ok_or_else(|| RunError::new(format!("missing pin for {key}")))?;
                Ok(RuntimeEntry::Jar { key, source, digest: &pin.sha256 })
            }
        })
        .collect()
}

fn implementation(v: &Variant) -> Result<Implementation<'_>, RunError> {
    Implementation::new(&v.module, v.version.as_deref(), v.organization.as_deref())
        .map_err(|e| config_error(format!("{}: {e}", v.id)))
}

fn jar_stem(v: &Variant) -> Result<String, RunError> {
    let mut stem = v.module.clone();
    if let Some(scala) = &v.scala {
        stem.push('_');
        stem.push_str(&scala.binary);
    }
    if let Some(version) = &v.version {
        stem.push('-');
        stem.push_str(version);
    }
    if stem.contains(['/', '\\', ':']) || stem.chars().any(char::is_control) {
        return Err(config_error(format!("{}: invalid module name or version for a JAR filename: {stem:?}", v.id)));
    }
    Ok(stem)
}

fn config_error(message: String) -> RunError {
    RunError { kind: ErrorKind::Config, ..RunError::new(message) }
}

fn sources(root: &Path, v: &Variant, metadata: Implementation<'_>) -> io::Result<Jar> {
    let mut entries = Jar::sources(metadata);
    for dir in v.all_sources() {
        let files = source_files(root, std::slice::from_ref(&dir)).map_err(io::Error::other)?;
        let base = root.join(dir);
        for path in files {
            entries.add_file(&base, path)?;
        }
    }
    Ok(entries)
}

fn package_error(error: io::Error) -> io::Error {
    match error.downcast::<scpk_package::DigestMismatch>() {
        Ok(mismatch) => {
            io::Error::other(format!("{} differs from the lockfile. Run scpk install --verify", mismatch.0))
        }
        Err(error) => error,
    }
}

impl Job<'_> {
    fn run(&self, tc: &Toolchain, assembly: Option<&assembly::Rules>, reporter: &Reporter) -> Result<bool, RunError> {
        let runtime = if self.app || assembly.is_some() {
            runtime_entries(tc, &self.variant.id, assembly.map(|_| self.implementation))?
        } else {
            Vec::new()
        };
        if self.app { self.write_app(tc, runtime, reporter) } else { self.write(tc, assembly, runtime, reporter) }
            .map_err(|e| RunError::new(e.to_string()))
    }

    fn write_app(&self, tc: &Toolchain, runtime: Vec<RuntimeEntry<'_>>, reporter: &Reporter) -> io::Result<bool> {
        let root = self.binary.parent().expect("application output has a parent");
        let v = self.variant;
        let main = self.main.as_deref().expect("validated application main class");
        if self.managed && self.out.package_dir().is_symlink() {
            return Err(io::Error::other("the managed package directory cannot be a symlink"));
        }
        let app =
            Application::plan(&v.module, self.implementation, main, &v.jvm_options, &self.out.classes(), runtime)?;
        if let Some(archive) = &self.archive {
            archive.check_output(&self.binary)?;
            let fingerprint = app.archive_fingerprint(archive)?;
            return self.cached_archive(Kind::Archive, &self.binary, fingerprint, reporter, || {
                archive.write(&self.binary, app)
            });
        }
        let published = app.write_directory(root, &v.id, tc.lock.system()).map_err(package_error)?;
        reporter.emit(Event::Artifact(Artifact {
            variant: v.id.clone(),
            kind: Kind::App,
            path: self.binary.clone(),
            size: published.size,
            sha256: published.sha256,
            archive: None,
            distribution: Some(Distribution {
                schema_version: 1,
                module: v.module.clone(),
                version: v.version.clone(),
                layout: published.distribution,
            }),
        }));
        Ok(published.changed)
    }

    fn write(
        &self,
        tc: &Toolchain,
        assembly: Option<&assembly::Rules>,
        runtime: Vec<RuntimeEntry<'_>>,
        reporter: &Reporter,
    ) -> io::Result<bool> {
        if self.managed {
            if self.out.package_dir().is_symlink() || self.binary.parent().is_some_and(Path::is_symlink) {
                return Err(io::Error::other("the managed package directory cannot be a symlink"));
            }
        } else {
            // Installation and compilation may create inputs at the requested destination.
            for path in std::iter::once(&self.binary).chain(&self.sources) {
                if path.try_exists()? && !owned_jar(path)? {
                    return Err(io::Error::other(format!(
                        "refusing to overwrite {} because it was not generated by scpk package",
                        path.display()
                    )));
                }
            }
        }
        let mut changed = if let Some(rules) = assembly {
            let mut inputs = vec![RuntimeEntry::Classes {
                name: self.variant.id.clone(),
                dir: self.out.classes(),
                implementation: self.implementation,
            }];
            inputs.extend(runtime);
            let plan = rules.plan(self.implementation, self.main.as_deref(), tc.lock.system(), inputs)?;
            self.cached_archive(Kind::Assembly, &self.binary, plan.fingerprint().to_owned(), reporter, || {
                plan.write(&self.binary)
            })?
        } else {
            let sources =
                self.sources.as_ref().map(|_| sources(&tc.ws.root, self.variant, self.implementation)).transpose()?;
            let jar = Jar::from_classes(&self.out.classes(), self.main.as_deref(), self.implementation)?;
            let mut changed =
                self.cached_archive(Kind::Jar, &self.binary, jar.fingerprint()?, reporter, || jar.write(&self.binary))?;
            if let (Some(path), Some(jar)) = (&self.sources, sources) {
                changed |=
                    self.cached_archive(Kind::Sources, path, jar.fingerprint()?, reporter, || jar.write(path))?;
            }
            changed
        };
        if self.managed {
            changed |= self.prune_obsolete()?;
        }
        Ok(changed)
    }

    // Keep the last successful set until every requested artifact has been written.
    fn prune_obsolete(&self) -> io::Result<bool> {
        // Directory listings can differ from the requested spelling on filesystems
        // that fold case or normalize Unicode.
        let keep = std::iter::once(&self.binary)
            .chain(&self.sources)
            .map(|path| path.canonicalize())
            .collect::<io::Result<Vec<_>>>()?;
        let mut removed = false;
        for entry in fs::read_dir(self.binary.parent().expect("managed package directory"))? {
            let entry = entry?;
            let path = entry.path();
            if !entry.file_type()?.is_file() || path.extension().is_none_or(|ext| ext != "jar") {
                continue;
            }
            if !keep.contains(&path.canonicalize()?) && owned_jar(&path)? {
                fs::remove_file(path)?;
                removed = true;
            }
        }
        Ok(removed)
    }

    fn cached_archive(
        &self,
        kind: Kind,
        path: &Path,
        fingerprint: String,
        reporter: &Reporter,
        build: impl FnOnce() -> io::Result<String>,
    ) -> io::Result<bool> {
        let stamp = match kind {
            Kind::Assembly => self.out.assembly_fingerprint(),
            Kind::Archive => {
                let archive = self.archive.as_ref().expect("archive job");
                self.out.dir().join(format!(
                    "package-app-{}-{}.fingerprint",
                    archive.system,
                    archive.format.extension()
                ))
            }
            Kind::Jar | Kind::App => self.out.jar_fingerprint(),
            Kind::Sources => self.out.sources_jar_fingerprint(),
        };
        let cached = fs::read_to_string(&stamp).ok();
        let hit = cached.as_deref().and_then(|s| s.split_once(' ')).filter(|(input, digest)| {
            *input == fingerprint && path.is_file() && fs_util::sha256_file(path).is_ok_and(|actual| actual == *digest)
        });
        let sha256 = if let Some((_, digest)) = hit {
            digest.to_owned()
        } else {
            let digest = build()
                .map_err(package_error)
                .map_err(|e| io::Error::new(e.kind(), format!("writing {}: {e}", path.display())))?;
            fs_util::atomic_write(&stamp, format!("{fingerprint} {digest}").as_bytes())?;
            digest
        };
        reporter.emit(Event::Artifact(Artifact {
            variant: self.variant.id.clone(),
            kind,
            path: path.to_owned(),
            size: fs::metadata(path)?.len(),
            sha256,
            distribution: None,
            archive: self.archive.clone(),
        }));
        Ok(hit.is_none())
    }
}

fn check_output_dir(ws: &Workspace, path: &Path, app: bool) -> io::Result<()> {
    let dir = path.parent().ok_or_else(|| io::Error::other("missing output directory"))?;
    fs::create_dir_all(dir)?;
    let dest = dir.canonicalize()?;
    // Avoid replacing compiler outputs or the package fingerprint itself.
    if dest.starts_with(OutLayout::root(&ws.root).canonicalize()?) {
        return Err(io::Error::other(format!(
            "choose an output path outside the managed build tree: {}",
            path.display()
        )));
    }
    for variant in ws.variants() {
        for input in variant.all_resources().into_iter().chain(variant.all_test_resources()) {
            let input_dir = ws.root.join(&input);
            let resolved = input_dir.canonicalize().unwrap_or(input_dir);
            if dest.starts_with(&resolved) || (app && [dest.join("lib"), dest.join("bin")].contains(&resolved)) {
                return Err(io::Error::other(format!(
                    "{} overlaps a resources directory of {} ({})",
                    path.display(),
                    variant.id,
                    input.display()
                )));
            }
        }
    }
    Ok(())
}
