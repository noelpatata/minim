//! Minimal libmpv binding, loaded at runtime from bin\libmpv-2.dll (audio only, no video output).
use std::ffi::{CStr, CString, c_char, c_double, c_int, c_void};
use std::path::Path;

type Handle = *mut c_void;

#[repr(C)]
struct Event {
    event_id: c_int,
    error: c_int,
    reply_userdata: u64,
    data: *mut c_void,
}
#[repr(C)]
struct EventEndFile {
    reason: c_int,
    error: c_int,
}
#[repr(C)]
struct EventLog {
    prefix: *const c_char,
    level: *const c_char,
    text: *const c_char,
    log_level: c_int,
}
#[repr(C)]
struct EventClientMessage {
    num_args: c_int,
    args: *const *const c_char,
}

const FMT_FLAG: c_int = 3;
const FMT_DOUBLE: c_int = 5;
const EV_SHUTDOWN: c_int = 1;
const EV_LOG: c_int = 2;
const EV_END_FILE: c_int = 7;
const EV_FILE_LOADED: c_int = 8;
const EV_CLIENT_MESSAGE: c_int = 16;

pub enum MpvEvent {
    /// reason: 0 = EOF, 2 = stop, 4 = error
    EndFile { reason: i32, error: i32 },
    FileLoaded,
    Message(Vec<String>),
    Log(String),
    Shutdown,
}

struct Api {
    _lib: libloading::Library,
    create: unsafe extern "C" fn() -> Handle,
    initialize: unsafe extern "C" fn(Handle) -> c_int,
    set_option_string: unsafe extern "C" fn(Handle, *const c_char, *const c_char) -> c_int,
    command: unsafe extern "C" fn(Handle, *const *const c_char) -> c_int,
    get_property: unsafe extern "C" fn(Handle, *const c_char, c_int, *mut c_void) -> c_int,
    set_property: unsafe extern "C" fn(Handle, *const c_char, c_int, *mut c_void) -> c_int,
    set_property_string: unsafe extern "C" fn(Handle, *const c_char, *const c_char) -> c_int,
    wait_event: unsafe extern "C" fn(Handle, c_double) -> *mut Event,
    request_log_messages: unsafe extern "C" fn(Handle, *const c_char) -> c_int,
    terminate_destroy: unsafe extern "C" fn(Handle),
    error_string: unsafe extern "C" fn(c_int) -> *const c_char,
}

pub struct Mpv {
    api: Api,
    h: Handle,
}
// libmpv's client API is thread-safe (only mpv_wait_event must stay on one thread, the event thread).
unsafe impl Send for Mpv {}
unsafe impl Sync for Mpv {}

fn cs(s: &str) -> CString {
    CString::new(s.replace('\0', "")).unwrap()
}

impl Mpv {
    pub fn load(dll: &Path) -> Result<Mpv, String> {
        unsafe {
            let lib = libloading::Library::new(dll).map_err(|e| format!("can't load {}: {e}", dll.display()))?;
            macro_rules! sym {
                ($n:literal) => {
                    *lib.get($n).map_err(|e| format!("libmpv: {e}"))?
                };
            }
            let api = Api {
                create: sym!(b"mpv_create\0"),
                initialize: sym!(b"mpv_initialize\0"),
                set_option_string: sym!(b"mpv_set_option_string\0"),
                command: sym!(b"mpv_command\0"),
                get_property: sym!(b"mpv_get_property\0"),
                set_property: sym!(b"mpv_set_property\0"),
                set_property_string: sym!(b"mpv_set_property_string\0"),
                wait_event: sym!(b"mpv_wait_event\0"),
                request_log_messages: sym!(b"mpv_request_log_messages\0"),
                terminate_destroy: sym!(b"mpv_terminate_destroy\0"),
                error_string: sym!(b"mpv_error_string\0"),
                _lib: lib,
            };
            let h = (api.create)();
            if h.is_null() {
                return Err("mpv_create failed".into());
            }
            Ok(Mpv { api, h })
        }
    }

    fn err(&self, r: c_int) -> String {
        unsafe { CStr::from_ptr((self.api.error_string)(r)).to_string_lossy().into_owned() }
    }

    /// Before initialize(). Returns Err with mpv's message for unknown options.
    pub fn set_option(&self, name: &str, val: &str) -> Result<(), String> {
        let r = unsafe { (self.api.set_option_string)(self.h, cs(name).as_ptr(), cs(val).as_ptr()) };
        if r < 0 { Err(format!("{name}={val}: {}", self.err(r))) } else { Ok(()) }
    }

    pub fn initialize(&self) -> Result<(), String> {
        let r = unsafe { (self.api.initialize)(self.h) };
        if r < 0 {
            return Err(self.err(r));
        }
        unsafe { (self.api.request_log_messages)(self.h, cs("warn").as_ptr()) };
        Ok(())
    }

    pub fn command(&self, args: &[&str]) -> Result<(), String> {
        let owned: Vec<CString> = args.iter().map(|a| cs(a)).collect();
        let mut ptrs: Vec<*const c_char> = owned.iter().map(|c| c.as_ptr()).collect();
        ptrs.push(std::ptr::null());
        let r = unsafe { (self.api.command)(self.h, ptrs.as_ptr()) };
        if r < 0 { Err(format!("{}: {}", args.first().unwrap_or(&""), self.err(r))) } else { Ok(()) }
    }

    pub fn set_str(&self, name: &str, val: &str) -> Result<(), String> {
        let r = unsafe { (self.api.set_property_string)(self.h, cs(name).as_ptr(), cs(val).as_ptr()) };
        if r < 0 { Err(format!("{name}: {}", self.err(r))) } else { Ok(()) }
    }

    pub fn get_f64(&self, name: &str) -> Option<f64> {
        let mut v: f64 = 0.0;
        let r = unsafe { (self.api.get_property)(self.h, cs(name).as_ptr(), FMT_DOUBLE, &mut v as *mut f64 as *mut c_void) };
        if r < 0 { None } else { Some(v) }
    }

    pub fn get_flag(&self, name: &str) -> Option<bool> {
        let mut v: c_int = 0;
        let r = unsafe { (self.api.get_property)(self.h, cs(name).as_ptr(), FMT_FLAG, &mut v as *mut c_int as *mut c_void) };
        if r < 0 { None } else { Some(v != 0) }
    }

    pub fn set_f64(&self, name: &str, mut v: f64) {
        unsafe { (self.api.set_property)(self.h, cs(name).as_ptr(), FMT_DOUBLE, &mut v as *mut f64 as *mut c_void) };
    }

    pub fn set_flag(&self, name: &str, v: bool) {
        let mut i: c_int = v as c_int;
        unsafe { (self.api.set_property)(self.h, cs(name).as_ptr(), FMT_FLAG, &mut i as *mut c_int as *mut c_void) };
    }

    /// Blocks until the next event. Call from one thread only.
    pub fn wait_event(&self) -> Option<MpvEvent> {
        unsafe {
            let ev = &*(self.api.wait_event)(self.h, -1.0);
            match ev.event_id {
                EV_SHUTDOWN => Some(MpvEvent::Shutdown),
                EV_END_FILE if !ev.data.is_null() => {
                    let d = &*(ev.data as *const EventEndFile);
                    Some(MpvEvent::EndFile { reason: d.reason, error: d.error })
                }
                EV_FILE_LOADED => Some(MpvEvent::FileLoaded),
                EV_LOG if !ev.data.is_null() => {
                    let d = &*(ev.data as *const EventLog);
                    let s = |p: *const c_char| if p.is_null() { String::new() } else { CStr::from_ptr(p).to_string_lossy().into_owned() };
                    Some(MpvEvent::Log(format!("{} {} {}", s(d.level), s(d.prefix), s(d.text).trim_end())))
                }
                EV_CLIENT_MESSAGE if !ev.data.is_null() => {
                    let d = &*(ev.data as *const EventClientMessage);
                    let mut v = Vec::new();
                    for i in 0..d.num_args as usize {
                        let p = *d.args.add(i);
                        if !p.is_null() {
                            v.push(CStr::from_ptr(p).to_string_lossy().into_owned());
                        }
                    }
                    Some(MpvEvent::Message(v))
                }
                _ => None,
            }
        }
    }

    pub fn destroy(&self) {
        unsafe { (self.api.terminate_destroy)(self.h) }
    }
}
