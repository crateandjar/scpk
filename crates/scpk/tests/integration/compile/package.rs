//! JVM packaging shares the compile suite's fixtures, prerequisites and daemon.
use std::collections::BTreeMap;
use std::fs;
use std::io::Read;
use std::path::Path;
use std::process::Command;

use serde_json::Value;
use zip::ZipArchive;

use super::{compiled_app, prerequisites, scpk, statuses};

fn package(dir: &Path, args: &[&str], code: i32) -> Value {
    let result = scpk(dir).args(["package", "--json"]).args(args).assert().code(code);
    let doc: Value = serde_json::from_slice(&result.get_output().stdout).unwrap();
    assert_eq!(doc["ok"], code == 0, "{doc}");
    doc
}

fn entries(path: &Path) -> BTreeMap<String, Vec<u8>> {
    let mut jar = ZipArchive::new(fs::File::open(path).unwrap()).unwrap();
    let mut entries = BTreeMap::new();
    for i in 0..jar.len() {
        let mut file = jar.by_index(i).unwrap();
        if i == 0 {
            assert_eq!(file.name().unwrap(), "META-INF/MANIFEST.MF");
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
    assert_eq!(files["META-INF/MANIFEST.MF"], b"Manifest-Version: 1.0\r\nMain-Class: app.Main\r\n\r\n");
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
              System.out.println(42);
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
    assert_eq!(String::from_utf8_lossy(&result.stdout).trim(), "42");
    let log = fs::read_to_string(root.join(".scpk/runs/latest.ndjson")).unwrap();
    assert_eq!(log.matches("run.start").count(), 1);
    assert_eq!(log.matches("run.end").count(), 1);
    assert!(log.contains("\"command\":\"package\""));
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
