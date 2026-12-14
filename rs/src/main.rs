// Minim - a small YouTube Music player for playing next to DCS.
// One process: Slint UI on the CPU renderer + libmpv (audio only) + an InnerTube client.
// yt-dlp (for stream links) and the Brave sign-in run in a short-lived Python helper.
#![windows_subsystem = "windows"]

mod api;
mod images;
mod mpv;
mod resolver;
mod sys;

slint::include_modules!();

use api::{Api, Cont, Item, Kind, Page, Style};
use images::{Loader, Shape};
use serde_json::{Value, json};
use slint::{Color, ComponentHandle, Image, Model, ModelRc, SharedString, Timer, TimerMode, VecModel};
use std::cell::RefCell;
use std::collections::{HashMap, VecDeque};
use std::io::{BufRead, BufReader, Write};
use std::os::windows::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::rc::Rc;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

// ================================================================ log
static LOGF: OnceLock<Mutex<std::fs::File>> = OnceLock::new();

#[macro_export]
macro_rules! log {
    ($($t:tt)*) => { $crate::log_line(&format!($($t)*)) };
}

pub fn log_line(s: &str) {
    if let Some(f) = LOGF.get() {
        let t = unsafe {
            let mut st = std::mem::zeroed::<windows_sys::Win32::Foundation::SYSTEMTIME>();
            windows_sys::Win32::System::SystemInformation::GetLocalTime(&mut st);
            format!("{:02}:{:02}:{:02}", st.wHour, st.wMinute, st.wSecond)
        };
        let _ = writeln!(f.lock().unwrap(), "{t} {s}");
    }
}

// ================================================================ paths + settings
struct Paths {
    base: PathBuf,
    data: PathBuf,
    auth: PathBuf,
    settings: PathBuf,
}

fn find_base() -> PathBuf {
    let exe = std::env::current_exe().unwrap_or_default();
    let mut d = exe.parent().map(Path::to_path_buf).unwrap_or_default();
    for _ in 0..5 {
        if d.join("minim_helper.py").exists() {
            return d;
        }
        if !d.pop() {
            break;
        }
    }
    exe.parent().map(Path::to_path_buf).unwrap_or_default()
}

fn load_settings(p: &Path) -> Value {
    let mut d = json!({"volume": 70, "shuffle": false, "repeat": "off", "autoplay": true, "trim": true});
    if let Ok(s) = std::fs::read_to_string(p) {
        if let Ok(Value::Object(m)) = serde_json::from_str::<Value>(&s) {
            for (k, v) in m {
                d[k] = v;
            }
        }
    }
    d
}

// ================================================================ app state
#[derive(Clone, PartialEq, Debug)]
enum View {
    Home,
    Library,
    Search(String),
    Playlist(String, String),
    Album(String),
    Artist(String),
    Queue,
}

enum RowRef {
    Header,
    Title(usize),
    Song(usize, usize),
    Cards(usize, Rc<VecModel<Card>>),
    Msg(u8),
    Top(usize),
    Hero,
    Queued(usize),
}

#[derive(Clone, Copy)]
enum Target {
    Row(u64, usize),
    Card(u64, usize, usize),
    Bar(u64),
    Hero(u64, usize),
    HeroBlur(u64, usize),
}

#[derive(Clone)]
enum Act {
    PlayNext,
    AddQueue,
    Radio,
    GoAlbum,
    GoArtist,
    Like(bool),
    PlaylistMenu,
    AddTo(String, String),
    Unqueue(Vec<usize>),
    Open,
    PlayAll(bool),
    QueueAll,
    Switch(Option<String>, String),
    SignOut,
}

type ImgKey = (String, u32, Shape);

/// How often a watchtime ping goes out while a track plays, in seconds.
const PING_EVERY: f64 = 30.0;

/// Playback reporting for the current track. YouTube credits only the listening time it is told
/// about, so the spans actually heard (media seconds, the `st`/`et` params) are collected here as
/// the track plays, sent every PING_EVERY seconds, and flushed with a final ping when it ends.
struct Watch {
    /// the App pgen this belongs to; a stale Watch never reports
    pgen: u64,
    vid: String,
    /// spans played, in media seconds
    segs: Vec<(f64, f64)>,
    /// tracking URLs + cpn, fetched 15 s in (None until then: a skipped track reports nothing)
    play: Option<Arc<api::Play>>,
    fetching: bool,
    /// heard seconds at the last ping
    sent: f64,
    /// wall clock of the next periodic ping
    next_ping: f64,
}

impl Watch {
    fn new(pgen: u64, vid: String) -> Watch {
        Watch { pgen, vid, segs: Vec::new(), play: None, fetching: false, sent: 0.0, next_ping: api::now_f64() + PING_EVERY }
    }

    /// Extend the span being played, or open a new one when the position jumped (a seek).
    fn at(&mut self, pos: f64) {
        let many = self.segs.len() >= 60;
        if let Some((_, e)) = self.segs.last_mut() {
            if (pos + 1.0 >= *e && pos <= *e + 3.0) || many {
                *e = pos.max(*e);
                return;
            }
        }
        self.segs.push((pos, pos));
    }

    fn heard(&self) -> f64 {
        self.segs.iter().map(|(s, e)| (e - s).max(0.0)).sum()
    }
}

struct App {
    ui: slint::Weak<AppWindow>,
    paths: Paths,
    s: Value,
    api: Arc<Api>,
    agent: ureq::Agent,
    loader: Loader,
    mpv: Arc<mpv::Mpv>,
    resolver: resolver::Resolver,
    python: PathBuf,
    rows: Rc<VecModel<Row>>,
    refs: Vec<RowRef>,
    page: Page,
    view: View,
    history: Vec<View>,
    page_gen: u64,
    page_more: bool,
    queue: Vec<Item>,
    qi: Option<usize>,
    queue_src: Option<u64>,
    pgen: u64,
    current: Option<Item>,
    loading: bool,
    watch: Option<Watch>,
    liked: HashMap<String, bool>,
    img_cache: HashMap<ImgKey, Image>,
    img_order: VecDeque<ImgKey>,
    img_wait: HashMap<ImgKey, Vec<Target>>,
    menu_items: Vec<Item>,
    menu_acts: Vec<Act>,
    pl_cache: Option<Vec<Item>>,
    status_gen: u64,
    np_art: Image,
    scale: f32,
    timers: Vec<Timer>,
}

thread_local! {
    static APP: RefCell<Option<App>> = const { RefCell::new(None) };
}

fn with_app<R>(f: impl FnOnce(&mut App) -> R) -> Option<R> {
    APP.with(|a| match a.try_borrow_mut() {
        Ok(mut g) => g.as_mut().map(f),
        Err(_) => {
            log!("re-entrant app access skipped");
            None
        }
    })
}

/// Run on the UI thread, later (never re-entrant).
fn post(f: impl FnOnce(&mut App) + Send + 'static) {
    let _ = slint::invoke_from_event_loop(move || {
        with_app(f);
    });
}

fn bg<T: Send + 'static>(f: impl FnOnce() -> Result<T, String> + Send + 'static, done: impl FnOnce(&mut App, T) + Send + 'static) {
    std::thread::spawn(move || match f() {
        Ok(v) => post(move |a| done(a, v)),
        Err(e) => {
            log!("bg error {e}");
            post(move |a| a.bg_err(e))
        }
    });
}

fn after(ms: u64, f: impl FnOnce(&mut App) + 'static) {
    Timer::single_shot(Duration::from_millis(ms), move || {
        with_app(f);
    });
}

fn fmt_time(s: f64) -> String {
    let s = s.max(0.0) as u64;
    if s >= 3600 { format!("{}:{:02}:{:02}", s / 3600, s % 3600 / 60, s % 60) } else { format!("{}:{:02}", s / 60, s % 60) }
}

fn ss(s: &str) -> SharedString {
    SharedString::from(s)
}

impl App {
    fn ui(&self) -> AppWindow {
        self.ui.upgrade().unwrap()
    }

    fn save(&self) {
        let tmp = self.paths.settings.with_extension("json.tmp");
        if std::fs::write(&tmp, serde_json::to_string_pretty(&self.s).unwrap()).is_ok() {
            let _ = std::fs::rename(&tmp, &self.paths.settings);
        }
    }

    fn sb(&self, k: &str) -> bool {
        self.s.get(k).and_then(|v| v.as_bool()).unwrap_or(false)
    }

    fn repeat(&self) -> &str {
        self.s.get("repeat").and_then(|v| v.as_str()).unwrap_or("off")
    }

    fn signed_in(&self) -> bool {
        self.api.signed_in()
    }

    fn status(&mut self, t: &str) {
        self.ui().set_status(ss(t));
        self.status_gen += 1;
        let g = self.status_gen;
        if !t.is_empty() && !t.ends_with('…') {
            after(7000, move |a| {
                if a.status_gen == g {
                    a.ui().set_status(ss(""));
                }
            });
        }
    }

    fn bg_err(&mut self, e: String) {
        if e.contains("HTTP 401") && self.signed_in() {
            self.status("YouTube refused the sign-in, checking…");
            self.init_api(false);
            return;
        }
        let short: String = e.chars().take(120).collect();
        self.status(&format!("Error: {short}"));
    }

    // ------------------------------------------------------------ account
    fn init_api(&mut self, then_library: bool) {
        let user = self.s.get("user").and_then(|v| v.as_str()).map(String::from);
        let auth = self.paths.auth.clone();
        let data = self.paths.data.clone();
        let agent = self.agent.clone();
        bg(
            move || {
                let api = Api::new(auth.clone(), user.clone(), agent.clone());
                if !api.signed_in() {
                    return Ok((api, None, false));
                }
                match api.check() {
                    Ok((true, name)) => Ok((api, name, false)),
                    Ok((false, _)) => {
                        // Google ended this session: park the dead cookies and carry on signed out
                        log!("session revoked by Google");
                        let _ = std::fs::rename(&auth, data.join("browser.revoked.json"));
                        Ok((Api::new(auth, None, agent), None, true))
                    }
                    Err(e) => {
                        log!("session check {e}");
                        Ok((api, None, false))
                    }
                }
            },
            move |a, (api, name, revoked): (Api, Option<String>, bool)| {
                a.api = Arc::new(api);
                a.pl_cache = None;
                let ui = a.ui();
                ui.set_signed_in(a.signed_in());
                if a.signed_in() {
                    let shown = if a.s.get("user").and_then(|v| v.as_str()).is_some() {
                        a.s.get("user_name").and_then(|v| v.as_str()).unwrap_or("Signed in").to_string()
                    } else {
                        name.unwrap_or_else(|| "Signed in".into())
                    };
                    ui.set_account(ss(&shown));
                    ui.set_account_sub(ss("Switch channel · sign out"));
                } else if revoked {
                    ui.set_account(ss("Signed out by Google"));
                    ui.set_account_sub(ss("Sign in again"));
                    a.status("Google ended Minim's YouTube session. Sign in again (bottom left).");
                } else {
                    ui.set_account(ss("Not signed in"));
                    ui.set_account_sub(ss("Sign in"));
                }
                if then_library && a.signed_in() {
                    a.open(View::Library, true);
                } else if a.view == View::Home || !a.signed_in() {
                    let v = a.view.clone();
                    a.open(if v == View::Queue { View::Queue } else { View::Home }, false);
                }
            },
        );
    }

    fn account_clicked(&mut self, x: f32, y: f32) {
        if !self.signed_in() {
            self.ui().set_signin_msg(ss(""));
            self.ui().set_signin_open(true);
            return;
        }
        self.status("Loading channels…");
        let api = self.api.clone();
        bg(
            move || api.accounts(),
            move |a, accts| {
                a.status("");
                let cur = a.s.get("user").and_then(|v| v.as_str()).map(String::from);
                let mut entries = Vec::new();
                a.menu_acts.clear();
                for (name, handle, page) in accts {
                    let on = page == cur;
                    entries.push((format!("{}{}  {}", if on { "● " } else { "    " }, name, handle), Act::Switch(page, name)));
                }
                entries.push((String::new(), Act::Open));
                entries.push(("Sign out".into(), Act::SignOut));
                let h: f32 = entries.iter().map(|e| if e.0.is_empty() { 9.0 } else { 34.0 }).sum::<f32>() + 14.0;
                a.show_menu(entries, x, y - h);
            },
        );
    }

    fn switch_account(&mut self, page: Option<String>, name: String) {
        self.s["user"] = page.map(Value::String).unwrap_or(Value::Null);
        self.s["user_name"] = json!(name);
        self.save();
        self.ui().set_account(ss(&name));
        self.status(&format!("Switched to {name}"));
        self.init_api(true);
    }

    fn sign_out(&mut self) {
        self.watch = None;
        let _ = std::fs::remove_file(&self.paths.auth);
        self.s["user"] = Value::Null;
        self.save();
        self.init_api(false);
    }

    fn helper_job(&mut self, mode: &'static str, input: Option<String>) {
        self.ui().set_signin_busy(true);
        self.ui().set_signin_msg(ss(if mode == "signin" { "Opening Brave…" } else { "Checking…" }));
        let python = self.python.clone();
        let script = self.paths.base.join("minim_helper.py");
        let auth = self.paths.auth.clone();
        let agent = self.agent.clone();
        std::thread::spawn(move || {
            let wrote = std::cell::Cell::new(false);
            let r = (|| -> Result<(), String> {
                let mut c = Command::new(&python)
                    .arg(&script)
                    .arg(mode)
                    .stdin(Stdio::piped())
                    .stdout(Stdio::piped())
                    .stderr(Stdio::null())
                    .env("PYTHONIOENCODING", "utf-8")
                    .env("PYTHONUNBUFFERED", "1")
                    .creation_flags(resolver::NO_WINDOW)
                    .spawn()
                    .map_err(|e| e.to_string())?;
                if let Some(mut si) = c.stdin.take() {
                    if let Some(t) = &input {
                        let _ = si.write_all(t.as_bytes());
                    }
                }
                let out = BufReader::new(c.stdout.take().unwrap());
                let mut result = Err(String::from("the helper stopped"));
                for line in out.lines().map_while(Result::ok) {
                    let Ok(v) = serde_json::from_str::<Value>(&line) else { continue };
                    if let Some(sy) = v.get("say").and_then(|x| x.as_str()) {
                        let sy = sy.to_string();
                        post(move |a| a.ui().set_signin_msg(ss(&sy)));
                    } else if v.get("ok").is_some() {
                        result = Ok(());
                    } else if let Some(e) = v.get("error").and_then(|x| x.as_str()) {
                        result = Err(e.to_string());
                    }
                }
                let _ = c.wait();
                result?;
                wrote.set(true);
                // make sure YouTube really sees a signed-in user (the Google account's own channel)
                let api = Api::new(auth.clone(), None, agent);
                match api.check()? {
                    (true, _) => Ok(()),
                    _ => Err("YouTube still sees Minim as signed out. Try again.".into()),
                }
            })();
            let wrote = wrote.get();
            post(move |a| {
                a.ui().set_signin_busy(false);
                match r {
                    Ok(()) => {
                        log!("signed in");
                        a.ui().set_signin_open(false);
                        a.status("Signed in");
                        a.init_api(true);
                    }
                    Err(e) => {
                        if wrote {
                            // the helper saved cookies YouTube doesn't accept: don't keep them
                            let _ = std::fs::remove_file(&a.paths.auth);
                        }
                        let short: String = e.chars().take(160).collect();
                        a.ui().set_signin_msg(ss(&format!("Didn't work: {short}")));
                    }
                }
            });
        });
    }

    // ------------------------------------------------------------ navigation
    fn open(&mut self, v: View, push: bool) {
        if push && self.view != v {
            self.history.push(self.view.clone());
            if self.history.len() > 30 {
                self.history.remove(0);
            }
        }
        self.view = v.clone();
        self.page_gen += 1;
        self.page_more = false;
        let g = self.page_gen;
        let ui = self.ui();
        ui.set_can_back(!self.history.is_empty());
        ui.set_nav(ss(match &v {
            View::Home => "home",
            View::Library => "library",
            View::Playlist(id, _) if id == "VLLM" => "liked",
            View::Queue => "queue",
            _ => "",
        }));
        let title = match &v {
            View::Home => "Home".to_string(),
            View::Library => "Library".into(),
            View::Search(q) => format!("“{q}”"),
            View::Playlist(_, t) => t.clone(),
            View::Album(_) => "Album".into(),
            View::Artist(_) => "Artist".into(),
            View::Queue => "Now playing".into(),
        };
        if v == View::Queue {
            self.render_queue();
            return;
        }
        let needs_sign_in = matches!(&v, View::Library) || matches!(&v, View::Playlist(id, _) if id == "VLLM");
        if needs_sign_in && !self.signed_in() {
            self.page = Page::default();
            self.set_rows(vec![
                (Row { kind: 0, title: ss(&title), ..Default::default() }, RowRef::Header),
                (Row { kind: 4, title: ss("Sign in to see your playlists, albums and liked music."), b1: ss("Sign in"), ..Default::default() }, RowRef::Msg(1)),
            ]);
            return;
        }
        self.set_rows(vec![(Row { kind: 0, title: ss(&title), sub: ss("Loading…"), ..Default::default() }, RowRef::Header)]);
        let api = self.api.clone();
        let vv = v.clone();
        bg(
            move || fetch(&api, &vv),
            move |a, page| {
                if a.page_gen != g {
                    return;
                }
                a.page = page;
                a.render();
                a.status("");
                a.more_tracks();
            },
        );
    }

    fn back(&mut self) {
        if let Some(v) = self.history.pop() {
            self.open(v, false);
        }
    }

    fn nav_clicked(&mut self, id: &str) {
        match id {
            "home" => self.open(View::Home, true),
            "library" => self.open(View::Library, true),
            "liked" => self.open(View::Playlist("VLLM".into(), "Liked music".into()), true),
            _ => self.open(View::Queue, true),
        }
    }

    fn open_item(&mut self, it: &Item) {
        match it.kind {
            Kind::Playlist => {
                let id = if it.id.starts_with("VL") { it.id.clone() } else { format!("VL{}", it.id) };
                self.open(View::Playlist(id, it.title.clone()), true)
            }
            Kind::Album => self.open(View::Album(it.id.clone()), true),
            Kind::Artist => self.open(View::Artist(it.id.clone()), true),
            Kind::Song => self.play_list(vec![it.clone()], 0, None),
        }
    }

    /// Long playlists come in parts: append them as they arrive.
    fn more_tracks(&mut self) {
        if !matches!(self.view, View::Playlist(..)) || self.page_more {
            return;
        }
        let Some(si) = self.page.sections.iter().rposition(|s| s.style == Style::List && !s.items.is_empty()) else { return };
        let Some(c) = self.page.sections[si].cont.take() else { return };
        self.page_more = true;
        let g = self.page_gen;
        let api = self.api.clone();
        bg(
            move || api.more(&c),
            move |a, p: Page| {
                if a.page_gen != g {
                    return;
                }
                a.page_more = false;
                let mut items: Vec<Item> = Vec::new();
                let mut cont: Option<Cont> = None;
                for s in p.sections {
                    items.extend(s.items);
                    if s.cont.is_some() {
                        cont = s.cont;
                    }
                }
                if items.is_empty() {
                    return;
                }
                let start = a.page.sections[si].items.len();
                for it in &items {
                    if let Some(l) = it.like {
                        a.liked.insert(it.id.clone(), l);
                    }
                }
                a.page.sections[si].items.extend(items.iter().cloned());
                a.page.sections[si].cont = cont;
                // extend the queue too when it is playing this playlist in order
                if a.queue_src == Some(g) && !a.sb("shuffle") {
                    a.queue.extend(items.iter().filter(|i| i.kind == Kind::Song && i.ok).cloned());
                }
                for (k, it) in items.iter().enumerate() {
                    if it.kind != Kind::Song {
                        continue;
                    }
                    let row = a.song_row(it, start + k, false);
                    a.rows.push(row);
                    a.refs.push(RowRef::Song(si, start + k));
                }
                a.more_tracks();
            },
        );
    }

    // ------------------------------------------------------------ rows
    fn set_rows(&mut self, v: Vec<(Row, RowRef)>) {
        let (rows, refs): (Vec<Row>, Vec<RowRef>) = v.into_iter().unzip();
        self.refs = refs;
        self.rows.set_vec(rows);
        self.ui().invoke_scroll_top();
    }

    fn is_liked(&self, it: &Item) -> bool {
        self.liked.get(&it.id).copied().or(it.like).unwrap_or(false)
    }

    fn song_row(&self, it: &Item, idx: usize, numbered: bool) -> Row {
        let now = self.current.as_ref().map(|c| c.id == it.id).unwrap_or(false);
        Row {
            kind: 2,
            title: ss(&it.title),
            sub: ss(&it.artists),
            album: ss(&it.album),
            time: ss(&it.secs.map(|s| fmt_time(s as f64)).unwrap_or_default()),
            num: ss(&if numbered { (idx + 1).to_string() } else { String::new() }),
            now,
            dim: !it.ok,
            liked: self.is_liked(it),
            ..Default::default()
        }
    }

    fn card(&self, it: &Item) -> Card {
        let now = it.kind == Kind::Song && self.current.as_ref().map(|c| c.id == it.id).unwrap_or(false);
        let sub = if it.kind == Kind::Song && !it.artists.is_empty() { &it.artists } else { &it.sub };
        Card { title: ss(&it.title), sub: ss(sub), round: it.kind == Kind::Artist, now, ..Default::default() }
    }

    fn render(&mut self) {
        let mut out: Vec<(Row, RowRef)> = Vec::new();
        let view = self.view.clone();
        let h = self.page.header.clone();
        match &view {
            View::Library => {
                let n = |t: &str| self.page.sections.iter().find(|s| s.title == t).map(|s| s.items.len()).unwrap_or(0);
                out.push((
                    Row { kind: 0, title: ss("Library"), sub: ss(&format!("{} playlists • {} albums • {} artists", n("Playlists"), n("Albums"), n("Artists"))), ..Default::default() },
                    RowRef::Header,
                ));
            }
            View::Search(q) => out.push((Row { kind: 0, title: ss(&format!("“{q}”")), sub: ss("Double-click a song to play it, right-click for more"), ..Default::default() }, RowRef::Header)),
            View::Playlist(..) | View::Album(_) | View::Artist(_) => {
                let h = h.clone().unwrap_or_default();
                let artist = matches!(view, View::Artist(_));
                let title = if h.title.is_empty() { if let View::Playlist(_, t) = &view { t.clone() } else { String::new() } } else { h.title.clone() };
                let b3 = match &view {
                    View::Artist(_) if h.radio.is_some() => "Radio".to_string(),
                    View::Album(_) if h.author_id.is_some() => h.author.clone(),
                    _ => String::new(),
                };
                out.push((
                    Row {
                        kind: 0,
                        title: ss(&title),
                        sub: ss(&h.sub),
                        sub2: ss(if artist { "Artist" } else { &h.kind_line }),
                        art: h.thumb.is_some(),
                        round: artist,
                        b1: ss("Play"),
                        b2: ss("Shuffle"),
                        b3: ss(&b3),
                        ..Default::default()
                    },
                    RowRef::Header,
                ));
            }
            _ => {}
        }
        let numbered = matches!(view, View::Album(_));
        let grid = matches!(view, View::Library);
        let secs = self.page.sections.clone();
        for (si, sec) in secs.iter().enumerate() {
            if sec.items.is_empty() {
                continue;
            }
            let songs: Vec<usize> = (0..sec.items.len()).filter(|&i| sec.items[i].kind == Kind::Song).collect();
            match sec.style {
                Style::Top => {
                    let it = &sec.items[0];
                    let now = self.current.as_ref().map(|c| c.id == it.id).unwrap_or(false);
                    out.push((Row { kind: 1, title: ss("Top result"), ..Default::default() }, RowRef::Title(si)));
                    out.push((
                        Row {
                            kind: 6,
                            title: ss(&it.title),
                            sub: ss(&it.sub),
                            round: it.kind == Kind::Artist,
                            now,
                            b1: ss(if it.kind == Kind::Song { "Play" } else { "Open" }),
                            ..Default::default()
                        },
                        RowRef::Top(si),
                    ));
                    for &i in songs.iter().filter(|&&i| i > 0) {
                        out.push((self.song_row(&sec.items[i], i, false), RowRef::Song(si, i)));
                    }
                }
                Style::Carousel | Style::Grid => {
                    let model = Rc::new(VecModel::from(sec.items.iter().map(|it| self.card(it)).collect::<Vec<_>>()));
                    let kind = if grid || sec.style == Style::Grid { 5 } else { 3 };
                    if kind == 5 {
                        out.push((Row { kind: 1, title: ss(&sec.title), ..Default::default() }, RowRef::Title(si)));
                    }
                    out.push((Row { kind, title: ss(&sec.title), cards: ModelRc::from(model.clone()), ..Default::default() }, RowRef::Cards(si, model)));
                }
                Style::List => {
                    if !songs.is_empty() {
                        if !sec.title.is_empty() {
                            let more = if sec.more.is_some() && matches!(view, View::Artist(_)) { "All songs" } else { "" };
                            out.push((Row { kind: 1, title: ss(&sec.title), b1: ss(more), ..Default::default() }, RowRef::Title(si)));
                        }
                        for &i in &songs {
                            out.push((self.song_row(&sec.items[i], i, numbered), RowRef::Song(si, i)));
                        }
                    }
                    if songs.len() < sec.items.len() {
                        let cards: Vec<Card> = sec.items.iter().filter(|i| i.kind != Kind::Song).map(|it| self.card(it)).collect();
                        let model = Rc::new(VecModel::from(cards));
                        out.push((Row { kind: 3, title: ss(&sec.title), cards: ModelRc::from(model.clone()), ..Default::default() }, RowRef::Cards(si, model)));
                    }
                }
            }
        }
        if out.len() <= 1 {
            out.push((Row { kind: 4, title: ss("Nothing here."), b1: ss("Try again"), ..Default::default() }, RowRef::Msg(2)));
        }
        self.set_rows(out);
    }

    fn render_queue(&mut self) {
        self.page = Page::default();
        let mut out: Vec<(Row, RowRef)> = Vec::new();
        if let Some(c) = self.current.clone() {
            out.push((
                Row {
                    kind: 7,
                    title: ss(&c.title),
                    sub: ss(&c.artists),
                    album: ss(&c.album),
                    sub2: ss(if self.loading { "Loading…" } else { "Now playing" }),
                    b1: ss(if self.is_liked(&c) { "Liked" } else { "Like" }),
                    b2: ss("Start radio"),
                    b3: ss(if c.album_id.is_some() { "Go to album" } else { "" }),
                    ..Default::default()
                },
                RowRef::Hero,
            ));
        } else {
            out.push((Row { kind: 0, title: ss("Now playing"), sub: ss("Nothing yet. Pick something from Home or your Library."), ..Default::default() }, RowRef::Header));
        }
        let start = self.qi.map(|q| q + 1).unwrap_or(0);
        let upcoming = self.queue.len().saturating_sub(start);
        let mut label = format!("Up next • {upcoming} songs");
        if self.sb("autoplay") {
            label += " • then autoplay radio";
        }
        out.push((Row { kind: 1, title: ss(&label), b1: ss(if upcoming > 0 { "Clear" } else { "" }), ..Default::default() }, RowRef::Title(usize::MAX)));
        for i in start..self.queue.len() {
            let it = self.queue[i].clone();
            out.push((self.song_row(&it, i, false), RowRef::Queued(i)));
        }
        self.set_rows(out);
    }

    // ------------------------------------------------------------ images
    fn row_shown(&mut self, i: usize) {
        let g = self.page_gen;
        let Some(r) = self.rows.row_data(i) else { return };
        let s = self.scale;
        let px = |l: f32| ((l * s).ceil() as u32).max(16);
        match self.refs.get(i) {
            Some(RowRef::Header) => {
                if r.art && r.img.size().width == 0 {
                    if let Some(t) = self.page.header.as_ref().and_then(|h| h.thumb.clone()) {
                        let shape = if r.round { Shape::Circle } else { Shape::Rounded(px(10.0)) };
                        self.img(&t, px(200.0), shape, Target::Row(g, i));
                    }
                }
            }
            Some(RowRef::Song(si, ii)) => {
                if r.img.size().width == 0 {
                    if let Some(t) = self.page.sections.get(*si).and_then(|s| s.items.get(*ii)).and_then(|it| it.thumb.clone()) {
                        self.img(&t, px(40.0), Shape::Rounded(px(4.0)), Target::Row(g, i));
                    }
                }
            }
            Some(RowRef::Queued(qi)) => {
                if r.img.size().width == 0 {
                    if let Some(t) = self.queue.get(*qi).and_then(|it| it.thumb.clone()) {
                        self.img(&t, px(40.0), Shape::Rounded(px(4.0)), Target::Row(g, i));
                    }
                }
            }
            Some(RowRef::Top(si)) => {
                if r.img.size().width == 0 {
                    if let Some(it) = self.page.sections.get(*si).and_then(|s| s.items.first()).cloned() {
                        if let Some(t) = it.thumb {
                            let shape = if it.kind == Kind::Artist { Shape::Circle } else { Shape::Rounded(px(6.0)) };
                            self.img(&t, px(84.0), shape, Target::Row(g, i));
                        }
                    }
                }
            }
            Some(RowRef::Cards(si, model)) => {
                let items: Vec<Item> = match self.page.sections.get(*si) {
                    Some(s) if s.style == Style::List => s.items.iter().filter(|i| i.kind != Kind::Song).cloned().collect(),
                    Some(s) => s.items.clone(),
                    None => return,
                };
                let model = model.clone();
                for (j, it) in items.iter().enumerate() {
                    if model.row_data(j).map(|c| c.img.size().width > 0).unwrap_or(true) {
                        continue;
                    }
                    if let Some(t) = &it.thumb {
                        let shape = if it.kind == Kind::Artist { Shape::Circle } else { Shape::Rounded(px(8.0)) };
                        self.img(t, px(210.0), shape, Target::Card(g, i, j));
                    }
                }
            }
            Some(RowRef::Hero) => {
                if r.img.size().width == 0 {
                    if let Some(t) = self.current.as_ref().and_then(|c| c.thumb.clone()) {
                        self.img(&t, px(258.0), Shape::Rounded(px(10.0)), Target::Hero(g, i));
                        self.img(&t, 0, Shape::Blur, Target::HeroBlur(g, i));
                    }
                }
            }
            _ => {}
        }
    }

    fn img(&mut self, url: &str, px: u32, shape: Shape, t: Target) {
        let key: ImgKey = (url.to_string(), px, shape);
        if let Some(im) = self.img_cache.get(&key).cloned() {
            self.apply_img(t, im, None);
            return;
        }
        if let Some(w) = self.img_wait.get_mut(&key) {
            w.push(t);
            return;
        }
        self.img_wait.insert(key.clone(), vec![t]);
        self.loader.get(
            url,
            px,
            shape,
            Box::new(move |res| {
                post(move |a| {
                    let targets = a.img_wait.remove(&key).unwrap_or_default();
                    let Some(l) = res else { return };
                    let im = Image::from_rgba8(l.buf);
                    a.img_cache.insert(key.clone(), im.clone());
                    a.img_order.push_back(key);
                    while a.img_order.len() > 450 {
                        if let Some(k) = a.img_order.pop_front() {
                            a.img_cache.remove(&k);
                        }
                    }
                    for t in targets {
                        a.apply_img(t, im.clone(), Some(l.avg));
                    }
                });
            }),
        );
    }

    fn apply_img(&mut self, t: Target, im: Image, avg: Option<[u8; 3]>) {
        match t {
            Target::Row(g, i) | Target::Hero(g, i) => {
                if g != self.page_gen {
                    return;
                }
                if let Some(mut r) = self.rows.row_data(i) {
                    r.img = im;
                    self.rows.set_row_data(i, r);
                }
            }
            Target::HeroBlur(g, i) => {
                if g != self.page_gen {
                    return;
                }
                if let Some(mut r) = self.rows.row_data(i) {
                    r.img2 = im;
                    self.rows.set_row_data(i, r);
                }
            }
            Target::Card(g, i, j) => {
                if g != self.page_gen {
                    return;
                }
                if let Some(RowRef::Cards(_, m)) = self.refs.get(i) {
                    if let Some(mut c) = m.row_data(j) {
                        c.img = im;
                        m.set_row_data(j, c);
                    }
                }
            }
            Target::Bar(pgen) => {
                if pgen != self.pgen {
                    return;
                }
                self.np_art = im.clone();
                self.ui().set_np_art(im);
                if let Some([r, g, b]) = avg {
                    self.ui().set_accent(accent_from(r, g, b));
                }
            }
        }
    }

    // ------------------------------------------------------------ clicks
    fn item_at(&self, i: usize) -> Option<Item> {
        match self.refs.get(i)? {
            RowRef::Song(si, ii) => self.page.sections.get(*si)?.items.get(*ii).cloned(),
            RowRef::Queued(q) => self.queue.get(*q).cloned(),
            RowRef::Top(si) => self.page.sections.get(*si)?.items.first().cloned(),
            _ => None,
        }
    }

    fn card_item(&self, i: usize, j: usize) -> Option<Item> {
        let RowRef::Cards(si, _) = self.refs.get(i)? else { return None };
        let s = self.page.sections.get(*si)?;
        if s.style == Style::List {
            s.items.iter().filter(|i| i.kind != Kind::Song).nth(j).cloned()
        } else {
            s.items.get(j).cloned()
        }
    }

    fn row_activate(&mut self, i: usize) {
        match self.refs.get(i) {
            Some(RowRef::Song(si, ii)) => {
                let (si, ii) = (*si, *ii);
                let sec = &self.page.sections[si];
                let songs: Vec<Item> = sec.items.iter().filter(|x| x.kind == Kind::Song && x.ok).cloned().collect();
                let id = &sec.items[ii].id;
                if let Some(p) = songs.iter().position(|s| &s.id == id) {
                    self.queue_src = Some(self.page_gen);
                    self.play_list(songs, p, None);
                    self.queue_src = Some(self.page_gen);
                }
            }
            Some(RowRef::Queued(q)) => {
                let q = *q;
                self.play_index(q);
            }
            Some(RowRef::Top(si)) => {
                let it = self.page.sections[*si].items[0].clone();
                if it.kind == Kind::Song {
                    self.start_radio(&it);
                } else {
                    self.open_item(&it);
                }
            }
            _ => {}
        }
    }

    fn card_activate(&mut self, i: usize, j: usize, play: bool) {
        let Some(it) = self.card_item(i, j) else { return };
        if it.kind == Kind::Song {
            let RowRef::Cards(si, _) = &self.refs[i] else { return };
            let songs: Vec<Item> = self.page.sections[*si].items.iter().filter(|x| x.kind == Kind::Song && x.ok).cloned().collect();
            let p = songs.iter().position(|s| s.id == it.id).unwrap_or(0);
            self.play_list(songs, p, None);
        } else if play && it.kind != Kind::Artist {
            self.play_container(&it, false, false);
        } else {
            self.open_item(&it);
        }
    }

    fn page_songs(&self) -> Vec<Item> {
        self.page
            .sections
            .iter()
            .find(|s| s.style == Style::List && s.items.iter().any(|i| i.kind == Kind::Song))
            .map(|s| s.items.iter().filter(|i| i.kind == Kind::Song && i.ok).cloned().collect())
            .unwrap_or_default()
    }

    fn header_button(&mut self, i: usize, b: i32) {
        match self.refs.get(i) {
            Some(RowRef::Header) => {
                let songs = self.page_songs();
                match b {
                    1 | 2 => {
                        let g = self.page_gen;
                        self.play_list(songs, 0, Some(b == 2));
                        self.queue_src = Some(g);
                    }
                    _ => {
                        let h = self.page.header.clone().unwrap_or_default();
                        match &self.view {
                            View::Artist(_) => {
                                if let Some(r) = h.radio {
                                    self.play_watch(None, Some(r), "Artist radio");
                                }
                            }
                            View::Album(_) => {
                                if let Some(id) = h.author_id {
                                    self.open(View::Artist(id), true);
                                }
                            }
                            _ => {}
                        }
                    }
                }
            }
            Some(RowRef::Title(si)) => {
                if *si == usize::MAX {
                    // queue "Clear"
                    if let Some(q) = self.qi {
                        self.queue.truncate(q + 1);
                    } else {
                        self.queue.clear();
                    }
                    self.render_queue();
                } else if let Some(m) = self.page.sections.get(*si).and_then(|s| s.more.clone()) {
                    let name = self.page.header.as_ref().map(|h| h.title.clone()).unwrap_or_default();
                    let id = if m.starts_with("VL") { m } else { format!("VL{m}") };
                    self.open(View::Playlist(id, format!("{name} - songs")), true);
                }
            }
            Some(RowRef::Msg(k)) => {
                if *k == 1 {
                    self.ui().set_signin_msg(ss(""));
                    self.ui().set_signin_open(true);
                } else {
                    let v = self.view.clone();
                    self.open(v, false);
                }
            }
            Some(RowRef::Top(_)) => self.row_activate(i),
            Some(RowRef::Hero) => {
                let Some(c) = self.current.clone() else { return };
                match b {
                    1 => self.toggle_like(),
                    2 => self.start_radio(&c),
                    _ => {
                        if let Some(a) = c.album_id {
                            self.open(View::Album(a), true);
                        }
                    }
                }
            }
            _ => {}
        }
    }

    // ------------------------------------------------------------ context menu
    fn show_menu(&mut self, entries: Vec<(String, Act)>, x: f32, y: f32) {
        self.menu_acts = entries.iter().map(|e| e.1.clone()).collect();
        let items: Vec<MenuEntry> = entries
            .iter()
            .enumerate()
            .map(|(n, (l, _))| MenuEntry { label: ss(l), id: n as i32, sep: l.is_empty() })
            .collect();
        let ui = self.ui();
        ui.set_menu_items(ModelRc::from(Rc::new(VecModel::from(items))));
        ui.set_menu_x(x);
        ui.set_menu_y(y);
        ui.invoke_show_menu();
    }

    fn song_menu(&mut self, its: Vec<Item>, x: f32, y: f32, queue_idx: Option<usize>) {
        let it = its[0].clone();
        let mut e: Vec<(String, Act)> = vec![("Play next".into(), Act::PlayNext), ("Add to queue".into(), Act::AddQueue), ("Start radio".into(), Act::Radio)];
        if it.album_id.is_some() {
            e.push(("Go to album".into(), Act::GoAlbum));
        }
        if it.artist_id.is_some() {
            e.push(("Go to artist".into(), Act::GoArtist));
        }
        if self.signed_in() {
            e.push((String::new(), Act::Open));
            let l = self.is_liked(&it);
            e.push((if l { "Remove from Liked music" } else { "Like" }.into(), Act::Like(!l)));
            e.push(("Add to playlist…".into(), Act::PlaylistMenu));
        }
        if let Some(q) = queue_idx {
            e.push((String::new(), Act::Open));
            e.push(("Remove from queue".into(), Act::Unqueue(vec![q])));
        }
        self.menu_items = its;
        self.show_menu(e, x, y);
    }

    fn row_menu(&mut self, i: usize, x: f32, y: f32) {
        let Some(it) = self.item_at(i) else { return };
        let q = if let Some(RowRef::Queued(q)) = self.refs.get(i) { Some(*q) } else { None };
        if it.kind == Kind::Song {
            self.song_menu(vec![it], x, y, q);
        } else {
            self.container_menu(it, x, y);
        }
    }

    fn card_menu(&mut self, i: usize, j: usize, x: f32, y: f32) {
        let Some(it) = self.card_item(i, j) else { return };
        if it.kind == Kind::Song {
            self.song_menu(vec![it], x, y, None);
        } else {
            self.container_menu(it, x, y);
        }
    }

    fn container_menu(&mut self, it: Item, x: f32, y: f32) {
        let mut e: Vec<(String, Act)> = vec![("Open".into(), Act::Open)];
        if it.kind != Kind::Artist {
            e.push(("Play".into(), Act::PlayAll(false)));
            e.push(("Shuffle".into(), Act::PlayAll(true)));
            e.push(("Add to queue".into(), Act::QueueAll));
        }
        self.menu_items = vec![it];
        self.show_menu(e, x, y);
    }

    fn menu_picked(&mut self, id: usize) {
        let Some(act) = self.menu_acts.get(id).cloned() else { return };
        let its = self.menu_items.clone();
        let first = its.first().cloned();
        match act {
            Act::PlayNext => self.enqueue(its, true),
            Act::AddQueue => self.enqueue(its, false),
            Act::Radio => {
                if let Some(f) = first {
                    self.start_radio(&f)
                }
            }
            Act::GoAlbum => {
                if let Some(a) = first.and_then(|f| f.album_id) {
                    self.open(View::Album(a), true)
                }
            }
            Act::GoArtist => {
                if let Some(a) = first.and_then(|f| f.artist_id) {
                    self.open(View::Artist(a), true)
                }
            }
            Act::Like(l) => {
                for s in its {
                    self.rate(&s, l);
                }
            }
            Act::PlaylistMenu => self.playlist_menu(),
            Act::AddTo(pid, title) => {
                let api = self.api.clone();
                let n = its.len();
                let vids: Vec<String> = its.into_iter().map(|s| s.id).collect();
                bg(move || api.add_to_playlist(&pid, &vids), move |a, _| a.status(&format!("Added {n} to {title}")));
            }
            Act::Unqueue(idx) => {
                for q in idx {
                    if Some(q) == self.qi || q >= self.queue.len() {
                        continue;
                    }
                    self.queue.remove(q);
                    if let Some(c) = self.qi {
                        if q < c {
                            self.qi = Some(c - 1);
                        }
                    }
                }
                if self.view == View::Queue {
                    self.render_queue();
                }
            }
            Act::Open => {
                if let Some(f) = first {
                    self.open_item(&f)
                }
            }
            Act::PlayAll(sh) => {
                if let Some(f) = first {
                    self.play_container(&f, sh, false)
                }
            }
            Act::QueueAll => {
                if let Some(f) = first {
                    self.play_container(&f, false, true)
                }
            }
            Act::Switch(p, n) => self.switch_account(p, n),
            Act::SignOut => self.sign_out(),
        }
    }

    fn playlist_menu(&mut self) {
        let x = self.ui().get_menu_x();
        let y = self.ui().get_menu_y();
        let Some(pls) = self.pl_cache.clone() else {
            self.status("Loading your playlists…");
            let api = self.api.clone();
            bg(
                move || api.browse("FEmusic_liked_playlists"),
                move |a, p: Page| {
                    a.pl_cache = Some(p.sections.into_iter().flat_map(|s| s.items).filter(|i| i.kind == Kind::Playlist && i.id != "VLLM").collect());
                    a.status("");
                    a.playlist_menu();
                },
            );
            return;
        };
        let e: Vec<(String, Act)> = pls.iter().take(18).map(|p| (p.title.clone(), Act::AddTo(p.id.clone(), p.title.clone()))).collect();
        if e.is_empty() {
            self.status("No playlists to add to");
            return;
        }
        self.show_menu(e, x, y);
    }

    // ------------------------------------------------------------ queue / playback
    fn play_container(&mut self, it: &Item, shuffle: bool, add: bool) {
        self.status("Loading…");
        let api = self.api.clone();
        let it2 = it.clone();
        bg(
            move || {
                let id = if it2.kind == Kind::Playlist && !it2.id.starts_with("VL") { format!("VL{}", it2.id) } else { it2.id.clone() };
                let mut p = api.browse(&id)?;
                fill_album(&mut p, it2.kind == Kind::Album);
                Ok(p.sections.into_iter().filter(|s| s.style == Style::List).flat_map(|s| s.items).filter(|i| i.kind == Kind::Song && i.ok).collect::<Vec<_>>())
            },
            move |a, tracks: Vec<Item>| {
                a.status("");
                if add {
                    a.enqueue(tracks, false);
                } else {
                    a.play_list(tracks, 0, Some(shuffle));
                }
            },
        );
    }

    fn play_list(&mut self, songs: Vec<Item>, idx: usize, shuffle: Option<bool>) {
        let mut q: Vec<Item> = songs.into_iter().filter(|s| s.ok).collect();
        if q.is_empty() {
            return;
        }
        self.queue_src = None;
        if let Some(sh) = shuffle {
            if sh != self.sb("shuffle") {
                self.s["shuffle"] = json!(sh);
                self.save();
                self.ui().set_shuffle(sh);
            }
        }
        let mut idx = idx.min(q.len() - 1);
        if self.sb("shuffle") {
            let first = if shuffle == Some(true) { q.remove(rand_below(q.len())) } else { q.remove(idx) };
            shuffle_vec(&mut q);
            q.insert(0, first);
            idx = 0;
        }
        self.queue = q;
        self.play_index(idx);
    }

    fn enqueue(&mut self, songs: Vec<Item>, next: bool) {
        let n = songs.len();
        match self.qi {
            Some(q) if next => {
                let at = (q + 1).min(self.queue.len());
                self.queue.splice(at..at, songs);
            }
            _ => self.queue.extend(songs),
        }
        if self.qi.is_none() && !self.queue.is_empty() {
            self.play_index(0);
        }
        self.status(&format!("{n} added to queue"));
        if self.view == View::Queue {
            self.render_queue();
        }
    }

    fn start_radio(&mut self, song: &Item) {
        self.status("Starting radio…");
        let api = self.api.clone();
        let s = song.clone();
        bg(
            move || api.radio(&s.id).map(|t| (s, t)),
            |a, (s, mut tracks): (Item, Vec<Item>)| {
                if tracks.first().map(|t| t.id != s.id).unwrap_or(true) {
                    tracks.insert(0, s);
                }
                a.queue = tracks;
                a.queue_src = None;
                a.play_index(0);
                a.status("Radio");
            },
        );
    }

    fn play_watch(&mut self, vid: Option<String>, playlist: Option<String>, label: &'static str) {
        self.status("Starting radio…");
        let api = self.api.clone();
        bg(
            move || {
                let mut body = json!({"enablePersistentPlaylistPanel": true, "isAudioOnly": true, "tunerSettingValue": "AUTOMIX_SETTING_NORMAL", "params": "wAEB"});
                if let Some(v) = vid {
                    body["videoId"] = json!(v);
                }
                if let Some(p) = playlist {
                    body["playlistId"] = json!(p);
                }
                let v = api.post("next", body, "")?;
                Ok(api::parse_page(&v).sections.into_iter().flat_map(|s| s.items).filter(|i| i.kind == Kind::Song && i.ok).collect::<Vec<_>>())
            },
            move |a, tracks: Vec<Item>| {
                if tracks.is_empty() {
                    a.status("Nothing to play");
                    return;
                }
                a.queue = tracks;
                a.queue_src = None;
                a.play_index(0);
                a.status(label);
            },
        );
    }

    fn play_index(&mut self, i: usize) {
        if i >= self.queue.len() {
            return;
        }
        self.end_track();
        self.qi = Some(i);
        self.pgen += 1;
        self.current = Some(self.queue[i].clone());
        self.loading = true;
        self.show_now();
        let vid = self.queue[i].id.clone();
        self.resolver.request(&vid, 0, self.pgen);
        if self.signed_in() {
            self.watch = Some(Watch::new(self.pgen, vid));
        }
    }

    fn on_resolved(&mut self, vid: String, res: Result<Arc<resolver::Resolved>, String>, tag: u64) {
        if tag != self.pgen {
            return;
        }
        let c = match res {
            Ok(c) => c,
            Err(e) => {
                log!("can't play {vid}: {e}");
                let t: String = self.current.as_ref().map(|c| c.title.chars().take(40).collect()).unwrap_or_default();
                self.status(&format!("Can't play “{t}”, skipping"));
                self.loading = false;
                let g = self.pgen;
                after(800, move |a| {
                    if a.pgen == g {
                        a.next(true);
                    }
                });
                return;
            }
        };
        let wait = c.avail - api::now_secs() as f64;
        if wait > 0.0 {
            self.status(&format!("Starting in {:.0} s (YouTube's stream delay)…", wait.ceil()));
            let ms = (wait * 1000.0) as u64 + 300;
            after(ms, move |a| a.on_resolved(vid, Ok(c), tag));
            return;
        }
        let m = &self.mpv;
        let ua = c.headers.iter().find(|(k, _)| k.eq_ignore_ascii_case("user-agent")).map(|(_, v)| v.clone()).unwrap_or_default();
        let _ = m.set_str("user-agent", &ua);
        let _ = m.command(&["change-list", "http-header-fields", "clr", ""]);
        for (k, v) in &c.headers {
            if !k.eq_ignore_ascii_case("user-agent") {
                let _ = m.command(&["change-list", "http-header-fields", "append", &format!("{k}: {v}")]);
            }
        }
        if let Some(t) = &self.current {
            // shown in the Windows media flyout (SMTC)
            let title = if t.artists.is_empty() { t.title.clone() } else { format!("{} - {}", t.title, t.artists) };
            let _ = m.set_str("force-media-title", &title);
        }
        if let Err(e) = m.command(&["loadfile", &c.url, "replace"]) {
            log!("loadfile {e}");
        }
        m.set_flag("pause", false);
        self.loading = false;
        self.status("");
        if let Some(cur) = self.current.as_mut() {
            if cur.secs.is_none() {
                cur.secs = c.secs.map(|s| s as u32);
            }
        }
        if self.view == View::Queue {
            if let Some(mut r) = self.rows.row_data(0) {
                if r.kind == 7 {
                    r.sub2 = ss("Now playing");
                    self.rows.set_row_data(0, r);
                }
            }
        }
        // prefetch the next one so the change is quick
        if let Some(n) = self.next_index() {
            let v = self.queue[n].id.clone();
            self.resolver.request(&v, 1, 0);
        }
        // like state + "played" report for your history
        if self.signed_in() {
            let g = self.pgen;
            if !self.liked.contains_key(&vid) {
                let api = self.api.clone();
                let v2 = vid.clone();
                bg(
                    move || api.like_status(&v2).map(|l| (v2, l)),
                    move |a, (v, l): (String, Option<bool>)| {
                        if let Some(l) = l {
                            a.liked.insert(v, l);
                            if a.pgen == g {
                                a.show_like();
                            }
                        }
                    },
                );
            }
            after(15000, move |a| a.start_reporting(g));
        }
    }

    /// 15 s in: fetch the track's tracking URLs, then report the play (this is what creates the
    /// history entry) together with what has been heard so far. Skipping before 15 s reports
    /// nothing at all, which is why this waits.
    fn start_reporting(&mut self, g: u64) {
        let vid = match self.watch.as_mut() {
            Some(w) if w.pgen == g && w.play.is_none() && !w.fetching => {
                w.fetching = true;
                w.vid.clone()
            }
            _ => return,
        };
        let api = self.api.clone();
        std::thread::spawn(move || match api.play_tracking(&vid) {
            Ok(p) => {
                let p = Arc::new(p);
                post(move |a| {
                    let mine = match a.watch.as_mut() {
                        Some(w) if w.pgen == g => {
                            w.play = Some(p);
                            w.fetching = false;
                            true
                        }
                        _ => false,
                    };
                    if mine {
                        a.ping_watch(false);
                    }
                });
            }
            Err(e) => {
                log!("tracking failed {e}");
                post(move |a| {
                    if let Some(w) = a.watch.as_mut() {
                        if w.pgen == g {
                            w.fetching = false;
                        }
                    }
                });
            }
        });
    }

    /// The ping as a job, so quit() can wait for it instead of letting the process kill the thread.
    /// None when there is nothing to report yet (no tracking URLs, or no new seconds heard).
    fn ping_job(&mut self, last: bool) -> Option<impl FnOnce() + Send + 'static> {
        let w = self.watch.as_mut()?;
        let play = w.play.clone()?;
        let heard = w.heard();
        if !last && heard - w.sent < 1.0 {
            return None;
        }
        let segs = w.segs.clone();
        let vid = w.vid.clone();
        w.sent = heard;
        w.next_ping = api::now_f64() + PING_EVERY;
        let api = self.api.clone();
        Some(move || {
            let tail = if last { " (final)" } else { "" };
            match api.report_watchtime(&play, &segs, if last { "paused" } else { "playing" }, last) {
                Ok(()) => log!("watchtime reported {vid} {heard:.0}s{tail}"),
                Err(e) => log!("watchtime report failed {e}"),
            }
        })
    }

    fn ping_watch(&mut self, last: bool) {
        if let Some(job) = self.ping_job(last) {
            std::thread::spawn(job);
        }
    }

    /// Flush the final ping for the track that is ending and forget it.
    fn end_track(&mut self) {
        self.ping_watch(true);
        self.watch = None;
    }

    fn next_index(&self) -> Option<usize> {
        let q = self.qi?;
        if self.repeat() == "one" {
            return Some(q);
        }
        if q + 1 < self.queue.len() {
            return Some(q + 1);
        }
        if self.repeat() == "all" && !self.queue.is_empty() {
            return Some(0);
        }
        None
    }

    fn on_end_file(&mut self, reason: i32) {
        // 0 EOF, 4 error; 2 = stopped by a new loadfile
        if (reason != 0 && reason != 4) || self.loading {
            return;
        }
        if reason == 4 {
            self.status("Stream error, skipping");
        }
        self.next(true);
    }

    fn next(&mut self, auto: bool) {
        let Some(q) = self.qi else {
            if !self.queue.is_empty() {
                self.play_index(0);
            }
            return;
        };
        if auto && self.repeat() == "one" {
            self.play_index(q);
        } else if q + 1 < self.queue.len() {
            self.play_index(q + 1);
        } else if self.repeat() == "all" {
            self.play_index(0);
        } else if self.sb("autoplay") && self.current.is_some() {
            self.autoplay();
        } else if auto {
            self.stop();
        }
    }

    fn autoplay(&mut self) {
        let Some(seed) = self.current.clone() else { return };
        self.status("Autoplay: finding similar songs…");
        let api = self.api.clone();
        bg(
            move || api.radio(&seed.id),
            |a, tracks: Vec<Item>| {
                let have: std::collections::HashSet<String> = a.queue.iter().map(|s| s.id.clone()).collect();
                let new: Vec<Item> = tracks.into_iter().filter(|t| !have.contains(&t.id)).collect();
                if new.is_empty() {
                    a.status("End of queue");
                    return;
                }
                a.queue.extend(new);
                let n = a.qi.map(|q| q + 1).unwrap_or(0);
                a.status("");
                a.play_index(n);
            },
        );
    }

    fn prev(&mut self) {
        let Some(q) = self.qi else { return };
        let pos = self.mpv.get_f64("time-pos").unwrap_or(0.0);
        if pos > 4.0 || q == 0 {
            let _ = self.mpv.command(&["seek", "0", "absolute"]);
        } else {
            self.play_index(q - 1);
        }
    }

    fn toggle(&mut self) {
        if self.current.is_none() {
            if !self.queue.is_empty() {
                self.play_index(0);
            }
            return;
        }
        if self.mpv.get_flag("idle-active").unwrap_or(true) && !self.loading {
            if let Some(q) = self.qi {
                self.play_index(q);
            }
            return;
        }
        let p = self.mpv.get_flag("pause").unwrap_or(false);
        self.mpv.set_flag("pause", !p);
        self.tick();
    }

    fn set_pause(&mut self, p: bool) {
        if !self.mpv.get_flag("idle-active").unwrap_or(true) {
            self.mpv.set_flag("pause", p);
        } else if !p {
            self.toggle();
        }
    }

    fn stop(&mut self) {
        self.end_track();
        let _ = self.mpv.command(&["stop"]);
        self.pgen += 1;
        self.loading = false;
    }

    fn toggle_shuffle(&mut self) {
        let on = !self.sb("shuffle");
        self.s["shuffle"] = json!(on);
        if on {
            if let Some(q) = self.qi {
                let mut rest = self.queue.split_off(q + 1);
                shuffle_vec(&mut rest);
                self.queue.extend(rest);
            }
        }
        self.ui().set_shuffle(on);
        self.save();
        if self.view == View::Queue {
            self.render_queue();
        }
    }

    fn toggle_repeat(&mut self) {
        let r = match self.repeat() {
            "off" => "all",
            "all" => "one",
            _ => "off",
        };
        self.s["repeat"] = json!(r);
        self.ui().set_repeat(match r {
            "all" => 1,
            "one" => 2,
            _ => 0,
        });
        self.save();
    }

    fn toggle_autoplay(&mut self) {
        let on = !self.sb("autoplay");
        self.s["autoplay"] = json!(on);
        self.ui().set_autoplay(on);
        self.save();
    }

    fn toggle_like(&mut self) {
        let Some(c) = self.current.clone() else { return };
        if !self.signed_in() {
            self.status("Sign in to like songs");
            return;
        }
        let l = !self.is_liked(&c);
        self.rate(&c, l);
    }

    fn rate(&mut self, song: &Item, like: bool) {
        let api = self.api.clone();
        let vid = song.id.clone();
        bg(
            move || api.rate(&vid, like).map(|_| vid),
            move |a, vid: String| {
                a.liked.insert(vid.clone(), like);
                a.show_like();
                a.refresh_rows(|r, it| {
                    if it.id == vid {
                        r.liked = like;
                    }
                });
                a.status(if like { "Added to Liked music" } else { "Removed from Liked music" });
            },
        );
    }

    fn show_like(&mut self) {
        let on = self.current.as_ref().map(|c| self.is_liked(c)).unwrap_or(false);
        self.ui().set_liked(on);
        if self.view == View::Queue {
            if let Some(mut r) = self.rows.row_data(0) {
                if r.kind == 7 {
                    r.b1 = ss(if on { "Liked" } else { "Like" });
                    self.rows.set_row_data(0, r);
                }
            }
        }
    }

    /// Update song rows / song cards in place (now-playing marks, likes).
    fn refresh_rows(&mut self, f: impl Fn(&mut Row, &Item)) {
        for i in 0..self.refs.len() {
            if let Some(it) = self.item_at(i) {
                if it.kind == Kind::Song {
                    if let Some(mut r) = self.rows.row_data(i) {
                        let before = (r.now, r.liked);
                        f(&mut r, &it);
                        if before != (r.now, r.liked) {
                            self.rows.set_row_data(i, r);
                        }
                    }
                }
            }
        }
    }

    fn show_now(&mut self) {
        let Some(t) = self.current.clone() else { return };
        let ui = self.ui();
        ui.set_has_track(true);
        ui.set_np_title(ss(&t.title));
        let sub = if t.album.is_empty() { t.artists.clone() } else { format!("{}  •  {}", t.artists, t.album) };
        ui.set_np_artist(ss(&sub));
        ui.set_win_title(ss(&format!("{} - {}  ·  Minim", t.title, t.artists)));
        ui.set_np_art(Image::default());
        self.show_like();
        let id = t.id.clone();
        self.refresh_rows(|r, it| r.now = it.id == id);
        // song cards
        for i in 0..self.refs.len() {
            if let RowRef::Cards(si, m) = &self.refs[i] {
                let items: Vec<Item> = match self.page.sections.get(*si) {
                    Some(s) if s.style == Style::List => s.items.iter().filter(|i| i.kind != Kind::Song).cloned().collect(),
                    Some(s) => s.items.clone(),
                    None => continue,
                };
                for (j, it) in items.iter().enumerate() {
                    if it.kind != Kind::Song {
                        continue;
                    }
                    if let Some(mut c) = m.row_data(j) {
                        let now = it.id == id;
                        if c.now != now {
                            c.now = now;
                            m.set_row_data(j, c);
                        }
                    }
                }
            }
        }
        if self.view == View::Queue {
            self.render_queue();
        }
        if let Some(th) = t.thumb.clone() {
            let px = ((56.0 * self.scale).ceil() as u32).max(16);
            let r = ((6.0 * self.scale).ceil() as u32).max(2);
            let g = self.pgen;
            self.img(&th, px, Shape::Rounded(r), Target::Bar(g));
        }
    }

    fn tick(&mut self) {
        let ui = self.ui();
        let pos = if self.loading { 0.0 } else { self.mpv.get_f64("time-pos").unwrap_or(0.0) };
        let dur = self.mpv.get_f64("duration").filter(|d| *d > 0.0).or(self.current.as_ref().and_then(|c| c.secs.map(|s| s as f64))).unwrap_or(0.0);
        ui.set_progress(if dur > 0.0 { (pos / dur).clamp(0.0, 1.0) as f32 } else { 0.0 });
        ui.set_duration(dur as f32);
        ui.set_pos_text(ss(&if self.loading { "loading…".into() } else { fmt_time(pos) }));
        ui.set_dur_text(ss(&fmt_time(dur)));
        let paused = self.mpv.get_flag("pause").unwrap_or(true) || self.mpv.get_flag("idle-active").unwrap_or(true);
        ui.set_playing(!paused && !self.loading);
        ui.set_loading(self.loading);
        // collect the spans actually heard, for the watchtime report
        if !paused && !self.loading && pos > 0.0 {
            let g = self.pgen;
            if let Some(w) = self.watch.as_mut() {
                if w.pgen == g {
                    w.at(pos);
                }
            }
        }
        if self.watch.as_ref().is_some_and(|w| w.play.is_some() && api::now_f64() >= w.next_ping) {
            self.ping_watch(false);
        }
    }

    fn mem_tick(&mut self) {
        let (_, private) = sys::mem_mb();
        let helper = if self.resolver.helper_running() { " + yt-dlp" } else { "" };
        self.ui().set_ram(ss(&format!("{private:.0} MB{helper}")));
        if self.sb("trim") && self.ui().window().is_minimized() {
            sys::trim_ram();
        }
    }

    fn seek(&mut self, f: f32) {
        if let Some(d) = self.mpv.get_f64("duration") {
            let _ = self.mpv.command(&["seek", &format!("{:.2}", f as f64 * d), "absolute"]);
        }
    }

    fn set_volume(&mut self, v: f32) {
        let v = v.clamp(0.0, 100.0).round();
        self.mpv.set_f64("volume", v as f64);
        self.ui().set_volume(v);
        self.s["volume"] = json!(v as i64);
    }

    fn quit(&mut self) {
        // a spawned ping would die with the process, so wait a moment for this one
        if let Some(job) = self.ping_job(true) {
            let (tx, rx) = std::sync::mpsc::channel();
            std::thread::spawn(move || {
                job();
                let _ = tx.send(());
            });
            let _ = rx.recv_timeout(Duration::from_millis(2500));
        }
        self.watch = None;
        let w = self.ui().window().size();
        let p = self.ui().window().position();
        if !self.ui().window().is_minimized() && w.width > 200 {
            self.s["geometry"] = json!(format!("{}x{}+{}+{}", w.width, w.height, p.x, p.y));
        }
        self.save();
        self.resolver.shutdown();
        let _ = self.mpv.command(&["stop"]);
    }
}

fn accent_from(r: u8, g: u8, b: u8) -> Color {
    let (mut r, mut g, mut b) = (r as f32, g as f32, b as f32);
    let mx = r.max(g).max(b).max(1.0);
    if mx < 150.0 {
        // lift dark colours so the accent stays visible on the dark UI
        let k = 170.0 / mx;
        r = (r * k).min(255.0);
        g = (g * k).min(255.0);
        b = (b * k).min(255.0);
    }
    if r.max(g).max(b) - r.min(g).min(b) < 28.0 {
        return Color::from_rgb_u8(0xe8, 0x58, 0x4f);
    }
    Color::from_rgb_u8(r as u8, g as u8, b as u8)
}

fn rand_u64() -> u64 {
    use std::sync::atomic::{AtomicU64, Ordering};
    static S: AtomicU64 = AtomicU64::new(0);
    let mut x = S.load(Ordering::Relaxed);
    if x == 0 {
        x = api::now_secs() ^ ((std::process::id() as u64) << 32) | 1;
    }
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
    S.store(x, Ordering::Relaxed);
    x
}

fn rand_below(n: usize) -> usize {
    (rand_u64() % n.max(1) as u64) as usize
}

fn shuffle_vec<T>(v: &mut [T]) {
    for i in (1..v.len()).rev() {
        v.swap(i, rand_below(i + 1));
    }
}

/// Album tracks come without art or artists: take them from the album header.
fn fill_album(p: &mut Page, is_album: bool) {
    if !is_album {
        return;
    }
    let h = p.header.clone().unwrap_or_default();
    for s in &mut p.sections {
        for it in &mut s.items {
            if it.kind != Kind::Song {
                continue;
            }
            if it.thumb.is_none() {
                it.thumb = h.thumb.clone();
            }
            if it.artists.is_empty() {
                it.artists = h.author.clone();
                it.sub = h.author.clone();
            }
            if it.artist_id.is_none() {
                it.artist_id = h.author_id.clone();
            }
            if it.album.is_empty() {
                it.album = h.title.clone();
            }
        }
    }
}

fn fetch(api: &Api, v: &View) -> Result<Page, String> {
    match v {
        View::Home => api.home(),
        View::Search(q) => api.search(q),
        View::Playlist(id, _) => api.browse(id),
        View::Album(id) => {
            let mut p = api.browse(id)?;
            if let Some(h) = &p.header {
                let alb = id.clone();
                let title = h.title.clone();
                for s in &mut p.sections {
                    for it in &mut s.items {
                        if it.album_id.is_none() && it.kind == Kind::Song {
                            it.album_id = Some(alb.clone());
                            it.album = title.clone();
                        }
                    }
                }
            }
            fill_album(&mut p, true);
            Ok(p)
        }
        View::Artist(id) => api.browse(id),
        View::Library => {
            let mut page = Page::default();
            for (bid, title) in [("FEmusic_liked_playlists", "Playlists"), ("FEmusic_liked_albums", "Albums"), ("FEmusic_library_corpus_artists", "Artists")] {
                match api.browse(bid) {
                    Ok(p) => {
                        let mut items: Vec<Item> = p.sections.into_iter().flat_map(|s| s.items).collect();
                        if title == "Playlists" && !items.iter().any(|i| i.id == "VLLM") {
                            items.insert(0, Item { kind: Kind::Playlist, id: "VLLM".into(), title: "Liked music".into(), sub: "Auto playlist".into(), ok: true, ..Default::default() });
                        }
                        page.sections.push(api::Section { title: title.into(), items, style: Style::Grid, more: None, cont: None });
                    }
                    Err(e) if title == "Playlists" => return Err(e),
                    Err(e) => log!("library {bid}: {e}"),
                }
            }
            Ok(page)
        }
        View::Queue => Ok(Page::default()),
    }
}

// ================================================================ main
fn main() {
    if !sys::single_instance() {
        return;
    }
    sys::set_app_id("Minim.Player");
    let base = find_base();
    let data = PathBuf::from(std::env::var("LOCALAPPDATA").unwrap_or_else(|_| ".".into())).join("Minim");
    let _ = std::fs::create_dir_all(&data);
    let logp = data.join("minim-rs.log");
    let _ = std::fs::rename(&logp, data.join("minim-rs.prev.log"));
    if let Ok(f) = std::fs::File::create(&logp) {
        let _ = LOGF.set(Mutex::new(f));
    }
    log!("start, base {}", base.display());
    let paths = Paths { auth: data.join("browser.json"), settings: data.join("settings.json"), base: base.clone(), data: data.clone() };
    let s = load_settings(&paths.settings);

    // ---- player
    let dll = base.join("bin").join("libmpv-2.dll");
    let mpv = match mpv::Mpv::load(&dll) {
        Ok(m) => Arc::new(m),
        Err(e) => {
            log!("{e}");
            std::process::exit(1);
        }
    };
    let mute = std::env::var("MINIM_MUTE").ok().as_deref() == Some("1");
    let opts: &[(&str, &str)] = &[
        ("video", "no"),
        ("ytdl", "no"),
        ("vo", "null"),
        ("idle", "yes"),
        ("keep-open", "no"),
        ("terminal", "no"),
        ("input-default-bindings", "no"),
        ("input-vo-keyboard", "no"),
        ("osc", "no"),
        ("cache", "yes"),
        ("demuxer-max-bytes", "6MiB"),
        ("demuxer-max-back-bytes", "1MiB"),
        ("audio-buffer", "0.5"),
        ("gapless-audio", "weak"),
        ("audio-client-name", "Minim"),
        ("volume-max", "100"),
        ("replaygain", "track"),
        ("media-controls", "yes"),
    ];
    for (k, v) in opts {
        if let Err(e) = mpv.set_option(k, v) {
            log!("mpv option {e}");
        }
    }
    if mute {
        let _ = mpv.set_option("ao", "null");
    }
    let vol = s.get("volume").and_then(|v| v.as_f64()).unwrap_or(70.0);
    let _ = mpv.set_option("volume", &format!("{vol}"));
    if let Err(e) = mpv.initialize() {
        log!("mpv init {e}");
        std::process::exit(1);
    }
    // media keys / the Windows media flyout arrive as key presses
    for (key, msg) in [("NEXT", "next"), ("PREV", "prev"), ("PLAYPAUSE", "toggle"), ("PLAY", "play"), ("PAUSE", "pause"), ("STOP", "pause")] {
        if let Err(e) = mpv.command(&["keybind", key, &format!("script-message minim-{msg}")]) {
            log!("keybind {e}");
        }
    }
    {
        let m = mpv.clone();
        std::thread::Builder::new()
            .name("mpv-events".into())
            .spawn(move || {
                loop {
                    match m.wait_event() {
                        Some(mpv::MpvEvent::Shutdown) => break,
                        Some(mpv::MpvEvent::EndFile { reason, error }) => {
                            if reason == 4 {
                                log!("mpv end-file error {error}");
                            }
                            post(move |a| a.on_end_file(reason));
                        }
                        Some(mpv::MpvEvent::Message(args)) => {
                            if let Some(cmd) = args.first().and_then(|a| a.strip_prefix("minim-")).map(String::from) {
                                post(move |a| match cmd.as_str() {
                                    "next" => a.next(false),
                                    "prev" => a.prev(),
                                    "toggle" => a.toggle(),
                                    "play" => a.set_pause(false),
                                    "pause" => a.set_pause(true),
                                    _ => {}
                                });
                            }
                        }
                        Some(mpv::MpvEvent::Log(l)) => log!("mpv {}", l.chars().take(300).collect::<String>()),
                        _ => {}
                    }
                }
            })
            .unwrap();
    }

    // ---- ui
    let ui = AppWindow::new().unwrap();
    let rows = Rc::new(VecModel::<Row>::default());
    ui.set_rows(ModelRc::from(rows.clone()));
    ui.set_volume(vol as f32);
    ui.set_shuffle(s.get("shuffle").and_then(|v| v.as_bool()).unwrap_or(false));
    ui.set_repeat(match s.get("repeat").and_then(|v| v.as_str()).unwrap_or("off") {
        "all" => 1,
        "one" => 2,
        _ => 0,
    });
    ui.set_autoplay(s.get("autoplay").and_then(|v| v.as_bool()).unwrap_or(true));
    if let Some(g) = s.get("geometry").and_then(|v| v.as_str()) {
        let nums: Vec<i64> = g.split(['x', '+']).filter_map(|t| t.parse().ok()).collect();
        if nums.len() >= 2 && nums[0] >= 600 && nums[1] >= 400 {
            ui.window().set_size(slint::PhysicalSize::new(nums[0] as u32, nums[1] as u32));
        }
        if nums.len() >= 4 {
            ui.window().set_position(slint::PhysicalPosition::new(nums[2] as i32, nums[3] as i32));
        }
    }

    let python = base.join("venv").join("Scripts").join("python.exe");
    let resolver = resolver::Resolver::new(
        python.clone(),
        base.join("minim_helper.py"),
        Box::new(|vid, res, tag| post(move |a| a.on_resolved(vid, res, tag))),
    );
    let agent = api::agent();
    let app = App {
        ui: ui.as_weak(),
        api: Arc::new(Api::new(paths.auth.clone(), None, agent.clone())),
        loader: Loader::new(agent.clone()),
        agent,
        paths,
        s,
        mpv,
        resolver,
        python,
        rows,
        refs: Vec::new(),
        page: Page::default(),
        view: View::Home,
        history: Vec::new(),
        page_gen: 0,
        page_more: false,
        queue: Vec::new(),
        qi: None,
        queue_src: None,
        pgen: 0,
        current: None,
        loading: false,
        watch: None,
        liked: HashMap::new(),
        img_cache: HashMap::new(),
        img_order: VecDeque::new(),
        img_wait: HashMap::new(),
        menu_items: Vec::new(),
        menu_acts: Vec::new(),
        pl_cache: None,
        status_gen: 0,
        np_art: Image::default(),
        scale: 1.0,
        timers: Vec::new(),
    };
    APP.with(|a| *a.borrow_mut() = Some(app));

    // ---- callbacks (all deferred through post, so they never re-enter)
    ui.on_nav_clicked(|id| post(move |a| a.nav_clicked(&id)));
    ui.on_back(|| post(|a| a.back()));
    ui.on_search(|q| {
        let q = q.trim().to_string();
        if !q.is_empty() {
            post(move |a| a.open(View::Search(q), true));
        }
    });
    ui.on_row_activate(|i| post(move |a| a.row_activate(i as usize)));
    ui.on_row_play(|i| post(move |a| a.row_activate(i as usize)));
    ui.on_row_menu(|i, x, y| post(move |a| a.row_menu(i as usize, x, y)));
    ui.on_card_activate(|i, j| post(move |a| a.card_activate(i as usize, j as usize, false)));
    ui.on_card_play(|i, j| post(move |a| a.card_activate(i as usize, j as usize, true)));
    ui.on_card_menu(|i, j, x, y| post(move |a| a.card_menu(i as usize, j as usize, x, y)));
    ui.on_header_button(|i, b| post(move |a| a.header_button(i as usize, b)));
    ui.on_row_shown(|i| post(move |a| a.row_shown(i as usize)));
    ui.on_play_toggle(|| post(|a| a.toggle()));
    ui.on_next(|| post(|a| a.next(false)));
    ui.on_prev(|| post(|a| a.prev()));
    ui.on_shuffle_toggle(|| post(|a| a.toggle_shuffle()));
    ui.on_repeat_toggle(|| post(|a| a.toggle_repeat()));
    ui.on_like_toggle(|| post(|a| a.toggle_like()));
    ui.on_seek(|f| post(move |a| a.seek(f)));
    ui.on_set_volume(|v| post(move |a| a.set_volume(v)));
    ui.on_np_clicked(|| post(|a| a.open(View::Queue, true)));
    ui.on_artist_clicked(|| {
        post(|a| {
            if let Some(id) = a.current.as_ref().and_then(|c| c.artist_id.clone()) {
                a.open(View::Artist(id), true);
            }
        })
    });
    ui.on_menu_picked(|id| post(move |a| a.menu_picked(id as usize)));
    ui.on_account_clicked(|x, y| post(move |a| a.account_clicked(x, y)));
    ui.on_autoplay_toggle(|| post(|a| a.toggle_autoplay()));
    ui.on_signin_brave(|| post(|a| a.helper_job("signin", None)));
    ui.on_signin_paste(|t| {
        let t = t.to_string();
        post(move |a| a.helper_job("paste", Some(t)))
    });
    ui.window().on_close_requested(|| {
        with_app(|a| a.quit());
        let _ = slint::quit_event_loop();
        slint::CloseRequestResponse::HideWindow
    });

    // ---- timers
    let t1 = Timer::default();
    t1.start(TimerMode::Repeated, Duration::from_millis(500), || {
        with_app(|a| a.tick());
    });
    let t2 = Timer::default();
    t2.start(TimerMode::Repeated, Duration::from_secs(5), || {
        with_app(|a| a.mem_tick());
    });
    with_app(|a| {
        a.timers.push(t1);
        a.timers.push(t2);
        a.scale = a.ui().window().scale_factor();
        a.open(View::Home, false);
        a.init_api(false);
        a.mem_tick();
    });
    sys::low_priority();
    ui.run().unwrap();
    log!("bye");
    std::process::exit(0);
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A 500 ms tick plays a span; a seek opens a new one; only real listening counts.
    #[test]
    fn watch_spans() {
        let mut w = Watch::new(1, "abc".into());
        let mut t = 0.0;
        while t < 20.0 {
            t += 0.5;
            w.at(t);
        }
        assert_eq!(w.segs.len(), 1);
        // the span opens at the first position seen (0.5 s, one tick in), not at 0
        assert_eq!(w.segs[0], (0.5, 20.0));
        assert!((w.heard() - 19.5).abs() < 0.01, "{:?}", w.segs);

        // seek forward to 100 s, listen 5 s more: the skipped part is not reported as heard
        w.at(100.0);
        let mut t = 100.0;
        while t < 105.0 {
            t += 0.5;
            w.at(t);
        }
        assert_eq!(w.segs.len(), 2);
        assert_eq!(w.segs[0], (0.5, 20.0));
        assert_eq!(w.segs[1], (100.0, 105.0));
        assert!((w.heard() - 24.5).abs() < 0.01, "{:?}", w.segs);

        // a small backward jitter stays in the same span
        w.at(104.7);
        assert_eq!(w.segs.len(), 2);
        assert_eq!(w.segs[1].1, 105.0);

        // heavy seeking never grows the list without bound
        for i in 0..200 {
            w.at((i * 7 % 180) as f64);
        }
        assert!(w.segs.len() <= 60, "{} spans", w.segs.len());
    }
}
