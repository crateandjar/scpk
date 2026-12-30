//! A single classpath JAR. Inputs follow runtime order, output follows archive
//! path order. Never extract untrusted entry names onto the filesystem.

use std::collections::{BTreeMap, BTreeSet};
use std::fs::File;
use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

use globset::{GlobBuilder, GlobMatcher};
use scpk_fs::fs_util;
use sha2::{Digest, Sha256};
use zip::ZipArchive;

use super::{
    AssemblyOptions, Entries, Implementation, MANIFEST, RuntimeEntry, classes, jar_fingerprint, manifest,
    valid_main_class, write_archive,
};

#[derive(Clone, Copy)]
enum Strategy {
    First,
    Last,
    Concat,
    Services,
    Deduplicate,
    Notices,
}

pub struct Rules {
    merge: Vec<(GlobMatcher, Strategy)>,
    exclude: Vec<GlobMatcher>,
    fingerprint: Vec<u8>,
}

fn pattern(text: &str) -> Result<GlobMatcher, String> {
    if text.is_empty() {
        return Err("an assembly glob cannot be empty".to_owned());
    }
    GlobBuilder::new(text)
        .literal_separator(true)
        .build()
        .map(|g| g.compile_matcher())
        .map_err(|e| format!("invalid assembly pattern: {e}"))
}

impl Rules {
    pub fn new(opts: &AssemblyOptions) -> Result<Self, String> {
        let mut merge = Vec::new();
        for rule in &opts.merge {
            let Some((glob, strategy)) = rule.rsplit_once('=') else {
                return Err("--merge expects GLOB=STRATEGY".to_owned());
            };
            let strategy = match strategy {
                "first" => Strategy::First,
                "last" => Strategy::Last,
                "concat" => Strategy::Concat,
                "services" => Strategy::Services,
                "deduplicate" => Strategy::Deduplicate,
                _ => {
                    return Err(format!(
                        "unknown --merge strategy {strategy:?}. Use first, last, concat, services or deduplicate"
                    ));
                }
            };
            merge.push((pattern(glob)?, strategy));
        }
        let exclude = opts.exclude.iter().map(|p| pattern(p)).collect::<Result<_, _>>()?;
        let fingerprint = serde_json::to_vec(&(&opts.merge, &opts.exclude)).expect("string lists");
        Ok(Self { merge, exclude, fingerprint })
    }

    fn strategy(&self, name: &str) -> Option<Strategy> {
        let upper = name.to_ascii_uppercase();
        if upper == MANIFEST
            || upper == "META-INF/INDEX.LIST"
            || name == "module-info.class"
            || upper.strip_prefix("META-INF/").is_some_and(|file| {
                !file.contains('/')
                    && (file.starts_with("SIG-")
                        || [".SF", ".DSA", ".RSA", ".EC"].iter().any(|ext| file.ends_with(ext)))
            })
            || versioned(name).is_some_and(|(_, path)| path == "module-info.class")
        {
            return None;
        }
        // A nested resource such as com/acme/license.properties or a
        // provider descriptor can be part of the program's runtime contract.
        let file = upper.strip_prefix("META-INF/").unwrap_or(&upper);
        if upper.starts_with("META-INF/LICENSES/")
            || (!file.contains('/')
                && !file.ends_with(".CLASS")
                && !file.ends_with(".TASTY")
                && ["LICENSE", "LICENCE", "COPYING", "NOTICE", "COPYRIGHT"].iter().any(|prefix| {
                    file.strip_prefix(prefix).is_some_and(|tail| {
                        matches!(tail, "" | "S" | ".TXT" | ".MD" | ".HTML" | ".RST")
                            || tail.starts_with(['-', '_', ' '])
                    })
                }))
        {
            return Some(Strategy::Notices);
        }
        if self.exclude.iter().any(|g| g.is_match(name)) {
            return None;
        }
        if let Some((_, strategy)) = self.merge.iter().find(|(g, _)| g.is_match(name)) {
            return Some(*strategy);
        }
        Some(if name.starts_with("META-INF/services/") {
            Strategy::Services
        } else if name == "reference.conf" {
            Strategy::Concat
        } else {
            Strategy::Deduplicate
        })
    }
}

enum Source<'a> {
    Workspace(Entries),
    Dependency { path: PathBuf, digest: &'a str },
}

/// Fingerprinting uses the supplied dependency hashes. Only writing reads the JARs.
pub struct Plan<'a> {
    rules: &'a Rules,
    manifest: Vec<u8>,
    sources: Vec<(String, Source<'a>)>,
    fingerprint: String,
}

impl Rules {
    pub fn plan<'a>(
        &'a self,
        implementation: Implementation<'_>,
        main: Option<&str>,
        system: &str,
        inputs: Vec<RuntimeEntry<'a>>,
    ) -> io::Result<Plan<'a>> {
        if main.is_some_and(|name| !valid_main_class(name)) {
            return Err(io::Error::other("invalid main class"));
        }
        let mut hash = Sha256::new();
        hash.update(b"scpk-assembly-v1\0");
        hash.update(&self.fingerprint);
        let manifest = manifest(implementation, main, &[]);
        hash.update(&manifest);
        hash.update(serde_json::to_vec(system)?);
        let mut sources = Vec::new();
        for entry in inputs {
            let (origin, source, digest) = match entry {
                RuntimeEntry::Classes { name, dir, .. } => {
                    let entries = classes(&dir)?;
                    let digest = jar_fingerprint(&[], &entries)?;
                    (name, Source::Workspace(entries), digest)
                }
                RuntimeEntry::Jar { key, source, digest } => {
                    // A cache hit verifies the assembled JAR and consumes no dependency bytes.
                    (key.to_owned(), Source::Dependency { path: source, digest }, digest.to_owned())
                }
            };
            hash.update(serde_json::to_vec(&(&origin, digest))?);
            sources.push((origin, source));
        }
        Ok(Plan { rules: self, manifest, sources, fingerprint: fs_util::hex(&hash.finalize()) })
    }
}

impl Plan<'_> {
    pub fn fingerprint(&self) -> &str {
        &self.fingerprint
    }

    pub fn write(self, path: &Path) -> io::Result<String> {
        let mut archive =
            Assembly { rules: self.rules, data: tempfile::tempfile()?, groups: BTreeMap::new(), origins: Vec::new() };
        for (origin, source) in self.sources {
            archive.add_source(source).map_err(|e| match e.downcast::<crate::DigestMismatch>() {
                Ok(mismatch) => io::Error::other(crate::DigestMismatch(format!("{origin}: {}", mismatch.0))),
                Err(e) => io::Error::other(format!("{origin}: {e}")),
            })?;
            archive.origins.push(origin);
        }
        archive.finish(path, self.manifest)
    }
}

fn versioned(name: &str) -> Option<(&str, &str)> {
    name.strip_prefix("META-INF/versions/")?.split_once('/')
}

// Only the main section controls the JAR. A per-entry attribute cannot opt in.
fn multi_release(manifest: &str) -> bool {
    let unfolded = manifest.replace("\r\n", "\n").replace('\r', "\n").replace("\n ", "");
    unfolded.lines().take_while(|line| !line.is_empty()).any(|line| {
        line.split_once(':')
            .is_some_and(|(k, v)| k.eq_ignore_ascii_case("Multi-Release") && v.trim().eq_ignore_ascii_case("true"))
    })
}

fn validate(name: &str) -> io::Result<()> {
    if name.contains(['\\', ':'])
        || name.chars().any(char::is_control)
        || name.split('/').any(|s| matches!(s, "" | "." | ".."))
    {
        return Err(io::Error::other(format!("unsafe JAR entry path {name:?}")));
    }
    Ok(())
}

// Spool inflated entries to one anonymous file so we can sort by path without
// retaining every class in memory or keeping every dependency JAR open.
struct Assembly<'a> {
    rules: &'a Rules,
    data: File,
    groups: BTreeMap<String, (Strategy, Vec<Part>)>,
    origins: Vec<String>,
}

#[derive(Clone, Copy)]
struct Part {
    origin: usize,
    offset: u64,
    size: u64,
}

impl Part {
    fn read(self, mut file: &File) -> io::Result<io::Take<&File>> {
        file.seek(SeekFrom::Start(self.offset))?;
        Ok(file.take(self.size))
    }

    fn digest(self, file: &File) -> io::Result<[u8; 32]> {
        sha256(self.read(file)?)
    }
}

fn sha256(mut reader: impl Read) -> io::Result<[u8; 32]> {
    let mut hash = Sha256::new();
    let mut buf = [0; 16384];
    loop {
        let n = reader.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hash.update(&buf[..n]);
    }
    Ok(hash.finalize().into())
}

impl Assembly<'_> {
    fn add_source(&mut self, source: Source<'_>) -> io::Result<()> {
        match source {
            Source::Workspace(entries) => {
                for (name, path) in entries {
                    self.add(&name, false, File::open(path)?)?;
                }
            }
            Source::Dependency { path, digest } => {
                let mut file = File::open(path)?;
                if fs_util::hex(&sha256(&mut file)?) != digest {
                    return Err(io::Error::other(crate::DigestMismatch("JAR".into())));
                }
                file.rewind()?;
                let mut jar = ZipArchive::new(BufReader::new(file))?;
                if jar.has_duplicate_names() {
                    return Err(io::Error::other("duplicate entries within a single dependency JAR"));
                }
                let mut multi = false;
                for i in 0..jar.len() {
                    if jar.by_index_data(i)?.name_raw().eq_ignore_ascii_case(MANIFEST.as_bytes()) {
                        let mut text = String::new();
                        jar.by_index(i)?.take(1024 * 1024).read_to_string(&mut text)?;
                        multi = multi_release(&text);
                        break;
                    }
                }
                for i in 0..jar.len() {
                    let file = jar.by_index(i)?;
                    let name = std::str::from_utf8(file.name_raw()).map_err(io::Error::other)?.to_owned();
                    if file.is_symlink() {
                        return Err(io::Error::other(format!("unsafe JAR symlink {name:?}")));
                    }
                    if let Some(dir) = name.strip_suffix('/') {
                        validate(dir)?;
                    } else {
                        self.add(&name, multi, file)?;
                    }
                }
            }
        }
        Ok(())
    }

    fn add(&mut self, name: &str, multi: bool, mut input: impl Read) -> io::Result<()> {
        validate(name)?;
        let Some(strategy) = self.rules.strategy(name) else { return Ok(()) };
        if name.starts_with("META-INF/versions/")
            && (!multi
                || !versioned(name).is_some_and(|(n, path)| {
                    n.parse::<u32>().is_ok_and(|v| v >= 9 && v.to_string() == n) && !path.starts_with("META-INF/")
                }))
        {
            return Err(io::Error::other(format!(
                "invalid or inactive multi-release entry {name:?}. Use --exclude to omit it"
            )));
        }
        let offset = self.data.stream_position()?;
        let size = io::copy(&mut input, &mut self.data)?;
        let part = Part { origin: self.origins.len(), offset, size };
        self.groups.entry(name.to_owned()).or_insert_with(|| (strategy, Vec::new())).1.push(part);
        Ok(())
    }

    fn finish(mut self, path: &Path, mut mf: Vec<u8>) -> io::Result<String> {
        let mut output = BTreeMap::new();
        let mut identical = BTreeMap::new();
        for (name, (strategy, parts)) in std::mem::take(&mut self.groups) {
            let unique = if parts.len() > 1 && !matches!(strategy, Strategy::First | Strategy::Last) {
                let mut seen = BTreeSet::new();
                let mut distinct = Vec::new();
                for &part in &parts {
                    if seen.insert(part.digest(&self.data)?) {
                        distinct.push(part);
                    }
                }
                // Collapsing identical bytes must retain all possible sources
                // for the multi-release check, on both sides of the match.
                if distinct.len() == 1 {
                    identical.insert(name.clone(), parts.iter().map(|p| p.origin).collect::<Vec<_>>());
                }
                distinct
            } else {
                parts
            };
            let first = unique[0];
            let chosen = match strategy {
                Strategy::First => first,
                Strategy::Last => *unique.last().unwrap(),
                Strategy::Deduplicate if unique.len() > 1 => {
                    return Err(io::Error::other(format!(
                        "conflicting entry {name:?} from {} and {}. Use --merge or --exclude to resolve it",
                        self.origins[first.origin], self.origins[unique[1].origin]
                    )));
                }
                Strategy::Notices => {
                    for part in unique.iter().skip(1) {
                        let alias = format!("META-INF/scpk-notices/{:04}/{name}", part.origin);
                        insert(&mut output, alias, *part)?;
                    }
                    first
                }
                Strategy::Concat if unique.len() > 1 => self.text(&name, &unique, false)?,
                Strategy::Services => self.text(&name, &unique, true)?,
                _ => first,
            };
            insert(&mut output, name, chosen)?;
        }
        // At least one source must supply both entries. Explicit first/last
        // rules keep only the chosen source, even when other copies exist.
        for (name, part) in &output {
            let Some((_, base)) = versioned(name) else { continue };
            let Some(other) = output.get(base) else { continue };
            let overrides = identical.get(name).map_or(std::slice::from_ref(&part.origin), Vec::as_slice);
            let bases = identical.get(base).map_or(std::slice::from_ref(&other.origin), Vec::as_slice);
            if !overrides.iter().any(|origin| bases.contains(origin)) {
                return Err(io::Error::other(format!(
                    "multi-release entry {name:?} from {} conflicts with {base:?} from {}. Use --exclude to omit the override",
                    self.origins[part.origin], self.origins[other.origin]
                )));
            }
        }
        if output.keys().any(|name| versioned(name).is_some()) {
            mf.truncate(mf.len() - 2);
            mf.extend_from_slice(b"Multi-Release: true\r\n\r\n");
        }
        write_archive(path, &mf, output, |part| Ok((part.size, part.read(&self.data)?)))
    }

    fn text(&mut self, name: &str, parts: &[Part], services: bool) -> io::Result<Part> {
        let mut merged = tempfile::spooled_tempfile(64 * 1024);
        let mut seen = BTreeSet::new();
        let mut needs_newline = false;
        for part in parts {
            let mut reader = part.read(&self.data)?;
            if services {
                for line in BufReader::new(reader).lines() {
                    let line =
                        line.map_err(|e| io::Error::other(format!("{name} in {}: {e}", self.origins[part.origin])))?;
                    let provider = line.split('#').next().unwrap().trim();
                    if !provider.is_empty() && seen.insert(provider.to_owned()) {
                        writeln!(merged, "{provider}")?;
                    }
                }
            } else if part.size > 0 {
                if needs_newline {
                    merged.write_all(b"\n")?;
                }
                io::copy(&mut reader, &mut merged)?;
                self.data.seek(SeekFrom::Start(part.offset + part.size - 1))?;
                let mut last = [0];
                self.data.read_exact(&mut last)?;
                needs_newline = last[0] != b'\n';
            }
        }
        merged.rewind()?;
        let offset = self.data.seek(SeekFrom::End(0))?;
        let size = io::copy(&mut merged, &mut self.data)?;
        Ok(Part { origin: parts[0].origin, offset, size })
    }
}

fn insert(output: &mut BTreeMap<String, Part>, name: String, part: Part) -> io::Result<()> {
    if output.insert(name.clone(), part).is_some() {
        return Err(io::Error::other(format!("assembly notice path collision at {name:?}")));
    }
    Ok(())
}
