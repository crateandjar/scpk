//! Compile a main program or REPL and prepare its command. Preparation never
//! starts the program. Callers choose whether to inspect, spawn or exec it.

use std::path::Path;
use std::process::Command;

use scpk_build::{console, testing, toolchain::Toolchain};
use scpk_model::graph::Graph;
use scpk_model::workspace;

use crate::build::{BuildOutcome, Execution, Failure, Message};
use crate::prepare::ImplicitInstall;
use crate::{CommandError, InstallError, InstallReport, query};

#[derive(Debug)]
pub enum Program {
    /// Omit the class to use the module's configured main class.
    Main {
        class: Option<String>,
    },
    Console {
        tests: bool,
    },
}

#[derive(Debug, Default)]
pub struct Request {
    pub target: Option<String>,
    pub frozen: bool,
    /// Suppress managed IDE writes for a command-only preview.
    pub preview: bool,
    pub jvm_options: Vec<String>,
    pub debug: Option<DebugConnection>,
    pub args: Vec<String>,
}

pub struct Report<'a> {
    pub install: InstallReport,
    pub outcome: Outcome<'a>,
}

pub enum Outcome<'a> {
    Ready(Launch),
    CompilationFailed(BuildOutcome<'a>),
}

pub struct Launch {
    pub namespace: String,
    pub command: Command,
}

#[derive(Debug, Clone, Copy)]
pub enum DebugConnection {
    Listen(u16),
    Connect(u16),
}

pub(crate) fn jvm_options(mut options: Vec<String>, debug: Option<DebugConnection>) -> Vec<String> {
    if let Some(connection) = debug {
        options.push(match connection {
            DebugConnection::Listen(port) => testing::jdwp_option(port),
            DebugConnection::Connect(port) => {
                format!("-agentlib:jdwp=transport=dt_socket,server=n,suspend=y,address=127.0.0.1:{port}")
            }
        });
    }
    options
}

pub(crate) fn require_jvm(v: &scpk_model::workspace::Variant) -> Result<(), CommandError> {
    if v.platform != scpk_model::platform::Platform::Jvm {
        return Err(CommandError::usage(format!("IDE execution requires a JVM variant, got {}", v.id)));
    }
    Ok(())
}

/// Select one variant, intersect it with the caller's filters, install the
/// workspace and compile the runtime classpath before constructing the JVM command.
pub fn prepare<'a>(
    start: &Path,
    filters: &[String],
    program: Program,
    request: Request,
    mut execution: Execution<'a>,
) -> Result<Report<'a>, Failure> {
    let ws = workspace::load(start).map_err(CommandError::from)?;
    let graph = Graph::build(&ws).map_err(CommandError::from)?;
    let setup = ImplicitInstall::check(&ws, request.frozen, execution.cancelled(), None)?;
    let (name, verb, tests) = match program {
        Program::Main { .. } => ("run", "run", false),
        Program::Console { tests } => ("console", "start a console for", tests),
    };
    let id = query::select_single_variant(&ws, &graph, request.target, filters, start, verb)
        .map_err(|error| setup.failure(error))?;
    let variant = ws.variant(&id).expect("selected ids exist");
    if matches!(request.debug, Some(DebugConnection::Connect(_))) {
        require_jvm(variant)?;
    }
    let usage = |error| setup.failure(InstallError::Usage(error));
    let main = match &program {
        Program::Main { class } => Some(testing::required_main_class(variant, class.as_deref()).map_err(usage)?),
        Program::Console { .. } => {
            console::validate_console(variant).map_err(usage)?;
            None
        }
    };
    let (lock, _, install) = setup.finish(&graph, request.preview, Default::default())?;
    execution.emit(Message::Prepared { install: &install, test_dep_notice: None });
    let tc = Toolchain::new(&ws, &lock)?;
    if let Some(outcome) = execution.compile_for_launch(&tc, &graph, &id, tests, name)? {
        return Ok(Report { install, outcome: Outcome::CompilationFailed(outcome) });
    }
    let jvm_options = jvm_options(request.jvm_options, request.debug);
    let command = match main {
        Some(main) => testing::main_command(
            &tc,
            variant,
            main,
            &jvm_options,
            &request.args,
            execution.launch_observer.as_ref().filter(|_| !request.preview),
        )?,
        None => {
            let options = console::ConsoleOptions { tests, extra_jvm_options: &jvm_options, args: &request.args };
            console::console_command(&tc, variant, &options)?
        }
    };
    Ok(Report { install, outcome: Outcome::Ready(Launch { namespace: id, command }) })
}
