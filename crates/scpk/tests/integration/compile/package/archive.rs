//! Release archives must remain relocatable and independent of existing app directories.
use std::fs::{self, File};
use std::path::Path;
use std::process::Command;

use flate2::read::GzDecoder;
use scpk_fs::fs_util::sha256_file;
use zip::ZipArchive;

use super::{assembly_workspace, compiled_app, package, prerequisites, statuses, zip_entries};

#[test]
fn archive_rejects_invalid_flags_before_install() {
    let ws = tempfile::tempdir().unwrap();
    fs::write(ws.path().join("scpk.yaml"), "name: sample\nscala: none\nmainClass: Main\n").unwrap();
    for args in [
        &["--archive", "zip"][..],
        &["--assembly", "--archive", "zip"],
        &["--app", "--archive", "tar"],
        &["--app", "--archive", "tar.gz", "--sources"],
        &["--app", "--archive", "zip", "--output-dir", "dist", "-o", "app.zip"],
        &["--app", "--archive", "zip", "--system", "unknown"],
        &["--app", "--archive", "zip", "-F", "!sample"],
    ] {
        assert_eq!(package(ws.path(), args, 2)["error"]["kind"], "usage", "{args:?}");
    }
    fs::write(ws.path().join("scpk.yaml"), "name: sample\nscala: none\nmainClass: Main\nversion: '../escape'\n")
        .unwrap();
    let invalid = package(ws.path(), &["--app", "--archive", "tar.gz", "-o", "safe.tar.gz"], 2);
    assert_eq!(invalid["error"]["kind"], "config");
    assert!(!ws.path().join("safe.tar.gz").exists());
    assert!(!ws.path().join("scpk-lock.yaml").exists());
}

fn extract(path: &Path, dir: &Path, format: &str) {
    let file = File::open(path).unwrap();
    if format == "zip" {
        let mut zip = ZipArchive::new(file).unwrap();
        for i in 0..zip.len() {
            let entry = zip.by_index(i).unwrap();
            assert_eq!(entry.last_modified().unwrap().year(), 1980);
            let mode = if entry.is_dir() || entry.name().unwrap().ends_with("/bin/server") { 0o755 } else { 0o644 };
            assert_eq!(entry.unix_mode().unwrap() & 0o777, mode, "{}", entry.name().unwrap());
        }
        zip.extract(dir).unwrap();
    } else {
        let decoder = GzDecoder::new(file);
        assert_eq!(decoder.header().unwrap().mtime(), 0);
        let mut tar = tar::Archive::new(decoder);
        for entry in tar.entries().unwrap() {
            let mut entry = entry.unwrap();
            let header = entry.header();
            assert_eq!(header.uid().unwrap(), 0);
            assert_eq!(header.gid().unwrap(), 0);
            assert_eq!(header.mtime().unwrap(), 0);
            let mode =
                if header.entry_type().is_dir() || entry.path().unwrap().ends_with(Path::new("bin").join("server")) {
                    0o755
                } else {
                    0o644
                };
            assert_eq!(header.mode().unwrap(), mode);
            assert!(entry.unpack_in(dir).unwrap());
        }
    }
}

#[test]
fn archives_reproduce_and_launch_without_build_metadata() {
    if !prerequisites() {
        return;
    }
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    fs::write(
        root.join("scpk.yaml"),
        "name: server\nscala: none\nversion: 1.2.0\njvmOptions: ['-Ddemo=hello world']\n",
    )
    .unwrap();
    let java = root.join("src/main/java");
    fs::create_dir_all(&java).unwrap();
    fs::write(
        java.join("Main.java"),
        r#"public class Main {
        public static void main(String[] args) {
            System.out.println(System.getProperty("demo") + " " + args.length + " " + args[0]);
        }
    }"#,
    )
    .unwrap();
    let managed = root.join(".scpk/out/server@jvm/package");
    let dist = managed.join("app");
    fs::create_dir_all(dist.join(".scpk-app-txn-stale")).unwrap();
    fs::write(dist.join("secret"), "private").unwrap();
    fs::write(dist.join(".scpk-app.json"), "unrelated").unwrap();
    let host = scpk_jvm::jdk::host().system.as_str();
    for format in ["zip", "tar.gz"] {
        let args = ["--app", "--main", "Main", "--archive", format];
        let first = package(root, &args, 0);
        let file = managed.join(format!("server-1.2.0-{host}.{format}"));
        let item = &first["artifacts"][0];
        assert_eq!(first["artifacts"].as_array().unwrap().len(), 1);
        assert_eq!(item["kind"], "archive");
        assert_eq!(item["variant"], "server@jvm");
        assert_eq!(item["archive"], serde_json::json!({"root":"server-1.2.0","format":format,"system":host}));
        assert_eq!(item["sha256"], sha256_file(&file).unwrap());
        assert_eq!(item["size"], fs::metadata(&file).unwrap().len());
        assert_eq!(Path::new(item["path"].as_str().unwrap()).canonicalize().unwrap(), file.canonicalize().unwrap());
        let again = package(root, &args, 0);
        assert_eq!(first["artifacts"], again["artifacts"]);
        assert!(statuses(&again).contains(&("server@jvm#package".into(), "upToDate".into())));
        let custom = format!("my output/renamed.{format}");
        let mut override_args = args.to_vec();
        override_args.extend(["--frozen", "-o", &custom]);
        package(root, &override_args, 0);
        let output = root.join(&custom);
        assert_eq!(fs::read(&output).unwrap(), fs::read(&file).unwrap());

        let unpacked = root.join(format!("extracted {format}"));
        fs::create_dir(&unpacked).unwrap();
        extract(&output, &unpacked, format);
        assert_eq!(fs::read_dir(&unpacked).unwrap().count(), 1);
        let base = unpacked.join("server-1.2.0");
        assert_eq!(fs::read_dir(&base).unwrap().count(), 4);
        assert_eq!(fs::read_dir(base.join("bin")).unwrap().count(), 2);
        assert_eq!(fs::read_dir(base.join("lib")).unwrap().count(), 0);
        let launcher = base.join("bin").join(if cfg!(windows) { "server.bat" } else { "server" });
        let run = Command::new(launcher).current_dir(root).args(["two words", "last"]).output().unwrap();
        assert!(run.status.success(), "{}", String::from_utf8_lossy(&run.stderr));
        assert_eq!(String::from_utf8_lossy(&run.stdout).trim(), "hello world 2 two words");

        // Preserve the ownership marker but change the bytes to force a rebuild.
        let mut bytes = fs::read(&output).unwrap();
        if format == "zip" {
            bytes[10] ^= 1;
        } else {
            bytes[4] ^= 1;
        }
        fs::write(&output, bytes).unwrap();
        package(root, &override_args, 0);
        assert_eq!(fs::read(&output).unwrap(), fs::read(&file).unwrap());

        fs::write(&output, "user file").unwrap();
        let denied = package(root, &override_args, 1);
        assert!(denied["error"]["message"].as_str().unwrap().contains("refusing to overwrite"));
        assert_eq!(fs::read(output).unwrap(), b"user file");
    }
    assert_eq!(fs::read(dist.join(".scpk-app.json")).unwrap(), b"unrelated");
    assert_eq!(fs::read(dist.join("secret")).unwrap(), b"private");
}

#[test]
fn archive_includes_runtime_jars_and_tracks_workspace_changes() {
    if !prerequisites() {
        return;
    }
    let ws = compiled_app();
    let root = ws.path();
    let args = ["app", "--app", "--archive", "zip", "--frozen", "-o", "release.zip"];
    let first = package(root, &args, 0);
    let file = root.join("release.zip");
    let files = zip_entries(&file, "app/");
    assert!(files.contains_key("app/app.jar"));
    assert!(files.keys().any(|k| k.starts_with("app/lib/") && k.contains("-util_3.jar")));
    assert!(files.keys().any(|k| k.contains("cats-core")));
    assert!(!files.keys().any(|k| k.contains("munit")));
    let resources = root.join("modules/util/src/main/resources");
    fs::create_dir_all(&resources).unwrap();
    fs::write(resources.join("version.txt"), "new").unwrap();
    let changed = package(root, &args, 0);
    assert_ne!(first["artifacts"][0]["sha256"], changed["artifacts"][0]["sha256"]);
    assert_eq!(sha256_file(&file).unwrap(), changed["artifacts"][0]["sha256"]);
}

#[test]
fn archive_preserves_last_good_output_on_dependency_failure() {
    if !prerequisites() {
        return;
    }
    let (ws, server) = assembly_workspace(&[("data.txt", "dependency")]);
    let root = ws.path();
    let url = server.url(crate::support::HELLO_JAR_PATH);
    let cached = scpk_fs::cache::cache_path(&crate::test_cache::coursier_cache(), &url, None).unwrap();
    for format in ["zip", "tar.gz"] {
        let file = format!("release.{format}");
        let args = |main| ["--app", "--archive", format, "-o", file.as_str(), "--main", main];
        let first = package(root, &args("Main"), 0);
        let bytes = fs::read(&cached).unwrap();
        fs::write(&cached, vec![0; bytes.len()]).unwrap();
        let hit = package(root, &args("Main"), 0);
        let miss = package(root, &args("Changed"), 1);
        fs::write(&cached, bytes).unwrap();
        assert_eq!(hit["artifacts"], first["artifacts"]);
        let message = miss["error"]["message"].as_str().unwrap();
        assert!(message.contains("com.example:hello") && message.contains("differs from the lockfile"), "{message}");
        assert_eq!(sha256_file(&root.join(file)).unwrap(), first["artifacts"][0]["sha256"]);
    }
}
