//! Command-line interface: top-level dispatch, error mapping, and shared CLI helpers.

mod args;
mod build;
mod cache;
mod deps;
mod events;
mod monitor;
mod query;
mod render;

use std::io;
use std::path::Path;
use std::process::ExitCode;

use clap::Parser;

use args::{Cli, Command};
use scpk_api::build::{Mode, emit_github_failure};
use scpk_api::{CommandError, ErrorKind, launch};

/// Exit codes: 0 success, 1 the command failed (including writing its output), 2 invalid
/// configuration or usage.
pub fn main() -> ExitCode {
    let cli = Cli::parse();
    let json = cli.json;
    let is_ci = matches!(cli.command, Command::Ci { .. });
    let dir = cli.dir.clone();
    match scpk_api::with_lock_wait_listener(|message| eprintln!("{message}"), || run(cli)) {
        Ok(()) => ExitCode::SUCCESS,
        Err(Failure::Report(error)) => {
            if json {
                let doc = scpk_api::contracts::ErrorResponse::new(&error);
                render::print_json(&doc).unwrap_or_else(render::report_write_error);
            } else {
                let github = is_ci && Mode::detect(false) == Mode::Github;
                if let Some(diags) = &error.diagnostics {
                    eprintln!("{diags}");
                } else {
                    eprintln!("error: {}", error.message);
                }
                if github {
                    emit_github_failure(&error, &ci_repo_prefix(dir.as_deref()));
                }
            }
            ExitCode::from(error_exit(error.kind))
        }
        Err(Failure::Silent) => ExitCode::FAILURE,
        Err(Failure::Exit(code)) => ExitCode::from(code),
        // A closed pipe (`scpk ls | head`) is not an error.
        Err(Failure::Output(e)) if e.kind() == io::ErrorKind::BrokenPipe => ExitCode::SUCCESS,
        Err(Failure::Output(e)) => {
            render::report_write_error(e);
            ExitCode::FAILURE
        }
    }
}

fn error_exit(kind: ErrorKind) -> u8 {
    match kind {
        ErrorKind::Config | ErrorKind::Usage => 2,
        ErrorKind::Command => 1,
    }
}

pub(super) enum Failure {
    Report(CommandError),
    /// Failed, and the reporter already said why: exit code 1, nothing more to print.
    Silent,
    /// Pass through a reported error or child process exit code.
    Exit(u8),
    /// Writing to stdout failed.
    Output(io::Error),
}

impl Failure {
    fn usage(message: String) -> Self {
        Self::Report(CommandError::usage(message))
    }

    fn command(message: String) -> Self {
        Self::Report(CommandError::new(message))
    }
}

impl From<scpk_api::InstallError> for Failure {
    fn from(e: scpk_api::InstallError) -> Self {
        Self::Report(e.into())
    }
}

impl From<io::Error> for Failure {
    fn from(e: io::Error) -> Self {
        Failure::Output(e)
    }
}

impl From<scpk_api::workspace::WorkspaceError> for Failure {
    fn from(failure: scpk_api::workspace::WorkspaceError) -> Self {
        if let Some(context) = failure.context {
            eprintln!("error: {context}");
        }
        Failure::Report(failure.error)
    }
}

impl From<scpk_api::deps::DepsError> for Failure {
    fn from(e: scpk_api::deps::DepsError) -> Self {
        if let scpk_api::deps::DepsError::ConversionConfig { context, .. } = &e {
            eprintln!("error: {context}");
        }
        Self::Report(e.into())
    }
}

fn run(cli: Cli) -> Result<(), Failure> {
    use scpk_api::build::{Operation, TestRequest};
    let use_daemon = !cli.no_daemon && scpk_api::daemon::enabled();
    if cli.ide_events_v1.is_some()
        && !matches!(
            &cli.command,
            Command::Compile { .. } | Command::Test(_) | Command::Package { .. } | Command::Run(_)
        )
    {
        return Err(Failure::usage("IDE events support compile, test, package and run".into()));
    }
    let invocation = || events::Invocation::new(use_daemon, cli.ide_events_v1.as_deref());
    let cwd = std::env::current_dir().map_err(|e| Failure::usage(e.to_string()))?;
    let start = match &cli.dir {
        Some(d) => cwd.join(d),
        None => cwd,
    };
    match cli.command {
        Command::Init { path, name, scala, workspace } => deps::init(&start, cli.json, path, name, scala, workspace),
        Command::Convert { to } => deps::convert(&start, &cli.filter, cli.json, to),
        Command::Import { from } => deps::import(&start, &cli.filter, cli.json, from),
        Command::Schema { file } => deps::schema(file),
        Command::Ls => query::ls(&start, &cli.filter, cli.json),
        Command::Config { action, targets } => query::config(&start, &cli.filter, cli.json, action, targets),
        Command::Install { lock_graphs, frozen, verify, systems, all_systems, reset_systems } => {
            let systems = if all_systems {
                scpk_api::InstallSystems::All
            } else if systems.is_empty() {
                scpk_api::InstallSystems::Host
            } else {
                scpk_api::InstallSystems::Also(systems)
            };
            deps::install_cmd(
                &start,
                cli.json,
                scpk_api::InstallRequest {
                    lock_graphs,
                    explain_evictions: cli.json,
                    frozen,
                    verify,
                    systems,
                    reset_systems,
                },
            )
        }
        Command::Ide { target } => build::ide(&start, &cli.filter, cli.json, target),
        Command::Compile { targets, tests, frozen } => {
            let mut selectors = cli.filter;
            selectors.extend(targets);
            build::execute(&start, &selectors, cli.json, Operation::Compile { tests, frozen }, invocation()?)
        }
        Command::Package {
            mut targets,
            app,
            archive,
            assembly,
            merge,
            exclude,
            system,
            sources,
            main,
            output,
            output_dir,
            frozen,
        } => {
            let mut selectors = cli.filter;
            if app && assembly {
                return Err(Failure::usage("--app and --assembly are mutually exclusive".into()));
            }
            if archive.is_some() && !app {
                return Err(Failure::usage("--archive requires --app".into()));
            }
            if !assembly && (!merge.is_empty() || !exclude.is_empty()) {
                return Err(Failure::usage("--merge and --exclude require --assembly".into()));
            }
            let runtime = if app || assembly {
                if targets.len() > 1 {
                    return Err(Failure::usage("--app and --assembly each take a single target".into()));
                }
                Some(scpk_api::build::RuntimeOptions {
                    target: targets.pop(),
                    system,
                    archive: archive.transpose().map_err(Failure::usage)?.map(Into::into),
                    assembly: assembly.then_some(scpk_api::build::AssemblyOptions { merge, exclude }),
                })
            } else {
                if system.is_some() {
                    return Err(Failure::usage("--system requires --app or --assembly".into()));
                }
                selectors.extend(targets);
                None
            };
            let options = scpk_api::build::PackageOptions { sources, main, output, output_dir, runtime };
            build::execute(&start, &selectors, cli.json, Operation::Package { options, frozen }, invocation()?)
        }
        Command::Test(args) => {
            let mut selectors = cli.filter;
            selectors.extend(args.targets);
            let (exact_target, suites, tests) = match args.ide_case.as_slice() {
                [] => (None, args.suites, args.tests),
                [target, suite, name]
                    if !target.is_empty() && !suite.is_empty() && !suite.contains(['*', '?']) && !name.is_empty() =>
                {
                    (Some(target.clone()), vec![suite.clone()], vec![name.clone()])
                }
                _ => return Err(Failure::usage("expected an exact target, suite and case".into())),
            };
            let test = TestRequest {
                exact_target,
                suites,
                tests,
                suite_parallelism: args.suite_parallelism.map(u64::from),
                timeout_seconds: args.timeout,
                jvm_options: args.jvm_opts,
                debug: args
                    .debug
                    .map(launch::DebugConnection::Listen)
                    .or(args.ide_debug_connect.map(launch::DebugConnection::Connect)),
                frozen: args.frozen,
                framework_args: args.framework_args,
            };
            if args.print_command {
                build::preview_test(&start, &selectors, cli.json, test, invocation()?)
            } else {
                build::execute(&start, &selectors, cli.json, Operation::Test(test), invocation()?)
            }
        }
        Command::Ci { timeout } => {
            build::execute(&start, &cli.filter, cli.json, Operation::Ci { timeout_seconds: timeout }, invocation()?)
        }
        Command::Run(args) => build::launch(
            &start,
            &cli.filter,
            cli.json,
            launch::Program::Main { class: args.main },
            launch::Request {
                target: args.target,
                jvm_options: args.jvm_opts,
                debug: args
                    .debug
                    .map(launch::DebugConnection::Listen)
                    .or(args.ide_debug_connect.map(launch::DebugConnection::Connect)),
                frozen: args.frozen,
                args: args.args,
                preview: args.print_command,
            },
            invocation()?,
        ),
        Command::Console(args) => build::launch(
            &start,
            &cli.filter,
            cli.json,
            launch::Program::Console { tests: args.tests },
            launch::Request {
                target: args.target,
                jvm_options: args.jvm_opts,
                debug: args.debug.map(launch::DebugConnection::Listen),
                frozen: args.frozen,
                args: args.args,
                preview: false,
            },
            invocation()?,
        ),
        Command::Cache { action } => cache::run(&start, &cli.filter, cli.json, action),
        Command::Daemon { action } => build::daemon(cli.json, action),
        Command::Bsp => build::bsp(start, use_daemon),
        Command::Mcp => build::mcp(start, use_daemon),
        Command::Why { artifact, system, offline } => {
            query::why(&start, &cli.filter, cli.json, artifact, system, offline)
        }
        Command::Classpath { target, kind, frozen, system } => {
            query::classpath(&start, &cli.filter, cli.json, target, kind, frozen, system)
        }
        Command::Graph { format } => query::graph(&start, &cli.filter, cli.json, format),
        Command::Doctor => build::doctor(&start, cli.json),
        Command::Worktree { action } => build::worktree(&start, &cli.filter, cli.json, action),
        Command::Add { dependencies, scope, catalog, variant, no_install, dry_run } => {
            deps::add(&start, cli.filter, cli.json, dependencies, scope, catalog, variant, no_install, dry_run)
        }
        Command::Remove { dependencies, scope, variant, prune_catalog, no_install, dry_run } => {
            deps::remove(&start, cli.filter, cli.json, dependencies, scope, variant, prune_catalog, no_install, dry_run)
        }
        Command::Eject(args) => deps::eject(&start, cli.filter, cli.json, args),
        Command::Update(args) => deps::update(&start, cli.filter, cli.json, args),
        Command::Conflicts { .. } => deps::conflicts(&start, &cli.filter, cli.json),
        Command::Repair { pins, apply } => {
            reject_filter(&cli.filter, "repair")?;
            deps::repair(&start, pins, apply.as_deref(), cli.json)
        }
        Command::Deps { locked } => deps::inventory(&start, &cli.filter, cli.json, locked),
        Command::Candidates { id, pre, release_dates, limit } => deps::candidates(
            &start,
            &cli.filter,
            cli.json,
            &id,
            scpk_api::deps::CandidateOptions { pre, release_dates, limit },
        ),
        Command::Outdated { dependencies, pre, scheme } => {
            deps::outdated(&start, cli.filter, cli.json, dependencies, pre, scheme)
        }
        Command::Dedupe { dependencies, force, check, scheme, no_install, dry_run } => {
            deps::dedupe(&start, cli.filter, cli.json, dependencies, force, check, scheme, no_install, dry_run)
        }
    }
}

fn ci_repo_prefix(dir: Option<&Path>) -> String {
    let Ok(cwd) = std::env::current_dir() else { return String::new() };
    let start = match dir {
        Some(d) => cwd.join(d),
        None => cwd,
    };
    scpk_api::build::ci_repo_prefix(&start)
}

pub(super) fn reject_filter(filter: &[String], command: &str) -> Result<(), Failure> {
    if filter.is_empty() {
        Ok(())
    } else {
        Err(Failure::usage(format!("`--filter` (`-F`) is not supported by `scpk {command}`")))
    }
}
