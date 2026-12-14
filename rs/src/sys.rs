//! Small Windows helpers: RAM figures, trimming, priority, taskbar identity.
use windows_sys::Win32::System::ProcessStatus::{K32EmptyWorkingSet, K32GetProcessMemoryInfo, PROCESS_MEMORY_COUNTERS_EX};
use windows_sys::Win32::System::Threading::{BELOW_NORMAL_PRIORITY_CLASS, GetCurrentProcess, SetPriorityClass};

/// (working set, private bytes) in MB
pub fn mem_mb() -> (f64, f64) {
    unsafe {
        let mut c: PROCESS_MEMORY_COUNTERS_EX = std::mem::zeroed();
        c.cb = std::mem::size_of::<PROCESS_MEMORY_COUNTERS_EX>() as u32;
        K32GetProcessMemoryInfo(GetCurrentProcess(), &mut c as *mut _ as *mut _, c.cb);
        (c.WorkingSetSize as f64 / 1048576.0, c.PrivateUsage as f64 / 1048576.0)
    }
}

pub fn trim_ram() {
    unsafe {
        K32EmptyWorkingSet(GetCurrentProcess());
    }
}

/// DCS gets the CPU first; mpv's audio thread is time-critical through MMCSS anyway.
pub fn low_priority() {
    unsafe {
        SetPriorityClass(GetCurrentProcess(), BELOW_NORMAL_PRIORITY_CLASS);
    }
}

pub fn set_app_id(id: &str) {
    let w: Vec<u16> = id.encode_utf16().chain(std::iter::once(0)).collect();
    unsafe {
        windows_sys::Win32::UI::Shell::SetCurrentProcessExplicitAppUserModelID(w.as_ptr());
    }
}

/// One Minim at a time: two copies would share (and fight over) one Google session.
/// Returns false if another copy runs; that copy's window is brought to the front.
pub fn single_instance() -> bool {
    use windows_sys::Win32::Foundation::{ERROR_ALREADY_EXISTS, GetLastError, HWND, LPARAM};
    use windows_sys::Win32::System::Threading::CreateMutexW;
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        EnumWindows, GetWindowTextW, IsWindowVisible, SW_RESTORE, SetForegroundWindow, ShowWindow,
    };
    let name: Vec<u16> = "Local\\MinimPlayer".encode_utf16().chain(std::iter::once(0)).collect();
    unsafe {
        let h = CreateMutexW(std::ptr::null(), 0, name.as_ptr());
        if h.is_null() || GetLastError() != ERROR_ALREADY_EXISTS {
            return true; // the handle stays open for the life of the process
        }
        unsafe extern "system" fn cb(w: HWND, _: LPARAM) -> i32 {
            let mut buf = [0u16; 512];
            let n = unsafe { GetWindowTextW(w, buf.as_mut_ptr(), 512) } as usize;
            let t = String::from_utf16_lossy(&buf[..n]);
            if unsafe { IsWindowVisible(w) } != 0 && (t == "Minim" || t.ends_with("\u{b7}  Minim")) {
                unsafe {
                    ShowWindow(w, SW_RESTORE);
                    SetForegroundWindow(w);
                }
                return 0;
            }
            1
        }
        EnumWindows(Some(cb), 0);
    }
    false
}
