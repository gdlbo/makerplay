use std::sync::mpsc::{self, Receiver, SyncSender, TrySendError};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread;

use crate::codec::{decode_asset, read_file_fully, DecodeError, DecodedAsset, KEY_SIZE};

/// Completion callbacks. Read jobs hand back owned bytes; decode jobs hand back a
/// [`DecodedAsset`] whose plaintext view skips the header in place.
type ReadCallback = Box<dyn FnOnce(Result<Vec<u8>, DecodeError>) + Send>;
type DecodeCallback = Box<dyn FnOnce(Result<DecodedAsset, DecodeError>) + Send>;

enum Job {
    Read {
        path: String,
        done: ReadCallback,
    },
    Decode {
        key: [u8; KEY_SIZE],
        stored: Vec<u8>,
        done: DecodeCallback,
    },
}

impl Job {
    fn run(self) {
        match self {
            Job::Read { path, done } => done(read_file_fully(&path)),
            Job::Decode { key, stored, done } => done(decode_asset(&key, stored)),
        }
    }
}

/// Bounded worker pool. Decode jobs own their input bytes, so an unbounded
/// queue would let a prefetch burst pin arbitrary memory; when the queue is
/// full the submitting thread runs the job itself instead of queueing it.
struct Pool {
    tx: SyncSender<Job>,
}

impl Pool {
    fn new(workers: usize, queue_capacity: usize) -> Pool {
        let (tx, rx) = mpsc::sync_channel::<Job>(queue_capacity);
        let shared: Arc<Mutex<Receiver<Job>>> = Arc::new(Mutex::new(rx));
        for _ in 0..workers.max(1) {
            let shared = shared.clone();
            thread::spawn(move || loop {
                let job = {
                    let Ok(guard) = shared.lock() else {
                        break;
                    };
                    match guard.recv() {
                        Ok(job) => job,
                        Err(_) => break,
                    }
                };
                job.run();
            });
        }
        Pool { tx }
    }

    fn submit(&self, job: Job) {
        match self.tx.try_send(job) {
            Ok(()) => {}
            Err(TrySendError::Full(job)) | Err(TrySendError::Disconnected(job)) => job.run(),
        }
    }
}

fn pool() -> &'static Pool {
    static POOL: OnceLock<Pool> = OnceLock::new();
    POOL.get_or_init(|| {
        let workers = std::thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(2)
            .clamp(2, 4);
        Pool::new(workers, workers * 8)
    })
}

pub fn read_file_async(
    path: String,
    done: impl FnOnce(Result<Vec<u8>, DecodeError>) + Send + 'static,
) {
    pool().submit(Job::Read {
        path,
        done: Box::new(done),
    });
}

pub fn decode_asset_async(
    key: [u8; KEY_SIZE],
    stored: Vec<u8>,
    done: impl FnOnce(Result<DecodedAsset, DecodeError>) + Send + 'static,
) {
    pool().submit(Job::Decode {
        key,
        stored,
        done: Box::new(done),
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::mpsc::channel;
    use std::time::Duration;

    #[test]
    fn full_queue_runs_job_on_submitting_thread() {
        let pool = Pool::new(1, 1);
        let (started_tx, started_rx) = channel::<()>();
        let (release_tx, release_rx) = channel::<()>();
        // Occupy the only worker inside its callback.
        pool.submit(Job::Read {
            path: String::new(),
            done: Box::new(move |_| {
                let _ = started_tx.send(());
                let _ = release_rx.recv();
            }),
        });
        started_rx.recv_timeout(Duration::from_secs(5)).unwrap();
        // Fill the single queue slot.
        let (queued_tx, queued_rx) = channel::<thread::ThreadId>();
        pool.submit(Job::Read {
            path: String::new(),
            done: Box::new(move |_| {
                let _ = queued_tx.send(thread::current().id());
            }),
        });
        // Queue full: this job must run inline, not queue without bound.
        let (inline_tx, inline_rx) = channel::<thread::ThreadId>();
        pool.submit(Job::Read {
            path: String::new(),
            done: Box::new(move |_| {
                let _ = inline_tx.send(thread::current().id());
            }),
        });
        assert_eq!(
            inline_rx.recv_timeout(Duration::from_secs(5)).unwrap(),
            thread::current().id()
        );
        let _ = release_tx.send(());
        assert_ne!(
            queued_rx.recv_timeout(Duration::from_secs(5)).unwrap(),
            thread::current().id()
        );
    }

    #[test]
    fn decode_job_completes_through_pool() {
        let pool = Pool::new(2, 4);
        let (tx, rx) = channel::<usize>();
        let mut stored = Vec::from(crate::codec::HEADER);
        stored.extend_from_slice(&[0u8; 16]);
        pool.submit(Job::Decode {
            key: [0u8; KEY_SIZE],
            stored,
            done: Box::new(move |result| {
                let _ = tx.send(result.map(|plain| plain.len()).unwrap_or(0));
            }),
        });
        assert_eq!(rx.recv_timeout(Duration::from_secs(5)).unwrap(), 16);
    }
}
