//! Stable identities shared by dependency edits and resolution diagnostics.
use super::{DeclarationOwner, Dependency, Variant, VersionSource, Workspace};
use crate::coord::Coord;
use crate::diag::slash_path;
use std::path::PathBuf;

pub fn catalog_key(name: &str) -> String {
    if name == "default" { "catalog".into() } else { format!("catalogs.{name}") }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub enum VersionOwner {
    Module,
    Workspace,
    Catalog,
}

#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord)]
pub struct VersionTarget {
    pub file: PathBuf,
    pub path: Vec<String>,
    pub source: String,
    pub owner: VersionOwner,
}

impl VersionTarget {
    // A version bump (or a formatting edit) must not change the identity.
    // Encode the tuple structurally so delimiters in keys and paths cannot alias.
    pub fn id(&self, coord: &Coord) -> String {
        let key =
            serde_json::to_vec(&(slash_path(&self.file), &self.path, coord.to_string())).expect("strings serialize");
        format!("dep1-{}", scpk_fs::fs_util::sha256_hex(&key))
    }

    pub fn of(ws: &Workspace, v: &Variant, dep: &Dependency) -> Self {
        if let Some(VersionSource::Catalog { name, .. }) = dep.source.last() {
            let (path, source) = if name == "default" {
                (vec!["catalog".into()], "catalog".into())
            } else {
                (vec!["catalogs".into(), name.clone()], format!("catalog:{name}"))
            };
            return Self {
                file: ws.setting_file(&catalog_key(name)).into(),
                path,
                source,
                owner: VersionOwner::Catalog,
            };
        }
        let decl = &dep.declaration;
        let source = match &decl.owner {
            DeclarationOwner::Module => v.module.clone(),
            DeclarationOwner::Preset(name) => format!("presets.{name}"),
            DeclarationOwner::Workspace => "workspace.boms".into(),
            DeclarationOwner::Bundle { name, .. } => format!("bundles.{name}"),
        };
        Self {
            file: decl.file.clone(),
            path: decl.path().into_iter().map(str::to_owned).collect(),
            source,
            owner: if decl.owner == DeclarationOwner::Module { VersionOwner::Module } else { VersionOwner::Workspace },
        }
    }
}
