//! Regenerate the JVM runtime lock from the helper roots, using the normal universal resolver.
use scpk_model::{
    graph::Graph,
    lockfile::{Lockfile, RuntimeLock},
    workspace,
};
use scpk_resolve::install::{self, InstallOptions};
use std::{fs, path::Path};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let dir = tempfile::tempdir()?;
    let systems = scpk_model::system::known_names();
    fs::write(dir.path().join("scpk.yaml"), format!("name: helpers\nscala: none\nlock:\n  systems: [{systems}]\n"))?;
    let ws = workspace::load(dir.path())?;
    let graph = Graph::build(&ws)?;
    let specs = scpk_jvm::worker::boot_specs();
    let opts = InstallOptions { boot_specs: specs.clone(), ..Default::default() };
    install::install(&ws, &graph, scpk_jvm::jdk::host(), opts)?;
    let mut lock = Lockfile::read(dir.path())?.ok_or("missing helper lock")?;
    lock.variants.clear();
    lock.boot.retain(|name, _| specs.iter().any(|s| s.name == *name));
    lock.prune();
    if lock.boot.len() != specs.len() || lock.has_system_specific_entries() {
        return Err("expected one platform-independent classpath per helper".into());
    }
    let boot =
        lock.boot.iter().map(|(name, cp)| (name.clone(), cp.artifact_keys().map(str::to_owned).collect())).collect();
    let runtime = RuntimeLock { boot, artifacts: lock.artifacts };
    let path = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../worker/deps/helpers.lock.json");
    fs::write(path, format!("{}\n", serde_json::to_string_pretty(&runtime)?))?;
    Ok(())
}
