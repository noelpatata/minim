//! Stream links come from yt-dlp, run in a helper process that only lives while it's needed
//! (it exits by itself after a couple of idle minutes, so its ~70 MB don't stay resident).
use serde_json::Value;
use std::collections::HashMap;
use std::io::{BufRead, BufReader, Write};
use std::os::windows::process::CommandExt;
use std::path::PathBuf;
use std::process::{Child, ChildStdin, ChildStdout, Command, Stdio};
use std::sync::mpsc::{Receiver, Sender, channel};
use std::sync::{Arc, Mutex};

use crate::api::now_secs;
use crate::log;

pub const NO_WINDOW: u32 = 0x0800_0000;

#[derive(Debug)]
pub struct Resolved {
    pub url: String,
    pub headers: Vec<(String, String)>,
    pub secs: Option<f64>,
    pub expire: u64,
    /// unix time before which YouTube answers 403 for this link
    pub avail: f64,
}

pub type Done = Box<dyn Fn(String, Result<Arc<Resolved>, String>, u64) + Send>;

struct Req {
    vid: String,
    prio: u8,
    tag: u64,
}

pub struct Resolver {
    tx: Sender<Req>,
    child: Arc<Mutex<Option<Child>>>,
}

struct Helper {
    stdin: ChildStdin,
    out: BufReader<ChildStdout>,
}

impl Resolver {
    pub fn new(python: PathBuf, script: PathBuf, done: Done) -> Resolver {
        let (tx, rx) = channel();
        let child = Arc::new(Mutex::new(None));
        let c2 = child.clone();
        std::thread::Builder::new().name("resolver".into()).spawn(move || run(rx, python, script, done, c2)).unwrap();
        Resolver { tx, child }
    }

    /// prio 0 = wanted now (calls back), 1 = prefetch (cache only)
    pub fn request(&self, vid: &str, prio: u8, tag: u64) {
        let _ = self.tx.send(Req { vid: vid.to_string(), prio, tag });
    }

    pub fn shutdown(&self) {
        if let Some(mut c) = self.child.lock().unwrap().take() {
            let _ = c.kill();
        }
    }

    pub fn helper_running(&self) -> bool {
        let mut g = self.child.lock().unwrap();
        match g.as_mut() {
            Some(c) => matches!(c.try_wait(), Ok(None)),
            None => false,
        }
    }
}

fn spawn(python: &PathBuf, script: &PathBuf, slot: &Arc<Mutex<Option<Child>>>) -> Result<Helper, String> {
    let mut c = Command::new(python)
        .arg(script)
        .arg("resolve")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .env("PYTHONIOENCODING", "utf-8")
        .env("PYTHONUNBUFFERED", "1")
        // the next song's link is fetched right after a song starts; then the helper may go
        .env("MINIM_HELPER_IDLE", std::env::var("MINIM_HELPER_IDLE").unwrap_or_else(|_| "25".into()))
        // below-normal priority, like Minim itself: DCS comes first
        .creation_flags(NO_WINDOW | 0x0000_4000)
        .spawn()
        .map_err(|e| format!("can't start the helper ({}): {e}", python.display()))?;
    let stdin = c.stdin.take().unwrap();
    let out = BufReader::new(c.stdout.take().unwrap());
    if let Some(mut old) = slot.lock().unwrap().replace(c) {
        let _ = old.kill();
    }
    log!("helper started");
    Ok(Helper { stdin, out })
}

fn ask(h: &mut Helper, vid: &str) -> Result<Value, String> {
    h.stdin.write_all(format!("{vid}\n").as_bytes()).map_err(|e| e.to_string())?;
    h.stdin.flush().map_err(|e| e.to_string())?;
    loop {
        let mut line = String::new();
        let n = h.out.read_line(&mut line).map_err(|e| e.to_string())?;
        if n == 0 {
            return Err("helper exited".into());
        }
        let Ok(v) = serde_json::from_str::<Value>(line.trim()) else { continue };
        if v.get("vid").and_then(|x| x.as_str()) == Some(vid) {
            return Ok(v);
        }
    }
}

fn run(rx: Receiver<Req>, python: PathBuf, script: PathBuf, done: Done, slot: Arc<Mutex<Option<Child>>>) {
    let mut cache: HashMap<String, Arc<Resolved>> = HashMap::new();
    let mut order: Vec<String> = Vec::new();
    let mut pending: Vec<Req> = Vec::new();
    let mut helper: Option<Helper> = None;
    loop {
        if pending.is_empty() {
            match rx.recv() {
                Ok(r) => pending.push(r),
                Err(_) => return,
            }
        }
        while let Ok(r) = rx.try_recv() {
            pending.push(r);
        }
        // the newest "play now" wins; older ones are stale
        let pick = match pending.iter().rposition(|r| r.prio == 0) {
            Some(i) => {
                let r = pending.remove(i);
                pending.retain(|x| x.prio != 0);
                r
            }
            None => pending.pop().unwrap(),
        };
        if let Some(c) = cache.get(&pick.vid) {
            if c.expire > now_secs() + 600 {
                if pick.prio == 0 {
                    done(pick.vid, Ok(c.clone()), pick.tag);
                }
                continue;
            }
        }
        let t = std::time::Instant::now();
        let mut res = Err(String::from("no helper"));
        for attempt in 0..2 {
            if helper.is_none() {
                match spawn(&python, &script, &slot) {
                    Ok(h) => helper = Some(h),
                    Err(e) => {
                        res = Err(e);
                        break;
                    }
                }
            }
            match ask(helper.as_mut().unwrap(), &pick.vid) {
                Ok(v) => {
                    res = Ok(v);
                    break;
                }
                Err(e) => {
                    // it exits by itself when idle: start a fresh one and ask again
                    helper = None;
                    res = Err(e);
                    if attempt == 1 {
                        break;
                    }
                }
            }
        }
        let res = res.and_then(|v| {
            if let Some(e) = v.get("error").and_then(|e| e.as_str()) {
                return Err(e.to_string());
            }
            let url = v.get("url").and_then(|u| u.as_str()).ok_or("no url")?.to_string();
            let headers = v
                .get("headers")
                .and_then(|h| h.as_object())
                .map(|m| m.iter().map(|(k, v)| (k.clone(), v.as_str().unwrap_or("").to_string())).collect())
                .unwrap_or_default();
            Ok(Arc::new(Resolved {
                url,
                headers,
                secs: v.get("secs").and_then(|s| s.as_f64()),
                expire: v.get("expire").and_then(|s| s.as_u64()).unwrap_or(now_secs() + 3600),
                avail: v.get("avail").and_then(|s| s.as_f64()).unwrap_or(0.0),
            }))
        });
        match &res {
            Ok(r) => {
                log!("resolved {} {:.1}s{}", pick.vid, t.elapsed().as_secs_f64(), if pick.prio > 0 { " prefetch" } else { "" });
                cache.insert(pick.vid.clone(), r.clone());
                order.push(pick.vid.clone());
                if order.len() > 40 {
                    let old = order.remove(0);
                    cache.remove(&old);
                }
            }
            Err(e) => log!("resolve failed {} {e}", pick.vid),
        }
        if pick.prio == 0 {
            done(pick.vid, res, pick.tag);
        }
    }
}
