//! Saved changelist preview. No install, source generation or evaluation of historical commands.
use std::collections::{BTreeMap, BTreeSet, HashMap, VecDeque};
use std::path::{Component, Path, PathBuf};

use scpk_model::config::{MODULE_FILE, WORKSPACE_FILE};
use scpk_model::graph::Graph;
use scpk_model::lockfile::{LOCK_FILE, Lockfile};
use scpk_model::workspace::{self, Scope, Variant, Workspace};
use serde::{Deserialize, Serialize};

use crate::{CommandError, project};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Changelist {
    schema_version: u32,
    changes: Vec<Change>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Change {
    before: Option<PathBuf>,
    after: Option<PathBuf>,
    // Only manifests and the lock need before-revision text.
    previous: Option<String>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Affected {
    schema_version: u32,
    ok: bool,
    fallback: BTreeSet<String>,
    targets: BTreeMap<String, Vec<String>>,
}

#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
enum Impact {
    Main,
    Tests,
}
impl Impact {
    fn for_test(test: bool) -> Self {
        if test { Self::Tests } else { Self::Main }
    }
}

#[derive(Default)]
struct Plan {
    roots: BTreeMap<(String, Impact), BTreeSet<String>>,
    fallback: BTreeSet<String>,
    owned: BTreeSet<PathBuf>,
}

impl Plan {
    fn mark(&mut self, id: &str, impact: Impact, reason: String) {
        self.roots.entry((id.into(), impact)).or_default().insert(reason);
    }

    fn files(&mut self, ws: &Workspace, paths: &[PathBuf]) {
        for module in &ws.modules {
            for v in &module.variants {
                for (impact, dirs) in [
                    (Impact::Main, [v.all_sources(), v.all_resources()]),
                    (Impact::Tests, [v.all_test_sources(), v.all_test_resources()]),
                ] {
                    for file in paths {
                        if dirs.iter().flatten().any(|dir| file.starts_with(dir)) {
                            self.owned.insert(file.clone());
                            let kind = if impact == Impact::Tests { "test" } else { "main" };
                            self.mark(&v.id, impact, format!("{kind} input {}", file.display()));
                        }
                    }
                }
                for generator in &v.generators {
                    if generator.depfile.is_some() {
                        self.fallback.insert(format!("{} uses dynamic generator inputs for {}", v.id, generator.name));
                    }
                    match scpk_build::changed_generator_input(&module.dir, &generator.inputs, paths) {
                        Ok(matches) => {
                            for file in matches {
                                self.owned.insert(file.to_owned());
                                self.mark(
                                    &v.id,
                                    Impact::for_test(generator.is_test()),
                                    format!("generator {} reads {}", generator.name, file.display()),
                                );
                            }
                        }
                        Err(error) => {
                            self.fallback.insert(error);
                        }
                    }
                }
            }
        }
    }

    fn definitions(&mut self, old: &Workspace, current: &Workspace, changed: &str) {
        // Catalogs, presets and shared settings are already expanded per consumer. Keep
        // changes to repositories, policies, discovery and other global inputs conservative.
        let mut global = old.config.clone();
        global.catalog.clone_from(&current.config.catalog);
        global.catalogs.clone_from(&current.config.catalogs);
        global.settings.clone_from(&current.config.settings);
        global.presets.clone_from(&current.config.presets);
        global.bundles.clone_from(&current.config.bundles);
        global.boms.clone_from(&current.config.boms);
        if global != current.config {
            self.fallback.insert(format!("Global workspace inputs changed in {changed}"));
        }
        let mut before: HashMap<_, _> = old.variants().map(|v| (&v.id, v)).collect();
        for b in current.variants() {
            match before.remove(&b.id) {
                Some(a) if a == b => {}
                Some(a) => {
                    let impact = Impact::for_test(main_inputs(a) == main_inputs(b));
                    let what = if a.workspace_dependencies != b.workspace_dependencies {
                        let edges = |v: &Variant| {
                            v.workspace_dependencies
                                .iter()
                                .map(|d| {
                                    let kind = if d.test { "workspace:test" } else { d.scope.key() };
                                    format!("{} ({kind})", d.module)
                                })
                                .collect::<Vec<_>>()
                                .join(", ")
                        };
                        format!("workspace edges [{}] → [{}]", edges(a), edges(b))
                    } else if a.dependencies != b.dependencies {
                        "dependency requests".into()
                    } else {
                        "effective settings".into()
                    };
                    self.mark(&b.id, impact, format!("{changed} changed {what}"));
                }
                None => self.mark(&b.id, Impact::Main, format!("{changed} added {}", b.id)),
            }
        }
        for id in before.keys() {
            self.mark(id, Impact::Main, format!("{changed} removed {id}"));
        }
    }

    fn lock(&mut self, ws: &Workspace, previous: Option<&str>) {
        let old = previous.and_then(|s| Lockfile::parse(s).ok());
        let current = Lockfile::read(&ws.root).ok().flatten();
        let (Some(old), Some(current)) = (old, current) else {
            self.fallback.insert("Cannot compare both lockfiles".into());
            return;
        };
        let changed = |key: &str| old.artifacts.get(key) != current.artifacts.get(key);
        if old.boot != current.boot
            || old.jdk != current.jdk
            || old.systems != current.systems
            || current.boot.values().flat_map(|cp| cp.artifact_keys()).any(changed)
        {
            self.fallback.insert("Locked toolchain or systems changed".into());
        }
        for v in ws.variants() {
            let (Some(a), Some(b)) = (old.variants.get(&v.id), current.variants.get(&v.id)) else {
                self.mark(&v.id, Impact::Main, format!("{LOCK_FILE} changed variant membership"));
                continue;
            };
            for (name, impact, left, right) in [
                ("compile", Impact::Main, &a.compile_classpath, &b.compile_classpath),
                ("runtime", Impact::Main, &a.runtime_classpath, &b.runtime_classpath),
                ("test compile", Impact::Tests, &a.test_compile_classpath, &b.test_compile_classpath),
                ("test runtime", Impact::Tests, &a.test_runtime_classpath, &b.test_runtime_classpath),
                ("compiler plugin", Impact::Main, &a.compiler_plugins, &b.compiler_plugins),
            ] {
                if left != right || right.artifact_keys().any(changed) {
                    self.mark(&v.id, impact, format!("{LOCK_FILE} changed {name} classpath"));
                }
            }
        }
    }

    // Traverse the two graphs independently. Combining edges before the walk can invent
    // paths that never existed. A test change travels only through workspace:test edges.
    fn walk(&self, graph: &Graph, label: &str, targets: &mut BTreeMap<String, Vec<String>>) {
        let mut incoming = BTreeMap::<_, Vec<_>>::new();
        for edge in &graph.edges {
            incoming.entry(edge.to.as_str()).or_default().push(edge);
        }
        let mut queue = VecDeque::new();
        for ((id, impact), reasons) in &self.roots {
            queue.push_back((id.as_str(), *impact, reasons.iter().cloned().collect::<Vec<_>>().join(", ")));
        }
        let mut seen = BTreeSet::new();
        while let Some((id, impact, reason)) = queue.pop_front() {
            if !seen.insert((id, impact)) {
                continue;
            }
            if let Some(reasons) = targets.get_mut(id) {
                reasons.push(format!("{label} · {reason}"));
            }
            for edge in incoming.get(id).into_iter().flatten() {
                if impact == Impact::Tests && !edge.target_test {
                    continue;
                }
                let next = Impact::for_test(edge.scope == Scope::Test);
                let kind = if edge.target_test { "workspace:test" } else { edge.scope.key() };
                queue.push_back((&edge.from, next, format!("{id} via {kind} ← {reason}")));
            }
        }
    }
}

fn main_inputs(v: &Variant) -> Variant {
    let mut main = v.clone();
    main.dependencies.retain(|d| d.scope != Scope::Test);
    main.workspace_dependencies.retain(|d| d.scope != Scope::Test);
    main.test_parallelism = None;
    main.test_working_dir = Default::default();
    main.bundle_selections.shift_remove(&Scope::Test);
    main.generators.retain(|g| !g.is_test());
    main.test_sources.clear();
    main.test_resources.clear();
    main
}

/// Compare IDEA's selected before revisions with the saved tree. A missing baseline is
/// explicit, never silently replaced by the most recent (possibly post-edit) IDE import.
pub fn affected(start: &Path, input: &[u8]) -> Result<Affected, CommandError> {
    let request: Changelist =
        serde_json::from_slice(input).map_err(|e| CommandError::usage(format!("invalid changelist: {e}")))?;
    if request.schema_version != 1 || request.changes.is_empty() {
        return Err(CommandError::usage("expected a nonempty schemaVersion 1 changelist"));
    }
    let mut manifests = BTreeMap::new();
    let ws = workspace::load_recording(start, |file, text| {
        manifests.insert(file.to_owned(), text.to_owned());
    })?;
    let graph = Graph::build(&ws)?;
    let mut plan = Plan::default();
    let mut paths = BTreeSet::new();
    let mut modified = BTreeSet::new();
    for change in &request.changes {
        if change.before.is_none() && change.after.is_none() {
            return Err(CommandError::usage("change needs a before or after path"));
        }
        let after = change.after.iter().filter(|path| Some(*path) != change.before.as_ref());
        for file in change.before.iter().chain(after) {
            if file.as_os_str().is_empty() || file.components().any(|c| !matches!(c, Component::Normal(_))) {
                return Err(CommandError::usage("expected relative workspace paths without '..'"));
            }
            paths.insert(file.clone());
            if file == Path::new(LOCK_FILE) {
                plan.owned.insert(file.clone());
                if change.before == change.after {
                    plan.lock(&ws, change.previous.as_deref());
                } else {
                    plan.fallback.insert("Lockfile added, deleted or moved".into());
                }
                continue;
            }
            let loaded = manifests.get_mut(&ws.root.join(file));
            // An unloaded file with a manifest name may be an ordinary test resource.
            // Only a missing old path might represent a module we can no longer discover.
            let removed_manifest =
                change.after.as_ref() != Some(file) && (file.ends_with(MODULE_FILE) || file.ends_with(WORKSPACE_FILE));
            if loaded.is_none() && !removed_manifest {
                continue;
            }
            plan.owned.insert(file.clone());
            match (loaded, &change.previous) {
                (Some(text), Some(previous)) if change.before == change.after => {
                    text.clone_from(previous);
                    modified.insert(file.display().to_string());
                }
                _ => {
                    plan.fallback.insert(format!("Previous graph unavailable for {}", file.display()));
                }
            }
        }
    }
    let paths: Vec<_> = paths.into_iter().collect();
    plan.files(&ws, &paths);
    let mut previous = None;
    if !modified.is_empty() {
        let old =
            workspace::reload_from(&ws, |path| manifests.get(path).cloned().ok_or(std::io::ErrorKind::NotFound.into()));
        if let Ok(old) = old
            && let Ok(edges) = Graph::build(&old)
        {
            plan.definitions(&old, &ws, &modified.into_iter().collect::<Vec<_>>().join(", "));
            plan.files(&old, &paths);
            previous = Some(edges);
        } else {
            plan.fallback.insert("Previous workspace graph could not be reconstructed".into());
        }
    }
    for path in paths {
        if !plan.owned.contains(&path) {
            plan.fallback.insert(format!("No known owner for {}", path.display()));
        }
    }
    let mut observed = HashMap::new();
    let mut targets = ws
        .variants()
        .filter(|v| project::has_test_target(&ws, v, &mut observed))
        .map(|v| (v.id.clone(), Vec::new()))
        .collect::<BTreeMap<_, _>>();
    plan.walk(&graph, "current", &mut targets);
    if let Some(old) = previous {
        plan.walk(&old, "previous", &mut targets);
    }
    if plan.fallback.is_empty() {
        targets.retain(|_, reasons| !reasons.is_empty());
    } else {
        for reasons in targets.values_mut() {
            if reasons.is_empty() {
                reasons.push("Full workspace fallback".into());
            }
        }
    }
    Ok(Affected { schema_version: 1, ok: true, fallback: plan.fallback, targets })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use std::fs;

    fn fixture() -> tempfile::TempDir {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        fs::write(
            root.join(WORKSPACE_FILE),
            "modules: ['*']\ntoolchain:\n  scala: 3.9.0\ninclude:\n  pins.yaml: [catalog, settings.base]\n",
        )
        .unwrap();
        fs::write(root.join("pins.yaml"), "catalog:\n  org:lib: 2.0.0\nsettings:\n  base:\n    release: 17\n").unwrap();
        for (name, yaml) in [
            ("core", "dependencies:\n  org:lib: catalog\nuse:\n  base: [release]\n"),
            ("api", "dependencies:\n  core: workspace:*\n"),
            ("app", "testDependencies:\n  api: workspace:*\n"),
            ("helpers", "testDependencies:\n  core: workspace:test\n"),
            ("downstream", "dependencies:\n  helpers: workspace:*\n"),
            ("other", "scala: 3.9.0\n"),
        ] {
            let module = root.join(name);
            fs::create_dir_all(module.join("src/test/scala")).unwrap();
            fs::write(module.join(MODULE_FILE), yaml).unwrap();
        }
        dir
    }

    fn plan(root: &Path, changes: serde_json::Value) -> Affected {
        affected(root, json!({"schemaVersion": 1, "changes": changes}).to_string().as_bytes()).unwrap()
    }

    fn selected(result: &Affected) -> Vec<&str> {
        assert!(result.fallback.is_empty(), "{:?}", result.fallback);
        result.targets.keys().map(|id| id.split_once('@').unwrap().0).collect()
    }

    #[test]
    fn scopes_moves_and_generator_inputs() {
        let dir = fixture();
        let root = dir.path();
        let tests = plan(root, json!([{"before":"core/src/test/scala/Deleted.scala"}]));
        assert_eq!(selected(&tests), ["core", "helpers"]);
        assert!(tests.targets["helpers@jvm-3"][0].contains("workspace:test"));
        let resource = "core/src/test/resources/fixture/scpk.yaml";
        let resource_edit = plan(root, json!([{"before":resource, "after":resource}]));
        assert_eq!(selected(&resource_edit), ["core", "helpers"]);
        let main = plan(root, json!([{"after":"core/src/main/resources/x"}]));
        assert_eq!(selected(&main), ["api", "app", "core", "helpers"]);
        let moved = plan(root, json!([{"before":"api/src/main/scala/X.scala","after":"other/src/test/scala/X.scala"}]));
        assert_eq!(selected(&moved), ["api", "app", "other"]);
        fs::write(root.join("api").join(MODULE_FILE),
            "generators:\n  code:\n    inputs: ['../schema/**/*.txt', '!../schema/ignored/**']\n    run: ['never-run']\n").unwrap();
        let generated = plan(root, json!([{"before":"schema/old.txt","after":"schema/new.txt"}]));
        assert_eq!(selected(&generated), ["api", "app"]);
        assert!(generated.targets["app@jvm-3"][0].contains("generator code"));
        assert!(!plan(root, json!([{"after":"schema/ignored/a.txt"}])).fallback.is_empty());
        assert!(!root.join(LOCK_FILE).exists());
    }

    #[test]
    fn test_settings_and_locked_classpaths_stay_in_scope() {
        use scpk_model::lockfile::{Classpath, ClasspathEntry, LOCKFILE_VERSION};
        let dir = fixture();
        let root = dir.path();
        let core = fs::read_to_string(root.join("core").join(MODULE_FILE)).unwrap();
        let settings = plan(
            root,
            json!([{"before":"core/scpk.yaml","after":"core/scpk.yaml",
            "previous": format!("{core}testWorkingDir: workspace\n")}]),
        );
        assert_eq!(selected(&settings), ["core", "helpers"]);

        let ws = workspace::load(root).unwrap();
        let mut lock = Lockfile { lockfile_version: LOCKFILE_VERSION, ..Default::default() };
        for v in ws.variants() {
            lock.variants.insert(v.id.clone(), Default::default());
        }
        let changes = json!([{"before":LOCK_FILE,"after":LOCK_FILE,"previous":lock.to_yaml()}]);
        let cp = Classpath::plain([ClasspathEntry::Artifact("org:lib:2.0.0".into())]);
        lock.variants.get_mut("core@jvm-3").unwrap().test_runtime_classpath = cp.clone();
        lock.write(root).unwrap();
        assert_eq!(selected(&plan(root, changes.clone())), ["core", "helpers"]);
        lock.variants.get_mut("core@jvm-3").unwrap().compiler_plugins = cp;
        lock.write(root).unwrap();
        assert_eq!(selected(&plan(root, changes)), ["api", "app", "core", "helpers"]);
    }

    #[test]
    fn shared_inputs_and_both_graphs() {
        let dir = fixture();
        let root = dir.path();
        let pins = fs::read_to_string(root.join("pins.yaml")).unwrap();
        for previous in [pins.replace("2.0.0", "1.0.0"), pins.replace("17", "11")] {
            let shared = plan(root, json!([{"before":"pins.yaml","after":"pins.yaml","previous":previous}]));
            assert_eq!(selected(&shared), ["api", "app", "core", "helpers"]);
        }
        let changed = plan(
            root,
            json!([{"before":"api/scpk.yaml","after":"api/scpk.yaml",
            "previous":"testDependencies:\n  other: workspace:test\n"}, {"after":"other/src/main/scala/X.scala"}]),
        );
        assert_eq!(selected(&changed), ["api", "app", "other"]);
        let reasons = &changed.targets["api@jvm-3"];
        assert!(reasons.iter().any(|s| s.contains("previous") && s.contains("workspace:test")), "{reasons:?}");
        assert!(reasons.iter().any(|s| s.contains("current") && s.contains("workspace edges")));
        let removed = plan(root, json!([{"before":"gone/scpk.yaml","previous":"scala: none"}]));
        assert_eq!(removed.targets.len(), 6);
        assert!(!removed.fallback.is_empty());
        assert!(!plan(root, json!([{"before":"pins.yaml","after":"pins.yaml"}])).fallback.is_empty());
        assert!(
            !plan(root, json!([{"before":"api/scpk.yaml","after":"api/scpk.yaml","previous":"["}])).fallback.is_empty()
        );
        assert!(affected(root, br#"{"schemaVersion":1,"changes":[{"after":"../bad"}]}"#).is_err());
    }
}
