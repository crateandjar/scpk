//! A ready API can unblock scalac, but only successful terminal results
//! unblock publication, generators and bytecode readers.

use super::*;
use scpk_jvm::rpc::compile::EarlyOutput;
use scpk_model::platform::Platform;
use std::sync::{Condvar, Mutex};

struct Pipeline {
    dir: tempfile::TempDir,
    readers: BTreeSet<Node>,
    producers: BTreeSet<Node>,
}

impl Pipeline {
    fn new(tc: &Toolchain, deps: &BTreeMap<Node, Vec<Node>>, slots: usize, setting: Option<&str>) -> Option<Self> {
        if slots < 2 || setting == Some("0") {
            return None;
        }
        // Start conservatively with one tested compiler/bridge pair. Main
        // generators can still change the source composition after this scan.
        let readers: BTreeSet<_> = deps
            .keys()
            .filter(|n| {
                let Node::Compile { variant, test: false } = n else { return false };
                let v = tc.ws.variant(variant).expect("scheduled variant");
                v.platform == Platform::Jvm
                    && v.scala.as_ref().is_some_and(|s| s.full == "3.9.0")
                    && !v.generators.iter().any(|g| !g.is_test())
                    && v.compiler_plugins.is_empty()
                    && !v.scalac_options.iter().any(|o| o.starts_with("-Xplugin") || o.starts_with("-Ypickle"))
                    && source_files(&tc.ws.root, &v.all_sources()).is_ok_and(|s| scala_only(&s))
            })
            .cloned()
            .collect();
        let producers: BTreeSet<_> =
            readers.iter().flat_map(|n| &deps[n]).filter(|u| readers.contains(*u)).cloned().collect();
        if producers.is_empty() {
            return None;
        }
        let dir = staging_directory(&tc.ws.root.join(OutLayout::SCPK_DIR)).ok()?;
        Some(Self { dir, readers, producers })
    }

    fn output(&self, node: &Node) -> EarlyOutput {
        let Node::Compile { variant, .. } = node else { unreachable!() };
        let dir = self.dir.path();
        EarlyOutput { jar: dir.join(format!("{variant}.jar")), analysis_file: dir.join(format!("{variant}.zip")) }
    }

    fn configure(&self, plan: &mut Plan, inputs: &[Node]) -> Result<Option<EarlyOutput>, CompileError> {
        if plan.rebuild.is_none() || plan.sources_empty {
            return Ok(None);
        }
        let params = &mut plan.params;
        let CompileMode::Scala { early_output, pending_analysis_file, .. } = &mut params.mode else { return Ok(None) };
        if !scala_only(&params.sources) {
            if !inputs.is_empty() {
                return Err(CompileError::Setup(format!("{} sources changed during compilation", params.target)));
            }
            return Ok(None);
        }
        if self.producers.contains(&plan.node) {
            *early_output = Some(self.output(&plan.node));
        }
        if early_output.is_some() || !inputs.is_empty() {
            params.root_paths.insert("PIPE".into(), self.dir.path().to_owned());
        }
        if !inputs.is_empty() {
            let Node::Compile { variant, .. } = &plan.node else { unreachable!() };
            *pending_analysis_file = Some(self.dir.path().join(format!("{variant}.pending.zip")));
        }
        // Keep the ordinary classpath and fingerprints through planning. Only
        // rewrite worker inputs, including every unfinished transitive entry.
        for input in inputs {
            let Node::Compile { variant, .. } = input else { unreachable!() };
            let classes = VariantOut::new(&plan.ws_root, variant).classes();
            let output = self.output(input);
            for entry in params.classpath.iter_mut().filter(|p| **p == classes) {
                *entry = output.jar.clone();
            }
            for up in params.upstream_analyses.iter_mut().filter(|u| u.classes_dir == classes) {
                up.classes_dir = output.jar.clone();
                up.analysis_file = output.analysis_file.clone();
            }
        }
        Ok(early_output.clone())
    }
}

/// The workspace lock excludes other builds. TempDir normally removes the
/// snapshots on drop. Reclaim only our marked directories after a hard kill.
fn staging_directory(parent: &Path) -> io::Result<tempfile::TempDir> {
    const PREFIX: &str = "pipeline-";
    const MARKER: &str = ".scpk-early-output";
    for entry in fs::read_dir(parent)?.flatten() {
        if entry.file_name().to_string_lossy().starts_with(PREFIX)
            && entry.file_type().is_ok_and(|t| t.is_dir())
            && entry.path().join(MARKER).symlink_metadata().is_ok_and(|m| m.is_file())
        {
            let _ = fs::remove_dir_all(entry.path());
        }
    }
    let dir = tempfile::Builder::new().prefix(PREFIX).tempdir_in(parent)?;
    File::create_new(dir.path().join(MARKER))?;
    Ok(dir)
}

fn scala_only(sources: &[PathBuf]) -> bool {
    !sources.is_empty() && sources.iter().all(|p| p.extension().is_some_and(|e| e == "scala"))
}

#[derive(Default)]
struct State {
    queue: Vec<Node>,
    early: BTreeMap<Node, String>,
    pending: BTreeMap<Node, Completed>,
    done: BTreeMap<Node, Option<String>>,
    error: Option<CompileError>,
}

impl State {
    fn runnable(&self, node: &Node, deps: &[Node], pipeline: Option<&Pipeline>) -> bool {
        let can_start = !self.pending.contains_key(node) && pipeline.is_some_and(|p| p.readers.contains(node));
        deps.iter().all(|u| self.done.contains_key(u) || (can_start && self.early.contains_key(u)))
    }
}

enum Outcome {
    Done(Option<String>),
    Pending(Box<Completed>),
}

pub(super) fn run(
    tc: &Toolchain,
    graph: &Graph,
    worker: &WorkerHandle,
    tools: &str,
    deps: &BTreeMap<Node, Vec<Node>>,
    order: Vec<Node>,
    parallelism: usize,
) -> Result<bool, CompileError> {
    let pipeline = Pipeline::new(tc, deps, parallelism, std::env::var("SCPK_PIPELINING").ok().as_deref());
    let state = Arc::new(Mutex::new(State { queue: order.into_iter().rev().collect(), ..State::default() }));
    let changed = Arc::new(Condvar::new());
    std::thread::scope(|s| {
        for _ in 0..parallelism {
            s.spawn(|| {
                loop {
                    let mut st = scpk_fs::lock(&state);
                    let node = loop {
                        if st.queue.is_empty() {
                            return;
                        }
                        if let Some(pos) = st.queue.iter().rposition(|n| st.runnable(n, &deps[n], pipeline.as_ref())) {
                            break st.queue.remove(pos);
                        }
                        st = changed.wait(st).unwrap_or_else(std::sync::PoisonError::into_inner);
                    };
                    let mut failed = Vec::new();
                    let mut ups = Vec::new();
                    let mut inputs = Vec::new();
                    for u in &deps[&node] {
                        match st.done.get(u) {
                            Some(None) => failed.push(TaskReason::UpstreamFailed { task: u.task() }),
                            Some(Some(fp)) if matches!(u, Node::Compile { .. }) => ups.push((u.task(), fp.clone())),
                            Some(Some(_)) => (),
                            None => {
                                inputs.push(u.clone());
                                ups.push((u.task(), st.early[u].clone()));
                            }
                        }
                    }
                    let pending = st.pending.remove(&node);
                    drop(st);
                    let build = || -> Result<Outcome, CompileError> {
                        if let Some(completed) = pending {
                            return finish(completed, worker, failed).map(Outcome::Done);
                        }
                        if !failed.is_empty() || worker.cancellation().load(Ordering::SeqCst) {
                            worker.reporter.emit(Event::TaskEnd {
                                task: node.task(),
                                status: TaskStatus::Skipped,
                                duration_ms: 0,
                                message: None,
                                compiled_sources: None,
                                reasons: failed,
                            });
                            return Ok(Outcome::Done(None));
                        }
                        if let Node::Gen(key) = &node {
                            let ok = generators::run_generator(
                                tc,
                                graph,
                                key,
                                &worker.reporter,
                                Some(worker.cancellation()),
                            )?;
                            return Ok(Outcome::Done(ok.then(|| "gen".to_string())));
                        }
                        let mut plan = plan(tc, &node, &ups, tools)?;
                        let output = match &pipeline {
                            Some(p) => p.configure(&mut plan, &inputs)?,
                            None => None,
                        };
                        let ready = output.map(|output| {
                            let (state, changed) = (state.clone(), changed.clone());
                            let (node, fp) = (node.clone(), plan.fingerprint.clone());
                            Arc::new(move || {
                                if output.jar.is_file() && output.analysis_file.is_file() {
                                    let mut st = scpk_fs::lock(&state);
                                    if !st.done.contains_key(&node) {
                                        st.early.insert(node.clone(), fp.clone());
                                        changed.notify_all();
                                    }
                                }
                            }) as Arc<dyn Fn() + Send + Sync>
                        });
                        let completed = compile_plan(plan, worker, ready)?;
                        if inputs.is_empty() {
                            finish(completed, worker, vec![]).map(Outcome::Done)
                        } else {
                            Ok(Outcome::Pending(Box::new(completed)))
                        }
                    };
                    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(build)).unwrap_or_else(|_| {
                        Err(CompileError::Setup(format!("internal error while building {}", node.task())))
                    });
                    let mut st = scpk_fs::lock(&state);
                    match result {
                        Ok(Outcome::Pending(completed)) => {
                            st.pending.insert(node.clone(), *completed);
                            st.queue.push(node);
                        }
                        Ok(Outcome::Done(fp)) => {
                            st.early.remove(&node);
                            st.done.insert(node, fp);
                        }
                        Err(e) => {
                            st.early.remove(&node);
                            st.error.get_or_insert(e);
                            st.done.insert(node, None);
                        }
                    }
                    changed.notify_all();
                }
            });
        }
    });
    let mut st = scpk_fs::lock(&state);
    match st.error.take() {
        Some(e) => Err(e),
        None => Ok(st.done.values().all(Option::is_some)),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_reclaim_staging_directories_marked_by_scpk() {
        let parent = tempfile::tempdir().unwrap();
        let foreign = parent.path().join("pipeline-other");
        fs::create_dir(&foreign).unwrap();
        let abandoned = staging_directory(parent.path()).unwrap().keep();
        let next = staging_directory(parent.path()).unwrap();
        assert!(foreign.is_dir() && next.path().is_dir() && !abandoned.exists());
    }

    #[test]
    fn only_compatible_main_edges_can_start_with_early_inputs() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        fs::create_dir(root.join(".scpk")).unwrap();
        fs::write(root.join("scpk-workspace.yaml"), "modules: [base, app, old, mixed]\n").unwrap();
        for name in ["base", "app", "old", "mixed"] {
            let version = if name == "old" { "3.3.9" } else { "3.9.0" };
            let module = root.join(name);
            let src = module.join("src/main/scala");
            fs::create_dir_all(&src).unwrap();
            fs::write(module.join("scpk.yaml"), format!("scala: {version}\n")).unwrap();
            fs::write(src.join("A.scala"), "object A").unwrap();
            if name == "mixed" {
                fs::write(src.join("B.java"), "class B {}").unwrap();
            }
        }
        let ws = scpk_model::workspace::load(root).unwrap();
        let lock = scpk_model::lockfile::Lockfile::default().project("linux-x86_64").unwrap();
        let tc = Toolchain::with_cache(&ws, &lock, root).unwrap();
        let base = Node::main("base@jvm-3");
        let app = Node::main("app@jvm-3");
        let tests = Node::Compile { variant: "app@jvm-3".into(), test: true };
        let deps = BTreeMap::from([
            (base.clone(), vec![]),
            (app.clone(), vec![base.clone()]),
            (Node::main("old@jvm-3"), vec![base.clone()]),
            (tests, vec![base.clone()]),
            (Node::main("mixed@jvm-3"), vec![base.clone()]),
        ]);
        assert!(Pipeline::new(&tc, &deps, 1, None).is_none());
        assert!(Pipeline::new(&tc, &deps, 2, Some("0")).is_none());
        let pipeline = Pipeline::new(&tc, &deps, 2, None).unwrap();
        let mut state = State::default();
        assert!(!state.runnable(&app, &deps[&app], Some(&pipeline)));
        state.early.insert(base.clone(), "fp".into());
        for (node, inputs) in &deps {
            if node != &base {
                assert_eq!(state.runnable(node, inputs, Some(&pipeline)), node == &app);
            }
        }
        state.done.insert(base, Some("fp".into()));
        assert!(deps.iter().all(|(node, inputs)| state.runnable(node, inputs, None)));
    }
}
