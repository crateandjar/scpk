//! Relocatable JVM distributions. The classpath order comes from the runtime
//! projection, never a directory listing or a second dependency traversal.

use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::io;
use std::path::{Path, PathBuf};

use scpk_fs::{fs_util, journal::Writer};
use scpk_model::lockfile::{ClasspathEntry, ClasspathKind};
use scpk_model::out_layout::VariantOut;
use serde::{Deserialize, Serialize};

use super::{Artifact, Event, Job, Kind, Reporter, Toolchain, classes, jar_fingerprint, jar_stem, manifest, write_jar};

const INDEX: &str = ".scpk-app.json";
const JAR: &str = "app.jar";
const OPTIONS: &str = "jvm.options";

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Distribution {
    pub directory: PathBuf,
    pub main_class: String,
    pub system: String,
    pub launchers: [PathBuf; 2],
    pub classpath: Vec<String>,
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Inventory {
    variant: String,
    files: BTreeMap<String, String>,
    /// Input fingerprints for workspace JARs. External JARs use the lock's hashes directly.
    #[serde(default)]
    inputs: BTreeMap<String, String>,
    /// Accepted old hashes during publication, in case the process is interrupted.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    previous: BTreeMap<String, String>,
}

struct Current {
    original: Option<Vec<u8>>,
    old: Option<Inventory>,
}

impl Current {
    fn read(root: &Path, variant: &str) -> io::Result<Self> {
        let index = root.join(INDEX);
        if index.is_symlink() || (index.try_exists()? && !index.is_file()) {
            return Err(io::Error::other(format!("expected a regular file at {}", index.display())));
        }
        let original = index.try_exists()?.then(|| fs::read(&index)).transpose()?;
        let old = if let Some(bytes) = &original {
            let saved: Inventory = serde_json::from_slice(bytes)
                .map_err(|e| io::Error::other(format!("invalid {}: {e}", index.display())))?;
            if saved.variant != variant {
                return Err(io::Error::other(format!("{} belongs to {}", root.display(), saved.variant)));
            }
            Some(saved)
        } else {
            None
        };
        Ok(Self { original, old })
    }

    // Publication still verifies all existing file hashes and refuses edits.
    // After interruption, restage to handle a mix of old and new versions.
    fn reusable(&self, path: &Path) -> Option<&Inventory> {
        let saved = self.old.as_ref()?;
        (saved.previous.is_empty() && path.is_file()).then_some(saved)
    }
}

struct Staging<'a> {
    current: &'a Current,
    root: &'a Path,
    dir: &'a Path,
    inputs: BTreeMap<String, String>,
}

impl Staging<'_> {
    fn jar(&mut self, relative: &Path, manifest: &[u8], classes_dir: &Path) -> io::Result<String> {
        let key = fs_util::slash_path(relative);
        let entries = classes(classes_dir)?;
        let input = jar_fingerprint(manifest, &entries)?;
        self.inputs.insert(key.to_owned(), input.clone());
        if let Some(saved) = self.current.reusable(&self.root.join(relative))
            && saved.inputs.get(&key) == Some(&input)
            && let Some(hash) = saved.files.get(&key)
        {
            return Ok(hash.clone());
        }
        write_jar(&self.dir.join(relative), manifest, entries)
    }
}

pub(super) fn write(job: &Job<'_>, tc: &Toolchain, reporter: &Reporter) -> io::Result<bool> {
    let root = job.binary.parent().expect("app.jar has a parent");
    let v = job.variant;
    let main = job.main.as_deref().expect("validated application main class");
    if root.is_symlink() || (job.managed && job.out.package_dir().is_symlink()) {
        return Err(io::Error::other("the application directory cannot be a symlink"));
    }
    fs::create_dir_all(root)?;
    for dir in ["lib", "bin"] {
        let path = root.join(dir);
        if path.is_symlink() || (path.try_exists()? && !path.is_dir()) {
            return Err(io::Error::other(format!("expected a regular directory at {}", path.display())));
        }
    }
    // A killed process must not leave a second copy of the runtime inside dist/.
    let destination = root.canonicalize()?;
    let parent = destination.parent().ok_or_else(|| io::Error::other("cannot package at filesystem root"))?;
    let stage = tempfile::Builder::new().prefix(".scpk-stage-").tempdir_in(parent)?;
    let dir = stage.path();
    let lib = dir.join("lib");
    let bin = dir.join("bin");
    fs::create_dir(&lib)?;
    fs::create_dir(&bin)?;
    let current = Current::read(root, &v.id)?;
    let mut staging = Staging { current: &current, root, dir, inputs: BTreeMap::new() };
    let mut files = BTreeMap::new();
    let mut classpath = Vec::new();
    let locked = tc.lock.variant(&v.id).ok_or_else(|| io::Error::other("missing application in lockfile"))?;
    for (i, entry) in ClasspathKind::Runtime.entries(locked).into_iter().enumerate() {
        let (relative, digest) = match entry {
            ClasspathEntry::Module { module, test: false } => {
                let upstream =
                    tc.ws.variant(module).ok_or_else(|| io::Error::other(format!("unknown module {module}")))?;
                let stem = jar_stem(upstream).map_err(|e| io::Error::other(e.message))?;
                let name = library_name(i, &format!("{stem}.jar"));
                let out = VariantOut::new(&tc.ws.root, module);
                let relative = Path::new("lib").join(&name);
                let digest = staging.jar(&relative, &manifest(None, &[]), &out.classes())?;
                (fs_util::slash_path(&relative), digest)
            }
            ClasspathEntry::Module { test: true, .. } => {
                return Err(io::Error::other("unexpected test classes on application runtime classpath"));
            }
            ClasspathEntry::Artifact(key) => {
                let source = tc.file(key).map_err(io::Error::other)?;
                let file = source
                    .file_name()
                    .and_then(|n| n.to_str())
                    .ok_or_else(|| io::Error::other(format!("invalid artifact path for {key}")))?;
                let name = library_name(i, file);
                let relative = format!("lib/{name}");
                let pin = tc.lock.artifact(key).ok_or_else(|| io::Error::other(format!("missing pin for {key}")))?;
                if current.reusable(&root.join("lib").join(&name)).and_then(|old| old.files.get(&relative))
                    != Some(&pin.sha256)
                {
                    let dest = lib.join(&name);
                    fs::copy(&source, &dest).map_err(|e| io::Error::other(format!("copying {key}: {e}")))?;
                    if fs_util::sha256_file(&dest)? != pin.sha256 {
                        return Err(io::Error::other(format!(
                            "{key} differs from the lockfile. Run scpk install --verify"
                        )));
                    }
                }
                (relative, pin.sha256.clone())
            }
        };
        files.insert(relative.clone(), digest);
        classpath.push(relative);
    }
    let sha256 = staging.jar(Path::new(JAR), &manifest(Some(main), &classpath), &job.out.classes())?;
    files.insert(JAR.into(), sha256.clone());
    let unix = bin.join(&v.module);
    let batch = bin.join(format!("{}.bat", v.module));
    fs::write(&unix, UNIX)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(&unix, fs::Permissions::from_mode(0o755))?;
    }
    fs::write(&batch, WINDOWS.replace('\n', "\r\n"))?;
    let options = dir.join(OPTIONS);
    fs::write(&options, java_options(&v.jvm_options)?)?;
    for file in [&unix, &batch, &options] {
        files.insert(fs_util::rel_slash_path(dir, file), fs_util::sha256_file(file)?);
    }
    let launchers = [unix, batch].map(|p| root.join("bin").join(p.file_name().unwrap()));
    let next = Inventory { variant: v.id.clone(), files, inputs: staging.inputs, previous: BTreeMap::new() };
    let changed = publish(root, dir, current, &next)?;
    reporter.emit(Event::Artifact(Artifact {
        variant: v.id.clone(),
        kind: Kind::App,
        path: job.binary.clone(),
        size: fs::metadata(&job.binary)?.len(),
        sha256,
        distribution: Some(Distribution {
            directory: root.to_owned(),
            main_class: main.to_owned(),
            system: tc.lock.system().into(),
            launchers,
            classpath,
        }),
    }));
    Ok(changed)
}

// Different groups can publish the same filename. An ordinal preserves their
// identities, and URL-safe names keep manifest Class-Path independent of the OS.
fn library_name(index: usize, filename: &str) -> String {
    let safe: String = filename
        .chars()
        .map(|c| if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_') { c } else { '_' })
        .collect();
    format!("{index:04}-{safe}")
}

// Keep configuration out of both shell interpreters. Java reads one quoted
// option per line from this argument file, including spaces and literal quotes.
fn java_options(options: &[String]) -> io::Result<String> {
    let mut text = String::new();
    for opt in options {
        text.push('"');
        for c in opt.chars() {
            match c {
                '\0' => return Err(io::Error::other("NUL in jvmOptions")),
                '\n' => text.push_str("\\n"),
                '\r' => text.push_str("\\r"),
                '\\' | '"' => {
                    text.push('\\');
                    text.push(c);
                }
                _ => text.push(c),
            }
        }
        text.push_str("\"\n");
    }
    Ok(text)
}

const UNIX: &str = r#"#!/bin/sh
set -eu
script=$0
while [ -L "$script" ]; do
    link=$(readlink "$script")
    case "$link" in
        /*) script=$link ;;
        *) script=$(dirname "$script")/$link ;;
    esac
done
base=$(CDPATH= cd -P "$(dirname "$script")/.." && pwd)
exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" "@$base/jvm.options" -jar "$base/app.jar" "$@"
"#;

const WINDOWS: &str = r#"@echo off
setlocal DisableDelayedExpansion
set "java_exe=java.exe"
if defined JAVA_HOME set "java_exe=%JAVA_HOME%\bin\java.exe"
"%java_exe%" "@%~dp0..\jvm.options" -jar "%~dp0..\app.jar" %*
exit /b %errorlevel%
"#;

// Never take arbitrary filesystem paths from a previous distribution's index.
fn relative_path(key: &str, next: &Inventory) -> io::Result<PathBuf> {
    if matches!(key, JAR | OPTIONS) {
        return Ok(PathBuf::from(key));
    }
    if let Some((dir @ ("lib" | "bin"), name)) = key.split_once('/')
        && (if dir == "bin" {
            next.files.contains_key(key)
        } else {
            name.split_once('-').is_some_and(|(n, _)| n.len() >= 4 && n.bytes().all(|b| b.is_ascii_digit()))
        })
        && name.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_'))
    {
        return Ok(Path::new(dir).join(name));
    }
    Err(io::Error::other(format!("invalid path {key:?} in {INDEX}")))
}

fn publish(root: &Path, stage: &Path, current: Current, next: &Inventory) -> io::Result<bool> {
    let index = root.join(INDEX);
    let Current { original, old } = current;
    let mut replace = Vec::new();
    let mut install = Vec::new();
    let mut unchanged = BTreeSet::new();
    let mut pending = next.clone();
    if let Some(saved) = &old {
        for key in saved.files.keys().chain(saved.previous.keys()).collect::<BTreeSet<_>>() {
            let relative = relative_path(key, next)?;
            let path = root.join(&relative);
            if !path.is_symlink() && !path.try_exists()? {
                continue;
            }
            let modified = || io::Error::other(format!("refusing to replace modified file {}", path.display()));
            if path.is_symlink() || !path.is_file() {
                return Err(modified());
            }
            let hash = fs_util::sha256_file(&path)?;
            if saved.files.get(key) != Some(&hash) && saved.previous.get(key) != Some(&hash) {
                return Err(modified());
            }
            #[cfg(unix)]
            let executable_matches = {
                use std::os::unix::fs::PermissionsExt;
                !key.starts_with("bin/")
                    || (path.metadata()?.permissions().mode() & 0o111)
                        == (stage.join(&relative).metadata()?.permissions().mode() & 0o111)
            };
            #[cfg(not(unix))]
            let executable_matches = true;
            if next.files.get(key) == Some(&hash) && executable_matches {
                unchanged.insert(key);
            } else {
                pending.previous.insert(key.clone(), hash);
                replace.push(relative);
            }
        }
    }
    for key in next.files.keys() {
        if unchanged.contains(key) {
            continue;
        }
        let relative = relative_path(key, next)?;
        let path = root.join(&relative);
        if path.is_symlink() || (path.try_exists()? && !replace.contains(&relative)) {
            return Err(io::Error::other(format!("refusing to overwrite unrelated file {}", path.display())));
        }
        install.push(relative);
    }
    if install.is_empty()
        && replace.is_empty()
        && root.join("lib").is_dir()
        && old.as_ref().is_some_and(|o| o.previous.is_empty() && o.files == next.files && o.inputs == next.inputs)
    {
        return Ok(false);
    }
    // Write the transition atomically before moving any files. On restart,
    // only the hashes seen on disk or coming from staging count as owned.
    let pending = serde_json::to_string_pretty(&pending)?;
    let complete = serde_json::to_string_pretty(next)?;
    let backup = tempfile::Builder::new().prefix(".scpk-backup-").tempdir_in(stage.parent().unwrap())?;
    let mut writer = Writer::default();
    let result = (|| {
        match original {
            Some(bytes) => writer.replace_if_unchanged(&index, &bytes, &pending)?,
            None => writer.write(&index, &pending)?,
        }
        writer.create_dir_all(&root.join("lib"))?;
        writer.create_dir_all(&root.join("bin"))?;
        for (i, path) in replace.iter().enumerate() {
            writer.rename(&root.join(path), &backup.path().join(i.to_string()))?;
        }
        for path in install {
            writer.rename(&stage.join(&path), &root.join(path))?;
        }
        if pending != complete {
            writer.replace_if_unchanged(&index, pending.as_bytes(), &complete)?;
        }
        Ok::<_, scpk_fs::journal::WriteError>(())
    })();
    if let Err(e) = result {
        if !writer.undo_checked().is_empty() {
            return Err(io::Error::other(format!(
                "{}. Incomplete rollback, backups in {}",
                e.0,
                backup.keep().display()
            )));
        }
        return Err(io::Error::other(e.0));
    }
    Ok(true)
}
