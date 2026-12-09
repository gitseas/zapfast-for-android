# Android background connection Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Keep the WhatsApp link and message notifications alive while the Android app is in the background, at the battery cost of the socket alone.

**Architecture:** One `App` shared behind `Arc<Mutex<_>>` between the eframe window and a single parked background thread. The thread runs the desktop's headless tick while the Activity is paused, woken by the existing `Waker` through egui's repaint callback. A silent foreground service keeps the process out of Android's cached-app freezer; the Activity's lifecycle only sets flags and never takes the app lock.

**Tech Stack:** Rust (eframe/egui 0.38 pinned to crmne/egui, fastframe-shell 0.19.0), JNI (`jni` 0.21), Java 8 on Android minSdk 26, cargo-apk plus `android/build.sh`'s manifest patch.

**Spec:** `docs/_design/2026-12-09-android-background-connection-design.md`

## Global Constraints

- WhatsApp only; no server, no FCM, no WorkManager, no automation, no telemetry.
- No new setting: the existing per-account `settings.notifications` decides whether background delivery runs.
- No wakelock and no battery-optimisation exemption in this change.
- No new dependency source: `fastframe-shell` at the same git tag the root crate pins.
- Desktop behaviour is unchanged; every platform change is `cfg(target_os = "android")` or under `android/`.
- Exactly one Activity per process: extend `configChanges`, and a real destroy saves, stops everything and ends the process.
- Never block a Java lifecycle callback on the `App` lock.

## Review Focus

1. **Resume while a tick is in flight.** The ticker must not run another tick, and the first frame must see `window_hidden = false`. Tested in Task 1 (`wait` returns false on resume) and enforced in Task 3 by re-checking `paused` and `stopped` under the app lock.
2. **Destroy while the ticker sleeps.** `destroyed()` must not hang, and must save. Tested in Task 1 (stop wakes a sleeping wait).
3. **No account with notifications on.** No service, no ticks. Task 3's `wanted` plus Task 4's `onPause` gate; checked on device.
4. **A picker opening must not start the service or show the ongoing notification.** Task 5, checked on device.
5. **A lifecycle callback must never wait on the app mutex.** Tasks 3 and 4 keep every callback lock-free; checked by review and by the resume step of the device checklist.

---

### Task 1: Ticker scheduling primitives

**Files:**
- Create: `android/src/background.rs`
- Modify: `android/src/lib.rs` (module declaration)
- Modify: `android/Cargo.toml` (dependency)

**Interfaces:**
- Produces: `background::Lifecycle`, created by `Lifecycle::new() -> Arc<Lifecycle>`, with `pause()`, `resume()`, `stop()`, `paused() -> bool`, `stopped() -> bool`, `wake()`, `wait_for_pause() -> bool`, `wait(timeout: Duration) -> bool`.
- Produces: `background::next_wait(repaint: Duration) -> Duration`.

- [ ] **Step 1: Write the failing tests**

Append to a new `android/src/background.rs`:

```rust
//! The one background thread that keeps the app ticking without a window.

use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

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
    }

    #[test]
    fn a_stop_wakes_the_parked_ticker() {
        let lifecycle = Lifecycle::new();
        let parked = Arc::clone(&lifecycle);
        let thread = std::thread::spawn(move || parked.wait_for_pause());
        std::thread::sleep(Duration::from_millis(50));
        lifecycle.stop();
        assert!(!thread.join().unwrap());
    }

    #[test]
    fn waits_follow_the_desktop_shell() {
        assert_eq!(next_wait(Duration::ZERO), fastframe_shell::HEADLESS_TICK);
        assert_eq!(next_wait(Duration::from_secs(5)), Duration::from_secs(5));
        assert_eq!(next_wait(Duration::MAX), fastframe_shell::HEADLESS_SLEEP);
    }
}
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `cargo test -p zapfast-android background::tests`
Expected: compile error, `Lifecycle` and `next_wait` not found.

- [ ] **Step 3: Implement `Lifecycle` and `next_wait`**

Above the tests, with one mutex for both flags:

```rust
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
```

- [ ] **Step 4: Wire the module and the dependency**

In `android/Cargo.toml` add beside the other dependencies:

```toml
fastframe-shell = { git = "https://github.com/crmne/fastframe", tag = "v0.19.0" }
```

In `android/src/lib.rs`, above the `Window` struct:

```rust
// The ticker only exists on Android; tests exercise its scheduling on the host.
#[cfg(any(target_os = "android", test))]
mod background;
```

- [ ] **Step 5: Run the tests to verify they pass**

Run: `cargo test -p zapfast-android background::tests`
Expected: six tests pass.

- [ ] **Step 6: Commit**

```bash
git add android/Cargo.toml android/src/lib.rs android/src/background.rs
git commit -m "Add the background ticker's scheduling primitives"
```

---

### Task 2: Share the app behind a mutex

**Files:**
- Modify: `android/src/lib.rs`

**Interfaces:**
- Produces: `Window.app: Arc<Mutex<zapfast::app::App>>`.
- Consumes: nothing from Task 1.

- [ ] **Step 1: Change the field and lock once per entry point**

In `android/src/lib.rs`:
- Change `app: zapfast::app::App` to `app: std::sync::Arc<std::sync::Mutex<zapfast::app::App>>`. Use the full paths rather than a top-level `use`, since this file also compiles for the host tests, where the `Window` is `cfg`-ed out and the import would be unused.
- Turn `swipe_reply` and `message_at` into free functions, so the lock guard and the `Window` fields can be borrowed at the same time:
  `fn swipe_reply(swipe_from: &mut Option<egui::Pos2>, app: &mut App, ctx: &egui::Context)` and
  `fn message_at(app: &App, chat: &str, y: f32, ctx: &egui::Context) -> Option<String>`;
  inside them use `app.` where they used `self.app.`.
- `logic`: do the `shrinking`/`last_height` work first, then take the guard once:
  `let mut app = self.app.lock().unwrap_or_else(|p| p.into_inner());`
  then `swipe_reply(&mut self.swipe_from, &mut app, ctx);`, then `app.background_frame(ctx); app.window_logic(ctx);`.
- `ui`: lock once at the top and use the guard for `frame_ui`, `open_chat` and the startup senders loop.
- `clear_color`: lock to read `app.palette.window`.
- `on_exit`: lock and call `app.save_state()`.
- The creator closure wraps the app once, `let app = Arc::new(Mutex::new(app));`, then builds `Window { app, .. }` with it. Task 3 adds the `install` call between the two.

- [ ] **Step 2: Download the Android target and check the port for it**

```sh
export ANDROID_NDK_HOME=$HOME/Android/Sdk/ndk/28.2.13676358
target=aarch64-linux-android
bin="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
env \
  "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$bin/${target}26-clang" \
  "CC_$target=$bin/${target}26-clang" \
  "CXX_$target=$bin/${target}26-clang++" \
  "AR_$target=$bin/llvm-ar" \
  "NM_$target=$bin/llvm-nm" \
  "RANLIB_$target=$bin/llvm-ranlib" \
  cargo check -p zapfast-android --target "$target"
```

Expected: `Finished`, no errors. This command is "the Android check" below.

- [ ] **Step 3: Run the host tests**

Run: `cargo test -p zapfast-android`
Expected: the Task 1 tests pass, and the two `safe_area` tests still pass.

- [ ] **Step 4: Commit**

```bash
git add android/src/lib.rs
git commit -m "Share the Android app between the window and the background"
```

---

### Task 3: The background core and its JNI hooks

**Files:**
- Modify: `android/src/background.rs`
- Modify: `android/src/lib.rs`
- Modify: `src/android.rs` (add `stop_link_service`)

**Interfaces:**
- Consumes: `Lifecycle` and `next_wait` from Task 1, `Window.app` from Task 2.
- Produces (used by the Java side in Task 4):
  - `background::install(app: Arc<Mutex<App>>, waker: zapfast::backend::Waker)`
  - `background::set_wanted(wanted: bool)` and `background::wanted(app: &App) -> bool`
  - `background::resumed(app: &mut App, ctx: &egui::Context)`
  - `background::paused() -> bool`
  - JNI: `Java_rocks_zapfast_MainActivity_background() -> jboolean`, `..._foreground()`, `..._destroyed()`
  - `zapfast::android::stop_link_service()`

- [ ] **Step 1: Add the service stop to the root**

In `src/android.rs`, inside `mod activity`, near `open_file`:

```rust
/// Stops the foreground service Android runs for background delivery.
pub fn stop_link_service() {
    let result = (|| -> Result<(), String> {
        use jni::objects::JObject;
        let (vm, activity) = APP.get().copied().ok_or("the activity is not running")?;
        let vm = unsafe { jni::JavaVM::from_raw((vm as *mut jni::sys::JavaVM).cast()) }
            .map_err(|error| error.to_string())?;
        let mut env = vm
            .attach_current_thread()
            .map_err(|error| error.to_string())?;
        // SAFETY: the pointer came from the live activity given to the entry.
        let activity = unsafe { JObject::from_raw(activity as jni::sys::jobject) };
        env.call_method(&activity, "stopLinkService", "()V", &[])
            .map_err(|error| error.to_string())?;
        Ok(())
    })();
    if let Err(error) = result {
        log::debug!("could not stop the background service: {error}");
    }
}
```

and add `stop_link_service` to the `pub use activity::{...}` list.

- [ ] **Step 2: Add the core**

In `android/src/background.rs`, under `#[cfg(target_os = "android")]`:

```rust
static CORE: std::sync::OnceLock<Arc<Core>> = std::sync::OnceLock::new();
static WANTED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

struct Core {
    app: Arc<Mutex<zapfast::app::App>>,
    waker: zapfast::backend::Waker,
    lifecycle: Arc<Lifecycle>,
}

fn lock_app(app: &Mutex<zapfast::app::App>) -> std::sync::MutexGuard<'_, zapfast::app::App> {
    app.lock().unwrap_or_else(|p| p.into_inner())
}

/// At least one account wants notifications, so the background work is worth
/// anything. Deliberately not "is linked now": a reconnect must not tear the
/// service down.
pub fn wanted(app: &zapfast::app::App) -> bool {
    app.accounts
        .iter()
        .any(|account| account.settings.notifications)
}

pub fn set_wanted(wanted: bool) {
    WANTED.store(wanted, std::sync::atomic::Ordering::Relaxed);
}

pub fn paused() -> bool {
    CORE.get().is_some_and(|core| core.lifecycle.paused())
}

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
```

- [ ] **Step 3: Add the thread**

Also in `android/src/background.rs`:

```rust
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
fn headless_pass<T>(
    ctx: &egui::Context,
    tick: impl FnOnce(&egui::Context) -> T,
) -> (T, Duration) {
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
```

Use `fastframe_shell::Resident` for `headless_frame`.

- [ ] **Step 4: Add the JNI exports**

```rust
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
```

The module needs `use fastframe_shell::Resident;` for the trait method.

- [ ] **Step 5: Wire the port**

In `android/src/lib.rs`:
- In `android_main`, keep a handle for the core: `let background_waker = waker.clone();` before `App::new(&waker, ...)`.
- In the creator closure, after `app.attach(&cc.egui_ctx)`:
  `let app = Arc::new(Mutex::new(app));`
  `background::install(Arc::clone(&app), background_waker);`
  then build `Window { app, ... }`.
- In `logic`, inside the lock and before `swipe_reply`:
  `background::set_wanted(background::wanted(&app));`
  `background::resumed(&mut app, ctx);`

- [ ] **Step 6: Run the Android check and the host tests**

Run "the Android check" from Task 2, then `cargo test -p zapfast-android`.
Expected: both pass.

- [ ] **Step 7: Commit**

```bash
git add android/src/background.rs android/src/lib.rs src/android.rs
git commit -m "Tick the Android app in the background without a window"
```

---

### Task 4: The service and the Activity lifecycle

**Files:**
- Modify: `android/Cargo.toml` (permissions)
- Modify: `android/build.sh` (manifest patch)
- Create: `android/java/rocks/zapfast/LinkService.java`
- Modify: `android/java/rocks/zapfast/MainActivity.java`

**Interfaces:**
- Consumes: the JNI names from Task 3.
- Produces: `LinkService.start(Context)`, `LinkService.stop(Context)`, `MainActivity.setBusy(boolean)`, `MainActivity.stopLinkService()`.

- [ ] **Step 1: Declare the permissions**

In `android/Cargo.toml`, beside the existing `uses_permission` blocks:

```toml
[[package.metadata.android.uses_permission]]
name = "android.permission.FOREGROUND_SERVICE"

[[package.metadata.android.uses_permission]]
name = "android.permission.FOREGROUND_SERVICE_SPECIAL_USE"
```

- [ ] **Step 2: Patch the manifest in `android/build.sh`**

In the Python block that already inserts the provider, before it:

```python
text = text.replace(
    'android:configChanges="orientation|keyboardHidden|screenSize"',
    'android:configChanges="orientation|keyboardHidden|screenSize|uiMode|density|fontScale|locale|layoutDirection|smallestScreenSize|colorMode|screenLayout|keyboard|navigation|touchscreen"',
)
service = (
    '<service android:name="rocks.zapfast.LinkService" '
    'android:exported="false" '
    'android:foregroundServiceType="specialUse">'
    '<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" '
    'android:value="Keeps the WhatsApp link connected for message notifications"/>'
    '</service>'
)
if "rocks.zapfast.LinkService" not in text:
    text = text.replace("</application>", service + "</application>")
```

If `aapt` rejects `<property>`, keep the `foregroundServiceType` and drop only the `<property>` element; record that in the commit message.

- [ ] **Step 3: Write the service**

Create `android/java/rocks/zapfast/LinkService.java`:

```java
package rocks.zapfast;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

/** Keeps the process out of Android's freezer while ZapFast is in the background. */
public final class LinkService extends Service {
    private static final String CHANNEL = "background";
    private static final int ID = 1;

    static void start(Context context) {
        context.startForegroundService(new Intent(context, LinkService.class));
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, LinkService.class));
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(
            CHANNEL, "Background", NotificationManager.IMPORTANCE_MIN);
        channel.setDescription("Shown while ZapFast keeps your chats up to date");
        manager.createNotificationChannel(channel);
        int icon = getResources().getIdentifier("ic_launcher", "mipmap", getPackageName());
        if (icon == 0) {
            stopSelf();
            return START_NOT_STICKY;
        }
        PendingIntent open = PendingIntent.getActivity(
            this, 0, new Intent(this, MainActivity.class),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(icon)
            .setContentTitle("ZapFast")
            .setContentText("Running in the background")
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .build();
        startForeground(ID, notification);
        return START_NOT_STICKY;
    }
}
```

- [ ] **Step 4: Wire the Activity**

In `MainActivity.java` add the field, the natives and the lifecycle methods:

```java
    /** Whether an in-app picker, the camera or a permission prompt is in front. */
    private static boolean busy;

    static native boolean background();

    static native void foreground();

    static native void destroyed();

    /** The Rust side calls this around its own pickers and the camera. */
    public static void setBusy(boolean value) {
        busy = value;
    }

    /** The Rust side calls this when delivery is no longer wanted. */
    public void stopLinkService() {
        LinkService.stop(this);
    }

    @Override
    protected void onResume() {
        foreground();
        LinkService.stop(this);
        super.onResume();
    }

    @Override
    protected void onPause() {
        if (!busy && background()) {
            try {
                LinkService.start(this);
            } catch (Exception error) {
                // Android 12+ can refuse a foreground service start; the app
                // still runs while visible.
            }
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (isChangingConfigurations()) {
            super.onDestroy();
            return;
        }
        destroyed();
        super.onDestroy();
        LinkService.stop(this);
        android.os.Process.killProcess(android.os.Process.myPid());
    }
```

- [ ] **Step 5: Build the APK**

```sh
ANDROID_HOME=$HOME/Android/Sdk JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./android/build.sh
```

Expected: `Built .../target/release/apk/zapfast-android.apk`.

- [ ] **Step 6: Check the packaged manifest**

```sh
bt=$(find "$HOME/Android/Sdk/build-tools" -mindepth 1 -maxdepth 1 -type d -name '[0-9]*' | sort -V | tail -1)
"$bt/aapt" dump xmltree target/release/apk/zapfast-android.apk AndroidManifest.xml | grep -E 'configChanges|LinkService|specialUse'
```

Expected: the extended `configChanges`, the `rocks.zapfast.LinkService` service, and `foregroundServiceType="specialUse"`.

- [ ] **Step 7: Commit**

```bash
git add android/Cargo.toml android/build.sh android/java/rocks/zapfast/LinkService.java android/java/rocks/zapfast/MainActivity.java
git commit -m "Keep the Android link alive with a foreground service"
```

---

### Task 5: Hold the background work off during pickers

**Files:**
- Modify: `src/android.rs`
- Modify: `android/java/rocks/zapfast/MainActivity.java`

**Interfaces:**
- Consumes: `MainActivity.setBusy(boolean)` from Task 4.
- Produces: nothing new.

- [ ] **Step 1: Set and clear the flag around the pickers from Rust**

The Rust pickers wait for the answer, so they clear the flag even when the
picker cannot open and no result arrives.

In `src/android.rs`, inside `mod activity`, add:

```rust
/// Tells Java that an in-app flow is in front, so pausing for it does not
/// start the background service. Attaches on its own: the pickers run on
/// worker threads.
fn set_busy(vm: usize, busy: bool) {
    let Ok(vm) = (unsafe { jni::JavaVM::from_raw((vm as *mut jni::sys::JavaVM).cast()) }) else {
        return;
    };
    let Ok(mut env) = vm.attach_current_thread() else {
        return;
    };
    let _ = env.call_static_method(
        "rocks/zapfast/MainActivity",
        "setBusy",
        "(Z)V",
        &[jni::objects::JValue::Bool(busy.into())],
    );
}
```

`pick_documents` becomes:

```rust
pub fn pick_documents(mime: &str, multiple: bool) -> Vec<PathBuf> {
    let Some((vm, activity)) = APP.get().copied() else {
        return Vec::new();
    };
    *PICKED.lock().unwrap_or_else(|poison| poison.into_inner()) = None;
    set_busy(vm, true);
    let path = match launch_picker(vm, activity, mime, multiple) {
        Ok(()) => wait(),
        Err(error) => {
            log::error!("could not open the document picker: {error}");
            Vec::new()
        }
    };
    set_busy(vm, false);
    path
}
```

Do the same around `pick_media` and `take_photo`: set the flag before their
existing picker call, and clear it on every way out, including the error branch
that returns empty. The smallest shape is the same as `pick_documents`: hold
the existing body's answer in a variable, clear the flag, then return it.

- [ ] **Step 2: Set the flag for the permission prompt**

In `MainActivity.java`, set `busy = true;` just before the `requestPermissions(...)` call in `onCreate`, and add:

```java
    @Override
    protected void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        busy = false;
    }
```

- [ ] **Step 3: Run the Android check and build the APK**

Run "the Android check" from Task 2 and the build from Task 4 Step 5.
Expected: both pass.

- [ ] **Step 4: Commit**

```bash
git add src/android.rs android/java/rocks/zapfast/MainActivity.java
git commit -m "Keep the ongoing notification off during Android pickers"
```

---

### Task 6: Document the behaviour

**Files:**
- Modify: `docs/_guide/using-zapfast.md`

- [ ] **Step 1: Replace the Android notification sentences**

Find the paragraph that ends with "New notifications require ZapFast's process to be running, although Android may stop it under the device's battery policy." and replace those two sentences with:

```markdown
On Android 13 and newer, allow the system notification permission when asked.
While ZapFast is in the background it keeps the link open and shows a silent
ongoing notification; message notifications arrive as they do with the window
open. Swiping ZapFast out of the recent apps ends it and stops them. Android
may still defer delivery while the device has been idle with the screen off, in
which case a notification arrives when the phone next wakes or reaches a
maintenance window.
```

- [ ] **Step 2: Check that the site still builds its pages**

Run: `grep -rn "keeps the link open" docs/_guide/using-zapfast.md` to confirm the new text is in place, and `git status --short` to confirm only the guide changed.

- [ ] **Step 3: Commit**

```bash
git add docs/_guide/using-zapfast.md
git commit -m "Document Android background delivery"
```

---

### Task 7: Whole-feature verification

**Files:**
- No new files.

- [ ] **Step 1: Run the port's tests and lints on the host**

```sh
cargo test -p zapfast-android
cargo clippy -p zapfast-android --all-targets -- -D warnings
```

Expected: both pass.

- [ ] **Step 2: Run the repository checks**

```sh
cargo fmt --all --check
cargo clippy --locked --all-targets -- -D warnings
cargo clippy --locked --all-targets --all-features -- -D warnings
cargo test --locked --all-targets
cargo test --locked --all-targets --all-features
```

Expected: all pass.

- [ ] **Step 3: Run the Android check and build the APK again**

Run "the Android check" from Task 2 and the build from Task 4 Step 5.
Expected: both pass.

- [ ] **Step 4: Device checklist**

On a phone, with at least one linked account and notifications on:

- Put another app in front and send a message: the notification appears, and the tap opens the chat at that message.
- Press Home, then reopen from the icon: the chat list is there without a visible stall, and `adb logcat` shows no ANR for `rocks.zapfast`.
- Turn the screen off and send a message: the notification is there when the screen comes on.
- Open the chat in ZapFast, then go back to Home: its notification is gone.
- Open the photo picker, then cancel: no ongoing notification appears, and the app is still running.
- Open a received file in another app: the ongoing notification appears, as it should while the reader is away.
- Switch the system dark mode: the app keeps running (no restart, no second link).
- Swipe ZapFast out of Recents: the ongoing notification goes and the process ends (`adb shell pidof rocks.zapfast` prints nothing).
- Leave it in the background for 30 minutes, then check `adb shell pidof rocks.zapfast` still prints the pid and a message notification arrives.
- Note the delivery delay after 30 and 60 minutes with the screen off, and write it in the PR.
- Measure `adb shell dumpsys batterystats rocks.zapfast` over an hour of background with a few messages.

- [ ] **Step 5: Commit any fixes the checklist found, then report**

Report what ran, what only compiled, and the measured Doze delay. No release.
