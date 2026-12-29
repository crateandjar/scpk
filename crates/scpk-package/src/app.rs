//! Relocatable JVM distributions. The classpath order comes from the runtime
//! projection, never a directory listing or a second dependency traversal.

mod transaction;

use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::io::{self, Read, Seek};
use std::path::{Path, PathBuf};

use scpk_fs::{fs_util, journal::Writer};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use transaction::Transaction;

use super::{
    Archive, Entries, RuntimeEntry, classes, jar_fingerprint, manifest, open_entry, valid_main_class, write_jar,
    write_jar_contents,
};

pub struct Published {
    pub changed: bool,
    pub sha256: String,
    pub size: u64,
    pub distribution: Distribution,
}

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
    /// The published files in logical order, independent of host directory listings.
    #[serde(default)]
    pub files: Vec<PayloadFile>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum FileRole {
    Application,
    Workspace,
    Dependency,
    JvmOptions,
    UnixLauncher,
    WindowsLauncher,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PayloadFile {
    /// Slash-separated, relative to the distribution directory.
    pub path: String,
    pub role: FileRole,
    /// Portable installation permissions in octal, independent of the host umask.
    pub mode: String,
    pub sha256: String,
}

fn file_mode(executable: bool) -> u32 {
    if executable { 0o755 } else { 0o644 }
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

impl Inventory {
    // Use only the new, verified inventory. A saved index may also contain
    // recovery state, and the destination may contain unrelated files.
    fn payload(&self, classpath: &[String], launcher: &str) -> Vec<PayloadFile> {
        let mut files = Vec::with_capacity(self.files.len());
        let mut push = |path: &str, role| {
            files.push(PayloadFile {
                path: path.to_owned(),
                role,
                mode: format!("{:04o}", file_mode(role == FileRole::UnixLauncher)),
                sha256: self.files[path].clone(),
            });
        };
        push(JAR, FileRole::Application);
        for path in classpath {
            // Only JARs built from class directories have separate input fingerprints.
            push(path, if self.inputs.contains_key(path) { FileRole::Workspace } else { FileRole::Dependency });
        }
        push(OPTIONS, FileRole::JvmOptions);
        push(launcher, FileRole::UnixLauncher);
        push(&format!("{launcher}.bat"), FileRole::WindowsLauncher);
        files
    }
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

// Both output modes use this exact inventory. Keep the input hashes separate
// from the produced JAR hashes so a cache hit never has to build or copy JARs.
enum Input<'a> {
    Workspace { manifest: Vec<u8>, entries: Entries },
    Locked { key: &'a str, source: PathBuf },
    Generated(String),
}

/// One planned inventory for both directory and archive outputs.
pub struct Application<'a> {
    name: &'a str,
    main_class: &'a str,
    files: BTreeMap<String, Input<'a>>,
    hashes: BTreeMap<String, String>,
    classpath: Vec<String>,
    launcher: String,
}

struct Staged {
    inventory: Inventory,
    classpath: Vec<String>,
}

// Verify the bytes consumed by the archive writer, even if the cached file
// changes while it is being read. A mismatch discards the temporary archive.
struct LockedJar {
    file: fs::File,
    hash: Sha256,
    bytes: u64,
}

impl Read for LockedJar {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.file.read(buf)?;
        self.hash.update(&buf[..n]);
        self.bytes += n as u64;
        Ok(n)
    }
}

fn valid_filename(name: &str) -> bool {
    !matches!(name, "" | "." | "..") && name.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_'))
}

/// Both distribution formats include Unix and Windows launchers.
pub fn validate_launcher_name(name: &str) -> Result<(), String> {
    if !valid_filename(name) || !super::archive::safe_component(name) {
        return Err(format!(
            "invalid application launcher name {name:?}. Choose a module name that is a valid filename on Windows"
        ));
    }
    Ok(())
}

impl<'a> Application<'a> {
    pub fn plan(
        name: &'a str,
        main_class: &'a str,
        jvm_options: &[String],
        classes: &Path,
        runtime: Vec<RuntimeEntry<'a>>,
    ) -> io::Result<Self> {
        validate_launcher_name(name).map_err(io::Error::other)?;
        if !valid_main_class(main_class) {
            return Err(io::Error::other("invalid main class"));
        }
        let mut contents = Self {
            name,
            main_class,
            files: BTreeMap::new(),
            hashes: BTreeMap::new(),
            classpath: Vec::new(),
            launcher: format!("bin/{name}"),
        };
        for (i, entry) in runtime.into_iter().enumerate() {
            let relative = match entry {
                RuntimeEntry::Classes { name, dir } => {
                    let name = library_name(i, &name);
                    let relative = format!("lib/{name}");
                    contents.jar(&relative, manifest(None, &[]), &dir)?;
                    relative
                }
                RuntimeEntry::Jar { key, source, digest } => {
                    let file = source
                        .file_name()
                        .and_then(|n| n.to_str())
                        .ok_or_else(|| io::Error::other(format!("invalid artifact path for {key}")))?;
                    let relative = format!("lib/{}", library_name(i, file));
                    contents.hashes.insert(relative.clone(), digest.to_owned());
                    contents.files.insert(relative.clone(), Input::Locked { key, source });
                    relative
                }
            };
            contents.classpath.push(relative);
        }
        contents.jar(JAR, manifest(Some(main_class), &contents.classpath), classes)?;
        for (path, text) in [
            (contents.launcher.clone(), UNIX.to_owned()),
            (format!("{}.bat", contents.launcher), WINDOWS.replace('\n', "\r\n")),
            (OPTIONS.into(), java_options(jvm_options)?),
        ] {
            contents.hashes.insert(path.clone(), fs_util::sha256_hex(text.as_bytes()));
            contents.files.insert(path, Input::Generated(text));
        }
        Ok(contents)
    }

    fn jar(&mut self, name: &str, manifest: Vec<u8>, dir: &Path) -> io::Result<()> {
        let entries = classes(dir)?;
        self.hashes.insert(name.into(), jar_fingerprint(&manifest, &entries)?);
        self.files.insert(name.into(), Input::Workspace { manifest, entries });
        Ok(())
    }

    pub(super) fn stream(
        self,
        scratch: &Path,
        mut append: impl FnMut(&str, u32, u64, &mut dyn Read) -> io::Result<()>,
    ) -> io::Result<()> {
        for (name, input) in self.files {
            let mode = file_mode(name == self.launcher);
            match input {
                Input::Locked { key, source } => {
                    let file = fs::File::open(source).map_err(|e| io::Error::other(format!("opening {key}: {e}")))?;
                    let size = file.metadata()?.len();
                    let mut jar = LockedJar { file, hash: Sha256::new(), bytes: 0 };
                    append(&name, mode, size, &mut jar)?;
                    if jar.bytes != size || fs_util::hex(&jar.hash.finalize()) != self.hashes[&name] {
                        return Err(io::Error::other(crate::DigestMismatch(key.into())));
                    }
                }
                Input::Workspace { manifest, entries } => {
                    // Nested ZIPs need a seekable writer and a known size.
                    // Keep only one workspace JAR beside the output at a time.
                    let mut jar = tempfile::tempfile_in(scratch)?;
                    write_jar_contents(&mut jar, &manifest, entries, open_entry)?;
                    let size = jar.metadata()?.len();
                    jar.rewind()?;
                    append(&name, mode, size, &mut jar)?;
                }
                Input::Generated(text) => append(&name, mode, text.len() as u64, &mut text.as_bytes())?,
            }
        }
        Ok(())
    }

    fn stage(self, variant: &str, dir: &Path, current: &Current, root: &Path) -> io::Result<Staged> {
        fs::create_dir(dir.join("lib"))?;
        fs::create_dir(dir.join("bin"))?;
        let mut files = BTreeMap::new();
        let mut inputs = BTreeMap::new();
        for (name, input) in self.files {
            let relative: PathBuf = name.split('/').collect();
            let dest = dir.join(&relative);
            let saved = current.reusable(&root.join(&relative));
            let hash = &self.hashes[&name];
            let digest = match input {
                Input::Workspace { manifest, entries } => {
                    inputs.insert(name.clone(), hash.clone());
                    if let Some(saved) = saved
                        && saved.inputs.get(&name) == Some(hash)
                        && let Some(digest) = saved.files.get(&name)
                    {
                        digest.clone()
                    } else {
                        write_jar(&dest, &manifest, entries)?
                    }
                }
                Input::Locked { key, source } => {
                    if saved.and_then(|old| old.files.get(&name)) != Some(hash) {
                        fs::copy(source, &dest).map_err(|e| io::Error::other(format!("copying {key}: {e}")))?;
                        if fs_util::sha256_file(&dest)? != *hash {
                            return Err(io::Error::other(crate::DigestMismatch(key.into())));
                        }
                    }
                    hash.clone()
                }
                Input::Generated(text) => {
                    fs::write(&dest, text.as_bytes())?;
                    #[cfg(unix)]
                    if name == self.launcher {
                        use std::os::unix::fs::PermissionsExt;
                        fs::set_permissions(&dest, fs::Permissions::from_mode(0o755))?;
                    }
                    hash.clone()
                }
            };
            files.insert(name, digest);
        }
        Ok(Staged {
            inventory: Inventory { variant: variant.to_owned(), files, inputs, previous: BTreeMap::new() },
            classpath: self.classpath,
        })
    }
}

impl Application<'_> {
    pub fn archive_fingerprint(&self, archive: &Archive) -> io::Result<String> {
        archive.fingerprint(&self.hashes)
    }

    /// Publish with recovery. The caller's stable owner id protects an existing distribution.
    pub fn write_directory(self, root: &Path, owner: &str, system: &str) -> io::Result<Published> {
        let name = self.name;
        let launcher = self.launcher.clone();
        let main = self.main_class;
        if root.is_symlink() {
            return Err(io::Error::other("the application directory cannot be a symlink"));
        }
        fs::create_dir_all(root)?;
        let mut transaction = Transaction::begin(root)?;
        for dir in ["lib", "bin"] {
            let path = root.join(dir);
            if path.is_symlink() || (path.try_exists()? && !path.is_dir()) {
                return Err(io::Error::other(format!("expected a regular directory at {}", path.display())));
            }
        }
        let current = Current::read(root, owner)?;
        let Staged { inventory: next, classpath } = self.stage(owner, transaction.path(), &current, root)?;
        let sha256 = next.files[JAR].clone();
        let launchers = [name.to_owned(), format!("{name}.bat")].map(|name| root.join("bin").join(name));
        let changed = publish(root, &mut transaction, current, &next)?;
        let size = fs::metadata(root.join(JAR))?.len();
        transaction.finish();
        Ok(Published {
            changed,
            size,
            sha256,
            distribution: Distribution {
                directory: root.to_owned(),
                main_class: main.to_owned(),
                system: system.into(),
                launchers,
                files: next.payload(&classpath, &launcher),
                classpath,
            },
        })
    }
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
        && valid_filename(name)
    {
        return Ok(Path::new(dir).join(name));
    }
    Err(io::Error::other(format!("invalid path {key:?} in {INDEX}")))
}

fn publish(root: &Path, transaction: &mut Transaction, current: Current, next: &Inventory) -> io::Result<bool> {
    let stage = transaction.path();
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
    let backup = stage.join("backup");
    fs::create_dir(&backup)?;
    let mut writer = Writer::default();
    let result = (|| {
        match original {
            Some(bytes) => writer.replace_if_unchanged(&index, &bytes, &pending)?,
            None => writer.write(&index, &pending)?,
        }
        writer.create_dir_all(&root.join("lib"))?;
        writer.create_dir_all(&root.join("bin"))?;
        for (i, path) in replace.iter().enumerate() {
            writer.rename(&root.join(path), &backup.join(i.to_string()))?;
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
            transaction.preserve();
            return Err(io::Error::other(format!("{}. Incomplete rollback, backups in {}", e.0, backup.display())));
        }
        return Err(io::Error::other(e.0));
    }
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn archive_hashes_the_dependency_bytes_consumed_without_staging_a_copy() {
        let tmp = tempfile::tempdir().unwrap();
        let source = tmp.path().join("input.jar");
        fs::write(&source, b"original").unwrap();
        let name = "lib/0000-input.jar";
        let locked = Input::Locked { key: "example:input", source: source.clone() };
        let contents = Application {
            name: "demo",
            main_class: "Main",
            files: BTreeMap::from([(name.into(), locked)]),
            hashes: BTreeMap::from([(name.into(), fs_util::sha256_file(&source).unwrap())]),
            classpath: vec![name.into()],
            launcher: "bin/demo".into(),
        };
        let mut received = Vec::new();
        let no_scratch = tmp.path().join("missing");
        let result = contents.stream(&no_scratch, |_, _, _, reader| {
            // Change the opened file between reading its size and streaming it.
            fs::write(&source, b"tampered")?;
            reader.read_to_end(&mut received)?;
            Ok(())
        });
        assert_eq!(received, b"tampered");
        assert!(result.unwrap_err().downcast::<crate::DigestMismatch>().is_ok_and(|e| e.0 == "example:input"));
        assert!(!no_scratch.exists());
    }
}
