//! Thumbnail loader: two worker threads, newest request first (that's what is on screen).
//! Images are decoded at display size and pre-shaped (rounded / round), so the renderer only copies pixels.
use image::imageops::FilterType;
use slint::{Rgba8Pixel, SharedPixelBuffer};
use std::collections::VecDeque;
use std::sync::{Arc, Condvar, Mutex};

#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
pub enum Shape {
    Rounded(u32),
    Circle,
    /// blurred, darkened backdrop
    Blur,
}

pub struct Loaded {
    pub buf: SharedPixelBuffer<Rgba8Pixel>,
    /// average colour, for the accent
    pub avg: [u8; 3],
}

type Done = Box<dyn FnOnce(Option<Loaded>) + Send>;

struct Job {
    url: String,
    px: u32,
    shape: Shape,
    done: Done,
}

#[derive(Clone)]
pub struct Loader {
    q: Arc<(Mutex<VecDeque<Job>>, Condvar)>,
}

impl Loader {
    pub fn new(agent: ureq::Agent) -> Loader {
        let q: Arc<(Mutex<VecDeque<Job>>, Condvar)> = Arc::new((Mutex::new(VecDeque::new()), Condvar::new()));
        for n in 0..2 {
            let q = q.clone();
            let agent = agent.clone();
            std::thread::Builder::new()
                .name(format!("img{n}"))
                .spawn(move || loop {
                    let job = {
                        let (m, cv) = &*q;
                        let mut g = m.lock().unwrap();
                        while g.is_empty() {
                            g = cv.wait(g).unwrap();
                        }
                        g.pop_back().unwrap()
                    };
                    let r = load(&agent, &job.url, job.px, job.shape);
                    if let Err(e) = &r {
                        crate::log!("image {}: {e}", job.url.chars().take(80).collect::<String>());
                    }
                    (job.done)(r.ok());
                })
                .unwrap();
        }
        Loader { q }
    }

    pub fn get(&self, url: &str, px: u32, shape: Shape, done: Done) {
        let (m, cv) = &*self.q;
        let mut g = m.lock().unwrap();
        g.push_back(Job { url: url.to_string(), px, shape, done });
        // keep the queue short: the oldest requests are long scrolled away
        while g.len() > 300 {
            if let Some(j) = g.pop_front() {
                (j.done)(None);
            }
        }
        cv.notify_one();
    }
}

/// Ask Google's image servers for the size we draw at instead of a big original.
pub fn sized_url(url: &str, px: u32) -> String {
    if url.contains("googleusercontent.com") || url.contains("ggpht.com") {
        if let Some(i) = url.rfind('=') {
            let tail = &url[i + 1..];
            if tail.starts_with('w') || tail.starts_with('s') {
                return format!("{}=w{px}-h{px}-l90-rj", &url[..i]);
            }
        }
    }
    url.to_string()
}

fn load(agent: &ureq::Agent, url: &str, px: u32, shape: Shape) -> Result<Loaded, String> {
    let fetch_px = if shape == Shape::Blur { 120 } else { px };
    let u = sized_url(url, fetch_px);
    let mut resp = agent.get(&u).call().map_err(|e| e.to_string())?;
    if resp.status().as_u16() >= 400 {
        return Err(format!("HTTP {}", resp.status().as_u16()));
    }
    let bytes = resp.body_mut().with_config().limit(16 << 20).read_to_vec().map_err(|e| e.to_string())?;
    let img = image::load_from_memory(&bytes).map_err(|e| e.to_string())?.to_rgba8();
    let (w, h) = img.dimensions();
    let side = w.min(h);
    let sq = image::imageops::crop_imm(&img, (w - side) / 2, (h - side) / 2, side, side).to_image();
    drop(img);
    let small = image::imageops::resize(&sq, 12, 12, FilterType::Triangle);
    let mut acc = [0u32; 3];
    for p in small.pixels() {
        for c in 0..3 {
            acc[c] += p[c] as u32;
        }
    }
    let n = (small.width() * small.height()).max(1);
    let avg = [(acc[0] / n) as u8, (acc[1] / n) as u8, (acc[2] / n) as u8];
    let out = match shape {
        Shape::Blur => {
            let mut b = image::imageops::resize(&small, 420, 236, FilterType::Triangle);
            for p in b.pixels_mut() {
                for c in 0..3 {
                    p[c] = (p[c] as f32 * 0.62) as u8;
                }
                p[3] = 255;
            }
            b
        }
        _ => {
            let mut o = if side == px { sq } else { image::imageops::resize(&sq, px, px, FilterType::CatmullRom) };
            let r = match shape {
                Shape::Circle => px as f32 / 2.0,
                Shape::Rounded(r) => r as f32,
                Shape::Blur => 0.0,
            };
            if r > 0.0 {
                round_corners(&mut o, r);
            }
            o
        }
    };
    let (w, h) = out.dimensions();
    let buf = SharedPixelBuffer::<Rgba8Pixel>::clone_from_slice(out.as_raw(), w, h);
    Ok(Loaded { buf, avg })
}

/// Anti-aliased rounded corners (radius = side/2 makes a circle).
fn round_corners(img: &mut image::RgbaImage, r: f32) {
    let (w, h) = img.dimensions();
    let ri = r.ceil() as u32;
    for y in 0..h {
        let in_band_y = y < ri || y >= h.saturating_sub(ri);
        if !in_band_y {
            continue;
        }
        for x in 0..w {
            if !(x < ri || x >= w.saturating_sub(ri)) {
                continue;
            }
            let cx = if x < ri { r } else { w as f32 - r };
            let cy = if y < ri { r } else { h as f32 - r };
            let dx = x as f32 + 0.5 - cx;
            let dy = y as f32 + 0.5 - cy;
            let inside_x = (x < ri && dx < 0.0) || (x >= w.saturating_sub(ri) && dx > 0.0);
            let inside_y = (y < ri && dy < 0.0) || (y >= h.saturating_sub(ri) && dy > 0.0);
            if !(inside_x && inside_y) {
                continue;
            }
            let d = (dx * dx + dy * dy).sqrt();
            let a = (r - d + 0.5).clamp(0.0, 1.0);
            let p = img.get_pixel_mut(x, y);
            p[3] = (p[3] as f32 * a) as u8;
        }
    }
}
