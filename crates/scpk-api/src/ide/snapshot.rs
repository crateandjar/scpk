//! One saved target, including workspace-wide pins not exposed by `config`.
//! Share a single manifest expansion with the offline dependency inventory.
use std::collections::{BTreeMap, BTreeSet};
use std::path::{Path, PathBuf};

use scpk_fs::fs_util::without_verbatim_prefix;
use scpk_model::graph::Graph;
use scpk_model::workspace;
use serde::Serialize;
use serde_json::Value;

use crate::{CommandError, deps};

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Snapshot {
    schema_version: u32,
    ok: bool,
    root: PathBuf,
    variant: String,
    target: Option<Target>,
}

#[derive(Serialize)]
struct Target {
    settings: Value,
    overrides: BTreeMap<String, String>,
    inventory: deps::Inventory,
}

pub fn snapshot(start: &Path, variant: &str, filters: &[String]) -> Result<Snapshot, CommandError> {
    let (root, _) = workspace::find_root(start)?;
    if start.canonicalize().map_err(|e| CommandError::new(e.to_string()))? != root {
        return Err(CommandError::usage("read the snapshot from the workspace root"));
    }
    let ws = workspace::load(&root)?;
    if ws.root != root {
        return Err(CommandError::usage("workspace root changed while reading the snapshot"));
    }
    let graph = Graph::build(&ws)?;
    let target = if let Some(v) = ws.variant(variant) {
        if !filters.is_empty() {
            crate::query::select_single_variant(&ws, &graph, Some(variant.to_owned()), filters, start, "inspect")?;
        }
        // Match the settings shown in IDEA. Do not emit process environment, JVM
        // arguments or generator commands from either checkout.
        let mut settings = serde_json::to_value(v).map_err(|e| CommandError::new(e.to_string()))?;
        settings.as_object_mut().expect("variant is an object").retain(|key, _| {
            matches!(
                key.as_str(),
                "id" | "module"
                    | "platform"
                    | "scala"
                    | "release"
                    | "mainClass"
                    | "scalacOptions"
                    | "javacOptions"
                    | "testWorkingDir"
                    | "testParallelism"
                    | "sources"
                    | "resources"
                    | "testSources"
                    | "testResources"
                    | "outDir"
                    | "versionScheme"
                    | "settingSources"
            )
        });
        let overrides = ws.config.overrides.iter().map(|(k, v)| (k.clone(), v.to_string())).collect();
        let inventory = deps::inventory_for(ws, &graph, &BTreeSet::from([variant.to_owned()]), false)?;
        Some(Target { settings, overrides, inventory })
    } else {
        None
    };
    Ok(Snapshot {
        schema_version: 1,
        ok: true,
        root: without_verbatim_prefix(root),
        variant: variant.to_owned(),
        target,
    })
}
