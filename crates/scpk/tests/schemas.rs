//! Verify checked-in schemas using the CLI and its application API.

use std::fs;
use std::path::Path;

use assert_cmd::Command;

#[test]
fn committed_schemas_are_up_to_date() {
    let config = tempfile::NamedTempFile::new().unwrap();
    let aot = tempfile::tempdir().unwrap();
    for (kind, file) in [
        ("workspace", "workspace.json"),
        ("module", "module.json"),
        ("single-module", "single-module.json"),
        ("user-config", "user-config.json"),
    ] {
        let out = Command::cargo_bin("scpk")
            .unwrap()
            .args(["-C", "tests/fixtures/basic", "schema", kind])
            .current_dir(env!("CARGO_MANIFEST_DIR"))
            .env("SCPK_CONFIG", config.path())
            .env("SCPK_AOT_DIR", aot.path())
            .assert()
            .success();
        let generated = std::str::from_utf8(&out.get_output().stdout).unwrap();
        let committed = fs::read_to_string(Path::new(env!("CARGO_MANIFEST_DIR")).join("../../schema").join(file))
            .unwrap_or_else(|e| panic!("cannot read schema/{file}: {e}"));
        assert!(
            generated == committed,
            "schema/{file} is stale; regenerate with `cargo run -- schema {kind} > schema/{file}`"
        );
    }
}

#[test]
fn committed_cli_contracts_are_up_to_date() {
    let root = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../schema/api");
    for (name, schema) in scpk_api::contracts::schemas() {
        let committed = fs::read_to_string(root.join(name)).unwrap();
        let generated = format!("{}\n", serde_json::to_string_pretty(&schema).unwrap());
        assert_eq!(committed, generated, "schema/api/{name} is stale, run mise run schemas");
    }
}
