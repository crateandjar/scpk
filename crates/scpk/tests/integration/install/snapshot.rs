//! Exercise the directory contract with a private Coursier root and a local Maven origin.
use super::*;

const HELLO: &[u8] = b"hello jar";

fn workspace(root: &Path, server: &Server, extra: bool) {
    let repositories = format!("repositories:\n  - {{id: local, url: '{}'}}\n", server.url("/maven"));
    let extra = if extra { "  com.example:extra: '1.0'\n" } else { "" };
    java_workspace(root, &repositories, &format!("dependencies:\n  com.example:hello: '1.0'\n{extra}"));
}

fn run(root: &Path, cache: &Path, args: &[&str]) -> Value {
    let out = scpk_no_boot(root, cache).args(["cache", "--json"]).args(args).assert().success();
    serde_json::from_slice(&out.get_output().stdout).unwrap()
}

#[test]
fn snapshots_reject_module_filters_before_loading_the_workspace() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let cache = root.join("cache");
    for cmd in [&["plan"][..], &["export", "--to", "snapshot"], &["restore", "--from", "snapshot"]] {
        let out = scpk_no_boot(root, &cache).args(["-F", "lib", "cache", "--json"]).args(cmd).assert().code(2);
        let doc: Value = serde_json::from_slice(&out.get_output().stdout).unwrap();
        let message = support::error_message(&doc, "usage");
        assert!(message.contains("--filter") && message.contains(&format!("scpk cache {}", cmd[0])));
    }
    assert!(!cache.exists() && !root.join("snapshot").exists());
}

#[test]
fn cold_exact_and_fallback_keep_only_the_current_selection() {
    let mut files = hello_repo_files(HELLO);
    for (path, data) in hello_repo_files(b"extra jar") {
        let path = path.replace("hello", "extra");
        let data = String::from_utf8(data).unwrap().replace("hello", "extra");
        files.insert(path, data.into_bytes());
    }
    let server = Server::maven(files, None);
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let cache = root.join("cache");
    let fresh = root.join("empty");
    let snapshot = root.join("snapshot");
    let export = ["export", "--to", "snapshot"];
    let restore = ["restore", "--from", "snapshot"];
    workspace(root, &server, true);
    json_install_no_boot(root, &cache, &[]);
    let plan = run(root, &fresh, &["plan"]);
    assert_eq!(plan, run(root, &cache, &["plan"]));
    assert_eq!(plan["files"], 2);
    assert_eq!(plan["bytes"], 18);
    assert_eq!(run(root, &fresh, &restore)["missing"], 2);
    assert!(!fresh.exists() && !snapshot.exists());
    scpk_no_boot(root, &cache).args(["cache", "export", "--to"]).arg(cache.join("nested")).assert().failure();
    assert!(!cache.join("nested").exists());
    let other = tempfile::tempdir().unwrap();
    workspace(other.path(), &server, true);
    fs::copy(root.join("scpk-lock.yaml"), other.path().join("scpk-lock.yaml")).unwrap();
    assert_eq!(plan, run(other.path(), &fresh, &["plan"]));
    fs::write(cache.join("unrelated.jar"), b"keep").unwrap();
    assert_eq!(run(root, &cache, &export), plan);
    assert_eq!(walk(&snapshot).len(), 2);
    // Re-export can reuse the verified payloads even with an empty Coursier cache.
    assert_eq!(run(root, &fresh, &export), plan);
    assert!(!fresh.exists());
    scpk_no_boot(root, &snapshot.join("nested")).arg("cache").args(restore).assert().failure();
    assert!(!snapshot.join("nested").exists());
    assert_eq!(run(root, &fresh, &restore), plan);
    assert_eq!(run(root, &fresh, &restore)["present"], 2);
    json_install_no_boot(root, &fresh, &["--frozen", "--verify"]);
    assert_eq!(server.count(HELLO_JAR_PATH), 1);
    workspace(root, &server, false);
    json_install_no_boot(root, &cache, &[]);
    let fallback = root.join("fallback");
    let selected = run(root, &fallback, &restore);
    assert_ne!(plan["fingerprint"], selected["fingerprint"]);
    assert_eq!(selected["files"], 1);
    assert_eq!(selected["bytes"], HELLO.len());
    assert_eq!(walk(&fallback).len(), 1);
    let abandoned = snapshot.join(".scpk-snapshot-0123456789abcdef.part");
    fs::write(&abandoned, b"partial").unwrap();
    assert_eq!(run(root, &cache, &export), selected);
    assert!(!abandoned.exists());
    let entries = walk(&snapshot);
    assert_eq!(entries.len(), 1);
    assert_eq!(fs::read(&entries[0]).unwrap(), HELLO);
    assert!(walk(&cache).iter().any(|p| p.ends_with("extra-1.0.jar")));
    assert_eq!(fs::read(cache.join("unrelated.jar")).unwrap(), b"keep");
}

#[test]
fn snapshot_identity_and_verification_ignore_digest_case() {
    let server = Server::maven(hello_repo_files(HELLO), None);
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let cache = root.join("cache");
    let fresh = root.join("fresh");
    let export = ["export", "--to", "snapshot"];
    let restore = ["restore", "--from", "snapshot"];
    workspace(root, &server, false);
    json_install_no_boot(root, &cache, &[]);
    let plan = run(root, &cache, &["plan"]);
    let mut edited = lock(root);
    let digest = &mut edited["artifacts"]["com.example:hello:1.0"]["sha256"];
    *digest = digest.as_str().unwrap().to_ascii_uppercase().into();
    fs::write(root.join("scpk-lock.yaml"), serde_yaml_ng::to_string(&edited).unwrap()).unwrap();
    assert_eq!(run(root, &cache, &export), plan);
    assert_eq!(run(root, &fresh, &export), plan);
    assert_eq!(run(root, &fresh, &restore), plan);
    assert_eq!(run(root, &fresh, &restore)["present"], 1);
}

#[test]
fn snapshots_follow_the_target_projection_and_frozen_checks() {
    let server = Server::maven(hello_repo_files(HELLO), None);
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let cache = root.join("cache");
    workspace(root, &server, false);
    scpk_no_boot(root, &cache).args(["cache", "plan"]).assert().failure();
    let path = root.join("scpk-lock.yaml");
    assert!(!path.exists());
    json_install_no_boot(root, &cache, &[]);
    let mut edited = lock(root);
    for list in ["compileClasspath", "runtimeClasspath", "testCompileClasspath", "testRuntimeClasspath"] {
        edited["variants"]["lib@jvm"][list] =
            serde_json::json!([{"artifact":"com.example:hello:1.0", "systems":["linux-x86_64"]}]);
    }
    fs::write(&path, serde_yaml_ng::to_string(&edited).unwrap()).unwrap();
    let before = fs::read(&path).unwrap();
    let linux = run(root, &cache, &["plan", "--system", "linux-x86_64"]);
    let mac = run(root, &cache, &["plan", "--system", "macos-aarch64"]);
    assert_eq!(linux["files"], 1);
    assert_eq!(mac["files"], 0);
    assert_ne!(linux["fingerprint"], mac["fingerprint"]);
    let snapshot = root.join("snapshot");
    let dir = snapshot.to_str().unwrap();
    scpk_no_boot(root, &root.join("empty"))
        .args(["cache", "export", "--to", dir, "--system", "linux-x86_64"])
        .assert()
        .failure()
        .stderr(predicates::str::contains("scpk install --frozen --verify --system linux-x86_64"));
    run(root, &cache, &["export", "--to", dir, "--system", "linux-x86_64"]);
    let fresh = root.join("fresh");
    assert_eq!(run(root, &fresh, &["restore", "--from", dir, "--system", "macos-aarch64"]), mac);
    assert!(!fresh.exists());
    scpk_no_boot(root, &cache).args(["cache", "plan", "--system", "unknown"]).assert().code(2);
    workspace(root, &server, true);
    for cmd in [&["plan"][..], &["export", "--to", dir], &["restore", "--from", dir]] {
        let result = scpk_no_boot(root, &fresh).args(["cache", "--json"]).args(cmd).assert().code(1);
        let doc: Value = serde_json::from_slice(&result.get_output().stdout).unwrap();
        assert!(support::error_message(&doc, "command").contains("out of date"));
    }
    assert!(!fresh.exists());
    assert_eq!(fs::read(&path).unwrap(), before);
    assert_eq!(walk(&snapshot).len(), 1);
}

#[test]
fn corrupt_payloads_are_misses_and_export_requires_verified_files() {
    let server = Server::maven(hello_repo_files(HELLO), None);
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let cache = root.join("cache");
    let snapshot = root.join("snapshot");
    let export = ["export", "--to", "snapshot"];
    let restore = ["restore", "--from", "snapshot"];
    workspace(root, &server, false);
    json_install_no_boot(root, &cache, &[]);
    run(root, &cache, &export);
    let payload = walk(&snapshot).pop().unwrap();
    let fresh = root.join("fresh");
    fs::write(&payload, b"wrong jar").unwrap();
    assert_eq!(run(root, &fresh, &restore)["invalid"], 1);
    assert!(walk(&fresh).is_empty());
    assert_eq!(server.count(HELLO_JAR_PATH), 1);
    json_install_no_boot(root, &fresh, &["--frozen"]);
    assert_eq!(server.count(HELLO_JAR_PATH), 2);
    let jar = walk(&fresh).into_iter().find(|f| f.ends_with("hello-1.0.jar")).unwrap();
    fs::write(&jar, b"wrong jar").unwrap();
    scpk_no_boot(root, &fresh).arg("cache").args(export).assert().failure();
    run(root, &cache, &export);
    assert_eq!(run(root, &fresh, &restore)["files"], 1);
    assert_eq!(fs::read(jar).unwrap(), HELLO);
    fs::write(&payload, b"short").unwrap();
    assert_eq!(run(root, &cache, &restore)["invalid"], 1);
    fs::remove_file(&payload).unwrap();
    assert_eq!(run(root, &cache, &restore)["missing"], 1);
    fs::write(snapshot.join("mine"), b"keep").unwrap();
    scpk_no_boot(root, &cache).arg("cache").args(export).assert().failure();
    assert_eq!(fs::read(snapshot.join("mine")).unwrap(), b"keep");
    scpk_no_boot(root, &cache).args(["cache", "export", "--to"]).arg(&cache).assert().failure();
}

#[cfg(unix)]
#[test]
fn snapshot_links_cannot_redirect_cache_writes() {
    use std::os::unix::fs::symlink;
    let server = Server::maven(hello_repo_files(HELLO), None);
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let cache = root.join("cache");
    let snapshot = root.join("snapshot");
    let fresh = root.join("fresh");
    workspace(root, &server, false);
    json_install_no_boot(root, &cache, &[]);
    run(root, &cache, &["export", "--to", snapshot.to_str().unwrap()]);
    let payload = walk(&snapshot).pop().unwrap();
    let restore = ["restore", "--from", "snapshot"];
    let outside = root.join("outside");
    fs::rename(&payload, &outside).unwrap();
    symlink(&outside, &payload).unwrap();
    assert_eq!(run(root, &fresh, &restore)["invalid"], 1);
    assert!(!fresh.exists());
    fs::rename(&outside, &payload).unwrap();
    symlink(&snapshot, &outside).unwrap();
    scpk_no_boot(root, &fresh).args(["cache", "restore", "--from"]).arg(&outside).assert().failure();
    fs::create_dir(&fresh).unwrap();
    symlink(&snapshot, fresh.join("http")).unwrap();
    scpk_no_boot(root, &fresh).arg("cache").args(restore).assert().failure();
    assert_eq!(walk(&snapshot), [payload]);
}

#[test]
fn snapshot_includes_workspace_compiler_boot_dependencies() {
    use scpk_model::lockfile::Lockfile;
    let ws = copy_fixture("deps");
    let cache = shared_cache();
    json_install(ws.path(), &cache, &[]);
    let lock = Lockfile::read(ws.path()).unwrap().unwrap();
    let compiler = lock.artifacts.keys().find(|k| k.starts_with("org.scala-lang:scala3-compiler_3:")).unwrap();
    let snapshot = ws.path().join("snapshot");
    let result = scpk(ws.path(), &cache).args(["cache", "export", "--json", "--to"]).arg(&snapshot).assert().success();
    let report: Value = serde_json::from_slice(&result.get_output().stdout).unwrap();
    let files = walk(&snapshot);
    assert_eq!(report["files"], files.len());
    assert_eq!(report["bytes"], files.iter().map(|p| p.metadata().unwrap().len()).sum::<u64>());
    let pin = &lock.artifacts[compiler];
    assert!(files.iter().any(|p| p.metadata().unwrap().len() == pin.size && scpk_fs::fs_util::sha256_file(p).unwrap() == pin.sha256));
}

#[test]
fn export_finds_a_verified_fallback_and_restore_uses_current_mirror() {
    let server = Server::maven(hello_repo_files(HELLO), None);
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let cache = root.join("cache");
    let repos = format!(
        "repositories:\n  - {{id: first, url: '{}'}}\n  - {{id: second, url: '{}'}}\n",
        server.url("/maven"),
        server.url("/second")
    );
    java_workspace(root, &repos, "dependencies:\n  com.example:hello: '1.0'\n");
    json_install_no_boot(root, &cache, &[]);
    let location = |base: &Path, name: &str| {
        let url = server.url(&HELLO_JAR_PATH.replace("/maven/", &format!("/{name}/")));
        scpk_fs::cache::cache_path(base, &url, None).unwrap()
    };
    let first = location(&cache, "maven");
    let second = location(&cache, "second");
    fs::create_dir_all(second.parent().unwrap()).unwrap();
    fs::rename(&first, &second).unwrap();
    fs::write(&first, b"wrong jar").unwrap();
    let export = run(root, &cache, &["export", "--to", "snapshot"]);
    assert_eq!(fs::read(&first).unwrap(), b"wrong jar");
    let config = root.join("settings.yaml");
    fs::write(&config, format!("mirrors:\n  - {{url: '{}', mirrorOf: [first]}}\n", server.url("/mirror"))).unwrap();
    let fresh = root.join("fresh");
    let result = scpk_no_boot(root, &fresh)
        .env("SCPK_CONFIG", config)
        .args(["cache", "restore", "--json", "--from", "snapshot"])
        .assert()
        .success();
    let restored: Value = serde_json::from_slice(&result.get_output().stdout).unwrap();
    assert_eq!(restored, export);
    assert_eq!(fs::read(location(&fresh, "mirror")).unwrap(), HELLO);
    assert!(!location(&fresh, "maven").exists());
}
