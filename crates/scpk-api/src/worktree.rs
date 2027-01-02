//! Git worktree operations use the same error kinds as the other application commands.

use crate::CommandError;
use scpk_build::worktree::{self, WorktreeError};
pub use scpk_build::worktree::{
    AddOptions, AddReport, Checkout, Inventory, Outcome, PruneOptions, PruneReport, SeedMode, SeedReport, SeedResult,
    render_add, render_prune,
};
use std::path::Path;

fn command_error(error: WorktreeError) -> CommandError {
    match error {
        WorktreeError::Usage(message) => CommandError::usage(message),
        WorktreeError::Command(message) => CommandError::new(message),
    }
}

pub fn add(start: &Path, options: &AddOptions) -> Result<AddReport, CommandError> {
    worktree::add(start, options).map_err(command_error)
}

pub fn prune(start: &Path, options: PruneOptions) -> Result<PruneReport, CommandError> {
    worktree::prune(start, options).map_err(command_error)
}

pub fn list(start: &Path) -> Result<Inventory, CommandError> {
    worktree::list(start).map_err(command_error)
}

pub fn seed(start: &Path, from: Option<&Path>, require_root: bool) -> Result<SeedResult, CommandError> {
    worktree::seed(start, from, require_root).map_err(command_error)
}
