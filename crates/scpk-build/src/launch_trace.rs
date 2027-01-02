//! Private IDE side-channel. Neither the run log nor the CLI summary should contain local
//! classpaths. Observe the exact entries supplied to the JVM, including test runner bootstrap.
use std::path::PathBuf;
use std::sync::Arc;

use scpk_fs::fs_util::{sha256_file, without_verbatim_prefix};
use scpk_model::lockfile::{ClasspathKind, LOCK_FILE};
use serde::Serialize;

use crate::toolchain::Toolchain;

pub type Observer = Arc<dyn Fn(&Trace) + Send + Sync>;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Trace {
    t: &'static str,
    root: PathBuf,
    lock_digest: Option<String>,
    variant: String,
    system: String,
    scope: &'static str,
    entries: Vec<Entry>,
}

#[derive(Serialize)]
struct Entry {
    path: PathBuf,
    key: Option<String>,
    sha256: Option<String>,
}

pub(crate) fn record(tc: &Toolchain, variant: &str, paths: &[PathBuf], test: bool, observe: &Observer) {
    let (kind, scope) =
        if test { (ClasspathKind::TestRuntime, "test-runtime") } else { (ClasspathKind::Runtime, "runtime") };
    let Ok(locked) = tc.classpath(variant, kind) else { return };
    // The launcher prepends outputs, resources and (for tests) its own bootstrap. Match
    // locked JARs from the tail so a bootstrap duplicate is never attributed to a pin.
    let mut artifacts = locked.into_iter().rev().filter_map(|(key, path)| Some((key?, path))).peekable();
    let mut entries = Vec::with_capacity(paths.len());
    for path in paths.iter().rev() {
        let key = artifacts.next_if(|(_, p)| p == path).map(|(k, _)| k);
        let sha256 = key.as_ref().and_then(|k| tc.lock.artifact(k)).map(|a| a.sha256.clone());
        entries.push(Entry { path: without_verbatim_prefix(path.clone()), key, sha256 });
    }
    if artifacts.next().is_some() {
        return;
    }
    entries.reverse();
    observe(&Trace {
        t: "jvm.classpath",
        root: without_verbatim_prefix(tc.ws.root.clone()),
        lock_digest: sha256_file(&tc.ws.root.join(LOCK_FILE)).ok(),
        variant: variant.into(),
        system: tc.lock.system().into(),
        scope,
        entries,
    });
}
