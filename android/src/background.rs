//! The one background thread that keeps the app ticking without a window.

use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

#[derive(Default)]
struct State {
    paused: bool,
    stopped: bool,
    /// A backend event asked for the sleep to end early.
    woken: bool,
}

pub struct Lifecycle {
    state: Mutex<State>,
    wake: Condvar,
}

impl Lifecycle {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(State::default()),
            wake: Condvar::new(),
        })
    }

    pub fn pause(&self) {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        state.paused = true;
        state.woken = false;
        self.wake.notify_all();
    }

    pub fn resume(&self) {
        self.state.lock().unwrap_or_else(|p| p.into_inner()).paused = false;
        self.wake.notify_all();
    }

    pub fn stop(&self) {
        self.state.lock().unwrap_or_else(|p| p.into_inner()).stopped = true;
        self.wake.notify_all();
    }

    pub fn paused(&self) -> bool {
        self.state.lock().unwrap_or_else(|p| p.into_inner()).paused
    }

    pub fn stopped(&self) -> bool {
        self.state.lock().unwrap_or_else(|p| p.into_inner()).stopped
    }

    /// A backend event, a notification click, or anything else that should end
    /// the sleep before its timeout. `Waker` calls this through the repaint
    /// callback.
    pub fn wake(&self) {
        self.state.lock().unwrap_or_else(|p| p.into_inner()).woken = true;
        self.wake.notify_all();
    }

    /// Blocks while the app is in the foreground. `false` once stopped.
    pub fn wait_for_pause(&self) -> bool {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        while !state.paused && !state.stopped {
            state = self.wake.wait(state).unwrap_or_else(|p| p.into_inner());
        }
        !state.stopped
    }

    /// Sleeps until woken, until `timeout`, or until a resume or stop. `true`
    /// when still paused and running; `false` when a resume or a stop ended
    /// the wait.
    pub fn wait(&self, timeout: Duration) -> bool {
        let started = Instant::now();
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        loop {
            if state.stopped || !state.paused {
                return false;
            }
            if state.woken {
                state.woken = false;
                return true;
            }
            let left = timeout.saturating_sub(started.elapsed());
            if left.is_zero() {
                return true;
            }
            let (next, _) = self
                .wake
                .wait_timeout(state, left)
                .unwrap_or_else(|p| p.into_inner());
            state = next;
        }
    }
}

/// The same cap the desktop shell uses: never sooner than `HEADLESS_TICK`,
/// never later than `HEADLESS_SLEEP`.
pub fn next_wait(repaint: Duration) -> Duration {
    repaint
        .max(fastframe_shell::HEADLESS_TICK)
        .min(fastframe_shell::HEADLESS_SLEEP)
}

#[cfg(target_os = "android")]
use fastframe_shell::Resident;

/// Whether a link state wants the background work. A fresh placeholder is
/// `Starting` until the roster loads, and a reconnect is `Disconnected`, so
/// both count; an account waiting for pairing or logged out does not.
pub fn wanted_status(link: &zapfast::backend::LinkStatus) -> bool {
    !matches!(
        link,
        zapfast::backend::LinkStatus::Unlinked { .. } | zapfast::backend::LinkStatus::LoggedOut
    )
}

#[cfg(target_os = "android")]
static CORE: std::sync::OnceLock<Arc<Core>> = std::sync::OnceLock::new();
#[cfg(target_os = "android")]
static WANTED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

#[cfg(target_os = "android")]
struct Core {
    app: Arc<Mutex<zapfast::app::App>>,
    waker: zapfast::backend::Waker,
    lifecycle: Arc<Lifecycle>,
}

#[cfg(target_os = "android")]
fn lock_app(app: &Mutex<zapfast::app::App>) -> std::sync::MutexGuard<'_, zapfast::app::App> {
    app.lock().unwrap_or_else(|p| p.into_inner())
}

/// At least one account wants notifications, so the background work is worth
/// anything. Deliberately not "is connected now": a reconnect must not tear
/// the service down. An account that was never linked, or that was unlinked,
/// does not want it.
#[cfg(target_os = "android")]
pub fn wanted(app: &zapfast::app::App) -> bool {
    app.accounts.iter().any(|account| {
        account.settings.notifications && account.is_linked() && wanted_status(&account.link)
    })
}

#[cfg(target_os = "android")]
pub fn set_wanted(wanted: bool) {
    WANTED.store(wanted, std::sync::atomic::Ordering::Relaxed);
}

#[cfg(target_os = "android")]
pub fn paused() -> bool {
    CORE.get().is_some_and(|core| core.lifecycle.paused())
}

#[cfg(target_os = "android")]
pub fn install(app: Arc<Mutex<zapfast::app::App>>, waker: zapfast::backend::Waker) {
    let lifecycle = Lifecycle::new();
    let core = Arc::new(Core {
        app,
        waker,
        lifecycle,
    });
    if CORE.set(Arc::clone(&core)).is_err() {
        return;
    }
    std::thread::Builder::new()
        .name("zapfast-background".into())
        .spawn(move || run(core))
        .ok();
}

/// The foreground transition, at the top of the first frame after a resume.
#[cfg(target_os = "android")]
pub fn resumed(app: &mut zapfast::app::App, ctx: &egui::Context) {
    if !app.window_hidden || paused() {
        return;
    }
    app.window_hidden = false;
    for account in &app.accounts {
        account.backend.send(zapfast::backend::Command::Resumed);
    }
    if let Some(core) = CORE.get() {
        core.waker.attach(ctx);
    }
}

#[cfg(target_os = "android")]
fn run(core: Arc<Core>) {
    let headless = egui::Context::default();
    {
        let lifecycle = Arc::clone(&core.lifecycle);
        headless.set_request_repaint_callback(move |_| lifecycle.wake());
    }
    loop {
        if !core.lifecycle.wait_for_pause() {
            return;
        }
        {
            let mut app = lock_app(&core.app);
            app.window_gone();
        }
        core.waker.attach(&headless);
        let mut service_running = true;
        while core.lifecycle.paused() {
            let (wanted_now, repaint) = {
                let mut app = lock_app(&core.app);
                // Re-checked under the lock, so a resume or destroy that raced
                // the wait cannot be followed by one more tick.
                if !core.lifecycle.paused() || core.lifecycle.stopped() {
                    break;
                }
                let wanted_now = wanted(&app);
                let repaint = if wanted_now {
                    headless_pass(&headless, |ctx| app.headless_frame(ctx)).1
                } else {
                    Duration::ZERO
                };
                (wanted_now, repaint)
            };
            if !wanted_now && service_running {
                zapfast::android::stop_link_service();
                service_running = false;
            }
            // With nothing wanted there is no tick to run, so sleep the long
            // cap instead of the pass's immediate repaint request.
            let delay = if wanted_now {
                next_wait(repaint)
            } else {
                fastframe_shell::HEADLESS_SLEEP
            };
            if !core.lifecycle.wait(delay) {
                break;
            }
        }
        if core.lifecycle.stopped() {
            return;
        }
    }
}

/// One tick as an egui pass with no window, as fastframe-shell does: egui
/// lets go of what a pass collected only when it ends.
#[cfg(target_os = "android")]
fn headless_pass<T>(ctx: &egui::Context, tick: impl FnOnce(&egui::Context) -> T) -> (T, Duration) {
    ctx.begin_pass(egui::RawInput::default());
    let answer = tick(ctx);
    let mut output = ctx.end_pass();
    output.textures_delta.clear();
    let repaint = output
        .viewport_output
        .get(&egui::ViewportId::ROOT)
        .map_or(Duration::MAX, |viewport| viewport.repaint_delay);
    (answer, repaint)
}

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_rocks_zapfast_MainActivity_background(
    _env: jni::JNIEnv,
    _class: jni::objects::JClass,
) -> jni::sys::jboolean {
    let Some(core) = CORE.get() else {
        return 0;
    };
    if !WANTED.load(std::sync::atomic::Ordering::Relaxed) {
        return 0;
    }
    core.lifecycle.pause();
    1
}

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_rocks_zapfast_MainActivity_foreground(
    _env: jni::JNIEnv,
    _class: jni::objects::JClass,
) {
    if let Some(core) = CORE.get() {
        core.lifecycle.resume();
    }
}

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_rocks_zapfast_MainActivity_destroyed(
    _env: jni::JNIEnv,
    _class: jni::objects::JClass,
) {
    let Some(core) = CORE.get() else {
        return;
    };
    core.lifecycle.stop();
    let mut app = lock_app(&core.app);
    app.shutdown();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_stop_ends_a_sleeping_ticker() {
        let lifecycle = Lifecycle::new();
        let sleeper = Arc::clone(&lifecycle);
        let thread = std::thread::spawn(move || sleeper.wait(Duration::from_secs(60)));
        std::thread::sleep(Duration::from_millis(50));
        lifecycle.stop();
        assert!(!thread.join().unwrap(), "a stop must end the wait");
    }

    #[test]
    fn a_wake_ends_the_sleep_early() {
        let lifecycle = Lifecycle::new();
        lifecycle.pause();
        let sleeper = Arc::clone(&lifecycle);
        let started = Instant::now();
        let thread = std::thread::spawn(move || {
            assert!(sleeper.wait(Duration::from_secs(60)), "still paused");
        });
        std::thread::sleep(Duration::from_millis(50));
        lifecycle.wake();
        thread.join().unwrap();
        assert!(started.elapsed() < Duration::from_secs(5));
    }

    #[test]
    fn a_resume_ends_the_wait() {
        let lifecycle = Lifecycle::new();
        lifecycle.pause();
        let sleeper = Arc::clone(&lifecycle);
        let thread = std::thread::spawn(move || sleeper.wait(Duration::from_secs(60)));
        std::thread::sleep(Duration::from_millis(50));
        lifecycle.resume();
        assert!(!thread.join().unwrap(), "a resume must end the wait");
    }

    #[test]
    fn a_pause_wakes_the_parked_ticker() {
        let lifecycle = Lifecycle::new();
        let parked = Arc::clone(&lifecycle);
        let thread = std::thread::spawn(move || parked.wait_for_pause());
        std::thread::sleep(Duration::from_millis(50));
        lifecycle.pause();
        assert!(thread.join().unwrap());
        assert!(lifecycle.paused());
    }

    #[test]
    fn a_stop_wakes_the_parked_ticker() {
        let lifecycle = Lifecycle::new();
        let parked = Arc::clone(&lifecycle);
        let thread = std::thread::spawn(move || parked.wait_for_pause());
        std::thread::sleep(Duration::from_millis(50));
        lifecycle.stop();
        assert!(!thread.join().unwrap());
        assert!(lifecycle.stopped());
    }

    #[test]
    fn waits_follow_the_desktop_shell() {
        assert_eq!(next_wait(Duration::ZERO), fastframe_shell::HEADLESS_TICK);
        assert_eq!(next_wait(Duration::from_secs(5)), Duration::from_secs(5));
        assert_eq!(next_wait(Duration::MAX), fastframe_shell::HEADLESS_SLEEP);
    }

    #[test]
    fn the_background_link_follows_the_account_state() {
        use zapfast::backend::LinkStatus;
        // A fresh install is `Starting` until the roster loads, and a
        // reconnect is `Disconnected`: both keep the background alive.
        assert!(wanted_status(&LinkStatus::Starting));
        assert!(wanted_status(&LinkStatus::Connecting));
        assert!(wanted_status(&LinkStatus::Connected));
        assert!(wanted_status(&LinkStatus::Disconnected {
            reason: "network".into()
        }));
        // Waiting for a QR scan and a logged-out account do not.
        assert!(!wanted_status(&LinkStatus::Unlinked {
            qr: None,
            pair_code: None,
            pairing_phone: None,
        }));
        assert!(!wanted_status(&LinkStatus::LoggedOut));
    }
}
