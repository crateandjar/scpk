//! JVM packaging shares the compile suite's fixtures, prerequisites and daemon.
use std::collections::BTreeMap;
use std::fs;
use std::io::Read;
use std::path::Path;
use std::process::Command;

use serde_json::Value;
use zip::ZipArchive;

use super::{compiled_app, prerequisites, scpk, statuses};

mod archive;

fn package(dir: &Path, args: &[&str], code: i32) -> Value {
    let result = scpk(dir).args(["package", "--json"]).args(args).assert().code(code);
    let doc: Value = serde_json::from_slice(&result.get_output().stdout).unwrap();
    assert_eq!(doc["ok"], code == 0, "{doc}");
    doc
}

#[test]
fn both_app_modes_reject_reserved_launcher_names_before_install() {
    let ws = tempfile::tempdir().unwrap();
    fs::write(ws.path().join("scpk.yaml"), "name: con\nscala: none\nmainClass: Main\n").unwrap();
    for args in [&["--app"][..], &["--app", "--archive", "zip"]] {
        let invalid = package(ws.path(), args, 2);
        assert_eq!(invalid["error"]["kind"], "config");
        assert!(invalid["error"]["message"].as_str().unwrap().contains("invalid application launcher name"));
    }
    assert!(!ws.path().join("scpk-lock.yaml").exists());
}

fn entries(path: &Path) -> BTreeMap<String, Vec<u8>> {
    zip_entries(path, "META-INF/MANIFEST.MF")
}

fn zip_entries(path: &Path, first: &str) -> BTreeMap<String, Vec<u8>> {
    let mut jar = ZipArchive::new(fs::File::open(path).unwrap()).unwrap();
    let mut entries = BTreeMap::new();
    for i in 0..jar.len() {
        let mut file = jar.by_index(i).unwrap();
        if i == 0 {
            assert_eq!(file.name().unwrap(), first);
        }
        let mut bytes = Vec::new();
        file.read_to_end(&mut bytes).unwrap();
        assert!(entries.insert(file.name().unwrap().to_string(), bytes).is_none());
    }
    entries
}

#[test]
fn thin_jar_is_selected_reproducible_and_tracks_resources() {
    if !prerequisites() {
        return;
    }
    let ws = compiled_app();
    let root = ws.path();
    let res = root.join("modules/app/src/main/resources");
    fs::create_dir_all(&res).unwrap();
    let data = res.join("app.conf");
    fs::write(&data, "first").unwrap();
    let args = ["-F", "app", "--frozen", "--sources"];
    let doc = package(root, &args, 0);
    assert_eq!(doc["command"], "package");
    let artifacts = doc["artifacts"].as_array().unwrap();
    assert_eq!(artifacts.len(), 2);
    let dir = root.join(".scpk/out/app@jvm-3/package");
    let jar = dir.join("app_3.jar");
    let src = dir.join("app_3-sources.jar");
    for (item, path, kind) in [(&artifacts[0], &jar, "jar"), (&artifacts[1], &src, "sources")] {
        assert_eq!(item["variant"], "app@jvm-3");
        assert_eq!(item["kind"], kind);
        assert_eq!(fs::canonicalize(item["path"].as_str().unwrap()).unwrap(), path.canonicalize().unwrap());
        assert_eq!(item["size"], fs::metadata(path).unwrap().len());
        assert_eq!(item["sha256"], scpk_fs::fs_util::sha256_file(path).unwrap());
    }
    assert!(!root.join(".scpk/out/util@jvm-3/package").exists());
    let files = entries(&jar);
    assert_eq!(
        files["META-INF/MANIFEST.MF"],
        b"Manifest-Version: 1.0\r\nImplementation-Title: app\r\nMain-Class: app.Main\r\n\r\n"
    );
    assert_eq!(files["app.conf"], b"first");
    assert!(files.contains_key("app/Main.class"));
    assert!(files.keys().any(|k| k.ends_with(".tasty")));
    assert!(
        files.keys().all(|k| matches!(k.as_str(), "app.conf" | "META-INF/" | "META-INF/MANIFEST.MF")
            || (k.starts_with("app/") && !k.contains("Suite"))),
        "{:?}",
        files.keys()
    );
    assert_eq!(
        entries(&src).into_keys().collect::<Vec<_>>(),
        ["META-INF/", "META-INF/MANIFEST.MF", "app/", "app/Main.scala"]
    );

    let again = package(root, &args, 0);
    assert_eq!(doc["artifacts"], again["artifacts"]);
    assert!(statuses(&again).contains(&("app@jvm-3#package".into(), "upToDate".into())));
    fs::write(&jar, "truncated").unwrap();
    assert_eq!(package(root, &args, 0)["artifacts"], doc["artifacts"]);
    fs::write(&data, "second").unwrap();
    let changed = package(root, &args, 0);
    assert_ne!(changed["artifacts"][0]["sha256"], artifacts[0]["sha256"]);
    assert_eq!(changed["artifacts"][1], artifacts[1]);
    assert_eq!(entries(&jar)["app.conf"], b"second");
    fs::remove_file(data).unwrap();
    package(root, &args, 0);
    assert!(!entries(&jar).contains_key("app.conf"));
}

#[test]
fn cross_build_collects_scala_binary_versions_and_java() {
    if !prerequisites() {
        return;
    }
    let ws = compiled_app();
    let root = ws.path();
    let doc = package(root, &["util", "javalib", "--output-dir", "dist", "--sources"], 0);
    assert_eq!(doc["artifacts"].as_array().unwrap().len(), 6);
    let dir = root.join("dist");
    for version in ["3", "2.13"] {
        let jar = entries(&dir.join(format!("util_{version}.jar")));
        assert!(jar.contains_key("util/Platform.class"));
        let src = entries(&dir.join(format!("util_{version}-sources.jar")));
        let platform = String::from_utf8_lossy(&src["util/Platform.scala"]);
        assert!(platform.contains(&format!("scala {version}")));
    }
    assert!(entries(&dir.join("javalib.jar")).contains_key("javalib/Shout.class"));
    assert!(entries(&dir.join("javalib-sources.jar")).contains_key("javalib/Shout.java"));
    assert!(!dir.join("app_3.jar").exists());
    let repeated = package(root, &["util@jvm-3", "--output-dir", "dist", "--sources"], 0);
    assert!(statuses(&repeated).contains(&("util@jvm-3#package".into(), "upToDate".into())));
    // Even an unselected module would pick this up as a resource on its next compile.
    let nested = "modules/app/src/main/resources/lib";
    let rejected = package(root, &["util", "--output-dir", nested], 1);
    assert!(rejected["error"]["message"].as_str().unwrap().contains("resources directory of app@jvm-3"), "{rejected}");
    assert!(!root.join(nested).join("util_3.jar").exists());
}

#[test]
fn generated_inputs_main_override_and_java_launch() {
    if !prerequisites() {
        return;
    }
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    fs::write(
        root.join("scpk.yaml"),
        r#"name: hello
organization: dev.example
version: 1.2.0
scala: none
mainClass: other.Main
generators:
  code:
    run: |
      mkdir -p "${outDir}/com/example"
      cat > "${outDir}/com/example/Hello.java" <<'JAVA'
      package com.example;
      public class Hello {
          public static void main(String[] args) throws Exception {
              if (!Hello.class.getClassLoader().getResources("com/example").hasMoreElements()) {
                  throw new AssertionError("missing package directory");
              }
              Package pkg = Hello.class.getPackage();
              System.out.println(pkg.getImplementationTitle() + " " + pkg.getImplementationVersion()
                  + " " + pkg.getImplementationVendor());
          }
      }
      JAVA
  assets:
    outputKind: resources
    run: 'echo example > "${outDir}/data.txt"'
"#,
    )
    .unwrap();
    package(root, &["--frozen"], 1);
    let doc = package(root, &["--sources"], 0);
    assert_eq!(doc["artifacts"].as_array().unwrap().len(), 2);
    let dir = root.join(".scpk/out/hello@jvm/package");
    let sources = entries(&dir.join("hello-1.2.0-sources.jar"));
    assert_eq!(sources["META-INF/MANIFEST.MF"], b"Manifest-Version: 1.0\r\nImplementation-Title: hello\r\nImplementation-Version: 1.2.0\r\nImplementation-Vendor: dev.example\r\n\r\n");
    for path in ["com/", "com/example/", "com/example/Hello.java"] {
        assert!(sources.contains_key(path), "missing {path}");
    }
    let jar = dir.join("hello-1.2.0.jar");
    assert!(entries(&jar).contains_key("data.txt"));
    let args = ["--main", "com.example.Hello", "-o", "custom path/run.jar"];
    package(root, &args, 0);
    let exe = root.join("custom path/run.jar");
    let result = Command::new(scpk_jvm::worker::java().unwrap().path).arg("-jar").arg(&exe).output().unwrap();
    assert!(result.status.success(), "{}", String::from_utf8_lossy(&result.stderr));
    assert_eq!(String::from_utf8_lossy(&result.stdout).trim(), "hello 1.2.0 dev.example");
    let log = fs::read_to_string(root.join(".scpk/runs/latest.ndjson")).unwrap();
    assert_eq!(log.matches("run.start").count(), 1);
    assert_eq!(log.matches("run.end").count(), 1);
    assert!(log.contains("\"command\":\"package\""));
}

#[test]
fn assembly_tracks_inherited_and_overridden_vendor() {
    if !prerequisites() {
        return;
    }
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    fs::create_dir(root.join("demo")).unwrap();
    fs::write(root.join("scpk-workspace.yaml"), "modules: [demo]\norganization: dev.example\n").unwrap();
    let config = root.join("demo/scpk.yaml");
    let args = ["--assembly", "-o", "demo.jar"];
    for (extra, vendor) in [("", "dev.example"), ("organization: org.other", "org.other")] {
        fs::write(&config, format!("scala: none\nversion: 0.0.1\n{extra}\n")).unwrap();
        package(root, &args, 0);
        let files = entries(&root.join("demo.jar"));
        let mf = std::str::from_utf8(&files["META-INF/MANIFEST.MF"]).unwrap();
        assert!(mf.contains("Implementation-Version: 0.0.1\r\n"));
        assert!(mf.contains(&format!("Implementation-Vendor: {vendor}\r\n")));
    }
    fs::write(config, "scala: none\norganization: \"bad\\nMain-Class: Injected\"\n").unwrap();
    let doc = package(root, &args, 2);
    assert!(doc["error"]["message"].as_str().unwrap().contains("Implementation-Vendor"), "{doc}");
}

#[test]
fn only_validate_dependency_metadata_when_writing_a_separate_jar() {
    if !prerequisites() {
        return;
    }
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    fs::write(root.join("scpk-workspace.yaml"), "modules: [demo, lib]\n").unwrap();
    fs::create_dir(root.join("demo")).unwrap();
    fs::create_dir(root.join("lib")).unwrap();
    fs::write(root.join("demo/scpk.yaml"), "scala: none\nmainClass: Main\ndependencies:\n  lib: workspace:*\n")
        .unwrap();
    fs::write(root.join("lib/scpk.yaml"), "scala: none\norganization: \"bad\\nInjected: value\"\n").unwrap();
    package(root, &["demo", "--assembly"], 0);
    let jar = entries(&root.join(".scpk/out/demo@jvm/package/assembly/demo-assembly.jar"));
    assert_eq!(
        jar["META-INF/MANIFEST.MF"],
        b"Manifest-Version: 1.0\r\nImplementation-Title: demo\r\nMain-Class: Main\r\n\r\n"
    );
    for args in [&["demo", "--app"][..], &["demo", "--app", "--archive", "zip"]] {
        let doc = package(root, args, 2);
        assert_eq!(doc["error"]["kind"], "config");
        let message = doc["error"]["message"].as_str().unwrap();
        assert!(message.contains("lib@jvm") && message.contains("Implementation-Vendor"), "{doc}");
    }
}

#[test]
fn only_the_default_directory_prunes_obsolete_generated_jars() {
    if !prerequisites() {
        return;
    }
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    let configure = |version| {
        fs::write(root.join("scpk.yaml"), format!("name: lib\nscala: none\nversion: {version}\n")).unwrap();
    };
    configure(1);
    package(root, &["--sources"], 0);
    let dir = root.join(".scpk/out/lib@jvm/package");
    let unrelated = dir.join("other.jar");
    fs::write(&unrelated, b"leave me alone").unwrap();
    package(root, &["--output-dir", "dist", "--sources"], 0);
    assert!(dir.join("lib-1-sources.jar").exists());
    package(root, &[], 0);
    assert!(!dir.join("lib-1-sources.jar").exists());
    assert!(dir.join("lib-1.jar").exists());
    configure(2);
    package(root, &[], 0);
    assert!(!dir.join("lib-1.jar").exists());
    assert!(dir.join("lib-2.jar").exists());
    assert_eq!(fs::read(unrelated).unwrap(), b"leave me alone");
    package(root, &["--output-dir", "dist"], 0);
    assert!(root.join("dist/lib-1.jar").exists());
    assert!(root.join("dist/lib-1-sources.jar").exists());
}

#[test]
fn invalid_destinations_fail_before_install() {
    if !prerequisites() {
        return;
    }
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    fs::write(root.join("scpk-workspace.yaml"), "modules: ['modules/*']\n").unwrap();
    for name in ["lib", "lib-sources"] {
        let dir = root.join("modules").join(name);
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("scpk.yaml"), "scala: none\n").unwrap();
    }
    for args in [
        &["-o", "one.jar"][..],
        &["lib", "--sources", "-o", "one.jar"],
        &["lib", "--output-dir", "dist", "-o", "one.jar"],
        &["--sources", "--output-dir", "dist"],
        &["lib", "--main", "Main\nBad: attribute"],
    ] {
        let doc = package(root, args, 2);
        assert_eq!(doc["error"]["kind"], "usage", "{doc}");
    }
    assert!(!root.join("scpk-lock.yaml").exists());
    assert!(!root.join("dist").exists());
}

#[test]
fn packaging_errors_preserve_inputs_and_last_good_artifacts() {
    if !prerequisites() {
        return;
    }
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    let config = "name: lib\nscala: none\nsources: [a, b]\n";
    fs::write(root.join("scpk.yaml"), config).unwrap();
    fs::create_dir_all(root.join("a")).unwrap();
    fs::create_dir_all(root.join("b")).unwrap();
    let file = root.join("a/Example.java");
    fs::write(&file, "package a; public class Example {}").unwrap();
    let args = ["--sources"];
    let before = package(root, &args, 0);
    fs::write(&file, "package a; public class Example { public int value = 1; }").unwrap();
    let good = package(root, &args, 0);
    for i in 0..2 {
        assert_ne!(before["artifacts"][i]["sha256"], good["artifacts"][i]["sha256"]);
    }

    let denied = package(root, &["-o", "scpk.yaml"], 1);
    assert!(denied["error"]["message"].as_str().unwrap().contains("refusing to overwrite"));
    assert_eq!(fs::read_to_string(root.join("scpk.yaml")).unwrap(), config);
    let recursive = package(root, &["--output-dir", ".scpk/out/lib@jvm/classes"], 1);
    assert!(recursive["error"]["message"].as_str().unwrap().contains("managed build tree"));

    fs::write(root.join("b/Example.java"), "package b; public class Example {}").unwrap();
    let failed = package(root, &args, 1);
    let msg = failed["error"]["message"].as_str().unwrap();
    assert!(msg.contains("duplicate JAR entry Example.java"), "{msg}");
    assert!(statuses(&failed).contains(&("lib@jvm#package".into(), "failed".into())));
    fs::write(file, "broken java").unwrap();
    let failed = package(root, &args, 1);
    assert_eq!(failed["artifacts"], serde_json::json!([]));
    for item in good["artifacts"].as_array().unwrap() {
        assert_eq!(item["sha256"], scpk_fs::fs_util::sha256_file(Path::new(item["path"].as_str().unwrap())).unwrap());
    }
}

// Rebase exclusively through the public file mappings, even after a move.
fn verify_payload(item: &Value, directory: &Path) {
    let d = &item["distribution"];
    assert_eq!(d["schemaVersion"], 1);
    let cp = d["classpath"].as_array().unwrap();
    let files = d["files"].as_array().unwrap();
    assert_eq!(files.len(), cp.len() + 4);
    assert_eq!(files[0]["role"], "application");
    assert_eq!(files[0]["path"], "app.jar");
    assert_eq!(files[0]["sha256"], item["sha256"]);
    for (path, file) in cp.iter().zip(&files[1..]) {
        assert_eq!(file["path"], *path);
        assert!(matches!(file["role"].as_str(), Some("workspace" | "dependency")));
    }
    let module = d["module"].as_str().unwrap();
    for (file, (role, path)) in files[1 + cp.len()..].iter().zip([
        ("jvmOptions", "jvm.options".to_owned()),
        ("unixLauncher", format!("bin/{module}")),
        ("windowsLauncher", format!("bin/{module}.bat")),
    ]) {
        assert_eq!(file["role"], role);
        assert_eq!(file["path"], path);
    }
    for file in files {
        assert_eq!(file["mode"], if file["role"] == "unixLauncher" { "0755" } else { "0644" });
        let path = file["path"].as_str().unwrap().split('/').fold(directory.to_path_buf(), |p, name| p.join(name));
        assert_eq!(file["sha256"], scpk_fs::fs_util::sha256_file(&path).unwrap());
    }
}

#[test]
fn distribution_identifies_each_cross_build() {
    if !prerequisites() {
        return;
    }
    let ws = compiled_app();
    for version in ["2.13", "3"] {
        let id = format!("util@jvm-{version}");
        let doc = package(ws.path(), &[&id, "--frozen", "--app", "--main", "Example"], 0);
        let item = &doc["artifacts"][0];
        assert_eq!(item["variant"], id);
        let d = &item["distribution"];
        assert_eq!(d["module"], "util");
        assert_eq!(d["version"], Value::Null);
        assert_eq!(d["mainClass"], "Example");
        verify_payload(item, Path::new(d["directory"].as_str().unwrap()));
    }
}

#[test]
fn app_relocates_with_ordered_workspace_and_locked_dependencies() {
    if !prerequisites() {
        return;
    }
    let ws = compiled_app();
    let root = ws.path();
    let doc = package(root, &["app", "--app", "--frozen"], 0);
    let item = &doc["artifacts"][0];
    assert_eq!(item["kind"], "app");
    let distribution = &item["distribution"];
    assert_eq!(distribution["mainClass"], "app.Main");
    let cp = distribution["classpath"].as_array().unwrap().iter().map(|s| s.as_str().unwrap()).collect::<Vec<_>>();
    assert!(cp.iter().any(|p| p.ends_with("-util_3.jar")));
    assert!(cp.iter().any(|p| p.ends_with("-javalib.jar")));
    assert!(cp.iter().any(|p| p.contains("cats-core")));
    assert!(!cp.iter().any(|p| p.contains("munit")));
    let dist = root.join(".scpk/out/app@jvm-3/package/app");
    let files = entries(&dist.join("app.jar"));
    let mf = String::from_utf8(files["META-INF/MANIFEST.MF"].clone()).unwrap();
    assert!(mf.contains("Implementation-Title: app\r\n"));
    let util = cp.iter().find(|p| p.ends_with("-util_3.jar")).unwrap();
    assert_eq!(
        entries(&dist.join(util))["META-INF/MANIFEST.MF"],
        b"Manifest-Version: 1.0\r\nImplementation-Title: util\r\n\r\n"
    );
    assert!(mf.lines().all(|line| line.len() <= 72));
    assert!(mf.replace("\r\n ", "").contains(&format!("Class-Path: {}\r\n", cp.join(" "))));
    assert!(!mf.contains(root.to_str().unwrap()));
    let moved = root.join("another folder #1");
    fs::rename(dist, &moved).unwrap();
    verify_payload(item, &moved);
    for file in distribution["files"].as_array().unwrap() {
        let path = file["path"].as_str().unwrap();
        if path.ends_with("-util_3.jar") {
            assert_eq!(file["role"], "workspace");
        } else if path.contains("cats-core") {
            assert_eq!(file["role"], "dependency");
        }
    }
    let out = Command::new(scpk_jvm::worker::java().unwrap().path)
        .current_dir(root)
        .arg("-jar")
        .arg(moved.join("app.jar"))
        .args(["first name", "second"])
        .output()
        .unwrap();
    assert!(out.status.success(), "{}", String::from_utf8_lossy(&out.stderr));
    assert_eq!(String::from_utf8_lossy(&out.stdout).trim(), "HELLO, FIRST NAME; HELLO, SECOND!");
}

#[test]
fn app_launcher_preserves_options_arguments_and_runtime_scope() {
    if !prerequisites() {
        return;
    }
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    fs::write(root.join("scpk-workspace.yaml"), "modules: ['modules/*']\n").unwrap();
    for module in ["app", "runtime", "provided", "tests"] {
        let dir = root.join("modules").join(module);
        fs::create_dir_all(dir.join("src/main/java")).unwrap();
        fs::write(dir.join("scpk.yaml"), "scala: none\n").unwrap();
    }
    for module in ["provided", "tests"] {
        let res = root.join("modules").join(module).join("src/main/resources");
        fs::create_dir_all(&res).unwrap();
        fs::write(res.join(format!("{module}.txt")), module).unwrap();
    }
    let manifest = root.join("modules/app/scpk.yaml");
    let config = r#"scala: none
mainClass: Other
version: 1.2.3
jvmOptions: ['-Ddemo=two words "quoted" $home %PATH% ! # back\slash']
providedDependencies: {provided: 'workspace:*'}
testDependencies: {tests: 'workspace:*'}
"#;
    fs::write(&manifest, format!("{config}runtimeDependencies: {{runtime: 'workspace:*'}}\n")).unwrap();
    fs::write(root.join("modules/runtime/src/main/java/Helper.java"), "public class Helper {}").unwrap();
    fs::write(
        root.join("modules/app/src/main/java/Main.java"),
        r#"public class Main {
        public static void main(String[] args) throws Exception {
            Class.forName("Helper");
            System.out.println(System.getProperty("demo"));
            for (String s : args) System.out.println("[" + s + "]");
        }
    }"#,
    )
    .unwrap();
    let args = ["app", "--app", "--main", "Main", "--output-dir", "build output"];
    let doc = package(root, &args, 0);
    let dir = root.join("build output");
    let distribution = &doc["artifacts"][0]["distribution"];
    assert_eq!(distribution["version"], "1.2.3");
    assert_eq!(distribution["mainClass"], "Main");
    assert!(!doc.to_string().contains("-Ddemo"));
    verify_payload(&doc["artifacts"][0], &dir);
    let cp = &distribution["classpath"];
    assert_eq!(cp, &serde_json::json!(["lib/0000-runtime.jar"]));
    assert!(entries(&dir.join("lib/0000-runtime.jar")).contains_key("Helper.class"));
    fs::write(dir.join("unrelated.txt"), "private").unwrap();
    let again = package(root, &args, 0);
    assert_eq!(again["artifacts"], doc["artifacts"]);
    fs::remove_file(dir.join("jvm.options")).unwrap();
    let repaired = package(root, &args, 0);
    verify_payload(&repaired["artifacts"][0], &dir);
    assert_eq!(repaired["artifacts"], doc["artifacts"]);
    assert!(statuses(&again).contains(&("app@jvm#package".into(), "upToDate".into())));
    let resources = root.join("modules/runtime/src/main/resources");
    fs::create_dir_all(&resources).unwrap();
    fs::write(resources.join("runtime.conf"), "changed").unwrap();
    let updated = package(root, &args, 0);
    assert_eq!(doc["artifacts"][0]["sha256"], updated["artifacts"][0]["sha256"]);
    assert_ne!(distribution["files"][1]["sha256"], updated["artifacts"][0]["distribution"]["files"][1]["sha256"]);
    verify_payload(&updated["artifacts"][0], &dir);
    assert_eq!(entries(&dir.join("lib/0000-runtime.jar"))["runtime.conf"], b"changed");
    package(root, &["app", "--assembly", "--main", "Main", "-o", "app-all.jar"], 0);
    let assembly = entries(&root.join("app-all.jar"));
    assert!(assembly.contains_key("Helper.class"));
    assert!(!assembly.contains_key("provided.txt") && !assembly.contains_key("tests.txt"));
    let moved = root.join("with spaces ! % #");
    fs::rename(&dir, &moved).unwrap();
    let launch = moved.join("bin").join(if cfg!(windows) { "app.bat" } else { "app" });
    let out = Command::new(launch).current_dir(root).args(["a b", "", "last"]).output().unwrap();
    assert!(out.status.success(), "{}", String::from_utf8_lossy(&out.stderr));
    assert_eq!(
        String::from_utf8_lossy(&out.stdout).lines().collect::<Vec<_>>(),
        [r#"two words "quoted" $home %PATH% ! # back\slash"#, "[a b]", "[]", "[last]"]
    );
    let batch = fs::read_to_string(moved.join("bin/app.bat")).unwrap();
    assert!(batch.contains("DisableDelayedExpansion") && batch.contains("%~dp0") && batch.contains("%*"));
    #[cfg(unix)]
    {
        use std::os::unix::fs::symlink;
        let links = root.join("local bin");
        fs::create_dir(&links).unwrap();
        symlink(moved.join("bin/app"), links.join("actual app")).unwrap();
        symlink("actual app", links.join("alias")).unwrap();
        let linked = Command::new(links.join("alias")).current_dir(root).args(["a b", "", "last"]).output().unwrap();
        assert!(linked.status.success(), "{}", String::from_utf8_lossy(&linked.stderr));
        assert_eq!(linked.stdout, out.stdout);
    }
    fs::rename(moved, &dir).unwrap();
    let other = dir.join("lib/keep.jar");
    fs::write(&other, "unrelated").unwrap();
    // Simulate an interruption partway through removing the runtime dependency.
    // The old runtime JAR remains but the new launcher has yet to be installed.
    let index = dir.join(".scpk-app.json");
    let mut pending: Value = serde_json::from_slice(&fs::read(&index).unwrap()).unwrap();
    let old_hash = pending["files"].as_object_mut().unwrap().remove("lib/0000-runtime.jar").unwrap();
    pending["previous"] = serde_json::json!({"lib/0000-runtime.jar": old_hash});
    fs::write(&index, serde_json::to_vec(&pending).unwrap()).unwrap();
    fs::remove_file(dir.join("bin/app")).unwrap();
    fs::write(&manifest, config).unwrap();
    package(root, &args, 0);
    assert!(!dir.join("lib/0000-runtime.jar").exists());
    assert!(dir.join("bin/app").is_file());
    assert_eq!(fs::read(&other).unwrap(), b"unrelated");
    let original = fs::read(&index).unwrap();
    let mut forged: Value = serde_json::from_slice(&original).unwrap();
    assert!(forged.get("previous").is_none());
    forged["files"]["lib/keep.jar"] = scpk_fs::fs_util::sha256_file(&other).unwrap().into();
    fs::write(&index, serde_json::to_vec(&forged).unwrap()).unwrap();
    package(root, &args, 1);
    assert_eq!(fs::read(&other).unwrap(), b"unrelated");
    fs::write(&index, original).unwrap();
    fs::write(dir.join("bin/app"), "my script").unwrap();
    let denied = package(root, &args, 1);
    assert!(denied["error"]["message"].as_str().unwrap().contains("modified file"));
    assert_eq!(denied["artifacts"], serde_json::json!([]));
    assert_eq!(fs::read(dir.join("bin/app")).unwrap(), b"my script");
}

#[test]
fn app_rejects_invalid_combinations_and_protects_existing_files() {
    if !prerequisites() {
        return;
    }
    let ws = compiled_app();
    let root = ws.path();
    for args in [
        &["--app"][..],
        &["app", "util", "--app"],
        &["util", "--app"],
        &["app", "--app", "--sources"],
        &["app", "--app", "-o", "a.jar"],
        &["app", "--system", "linux-x86_64"],
        &["app", "--app", "--system", "unknown"],
    ] {
        assert_eq!(package(root, args, 2)["error"]["kind"], "usage");
    }
    let excluded = package(root, &["app", "--app", "-F", "util"], 2);
    assert!(excluded["error"]["message"].as_str().unwrap().contains("excluded by --filter"));
    let missing = package(root, &["javalib", "--app"], 2);
    assert_eq!(missing["error"]["kind"], "usage");
    let bin = root.join("dist/bin");
    fs::create_dir_all(&bin).unwrap();
    fs::write(bin.join("app"), b"keep").unwrap();
    package(root, &["app", "--app", "--output-dir", "dist"], 1);
    assert_eq!(fs::read(bin.join("app")).unwrap(), b"keep");
    assert!(!root.join("dist/app.jar").exists());
}

#[test]
fn runtime_packages_restore_the_locked_target_system() {
    if !prerequisites() {
        return;
    }
    use crate::support::{Server, hello_repo_files};
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    let common = fixture_jar(&[("common.txt", "common")]);
    let other = fixture_jar(&[("other.txt", "other")]);
    let target_jar = fixture_jar(&[("native.bin", "target")]);
    let mut files = hello_repo_files(&common);
    for (path, data) in hello_repo_files(&other) {
        let data = if path.ends_with(".pom") {
            String::from_utf8(data).unwrap().replace("com.example", "com.other").into_bytes()
        } else {
            data
        };
        files.insert(path.replace("com/example", "com/other"), data);
    }
    let native = "/maven/com/example/hello/1.0/hello-1.0-target.jar";
    files.insert(native.into(), target_jar.clone());
    let server = Server::maven(files, None);
    let host = scpk_jvm::jdk::host().system.as_str();
    let target = if host == "linux-x86_64" { "macos-aarch64" } else { "linux-x86_64" };
    fs::write(
        root.join("scpk.yaml"),
        format!(
            r#"name: sample
scala: none
mainClass: Main
repositories:
  - id: local
    url: '{}'
    exclusiveGroups: [com.example, com.other]
  - central
runtimeDependencies:
  com.example:hello: '1.0'
  com.other:hello: '1.0'
lock:
  systems: [{host}, {target}]
  nativeClassifiers:
    - module: com.example:hello
      natives: {{{target}: target}}
"#,
            server.url("/maven")
        ),
    )
    .unwrap();
    let first = package(root, &["--app"], 0);
    assert_eq!(
        first["artifacts"][0]["distribution"]["classpath"],
        serde_json::json!(["lib/0000-hello-1.0.jar", "lib/0001-hello-1.0.jar"])
    );
    let lib = root.join(".scpk/out/sample@jvm/package/app/lib");
    assert_eq!(fs::read(lib.join("0000-hello-1.0.jar")).unwrap(), common);
    assert_eq!(fs::read(lib.join("0001-hello-1.0.jar")).unwrap(), other);
    let target_doc = package(root, &["--app", "--system", target, "--frozen"], 0);
    assert_eq!(target_doc["artifacts"][0]["distribution"]["system"], target);
    verify_payload(&target_doc["artifacts"][0], lib.parent().unwrap());
    let native = target_doc["artifacts"][0]["distribution"]["classpath"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(Value::as_str)
        .find(|name| name.ends_with("-target.jar"))
        .unwrap();
    assert_eq!(fs::read(root.join(".scpk/out/sample@jvm/package/app").join(native)).unwrap(), target_jar);
    let archive =
        package(root, &["--app", "--archive", "zip", "--system", target, "--frozen", "--output-dir", "dist"], 0);
    let zip = root.join("dist").join(format!("sample-{target}.zip"));
    assert_eq!(archive["artifacts"][0]["archive"]["system"], target);
    assert_eq!(zip_entries(&zip, "sample/")[&format!("sample/{native}")], target_jar);
    let assembly = root.join("dist/sample-assembly.jar");
    package(root, &["--assembly", "--frozen", "--output-dir", "dist"], 0);
    assert!(!entries(&assembly).contains_key("native.bin"));
    package(root, &["--assembly", "--system", target, "--frozen", "--output-dir", "dist"], 0);
    let content = entries(&assembly);
    assert_eq!(content["native.bin"], b"target");
    assert_eq!(content["common.txt"], b"common");
    assert_eq!(content["other.txt"], b"other");
    let rejected = package(root, &["--app", "--system", "windows-aarch64", "--frozen"], 1);
    assert!(rejected["error"]["message"].as_str().unwrap().contains("not locked"));
}

#[test]
fn assembly_runs_a_frozen_scala_app_with_workspace_and_locked_jars() {
    if !prerequisites() {
        return;
    }
    let ws = compiled_app();
    let root = ws.path();
    let args = ["app", "--assembly", "--frozen", "-o", "dist/my app.jar"];
    let doc = package(root, &args, 0);
    let artifact = &doc["artifacts"][0];
    let jar = root.join("dist/my app.jar");
    assert_eq!(artifact["kind"], "assembly");
    assert_eq!(artifact["sha256"], scpk_fs::fs_util::sha256_file(&jar).unwrap());
    let mut archive = ZipArchive::new(fs::File::open(&jar).unwrap()).unwrap();
    for file in ["app/Main.class", "javalib/Shout.class", "scala/Option.class", "cats/Functor.class"] {
        assert!(archive.by_name(file).is_ok(), "{file}");
    }
    for file in ["app/MainSuite.class", "munit/FunSuite.class", "module-info.class"] {
        assert!(archive.by_name(file).is_err(), "{file}");
    }
    let moved = root.join("relocated.jar");
    fs::copy(&jar, &moved).unwrap();
    let result = Command::new(scpk_jvm::worker::java().unwrap().path)
        .current_dir(root)
        .arg("-jar")
        .arg(moved)
        .args(["world", "two words"])
        .output()
        .unwrap();
    assert!(result.status.success(), "{}", String::from_utf8_lossy(&result.stderr));
    assert_eq!(String::from_utf8_lossy(&result.stdout).trim(), "HELLO, WORLD; HELLO, TWO WORDS!");
    let again = package(root, &args, 0);
    assert_eq!(again["artifacts"], doc["artifacts"]);
    assert!(statuses(&again).contains(&("app@jvm-3#package".into(), "upToDate".into())));
}

fn fixture_jar(files: &[(&str, &str)]) -> Vec<u8> {
    use std::io::{Cursor, Write};
    let mut zip = zip::ZipWriter::new(Cursor::new(Vec::new()));
    for (path, contents) in files {
        zip.start_file(*path, zip::write::SimpleFileOptions::DEFAULT).unwrap();
        zip.write_all(contents.as_bytes()).unwrap();
    }
    zip.finish().unwrap().into_inner()
}

fn assembly_workspace(dependency: &[(&str, &str)]) -> (tempfile::TempDir, crate::support::Server) {
    use crate::support::{Server, hello_repo_files};
    let ws = tempfile::tempdir().unwrap();
    let mut files = hello_repo_files(&fixture_jar(dependency));
    files.insert("/maven/com/example/hello/1.0/hello-1.0.aar".into(), fixture_jar(&[("classes.jar", "nested")]));
    let server = Server::maven(files, None);
    fs::write(
        ws.path().join("scpk.yaml"),
        format!(
            r#"name: sample
scala: none
repositories:
  - id: local
    url: '{}'
    exclusiveGroups: [com.example]
  - central
runtimeDependencies:
  com.example:hello: '1.0'
"#,
            server.url("/maven")
        ),
    )
    .unwrap();
    (ws, server)
}

#[test]
fn assembly_rejects_non_jar_archives_instead_of_unpacking_them() {
    if !prerequisites() {
        return;
    }
    let (ws, _server) = assembly_workspace(&[]);
    let manifest = ws.path().join("scpk.yaml");
    let config =
        fs::read_to_string(&manifest).unwrap().replace("'1.0'", "{version: '1.0', type: aar, transitive: false}");
    fs::write(manifest, config).unwrap();
    let doc = package(ws.path(), &["--assembly"], 1);
    let error = doc["error"]["message"].as_str().unwrap();
    assert!(error.contains("com.example:hello:1.0@aar") && error.contains("JAR format"), "{error}");
}

#[test]
fn assembly_merges_library_resources_and_preserves_notices() {
    if !prerequisites() {
        return;
    }
    let (ws, _server) = assembly_workspace(&[
        ("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nMain-Class: Wrong\r\nMulti-Release: true\r\n\r\n"),
        ("META-INF/versions/11/runtime.txt", "new"),
        ("META-INF/versions/11/LICENSE", "versioned"),
        ("com/acme/license.properties", "embedded"),
        ("META-INF/versions/9/module-info.class", "descriptor"),
        ("META-INF/services/test.Service", "test.B # comment\ntest.C\ntest.B\n"),
        ("META-INF/NOTICE", "locked notice"),
        ("META-INF/INDEX.LIST", "index"),
        ("META-INF/OLD.RSA", "rsa"),
        ("META-INF/OLD.sf", "sf"),
        ("META-INF/SIG-OLD", "sig"),
        ("reference.conf", "library = true"),
        ("runtime.txt", "base"),
        ("same.txt", "same"),
    ]);
    let root = ws.path();
    let res = root.join("src/main/resources");
    fs::create_dir_all(res.join("META-INF/services")).unwrap();
    fs::write(res.join("META-INF/services/test.Service"), "# start\ntest.A\ntest.B").unwrap();
    fs::write(res.join("META-INF/NOTICE"), "mine").unwrap();
    fs::write(res.join("reference.conf"), "app = true").unwrap();
    fs::write(res.join("same.txt"), "same").unwrap();
    let args = ["--assembly"];
    let first = package(root, &args, 0);
    let jar = root.join(".scpk/out/sample@jvm/package/assembly/sample-assembly.jar");
    let files = entries(&jar);
    assert_eq!(
        files["META-INF/MANIFEST.MF"],
        b"Manifest-Version: 1.0\r\nImplementation-Title: sample\r\nMulti-Release: true\r\n\r\n"
    );
    assert_eq!(files["META-INF/versions/11/runtime.txt"], b"new");
    assert_eq!(files["META-INF/services/test.Service"], b"test.A\ntest.B\ntest.C\n");
    assert_eq!(files["reference.conf"], b"app = true\nlibrary = true");
    assert_eq!(files["same.txt"], b"same");
    assert_eq!(files["META-INF/NOTICE"], b"mine");
    assert_eq!(files["META-INF/scpk-notices/0001/META-INF/NOTICE"], b"locked notice");
    for removed in [
        "META-INF/versions/9/module-info.class",
        "META-INF/OLD.RSA",
        "META-INF/OLD.sf",
        "META-INF/SIG-OLD",
        "META-INF/INDEX.LIST",
    ] {
        assert!(!files.contains_key(removed), "{removed}");
    }
    package(root, &[], 0);
    assert!(jar.is_file());
    fs::remove_file(&jar).unwrap();
    assert_eq!(package(root, &args, 0)["artifacts"], first["artifacts"]);
    fs::write(res.join("same.txt"), "different").unwrap();
    let rejected = package(root, &args, 1);
    let message = rejected["error"]["message"].as_str().unwrap();
    assert!(
        message.contains("same.txt") && message.contains("sample@jvm") && message.contains("com.example:hello"),
        "{message}"
    );
    assert_eq!(scpk_fs::fs_util::sha256_file(&jar).unwrap(), first["artifacts"][0]["sha256"]);
    package(root, &["--assembly", "--merge", "*.txt=first", "--exclude", "META-INF/versions/**", "--main", "New"], 0);
    let changed = entries(&jar);
    assert_eq!(changed["same.txt"], b"different");
    assert_eq!(
        changed["META-INF/MANIFEST.MF"],
        b"Manifest-Version: 1.0\r\nImplementation-Title: sample\r\nMain-Class: New\r\n\r\n"
    );
    assert!(!changed.contains_key("META-INF/versions/11/runtime.txt"));
    assert!(!changed.contains_key("META-INF/versions/11/LICENSE"));
    package(root, &["--assembly", "--merge", "same.txt=last"], 0);
    assert_eq!(entries(&jar)["same.txt"], b"same");
    package(root, &["--assembly", "--merge", "same.txt=concat"], 0);
    assert_eq!(entries(&jar)["same.txt"], b"different\nsame");
    fs::create_dir_all(res.join("com/acme")).unwrap();
    fs::write(res.join("com/acme/license.properties"), "local").unwrap();
    let rejected = package(root, &["--assembly", "--exclude", "same.txt"], 1);
    assert!(rejected["error"]["message"].as_str().unwrap().contains("com/acme/license.properties"));
    package(
        root,
        &["--assembly", "--exclude", "**/*.properties", "--exclude", "same.txt", "--exclude", "META-INF/NOTICE"],
        0,
    );
    let filtered = entries(&jar);
    assert!(!filtered.contains_key("com/acme/license.properties"));
    assert_eq!(filtered["META-INF/NOTICE"], b"mine");
}

#[test]
fn assembly_rejects_unsafe_paths_even_when_excluded() {
    if !prerequisites() {
        return;
    }
    let (ws, _server) = assembly_workspace(&[("../escape", "unsafe")]);
    let doc = package(ws.path(), &["--assembly", "--exclude", "**", "-o", "out.jar"], 1);
    let message = doc["error"]["message"].as_str().unwrap();
    assert!(message.contains("unsafe") && message.contains("../escape"), "{message}");
    assert!(!ws.path().join("out.jar").exists());
}

#[test]
fn assembly_validates_flags_and_target_before_install() {
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    fs::write(root.join("scpk.yaml"), "name: sample\nscala: none\n").unwrap();
    for args in [
        &["--app", "--assembly"][..],
        &["--sources", "--assembly"],
        &["--assembly", "sample", "other"],
        &["--app", "--merge", "**=first"],
        &["--exclude", "*.txt"],
        &["--assembly", "--merge", "*.txt=unknown"],
        &["--assembly", "--merge", "bad"],
        &["--assembly", "--exclude", "["],
        &["--assembly", "--system", "unknown"],
        &["--assembly", "sample", "-F", "!sample"],
    ] {
        assert_eq!(package(root, args, 2)["error"]["kind"], "usage", "{args:?}");
    }
    assert!(!root.join("scpk-lock.yaml").exists());
}

#[test]
fn assembly_reuses_verified_output_but_checks_locked_bytes_before_rebuilding() {
    if !prerequisites() {
        return;
    }
    let (ws, server) = assembly_workspace(&[("data.txt", "dependency")]);
    let root = ws.path();
    let args = ["--assembly", "-o", "out.jar"];
    let first = package(root, &args, 0);

    // Only change this fixture server's cached artifact. Keeping its size
    // unchanged avoids a restore that would mask an assembly-time read.
    let url = server.url(crate::support::HELLO_JAR_PATH);
    let cached = scpk_fs::cache::cache_path(&crate::test_cache::coursier_cache(), &url, None).unwrap();
    let bytes = fs::read(&cached).unwrap();
    fs::write(&cached, vec![0; bytes.len()]).unwrap();
    let hit = package(root, &args, 0);
    let miss = package(root, &["--assembly", "-o", "out.jar", "--main", "Changed"], 1);
    fs::write(&cached, bytes).unwrap();

    assert!(statuses(&hit).contains(&("sample@jvm#package".into(), "upToDate".into())));
    assert_eq!(hit["artifacts"], first["artifacts"]);
    let error = miss["error"]["message"].as_str().unwrap();
    assert!(error.contains("com.example:hello") && error.contains("differs from the lockfile"), "{error}");
    assert_eq!(scpk_fs::fs_util::sha256_file(&root.join("out.jar")).unwrap(), first["artifacts"][0]["sha256"]);
}

#[test]
fn assembly_keeps_versioned_entries_when_identical_base_copies_collapse() {
    if !prerequisites() {
        return;
    }
    let (ws, _server) = assembly_workspace(&[
        ("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nMulti-Release: true\r\n\r\n"),
        ("data.txt", "base"),
        ("META-INF/versions/17/data.txt", "override"),
    ]);
    let root = ws.path();
    let resources = root.join("src/main/resources");
    fs::create_dir_all(&resources).unwrap();
    fs::write(resources.join("data.txt"), "base").unwrap();
    package(root, &["--assembly", "-o", "out.jar"], 0);
    let files = entries(&root.join("out.jar"));
    assert_eq!(files["data.txt"], b"base");
    assert_eq!(files["META-INF/versions/17/data.txt"], b"override");
    assert_eq!(
        files["META-INF/MANIFEST.MF"],
        b"Manifest-Version: 1.0\r\nImplementation-Title: sample\r\nMulti-Release: true\r\n\r\n"
    );

    // An explicitly selected, different base still cannot be shadowed.
    fs::write(resources.join("data.txt"), "different").unwrap();
    let rejected = package(root, &["--assembly", "--merge", "data.txt=first"], 1);
    assert!(rejected["error"]["message"].as_str().unwrap().contains("conflicts with"));
}

#[test]
fn assembly_prevents_accidental_multi_release_overrides() {
    if !prerequisites() {
        return;
    }
    for (flag, expected) in [("false", "inactive"), ("true", "conflicts with")] {
        let manifest = format!("Manifest-Version: 1.0\r\nMulti-Release: {flag}\r\n\r\n");
        let (ws, _server) =
            assembly_workspace(&[("META-INF/MANIFEST.MF", &manifest), ("META-INF/versions/17/data.txt", "override")]);
        let resources = ws.path().join("src/main/resources");
        fs::create_dir_all(&resources).unwrap();
        fs::write(resources.join("data.txt"), "app").unwrap();
        let rejected = package(ws.path(), &["--assembly"], 1);
        let message = rejected["error"]["message"].as_str().unwrap();
        assert!(message.contains(expected) && message.contains("META-INF/versions/17/data.txt"), "{message}");
    }
}

#[cfg(unix)]
#[test]
fn app_stages_inside_output_when_parent_is_read_only() {
    use std::os::unix::fs::PermissionsExt;
    if !prerequisites() {
        return;
    }
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    fs::write(root.join("scpk.yaml"), "name: sample\nscala: none\nmainClass: Main\n").unwrap();
    let parent = root.join("readonly");
    let dest = parent.join("dist");
    fs::create_dir_all(&dest).unwrap();
    let original = fs::metadata(&parent).unwrap().permissions();
    fs::set_permissions(&parent, fs::Permissions::from_mode(0o555)).unwrap();
    match tempfile::tempdir_in(&parent) {
        Ok(_) => {
            fs::set_permissions(&parent, original).unwrap();
            crate::support::skip("runner can create staging directories under a read-only parent");
            return;
        }
        Err(e) => assert_eq!(e.kind(), std::io::ErrorKind::PermissionDenied, "{e}"),
    }
    let args = ["--app", "--output-dir", "readonly/dist"];
    package(root, &args, 0);
    // A stale directory we cannot clean must not hide a successful publication.
    let stale = dest.join(".scpk-app-txn-stale");
    fs::create_dir(&stale).unwrap();
    fs::write(stale.join(".scpk-owner"), "scpk app v1\ninternal\n.scpk-app-txn-stale").unwrap();
    fs::set_permissions(&stale, fs::Permissions::from_mode(0o555)).unwrap();
    let updated = package(root, &["--app", "--output-dir", "readonly/dist", "--main", "Other"], 0);
    assert_eq!(updated["artifacts"][0]["distribution"]["mainClass"], "Other");
    assert!(stale.join(".scpk-owner").exists());
    fs::set_permissions(&stale, fs::Permissions::from_mode(0o700)).unwrap();
    let again = package(root, &["--app", "--output-dir", "readonly/dist", "--main", "Other"], 0);
    fs::set_permissions(&parent, original).unwrap();
    assert!(statuses(&again).contains(&("sample@jvm#package".into(), "upToDate".into())));
    assert_eq!(
        entries(&dest.join("app.jar"))["META-INF/MANIFEST.MF"],
        b"Manifest-Version: 1.0\r\nImplementation-Title: sample\r\nMain-Class: Other\r\n\r\n"
    );
    assert!(
        fs::read_dir(&dest).unwrap().all(|e| !e.unwrap().file_name().to_string_lossy().starts_with(".scpk-app-txn-"))
    );
}
