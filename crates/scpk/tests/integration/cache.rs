//! Every command here runs outside a workspace with all roots isolated.

use std::fs::{self, File};
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

use assert_cmd::Command;
use scpk_fs::fs_util;
use serde_json::Value;

fn cache(dir: &Path) -> Command {
    let mut cmd = Command::cargo_bin("scpk").unwrap();
    cmd.current_dir(dir)
        .env("SCPK_CACHE_DIR", "private")
        .env("COURSIER_CACHE", "shared")
        .env("SCPK_AOT_DIR", "archives")
        .env("SCPK_DAEMON_DIR", dir.join("d"))
        .env("SCPK_DAEMON_FALLBACK_DIR", dir.join("d"))
        .env_remove("SCPK_AOT_MAX_SIZE")
        .env_remove("SCPK_AOT_MAX_PER_HELPER")
        .env_remove("SCPK_AOT_MAX_AGE")
        .arg("cache");
    cmd
}

fn json(cmd: &mut Command) -> Value {
    let output = cmd.arg("--json").assert().success();
    serde_json::from_slice(&output.get_output().stdout).unwrap()
}

fn seed(dir: &Path, name: &str, age_days: u64) -> PathBuf {
    fs::create_dir_all(dir).unwrap();
    let path = dir.join(name);
    fs::write(&path, b"1234").unwrap();
    let time = SystemTime::now() - Duration::from_secs(age_days * 86400);
    File::options().write(true).open(&path).unwrap().set_modified(time).unwrap();
    path
}

#[test]
fn discovery_and_accounting_have_no_side_effects() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path().canonicalize().map(fs_util::without_verbatim_prefix).unwrap();
    let dirs = json(cache(&root).arg("dir"));
    assert_eq!(dirs["artifacts"], root.join("shared").to_str().unwrap());
    assert_eq!(dirs["helpers"], root.join("private").join("helpers").to_str().unwrap());
    assert_eq!(dirs["aot"], root.join("archives").to_str().unwrap());
    let fallback = json(cache(&root).env("SCPK_DAEMON_DIR", "d".repeat(120)).arg("dir"));
    assert_eq!(fallback["daemons"], root.join("d").to_str().unwrap());
    assert_eq!(json(cache(&root).arg("info"))["caches"]["helpers"]["files"], 0);
    json(cache(&root).args(["prune", "--dry-run"]));
    assert_eq!(fs::read_dir(&root).unwrap().count(), 0);

    let shared = root.join("shared").join("https").join("repo");
    let jar = seed(&shared, "a.jar", 40);
    let pom = seed(&shared, "a.pom", 40);
    let legacy = seed(&root.join("private").join("resolver").join("home"), "state", 40);
    let local = seed(&root.join(".scpk").join("out"), "a.class", 40);
    #[cfg(unix)]
    std::os::unix::fs::symlink(&root, shared.join("loop")).unwrap();
    let info = json(cache(&root).arg("info"));
    assert_eq!(info["caches"]["artifacts"]["bytes"], 8);
    assert_eq!(info["caches"]["artifacts"]["readOnly"], true);
    assert_eq!(info["caches"]["legacyResolver"]["files"], 1);
    assert_eq!(info["aotLimits"]["maxBytes"], 256 << 20);
    let report = json(cache(&root).arg("prune"));
    assert_eq!(report["caches"].as_object().unwrap().len(), 3);
    for path in [jar, pom, legacy, local] {
        assert_eq!(fs::read(path).unwrap(), b"1234");
    }
    cache(&root).arg("info").assert().success().stdout(predicates::str::contains("8 bytes"));
}

#[test]
fn prune_honors_limits_recency_and_dry_run() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let dir = root.join("archives");
    let old = seed(&dir, "compile-worker-0000000000000001.aot", 8);
    let touched = seed(&dir, "compile-worker-0000000000000002.aot", 9);
    let lock = seed(&dir, "compile-worker-0000000000000002.lock", 0);
    let expired = seed(&dir, "resolver-0000000000000003.aot", 31);
    let tool = seed(&dir, "tool-0000000000000004.aot", 1);
    let unrelated = seed(&dir, "mine.aot", 40);
    let lookalike = seed(&dir, "tool-ABCDEF0123456789.aot", 40);
    let configured = || {
        let mut cmd = cache(root);
        cmd.env("SCPK_AOT_MAX_SIZE", "1m").env("SCPK_AOT_MAX_PER_HELPER", "1").env("SCPK_AOT_MAX_AGE", "30d");
        cmd
    };
    let limits = json(configured().arg("info"))["aotLimits"].clone();
    assert_eq!(limits["maxBytes"], 1 << 20);
    assert_eq!(limits["maxPerHelper"], 1);
    assert_eq!(limits["maxAgeSeconds"], 30 * 86400);
    let preview = json(configured().args(["prune", "--aot", "--dry-run"]));
    assert_eq!(preview["dryRun"], true);
    assert_eq!(preview["caches"]["aot"]["bytes"], 8);
    assert_eq!(fs::read_dir(&dir).unwrap().count(), 7);
    let actual = json(configured().args(["prune", "--aot"]));
    assert_eq!(actual["caches"], preview["caches"]);
    assert!(!old.exists() && !expired.exists());
    assert!(touched.exists() && lock.exists() && tool.exists());
    json(configured().args(["prune", "--aot", "--max-size", "4"]));
    assert!(!tool.exists() && touched.exists());
    json(cache(root).args(["clean", "--aot"]));
    assert!(!touched.exists() && !lock.exists() && unrelated.exists() && lookalike.exists());
}

#[test]
fn clean_skips_active_readers_writers_and_daemon_keys() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let aot = root.join("archives");
    let active = seed(&aot, "tool-aaaaaaaaaaaaaaaa.aot", 10);
    let reader = File::open(&active).unwrap();
    reader.lock_shared().unwrap();
    let training = seed(&aot, "tool-bbbbbbbbbbbbbbbb.aot.tmp-1-1.config", 10);
    let _publisher = fs_util::acquire(&aot.join("tool-bbbbbbbbbbbbbbbb.lock")).unwrap();
    let jar = seed(&root.join("private").join("helpers"), &format!("{}.jar", "a".repeat(64)), 1);
    let _materializer = fs_util::acquire(&fs_util::lock_path(&jar)).unwrap();
    let daemon = root.join("d");
    let running = seed(&daemon, "0000000000000001.log", 10);
    let lifetime = File::create(daemon.join("0000000000000001.lock")).unwrap();
    lifetime.lock().unwrap();
    let stopped = seed(&daemon, "0000000000000002.log.1", 1);
    let socket = seed(&daemon, "0000000000000002.sock", 10);
    let report = json(cache(root).args(["clean", "--helpers", "--daemons", "--aot"]));
    assert_eq!(report["caches"]["helpers"]["skipped"], 1);
    assert_eq!(report["caches"]["daemons"]["files"], 1);
    assert!(!stopped.exists());
    for path in [active, training, jar, running, socket] {
        assert!(path.exists(), "{}", path.display());
    }
}

#[test]
fn helpers_are_selected_with_their_sidecars_and_never_recursively() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let helpers = root.join("private").join("helpers");
    let name = format!("{}.jar", "1".repeat(64));
    let jar = seed(&helpers, &name, 3);
    let verdict = seed(&helpers, &format!(".{name}.scpk-sha256"), 3);
    let nested = seed(&helpers.join("other"), &name, 40);
    let unrelated = seed(&helpers, "mine.jar", 40);
    let config = seed(&root.join("d"), "aaaaaaaaaaaaaaaa.json", 10);
    json(cache(root).args(["prune", "--helpers"]));
    assert!(jar.exists());
    let result = json(cache(root).args(["prune", "--helpers", "--older-than", "2d"]));
    assert_eq!(result["caches"]["helpers"]["files"], 2);
    assert!(!jar.exists() && !verdict.exists());
    assert!(nested.exists() && unrelated.exists() && config.exists());
    json(cache(root).arg("prune"));
    assert!(!config.exists());
}

#[test]
fn invalid_selection_and_limits_fail_before_deletion() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let entry = seed(&root.join("archives"), "tool-aaaaaaaaaaaaaaaa.aot", 2);
    for args in [&["clean"][..], &["prune", "--max-size", "4z"], &["prune", "--older-than", "2"]] {
        let output = cache(root).arg("--json").args(args).assert().code(2);
        let doc: Value = serde_json::from_slice(&output.get_output().stdout).unwrap();
        assert!(doc.to_string().contains("usage"));
    }
    let bad_env = || {
        let mut cmd = cache(root);
        cmd.env("SCPK_AOT_MAX_AGE", "oops");
        cmd
    };
    bad_env().arg("prune").assert().code(2);
    let info = json(bad_env().arg("info"));
    assert_eq!(info["caches"]["aot"]["files"], 1);
    assert!(info["aotLimits"].is_null());
    assert!(info["warnings"][0].as_str().unwrap().contains("SCPK_AOT_MAX_AGE"));
    json(bad_env().args(["prune", "--helpers"]));
    json(bad_env().args(["clean", "--daemons"]));
    cache(root).env("COURSIER_CACHE", "archives").args(["clean", "--aot"]).assert().code(1);
    assert!(entry.exists());
    let workspace = root.join(".scpk").join("out");
    let local = seed(&workspace, "tool-aaaaaaaaaaaaaaaa.aot", 90);
    cache(root).env("SCPK_AOT_DIR", workspace).args(["clean", "--aot"]).assert().code(1);
    assert!(local.exists());
    let legacy = root.join("private").join("resolver").join("home");
    let archive = seed(&legacy, "resolver-aaaaaaaaaaaaaaaa.aot", 90);
    cache(root).env("SCPK_AOT_DIR", legacy).args(["clean", "--aot"]).assert().code(1);
    assert!(archive.exists());
}

#[cfg(unix)]
#[test]
fn refuse_symlink_roots_and_ignore_symlink_entries_and_locks() {
    use std::os::unix::fs::symlink;
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let dir = root.join("archives");
    let real = seed(&dir, "resolver-aaaaaaaaaaaaaaaa.aot", 90);
    let outside = seed(root, "unrelated", 90);
    symlink(&outside, real.with_extension("lock")).unwrap();
    let link = dir.join("resolver-bbbbbbbbbbbbbbbb.aot");
    symlink(&outside, &link).unwrap();
    json(cache(root).args(["clean", "--aot"]));
    assert!(real.exists() && link.is_symlink() && outside.exists());
    symlink(&dir, root.join("alias")).unwrap();
    cache(root).env("SCPK_AOT_DIR", "alias").args(["clean", "--aot"]).assert().code(1);
    cache(root).env("SCPK_AOT_DIR", "alias/").args(["clean", "--aot"]).assert().code(1);
    symlink(&dir, root.join(".scpk")).unwrap();
    let local = seed(&dir.join("aot"), "tool-aaaaaaaaaaaaaaaa.aot", 90);
    cache(root).env("SCPK_AOT_DIR", root.join(".scpk").join("aot")).args(["clean", "--aot"]).assert().code(1);
    assert!(local.exists());
    let workspace = root.join("workspace").join(".scpk");
    let output = seed(&workspace.join("aot"), "tool-aaaaaaaaaaaaaaaa.aot", 90);
    symlink(&workspace, root.join("output")).unwrap();
    cache(root).env("SCPK_AOT_DIR", root.join("output").join("aot")).args(["clean", "--aot"]).assert().code(1);
    assert!(output.exists());
}

#[cfg(unix)]
#[test]
fn daemon_refuses_to_start_while_worker_jar_is_being_cleaned() {
    let tmp = tempfile::tempdir().unwrap();
    let jar = seed(tmp.path(), "worker.jar", 0);
    let cleaner = File::open(&jar).unwrap();
    cleaner.lock().unwrap();
    let dir = tmp.path().join("d");
    Command::cargo_bin("scpk")
        .unwrap()
        .current_dir(tmp.path())
        .env("SCPK_DAEMON_DIR", &dir)
        .env("SCPK_DAEMON_FALLBACK_DIR", &dir)
        .args(["daemon", "serve", "--key", "aaaaaaaaaaaaaaaa", "--cp"])
        .arg(&jar)
        .assert()
        .code(1)
        .stderr(predicates::str::contains("worker.jar"));
    assert!(!dir.join("aaaaaaaaaaaaaaaa.log").exists());
}

#[test]
fn prune_flags_replace_only_the_corresponding_environment_settings() {
    let tmp = tempfile::tempdir().unwrap();
    let configured = || {
        let mut cmd = cache(tmp.path());
        cmd.env("SCPK_AOT_MAX_SIZE", "bad").env("SCPK_AOT_MAX_AGE", "bad").args(["prune", "--aot"]);
        cmd
    };
    configured().args(["--max-size", "2m"]).assert().code(2);
    configured().args(["--older-than", "1h"]).assert().code(2);
    let result = json(configured().args(["--max-size", "2m", "--older-than", "1h"]));
    assert_eq!(result["aotLimits"]["maxBytes"], 2 << 20);
    assert_eq!(result["aotLimits"]["maxAgeSeconds"], 3600);
}

#[cfg(unix)]
#[test]
fn json_requires_utf8_only_for_commands_that_print_paths() {
    use std::ffi::OsStr;
    use std::os::unix::ffi::OsStrExt;

    let tmp = tempfile::tempdir().unwrap();
    let configured = || {
        let mut cmd = cache(tmp.path());
        cmd.env("SCPK_AOT_DIR", OsStr::from_bytes(b"archives-\xff"));
        cmd
    };
    for action in ["dir", "info"] {
        let output = configured().args([action, "--json"]).assert().code(1);
        let error: Value = serde_json::from_slice(&output.get_output().stdout).unwrap();
        assert!(error.to_string().contains("not valid UTF-8"));
    }
    for action in ["prune", "clean"] {
        let result = json(configured().args([action, "--helpers"]));
        assert_eq!(result["caches"]["helpers"]["files"], 0);
    }
}
