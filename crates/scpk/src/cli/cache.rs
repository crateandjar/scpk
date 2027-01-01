//! Command-line options and rendering for machine caches and locked dependencies.

use std::io::{self, Write};
use std::path::{Path, PathBuf};

use clap::{Args, Subcommand};
use scpk_api::cache::{self, Category, Operation, Request};
use serde_json::json;

use super::{Failure, render};

#[derive(Debug, Subcommand)]
pub(super) enum Action {
    /// Print effective cache paths without scanning or creating directories.
    Dir,
    /// Show file counts, byte totals and AOT retention limits.
    Info,
    /// Show the fingerprint and totals for locked dependencies without fetching files.
    Plan(Target),
    /// Export verified workspace dependencies to a dedicated directory.
    Export {
        #[command(flatten)]
        target: Target,
        /// Empty directory or a previous scpk export.
        #[arg(long, value_name = "DIR")]
        to: PathBuf,
    },
    /// Seed the Coursier cache from an export, verifying each file against the lock.
    Restore {
        #[command(flatten)]
        target: Target,
        /// Export directory. A missing directory counts as a cold start.
        #[arg(long, value_name = "DIR")]
        from: PathBuf,
    },
    /// Enforce AOT limits and remove stale files (all managed categories by default).
    Prune {
        #[command(flatten)]
        selection: Selection,
        /// Expire entries older than this age (e.g. 30d, 12h, 10m, 60s).
        #[arg(long, value_name = "AGE")]
        older_than: Option<String>,
        /// Override the AOT byte budget (bytes or k/m/g/t, e.g. 256m).
        #[arg(long, value_name = "SIZE")]
        max_size: Option<String>,
    },
    /// Remove unused files in explicitly selected categories, regardless of age.
    Clean(Selection),
}

#[derive(Debug, Args)]
pub(super) struct Target {
    /// Select one target system (default: host).
    #[arg(long)]
    system: Option<String>,
}

#[derive(Debug, Args)]
pub(super) struct Selection {
    /// Include Leyden archives and abandoned training files.
    #[arg(long)]
    aot: bool,
    /// Include materialized helper JARs and sidecars.
    #[arg(long)]
    helpers: bool,
    /// Include inactive daemon logs, metadata and failure markers.
    #[arg(long)]
    daemons: bool,
    /// Preview removal without changing any files.
    #[arg(long)]
    dry_run: bool,
}

pub(super) fn run(start: &Path, filter: &[String], json: bool, action: Action) -> Result<(), Failure> {
    let (target, operation, verb) = match action {
        Action::Plan(target) => {
            super::reject_filter(filter, "cache plan")?;
            (target, Operation::Plan, "selected")
        }
        Action::Export { target, to } => {
            super::reject_filter(filter, "cache export")?;
            (target, Operation::Export(start.join(to)), "exported")
        }
        Action::Restore { target, from } => {
            super::reject_filter(filter, "cache restore")?;
            (target, Operation::Restore(start.join(from)), "restored")
        }
        other => return machine(other, json),
    };
    let report = cache::dependencies(start, target.system.as_deref(), operation)?;
    if json {
        return Ok(render::print_json(&report)?);
    }
    let mut out = io::stdout().lock();
    writeln!(out, "{}  {verb} {} files ({} bytes)", report.system, report.files, report.bytes)?;
    if report.present + report.missing + report.invalid > 0 {
        writeln!(
            out,
            "{} already cached, {} missing from export, {} invalid",
            report.present, report.missing, report.invalid
        )?;
    }
    writeln!(out, "Fingerprint  {}", report.fingerprint)?;
    Ok(out.flush()?)
}

fn machine(action: Action, json: bool) -> Result<(), Failure> {
    let roots = cache::dirs().map_err(Failure::Report)?;
    if json
        && matches!(action, Action::Dir | Action::Info)
        && let Some((category, _)) = roots.iter().find(|(_, path)| path.to_str().is_none())
    {
        return Err(Failure::command(format!("{} cache path is not valid UTF-8", category.name())));
    }
    let mut out = io::stdout().lock();
    if matches!(action, Action::Dir) {
        if json {
            return Ok(render::print_json(&roots)?);
        }
        for (category, path) in roots {
            writeln!(out, "{:15} {}", category.name(), path.display())?;
        }
        return Ok(out.flush()?);
    }

    let (selection, clean, older_than, max_size) = match action {
        Action::Dir | Action::Plan(_) | Action::Export { .. } | Action::Restore { .. } => unreachable!(),
        Action::Info => {
            let usage = cache::info(&roots).map_err(Failure::Report)?;
            let limits = cache::limits();
            if json {
                let warnings: Vec<_> = limits.as_ref().err().map(|e| &e.message).into_iter().collect();
                return Ok(render::print_json(
                    &json!({"caches": usage, "aotLimits": limits.as_ref().ok(), "warnings": warnings}),
                )?);
            }
            for (category, data) in usage {
                let note = if data.read_only { " (read-only)" } else { "" };
                writeln!(
                    out,
                    "{:15} {:>8} files  {:>12} bytes  {}{note}",
                    category.name(),
                    data.files,
                    data.bytes,
                    data.path.display()
                )?;
            }
            match limits {
                Ok(limits) => writeln!(out, "AOT limits     {limits}")?,
                Err(error) => writeln!(out, "warning: {}", error.message)?,
            }
            return Ok(out.flush()?);
        }
        Action::Prune { selection, older_than, max_size } => (selection, false, older_than, max_size),
        Action::Clean(selection) => (selection, true, None, None),
    };
    let Selection { aot, helpers, daemons, dry_run } = selection;
    let mut categories = Vec::new();
    if aot {
        categories.push(Category::Aot);
    }
    if helpers {
        categories.push(Category::Helpers);
    }
    if daemons {
        categories.push(Category::Daemons);
    }
    if categories.is_empty() {
        if clean {
            return Err(Failure::usage("cache clean requires --aot, --helpers or --daemons".into()));
        }
        categories.extend(Category::MANAGED);
    }
    let older_than = older_than
        .map(|s| {
            cache::parse_age(&s)
                .ok_or_else(|| Failure::usage("--older-than expects an age like 30d, 12h, 10m or 60s".into()))
        })
        .transpose()?;
    let apply_limits = !clean && categories.contains(&Category::Aot);
    if max_size.is_some() && !apply_limits {
        return Err(Failure::usage("--max-size only applies to AOT archives, include --aot".into()));
    }
    let limits = if apply_limits {
        let max_bytes = max_size
            .map(|size| {
                cache::parse_size(&size)
                    .ok_or_else(|| Failure::usage("--max-size expects bytes or a size like 256m".into()))
            })
            .transpose()?;
        cache::limits_with_overrides(max_bytes, older_than).map_err(Failure::Report)?
    } else {
        cache::Limits::default()
    };
    let request = Request { categories, clean, dry_run, older_than, limits };
    let report = cache::maintain(&roots, &request).map_err(Failure::Report)?;
    if json {
        return Ok(render::print_json(
            &json!({"dryRun": dry_run, "caches": report, "aotLimits": apply_limits.then_some(limits)}),
        )?);
    }
    let verb = if dry_run { "would remove" } else { "removed" };
    for (category, data) in report {
        writeln!(
            out,
            "{}  {verb} {} files ({} bytes), {} skipped  {}",
            category.name(),
            data.files,
            data.bytes,
            data.skipped,
            roots[&category].display()
        )?;
    }
    Ok(out.flush()?)
}
