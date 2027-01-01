//! Dependency scopes shared by manifests and locked classpaths.

use serde::Serialize;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord, Serialize, schemars::JsonSchema)]
#[serde(rename_all = "camelCase")]
pub enum Scope {
    Compile,
    Provided,
    Runtime,
    Test,
}

impl Scope {
    /// The manifest key listing dependencies of this scope.
    pub fn key(self) -> &'static str {
        match self {
            Scope::Compile => "dependencies",
            Scope::Provided => "providedDependencies",
            Scope::Runtime => "runtimeDependencies",
            Scope::Test => "testDependencies",
        }
    }
}
