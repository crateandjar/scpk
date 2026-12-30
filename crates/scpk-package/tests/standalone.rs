//! Exercise the public interface with ordinary files and no project or JVM.
use std::fs::{self, File};
use std::io::{self, Read};
use std::path::Path;

use scpk_package::{
    Application, Archive, ArchiveFormat, AssemblyOptions, DigestMismatch, FileRole, Implementation, Jar, RuntimeEntry,
    assembly,
};
use zip::ZipArchive;

fn read_entry(path: &Path, name: &str) -> io::Result<String> {
    let mut zip = ZipArchive::new(File::open(path)?)?;
    let mut text = String::new();
    zip.by_name(name)?.read_to_string(&mut text)?;
    Ok(text)
}

#[test]
fn package_files_without_a_workspace() -> io::Result<()> {
    let tmp = tempfile::tempdir()?;
    let root = tmp.path();
    let classes = root.join("compiled files");
    let sibling = root.join("sibling");
    let external = root.join("external");
    for dir in [&classes, &sibling, &external] {
        fs::create_dir(dir)?;
    }
    fs::write(classes.join("Main.class"), "bytecode")?;
    fs::write(sibling.join("order.txt"), "sibling")?;
    fs::write(external.join("order.txt"), "external")?;
    let dep = root.join("third party.jar");
    let demo = Implementation::new("demo", Some("0.0.1"), Some("dev.scpk"))?;
    let lib = Implementation::new("local", None, None)?;
    let digest = Jar::from_classes(&external, None, lib)?.write(&dep)?;
    let runtime = || {
        vec![
            RuntimeEntry::Classes { name: "local.jar".into(), dir: sibling.clone(), implementation: lib },
            RuntimeEntry::Jar { key: "dep", source: dep.clone(), digest: &digest },
        ]
    };
    let mut sources = Jar::sources(demo);
    fs::write(root.join("Main.scala"), "object Main")?;
    sources.add_file(root, root.join("Main.scala"))?;
    let src = root.join("sources.jar");
    sources.write(&src)?;
    assert_eq!(read_entry(&src, "Main.scala")?, "object Main");

    let mut inputs = vec![RuntimeEntry::Classes { name: "demo".into(), dir: classes.clone(), implementation: demo }];
    inputs.extend(runtime());
    let rules =
        assembly::Rules::new(&AssemblyOptions { merge: vec!["order.txt=first".into()], ..Default::default() }).unwrap();
    let assembly = root.join("all.jar");
    rules.plan(demo, Some("Main"), "linux-x86_64", inputs)?.write(&assembly)?;
    assert_eq!(read_entry(&assembly, "order.txt")?, "sibling");
    assert_eq!(read_entry(&assembly, "Main.class")?, "bytecode");

    let app = || Application::plan("demo", demo, "Main", &["-Xmx128m".into()], &classes, runtime());
    let dest = root.join("dist");
    let publish = || app()?.write_directory(&dest, "demo", "linux-x86_64");
    let result = publish()?;
    assert!(result.changed);
    assert_eq!(result.distribution.classpath, ["lib/0000-local.jar", "lib/0001-third_party.jar"]);
    let manifest = read_entry(&dest.join("app.jar"), "META-INF/MANIFEST.MF")?;
    assert!(manifest.contains("Class-Path: lib/0000-local.jar lib/0001-third_party.jar"));
    let cached = publish()?;
    assert!(!cached.changed);
    assert_eq!(cached.distribution.files, result.distribution.files);
    let files = &result.distribution.files;
    assert_eq!(
        files.iter().map(|file| file.role).collect::<Vec<_>>(),
        [
            FileRole::Application,
            FileRole::Workspace,
            FileRole::Dependency,
            FileRole::JvmOptions,
            FileRole::UnixLauncher,
            FileRole::WindowsLauncher,
        ]
    );
    assert_eq!(files[2].sha256, digest);
    assert!(app()?.write_directory(&dest, "other", "linux-x86_64").is_err());

    for format in [ArchiveFormat::Zip, ArchiveFormat::TarGz] {
        let archive = Archive::new("demo", Some("1"), format, "linux-x86_64").unwrap();
        let path = root.join(archive.filename());
        let unrelated = root.join("unrelated");
        fs::write(&unrelated, "user data")?;
        let error = archive.write(&unrelated, app()?).unwrap_err();
        assert!(error.to_string().contains("refusing to overwrite"));
        assert_eq!(fs::read_to_string(&unrelated)?, "user data");

        let expected = archive.write(&path, app()?)?;
        assert_eq!(archive.write(&path, app()?)?, expected);
        let original = fs::read(&path)?;
        if format == ArchiveFormat::Zip {
            let mut zip = ZipArchive::new(File::open(&path)?)?;
            let names = zip.file_names().collect::<Result<Vec<_>, _>>()?;
            assert_eq!(names.iter().filter(|name| !name.ends_with('/')).count(), files.len());
            for file in files {
                let mut entry = zip.by_name(&format!("{}/{}", archive.root, file.path))?;
                assert_eq!(entry.unix_mode().unwrap() & 0o777, u32::from_str_radix(&file.mode, 8).unwrap());
                let mut data = Vec::new();
                entry.read_to_end(&mut data)?;
                assert_eq!(scpk_fs::fs_util::sha256_hex(&data), file.sha256);
            }
        }
        fs::write(&dep, b"tampered")?;
        let error = archive.write(&path, app()?).unwrap_err();
        assert_eq!(error.downcast::<DigestMismatch>().unwrap().0, "dep");
        assert_eq!(fs::read(&path)?, original);
        fs::copy(dest.join("lib").join("0001-third_party.jar"), &dep)?;
    }
    Ok(())
}

#[test]
fn reject_unsafe_metadata_without_cli_validation() -> io::Result<()> {
    let tmp = tempfile::tempdir()?;
    let dir = tmp.path();
    let demo = Implementation::new("demo", None, None)?;
    for name in [
        "../outside",
        "/outside",
        r"..\outside",
        "x:y",
        "two words",
        "",
        ".",
        "..",
        "con",
        "NuL.txt",
        "com1",
        "server.",
    ] {
        assert!(Application::plan(name, demo, "Main", &[], dir, vec![]).is_err());
    }
    for name in ["console", "com10"] {
        Application::plan(name, demo, "Main", &[], dir, vec![])?;
    }
    let injected = "Main\r\nClass-Path: outside.jar";
    assert!(Implementation::new(injected, None, None).is_err());
    assert!(Implementation::new("demo", Some(injected), None).is_err());
    assert!(Implementation::new("demo", None, Some(injected)).is_err());
    assert!(Jar::from_classes(dir, Some(injected), demo).is_err());
    let rules = assembly::Rules::new(&AssemblyOptions::default()).unwrap();
    assert!(rules.plan(demo, Some(injected), "linux-x86_64", vec![]).is_err());
    assert!(Application::plan("demo", demo, injected, &[], dir, vec![]).is_err());
    Ok(())
}
