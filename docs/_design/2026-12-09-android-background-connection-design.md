# Android background connection

## Why

ZapFast has no server and no push channel: a message reaches the phone only
through the connection the backend worker already holds. Today the worker and
the archive keep working while the app is off screen, but nothing else does.
eframe drops the window and the GL surface when Android suspends the activity
and stops calling `logic()`, so `background_frame` never runs. No
notifications are posted, and once Android freezes and then kills the cached
process, the connection goes too.

The merged notification support therefore only fires while the Activity is
actually drawing.

## Goals

- Message notifications arrive while the app is not on screen: another app in
  front, or the screen off. Same rules as with a window: mute, content
  setting, throttle, the app lock, calls, and cancellation when the chat is
  read.
- Opening the chat clears its notification, as today.
- No second app state, worker, process or archive.
- Idle background cost close to the socket's own: no polling loop, no
  wakelock, no battery-optimisation exemption.
- While the app is in the background, one silent ongoing notification says the
  app is still running.

## Non-goals

- Surviving a swipe from Recents or a force stop. The process ends by design
  (see "One Activity per process"); a later design could keep the core alive.
- Reboot handling, WorkManager, FCM, any server.
- Full-screen incoming-call UI from the background.
- Real-time delivery during deep Doze, which needs a wakelock and the battery
  exemption (see "Battery and memory").
- The cold-start notification tap fix (the click is dropped before the chat
  list loads). Separate, small change.

## Constraints

- Product boundaries: WhatsApp only, no server, no automation, no telemetry.
  The background work notifies and keeps the link; it never writes a message
  on its own.
- Fewer settings: the existing per-account notifications toggle decides
  whether the background link runs. No new setting.
- Dependencies stay on the pinned egui/eframe and fastframe sources. No fork
  patch.
- All platform code stays in `android/`; desktop behaviour is unchanged.

## Approaches

1. **Foreground service plus an event-driven headless tick in the port.**
   One `App`, one worker. A service keeps the process unfrozen; a thread runs
   the same headless tick the desktop uses when its window is closed, woken by
   the existing `Waker`. Chosen.
2. **Foreground service with notifications moved into the backend worker.**
   No shared app, but the notification rules (mute, content, throttle,
   cancellation on read) would be duplicated, and the cancel state shared
   anyway. Rejected, no battery win.
3. **Patch the pinned egui fork so a suspended Android window keeps running
   `logic()`.** Fewest lines here, but it needs a change in a repository this
   fork does not control, and the service is still required. Rejected.
4. **WorkManager reconnect every 15 minutes.** Least battery, up to 15 minutes
   late, and repeated connect/disconnect. Rejected.

## Design

### One app, shared

`android_main` builds `App` as it does today, then wraps it:
`let app = Arc::new(Mutex::new(app))`. `Window` holds the `Arc`, and a new
`android/src/background.rs` keeps a process-wide `Core`: the same `Arc`, the
`Waker` the entry already creates, and the lifecycle flags. One background
thread serves the whole process life, parked until the Activity pauses.

Every `self.app` use in the port's `Window` takes the lock: `logic`, `ui`,
`clear_color`, `swipe_reply`, `on_exit`. A frame holds it for its length; the
ticker waits. Poisoned locks are recovered with
`unwrap_or_else(|p| p.into_inner())`, as elsewhere in the app.

The port adds `fastframe-shell` at the same tag the root crate pins, for the
`Resident` trait (`headless_frame`) and its constants.

### One Activity per process

`android_main` runs once per Activity, and this pin of winit never returns
from `Destroy` (it logs a TODO). A second Activity in the same process would
therefore build a second `App` over an archive and a WhatsApp session the
first one still holds, and the `OnceLock`s the port already has (`APP`,
`DATA_DIR`) would point at the dead Activity. The design keeps exactly one
Activity per process:

- `android/build.sh` extends the generated Activity's `configChanges` with
  `uiMode|density|fontScale|locale|layoutDirection|smallestScreenSize|colorMode|screenLayout|keyboard|navigation|touchscreen`,
  so appearance, size, font and locale changes no longer recreate it. Nothing
  followed `uiMode` on Android anyway: winit reports no system theme there, so
  "Follow system" already used egui's fallback.
- A real destroy (swipe from Recents, system reclaim, "don't keep activities")
  calls `App::shutdown` (which saves and stops the backends), stops the
  ticker and the service, then ends the process, unless the system is
  recreating it for a configuration change. Without that, a relaunch in the
  surviving process would build the second app described above.

This is also why background delivery stops on a swipe from Recents.

### The ticker

Runs only while the Activity is paused. It owns a second, window-less
`egui::Context`, exactly as fastframe-shell does for a desktop app living in
the tray, and each tick is:

1. `begin_pass(RawInput::default())`.
2. `App::headless_frame(ctx)` through `Resident`, so clock deadlines behave as
   they do on the desktop.
3. `end_pass()`, dropping the texture deltas; read the repaint delay.
4. Sleep on a `Condvar` until woken or for
   `min(repaint_delay.max(HEADLESS_TICK), HEADLESS_SLEEP)`, capped at 30 s.

Waking: while backgrounded, the port points the existing `Waker` at the
headless context (`waker.attach(&headless)`). The ticker installs
`Context::set_request_repaint_callback` on that context, so any backend event
(new message, call, status, click) signals the condvar immediately. Nothing
polls.

### Transitions never block the Java thread

The lifecycle callbacks must not take the `App` lock: a frame holds it for its
whole length and calls back into the Activity (`system_bar_insets`,
`show_notification`, `copyText`), so a callback waiting on it risks a slow
resume or a deadlock. Java therefore only sets a flag and signals; the work
runs on threads that already own the app.

- **Pause** (`onPause`, before `super.onPause()`): if delivery is wanted, Java
  starts `LinkService`, calls the native `background()`, and returns. That
  native marks the app paused and wakes the parked ticker, and answers whether
  the service is wanted. The ticker's first act, under the lock, is the
  transition: `app.window_gone()`, `waker.attach(&headless)`, then ticks.
- **Resume** (`onResume`, before `super.onResume()`): Java calls the native
  `foreground()`, which clears the flag and signals, then stops the service.
  The ticker exits after its current tick, and the next `Window::logic` does
  the foreground transition at its top: `window_hidden = false`,
  `waker.attach(&window_ctx)`, and `Command::Resumed` to every account (the
  desktop sends it when the machine wakes). The transition is idempotent, and
  the ticker re-checks the flag under the lock so no tick runs after resume.
- **Destroy**: the native `destroyed()` stops the ticker, then saves and shuts
  the app down (`App::shutdown`) before Java ends the process, as described
  above.

`window_gone()` is deliberate, not incidental: going Home flushes the open
draft and closes the locked-chats folder, exactly as closing a desktop window
does. The reader re-enters a code when they come back to a locked folder.

`background_frame` applies queued actions itself, so a notification click that
arrives while backgrounded opens its chat in the hidden app before the
Activity comes back.

### The service

New `LinkService extends Service`, in Java. It only calls `startForeground()`
with a silent, ongoing notification on an `IMPORTANCE_MIN` channel (created
once; Android keeps channel settings, so the text is English for now) with the
app icon and a tap that opens the Activity. No wakelock, no threads, no work.
`START_NOT_STICKY`: a restart without the Rust app would be useless. The text
says the app is running, not that the link is up.

`MainActivity`:

- `onPause`: if delivery is wanted and no picker, camera or permission dialog
  is in front, start the service and call `background()`.
- `onResume`: call `foreground()`, stop the service.
- `onDestroy`: call `destroyed()`, stop the service, end the process unless
  the system is recreating the Activity.
- A `busy` flag suppresses the transition while a picker, the camera or a
  permission dialog is in front. The document and photo pickers are launched
  from Rust (`src/android.rs` calls `startActivityForResult`), so this needs a
  Rust-to-Java `setBusy(true)` there and in `takePhoto`, plus the permission
  request, cleared in `onActivityResult` and `onRequestPermissionsResult`.
  Opening a received file is not suppressed: the reader is away, so
  notifications should keep coming.

"Wanted" means at least one account is linked and that account's notifications
setting is on. The native `background()` answers it. After each tick the
ticker asks the same question again; when it turns false (the account was
unlinked from the phone, or notifications were turned off elsewhere), it calls
back into Java to stop the service and stops itself, so the ongoing
notification never claims work that is no longer happening.

`onPause`, not `onStop`: both fire for the picker, and `onStop` is already
outside the foreground state a service start needs.

### Notifications keep their rules

Nothing in the notification decision changes: the ticker runs the same
`background_frame` the foreground does, so mute, "show message content",
throttle, the app lock, call notifications and read-time cancellation behave
as they do with a window. With `window_hidden = true` and
`window_focused = false`, read receipts are not sent, exactly as when the
desktop window is closed.

### Battery and memory

- Idle: no timer. The thread sleeps on a condvar until an event or a deadline
  the app itself requested.
- No wakelock and no battery-optimisation exemption. A foreground service
  keeps the process out of the freezer, but it does not exempt the app from
  Doze: while the device is idle the network is deferred, so a message that
  arrives then is delivered at the next maintenance window or when the device
  wakes. In exchange nothing is held open and the app sleeps with the phone.
- This is the recorded decision, taken for battery. If device testing shows
  the Doze delay is not acceptable, the upgrade is contained: a partial
  wakelock in `LinkService` plus the "unrestricted battery" prompt, and no
  other part of this design changes.
- One process, one `App`, one small egui context, one thread. No second
  archive, worker or window.
- The window-less pass draws nothing, so it allocates no UI.
- The ticker and service stop when the Activity returns, when the task is
  destroyed, when no account is linked, and when notifications are off.

### Failure handling

- Service start refused: caught and logged. The app still works while visible;
  background delivery is missing rather than wrong.
- Notification permission denied: the service keeps the process alive, but its
  own notification and message notifications are not shown, as today.
- Activity destroyed: recorded above.
- App lock: unchanged; notifications still say nothing while locked.

### Tests

Host-testable in the port:

- the stop signal wakes a sleeping ticker, and no tick runs after resume or
  destroy;
- background delivery is not started with no linked account or with
  notifications off;
- a repaint request from another thread wakes the ticker.

Device checklist (there is no emulator here): a message arrives with another
app in front; with the screen off the notification is visible when it is
delivered; the tap opens the chat at the message; reading the chat on another
device clears the notification; a dark-mode switch no longer restarts the app;
swipe-away stops delivery and ends the process; the process is still there
after 30 minutes in the background; battery use over an hour of background
with a few messages; delivery latency after 30 and 60 minutes with the screen
off (the Doze case).

Not covered by CI: no job builds the Android target on pull requests. Adding
one is a separate change.

### Left to the builder

- Whether `onPause` is enough on the devices tested, or `onStop` is needed.
- How to treat an account still in `LinkStatus::Starting` when the Activity
  pauses (start when it connects, or wait for the next pause).
- The exact `configChanges` list Android accepts for this target, and the
  service notification's strings and icon.
- Confirm the service start from `onPause` is accepted on the OEMs tested.
