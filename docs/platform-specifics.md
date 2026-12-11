# Platform Specifics

Claude Remote targets Android and Desktop (macOS, Windows, Linux) via Kotlin Multiplatform. This document covers platform-specific implementations and features.

## Kotlin Multiplatform `expect/actual`

Three interfaces require platform-specific implementations:

| Interface | Android | Desktop |
|-----------|---------|---------|
| `MoshManager` | Cross-compiled binary via ProcessBuilder | System `mosh` command |
| `PlatformPreferences` | `SharedPreferences` | Java `Properties` file |
| `PlatformBackHandler` | `OnBackPressedCallback` | No-op |

## Android

### Entry Point

**File:** `androidApp/src/main/kotlin/.../MainActivity.kt`

`MainActivity` extends `ComponentActivity` and hosts:
- Compose UI (via `setContent {}`)
- WebView for xterm.js terminal
- JavaScript bridge (`TerminalJSBridge`)
- Biometric authentication check
- System keyboard suppression (optional)

### App Initialization

**File:** `androidApp/src/main/kotlin/.../App.kt`

`Application` subclass that:
- Initializes `FileLogger` with app version and files directory
- Sets up crash handler (`Thread.setDefaultUncaughtExceptionHandler`) to log crashes
- Hooks `FileLogger.platformLog` to Android's `Log.d()` / `Log.e()`

### KeepAliveService

**File:** `androidApp/src/main/kotlin/.../KeepAliveService.kt`

Foreground service that prevents Android from killing the app during active SSH sessions:

```kotlin
class KeepAliveService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    fun start(context: Context, description: String) {
        // Acquire PARTIAL_WAKE_LOCK (4-hour timeout)
        // Show persistent notification: "Claude Remote - Active session"
        // Start as foreground service
    }

    fun stop(context: Context) {
        // Release wake lock
        // Stop foreground service
    }

    fun updateDescription(description: String) {
        // Update notification text (e.g., session name)
    }
}
```

Started when a session becomes `ACTIVE`, stopped when all sessions end.

### Biometric Lock

Optional fingerprint/Face ID protection using `androidx.biometric`:

```kotlin
// In MainActivity.onCreate()
if (prefs.getBoolean("biometric_lock_enabled", false)) {
    val biometricPrompt = BiometricPrompt(
        this, executor,
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result) {
                biometricUnlocked = true
                // Show app content
            }
            override fun onAuthenticationFailed() {
                // Show retry or exit
            }
        }
    )
    biometricPrompt.authenticate(promptInfo)
}
```

The UI is hidden behind a lock screen until authentication succeeds.

### Overlay Manager

**File:** `androidApp/src/main/kotlin/.../OverlayManager.kt`

Manages the touch keyboard overlay (`overlay-ui/overlay.html`) that provides quick access to terminal keys (Ctrl, Tab, Esc, arrows, y/n) without the system keyboard.

### Android Manifest

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
<uses-permission android:name="android.permission.WAKE_LOCK" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />
```

| Permission | Purpose |
|------------|---------|
| `INTERNET` | SSH/Mosh connections |
| `FOREGROUND_SERVICE` | KeepAliveService |
| `WAKE_LOCK` | Prevent CPU sleep during sessions |
| `POST_NOTIFICATIONS` | Foreground service notification |
| `REQUEST_INSTALL_PACKAGES` | Self-update from GitHub Releases |

### Build Configuration

- `applicationId`: `com.clauderemote`
- `minSdk`: 26 (Android 8.0)
- `targetSdk`: 35
- ABI filters: `arm64-v8a`, `x86_64`
- Signing: release keystore from CI secrets

### Android-Specific Settings

| Setting | Default | Description |
|---------|---------|-------------|
| `suppressSystemKeyboard` | false | Hide system keyboard, use overlay only |
| `hapticFeedback` | true | Vibrate on overlay key press |
| `biometricLockEnabled` | false | Require fingerprint to open app |

### Storage

`PlatformPreferences` wraps `SharedPreferences` with namespace `"claude_remote"`:

```kotlin
actual class PlatformPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("claude_remote", MODE_PRIVATE)

    actual fun getString(key: String, default: String): String =
        prefs.getString(key, default) ?: default

    actual fun putString(key: String, value: String) =
        prefs.edit().putString(key, value).apply()

    // ... getInt, putInt, getBoolean, putBoolean
}
```

### Mosh (Android)

Uses a cross-compiled `mosh-client` binary stored in `jniLibs/arm64-v8a/`:

1. SSH exec `mosh-server new` on the remote server
2. Parse `MOSH CONNECT <port> <key>` from output
3. Launch `ProcessBuilder(moshBinaryPath, host, port)` with `MOSH_KEY` env var
4. Stream output from process stdout

Built by `build-mosh.sh` which cross-compiles protobuf, OpenSSL, ncurses, and mosh for Android NDK arm64-v8a.

## Desktop

### Entry Point

**File:** `desktopApp/src/main/kotlin/.../Main.kt`

Compose Desktop `application {}` block with a `Window`:

```kotlin
fun main() = application {
    Window(
        onCloseRequest = ::exitApplication,
        title = "Claude Remote",
        icon = painterResource("icon.png")
    ) {
        App()  // Shared Compose UI from commonMain
    }
}
```

### JavaFX WebView Integration

Desktop uses JavaFX `WebView` embedded in Compose via `SwingPanel` (Swing interop):

```
Compose Desktop ──SwingPanel──► JPanel ──► JFXPanel ──► JavaFX WebView ──► xterm.js
```

This requires JavaFX dependencies with per-platform classifiers:

```kotlin
// In desktopApp/build.gradle.kts
val fxClassifier = when {
    os.isMacOsX && arch == "aarch64" -> "mac-aarch64"
    os.isMacOsX -> "mac"
    os.isWindows -> "win"
    arch == "aarch64" -> "linux-aarch64"
    else -> "linux"
}
implementation("org.openjfx:javafx-web:21.0.5:$fxClassifier")
```

### Desktop Terminal Bridge

**File:** `desktopApp/src/main/kotlin/.../DesktopTerminalBridge.kt`

Implements the same `window.Android` interface that the terminal JS expects:

```kotlin
class DesktopTerminalBridge {
    var onInput: ((String) -> Unit)? = null
    var onReady: ((Int, Int) -> Unit)? = null

    // Called from JavaScript
    fun onTerminalInput(data: String) = onInput?.invoke(data)
    fun onTerminalReady(cols: Int, rows: Int) = onReady?.invoke(cols, rows)
    fun openUrl(url: String) = Desktop.getDesktop().browse(URI(url))
}
```

### Native Distribution

Configured in `desktopApp/build.gradle.kts`:

```kotlin
compose.desktop {
    application {
        mainClass = "com.clauderemote.MainKt"
        nativeDistributions {
            targetFormats(Dmg, Deb, Msi)
            packageName = "ClaudeRemote"
            packageVersion = "1.0.0"  // Updated by CI

            macOS {
                bundleID = "com.clauderemote.desktop"
                iconFile.set(project.file("src/main/resources/icon.icns"))
            }
            windows {
                menuGroup = "Claude Remote"
                iconFile.set(project.file("src/main/resources/icon.ico"))
            }
            linux {
                appCategory = "Development"
                iconFile.set(project.file("src/main/resources/icon.png"))
            }
        }
    }
}
```

### Storage (Desktop)

`PlatformPreferences` stores settings in `~/.claude-remote/settings.properties`:

```kotlin
actual class PlatformPreferences {
    private val file = File(System.getProperty("user.home"), ".claude-remote/settings.properties")
    private val props = Properties()

    init {
        if (file.exists()) {
            file.inputStream().use { props.load(it) }
        }
    }

    actual fun putString(key: String, value: String) {
        props.setProperty(key, value)
        file.parentFile.mkdirs()
        file.outputStream().use { props.store(it, null) }
    }
    // ...
}
```

### Mosh (Desktop)

Uses system-installed `mosh` command directly:

```kotlin
val process = ProcessBuilder(
    "mosh",
    "--ssh=ssh -p ${server.port}",
    "${server.username}@${server.host}",
    "--", startupCommand
).start()
```

Requires `mosh` to be installed on the user's machine (e.g., `brew install mosh`, `apt install mosh`).

### Desktop-Specific Behavior

| Feature | Behavior |
|---------|----------|
| Back button | No-op (`PlatformBackHandler` is empty) |
| Keep-alive | Not needed (desktop apps don't get killed) |
| Biometric | Not implemented (desktop) |
| Keyboard overlay | Not used (physical keyboard assumed) |
| System keyboard | Always available |
| File browser | Uses system file dialogs |

### Linux: native Wayland and the frame budget

On a Wayland session every X11 frame goes through XWayland, which on a 5 W laptop (Intel N100, KDE) cost more CPU than
the app itself while the terminal drew. Three things keep that down:

- **Terminal frame cap** (`AppSettings.terminalMaxFps`, Settings → "Terminal frames/s (max)", 15/30/60, default 30):
  jediterm already coalesces every change between two ticks of its repaint timer into one paint; the cap sets that
  timer (`maxRefreshRate`, applied live through `FontReinitTerminalPanel.setMaxFps`). `-Dclauderemote.termFps=N`
  overrides it for a measurement. Terminal paints never start a Compose frame (FrameStats `compose=` stays 0 while
  output streams; the laptop log shows ~0.5 Compose frames/s during work).
- **Partial repaint** (`shared/.../ui/terminal/PartialRepaintTerminalPanel.kt`, `CullingGraphics2D.kt`; all three
  window systems): jediterm 3.64 repaints the whole panel on every tick that saw a change and draws each cell as its
  own `drawChars` after its own `setClip`, so Claude's spinner (one row) cost a full screen: ~25 ms of CPU in the
  Mac's Metal driver per frame (2026-12-11). The panel hashes the visible rows on each whole-panel repaint, hands
  Swing only the band of changed rows (+ the row under it, the cursor's rows and one pixel row above: the unfocused
  cursor's frame reaches into it on a 2x screen), and paints through a `Graphics2D` that drops every op that cannot
  reach that band, text of spaces, and clip changes no op uses. A row counts as shown only when the row under it was
  painted too. Anything the rows cannot show repaints all: the first frame, size/font/colour/focus/scroll, a
  selection or find result on screen now or at the last paint, blinking text, the user's input in the last second,
  more than half the rows, at least one full frame every 5 s while frames come, and one 1.5 s after the last partial
  frame (output stopped). Tests: `PartialRepaintTerminalPanelTest` compares, after every random change (scale 1, 2
  and 1.25), a screen that got only the planned bands with a full paint, pixel for pixel.
  `-Dclauderemote.partialRepaint=false` turns it off.
- **FrameStats** (`desktopApp/.../FrameStats.kt`): Compose frames and terminal paints per period in the app log
  (`-Dclauderemote.frameStatsSec=N` for a short period), on both window systems; `term=` adds the split
  `(full=… partial=… rows/frame=… nothing=… reset=…)`.
- **Native Wayland** (`desktopApp/.../NativeWayland.kt`): with `WAYLAND_DISPLAY`, a JetBrains Runtime and the setting
  on (`linux_native_wayland`, default on, applies after a restart), the app runs on JBR's WLToolkit — no XWayland.
  Compose's `Window {}` cannot run there (skiko's `SkiaLayer` needs an AWT native drawing surface, which WLToolkit
  lacks), so the main window is a `JFrame` + `ComposePanel` with `compose.swing.render.on.graphics=true`, popups and
  dialogs are layers on that canvas blended above the Swing terminal (`compose.interop.blending=true`; not
  `compose.layers.type=COMPONENT`, which fails on the first popup next to a `SwingPanel` in Compose 1.7.3), and
  `FloatingDialog`/`FloatingSheet`/`FloatingSnackbar` draw in the window (`DesktopWindowing.inWindowSurfaces`).
  Swing paints a terminal repaint on the terminal alone (the `ComposePanel` reports optimized drawing), so while a
  Compose layer is open (`ComposeLayerProbe`, reflection into Compose 1.7.3) or an in-tree overlay counts itself in
  `TerminalOverlays` (session drawer, command palette, "Jump to latest"), `ComposeOnTopRepaintManager` paints those
  repaints from the `ComposePanel` instead, Compose last. Without it menus flashed for one frame while output flowed
  (v1.0.588–591). Only then: each such paint renders the whole Compose scene (16 % → 27 % of a core while scrolling).
  A new overlay drawn over the terminal in the layout (not a `Dialog`/`Popup`) must call `TerminalOverlays.Covering()`.
  Blending needs Compose's canvas in front of the terminal in the `ComposePanel`'s z-order, but Compose 1.7.3 inserts
  every new `SwingPanel` one place too high, in front of it. At startup a second placement usually corrects that;
  after Raw → Chat → Raw or back from Settings nothing did: every menu, dialog and the session drawer then lay under
  the terminal, only the parts beside it darkened, and a right-click reached the terminal (v1.0.588–594, reproduced in
  a nested Weston). On every repaint of the panel itself (Compose repaints it after each interop update),
  `ComposeOnTopRepaintManager.bringComposeToFront` moves the canvas back in front within its layer and logs "the
  terminal was in front of the Compose canvas" — expected once per run, more after view switches. Clicks still reach
  the terminal: Compose forwards them to an interop view below it.
  A start in this mode is confirmed only by its first counted frame (`FrameStats.onFirstFrame`); one that never drew
  (or whose frames could not be counted) leaves `~/.claude-remote/wayland-start.pending`, and the next start of the
  same version stays on X11. Known limits of this mode: xdg-shell reports no "minimized", so the terminal's repaint
  timer does not pause then (presence still follows focus); a dialog opened during a close's undo countdown lies
  above the undo snackbar (same-canvas layers have no `APPLICATION_EXCLUDE`); a SIGTERM logs a harmless
  "setCurrentState must be called on the main thread" from `WLToolkit-Shutdown-Thread`. `-Dclauderemote.nativeWayland=true|false` forces it either way. The Linux release
  bundles JBR for this (`CR_PACKAGING_JDK` in `build-and-release.yml`); macOS and Windows keep Temurin.

## macOS: Java2D through Metal

The bundled JDK 17 defaults Java2D (the Swing terminal) to OpenGL, which macOS only emulates over Metal. On the user's
Mac (v1.0.587) the terminal at 7–9 frames a second cost ~25 % CPU, nearly all in the `Java2D Queue Flusher` thread
inside `AppleMetalOpenGLRenderer`. A probe drawing a screen of text 30 times a second into a VolatileImage cost
296 ms CPU a frame on OpenGL and 16 ms on Metal. So `MacMetal.decide()` sets `sun.java2d.metal=true` before AWT
starts, unless Settings "Metal rendering for the terminal (after restart)" is off or `-Dsun.java2d.metal` was given.
The log line `java2d pipeline:` and Settings ("Now: Java2D Metal") show the pipeline that actually runs.

## Shared Code Distribution

Approximate code distribution across modules:

| Module | Files | Scope |
|--------|-------|-------|
| `shared/commonMain` | ~32 | All business logic, UI, models |
| `shared/androidMain` | 3 | `expect/actual` implementations |
| `shared/desktopMain` | 3 | `expect/actual` implementations |
| `androidApp` | 4 | Activity, services, app init |
| `desktopApp` | 2 | Window, JavaFX bridge |

The vast majority of code (~90%) is shared. Platform-specific code is minimal and focused on:
- Storage mechanism (SharedPreferences vs Properties)
- WebView hosting (Android WebView vs JavaFX WebView)
- System services (foreground service, biometric, overlay)
- Mosh binary execution strategy
