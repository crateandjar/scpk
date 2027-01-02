//! Optional IDE transport. The private path identifies exactly one invocation.
//! Use the same cancellable worker and test runner as the server frontends.
use std::fs::File;
use std::io::Write;
use std::path::Path;
use std::sync::{
    Arc,
    atomic::{AtomicBool, Ordering},
    mpsc,
};
use std::time::Duration;

use super::Failure;
use scpk_api::build::{BuildServer, CancelToken, Execution, Mode};

pub(super) struct Invocation {
    use_daemon: bool,
    stream: Option<Stream>,
}

struct Control {
    worker: BuildServer,
    tests: CancelToken,
    cancelled: AtomicBool,
}

struct Stream {
    file: Arc<File>,
    control: Arc<Control>,
    done: mpsc::Sender<()>,
    watcher: Option<std::thread::JoinHandle<()>>,
}

impl Invocation {
    pub(super) fn new(use_daemon: bool, path: Option<&Path>) -> Result<Self, Failure> {
        let Some(path) = path else {
            return Ok(Self { use_daemon, stream: None });
        };
        let file =
            File::create_new(path).map_err(|e| Failure::command(format!("cannot create IDE event stream: {e}")))?;
        let control = Arc::new(Control {
            worker: BuildServer::new(use_daemon),
            tests: CancelToken::new(),
            cancelled: AtomicBool::new(false),
        });
        let (done, rx) = mpsc::channel();
        let active = control.clone();
        let mut cancel = path.as_os_str().to_owned();
        cancel.push(".cancel");
        let cancel = std::path::PathBuf::from(cancel);
        let watcher = std::thread::spawn(move || {
            while let Err(mpsc::RecvTimeoutError::Timeout) = rx.recv_timeout(Duration::from_millis(50)) {
                if cancel.exists() {
                    active.cancelled.store(true, Ordering::SeqCst);
                    active.worker.cancel("cancelled by IDE");
                    active.tests.cancel("cancelled by IDE");
                    break;
                }
            }
        });
        Ok(Self { use_daemon, stream: Some(Stream { file: Arc::new(file), control, done, watcher: Some(watcher) }) })
    }

    pub(super) fn execution(&self, mode: Mode) -> Execution<'_> {
        let Some(stream) = &self.stream else {
            return Execution::standalone(mode, self.use_daemon);
        };
        let ctrl = &stream.control;
        let mut execution = Execution::shared(&ctrl.worker, &ctrl.cancelled, &ctrl.tests).with_mode(mode);
        let file = stream.file.clone();
        // Reporter serializes callbacks. A disconnected view must never fail the build.
        execution.progress = Some(Box::new(move |event| {
            if let Ok(mut line) = serde_json::to_vec(event) {
                line.push(b'\n');
                let _ = (&*file).write_all(&line);
            }
        }));
        execution
    }

    // Unix exec replaces this process without running destructors.
    pub(super) fn shutdown(&self) {
        if let Some(stream) = &self.stream {
            let _ = stream.done.send(());
            stream.control.worker.shutdown();
        }
    }
}

impl Drop for Invocation {
    fn drop(&mut self) {
        self.shutdown();
        if let Some(watcher) = self.stream.as_mut().and_then(|s| s.watcher.take()) {
            let _ = watcher.join();
        }
    }
}
