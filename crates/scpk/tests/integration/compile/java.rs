//! Java-only targets still use Zinc, including its persisted and upstream analyses.
use super::{Command, cold_compile_json, compile_json, fs, prerequisites, reasons, scpk, statuses};
use serde_json::{Value, json};

#[test]
fn plain_java_reuses_zinc_and_packages_only_project_classes() {
    if !prerequisites() {
        return;
    }
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    let main = root.join("src/main/java");
    let test = root.join("src/test/java");
    fs::create_dir_all(&main).unwrap();
    fs::create_dir_all(&test).unwrap();
    fs::write(root.join("scpk.yaml"), "name: app\nscala: none\nrelease: 17\nmainClass: App\ntestDependencies:\n  com.github.sbt:junit-interface: 0.13.3\n").unwrap();
    let api = |constant: i32, method: &str| {
        fs::write(
            main.join("Api.java"),
            format!("public class Api {{ public static final int C = {constant}; public static {method} }}"),
        )
        .unwrap();
    };
    api(1, "int value() { return 42; }");
    fs::write(
        main.join("App.java"),
        r#"public class App {
        public static void main(String[] args) { int n = Api.value(); System.out.print(Api.C + ":" + n); }
    }"#,
    )
    .unwrap();
    let other = main.join("Other.java");
    fs::write(&other, "class Other {}").unwrap();
    fs::write(
        test.join("ApiTest.java"),
        r#"public class ApiTest {
        @org.junit.Test public void testValue() { org.junit.Assert.assertEquals(42, Api.value()); }
    }"#,
    )
    .unwrap();
    scpk(root).arg("install").assert().success();
    let lock = fs::read_to_string(root.join("scpk-lock.yaml")).unwrap();
    assert!(!lock.contains("org.scala-lang:") && !lock.contains("boot:"), "{lock}");
    let out = root.join(".scpk/out/app@jvm");
    let args = ["--frozen", "--tests"];
    let (ok, first) = cold_compile_json(root, &args);
    assert!(ok, "{first}");
    assert_eq!(first["tasks"][0]["compiledSources"], 3);
    let (ok, hit) = cold_compile_json(root, &args);
    assert!(ok && statuses(&hit).iter().all(|(_, status)| status == "upToDate"), "{hit}");
    // Bypass only the Rust check. A new JVM must read both analyses and compile nothing.
    for file in ["fingerprint", "test-fingerprint"] {
        fs::remove_file(out.join(file)).unwrap();
    }
    let (ok, reused) = cold_compile_json(root, &args);
    assert!(ok, "{reused}");
    assert_eq!(reused["tasks"].as_array().unwrap().len(), 2);
    for task in reused["tasks"].as_array().unwrap() {
        assert_eq!(task["status"], "ok");
        assert_eq!(task["compiledSources"], 0, "{reused}");
    }
    let result = scpk(root).args(["test", "--frozen", "--json"]).assert().success();
    let doc: Value = serde_json::from_slice(&result.get_output().stdout).unwrap();
    assert_eq!(doc["tests"]["passed"], 1, "{doc}");
    api(1, "int value() { return 99; }");
    let (ok, body) = compile_json(root, &args);
    assert!(ok, "{body}");
    assert_eq!(body["tasks"][0]["compiledSources"], 1, "{body}");
    assert_eq!(body["tasks"][1]["compiledSources"], 0, "{body}");
    api(2, "int value() { return 99; }");
    let (ok, constant) = compile_json(root, &["--frozen"]);
    assert!(ok, "{constant}");
    assert_eq!(constant["tasks"][0]["compiledSources"], 2, "{constant}");
    scpk(root).args(["run", "--frozen"]).assert().success().stdout("2:99");

    let product = out.join("classes/Api.class");
    let analysis = out.join("analysis.zip");
    let before = (fs::read(&product).unwrap(), fs::read(&analysis).unwrap());
    api(2, r#"String value() { return "bad"; }"#);
    for build in [compile_json, cold_compile_json] {
        let (ok, failed) = build(root, &["--frozen"]);
        assert!(!ok && failed["diagnostics"][0]["file"] == "src/main/java/App.java", "{failed}");
        assert_eq!((fs::read(&product).unwrap(), fs::read(&analysis).unwrap()), before);
    }
    api(2, "int value() { return 100; }");
    fs::remove_file(other).unwrap();
    scpk(root).args(["package", "--assembly", "--frozen", "-o", "app.jar"]).assert().success();
    assert!(!out.join("classes/Other.class").exists());
    let jar = zip::ZipArchive::new(fs::File::open(root.join("app.jar")).unwrap()).unwrap();
    let mut classes: Vec<_> = jar.file_names().map(Result::unwrap).filter(|n| n.ends_with(".class")).collect();
    classes.sort();
    assert_eq!(classes, ["Api.class", "App.class"]);
    Command::new(scpk_jvm::worker::java().unwrap().path)
        .current_dir(root)
        .args(["-jar", "app.jar"])
        .assert()
        .success()
        .stdout("2:100");

    // Neither the worker's Scala library nor the Zinc API is on the project's classpath.
    fs::write(main.join("Leak.java"), "class Leak { scala.Tuple2<?,?> tuple; xsbti.Logger log; }").unwrap();
    let (ok, failed) = compile_json(root, &["--frozen"]);
    assert!(!ok, "{failed}");
    for package in ["scala", "xsbti"] {
        assert!(failed["diagnostics"].to_string().contains(package), "{failed}");
    }
}

#[test]
fn java_cache_is_independent_of_an_unrelated_scala_compiler() {
    if !prerequisites() {
        return;
    }
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    fs::write(root.join("scpk-workspace.yaml"), "modules: [app, other]\n").unwrap();
    for module in ["app", "other"] {
        let src = root.join(module).join("src/main/java");
        fs::create_dir_all(&src).unwrap();
        fs::write(src.join("Main.java"), "class Main {}").unwrap();
    }
    fs::write(root.join("app/scpk.yaml"), "scala: none\n").unwrap();
    let other = root.join("other/scpk.yaml");
    fs::write(&other, "scala: 2.13.18\n").unwrap();
    let (ok, doc) = compile_json(root, &[]);
    assert!(ok, "{doc}");
    // This Scala target currently contains only Java. It still owns its compiler.
    assert!(fs::read_to_string(root.join("scpk-lock.yaml")).unwrap().contains("scala-compiler@2.13.18"));
    fs::write(&other, "scala: 3.9.0\n").unwrap();
    fs::write(root.join("other/src/main/java/Api.scala"), "object Api { def main = new Main }").unwrap();
    let (ok, doc) = compile_json(root, &[]);
    assert!(ok, "{doc}");
    assert_eq!(reasons(&doc, "app@jvm#compile"), &json!([{"kind":"cacheHit"}]));
    let lock = fs::read_to_string(root.join("scpk-lock.yaml")).unwrap();
    assert!(lock.contains("scala-compiler@3.9.0") && !lock.contains("scala-compiler@2.13.18"));
}

#[test]
fn java_only_rejects_scala_sources_before_starting_a_worker() {
    if !prerequisites() {
        return;
    }
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    fs::write(root.join("scpk-workspace.yaml"), "modules: [app]\n").unwrap();
    let src = root.join("app/src/main/scala");
    fs::create_dir_all(&src).unwrap();
    fs::write(root.join("app/scpk.yaml"), "scala: none\n").unwrap();
    fs::write(src.join("Oops.scala"), "object Oops").unwrap();
    let (ok, doc) = cold_compile_json(root, &[]);
    assert!(!ok, "{doc}");
    let message = crate::support::error_message(&doc, "command");
    for part in
        ["app@jvm#compile", "app/src/main/scala/Oops.scala", "scala: none", "set a Scala version in app/scpk.yaml"]
    {
        assert!(message.contains(part), "{message}");
    }
    assert!(!root.join(".scpk/logs/worker.log").exists());
}
