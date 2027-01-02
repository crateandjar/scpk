//! Diagnostic metadata for the last successful compile. The v3 fingerprint is the only
//! cache key. We never need to load these digests on a hit or read a source file twice.

use super::{Plan, TaskReason};
use scpk_fs::fs_util;
use scpk_model::out_layout::VariantOut;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::fs;

#[derive(Deserialize, Serialize)]
pub(super) struct Inputs {
    pub fingerprint: String,
    pub toolchain: String,
    pub sources: String,
    pub generated: BTreeMap<String, String>,
    pub classpath: String,
    pub upstream: BTreeMap<String, String>,
    pub options: String,
}

impl Inputs {
    fn changes(&self, old: &Self) -> Vec<TaskReason> {
        let mut reasons = Vec::new();
        for (now, before, reason) in [
            (&self.toolchain, &old.toolchain, TaskReason::ToolchainChanged),
            (&self.sources, &old.sources, TaskReason::SourcesChanged),
            (&self.classpath, &old.classpath, TaskReason::ClasspathChanged),
            (&self.options, &old.options, TaskReason::OptionsChanged),
        ] {
            if now != before {
                reasons.push(reason);
            }
        }
        // Only emit names from the current graph, never arbitrary text read from disk.
        // Adding or removing a generator that produced no sources has no effect on v3.
        let empty = fs_util::sha256_hex(&[]);
        for (task, digest) in &self.generated {
            if old.generated.get(task).unwrap_or(&empty) != digest {
                reasons.push(TaskReason::GeneratedSourcesChanged { task: task.clone() });
            }
        }
        if old.generated.iter().any(|(id, digest)| *digest != empty && !self.generated.contains_key(id)) {
            reasons.push(TaskReason::GeneratorRemoved);
        }
        for (task, digest) in &self.upstream {
            if old.upstream.get(task) != Some(digest) {
                reasons.push(TaskReason::UpstreamChanged { task: task.clone() });
            }
        }
        if old.upstream.keys().any(|id| !self.upstream.contains_key(id)) {
            reasons.push(TaskReason::UpstreamRemoved);
        }
        reasons
    }
}

pub(super) struct Rebuild {
    inputs: Inputs,
    pub reasons: Vec<TaskReason>,
}

impl Rebuild {
    pub(super) fn check(
        out: &VariantOut,
        test: bool,
        fingerprint: &str,
        collect: impl FnOnce() -> Inputs,
    ) -> Option<Self> {
        let previous = fs::read_to_string(out.fingerprint_for(test)).ok();
        let output_present = out.classes_for(test).is_dir();
        if previous.as_deref() == Some(fingerprint) && output_present {
            return None;
        }

        // Only materialize the digests on a miss. Never use explanatory data to validate a hit.
        let inputs = collect();
        let Some(previous) = previous else {
            return Some(Self { inputs, reasons: vec![TaskReason::NoFingerprint] });
        };
        let mut reasons = Vec::new();
        if previous != fingerprint {
            reasons = fs::read(out.fingerprint_inputs_for(test))
                .ok()
                .and_then(|data| serde_json::from_slice::<Inputs>(&data).ok())
                .filter(|old| old.fingerprint == previous)
                .map(|old| inputs.changes(&old))
                .unwrap_or_default();
            if reasons.is_empty() {
                reasons.push(TaskReason::HistoryUnavailable);
            }
        }
        if !output_present {
            reasons.push(TaskReason::MissingOutput);
        }
        Some(Self { inputs, reasons })
    }

    pub(super) fn record_success(&self, plan: &Plan) {
        // An interrupted or failed metadata write cannot invalidate a cache hit or
        // explain a different fingerprint. Older clients still read the original key.
        if fs::write(&plan.fingerprint_file, &self.inputs.fingerprint).is_ok()
            && let Ok(bytes) = serde_json::to_vec(&self.inputs)
        {
            let _ = fs_util::atomic_write(&plan.out.fingerprint_inputs_for(plan.node.is_test()), &bytes);
        }
    }
}
