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
}
