//! YouTube Music (InnerTube WEB_REMIX) client: the same requests ytmusicapi makes, with generic parsers.
use serde_json::{Map, Value, json};
use sha1::{Digest, Sha1};
use std::path::PathBuf;
use std::sync::Mutex;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use crate::log;

const BASE: &str = "https://music.youtube.com/youtubei/v1/";
const KEY: &str = "AIzaSyC9XL3ZjWddXya6X74dJoCTL-WEYFDNX30";
const ORIGIN: &str = "https://music.youtube.com";
pub const UA_ANON: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:88.0) Gecko/20100101 Firefox/88.0";

pub fn agent() -> ureq::Agent {
    use ureq::tls::{RootCerts, TlsConfig, TlsProvider};
    ureq::Agent::config_builder()
        .tls_config(TlsConfig::builder().provider(TlsProvider::NativeTls).root_certs(RootCerts::PlatformVerifier).build())
        .timeout_global(Some(Duration::from_secs(30)))
        .http_status_as_error(false)
        .build()
        .into()
}

pub fn now_secs() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

pub fn now_f64() -> f64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs_f64()).unwrap_or(0.0)
}

/// (year, month, day) for a unix day number
fn civil(days: i64) -> (i64, u32, u32) {
    let z = days + 719468;
    let era = z.div_euclid(146097);
    let doe = z - era * 146097;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (yoe + era * 400 + if m <= 2 { 1 } else { 0 }, m, d)
}

fn client_version() -> String {
    let (y, m, d) = civil((now_secs() / 86400) as i64);
    format!("1.{y:04}{m:02}{d:02}.01.00")
}

fn cookie_get<'a>(cookie: &'a str, name: &str) -> Option<&'a str> {
    cookie.split(';').map(|p| p.trim()).find_map(|p| p.strip_prefix(name).and_then(|r| r.strip_prefix('=')))
}

struct Auth {
    headers: Vec<(String, String)>, // browser.json minus cookie/authorization
    cookie: String,
    sapisid: String,
    origin: String,
}

pub struct Api {
    agent: ureq::Agent,
    auth: Mutex<Option<Auth>>,
    pub user: Option<String>,
    visitor: Mutex<Option<String>>,
    lock: Mutex<()>,
    auth_path: PathBuf,
}

#[derive(Debug)]
pub struct HttpError(pub u16, pub String);

/// What one track reports to YouTube: the stats URLs from its player response and the client
/// playback nonce (cpn) that every ping for the track must carry, playback and watchtime alike.
pub struct Play {
    pub vid: String,
    cpn: String,
    playback: String,
    watchtime: Option<String>,
    /// track length in seconds; st/et never go past it
    pub len: f64,
    /// wall clock at creation, for the `rt` (real time) param
    at: f64,
    started: Mutex<bool>,
}

fn new_cpn(vid: &str) -> String {
    const CPNA: &[u8] = b"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_";
    let mut seed = now_secs() ^ (std::process::id() as u64) << 20 ^ vid.len() as u64;
    (0..16)
        .map(|_| {
            seed ^= seed << 13;
            seed ^= seed >> 7;
            seed ^= seed << 17;
            CPNA[(seed & 63) as usize] as char
        })
        .collect()
}

/// The watchtime params: the spans heard (st/et), the position reached (cmt) and how long the
/// track has been open (rt). Pure, so it can be checked in a test.
fn watchtime_query(p: &Play, segs: &[(f64, f64)], state: &str, last: bool) -> String {
    let cap = |t: f64| if p.len > 0.0 { t.clamp(0.0, p.len) } else { t.max(0.0) };
    let st: Vec<String> = segs.iter().map(|(s, _)| format!("{:.3}", cap(*s))).collect();
    let et: Vec<String> = segs.iter().map(|(_, e)| format!("{:.3}", cap(*e))).collect();
    let cmt = cap(segs.last().map(|(_, e)| *e).unwrap_or(0.0));
    let rt = now_f64() - p.at;
    let mut q = format!(
        "ver=2&c=WEB_REMIX&cpn={}&cmt={cmt:.3}&st={}&et={}&state={state}&rt={rt:.1}&volume=100&muted=0",
        p.cpn,
        st.join(","),
        et.join(",")
    );
    if last {
        q.push_str("&final=1");
    }
    q
}

fn with_query(base: &str, q: &str) -> String {
    let sep = if base.contains('?') { '&' } else { '?' };
    format!("{base}{sep}{q}")
}

impl Api {
    pub fn new(auth_path: PathBuf, user: Option<String>, agent: ureq::Agent) -> Api {
        let auth = load_auth(&auth_path);
        Api { agent, auth: Mutex::new(auth), user, visitor: Mutex::new(None), lock: Mutex::new(()), auth_path }
    }

    pub fn signed_in(&self) -> bool {
        self.auth.lock().unwrap().is_some()
    }

    fn header_list(&self, json_body: bool) -> Vec<(String, String)> {
        let mut h: Vec<(String, String)> = Vec::new();
        let a = self.auth.lock().unwrap();
        if let Some(a) = a.as_ref() {
            h.extend(a.headers.iter().cloned());
            h.push(("cookie".into(), a.cookie.clone()));
            let ts = now_secs();
            let mut s = Sha1::new();
            s.update(format!("{ts} {} {}", a.sapisid, a.origin).as_bytes());
            let hex: String = s.finalize().iter().map(|b| format!("{b:02x}")).collect();
            h.push(("authorization".into(), format!("SAPISIDHASH {ts}_{hex}")));
            if let Some(u) = &self.user {
                h.push(("X-Goog-PageId".into(), u.clone()));
            }
        } else {
            h.push(("user-agent".into(), UA_ANON.into()));
            h.push(("accept".into(), "*/*".into()));
            h.push(("origin".into(), ORIGIN.into()));
        }
        if json_body && !h.iter().any(|(k, _)| k.eq_ignore_ascii_case("content-type")) {
            h.push(("content-type".into(), "application/json".into()));
        }
        if let Some(v) = self.visitor.lock().unwrap().as_ref() {
            h.push(("X-Goog-Visitor-Id".into(), v.clone()));
        }
        h
    }

    /// ytcfg VISITOR_DATA, fetched once like ytmusicapi does (anonymous page load, no cookies)
    fn ensure_visitor(&self) {
        if self.visitor.lock().unwrap().is_some() {
            return;
        }
        let r = self.agent.get(ORIGIN).header("user-agent", UA_ANON).header("accept", "*/*").call();
        let mut v = String::new();
        if let Ok(mut resp) = r {
            if let Ok(t) = resp.body_mut().with_config().limit(8 << 20).read_to_string() {
                if let Some(i) = t.find("\"VISITOR_DATA\":\"") {
                    let rest = &t[i + 16..];
                    if let Some(j) = rest.find('"') {
                        v = rest[..j].to_string();
                    }
                }
            }
        }
        *self.visitor.lock().unwrap() = Some(v);
    }

    fn take_cookies(&self, url: &str, set_cookies: Vec<String>) {
        if set_cookies.is_empty() {
            return;
        }
        let host = url.split('/').nth(2).unwrap_or("").split(':').next().unwrap_or("").to_ascii_lowercase();
        if !host.ends_with("youtube.com") {
            return;
        }
        let mut guard = self.auth.lock().unwrap();
        let Some(a) = guard.as_mut() else { return };
        let (cookie, changed) = merge_set_cookies(&a.cookie, &set_cookies);
        if changed.is_empty() {
            return;
        }
        log!("cookies rotated {}", changed.join(" "));
        if let Some(s) = cookie_get(&cookie, "__Secure-3PAPISID") {
            a.sapisid = s.to_string();
        }
        a.cookie = cookie.clone();
        drop(guard);
        if let Err(e) = save_cookie(&self.auth_path, &cookie) {
            log!("cookie save failed {e}");
        }
    }

    pub fn post(&self, endpoint: &str, mut body: Value, extra: &str) -> Result<Value, String> {
        let _g = self.lock.lock().unwrap();
        self.ensure_visitor();
        let mut client = json!({"clientName": "WEB_REMIX", "clientVersion": client_version(), "hl": "en"});
        if client_version().is_empty() {
            client = json!({});
        }
        let mut user = Map::new();
        if let Some(u) = &self.user {
            user.insert("onBehalfOfUser".into(), json!(u));
        }
        body["context"] = json!({"client": client, "user": user});
        let signed = self.signed_in();
        let url = format!("{BASE}{endpoint}?alt=json{}{extra}", if signed { format!("&key={KEY}") } else { String::new() });
        let mut req = self.agent.post(&url);
        for (k, v) in self.header_list(true) {
            req = req.header(k, v);
        }
        let bytes = serde_json::to_vec(&body).unwrap();
        let mut resp = req.send(&bytes[..]).map_err(|e| format!("network: {e}"))?;
        let status = resp.status().as_u16();
        let sc: Vec<String> = resp.headers().get_all("set-cookie").iter().filter_map(|v| v.to_str().ok().map(String::from)).collect();
        self.take_cookies(&url, sc);
        let text = resp.body_mut().with_config().limit(96 << 20).read_to_string().map_err(|e| format!("read: {e}"))?;
        let v: Value = serde_json::from_str(&text).unwrap_or(Value::Null);
        if status >= 400 {
            let msg = v.pointer("/error/message").and_then(|m| m.as_str()).unwrap_or("").to_string();
            return Err(format!("HTTP {status}: {msg}"));
        }
        Ok(v)
    }

    fn get_auth(&self, url: &str) -> Result<u16, String> {
        let _g = self.lock.lock().unwrap();
        let mut req = self.agent.get(url);
        for (k, v) in self.header_list(false) {
            req = req.header(k, v);
        }
        let resp = req.call().map_err(|e| format!("network: {e}"))?;
        let status = resp.status().as_u16();
        let sc: Vec<String> = resp.headers().get_all("set-cookie").iter().filter_map(|v| v.to_str().ok().map(String::from)).collect();
        self.take_cookies(url, sc);
        Ok(status)
    }

    // ------------------------------------------------------------ endpoints
    pub fn browse(&self, id: &str) -> Result<Page, String> {
        Ok(parse_page(&self.post("browse", json!({"browseId": id}), "")?))
    }

    /// Next part of a long list; returns its items and the next continuation.
    pub fn more(&self, c: &Cont) -> Result<Page, String> {
        let v = match c {
            Cont::Token(t) => self.post("browse", json!({"continuation": t}), "")?,
            Cont::CToken(t) => self.post("browse", json!({}), &format!("&ctoken={t}&continuation={t}&type=next"))?,
        };
        Ok(parse_page(&v))
    }

    pub fn home(&self) -> Result<Page, String> {
        let mut page = self.browse("FEmusic_home")?;
        for _ in 0..3 {
            let Some(c) = page.more_sections.take() else { break };
            match self.more(&c) {
                Ok(p) => {
                    page.sections.extend(p.sections);
                    page.more_sections = p.more_sections;
                }
                Err(e) => {
                    log!("home continuation {e}");
                    break;
                }
            }
        }
        Ok(page)
    }

    pub fn search(&self, q: &str) -> Result<Page, String> {
        Ok(parse_page(&self.post("search", json!({"query": q}), "")?))
    }

    pub fn radio(&self, vid: &str) -> Result<Vec<Item>, String> {
        let v = self.post(
            "next",
            json!({"videoId": vid, "playlistId": format!("RDAMVM{vid}"), "params": "wAEB",
                   "enablePersistentPlaylistPanel": true, "isAudioOnly": true,
                   "tunerSettingValue": "AUTOMIX_SETTING_NORMAL"}),
            "",
        )?;
        let p = parse_page(&v);
        Ok(p.sections.into_iter().flat_map(|s| s.items).filter(|i| i.kind == Kind::Song && i.ok).collect())
    }

    /// Like state of one song (the web player asks the same "next" endpoint).
    pub fn like_status(&self, vid: &str) -> Result<Option<bool>, String> {
        let v = self.post(
            "next",
            json!({"videoId": vid, "enablePersistentPlaylistPanel": true, "isAudioOnly": true,
                   "tunerSettingValue": "AUTOMIX_SETTING_NORMAL",
                   "watchEndpointMusicSupportedConfigs": {"watchEndpointMusicConfig": {
                       "hasPersistentPlaylistPanel": true, "musicVideoType": "MUSIC_VIDEO_TYPE_ATV"}}}),
            "",
        )?;
        let s = v.pointer("/playerOverlays/playerOverlayRenderer/actions").and_then(|a| find(a, "likeStatus", 8)).and_then(|x| x.as_str());
        Ok(s.map(|s| s == "LIKE"))
    }

    pub fn rate(&self, vid: &str, like: bool) -> Result<(), String> {
        self.post(if like { "like/like" } else { "like/removelike" }, json!({"target": {"videoId": vid}}), "")?;
        Ok(())
    }

    pub fn add_to_playlist(&self, pid: &str, vids: &[String]) -> Result<(), String> {
        let pid = pid.strip_prefix("VL").unwrap_or(pid);
        let actions: Vec<Value> = vids
            .iter()
            .map(|v| json!({"action": "ACTION_ADD_VIDEO", "addedVideoId": v, "dedupeOption": "DEDUPE_OPTION_SKIP"}))
            .collect();
        let r = self.post("browse/edit_playlist", json!({"playlistId": pid, "actions": actions}), "")?;
        match r.get("status").and_then(|s| s.as_str()) {
            Some(s) if s.contains("SUCCEEDED") => Ok(()),
            Some(s) => Err(s.to_string()),
            None => Ok(()),
        }
    }

    /// One `player` call per track: the two stats URLs plus a fresh cpn. Reports nothing yet.
    pub fn play_tracking(&self, vid: &str) -> Result<Play, String> {
        let sts = now_secs() / 86400 - 1;
        let v = self.post(
            "player",
            json!({"video_id": vid, "playbackContext": {"contentPlaybackContext": {"signatureTimestamp": sts}}}),
            "",
        )?;
        let playback = v
            .pointer("/playbackTracking/videostatsPlaybackUrl/baseUrl")
            .and_then(|u| u.as_str())
            .ok_or("no tracking url")?
            .to_string();
        let watchtime = v
            .pointer("/playbackTracking/videostatsWatchtimeUrl/baseUrl")
            .and_then(|u| u.as_str())
            .map(String::from);
        let len = v
            .pointer("/videoDetails/lengthSeconds")
            .and_then(|l| l.as_str())
            .and_then(|l| l.parse::<f64>().ok())
            .unwrap_or(0.0);
        Ok(Play { vid: vid.to_string(), cpn: new_cpn(vid), playback, watchtime, len, at: now_f64(), started: Mutex::new(false) })
    }

    /// The "it was played" ping: this is what creates the history entry (ytmusicapi's
    /// add_history_item does just this). Sent once per track, whatever calls it first.
    pub fn report_play(&self, p: &Play) -> Result<(), String> {
        let mut sent = p.started.lock().unwrap();
        if *sent {
            return Ok(());
        }
        let st = self.get_auth(&with_query(&p.playback, &format!("ver=2&c=WEB_REMIX&cpn={}", p.cpn)))?;
        if st >= 400 {
            return Err(format!("HTTP {st}"));
        }
        *sent = true;
        log!("history reported {}", p.vid);
        Ok(())
    }

    /// How much of the track was really heard: the spans played (st/et, media seconds) and the
    /// position reached (cmt), the way the web player reports them. YouTube only credits
    /// listening time it is told about, so without these a play counts as a play of 0 seconds.
    /// Sends the playback ping first when it hasn't gone out yet: watchtime for a cpn YouTube
    /// never saw start is dropped.
    pub fn report_watchtime(&self, p: &Play, segs: &[(f64, f64)], state: &str, last: bool) -> Result<(), String> {
        self.report_play(p)?;
        let base = p.watchtime.as_deref().ok_or("no watchtime url")?;
        if segs.is_empty() {
            return Ok(());
        }
        let code = self.get_auth(&with_query(base, &watchtime_query(p, segs, state, last)))?;
        if code >= 400 { Err(format!("HTTP {code}")) } else { Ok(()) }
    }

    /// (logged in, account name). A revoked session answers 401 (brand channel) or logged_in=0.
    pub fn check(&self) -> Result<(bool, Option<String>), String> {
        let r = match self.post("account/account_menu", json!({}), "") {
            Ok(r) => r,
            Err(e) if e.contains("HTTP 401") => return Ok((false, None)),
            Err(e) => return Err(e),
        };
        let mut li = None;
        if let Some(sp) = r.pointer("/responseContext/serviceTrackingParams").and_then(|s| s.as_array()) {
            for s in sp {
                for p in s.get("params").and_then(|p| p.as_array()).into_iter().flatten() {
                    if p.get("key").and_then(|k| k.as_str()) == Some("logged_in") {
                        li = p.get("value").and_then(|v| v.as_str()).map(String::from);
                    }
                }
            }
        }
        if li.as_deref() == Some("0") {
            return Ok((false, None));
        }
        let name = r
            .pointer("/actions/0/openPopupAction/popup/multiPageMenuRenderer/header/activeAccountHeaderRenderer/accountName")
            .map(text);
        Ok((true, name))
    }

    /// Channels this login can switch to: (name, handle, pageId)
    pub fn accounts(&self) -> Result<Vec<(String, String, Option<String>)>, String> {
        let r = self.post("account/accounts_list", json!({}), "")?;
        let mut items = Vec::new();
        collect_key(&r, "accountItem", &mut items);
        Ok(items
            .into_iter()
            .map(|it| {
                let page = it
                    .pointer("/serviceEndpoint/selectActiveIdentityEndpoint/supportedTokens")
                    .and_then(|t| t.as_array())
                    .and_then(|t| t.iter().find_map(|x| x.pointer("/pageIdToken/pageId").and_then(|p| p.as_str()).map(String::from)));
                (text(&it["accountName"]), text(&it["channelHandle"]), page)
            })
            .collect())
    }
}

fn load_auth(path: &PathBuf) -> Option<Auth> {
    let s = std::fs::read_to_string(path).ok()?;
    let v: Value = serde_json::from_str(&s).ok()?;
    let m = v.as_object()?;
    let mut headers = Vec::new();
    let mut cookie = String::new();
    let mut origin = ORIGIN.to_string();
    for (k, v) in m {
        let val = v.as_str().unwrap_or("").to_string();
        match k.to_ascii_lowercase().as_str() {
            "cookie" => cookie = val,
            "authorization" => {}
            "origin" | "x-origin" => {
                origin = val.clone();
                headers.push((k.clone(), val));
            }
            _ => headers.push((k.clone(), val)),
        }
    }
    let sapisid = cookie_get(&cookie, "__Secure-3PAPISID")?.to_string();
    Some(Auth { headers, cookie, sapisid, origin })
}

/// Apply Set-Cookie lines to a cookie header. Returns the new header and the names that changed.
fn merge_set_cookies(cookie: &str, lines: &[String]) -> (String, Vec<String>) {
    let mut jar: Vec<(String, String)> = cookie
        .split(';')
        .filter_map(|p| p.split_once('=').map(|(k, v)| (k.trim().to_string(), v.trim().to_string())))
        .collect();
    let mut changed = Vec::new();
    let this_year = civil((now_secs() / 86400) as i64).0;
    for line in lines {
        let mut parts = line.split(';');
        let Some((name, val)) = parts.next().and_then(|f| f.split_once('=')) else { continue };
        let (name, val) = (name.trim().to_string(), val.trim().to_string());
        let mut gone = false;
        let mut domain_ok = true;
        for a in parts {
            let (k, v) = a.split_once('=').map(|(k, v)| (k.trim().to_ascii_lowercase(), v.trim())).unwrap_or((a.trim().to_ascii_lowercase(), ""));
            match k.as_str() {
                "domain" => domain_ok = v.trim_start_matches('.').to_ascii_lowercase().ends_with("youtube.com"),
                "max-age" => gone |= v.parse::<i64>().map(|n| n <= 0).unwrap_or(false),
                "expires" => {
                    // deletions use a date in the past (usually 1970)
                    if let Some(y) = v.split(|c: char| !c.is_ascii_digit()).filter(|t| t.len() == 4).find_map(|t| t.parse::<i64>().ok()) {
                        gone |= y < this_year;
                    }
                }
                _ => {}
            }
        }
        if !domain_ok {
            continue;
        }
        let pos = jar.iter().position(|(k, _)| *k == name);
        if gone {
            if let Some(p) = pos {
                jar.remove(p);
                changed.push(format!("-{name}"));
            }
        } else if let Some(p) = pos {
            if jar[p].1 != val {
                jar[p].1 = val;
                changed.push(name);
            }
        } else {
            jar.push((name.clone(), val));
            changed.push(name);
        }
    }
    (jar.iter().map(|(k, v)| format!("{k}={v}")).collect::<Vec<_>>().join("; "), changed)
}

fn save_cookie(path: &PathBuf, cookie: &str) -> Result<(), String> {
    let s = std::fs::read_to_string(path).map_err(|e| e.to_string())?;
    let mut v: Value = serde_json::from_str(&s).map_err(|e| e.to_string())?;
    v["cookie"] = json!(cookie);
    let tmp = path.with_extension("json.tmp");
    std::fs::write(&tmp, serde_json::to_string_pretty(&v).unwrap()).map_err(|e| e.to_string())?;
    std::fs::rename(&tmp, path).map_err(|e| e.to_string())
}

// ================================================================ data + parsing

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Kind {
    #[default]
    Song,
    Album,
    Artist,
    Playlist,
}

#[derive(Clone, Debug, Default)]
pub struct Item {
    pub kind: Kind,
    pub id: String,
    pub title: String,
    pub artists: String,
    pub artist_id: Option<String>,
    pub album: String,
    pub album_id: Option<String>,
    pub sub: String,
    pub secs: Option<u32>,
    pub thumb: Option<String>,
    pub ok: bool,
    pub like: Option<bool>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Style {
    Carousel,
    List,
    Grid,
    Top,
}

#[derive(Clone, Debug)]
pub enum Cont {
    Token(String),
    CToken(String),
}

#[derive(Clone, Debug)]
pub struct Section {
    pub title: String,
    pub items: Vec<Item>,
    pub style: Style,
    pub more: Option<String>,
    pub cont: Option<Cont>,
}

#[derive(Clone, Debug, Default)]
pub struct Header {
    pub title: String,
    pub sub: String,
    pub kind_line: String,
    pub thumb: Option<String>,
    pub radio: Option<String>,
    pub author: String,
    pub author_id: Option<String>,
}

#[derive(Clone, Debug, Default)]
pub struct Page {
    pub header: Option<Header>,
    pub sections: Vec<Section>,
    pub more_sections: Option<Cont>,
}

pub fn text(v: &Value) -> String {
    if let Some(s) = v.get("simpleText").and_then(|s| s.as_str()) {
        return s.to_string();
    }
    if let Some(r) = v.get("runs").and_then(|r| r.as_array()) {
        return r.iter().filter_map(|x| x.get("text").and_then(|t| t.as_str())).collect();
    }
    if let Some(s) = v.get("content").and_then(|s| s.as_str()) {
        return s.to_string();
    }
    String::new()
}

fn runs(v: &Value) -> &[Value] {
    v.get("runs").and_then(|r| r.as_array()).map(|a| a.as_slice()).unwrap_or(&[])
}

fn s<'a>(v: &'a Value, ptr: &str) -> Option<&'a str> {
    v.pointer(ptr).and_then(|x| x.as_str())
}

fn page_type(nav: &Value) -> &str {
    s(nav, "/browseEndpoint/browseEndpointContextSupportedConfigs/browseEndpointContextMusicConfig/pageType").unwrap_or("")
}

/// First value stored under `key`, depth-first, at most `depth` levels down.
pub fn find<'a>(v: &'a Value, key: &str, depth: usize) -> Option<&'a Value> {
    match v {
        Value::Object(m) => {
            if let Some(x) = m.get(key) {
                return Some(x);
            }
            if depth == 0 {
                return None;
            }
            m.values().find_map(|x| find(x, key, depth - 1))
        }
        Value::Array(a) if depth > 0 => a.iter().find_map(|x| find(x, key, depth - 1)),
        _ => None,
    }
}

fn collect_key<'a>(v: &'a Value, key: &str, out: &mut Vec<&'a Value>) {
    match v {
        Value::Object(m) => {
            for (k, x) in m {
                if k == key {
                    out.push(x);
                } else {
                    collect_key(x, key, out);
                }
            }
        }
        Value::Array(a) => a.iter().for_each(|x| collect_key(x, key, out)),
        _ => {}
    }
}

fn best_thumb(v: &Value) -> Option<String> {
    let t = find(v, "thumbnails", 6)?.as_array()?;
    t.iter()
        .filter(|x| x.get("url").and_then(|u| u.as_str()).is_some())
        .max_by_key(|x| x.get("width").and_then(|w| w.as_u64()).unwrap_or(0))
        .and_then(|x| x["url"].as_str())
        .map(|u| if u.starts_with("//") { format!("https:{u}") } else { u.to_string() })
}

pub fn parse_dur(t: &str) -> Option<u32> {
    let t = t.trim();
    if t.is_empty() || !t.contains(':') || !t.chars().all(|c| c.is_ascii_digit() || c == ':') {
        return None;
    }
    let mut v = 0u32;
    for p in t.split(':') {
        v = v * 60 + p.parse::<u32>().ok()?;
    }
    Some(v)
}

const TYPES: &[&str] = &["Song", "Video", "Episode", "Podcast", "Album", "Single", "EP", "Playlist", "Artist", "Profile", "Audiobook"];

/// Artists, album and duration from the secondary text runs of a song.
fn song_meta(rs: &[&Value], it: &mut Item) {
    let mut artists: Vec<String> = Vec::new();
    for r in rs {
        let nav = &r["navigationEndpoint"];
        let t = r.get("text").and_then(|t| t.as_str()).unwrap_or("");
        match page_type(nav) {
            "MUSIC_PAGE_TYPE_ARTIST" | "MUSIC_PAGE_TYPE_USER_CHANNEL" => {
                artists.push(t.to_string());
                if it.artist_id.is_none() {
                    it.artist_id = s(nav, "/browseEndpoint/browseId").map(String::from);
                }
            }
            "MUSIC_PAGE_TYPE_ALBUM" => {
                it.album = t.to_string();
                it.album_id = s(nav, "/browseEndpoint/browseId").map(String::from);
            }
            _ => {}
        }
    }
    let full: String = rs.iter().filter_map(|r| r.get("text").and_then(|t| t.as_str())).collect();
    let mut first_plain = None;
    for (n, seg) in full.split(" • ").map(|x| x.trim()).enumerate() {
        if seg.is_empty() {
            continue;
        }
        if let Some(d) = parse_dur(seg) {
            it.secs = it.secs.or(Some(d));
            continue;
        }
        if n == 0 && TYPES.contains(&seg) {
            continue;
        }
        let low = seg.to_ascii_lowercase();
        if low.ends_with(" views") || low.ends_with(" plays") || low.contains("subscribers") || low.ends_with(" likes") {
            continue;
        }
        if first_plain.is_none() && seg != it.album {
            first_plain = Some(seg.to_string());
        }
    }
    it.artists = if artists.is_empty() { first_plain.unwrap_or_default() } else { artists.join(", ") };
}

fn container_kind(pt: &str) -> Option<Kind> {
    match pt {
        "MUSIC_PAGE_TYPE_ALBUM" | "MUSIC_PAGE_TYPE_AUDIOBOOK" => Some(Kind::Album),
        "MUSIC_PAGE_TYPE_ARTIST" | "MUSIC_PAGE_TYPE_USER_CHANNEL" | "MUSIC_PAGE_TYPE_LIBRARY_ARTIST" => Some(Kind::Artist),
        "MUSIC_PAGE_TYPE_PLAYLIST" => Some(Kind::Playlist),
        _ => None,
    }
}

fn norm_id(kind: Kind, id: &str) -> String {
    match kind {
        Kind::Artist => id.strip_prefix("MPLA").unwrap_or(id).to_string(),
        _ => id.to_string(),
    }
}

fn like_of(v: &Value) -> Option<bool> {
    find(v, "likeStatus", 10).and_then(|x| x.as_str()).map(|s| s == "LIKE")
}

fn list_item(r: &Value) -> Option<Item> {
    let cols: Vec<&Value> = r
        .get("flexColumns")
        .and_then(|c| c.as_array())
        .map(|a| a.iter().map(|c| &c["musicResponsiveListItemFlexColumnRenderer"]["text"]).collect())
        .unwrap_or_default();
    let title = cols.first().map(|c| text(c)).unwrap_or_default();
    let nav = &r["navigationEndpoint"];
    let vid = s(r, "/playlistItemData/videoId")
        .or_else(|| s(r, "/overlay/musicItemThumbnailOverlayRenderer/content/musicPlayButtonRenderer/playNavigationEndpoint/watchEndpoint/videoId"))
        .or_else(|| cols.first().and_then(|c| s(c, "/runs/0/navigationEndpoint/watchEndpoint/videoId")));
    let mut it = Item { title, ok: true, thumb: best_thumb(&r["thumbnail"]), ..Default::default() };
    let pt = page_type(nav);
    if let Some(k) = container_kind(pt) {
        it.kind = k;
        it.id = norm_id(k, s(nav, "/browseEndpoint/browseId")?);
        it.sub = cols.iter().skip(1).map(|c| text(c)).filter(|t| !t.is_empty()).collect::<Vec<_>>().join(" • ");
        return Some(it);
    }
    let vid = vid?;
    it.kind = Kind::Song;
    it.id = vid.to_string();
    static SEP: std::sync::LazyLock<Value> = std::sync::LazyLock::new(|| json!({"text": " • "}));
    let mut rs: Vec<&Value> = Vec::new();
    for (n, c) in cols.iter().skip(1).enumerate() {
        if n > 0 {
            rs.push(&SEP);
        }
        rs.extend(runs(c));
    }
    song_meta(&rs, &mut it);
    if let Some(f) = r.pointer("/fixedColumns/0/musicResponsiveListItemFixedColumnRenderer/text") {
        if let Some(d) = parse_dur(&text(f)) {
            it.secs = Some(d);
        }
    }
    it.ok = s(r, "/musicItemRendererDisplayPolicy") != Some("MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT");
    it.like = r.get("menu").and_then(like_of);
    it.sub = it.artists.clone();
    Some(it)
}

fn two_row(r: &Value) -> Option<Item> {
    let nav = &r["navigationEndpoint"];
    let mut it = Item { title: text(&r["title"]), sub: text(&r["subtitle"]), ok: true, thumb: best_thumb(&r["thumbnailRenderer"]), ..Default::default() };
    if let Some(k) = container_kind(page_type(nav)) {
        it.kind = k;
        it.id = norm_id(k, s(nav, "/browseEndpoint/browseId")?);
        return Some(it);
    }
    if let Some(v) = s(nav, "/watchEndpoint/videoId") {
        it.kind = Kind::Song;
        it.id = v.to_string();
        let rs: Vec<&Value> = runs(&r["subtitle"]).iter().collect();
        song_meta(&rs, &mut it);
        it.like = r.get("menu").and_then(like_of);
        return Some(it);
    }
    if let Some(p) = s(nav, "/watchPlaylistEndpoint/playlistId") {
        it.kind = Kind::Playlist;
        it.id = format!("VL{p}");
        return Some(it);
    }
    None
}

fn panel_video(r: &Value) -> Option<Item> {
    let vid = r.get("videoId").and_then(|v| v.as_str())?;
    let mut it = Item { kind: Kind::Song, id: vid.into(), title: text(&r["title"]), ok: r.get("unplayableText").is_none(), thumb: best_thumb(&r["thumbnail"]), ..Default::default() };
    let rs: Vec<&Value> = runs(&r["longBylineText"]).iter().collect();
    song_meta(&rs, &mut it);
    if let Some(d) = parse_dur(&text(&r["lengthText"])) {
        it.secs = Some(d);
    }
    it.sub = it.artists.clone();
    Some(it)
}

fn card_shelf(r: &Value) -> Section {
    let mut items = Vec::new();
    let t0 = r.pointer("/title/runs/0");
    let nav = t0.map(|t| &t["navigationEndpoint"]).unwrap_or(&Value::Null);
    let mut it = Item { title: text(&r["title"]), sub: text(&r["subtitle"]), ok: true, thumb: best_thumb(&r["thumbnail"]), ..Default::default() };
    if let Some(k) = container_kind(page_type(nav)) {
        if let Some(id) = s(nav, "/browseEndpoint/browseId") {
            it.kind = k;
            it.id = norm_id(k, id);
            items.push(it);
        }
    } else if let Some(v) = s(nav, "/watchEndpoint/videoId") {
        it.kind = Kind::Song;
        it.id = v.into();
        let rs: Vec<&Value> = runs(&r["subtitle"]).iter().collect();
        let sub = it.sub.clone();
        song_meta(&rs, &mut it);
        it.sub = sub;
        items.push(it);
    }
    let (mut more, _) = parse_items(r.get("contents").unwrap_or(&Value::Null));
    // the songs under an artist / album card leave the artist out ("Song • 3:20"): it is the card's
    if let Some(top) = items.first() {
        let (name, aid) = match top.kind {
            Kind::Artist => (top.title.clone(), Some(top.id.clone())),
            _ => (top.artists.clone(), top.artist_id.clone()),
        };
        for m in more.iter_mut().filter(|m| m.kind == Kind::Song && m.artists.is_empty()) {
            m.artists = name.clone();
            m.artist_id = aid.clone();
            if top.kind == Kind::Album && m.album.is_empty() {
                m.album = top.title.clone();
                m.album_id = Some(top.id.clone());
            }
        }
    }
    items.extend(more);
    Section { title: "Top result".into(), items, style: Style::Top, more: None, cont: None }
}

fn cont_token(e: &Value) -> Option<String> {
    let c = e.get("continuationItemRenderer")?;
    if let Some(t) = s(c, "/continuationEndpoint/continuationCommand/token") {
        return Some(t.to_string());
    }
    find(c, "token", 8).and_then(|t| t.as_str()).map(String::from)
}

fn parse_items(arr: &Value) -> (Vec<Item>, Option<Cont>) {
    let mut items = Vec::new();
    let mut cont = None;
    for e in arr.as_array().map(|a| a.as_slice()).unwrap_or(&[]) {
        let it = if let Some(r) = e.get("musicResponsiveListItemRenderer") {
            list_item(r)
        } else if let Some(r) = e.get("musicTwoRowItemRenderer") {
            two_row(r)
        } else if let Some(r) = e.get("playlistPanelVideoRenderer") {
            panel_video(r)
        } else if let Some(r) = e.pointer("/playlistPanelVideoWrapperRenderer/primaryRenderer/playlistPanelVideoRenderer") {
            panel_video(r)
        } else {
            if let Some(t) = cont_token(e) {
                cont = Some(Cont::Token(t));
            }
            None
        };
        if let Some(it) = it {
            items.push(it);
        }
    }
    (items, cont)
}

fn old_cont(x: &Value) -> Option<Cont> {
    s(x, "/continuations/0/nextContinuationData/continuation").map(|t| Cont::CToken(t.to_string()))
}

fn section(x: &Value, title: String, list_key: &str, style: Style) -> Section {
    let (items, cont) = parse_items(x.get(list_key).unwrap_or(&Value::Null));
    Section { title, items, style, more: None, cont: cont.or_else(|| old_cont(x)) }
}

fn parse_header(h: &Value) -> Header {
    let strap = &h["straplineTextOne"];
    let mut hd = Header {
        title: text(&h["title"]),
        thumb: best_thumb(&h["thumbnail"]).or_else(|| best_thumb(&h["foregroundThumbnail"])),
        author: text(strap),
        author_id: s(strap, "/runs/0/navigationEndpoint/browseEndpoint/browseId").map(String::from),
        ..Default::default()
    };
    let subtitle = text(&h["subtitle"]);
    let second = text(&h["secondSubtitle"]);
    hd.kind_line = subtitle.split(" • ").next().unwrap_or("").to_string();
    let rest: Vec<&str> = subtitle.split(" • ").skip(1).collect();
    let mut parts: Vec<String> = Vec::new();
    if !hd.author.is_empty() {
        parts.push(hd.author.clone());
    }
    parts.extend(rest.iter().map(|x| x.to_string()));
    if !second.is_empty() {
        parts.push(second);
    }
    if let Some(sc) = find(h, "subscriberCountText", 6) {
        let t = text(sc);
        if !t.is_empty() {
            parts.push(format!("{t} subscribers"));
        }
    }
    hd.sub = parts.into_iter().filter(|p| !p.is_empty()).collect::<Vec<_>>().join(" • ");
    hd.radio = find(h, "startRadioButton", 4).and_then(|b| find(b, "playlistId", 10)).and_then(|x| x.as_str()).map(String::from);
    hd
}

fn walk(v: &Value, page: &mut Page) {
    match v {
        Value::Object(m) => {
            for (k, x) in m {
                match k.as_str() {
                    "musicCarouselShelfRenderer" => {
                        let t = x.pointer("/header/musicCarouselShelfBasicHeaderRenderer/title").map(text).unwrap_or_default();
                        page.sections.push(section(x, t, "contents", Style::Carousel));
                    }
                    "musicShelfRenderer" => {
                        let mut sct = section(x, text(&x["title"]), "contents", Style::List);
                        sct.more = s(x, "/bottomEndpoint/browseEndpoint/browseId")
                            .or_else(|| s(x, "/title/runs/0/navigationEndpoint/browseEndpoint/browseId"))
                            .map(String::from);
                        page.sections.push(sct);
                    }
                    "musicPlaylistShelfRenderer" | "playlistPanelRenderer" => page.sections.push(section(x, String::new(), "contents", Style::List)),
                    "gridRenderer" => {
                        let t = x.pointer("/header/gridHeaderRenderer/title").map(text).unwrap_or_default();
                        page.sections.push(section(x, t, "items", Style::Grid));
                    }
                    "musicCardShelfRenderer" => page.sections.push(card_shelf(x)),
                    // 2026 search results: a flat list of one-item sections; group them by kind, in YouTube's order
                    "itemSectionRenderer" => {
                        let (items, _) = parse_items(&x["contents"]);
                        if items.is_empty() {
                            walk(x, page);
                        }
                        for it in items {
                            // podcasts and user profiles are not music
                            if ["Episode", "Podcast", "Profile"].iter().any(|p| it.sub.starts_with(p)) {
                                continue;
                            }
                            let (title, style) = match it.kind {
                                Kind::Song => ("Songs", Style::List),
                                Kind::Album => ("Albums", Style::Carousel),
                                Kind::Artist => ("Artists", Style::Carousel),
                                Kind::Playlist => ("Playlists", Style::Carousel),
                            };
                            match page.sections.iter_mut().find(|s| s.title == title && s.style == style) {
                                Some(sec) => sec.items.push(it),
                                None => page.sections.push(Section { title: title.into(), items: vec![it], style, more: None, cont: None }),
                            }
                        }
                    }
                    "musicResponsiveHeaderRenderer" | "musicImmersiveHeaderRenderer" | "musicVisualHeaderRenderer" | "musicDetailHeaderRenderer" => {
                        if page.header.is_none() {
                            page.header = Some(parse_header(x));
                        }
                    }
                    "sectionListRenderer" | "sectionListContinuation" => {
                        walk(&x["contents"], page);
                        if let Some(c) = old_cont(x) {
                            page.more_sections = Some(c);
                        }
                    }
                    "musicShelfContinuation" | "musicPlaylistShelfContinuation" => page.sections.push(section(x, String::new(), "contents", Style::List)),
                    "gridContinuation" => page.sections.push(section(x, String::new(), "items", Style::Grid)),
                    "appendContinuationItemsAction" => page.sections.push(section(x, String::new(), "continuationItems", Style::List)),
                    "responseContext" | "frameworkUpdates" | "trackingParams" | "microformat" | "playerOverlays" | "menu" | "background" | "videoReporting" => {}
                    _ => walk(x, page),
                }
            }
        }
        Value::Array(a) => a.iter().for_each(|x| walk(x, page)),
        _ => {}
    }
}

pub fn parse_page(v: &Value) -> Page {
    let mut p = Page::default();
    walk(v, &mut p);
    p
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn merge() {
        let (c, ch) = merge_set_cookies(
            "A=1; SIDCC=old; X=9",
            &["SIDCC=new; Domain=.youtube.com; Path=/".into(), "X=; Expires=Thu, 01 Jan 1970 00:00:00 GMT".into(), "G=1; Domain=.google.com".into()],
        );
        assert_eq!(c, "A=1; SIDCC=new");
        assert_eq!(ch, vec!["SIDCC".to_string(), "-X".to_string()]);
    }
    #[test]
    fn watchtime_params() {
        let p = Play {
            vid: "abc".into(),
            cpn: "CPN0123456789ab".into(),
            playback: "https://s.youtube.com/api/stats/playback?docid=abc".into(),
            watchtime: Some("https://s.youtube.com/api/stats/watchtime?docid=abc".into()),
            len: 200.0,
            at: now_f64() - 42.0,
            started: Mutex::new(false),
        };
        // two spans (a seek back), the second one running past the end of the track
        let q = watchtime_query(&p, &[(0.0, 95.5), (60.0, 260.0)], "playing", false);
        assert!(q.contains("cpn=CPN0123456789ab"), "{q}");
        assert!(q.contains("&st=0.000,60.000&et=95.500,200.000"), "{q}");
        assert!(q.contains("cmt=200.000"), "{q}"); // clamped to len
        assert!(q.contains("&rt=42."), "{q}");
        assert!(!q.contains("final"), "{q}");
        assert!(watchtime_query(&p, &[(0.0, 10.0)], "paused", true).ends_with("&final=1"));
        // the playback ping and the watchtime ping must share the cpn
        let pb = with_query(&p.playback, &format!("ver=2&c=WEB_REMIX&cpn={}", p.cpn));
        assert_eq!(pb, "https://s.youtube.com/api/stats/playback?docid=abc&ver=2&c=WEB_REMIX&cpn=CPN0123456789ab");
    }
    #[test]
    fn date() {
        assert_eq!(civil(20435), (2025, 12, 13));
    }
    /// MINIM_TEST_SEARCH = a saved search response for "extremoduro"
    #[test]
    fn top_result_artists() {
        let Ok(p) = std::env::var("MINIM_TEST_SEARCH") else { return };
        let v: Value = serde_json::from_str(&std::fs::read_to_string(p).unwrap()).unwrap();
        let page = parse_page(&v);
        let top = page.sections.iter().find(|s| s.style == Style::Top).expect("no top result");
        assert_eq!(top.items[0].kind, Kind::Artist);
        let songs: Vec<&Item> = top.items.iter().skip(1).filter(|i| i.kind == Kind::Song).collect();
        assert!(!songs.is_empty());
        for it in songs {
            assert_eq!(it.artists, "Extremoduro", "{it:?}");
            assert!(it.artist_id.as_deref().unwrap_or("").starts_with("UC"), "{it:?}");
            assert!(it.secs.is_some(), "{it:?}");
        }
        for s in &page.sections {
            eprintln!("{:?} {:?} {}", s.style, s.title, s.items.len());
        }
        let n = |t: &str| page.sections.iter().find(|s| s.title == t).map(|s| s.items.len()).unwrap_or(0);
        assert!(n("Songs") >= 5 && n("Albums") >= 3 && n("Artists") >= 1 && n("Playlists") >= 1);
        let songs = &page.sections.iter().find(|s| s.title == "Songs").unwrap().items;
        assert!(songs.iter().all(|i| !i.id.is_empty() && !i.title.is_empty() && !i.sub.starts_with("Episode")));
    }
}
