package dev.apksim;

import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewRootImpl;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowManagerGlobal;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import dev.apksim.gpu.TrackedRuntimeShader;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.annotation.SQLiteMode;
import org.robolectric.shadows.ShadowChoreographer;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

/** The Android "main thread": launches the APK's start activity (launcher or --activity) and pumps looper, input and frames. */
@RunWith(SimRunner.class)
@Config(sdk = 36) // Fixed, whatever the APK targets: it is the framework this runtime ships.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class Host {
  private static final boolean NATIVE_GLES_INPUT =
      !System.getenv().getOrDefault("APKSIM_GLES_DIR", "").isEmpty();
  private static final long IDLE_POLL_NANOS = 2_000_000L;
  /**
   * The longest the loop sleeps when nothing is happening (idleWait). The loop's catch-up cap honors time slept
   * cleanly in idleWait so the clock keeps full accuracy while cutting idle wakes from 25/s to 4/s.
   */
  private static final long IDLE_SLEEP_MAX_MS = Long.getLong("apksim.idleSleepMaxMs", 250);
  /** Actual ms slept in the previous turn's idleWait (0 if not idle-slept), so the stall clamp does not drop it. */
  private long lastIdleSleepMs;
  /** Input more recent than this keeps the loop polling: a gesture's events come a few ms apart. */
  private static final long IDLE_AFTER_INPUT_NANOS = 100_000_000L;
  private static final long FRAME_NANOS = 1_000_000_000L / 120;
  /** The frame grid's rate: 120 Hz, or what --max-fps / the maxfps command cap it at (Features). */
  private static long gridHz() {
    return Features.maxFps();
  }
  private static final long MAX_CATCH_UP_MS = 50;
  private static final long VSYNC_SLACK_NANOS = 300_000L;
  /**
   * Each animation frame starts just after the display's own vsync (CADisplayLink), as Choreographer does on a device,
   * rather than on this process's 120 Hz grid. Falls back to the grid whenever the window gets no vsyncs (hidden, the
   * display asleep, headless). {@code -Dapksim.vsync=grid} keeps the grid. On a 120 Hz display (2026-11-03, 5
   * interleaved runs each) the grid drifted against the display's vsync: on the Shader tab a new frame reached 99-100%
   * of vsyncs in some runs and 69% in others (frames shown twice, others never shown); flings drew ~140 fps of which
   * 100-180 frames were replaced before being shown, 84-97% new. Following the display gave 98-99% and 97% in every run.
   */
  private static final boolean FOLLOW_DISPLAY = !"grid".equals(System.getProperty("apksim.vsync"));
  /** When display pacing is on: the System.nanoTime() of the vsync the next frame is for, or 0 to use the grid. */
  private long frameAtNanos;

  private final ArrayDeque<ActivityController<? extends Activity>> stack = new ArrayDeque<>();
  private Application app;
  private int w;
  private int h;
  private HwRenderer hw;
  private DeviceControls controls;
  private FlightRecorder recorder;
  private long downTime;
  private long frames;
  /**
   * Frames drawn on a loop turn that ran no vsync while one was pending (a window dirtied by input dispatched at the
   * turn's start, before the frame it would be drawn in anyway), and turns that held such a frame back for that vsync
   * (`frames` reports both). `-Dapksim.offVsyncFrames=true` draws them, as before 2026-11-07.
   */
  private long offVsyncFrames, heldForVsync;
  private static final boolean OFF_VSYNC_FRAMES = Boolean.getBoolean("apksim.offVsyncFrames");
  private long looperNanos;
  private long windowStart = System.nanoTime();
  private long windowPresented;
  private View touchTarget;
  private int touchDx;
  private int touchDy;
  /** Under a frame-rate cap (< 120 Hz), let the first couple of reaction frames after input/restart run at 120 Hz. */
  private int postInputFrames;
  /** Remaining simulated ms of unpaced transition fast-forward (-Dapksim.fastTransitions=true, headless crawls). */
  private long fastTransitionMs;
  /** True when -Dapksim.lazyRaster=true skipped HWUI rasterization on the latest frame; flushed on demand by `shot`. */
  private boolean rasterDirty;
  /** Last fast tree computed by Settle.check for the current frame, reused by an immediate `ui-tree fast`. */
  private long settledTreeFrame = -1;
  private String settledTreeAct;
  private String settledTreeBody;
  /** The Host main-loop thread, unparked by {@link #wake()} when a control command arrives during a paced sleep. */
  private static volatile Thread mainThread;

  /** The running Host, for UiAutomation's synchronous injection (see {@link #inputQueued}). */
  private static volatile Host current;

  /**
   * Activity.recreate() of one activity in a running instance (TestActivities.runRecreate): as the `recreate`
   * command, through a configuration change, since Robolectric's own recreate leaves the new window detached and then
   * waits for its focus. False when no Host runs or the controller is not in its stack (the caller falls back).
   */
  static boolean recreate(org.robolectric.android.controller.ActivityController<?> c) {
    Host h = current;
    return h != null && h.controls != null && h.controls.recreate(c);
  }

  /**
   * Activity.onBackPressed() reaching the framework's default in a running instance: on the task's root launcher
   * activity the task goes to the back (Android 12+), as `home` does. False when no Host runs or it is not that
   * activity (the caller finishes it).
   */
  static boolean moveRootToBack(Activity a) {
    Host h = current;
    return h != null && h.controls != null && h.controls.backToHome(a);
  }

  /** Whether scripted input is still waiting to be dispatched. Main thread only. */
  static boolean inputQueued() {
    Host h = current;
    return h != null && (!h.pendingScript.isEmpty() || h.drag != null);
  }

  @Test
  public void run() throws Exception {
    current = this;
    mainThread = Thread.currentThread();
    Timing.mark("framework-ready");
    AdbServer.frameworkReady();
    ThreadQos.ui();
    RuntimeEnvironment.setQualifiers(System.getProperty("apksim.qualifiers"));
    DeviceControls.applyLaunchOptions();
    // By default Robolectric's vsync fires at once and advances the clock itself, which suits tests but
    // spins forever inside the looper on any endless animation. Paused mode fires only when the clock
    // passes the next frame, and this loop moves the clock in real time.
    applyFrameDelay(true);
    ShadowChoreographer.setPaused(true);
    usePersistentDataDir(RuntimeEnvironment.getApplication());
    if (Boolean.getBoolean("apksim.logcat")) org.robolectric.shadows.ShadowLog.stream = System.err;
    // A phone or tablet has a status bar and gesture navigation, so the app gets their insets as on a device.
    DeviceControls.applySystemUi(Device.current());
    Timing.detail("host-setup");
    app = RuntimeEnvironment.getApplication();
    Timing.detail("got-application");
    useDeviceGestureThresholds(app);
    // MediaCodec decoders (VideoToolbox / AudioToolbox) install lazily on first MediaCodec / MediaCodecList use.
    w = app.getResources().getDisplayMetrics().widthPixels;
    h = app.getResources().getDisplayMetrics().heightPixels;
    hw = new HwRenderer(app, w, h);
    controls = new DeviceControls(app, stack, w, h, this::resizeDisplay);
    // A folding device starts in its natural orientation, as a `device` switch to it leaves the display: Robolectric
    // counts a display wider than tall (the Galaxy Z TriFold's inner one) as ROTATION_90, which turned its skin's cutout
    // half a turn (SkinShape reads the framework's rotation).
    if (Fold.spec(Device.current()) != null) {
      org.robolectric.Shadows.shadowOf(app.getSystemService(android.view.WindowManager.class).getDefaultDisplay()).setRotation(0);
    }
    recorder = new FlightRecorder(app, stack, controls);
    controls.showTitle();
    Timing.detail("controls");

    boolean background = AppInfo.noActivity();
    // apksim replay BUNDLE (docs/replay.md): the checkpoint's stack instead of the start activity.
    Replay replay = Replay.load();
    Replay.HostSide replaySide = replay == null ? null : replaySide();
    try {
      if (replay == null) {
        LaunchBroadcasts.send(app);  // --broadcast: after Application.onCreate, before the first activity
        // -Dapksim.deps: the app's start (launch to here) is a span of its own, kept for `deps start` (crawl.py
        // --record-deps, docs/crawl.md); the first activity's span begins now.
        if (dev.apksim.dex.Probes.ON) dev.apksim.dex.Probes.endStartSpan();
        // --no-activity: the process alone. An activity comes when the system hands it an intent (`system deliver`).
        if (!background) start(System.getProperty("apksim.startActivity"), startIntent());
      } else {
        try {
          replay.restore(app, stack, controls);
        } catch (IllegalStateException | java.io.IOException e) {
          System.err.println("[apksim] replay: cannot start: " + e.getMessage());
          exit(2, "the replay could not start");
          return;  // exit halts the process; nothing below may run if it ever returns
        }
      }
    } catch (Throwable crash) {
      Crashes.mainThreadDied(crash);  // returns only with -Dapksim.crashes=log, and no activity started to keep running
      throw crash;
    }
    Timing.mark("activity-resumed");
    // (Not with --no-autofill: `apksim serve` instances must never sign anyone in with the owner's credentials.)
    autofill = Boolean.getBoolean("apksim.noAutofill") ? null
        : Autofill.load(Path.of(System.getProperty("apksim.cacheRoot")), System.getProperty("apksim.package"));

    ShadowLooper looper = shadowOf(Looper.getMainLooper());
    idleSleep = Boolean.parseBoolean(System.getProperty("apksim.idleSleep", "true"));
    wakeHandler = new android.os.Handler(Looper.getMainLooper());
    long lastInput = 0;
    long last = System.nanoTime();
    clockBaseMs = SystemClock.uptimeMillis();
    clockBaseNanos = last;
    ShadowRealSleep.takeMainAdvancedMs();  // the standby's warm-up, or the app's start before the loop: real time
    firstFrame = true;
    boolean closed = false;
    long emptySince = 0;
    while (!closed) {
      try {
        turnWakes = wakeCount.get();  // a wake from here on cuts this turn's idleWait short
        Watchdog.turn();  // the ANR watchdog: this thread answers (--anr-timeout)
        long framesAtTurnStart = frames;
        if (lastIdleSleepMs > 0) {
          // Catch the simulated clock up to the time elapsed in idleWait before input, TimeTick or `stats` reads it.
          last += ShadowRealSleep.takeMainAdvancedMs() * 1_000_000L;
          long catchMs = Math.min((System.nanoTime() - last) / 1_000_000L, lastIdleSleepMs + MAX_CATCH_UP_MS);
          lastIdleSleepMs = 0;
          if (catchMs > 0) {
            last += catchMs * 1_000_000L;
            looper.idleFor(Duration.ofMillis(catchMs));
          }
        }
        long start = System.nanoTime();
        // About one event per 8 ms: a gesture needs time and looper turns between its events, or the app's
        // gesture detectors see no movement. Real mouse input rarely hits this limit.
        // A timed drag's move goes out on every turn 4 ms on: while one runs the loop turns at each vsync (pace), and the
        // move just before the vsync's frame is the one the frame shows, as a device consumes batched touch input in it.
        // Any other event 7 ms on, not 8: turns at vsyncs come 8.3 ms apart give or take a wakeup's jitter, and at 8 one
        // that came at 7.9 ms skipped its event (a fling's touch phase then missed vsyncs); idle turns are 2 ms polls,
        // which reach 8 ms either way.
        // A replayed event goes out at its recorded time, ahead of the spacing below (the recording kept its own).
        SimWindow.Event replayed = replay != null ? replay.next(!firstFrame, replaySide) : null;
        if (replayed != null || start - lastInput >= (OFF_VSYNC_FRAMES ? 8_000_000L : drag != null ? 4_000_000L : 7_000_000L)) {
          SimWindow.Event e = replayed != null ? replayed : nextInput(start);
          if (e != null) {
            lastInput = start;
            if (e.type() == SimWindow.COMMAND) {
              menuCommand((int) e.x());
            } else if (e.type() == SimWindow.RESIZE) {
              FlightRecorder.input(e, SystemClock.uptimeMillis());
              controls.windowResized((int) e.x(), (int) e.y(), e.value() != 0);
            } else if (e.type() == SimWindow.BACK && controls.backClosesKeyboard()) {
              // Back put the software keyboard away; the app does not see it, but its IME insets change, so a replay
              // presses it too.
              FlightRecorder.input(e, SystemClock.uptimeMillis());
            } else if (!controls.hidden()) {
              closed = dispatch(e);
            } else if (e.type() == SimWindow.UP) {
              controls.show();  // a click on the home or lock screen brings the app back
            } else {
              closed = e.type() == SimWindow.CLOSE;
            }
          }
        }
        if (autofill != null) autofill.tick(Host::rootViews);
        controls.tick();
        recorder.tick(!firstFrame, frames + dev.apksim.video.VideoSurfaces.publishedCount());
        SlotDevice.tick();
        TimeTick.tick(app);
        Control.Pending cmd;
        while ((cmd = Control.QUEUE.poll()) != null) {
          // Logged so a scripted session can be followed afterwards. Not each move of a drag (a browser sends one per
          // frame) or the redraws a stream asks for, and not what is typed (passwords, pasted tokens): only its length.
          String shown = cmd.args[0].equals("type") ? "type (" + (String.join(" ", cmd.args).length() - 5) + " characters)"
              : cmd.args[0].equals("autofill") && cmd.args.length > 2 && cmd.args[1].equals("fill") ? "autofill fill (" + cmd.args[2].length() + " characters)"
              : cmd.args[0].equals("type64") ? "type64 (" + (cmd.args.length > 1 ? cmd.args[1].length() : 0) + " Base64 characters)"
              : cmd.args[0].equals("devpush") && cmd.args.length > 1 ? "devpush " + cmd.args[1] + " (" + (cmd.args.length > 2 ? cmd.args[2].length() : 0) + " characters)"
              : cmd.args[0].equals("system") && cmd.args.length > 2 && (cmd.args[1].equals("deliver") || cmd.args[1].equals("result") || cmd.args[1].equals("bind") || cmd.args[1].equals("broadcast"))
                  ? String.join(" ", java.util.Arrays.copyOf(cmd.args, cmd.args.length - 1)) + " (" + cmd.args[cmd.args.length - 1].length() + " characters)"  // an intent's extras
              : String.join(" ", cmd.args);
          if (!(cmd.args[0].equals("touch") && cmd.args.length > 1 && cmd.args[1].equals("move")) && !cmd.args[0].equals("redraw") && !cmd.args[0].equals("vsync")) System.err.printf("[apksim] control %tT %s%n", System.currentTimeMillis(), shown);
          if (cmd.args[0].equals("settle")) {
            // Answered later, from the loop, once the UI is quiet (or it gives up).
            Settle next;
            try {
              next = new Settle(cmd);
            } catch (NumberFormatException ex) {
              cmd.finish("error: usage: settle [MAX_MS] [QUIET_MS] [HORIZON_MS]: " + ex.getMessage());
              continue;
            }
            if (settle != null) settle.pending.finish("error: replaced by another settle");
            settle = next;
            continue;
          }
          if (cmd.args[0].equals("wait-tree")) {
            // In-process waypoint wait: waits until the accessibility tree changes and stabilizes (or settles / times out)
            // and returns `activity\x1dtree` in one round-trip, avoiding client-side ui-tree polling loops.
            long maxMs = 1500;
            try {
              if (cmd.args.length > 1) maxMs = Long.parseLong(cmd.args[1]);
            } catch (NumberFormatException ex) {
              cmd.finish("error: usage: wait-tree [MAX_MS]: " + ex.getMessage());
              continue;
            }
            if (waitTree != null) waitTree.pending.finish("error: replaced by another wait-tree");
            waitTree = new WaitTree(cmd, maxMs, stack.isEmpty() ? "" : Nodes.tree(AccessibleWindows.reported(rootViews()), false));
            continue;
          }
          String reply;
          boolean hostOwned = Watchdog.hostOwned(cmd.args[0]);
          if (hostOwned) Watchdog.hold();
          try {
            reply = runCommand(cmd.args);
          } catch (Crashes.AppCrash crash) {
            // App code threw in a transition the command ran: a crash, as on a device (below). Answered first, so the
            // client sees why (and, with -Dapksim.crashes=log, is not left waiting).
            cmd.finish("error: app crashed: " + crash.getCause());
            throw crash;
          } catch (Exception ex) {
            // A bad command (or one the framework rejects) is an answer, not a crash of the app.
            ex.printStackTrace();
            reply = "error: " + ex;
          } finally {
            if (hostOwned) Watchdog.release();
          }
          cmd.finish(reply);
        }
        // Robolectric's looper clock moves in whole milliseconds and drops any fraction, so advance only
        // by whole milliseconds and leave the remainder for next time, or simulated time runs slow.
        // Time a main-thread SystemClock.sleep already gave the clock (ShadowRealSleep) is not given again.
        last += ShadowRealSleep.takeMainAdvancedMs() * 1_000_000L;
        long availableMs = (System.nanoTime() - last) / 1_000_000;
        long nowMs = SystemClock.uptimeMillis();
        long stepMs = availableMs;
        boolean boosting = fastTransitionMs > 0 && !firstFrame && pendingScript.isEmpty() && drag == null;
        if (boosting) {
          List<View> preRoots = rootViews();
          if (ShadowChoreographer.getNextVsyncTimeNanos() != 0 || needsFrame(preRoots) || dueMessage(nowMs + 300) != null) {
            stepMs = Math.min(40L, fastTransitionMs);
            fastTransitionMs -= stepMs;
            last = System.nanoTime();
          } else {
            fastTransitionMs = 0;
            boosting = false;
          }
        }
        if (!boosting && ShadowChoreographer.getNextVsyncTimeNanos() != 0) {
          if (frameAtNanos == 0 && !firstFrame && !OFF_VSYNC_FRAMES) {
            // A vsync asked for since the last frame ran (by input dispatched above, or a message): it waits for the
            // display's next one, as one asked for during a frame does (pace). Before, it ran at once: a timed drag's
            // moves go out every 8 ms of real time, out of step with the display, and drew ~165 frames a second.
            long at = followsDisplay() ? vsyncFrameAt(System.nanoTime()) : -1;
            if (at >= 0) frameAtNanos = at;
          }
          if (frameAtNanos != 0) {
            // Following the display: the frame waits for its vsync, then the clock catches up to now.
            if (System.nanoTime() < frameAtNanos) stepMs = 0;
          } else if (effectiveGridHz() < 120 && !firstFrame) {
            // Under a frame rate cap the clock follows real time, and the Choreographer's frame delay (the cap's interval,
            // applyFrameDelay) spaces the frames: moving the clock only to the cap's grid lines froze uptime between
            // frames, so at 1 fps one turn jumped a second, running a tap's long-press timeout before its UP.
          } else {
            // Something is animating. Like a display's vsync, frames happen on a fixed grid, so while one
            // is wanted the clock moves only to grid lines: to the latest that has passed, dropping
            // any others, as a device does under load.
            // (On the 120 Hz grid: under a cap only the first frame comes here.)
            long passed = lineAtOrBefore(nowMs + availableMs, 120);
            stepMs = passed > nowMs ? passed - nowMs : 0;
            // The first frame does not wait for a grid line: nothing is on screen yet to keep in step with. The clock
            // runs up to one frame ahead of real time, and waits for it afterwards (last is then in the future).
            if (firstFrame && stepMs == 0) stepMs = lineAtOrBefore(nowMs, 120) + 1000 / 120 + 1 - nowMs;
          }
        }
        long looperStart = System.nanoTime();
        long vsyncDue = ShadowChoreographer.getNextVsyncTimeNanos();
        if (!firstFrame && gridHz() < 120) {
          if (postInputFrames > 0 || fastTransitionMs > 0) ShadowChoreographer.setFrameDelay(Duration.ofMillis(1));
          else alignFrameDelay();
        }
        if (!boosting && availableMs > MAX_CATCH_UP_MS) {
          // A long stall: time spent stalled is not replayed.
          last += (availableMs - MAX_CATCH_UP_MS) * 1_000_000;
          stepMs = Math.min(stepMs, MAX_CATCH_UP_MS);
        }
        if (stepMs > 0) {
          if (!boosting) last += stepMs * 1_000_000;
          looper.idleFor(Duration.ofMillis(stepMs));
        } else {
          looper.idle();
        }
        looperNanos += System.nanoTime() - looperStart;
        updateActivityStack();
        if (stack.isEmpty()) {
          if (Inspect.wanted()) Inspect.serve(rootViews(), false, false, 0, w, h, null);  // answered, with no windows
          // The last activity finished. A device's process lingers, and a hand-off that finished first may start the
          // next activity from a posted message or a coroutine: the app runs on for a moment before apksim ends.
          if (emptySince == 0) emptySince = System.nanoTime();
          if (!background) {
            if (System.nanoTime() - emptySince >= Exits.LINGER_MS * 1_000_000L) break;
            pace(last, false);
            continue;
          }
          // Started with no activity (--no-activity), it is a process a device keeps for its services and providers:
          // it stays, before its first activity and after its last, until it is told to quit. Nothing on screen is
          // the state it is in, not a moment between two activities: a `settle` or a `wait-tree` is answered as for
          // an app with no window, and it sleeps until a message is due or something arrives (idleWait), where the
          // moment's 2 ms poll would go on for as long as it runs.
          if (settle != null) {
            settle.pending.finish("none");
            settle = null;
          }
          if (waitTree != null) {
            waitTree.pending.finish("none");
            waitTree = null;
          }
          boolean nothing = drag == null && pendingScript.isEmpty() && Control.QUEUE.isEmpty() && !Inspect.wanted()
              && System.nanoTime() - lastInput > IDLE_AFTER_INPUT_NANOS;
          memory.tick(nothing, false, hw);
          pace(last, idleSleep && nothing);
          continue;
        }
        emptySince = 0;
        lastFinished = null;  // only the exit line needs it, once nothing is left
        List<View> roots = rootViews();
        syncWindowPositions(roots);
        // A frame is drawn at a vsync (the Choreographer's, which this turn ran) or when none is pending (a window dirtied
        // outside a traversal: a TextureView's picture). Not on a turn between: input dispatched at a turn's start
        // dirties the window at once, and drawing it then drew a frame the pending vsync drew again (a slow drag drew
        // ~170 frames a second at 120 Hz, the rest replaced before the display showed them), as a device never does:
        // its input is handled in the vsync's frame.
        boolean ranVsync = vsyncDue != 0 && SystemClock.uptimeMillis() * 1_000_000L >= vsyncDue;
        boolean offVsync = !firstFrame && !ranVsync && ShadowChoreographer.getNextVsyncTimeNanos() != 0;
        // Its display vsync is used: the next vsync asked for waits for the display's next one (above).
        if (ranVsync && !OFF_VSYNC_FRAMES) frameAtNanos = 0;
        boolean want = !controls.hidden() && (firstFrame ? laidOut(roots) : needsFrame(roots) && capAllowsFrame());
        if (want && offVsync && !OFF_VSYNC_FRAMES) heldForVsync++;
        else if (want) {
          if (offVsync) offVsyncFrames++;
          render(roots);
          if (firstFrame) {
            firstFrame = false;
            Watchdog.firstFrameDrawn();
            AppClasses.onFirstFrame();
            applyFrameDelay(false);
            Timing.mark("first-frame");
            Standby.spawnNextSoon();
            NativeMemory.start();
            String shot = System.getProperty("apksim.screenshot");
            if (shot != null) saveFrame(shot, false);
            if (Boolean.getBoolean("apksim.exitAfterFirstFrame")) {
              Timing.done();
              exit(0, "--exit-after-first-frame");
            }
          }
        }
        // A `ui tree` asked for from the control channel is captured here, after this turn's frame: the main thread has
        // the rest of the frame interval for it (Inspect).
        if (Inspect.wanted()) {
          Inspect.serve(roots, frames != framesAtTurnStart, !firstFrame && ShadowChoreographer.getNextVsyncTimeNanos() != 0,
              System.nanoTime() - looperStart, w, h, stack.peek().get().getClass().getName());
        }
        if (settle != null) settle.roots = roots;
        if (settle != null && settle.check(firstFrame ? "no first frame yet" : busy(looper, roots),
            !firstFrame && pendingScript.isEmpty() && drag == null,
            looper.isIdle() && !anyNeedsLayout(roots))) settle = null;
        if (waitTree != null && waitTree.check(roots,
            !firstFrame && pendingScript.isEmpty() && drag == null,
            looper.isIdle() && !anyNeedsLayout(roots))) waitTree = null;
        // Nothing to do until a message is due or something arrives: sleep (idleWait) rather than poll every 2 ms.
        boolean still = !firstFrame && settle == null && waitTree == null && drag == null && pendingScript.isEmpty()
            && System.nanoTime() - lastInput > IDLE_AFTER_INPUT_NANOS && Control.QUEUE.isEmpty() && !Inspect.wanted()
            && (controls.hidden() || !needsFrame(roots));
        // A replay's journal has its next event due at a time of its own, which idleWait does not know: no idle sleep
        // until it is done (a sleep of up to IDLE_SLEEP_MAX_MS would delay events recorded closer together than that).
        boolean quiet = idleSleep && still && (replay == null || replay.done());  // -Dapksim.idleSleep=false: the 2 ms poll, but Host.Memory still sees stillness
        // Not a turn that drew or has a frame coming: render() has cleared the dirty flags quiet reads, so a screen that
        // animates without input would otherwise count as still.
        memory.tick(still && frames == framesAtTurnStart && ShadowChoreographer.getNextVsyncTimeNanos() == 0, firstFrame, hw);
        if (!firstFrame || ShadowChoreographer.getNextVsyncTimeNanos() == 0) pace(last, quiet);
      } catch (Throwable crash) {
        // App code (a posted Runnable, input, a lifecycle callback, a draw) threw out of the main looper: on a
        // device the main thread dies with it (Crashes). Returns only with -Dapksim.crashes=log.
        Crashes.mainThreadDied(crash);
      }
    }
    exit(0, closed ? "the window was closed (or Cmd+Q)" : Exits.lastActivityFinished(lastFinished));
  }

  // ---------------------------------------------------------------- settle: the idle signal for screenshots

  /** The `settle` waiting for the UI to go quiet, if any. Main thread only. */
  private Settle settle;

  /** The `wait-tree` waiting for a post-tap UI transition, if any. Main thread only. */
  private WaitTree waitTree;

  private final class WaitTree {
    final Control.Pending pending;
    final long started = System.nanoTime();
    final long deadline;
    final String initialBody;
    long lastCheck = 0;
    long lastFrameChecked = -1;
    String lastChangedBody = null;
    long changedAt = 0;

    WaitTree(Control.Pending pending, long maxMs, String initialBody) {
      this.pending = pending;
      this.deadline = started + maxMs * 1_000_000L;
      this.initialBody = initialBody;
    }

    boolean check(List<View> roots, boolean inputDone, boolean layoutIdle) {
      long now = System.nanoTime();
      if (now >= deadline) {
        return reply(roots);
      }
      if (!inputDone) return false;
      // Only sample when layout is idle and either a new frame rendered or 16 ms elapsed since last check.
      if (!layoutIdle) return false;
      if (lastCheck != 0 && frames == lastFrameChecked && (now - lastCheck) < 16_000_000L) return false;
      lastCheck = now;
      lastFrameChecked = frames;
      if (stack.isEmpty()) {
        pending.finish("none");
        return true;
      }
      boolean quietVsync = ShadowChoreographer.getNextVsyncTimeNanos() == 0;
      String body = Nodes.tree(AccessibleWindows.reported(roots), false);
      if (!body.equals(initialBody)) {
        // When no animation frame is pending and layout is idle, the transition is already settled.
        if (quietVsync) {
          return finishWith(body);
        }
        if (body.equals(lastChangedBody) && (now - changedAt) >= 20_000_000L) {
          return finishWith(body);
        }
        if (!body.equals(lastChangedBody)) {
          lastChangedBody = body;
          changedAt = now;
        }
        return false;
      }
      // If UI never changed and layout + vsync are idle after 35 ms (or 75 ms if animating), return current tree.
      long idleLimit = quietVsync ? 35_000_000L : 75_000_000L;
      if ((now - started) >= idleLimit) {
        return finishWith(body);
      }
      return false;
    }

    private boolean reply(List<View> roots) {
      if (stack.isEmpty()) {
        pending.finish("none");
        return true;
      }
      return finishWith(Nodes.tree(AccessibleWindows.reported(roots), false));
    }

    private boolean finishWith(String body) {
      String act = stack.peek().get().getClass().getName();
      settledTreeFrame = frames;
      settledTreeAct = act;
      settledTreeBody = body;
      pending.finish(act + "\u001d" + body);
      return true;
    }
  }

  /**
   * `settle [MAX_MS] [QUIET_MS] [HORIZON_MS]`: answers once the UI has been quiet for QUIET_MS (default 200) of real
   * time, no frame rendered meanwhile, or with an error after MAX_MS (default 10000) saying what was still busy.
   * Quiet: see {@link #busy}. Messages due later than HORIZON_MS (default 1000) of simulated time do not count, so a
   * 5 s auto-dismiss does not hold a screenshot up. docs/snapshots.md.
   */
  private final class Settle {
    final Control.Pending pending;
    final long start = System.nanoTime();
    final long maxNanos;
    final long quietNanos;
    final long horizonMs;
    /** Optional tree-stability fast exit for endlessly animating screens (`settle MAX QUIET HORIZON tree TREE_MS`). */
    final long treeQuietNanos;
    long startFrames = frames;
    long quietSince;
    long framesAtQuiet;
    long lastTreeSampleNanos;
    long lastTreeSampleFrames = -1;
    long treeStableSince;
    String lastTreeAct;
    String lastTreeBody;
    String lastTreeSig;
    String reason = "";
    /** Uptime (ms) from which a vsync has been pending with no frame drawn, 0 when none is (issue 612). */
    long vsyncIdleSince;
    long vsyncIdleFrames;
    /** A frame loop that draws nothing was ignored (HORIZON_MS of pending vsyncs, no frame): said in the answer. */
    boolean idleFrameLoop;
    /** The windows of the last loop turn, to name what wants a frame when the answer is given. */
    List<View> roots = List.of();

    Settle(Control.Pending p) {
      pending = p;
      String[] a = p.args;
      maxNanos = (a.length > 1 ? Long.parseLong(a[1]) : 10_000) * 1_000_000L;
      quietNanos = (a.length > 2 ? Long.parseLong(a[2]) : 200) * 1_000_000L;
      horizonMs = a.length > 3 ? Long.parseLong(a[3]) : 1000;
      treeQuietNanos = (a.length > 4 && a[4].equals("tree"))
          ? (a.length > 5 ? Long.parseLong(a[5]) : 150) * 1_000_000L : 0L;
    }

    /** Called every loop turn with what keeps the UI busy (null when nothing does); true once answered. */
    boolean check(String busy, boolean inputDone, boolean layoutIdle) {
      long now = System.nanoTime();
      if (busy == null && quietSince != 0 && frames != framesAtQuiet) busy = "a frame was drawn";
      if (busy != null) {
        reason = busy;
        quietSince = 0;
        if (treeQuietNanos > 0) {
          if (!inputDone) {
            // While input/drag is still running, keep resetting so we wait for post-input frames and stability.
            startFrames = frames;
            lastTreeSig = null;
            lastTreeSampleFrames = -1;
            treeStableSince = 0;
          } else if (frames > startFrames && (FRAME_WANTED.equals(busy) || "a window needs drawing".equals(busy))) {
            // Only re-walk Nodes.tree when a new frame has rendered since the last sample (or on the first sample).
            // Finite delayed messages (e.g. a one-shot Handler post) are left to finish normally so static screens
            // still report settled=true.
            boolean needSample = lastTreeSig == null || (frames != lastTreeSampleFrames && now - lastTreeSampleNanos >= 20_000_000L);
            if (needSample) {
              lastTreeSampleNanos = now;
              lastTreeSampleFrames = frames;
              String act = stack.isEmpty() ? "none" : stack.peek().get().getClass().getName();
              String body = Nodes.tree(AccessibleWindows.reported(roots), false);
              String sig = act + "\n" + body;
              if (sig.equals(lastTreeSig)) {
                lastTreeAct = act;
                lastTreeBody = body;
              } else {
                lastTreeAct = act;
                lastTreeBody = body;
                lastTreeSig = sig;
                treeStableSince = now;
              }
            }
            if (lastTreeSig != null && layoutIdle && now - treeStableSince >= treeQuietNanos
                && (frames == lastTreeSampleFrames || now - lastTreeSampleNanos < 20_000_000L)) {
              if (!rasterDirty) hw.withLatestFrame(b -> {});
              settledTreeFrame = frames;
              settledTreeAct = lastTreeAct;
              settledTreeBody = lastTreeBody;
              pending.finish("error: not settled after " + (now - start) / 1_000_000 + " ms (tree stable): " + busy);
              return true;
            }
          }
        }
      } else if (quietSince == 0) {
        quietSince = now;
        framesAtQuiet = frames;
      } else if (now - quietSince >= quietNanos) {
        if (!rasterDirty) hw.withLatestFrame(b -> {});  // the last frame's raster has finished: `shot` reads it
        pending.finish("settled in " + (now - start) / 1_000_000 + " ms"
            + (idleFrameLoop ? " (a frame loop runs that draws nothing: a Compose Popup polling its position, say)" : "") + (controls.hidden() ? " (app in background: `resume` brings it back)" : ""));
        return true;
      }
      if (now - start > maxNanos) {
        // Nothing was busy, but the quiet window did not fit before MAX_MS: say so rather than an empty reason.
        String why = FRAME_WANTED.equals(reason) ? reason + frameWantedBy(roots) : !reason.isEmpty() ? reason : "quiet for " + (quietSince == 0 ? 0 : (now - quietSince) / 1_000_000)
            + " of " + quietNanos / 1_000_000 + " ms";
        pending.finish("error: not settled after " + (now - start) / 1_000_000 + " ms: " + why
            + (controls.hidden() ? " (app in background: `resume` brings it back)" : ""));
        return true;
      }
      return false;
    }
  }

  private static boolean anyNeedsLayout(List<View> roots) {
    for (View r : roots) {
      if (HwRenderer.drawn(r) && r.isLayoutRequested()) return true;
    }
    return false;
  }

  private static final String FRAME_WANTED = "a frame is wanted";

  /** What keeps the UI from being quiet for a screenshot, or null. */
  private String busy(ShadowLooper looper, List<View> roots) {
    if (!pendingScript.isEmpty() || drag != null) return "input queued";
    if (ShadowChoreographer.getNextVsyncTimeNanos() != 0) {
      // A vsync pending is a frame wanted, unless vsyncs have kept coming for HORIZON_MS without drawing anything: a
      // loop that asks every frame and draws nothing (Compose's Popup polls its anchor's position; a device renders
      // 0 frames there too). A dirty window or a pending layout is still checked below (issue 612). An animation
      // that draws resets the count; one whose start is more than HORIZON_MS away counts as quiet, as a due message does.
      long up = SystemClock.uptimeMillis();
      if (settle.vsyncIdleSince == 0 || frames != settle.vsyncIdleFrames) {
        settle.vsyncIdleSince = up;
        settle.vsyncIdleFrames = frames;
        settle.idleFrameLoop = false;
      }
      if (up - settle.vsyncIdleSince < Math.max(1, settle.horizonMs)) return FRAME_WANTED;
      settle.idleFrameLoop = true;
    } else {
      settle.vsyncIdleSince = 0;
      settle.idleFrameLoop = false;
    }
    // Behind the home screen nothing is drawn (the loop makes no frames), so a window that differs from the last
    // frame's would stay "needing drawing" until a `resume` (issue 489).
    if (!controls.hidden() && needsFrame(roots)) return "a window needs drawing";
    for (View r : roots) {
      if (HwRenderer.drawn(r) && r.isLayoutRequested()) return "a window needs layout (" + r.getClass().getSimpleName() + ")";
    }
    if (!looper.isIdle()) return "the main looper has messages due";
    String due = dueMessage(SystemClock.uptimeMillis() + settle.horizonMs);
    return due == null ? null : "a message is due: " + due;
  }

  /**
   * What asks for the next frame, as far as it can be named, for `settle`'s answer: an indeterminate ProgressBar
   * spinning on a shown window, else the running animators (AnimationHandler's callbacks); "" when neither is found
   * (a View animation, a Scroller, Compose's frame clock). What is named may be one of several asking. Called once,
   * when a `settle` gives up.
   */
  private static String frameWantedBy(List<View> roots) {
    StringBuilder spinners = new StringBuilder();
    for (View r : roots) {
      if (r.isShown()) spinners(r, spinners);
    }
    if (spinners.length() > 0) return ": a spinning ProgressBar" + spinners;
    try {
      List<?> callbacks = ReflectionHelpers.getField(android.animation.AnimationHandler.getInstance(), "mAnimationCallbacks");
      java.util.Map<String, Integer> kinds = new java.util.TreeMap<>();
      for (Object c : callbacks) {
        if (c == null) continue;
        String kind = c.getClass().getSimpleName();
        if (c instanceof android.animation.ObjectAnimator o && o.getTarget() != null) {
          kind += " on " + o.getTarget().getClass().getSimpleName() + (o.getPropertyName() == null ? "" : "." + o.getPropertyName());
        }
        kinds.merge(kind, 1, Integer::sum);
      }
      if (kinds.isEmpty()) return "";
      StringBuilder b = new StringBuilder(": animators running:");
      kinds.forEach((k, n) -> b.append(' ').append(k).append(n > 1 ? " x" + n : "").append(','));
      b.setLength(b.length() - 1);
      return b.toString();
    } catch (RuntimeException e) {
      return "";
    }
  }

  private static void spinners(View v, StringBuilder out) {
    if (v.getVisibility() != View.VISIBLE) return;
    if (v instanceof android.widget.ProgressBar p && p.isIndeterminate()
        && p.getIndeterminateDrawable() instanceof android.graphics.drawable.Animatable a && a.isRunning()) {
      String id = "";
      try {
        if (p.getId() != View.NO_ID) id = "#" + p.getResources().getResourceEntryName(p.getId());
      } catch (RuntimeException e) {
        // an id with no name
      }
      int[] at = new int[2];
      p.getLocationOnScreen(at);
      out.append(' ').append(id.isEmpty() ? "" : id + " ").append("at ").append(at[0]).append(',').append(at[1]);
    } else if (v instanceof ViewGroup g) {
      for (int i = 0; i < g.getChildCount(); i++) spinners(g.getChildAt(i), out);
    }
  }

  /**
   * The first message on the main queue due by [until] (uptime ms) that can change what is on screen, described, or
   * null. Some that never draw are skipped: ViewRootImpl's MSG_TOUCH_BOOST_TIMEOUT (39) and
   * MSG_CHECK_INVALIDATION_IDLE (40), frame-rate bookkeeping that reposts itself for a few seconds after touches and
   * drawing, and AnimationHandler's pauser, which pauses the animators of windows no longer visible a second after one
   * goes (every `restart`), and a focused EditText's caret blink (Editor$Blink, every 500 ms).
   */
  private static String dueMessage(long until) {
    try {
      android.os.Message m = ReflectionHelpers.getField(Looper.getMainLooper().getQueue(), "mMessages");
      long now = SystemClock.uptimeMillis();
      for (; m != null && m.getWhen() <= until; m = ReflectionHelpers.getField(m, "next")) {
        android.os.Handler target = m.getTarget();
        String handler = target == null ? "" : target.getClass().getName();
        if (m.getCallback() instanceof Sensors.Reg) continue;  // a sensor's tick: the next event, not work that changes the screen
        // A focused EditText's caret blink (every 500 ms): it redraws the caret alone, and counting it kept `settle` from
        // ever answering on a screen with a focused field (issue 479). Espresso counts the main looper idle despite it too.
        if (m.getCallback() != null && m.getCallback().getClass().getName().equals("android.widget.Editor$Blink")) continue;
        // AndroidX ProfileInstaller posts a delayed (~5 s) background write at startup; it never draws anything.
        if (m.getCallback() != null && m.getCallback().getClass().getName().startsWith("androidx.profileinstaller.ProfileInstallerInitializer")) continue;
        if ((m.what == 39 || m.what == 40) && handler.equals("android.view.ViewRootImpl$ViewRootHandler")) continue;
        if (m.what == 2 && handler.equals("android.view.Choreographer$FrameHandler") && m.obj != null
            && m.obj.getClass().getName().startsWith("android.animation.AnimationHandler$$Lambda")) continue;
        Object cb = m.getCallback();
        return "in " + (m.getWhen() - now) + " ms, " + (target == null ? "barrier" : target.getClass().getName())
            + (cb == null ? " what=" + m.what : " " + cb.getClass().getName()) + (m.obj == null ? "" : " " + m.obj.getClass().getName());
      }
      return null;
    } catch (RuntimeException e) {
      return "unreadable queue: " + e;
    }
  }

  /** The sign-in for this app (`work/autofill`, or `autofill fill`'s), or null: none saved, or --no-autofill. */
  private Autofill autofill;

  /**
   * `restart [URL]`: every activity finished and destroyed (ViewModels cleared), then the start activity (--activity,
   * else the launcher one) started again with no saved state, or with URL the app's activity for that ACTION_VIEW intent. App statics, the
   * Application and data persist. Screenshot tests start every screen this way, so none sees what another left.
   */
  private String restart(String url) throws Exception {
    String pkg = System.getProperty("apksim.package");
    // Started with no activity (--no-activity), it has none to start again: only a URL names one.
    if (url == null && System.getProperty("apksim.startActivity") == null) {
      return "error: the app was started with no activity (--no-activity): restart URL starts the one that handles URL";
    }
    Intent intent = url == null ? startIntent() : null;
    if (url != null) {
      // Resolved first: with no activity left the process would end.
      intent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(pkg);
      android.content.pm.ResolveInfo r = app.getPackageManager().resolveActivity(intent, 0);
      if (r == null || r.activityInfo == null) return "error: no activity in " + pkg + " handles " + url;
      intent.setComponent(new ComponentName(pkg, r.activityInfo.name));  // an alias stays the alias (see start)
    }
    String name = intent.getComponent().getClassName();
    if (controls.hidden()) controls.show();
    while (shadowOf(app).getNextStartedActivity() != null) {
      // Starts not yet acted on belong to the activities being dropped.
    }
    ActivityController<? extends Activity> top = stack.peek();
    Crashes.app(() -> {
      if (top != null) top.pause().stop();
      while (!stack.isEmpty()) destroyActivity(stack.pop());
    });
    controls.results().clear();
    pendingScript.clear();
    drags.clear();
    drag = null;
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    // -Dapksim.deps: the old stack's teardown is not the new screen's (docs/crawl-deps-spike.md): a new span begins here.
    if (dev.apksim.dex.Probes.ON) dev.apksim.dex.Probes.command(new String[] {"deps", "reset"});
    settledTreeFrame = -1;
    start(name, intent);
    if (gridHz() < 120) postInputFrames = 4;
    if (Boolean.getBoolean("apksim.fastTransitions")) fastTransitionMs = 220;
    return "ok, " + AppInfo.activityClass(name);
  }

  /**
   * The last line of the frame grid at or before this time. Line k falls on k * 1000 / hz ms, rounded down: at 120 Hz
   * 8, 16, 25, 33... Rounding ms * hz / 1000 down is not its inverse (8 ms gives 0.96, line 0), and the loop used to
   * take the line it stood on for the one before it: it waited for a line already passed and spun until the next,
   * a core busy for as long as anything animated on the grid (headless, hidden windows, under a cap).
   */
  static long lineAtOrBefore(long ms, long hz) {
    long k = ms * hz / 1000;
    if ((k + 1) * 1000 / hz <= ms) k++;
    return k * 1000 / hz;
  }

  /** The first line of the frame grid after this time. */
  static long lineAfter(long ms, long hz) {
    long k = ms * hz / 1000 + 1;
    if (k * 1000 / hz <= ms) k++;
    return k * 1000 / hz;
  }

  /**
   * The Choreographer's frame delay: how long after a frame is asked for its vsync comes. 1 ms (Host's own grid paces
   * frames, and the first frame comes at once), or under a frame rate cap whatever puts that vsync on the next line of
   * the cap's grid, as an N Hz display's would be: so the clock follows real time while frames come N a second on
   * average and never faster. A fixed delay of the interval ran slow (each frame is asked for when the last one ran,
   * a little after its vsync: 56 fps at a cap of 60, 85 at 101), and rounded down ran fast (16 ms at 60: 62.5 fps).
   * Set every loop turn under a cap ({@link #alignFrameDelay}).
   */
  static void applyFrameDelay(boolean beforeFirstFrame) {
    if (beforeFirstFrame || gridHz() >= 120) {
      ShadowChoreographer.setFrameDelay(Duration.ofMillis(1));
    } else {
      alignFrameDelay();
    }
  }

  /**
   * Under a cap: a frame asked for next is asked for during the pending vsync's frame, at its time, or with none pending
   * about now; its vsync then falls on the grid line after that.
   */
  private static void alignFrameDelay() {
    long pending = ShadowChoreographer.getNextVsyncTimeNanos();
    long nowMs = SystemClock.uptimeMillis();
    long askedMs = pending != 0 ? Math.max(nowMs, (pending + 999_999) / 1_000_000) : nowMs;
    ShadowChoreographer.setFrameDelay(Duration.ofMillis(Math.max(1, lineAfter(askedMs, gridHz()) - askedMs)));
  }

  /** No frame drawn yet. Main thread only. */
  private boolean firstFrame = true;

  /** {@link #vsyncFrameAt}'s 120 Hz budget: no frame starts at a vsync much before this. */
  private static long frameBudgetNanos;

  /**
   * When the next frame starts on the display's vsyncs (just after one, VSYNC_SLACK_NANOS), or -1 without vsyncs. At
   * most 120 a second, as the app's 120 Hz device draws: on a faster display (a 144 or 240 Hz monitor, the window's or
   * a viewer's in a tab) a vsync before the 120 Hz budget is skipped for the next, every other one at 240 Hz and an
   * average of 120 at 144. Before, every vsync drew a frame: 240 a second, twice the work.
   */
  private static long vsyncFrameAt(long now) {
    long until = SimWindow.untilVsync();
    if (until < 0) return -1;
    long at = now + until;
    long period = SimWindow.vsyncPeriodNanos();
    // Any display faster than 120 Hz (125 Hz too), not one a hair fast by its measure: 120 Hz reported as 8333 us
    // (120.005 Hz) would otherwise build up a skipped frame every ~12 s. Up to 120.3 Hz draws at the display's rate.
    if (period > 0 && period < FRAME_NANOS - 20_000L) {
      while (at < frameBudgetNanos - 500_000L) at += period;
      frameBudgetNanos = Math.max(frameBudgetNanos, at - FRAME_NANOS) + FRAME_NANOS;  // idle: the budget starts again
    }
    return at + VSYNC_SLACK_NANOS;
  }

  /** Whether frames follow the display's vsync (when it has one: SimWindow.untilVsync), not Host's own grid. */
  private static boolean followsDisplay() {
    return FOLLOW_DISPLAY && gridHz() >= 120;
  }

  private long effectiveGridHz() {
    return (postInputFrames > 0 || fastTransitionMs > 0) ? 120L : gridHz();
  }

  /** Sleeps until the next vsync (the display's, or a grid line) if a frame is wanted, or briefly if nothing is animating. */
  private void pace(long clockSynced, boolean quiet) {
    Watchdog.idle();  // parked below: a message, a vsync or input ends it
    try {
      paceInner(clockSynced, quiet);
    } finally {
      Watchdog.turn();
    }
  }

  private void paceInner(long clockSynced, boolean quiet) {
    if (fastTransitionMs > 0 && !firstFrame && pendingScript.isEmpty() && drag == null) return;
    long wait = IDLE_POLL_NANOS;
    // Under a frame rate cap the grid paces frames, not the display (which would give its own rate).
    long hz = effectiveGridHz();
    // A timed drag wants a frame at every vsync (its next move), whether or not the app asked for one yet.
    boolean wanted = ShadowChoreographer.getNextVsyncTimeNanos() != 0 || drag != null && !OFF_VSYNC_FRAMES;
    if (followsDisplay() && wanted && SimWindow.untilVsync() >= 0) {
      // Just after the vsync, so the frame is ready well before the next one, where the screen shows it.
      long now = System.nanoTime();
      if (frameAtNanos == 0 || now >= frameAtNanos) frameAtNanos = Math.max(0, vsyncFrameAt(now));
      wait = frameAtNanos - now;
    } else if (wanted) {
      frameAtNanos = 0;
      long nowMs = SystemClock.uptimeMillis();
      if (hz < 120 && !firstFrame) {
        // Under a cap: until the vsync the frame delay put off (applyFrameDelay), but at most a 120 Hz interval, since
        // input and commands go out once a loop turn (a whole interval at 1 fps put a tap's DOWN and UP a second apart).
        long next = ShadowChoreographer.getNextVsyncTimeNanos();
        long vsyncMs = (next + 999_999) / 1_000_000;
        wait = next == 0 ? 1_000_000_000L / 120  // a drag's next move, with no frame asked for yet
            : Math.min(1_000_000_000L / 120, (vsyncMs - nowMs) * 1_000_000 - (System.nanoTime() - clockSynced));
      } else {
        long nextLine = lineAfter(nowMs, 120) + 1;
        wait = (nextLine - nowMs) * 1_000_000 - (System.nanoTime() - clockSynced);
      }
    }
    if (!wanted && quiet && idleWait(clockSynced)) return;
    if (wait > 50_000L && wakeCount.get() == turnWakes && Control.QUEUE.isEmpty()) LockSupport.parkNanos(wait);
  }

  private final Memory memory = new Memory();

  /**
   * Native memory, which HotSpot does not count towards collecting (ART does): Bitmaps, HWUI display lists and
   * renderers are freed only when a collection finds their Java objects, so a session's footprint climbed by hundreds of
   * MB and then dropped at a ~150 ms full collection wherever it fell, mid-scroll included (docs/plan.md, step 2). Here,
   * once the screen has been still for 2 s and the footprint has grown by -Dapksim.idleGcMB (256) since the last one, a
   * collection runs then (D2). When the Mac is short of memory, the scaled-bitmap caches go and a collection runs at
   * once (C4). Checked once a second.
   */
  private static final class Memory {
    private static final long GROWTH = Long.getLong("apksim.idleGcMB", 64) << 20;
    private static final boolean IDLE_GPU_TRIM = !"false".equals(System.getProperty("apksim.idleGpuTrim"));
    /** A still screen for this long is idle: the heap's unused pages go back to the system (HeapTrim). 0: never. */
    private static final long TRIM_AFTER_NANOS = Long.getLong("apksim.idleTrimMs", 3000) * 1_000_000L;
    private long busySince = System.nanoTime();
    private long nextCheck;
    private long baseline = -1;
    /** -1 until the first reading: pressure that was already there is not a change to answer. */
    private int lastPressure = -1;
    /** While idle, a footprint this far above what the last trim left is trimmed again, at most every 10 s. */
    private static final long RETRIM = 16 << 20;
    /** HeapTrim has been told this still period is idle. */
    private boolean trimmed;
    /** Whether the one-time post-startup full idle trim has run (compacts Tenured startup garbage and SoftRefs). */
    private boolean firstIdleDone;
    private long trimAt;
    /** The footprint the last trim left (read a second after it), -1 until then. */
    private long trimFloor = -1;

    /**
     * @param launching before the first frame: nothing is collected then (a full collection is 50-150 ms of the time
     *     to the first frame, and ran in nearly every launch on a Mac already at the warning level, which the first
     *     reading took for a rise). The level is read once, so a rise during the launch is answered after it.
     */
    void tick(boolean quiet, boolean launching, HwRenderer hw) {
      long now = System.nanoTime();
      if (!quiet) {
        busySince = now;
        if (trimmed) {
          trimmed = false;
          HeapTrim.busy();
        }
      } else if (!trimmed && TRIM_AFTER_NANOS > 0 && now - busySince > TRIM_AFTER_NANOS) {
        trimmed = true;
        trimAt = now;
        trimFloor = -1;
        if (IDLE_GPU_TRIM) trimGpuAndHwui(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, hw);
        boolean full = !firstIdleDone && !"false".equals(System.getProperty("apksim.idleFullTrim"));
        firstIdleDone = true;
        HeapTrim.idle(full);
      } else if (trimmed && IDLE_GPU_TRIM && hw != null && !hw.isSurfaceTrimmed()
          && TRIM_AFTER_NANOS > 0 && now - busySince > TRIM_AFTER_NANOS) {
        hw.trimIdleSurface();
      }
      if (now - nextCheck < 0) return;
      nextCheck = now + 1_000_000_000L;
      if (launching && lastPressure >= 0) return;
      int pressure = Footprint.pressure();
      boolean pressed = pressure > 1 && lastPressure == 1;
      lastPressure = pressure;
      if (launching) return;
      long fp = Footprint.bytes();
      if (fp < 0) return;
      if (baseline < 0) baseline = fp;
      if (trimmed) {
        // An idle app still allocates a little (timers, its own polling, a cache sweep), so eden's pages fill with
        // garbage again, slowly.
        if (trimFloor < 0) {
          if (now - trimAt > 1_500_000_000L) trimFloor = fp;
        } else if (fp - trimFloor > RETRIM && now - trimAt > 10_000_000_000L) {
          trimAt = now;
          trimFloor = -1;
          HeapTrim.idle();
        } else {
          trimFloor = Math.min(trimFloor, fp);
        }
      }
      boolean idleGrowth = GROWTH > 0 && now - busySince > 2_000_000_000L && fp - baseline > GROWTH;
      if (!pressed && !idleGrowth) {
        baseline = Math.min(baseline, fp);
        return;
      }
      if (pressed || IDLE_GPU_TRIM) {
        trimGpuAndHwui(pressed
            ? android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE
            : android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, hw);
      }
      long t0 = System.nanoTime();
      // A full collection whose end gives the heap's unused pages back to the system.
      HeapTrim.trim(true);
      if (!trimmed) HeapTrim.busy();  // in use (memory pressure mid-scroll): later collections leave the heap alone
      long after = Footprint.bytes();
      if (!Boolean.getBoolean("apksim.quiet")) {
        System.err.printf("[apksim] %s: collected in %d ms, footprint %d -> %d MB%n", pressed ? "memory pressure" : "idle",
            (System.nanoTime() - t0) / 1_000_000, fp >> 20, after >> 20);
      }
      // Native memory goes when the Cleaners run, just after: measured again from the next check.
      baseline = -1;
    }

    /**
     * Drops idle GPU bitmap/Metal target caches and asks HWUI to trim native caches. Foreground idle uses
     * {@code TRIM_MEMORY_UI_HIDDEN} (resources only, keeping the rendering context alive); memory pressure uses
     * {@code TRIM_MEMORY_COMPLETE}. Main thread only.
     */
    private static void trimGpuAndHwui(int hwuiLevel, HwRenderer hw) {
      dev.apksim.gpu.GpuBitmaps.trim();
      if (hw != null) hw.trimIdleSurface();
      android.graphics.HardwareRenderer.trimMemory(hwuiLevel);
    }
  }

  /** -Dapksim.idleSleep=false keeps the 2 ms poll when idle (A/B). */
  private static boolean idleSleep = true;
  /** Set while the main thread sleeps in idleWait; wake() clears it. */
  private static final java.util.concurrent.atomic.AtomicBoolean parked = new java.util.concurrent.atomic.AtomicBoolean();
  private static volatile android.os.Handler wakeHandler;
  private static final Runnable NOTHING = () -> {};
  private static final java.util.concurrent.atomic.AtomicLong wakeCount = new java.util.concurrent.atomic.AtomicLong();
  /** wakeCount when this loop turn began. Main thread only. */
  private long turnWakes;

  /**
   * Sleeps until the next main-queue message is due (at most IDLE_SLEEP_MAX_MS), returning early when another thread
   * posts to the main queue (Robolectric's poll wakes on an executable message: a worker's post, a coroutine resuming on
   * Dispatchers.Main, a video picture) or wake() is called (a control command, window input). Polling every 2 ms
   * instead kept an idle instance at 2.5-5% of a core. False if there is too little time to bother.
   */
  private boolean idleWait(long clockSynced) {
    long nowMs = SystemClock.uptimeMillis();
    long elapsedMs = (System.nanoTime() - clockSynced) / 1_000_000L;
    long maxSleepMs = controls.busy() ? Math.min(IDLE_SLEEP_MAX_MS, 40L) : IDLE_SLEEP_MAX_MS;
    long sleepMs = maxSleepMs - Math.max(0, elapsedMs);
    Duration next = ((org.robolectric.shadows.ShadowPausedLooper) shadowOf(Looper.getMainLooper())).getNextScheduledTaskTime();
    if (!next.isZero()) sleepMs = Math.min(sleepMs, next.toMillis() - nowMs - elapsedMs);
    // A sensor listener on another looper runs when the clock reaches its tick, which only this loop moves.
    sleepMs = Math.min(sleepMs, Sensors.nextOtherLooperMs());
    if (sleepMs < 3) return false;
    parked.set(true);
    // A wake that came after the loop's checks but before parked was set posted nothing: do not sleep through it.
    if (wakeCount.get() != turnWakes) {
      parked.set(false);
      return true;
    }
    long pollStart = System.nanoTime();
    try {
      ((org.robolectric.shadows.ShadowPausedLooper) shadowOf(Looper.getMainLooper())).poll(sleepMs);
    } finally {
      parked.set(false);
      lastIdleSleepMs = Math.max(0L, (System.nanoTime() - pollStart) / 1_000_000L);
    }
    return true;
  }

  /** Wakes the loop if it sleeps in idleWait or pace(). Any thread; does nothing when there is no running Host (test runs). */
  static void wake() {
    wakeCount.incrementAndGet();
    android.os.Handler h = wakeHandler;
    if (h != null && parked.compareAndSet(true, false)) h.post(NOTHING);
    Thread t = mainThread;
    if (t != null) LockSupport.unpark(t);
  }

  private final ArrayDeque<SimWindow.Event> pendingScript = new ArrayDeque<>();

  /** In pendingScript: the next of {@link #drags} starts here. */
  private static final int DRAG = 100;
  /** How long a `drag` stays still at its end before lifting, so it does not fling. */
  private static final long HOLD_NANOS = 120_000_000L;
  /**
   * And at least this many moves at the end point: Robolectric's VelocityTracker (ShadowVelocityTracker) takes its
   * velocity from its last 20 samples within 200 ms, not a device's 100 ms, so a 120 ms hold of 15-16 moves (one per
   * loop turn) still had a few moving ones in its window and the list flung by a different amount each time (a crawl's
   * same path landed up to 54 px apart). Once more than 20 samples at one point are in, its velocity is 0, as a
   * device's would be after 120 ms still.
   */
  private static final int HOLD_MOVES = 24;
  /** Or this long still, whichever comes first: past the tracker's 200 ms, its window holds no moving sample either. */
  private static final long HOLD_MAX_NANOS = 250_000_000L;
  private final ArrayDeque<Drag> drags = new ArrayDeque<>();
  /** The timed drag in progress, or null. Scripted and window input wait for it to end. */
  private Drag drag;

  /**
   * `swipe X1 Y1 X2 Y2 [MS]` (and adb's `input swipe`) and `drag X1 Y1 X2 Y2 [MS]`: one finger down, moving from the
   * first point to the second, then up. A swipe moves over MS of real time, as InputShellCommand's swipe follows the
   * clock, and lifts at the end point with no still tail, as a device's, so the velocity tracker reads its speed and a
   * list flings in proportion (issue 346: it held 120 ms first, and never flung). A drag scrolls by the same distance
   * every time: its moves are a fixed series of points, one per 8.3 ms of MS, one per loop turn (so on a screen slower
   * than 120 fps its moving part takes longer than MS: a 300 ms drag at 20 fps ~1.8 s; skipping points would bring the
   * variance back), then it stays still at the end for {@link #HOLD_NANOS} and until either {@link #HOLD_MOVES} moves or
   * {@link #HOLD_MAX_NANOS} have passed, so it does not fling. The hold is not a fixed number of events alone: input
   * goes out at most once a loop turn, and a turn takes as long as a frame.
   */
  private static final class Drag {
    final float x1;
    final float y1;
    final float x2;
    final float y2;
    final long nanos;
    /** Stay at the end point for {@link #HOLD_NANOS} before lifting (`drag`). */
    final boolean hold;
    long start;
    /** When the move to the end point went out (0 before): the hold counts from there, not from the deadline. */
    long atEnd;
    /** Moves sent at the end point so far (see HOLD_MOVES). */
    int heldMoves;

    Drag(float x1, float y1, float x2, float y2, long ms, boolean hold) {
      this.x1 = x1;
      this.y1 = y1;
      this.x2 = x2;
      this.y2 = y2;
      this.nanos = Math.max(0, ms) * 1_000_000L;
      this.hold = hold;
    }

    /** Moves sent along the way so far (a `drag`'s steps). */
    int steps;

    /**
     * The event due at {@code now}: a move along the way, one at the end, then the lift (null once done). A swipe's
     * moves are where the finger is at that time, as a device samples it. A drag's are the next of a fixed series of
     * points, one per 8.3 ms of its duration, whenever its turn comes: a list starts scrolling from the first sample
     * past the touch slop (RecyclerView intercepting a touch that began on an item), and a sample read off the clock
     * crossed it anywhere within one step, so the same drag scrolled up to a step's length (10-20 px) less or more.
     */
    SimWindow.Event next(long now) {
      if (hold) {
        int n = (int) Math.max(1, Math.round(nanos / 8_333_333.0));
        if (steps < n - 1) {
          float f = (float) ++steps / n;
          return new SimWindow.Event(SimWindow.MOVE, x1 + (x2 - x1) * f, y1 + (y2 - y1) * f, 0);
        }
      } else if (now - start < nanos) {
        float f = (float) (now - start) / nanos;
        return new SimWindow.Event(SimWindow.MOVE, x1 + (x2 - x1) * f, y1 + (y2 - y1) * f, 0);
      }
      boolean first = atEnd == 0;
      if (first) atEnd = now;
      if (first || hold && (now - atEnd < HOLD_NANOS || heldMoves < HOLD_MOVES && now - atEnd < HOLD_MAX_NANOS)) {
        heldMoves++;
        return new SimWindow.Event(SimWindow.MOVE, x2, y2, 0);
      }
      return new SimWindow.Event(SimWindow.UP, x2, y2, 0);
    }
  }

  private void fastDrag(float x1, float y1, float x2, float y2, long ms) {
    if (controls.hidden()) return;
    ShadowLooper looper = shadowOf(Looper.getMainLooper());
    int n = (int) Math.max(1, Math.round(Math.max(0, ms) / 8.333333));
    Crashes.app(() -> {
      dispatch(new SimWindow.Event(SimWindow.DOWN, x1, y1, 0));
      looper.idle();
      for (int s = 1; s < n; s++) {
        looper.idleFor(Duration.ofMillis(8));
        float f = (float) s / n;
        dispatch(new SimWindow.Event(SimWindow.MOVE, x1 + (x2 - x1) * f, y1 + (y2 - y1) * f, 0));
        looper.idle();
      }
      for (int h = 0; h < HOLD_MOVES; h++) {
        looper.idleFor(Duration.ofMillis(8));
        dispatch(new SimWindow.Event(SimWindow.MOVE, x2, y2, 0));
        looper.idle();
      }
      looper.idleFor(Duration.ofMillis(8));
      dispatch(new SimWindow.Event(SimWindow.UP, x2, y2, 0));
      looper.idle();
      for (int i = 0; i < 2; i++) {
        looper.idleFor(Duration.ofMillis(16));
        List<View> r = rootViews();
        if (!controls.hidden() && needsFrame(r)) render(r);
      }
    });
    settledTreeFrame = -1;
    if (gridHz() < 120) postInputFrames = 4;
  }

  /** The next input to dispatch: a timed drag's, else scripted input, else the window's. */
  private SimWindow.Event nextInput(long now) {
    if (drag != null) {
      SimWindow.Event e = drag.next(now);
      if (e.type() == SimWindow.UP) drag = null;
      return e;
    }
    SimWindow.Event e = pendingScript.isEmpty() ? SimWindow.poll() : pendingScript.poll();
    if (e != null) e = mergeQueued(e);
    if (e == null || e.type() != DRAG) return e;
    drag = drags.poll();
    drag.start = now;
    return new SimWindow.Event(SimWindow.DOWN, drag.x1, drag.y1, 0);
  }

  /**
   * `stats` inputMerged: queued moves and wheel events that went out as part of a later one.
   *
   * As a device's input dispatcher batches touch input: a MOVE followed in the script queue by more MOVEs is
   * dispatched as the newest of them, and WHEELs at one point as one with their amounts summed. DOWN, UP and
   * everything else stay in order and are never merged, so a page sending one move per animation frame stays at most
   * a frame behind its pointer and its UP is not stuck behind a backlog (issue 450).
   */
  private long inputMerged;

  private SimWindow.Event mergeQueued(SimWindow.Event e) {
    if (e.type() == SimWindow.MOVE) {
      for (SimWindow.Event n; (n = pendingScript.peek()) != null && n.type() == SimWindow.MOVE; ) {
        e = pendingScript.poll();
        inputMerged++;
      }
    } else if (e.type() == SimWindow.WHEEL) {
      float sum = e.value();
      boolean merged = false;
      for (SimWindow.Event n; (n = pendingScript.peek()) != null && n.type() == SimWindow.WHEEL
          && n.x() == e.x() && n.y() == e.y(); ) {
        sum += n.value();
        pendingScript.poll();
        merged = true;
        inputMerged++;
      }
      if (merged && sum == 0) return null;  // they cancelled out: nothing to scroll
      if (merged) e = new SimWindow.Event(SimWindow.WHEEL, e.x(), e.y(), sum);
    }
    return e;
  }

  /** Where the simulated clock and real time stood together when the loop started (`stats` reports the drift). */
  private long clockBaseMs;
  private long clockBaseNanos;

  /** The app data slot this instance holds (`stats` reports it, so `apksim serve` can erase it afterwards). */
  private static Path dataDir;

  /** The app data slot this instance holds, or null before the app starts (the flight recorder clones it). */
  static Path dataDir() {
    return dataDir;
  }

  /**
   * Swaps the temp "pkg-dataDir" Robolectric made for a link to a directory that outlives the process. Once: the
   * first call is from just before Application.onCreate (ShadowSimInstrumentation.callApplicationOnCreate), so the
   * slot's serial (DeviceIdentity) is known and what onCreate writes lands in the slot; run's is then a no-op.
   */
  static synchronized void usePersistentDataDir(android.app.Application app) throws Exception {
    if (dataDir != null) return;
    String pkg = System.getProperty("apksim.package");
    Path data = Storage.dataDir(Path.of(System.getProperty("apksim.cacheRoot")), pkg);
    // --fresh: start as a just-installed app (as `ctl.py erase` would, but for the slot this instance holds).
    // Not when the app restarted its process (Restarts): it comes back to the data it just wrote.
    boolean fresh = Boolean.getBoolean("apksim.fresh") && !Restarts.restarted();
    if (fresh) Storage.clearDataDir(data);
    // The slot's /sdcard and Settings values (SlotDevice), before onCreate reads them, as a device has them at app start.
    SlotDevice.take(data, fresh, app);
    SysFiles.seed();
    dataDir = data;
    // apksim serve learns the slot from here (not from `stats`, which waits for the activity to start): it empties the
    // slot when the session ends, even if the app never got that far.
    if (System.getProperty("apksim.dataSlots") != null) {
      System.err.println("[apksim] data slot " + data + " pid " + ProcessHandle.current().pid());
    }
    Path link = RuntimeEnvironment.getTempDirectory().getBasePath().resolve(pkg + "-dataDir");
    Storage.deleteTree(link);
    Files.createSymbolicLink(link, data);
  }

  private static void exit(int code, String reason) {
    Exits.log(code, reason);
    SlotDevice.flush();
    ClassCache.flush();
    FlightRecorder.awaitSaves(60_000);  // a `rec save` still writing reads checkpoints from the scratch folder
    Storage.deleteScratch();
    Standby.halt(code);
  }

  // ---------------------------------------------------------------- activities

  /**
   * What the instance starts, and `restart` starts again: --activity's activity, else the manifest's first MAIN/LAUNCHER
   * one (else MAIN/HOME, see AppInfo), with the intent a device gives it: MAIN and its filter's category (LAUNCHER, or
   * HOME for a home app), or the component alone for an activity with no MAIN filter, as `am start -n` sends. An
   * alias stays the component; start() makes its targetActivity.
   */
  private static Intent startIntent() {
    String category = System.getProperty("apksim.startCategory", "");
    Intent intent = category.isEmpty() ? new Intent()
        : new Intent(Intent.ACTION_MAIN).addCategory("android.intent.category." + category);
    if ("1".equals(System.getenv("APKSIM_DISABLE_IMPELLER"))) intent.putExtra("enable-impeller", false);
    String pkg = System.getProperty("apksim.package");
    return intent.setComponent(new ComponentName(pkg, System.getProperty("apksim.startActivity")));
  }

  /**
   * Starts the app's activity component NAME (an alias makes its targetActivity, the intent keeps the alias). An
   * implicit intent gets the component it resolved to, on a copy, as a device's activity gets it (TestActivities.launch).
   */
  private void start(String name, Intent intent) throws Exception {
    Intent started = intent.getComponent() == null
        ? new Intent(intent).setComponent(new ComponentName(System.getProperty("apksim.package"), name)) : intent;
    String className = AppInfo.activityClass(name);
    Crashes.app(() -> {
      Class<? extends Activity> cls = Class.forName(className, true, Host.class.getClassLoader()).asSubclass(Activity.class);
      ActivityController<? extends Activity> top = stack.peek();
      if (top != null) top.pause();
      ActivityController<? extends Activity> c = Robolectric.buildActivity(cls, started);
      stack.push(c);
      Restarts.beforeCreate(className, started);
      c.setup();
      // One that finished in onCreate (a redirect trampoline that started the real target and finished) never comes
      // up on a device, and the one below is not resumed for it: it gets the pending start's onNewIntent first. Resumed
      // here, an SDK that reads its old intent on resume reported a cancel and finished, and the start then made a
      // second instance (issue 435). updateActivityStack arranges once the pending starts are handled.
      if (!c.get().isFinishing()) arrange(new ArrayList<>(stack), false);
      return null;
    });
  }

  /**
   * What ActivityThread does on stop and restart (updateVisibility): a stopped activity's window is hidden, not
   * removed. Robolectric's controller leaves it visible, so every activity below the top was drawn each frame: a
   * large app 4 activities deep drew at 3 fps.
   */
  static void setWindowVisible(Activity a, boolean visible) {
    android.view.Window w = a.getWindow();
    View decor = w == null ? null : w.peekDecorView();
    // Shown only if the app has not hidden it itself (Activity.setVisible(false)), as updateVisibility checks.
    if (decor != null && (!visible || (boolean) org.robolectric.util.ReflectionHelpers.getField(a, "mVisibleFromClient"))) {
      decor.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
      touchable(decor, visible);
    }
    // The activity's other windows (dialogs, popups) go with it, as the window manager hides an app token's windows.
    // Only those hidden here are shown again: a dialog the app hid (Dialog.hide) stays hidden.
    for (View r : rootViews()) {
      if (r == decor || TestActivities.activityOf(r) != a) continue;
      if (!visible && r.getVisibility() == View.VISIBLE) {
        r.setVisibility(View.INVISIBLE);
        touchable(r, false);
        HIDDEN_WITH_ACTIVITY.add(r);
      } else if (visible && HIDDEN_WITH_ACTIVITY.remove(r) && r.getVisibility() == View.INVISIBLE) {
        r.setVisibility(View.VISIBLE);
        touchable(r, true);
      }
    }
  }

  /** Dialog and popup windows hidden with their stopped activity, to show again with it. */
  private static final java.util.Set<View> HIDDEN_WITH_ACTIVITY = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
  /** Windows this class made untouchable, so that only its own flag is taken off again. */
  private static final java.util.Set<View> MADE_UNTOUCHABLE = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

  /**
   * A hidden window takes no touches. Host's dispatch skips invisible windows itself; Robolectric's UiAutomation
   * injection (test runs) only skips windows flagged FLAG_NOT_TOUCHABLE, and ranks a dialog above every activity
   * window, so a stopped activity's dialog took the touches meant for the activity on top.
   */
  private static void touchable(View root, boolean on) {
    if (!(root.getLayoutParams() instanceof WindowManager.LayoutParams lp)) return;
    if (!on && (lp.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0) {
      lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
      MADE_UNTOUCHABLE.add(root);
    } else if (on && MADE_UNTOUCHABLE.remove(root)) {
      lp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
    }
  }

  /**
   * An activity whose window lets the ones below show (windowIsTranslucent, or windowIsFloating as a dialog-themed
   * one): on a device the activity below then stays paused and visible, not stopped.
   */
  static boolean seeThrough(Activity a) {
    for (int attr : new int[] {android.R.attr.windowIsTranslucent, android.R.attr.windowIsFloating}) {
      android.content.res.TypedArray t = a.getTheme().obtainStyledAttributes(new int[] {attr});
      try {
        if (t.getBoolean(0, false)) return true;
      } finally {
        t.recycle();
      }
    }
    return false;
  }

  /**
   * Puts the stack (top first) where a device's activity manager would have it after a start, a finish, a
   * configuration change, a rebuild, or the app leaving or coming back: the top resumed (unless {@code backgrounded},
   * the home or lock screen); below it, while everything above is see-through (translucent or floating), paused and
   * visible; every other one stopped, its windows hidden. A visible activity that has no window (recreated or rebuilt
   * while it was not) gets one, and the windows are put in the stack's order, which is the order they are drawn,
   * touched and found in; the top visible window has the focus. Each path used to fix up only its own
   * part: a rotation left the whole stack resumed, a rebuilt stack's revealed windows were added above the top one.
   */
  static void arrange(List<? extends ActivityController<?>> topFirst, boolean backgrounded) {
    arrange(topFirst, backgrounded, false);
  }

  /**
   * {@code onlyUp}: activities are only brought up (stopped to paused or resumed, paused to resumed), never down:
   * what a finish needs in a test run, whose activities a test may have launched side by side with ActivityScenario.
   */
  static void arrange(List<? extends ActivityController<?>> topFirst, boolean backgrounded, boolean onlyUp) {
    Crashes.app(() -> arrangeNow(topFirst, backgrounded, onlyUp));
  }

  private static void arrangeNow(List<? extends ActivityController<?>> topFirst, boolean backgrounded, boolean onlyUp) {
    boolean shown = !backgrounded;
    boolean first = true;
    List<Activity> order = new ArrayList<>();
    for (ActivityController<?> c : topFirst) {
      Activity a = c.get();
      if (a.isFinishing() || a.isDestroyed()) continue;  // finish() ends those
      order.add(0, a);
      int target = !shown ? 0 : first ? 2 : 1;
      first = false;
      int now = state(a);
      if (onlyUp && target <= now) {
        if (shown) shown = seeThrough(a);
        continue;
      }
      moveTo(c, target);
      if (shown) {
        View decor = a.getWindow().peekDecorView();
        if (decor == null || decor.getViewRootImpl() == null) c.visible();
        setWindowVisible(a, true);
        shown = seeThrough(a);
      } else {
        setWindowVisible(a, false);
      }
    }
    windowsInOrder(order);
  }

  /** The activities' windows (bottom first) in that order, and the focus on the top visible one. */
  static void windowsInOrder(List<Activity> bottomFirst) {
    ShadowSimWindowManagerImpl.reorder(v -> bottomFirst.indexOf(TestActivities.activityOf(v)));
    ShadowSimWindowManagerImpl.focusTop();
  }

  /** Stopped (0), paused (1) or resumed (2). */
  static int state(Activity a) {
    return a.isResumed() ? 2 : isStopped(a) ? 0 : 1;
  }

  /**
   * Moves an activity to stopped (0), paused (1) or resumed (2) along the path a device takes (TransactionExecutor:
   * stopped to paused is restart, start, resume, pause).
   */
  static void moveTo(ActivityController<?> c, int target) {
    Activity a = c.get();
    boolean stopped = isStopped(a);
    if (target == 0) {
      if (a.isResumed()) c.pause();
      if (!stopped) c.stop();
      return;
    }
    if (stopped) c.restart();
    if (!a.isResumed() && (stopped || target == 2)) c.resume();
    if (target == 1 && a.isResumed()) c.pause();
  }

  static boolean isStopped(Activity a) {
    return org.robolectric.util.ReflectionHelpers.getField(a, "mStopped");
  }

  /**
   * Robolectric's ViewConfiguration uses older fixed slops (16 dp touch slop where Android 16 has 8 dp), so a drag
   * scrolled 16 px less than the same drag on a device. Use the framework's own values. Instances are cached per
   * density, so fixing the one for this display covers every context. Test runs (SimRunner) do the same.
   */
  static void useDeviceGestureThresholds(android.content.Context app) throws Exception {
    android.content.res.Resources res = app.getResources();
    Class<?> dimen = Class.forName("com.android.internal.R$dimen");
    int touch = res.getDimensionPixelSize(dimen.getField("config_viewConfigurationTouchSlop").getInt(null));
    Object shadow = org.robolectric.shadow.api.Shadow.extract(android.view.ViewConfiguration.get(app));
    ReflectionHelpers.setField(shadow, "touchSlop", touch);
    ReflectionHelpers.setField(shadow, "pagingTouchSlop", touch * 2);
  }

  /** Honours startActivity() and finish(), which the framework leaves to the system server. */
  /** The activity that last left the top of the stack by finishing: the exit line names it once none is left. */
  private Activity lastFinished;

  /**
   * A start that a running activity takes itself, as a device's activity manager decides (issue 336): a singleTask or
   * singleInstance activity that is running; a singleTop one (or FLAG_ACTIVITY_SINGLE_TOP) that is on top; or, with
   * FLAG_ACTIVITY_CLEAR_TOP, one anywhere in the stack that is not standard or was started with SINGLE_TOP. Those
   * above it are finished and it gets onNewIntent, paused around it as ActivityThread does, then comes to the top.
   * An OAuth redirect activity reaches the activity waiting for the sign-in this way (Auth0, AppAuth: CLEAR_TOP |
   * SINGLE_TOP to a singleTask activity); stacked as a second copy, that one finished at once and the first saw a
   * cancel. Activities that are finishing do not count as being above it (the redirect activity itself). Still stacked,
   * as every start was: a standard activity under CLEAR_TOP alone (finished and made again on a device), NEW_TASK |
   * CLEAR_TASK, and a start for a result. Approximate: there is one stack, so a singleInstance activity's return
   * finishes what is above it, where a device keeps those in another task.
   */
  private boolean deliverToRunning(String name, Intent intent) throws Exception {
    android.content.pm.ActivityInfo info;
    try {
      info = app.getPackageManager().getActivityInfo(new ComponentName(app.getPackageName(), name), 0);
    } catch (android.content.pm.PackageManager.NameNotFoundException e) {
      return false;
    }
    String className = AppInfo.activityClass(name);
    ActivityController<? extends Activity> target = null;
    boolean onTop = true;
    for (ActivityController<? extends Activity> c : stack) {  // top first
      if (c.get().isFinishing()) continue;
      if (c.get().getClass().getName().equals(className)) {
        target = c;
        break;
      }
      onTop = false;
    }
    if (target == null) return false;
    boolean singleTop = info.launchMode == android.content.pm.ActivityInfo.LAUNCH_SINGLE_TOP
        || (intent.getFlags() & Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0;
    boolean task = info.launchMode == android.content.pm.ActivityInfo.LAUNCH_SINGLE_TASK
        || info.launchMode == android.content.pm.ActivityInfo.LAUNCH_SINGLE_INSTANCE;
    boolean clearTop = (intent.getFlags() & Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0
        && (singleTop || info.launchMode != android.content.pm.ActivityInfo.LAUNCH_MULTIPLE);
    // NEW_TASK | CLEAR_TASK asks for the task emptied and a fresh instance (an app restarting itself): not this.
    int clearTask = Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK;
    if ((intent.getFlags() & clearTask) == clearTask) return false;
    if (!task && !clearTop && !(singleTop && onTop)) return false;
    Intent delivered = intent.getComponent() == null
        ? new Intent(intent).setComponent(new ComponentName(app.getPackageName(), name)) : intent;
    ActivityController<? extends Activity> running = target;
    ActivityResults results = controls.results();
    Crashes.app(() -> {
      // Those above it go (the finishing ones too: they would be destroyed at this turn's end anyway).
      while (stack.peek() != running) {
        ActivityController<? extends Activity> above = stack.pop();
        if (!above.get().isFinishing()) above.get().finish();
        lastFinished = above.get();
        moveTo(above, 0);
        destroyActivity(above);
        results.finished(above.get());
      }
      // As ActivityThread: a resumed one is paused around onNewIntent; a stopped one gets it before onRestart.
      if (running.get().isResumed()) running.pause();
      running.newIntent(delivered);
      arrange(new ArrayList<>(stack), controls.hidden());
      return null;
    });
    return true;
  }

  private void updateActivityStack() throws Exception {
    Intent next;
    ActivityResults results = controls.results();
    while ((next = shadowOf(app).getNextStartedActivity()) != null) {
      Activity requester = stack.isEmpty() ? null : stack.peek().get();
      boolean forResult = results.claim(requester, next);
      ComponentName c = next.getComponent();
      // Delivered by the system for another app (SystemLink): the token its result goes back under.
      int token = next.getIntExtra(SystemLink.TOKEN_EXTRA, 0);
      if (token != 0) next.removeExtra(SystemLink.TOKEN_EXTRA);
      if (c == null) {
        android.content.pm.ResolveInfo r = app.getPackageManager().resolveActivity(next, 0);
        if (r != null && r.activityInfo != null) c = new ComponentName(r.activityInfo.packageName, r.activityInfo.name);
        else c = SystemLink.resolve(next);  // another app's, which this app's PackageManager may not show
        if (c == null) {
          if (forResult) {
            results.outside(requester, next);  // a picker, or cancelled
          } else if (android.provider.Settings.ACTION_SETTINGS.equals(next.getAction()) && next.getPackage() == null) {
            // Apps expect a system Settings activity. Give the user a way back when there is none.
            System.err.println("[apksim] Android Settings is unavailable. Use locale fr-FR or launch with --locale fr-FR.");
            if (requester != null && !requester.isFinishing() && !requester.isDestroyed()) {
              new android.app.AlertDialog.Builder(requester, android.R.style.Theme_Material_Light_Dialog_Alert)
                  .setTitle("Device settings")
                  .setMessage("Android Settings is unavailable in this simulator. Use the simulator’s language control "
                      + "or run locale fr-FR to change the language.")
                  .setPositiveButton(android.R.string.ok, null)
                  .show();
            }
          } else if (!"android.content.pm.action.REQUEST_PERMISSIONS".equals(next.getAction()) && !DeviceControls.openOnHost(next)) {
            // (Permission requests go to a system activity that is not here; Permissions answers them instead.)
            System.err.println("[apksim] no activity for " + next);
          }
          continue;
        }
      }
      if (!c.getPackageName().equals(System.getProperty("apksim.package"))) {
        if (SystemLink.startable(c)) {
          // Another app the system runs: it opens there, and a result comes back with `system result`.
          SystemLink.start(forResult ? results.elsewhere(requester, next) : 0, next, c);
        } else if (forResult) {
          results.outside(requester, next);
        } else if (!DeviceControls.openOnHost(next)) {
          System.err.println("[apksim] intent leaves the app, ignored: " + next);
        }
        continue;
      }
      // (One started for another app's result is a new activity: an onNewIntent would lose its token.)
      if (!forResult && token == 0 && deliverToRunning(c.getClassName(), next)) continue;
      start(c.getClassName(), next);
      if (forResult) results.started(stack.peek(), requester, next);
      if (token != 0) results.startedFor(stack.peek().get(), token);
    }
    while (!stack.isEmpty() && stack.peek().get().isFinishing()) {
      ActivityController<? extends Activity> done = stack.pop();
      lastFinished = done.get();
      destroyActivity(done.pause().stop());
      results.finished(done.get());  // its setResult, delivered before the requester resumes
      ActivityController<? extends Activity> below = stack.peek();
      if (below != null) arrange(new ArrayList<>(stack), false);
    }
    // An activity below the top that finished (startActivity(next) then finish(), the usual hand-off) is destroyed
    // too, as the system server would. It stayed stopped instead, its window up and its ViewModels alive.
    boolean removed = false;
    for (java.util.Iterator<ActivityController<? extends Activity>> it = stack.iterator(); it.hasNext(); ) {
      ActivityController<? extends Activity> c = it.next();
      if (c == stack.peek() || !c.get().isFinishing()) continue;
      it.remove();
      moveTo(c, 0);  // onStop first: arrange leaves a finishing one as it was (paused, in a hand-off)
      destroyActivity(c);
      results.finished(c.get());
      removed = true;
    }
    // What it covered may now show: under a see-through top, the one below it is paused and visible again (it
    // stayed stopped and hidden until the top finished).
    if (removed) arrange(new ArrayList<>(stack), controls.hidden());
  }

  // ---------------------------------------------------------------- input

  @SuppressWarnings("unchecked")
  static List<View> rootViews() {
    List<View> added;
    try {
      added = new ArrayList<>((List<View>) Views.FIELD.get(WindowManagerGlobal.getInstance()));
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
    return stackSubWindows(added);
  }

  /** A sub-window's sublayer as WindowManagerPolicy gives it: media below its parent, panels above (0 = not a sub-window); types are the framework's TYPE_APPLICATION_MEDIA 1001, _MEDIA_OVERLAY 1004, _PANEL 1000, _ATTACHED_DIALOG 1003, _SUB_PANEL 1002, _ABOVE_SUB_PANEL 1005. */
  private static int sublayer(View v) {
    if (!(v.getLayoutParams() instanceof WindowManager.LayoutParams lp)) return 0;
    return switch (lp.type) {
      case 1001 -> -2;
      case 1004 -> -1;
      case 1000,
           1003 -> 1;
      case 1002 -> 2;
      case 1005 -> 3;
      default -> 0;
    };
  }

  /**
   * Windows in the order they were added, except that the window manager stacks a sub-window (a PopupWindow, an
   * attached dialog) on its parent window: just above it (below it for the media types), under whatever was
   * added on top of the parent later, and by sublayer among its siblings (issue 613). The parent is the window
   * whose token the sub-window carries. A list with no sub-window is returned as it is.
   */
  static List<View> stackSubWindows(List<View> added) {
    int n = added.size();
    boolean any = false;
    for (int i = 0; i < n && !any; i++) any = sublayer(added.get(i)) != 0;
    if (!any) return added;
    View[] parent = new View[n];
    for (int i = 0; i < n; i++) {
      View v = added.get(i);
      if (sublayer(v) == 0) continue;
      android.os.IBinder token = ((WindowManager.LayoutParams) v.getLayoutParams()).token;
      if (token == null) continue;
      for (View c : added) {
        if (c != v && sublayer(c) == 0 && (c.getWindowToken() == token
            || ((WindowManager.LayoutParams) c.getLayoutParams()).token == token)) {
          parent[i] = c;
          break;
        }
      }
    }
    List<View> out = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      View v = added.get(i);
      if (parent[i] != null) continue;  // placed with its parent
      List<View> below = new ArrayList<>(), above = new ArrayList<>();
      if (sublayer(v) == 0) {
        for (int layer = -2; layer <= 3; layer++) {
          for (int j = 0; j < n; j++) {
            if (parent[j] == v && sublayer(added.get(j)) == layer) (layer < 0 ? below : above).add(added.get(j));
          }
        }
      }
      out.addAll(below);
      out.add(v);
      out.addAll(above);
    }
    return out;
  }

  /**
   * ActivityThread.handleDestroyActivity: destroy, then `WindowManagerGlobal.closeAll(token)` removes the windows the
   * activity leaked (a Dialog or PopupWindow still showing). Robolectric does neither, so they stayed in `windows`,
   * drawn and touchable, after a `restart` or a finish (issue 614). A window is the activity's when its view's context
   * unwraps to it (dialogs and popups are made with the activity as their context).
   */
  static void destroyActivity(ActivityController<? extends Activity> c) {
    Activity activity = c.get();
    c.destroy();
    WindowManagerGlobal wmg = WindowManagerGlobal.getInstance();
    for (View v : rootViews()) {
      android.content.Context ctx = v.getContext();
      while (ctx instanceof android.content.ContextWrapper w && ctx != activity) ctx = w.getBaseContext();
      if (ctx != activity) continue;
      try {
        wmg.removeView(v, true);
      } catch (IllegalArgumentException e) {
        // already gone (its parent's removal took it)
      }
    }
  }

  /** WindowManagerGlobal.mViews, looked up once: rootViews() runs on every loop turn. */
  private static final class Views {
    static final java.lang.reflect.Field FIELD;

    static {
      try {
        FIELD = WindowManagerGlobal.class.getDeclaredField("mViews");
        FIELD.setAccessible(true);
      } catch (NoSuchFieldException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  private boolean dispatch(SimWindow.Event e) {
    settledTreeFrame = -1;
    long now = SystemClock.uptimeMillis();
    FlightRecorder.input(e, now);
    switch (e.type()) {
      case SimWindow.DOWN, SimWindow.MOVE, SimWindow.UP, SimWindow.CANCEL -> {
        dispatchTouch(e, now);
        if (e.type() == SimWindow.UP) {
          if (gridHz() < 120) postInputFrames = 4;
          if (Boolean.getBoolean("apksim.fastTransitions")) fastTransitionMs = 220;
        }
      }
      case SimWindow.TOUCH2_CENTRE, SimWindow.TOUCH2_DOWN, SimWindow.TOUCH2_MOVE, SimWindow.TOUCH2_UP -> dispatchTouch2(e, now);
      case SimWindow.WHEEL -> dispatchWheel(e, now, Device.current().watch());
      case SimWindow.ROTARY -> dispatchWheel(e, now, true);
      case SimWindow.BACK -> {
        if (!dispatchPredictiveBack()) sendKey(KeyEvent.KEYCODE_BACK, 0, now);
        if (gridHz() < 120) postInputFrames = 4;
        if (Boolean.getBoolean("apksim.fastTransitions")) fastTransitionMs = 220;
      }
      case SimWindow.KEY -> {
        sendKey((int) e.value(), (int) e.x(), now);
        if (gridHz() < 120) postInputFrames = 4;
        if (Boolean.getBoolean("apksim.fastTransitions")) fastTransitionMs = 220;
      }
      case SimWindow.CHAR -> sendChar((char) e.value(), now, e.y() == SimWindow.PASTED);
      case SimWindow.CLOSE -> {
        return true;
      }
      default -> {
      }
    }
    return false;
  }

  /** Apps with predictive back never see the key: ViewRootImpl hands it to their top callback. */
  private boolean dispatchPredictiveBack() {
    List<View> roots = rootViews();
    if (roots.isEmpty()) return false;
    ViewRootImpl root = roots.get(roots.size() - 1).getViewRootImpl();
    if (root == null) return false;
    Object dispatcher = root.getOnBackInvokedDispatcher();
    OnBackInvokedCallback top = ReflectionHelpers.callInstanceMethod(dispatcher, "getTopCallback");
    if (top == null) return false;
    top.onBackInvoked();
    return true;
  }

  /** Where a back gesture in progress goes (`backgesture start`): a platform callback, androidx's dispatcher, or null. */
  private OnBackInvokedCallback backGestureCallback;
  private Object backGestureDispatcher;

  /**
   * {@code backgesture start X Y left|right | progress X Y P | cancel | commit}: a back swipe as the system's gesture
   * handler sends it while the finger moves (the system shell, native/shell.m, follows the finger; X Y in display
   * pixels, P from 0 to 1), so an app's predictive back animations run (Compose's PredictiveBackHandler, Navigation's
   * pop, Material's sheets). It reaches the app the way its Back would:
   * <ul>
   *   <li>an app opted in to platform back (its top callback an OnBackAnimationCallback, as androidx registers one on
   *       Android 14 for an enabled callback) gets onBackStarted, onBackProgressed, onBackCancelled or onBackInvoked;
   *   <li>an androidx app that is not (back still comes as KEYCODE_BACK, ViewRootImpl's compatibility callback) and
   *       has an enabled OnBackPressedCallback gets the same through its OnBackPressedDispatcher's dispatchOnBack*
   *       methods, as androidx does for the platform's events;
   *   <li>anything else gets a plain Back on commit.
   * </ul>
   * Start answers where Back would go, for the system's own preview: {@code target=home} (no callback of the app's
   * takes it and the activity is the task's last: the task moves back), {@code activity} (an activity under it
   * appears), or {@code app} (the app handles it), with {@code animated=1} when the app gets the gesture's progress.
   */
  private String backGesture(String[] a) throws Exception {
    String op = a.length > 1 ? a[1] : "";
    switch (op) {
      case "start" -> {
        if (a.length < 5) return "error: backgesture start X Y left|right";
        // A gesture still in progress (its end never came: the shell went) is cancelled first, as the system does.
        if (backGestureCallback != null || backGestureDispatcher != null) backGesture(new String[] {"backgesture", "cancel"});
        OnBackInvokedCallback top = topBackCallback();
        Activity act = stack.isEmpty() ? null : stack.peek().get();
        Object fallback = act == null ? null : ReflectionHelpers.getField(act, "mDefaultBackCallback");
        Object androidx = top == null || top instanceof android.window.OnBackAnimationCallback ? null : androidxBackDispatcher(act);
        boolean appTakes;
        if (top instanceof android.window.OnBackAnimationCallback c) {
          backGestureCallback = top;
          android.window.BackEvent e = backEvent(a[2], a[3], 0, a[4]);
          Crashes.app(() -> c.onBackStarted(e));
          appTakes = true;
        } else if (androidx != null && androidxCall(androidx, "hasEnabledCallbacks") == Boolean.TRUE) {
          backGestureDispatcher = androidx;
          if (androidxCall(androidx, "dispatchOnBackStarted", androidxEvent(androidx, a[2], a[3], 0, a[4])) == null) {
            backGestureDispatcher = null;  // an app whose androidx was renamed by R8: a plain Back on commit
          }
          appTakes = true;
        } else {
          // Not opted in and no androidx callback: KEYCODE_BACK reaches Activity.onBackPressed, which moves a task's
          // last activity back (or finishes an activity under which another one waits), unless the app overrides it
          // (a confirm-to-exit) or a window over the activity (a dialog) takes Back.
          appTakes = top != null && top != fallback && androidx == null && !isCompatBackCallback(top);
          appTakes |= act != null && (overridesBack(act) || !isActivityWindowOnTop(act));
        }
        if (backGestureCallback != null || backGestureDispatcher != null) postInputFrames = Math.max(postInputFrames, 4);
        String target = appTakes ? "app" : stack.size() <= 1 ? "home" : "activity";
        return "target=" + target + " animated=" + (backGestureCallback != null || backGestureDispatcher != null ? 1 : 0);
      }
      case "progress" -> {
        if (a.length < 5) return "error: backgesture progress X Y P";
        float p = Math.max(0, Math.min(1, Float.parseFloat(a[4])));
        if (backGestureCallback instanceof android.window.OnBackAnimationCallback c) {
          android.window.BackEvent e = backEvent(a[2], a[3], p, backEdge);
          Crashes.app(() -> c.onBackProgressed(e));
        } else if (backGestureDispatcher != null) {
          androidxCall(backGestureDispatcher, "dispatchOnBackProgressed", androidxEvent(backGestureDispatcher, a[2], a[3], p, backEdge));
        } else {
          return "ok";
        }
        postInputFrames = Math.max(postInputFrames, 4);
        return "ok";
      }
      case "cancel" -> {
        OnBackInvokedCallback was = backGestureCallback;
        Object d = backGestureDispatcher;
        backGestureCallback = null;
        backGestureDispatcher = null;
        if (was instanceof android.window.OnBackAnimationCallback c) Crashes.app(c::onBackCancelled);
        if (d != null) androidxCall(d, "dispatchOnBackCancelled");
        postInputFrames = Math.max(postInputFrames, 4);
        return "ok";
      }
      case "commit" -> {
        OnBackInvokedCallback c = backGestureCallback;
        Object d = backGestureDispatcher;
        backGestureCallback = null;
        backGestureDispatcher = null;
        if (c != null || d != null) {
          // Recorded as the Back it is, which a replay sends the same way (dispatchPredictiveBack, or the key to
          // onBackPressed and androidx's dispatcher); the plain Back below is recorded as it is dispatched.
          FlightRecorder.input(new SimWindow.Event(SimWindow.BACK, 0, 0, 0), android.os.SystemClock.uptimeMillis());
          if (c != null) Crashes.app(c::onBackInvoked);
          else androidxCall(d, "onBackPressed");
        } else {
          pendingScript.add(new SimWindow.Event(SimWindow.BACK, 0, 0, 0));
        }
        postInputFrames = Math.max(postInputFrames, 4);
        return "ok";
      }
      default -> {
        return "error: backgesture start X Y left|right | progress X Y P | cancel | commit";
      }
    }
  }

  private String backEdge = "left";

  private android.window.BackEvent backEvent(String x, String y, float progress, String edge) {
    backEdge = edge;
    int e = edge.equals("right") ? android.window.BackEvent.EDGE_RIGHT : android.window.BackEvent.EDGE_LEFT;
    return new android.window.BackEvent(Float.parseFloat(x), Float.parseFloat(y), progress, e);
  }

  /** ViewRootImpl's compatibility callback, which sends KEYCODE_BACK (an app not opted in to platform back). */
  private static boolean isCompatBackCallback(OnBackInvokedCallback c) {
    String n = c.getClass().getName();
    return n.startsWith("android.view.ViewRootImpl") || n.startsWith("android.window.CompatOnBackInvokedCallback");
  }

  /** The activity's androidx OnBackPressedDispatcher (a ComponentActivity's), or null. Only reflection: the app's own. */
  private static Object androidxBackDispatcher(Activity act) {
    if (act == null) return null;
    try {
      java.lang.reflect.Method m = act.getClass().getMethod("getOnBackPressedDispatcher");
      return m.invoke(act);
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }

  /**
   * A method of androidx's dispatcher by name (one argument at most); null when it is missing. What the app's code
   * throws from it is the app's crash (Crashes.app), as on a device.
   */
  private static Object androidxCall(Object dispatcher, String name, Object... args) {
    for (java.lang.reflect.Method m : dispatcher.getClass().getMethods()) {
      if (!m.getName().equals(name) || m.getParameterCount() != args.length) continue;
      try {
        Object r = Crashes.app(() -> {
          try {
            return m.invoke(dispatcher, args);
          } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause() instanceof Exception x ? x : new RuntimeException(e.getCause());
          }
        });
        return m.getReturnType() == void.class ? Boolean.TRUE : r;
      } catch (Crashes.AppCrash c) {
        throw c;
      } catch (Exception e) {
        System.err.println("[apksim] backgesture: " + name + ": " + e);
        return null;
      }
    }
    return null;
  }

  /** Whether the activity's class (or one of the app's above Activity) overrides onBackPressed: it may not leave. */
  private static boolean overridesBack(Activity act) {
    try {
      Class<?> c = act.getClass().getMethod("onBackPressed").getDeclaringClass();
      return c != Activity.class && !c.getName().startsWith("androidx.") && !c.getName().startsWith("android.");
    } catch (NoSuchMethodException e) {
      return false;
    }
  }

  /** Whether the top window that takes Back is the activity's own (a dialog over it takes Back first). */
  private boolean isActivityWindowOnTop(Activity act) {
    List<View> roots = rootViews();
    for (int i = roots.size() - 1; i >= 0; i--) {
      View r = roots.get(i);
      if (r.getVisibility() != View.VISIBLE) continue;
      if (r.getLayoutParams() instanceof WindowManager.LayoutParams lp && (lp.flags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0) continue;
      return r == act.getWindow().getDecorView();
    }
    return true;
  }

  /** androidx's BackEventCompat(touchX, touchY, progress, swipeEdge), from the app's class loader. */
  private static Object androidxEvent(Object dispatcher, String x, String y, float progress, String edge) {
    try {
      Class<?> c = Class.forName("androidx.activity.BackEventCompat", true, dispatcher.getClass().getClassLoader());
      return c.getConstructor(float.class, float.class, float.class, int.class)
          .newInstance(Float.parseFloat(x), Float.parseFloat(y), progress, edge.equals("right") ? 1 : 0);
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }

  /** The callback Back goes to now: the top window's dispatcher's top callback. */
  private OnBackInvokedCallback topBackCallback() {
    List<View> roots = rootViews();
    if (roots.isEmpty()) return null;
    ViewRootImpl root = roots.get(roots.size() - 1).getViewRootImpl();
    if (root == null) return null;
    return ReflectionHelpers.callInstanceMethod(root.getOnBackInvokedDispatcher(), "getTopCallback");
  }

  /** Where the last touch went down, in display pixels (`stats` lastDown): what a window click reached. */
  private String lastDown = "none";

  private void dispatchTouch(SimWindow.Event e, long now) {
    if (e.type() == SimWindow.DOWN) TouchMode.set(true);  // a touch on the screen enters touch mode, as on a device
    // Three-button navigation: the bar's window takes the touches that go down on it, as SystemUI's does.
    String button = SystemBars.buttonTouch(e.type(), e.x(), e.y(), w, h);
    if (button != null) {
      if (button.equals("back")) pendingScript.add(new SimWindow.Event(SimWindow.BACK, 0, 0, 0));
      if (button.equals("home")) {
        try {
          runCommand(new String[] {"home"});
        } catch (Exception x) {
          System.err.println("[apksim] nav button: home: " + x);
        }
      }
      // recents: a single app has none (the system shell, `apksim os`, draws its own buttons and takes their touches)
      return;
    }
    SystemBars.touch(e.type(), e.x(), e.y(), rootViews(), h);  // a swipe in from a bar the app hid shows it
    if (e.type() == SimWindow.DOWN) {
      downTime = now;
      lastDown = Math.round(e.x()) + "," + Math.round(e.y());
      List<View> roots = rootViews();
      touchTarget = null;
      for (int i = roots.size() - 1; i >= 0 && touchTarget == null; i--) {
        if (!isUntouchable(roots.get(i))) touchTarget = roots.get(i);  // the fallback: the topmost window that takes touches
      }
      for (int i = roots.size() - 1; i >= 0; i--) {
        View r = roots.get(i);
        // FLAG_NOT_TOUCHABLE: InputDispatcher never targets the window, inside it or not (an overlay above the activity).
        if (isUntouchable(r)) continue;
        // A hidden window (a stopped activity's) is not drawn, so it takes no touches either.
        if (r.getVisibility() != View.VISIBLE || r.getWidth() == 0 || r.getHeight() == 0) continue;
        int[] at = position(r);
        boolean inside = e.x() >= at[0] && e.x() < at[0] + r.getWidth() && e.y() >= at[1] && e.y() < at[1] + r.getHeight();
        touchTarget = r;
        if (inside || !isTouchThrough(r)) break;
      }
      if (touchTarget == null) return;  // no window (the last activity finished, a start may follow): nothing to touch
      int[] at = position(touchTarget);
      touchDx = at[0];
      touchDy = at[1];
      sendOutsideTouches(roots, touchTarget, e, now);
    }
    if (touchTarget == null) return;
    int action = e.type() == SimWindow.CANCEL ? MotionEvent.ACTION_CANCEL : e.type();
    // As a device delivers it: raw coordinates on the screen, x and y in the window (Compose reads the raw ones and
    // takes the window's position off them).
    MotionEvent m = MotionEvent.obtain(downTime, now, action, e.x(), e.y(), 0);
    m.offsetLocation(-touchDx, -touchDy);
    m.setSource(InputDevice.SOURCE_TOUCHSCREEN);
    touchTarget.dispatchTouchEvent(m);
    m.recycle();
    if (e.type() == SimWindow.UP || e.type() == SimWindow.CANCEL) touchTarget = null;
  }

  /**
   * As InputDispatcher on ACTION_DOWN: every window above the touched one that has FLAG_WATCH_OUTSIDE_TOUCH and does
   * not contain the point gets an ACTION_OUTSIDE (coordinates in its own window). Compose's Popup sets the flag and
   * dismisses on it, so an outside tap closes tooltips, popovers and dropdowns whether or not they are focusable.
   */
  private void sendOutsideTouches(List<View> roots, View target, SimWindow.Event e, long now) {
    int from = roots.indexOf(target) + 1;
    if (from <= 0) return;
    List<View> watchers = new java.util.ArrayList<>();
    for (int i = from; i < roots.size(); i++) {
      View r = roots.get(i);
      if (isUntouchable(r) || r.getVisibility() != View.VISIBLE || r.getWidth() == 0 || r.getHeight() == 0) continue;
      if (!(r.getLayoutParams() instanceof WindowManager.LayoutParams wl)
          || (wl.flags & WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH) == 0) continue;
      int[] at = position(r);
      boolean inside = e.x() >= at[0] && e.x() < at[0] + r.getWidth() && e.y() >= at[1] && e.y() < at[1] + r.getHeight();
      if (!inside) watchers.add(r);
    }
    for (View r : watchers) {  // collected first: a dismissal removes the window from the stack
      int[] at = position(r);
      MotionEvent m = MotionEvent.obtain(downTime, now, MotionEvent.ACTION_OUTSIDE, e.x(), e.y(), 0);
      m.offsetLocation(-at[0], -at[1]);
      m.setSource(InputDevice.SOURCE_TOUCHSCREEN);
      r.dispatchTouchEvent(m);
      m.recycle();
    }
  }

  /** FLAG_NOT_TOUCHABLE: InputDispatcher never targets the window with a pointer event, inside it or not. */
  private static boolean isUntouchable(View root) {
    return root.getLayoutParams() instanceof WindowManager.LayoutParams wl
        && (wl.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0;
  }

  /**
   * Whether a touch outside this window goes on to the windows behind it. As InputDispatcher's isTouchModal: a window
   * is touch-modal only when it is focusable and has no FLAG_NOT_TOUCH_MODAL, so a non-focusable popup (a slider's
   * value tooltip) takes only the touches inside it. Robolectric's UiAutomation injection, used in test runs, has the
   * same rule.
   */

  private static boolean isTouchThrough(View root) {
    ViewGroup.LayoutParams lp = root.getLayoutParams();
    return lp instanceof WindowManager.LayoutParams wl
        && (wl.flags & (WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)) != 0;
  }

  // Two fingers (Option-drag, trackpad pinch and rotate, the `pinch` command): the first finger follows the event,
  // the second mirrors it around a centre, or with value 1 keeps its offset so both move together.
  private float centreX;
  private float centreY;
  private float offsetX;
  private float offsetY;
  private boolean parallel;

  private void dispatchTouch2(SimWindow.Event e, long now) {
    if (e.type() == SimWindow.TOUCH2_CENTRE) {
      centreX = e.x();
      centreY = e.y();
      return;
    }
    float x1 = e.x();
    float y1 = e.y();
    if (e.type() == SimWindow.TOUCH2_DOWN) TouchMode.set(true);
    if (e.type() == SimWindow.TOUCH2_DOWN) {
      parallel = e.value() == 1;
      offsetX = 2 * (centreX - x1);
      offsetY = 2 * (centreY - y1);
    }
    float x2 = parallel ? x1 + offsetX : 2 * centreX - x1;
    float y2 = parallel ? y1 + offsetY : 2 * centreY - y1;
    if (e.type() == SimWindow.TOUCH2_DOWN) {
      dispatchTouch(new SimWindow.Event(SimWindow.DOWN, x1, y1, 0), now);
      if (touchTarget != null) touchTarget.dispatchTouchEvent(twoFingers(MotionEvent.ACTION_POINTER_DOWN, now, x1, y1, x2, y2));
    } else if (touchTarget != null && e.type() == SimWindow.TOUCH2_MOVE) {
      touchTarget.dispatchTouchEvent(twoFingers(MotionEvent.ACTION_MOVE, now, x1, y1, x2, y2));
    } else if (touchTarget != null) {
      touchTarget.dispatchTouchEvent(twoFingers(MotionEvent.ACTION_POINTER_UP, now, x1, y1, x2, y2));
      dispatchTouch(new SimWindow.Event(SimWindow.UP, x1, y1, 0), now);
    }
  }

  private MotionEvent twoFingers(int action, long now, float x1, float y1, float x2, float y2) {
    MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[2];
    MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[2];
    float[][] at = {{x1, y1}, {x2, y2}};
    for (int i = 0; i < 2; i++) {
      props[i] = new MotionEvent.PointerProperties();
      props[i].id = i;
      props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
      coords[i] = new MotionEvent.PointerCoords();
      coords[i].x = at[i][0];
      coords[i].y = at[i][1];
      coords[i].pressure = 1;
      coords[i].size = 1;
    }
    int masked = action == MotionEvent.ACTION_MOVE ? action : action | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
    MotionEvent m = MotionEvent.obtain(downTime, now, masked, 2, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    m.offsetLocation(-touchDx, -touchDy);  // raw on the screen, x and y in the window
    return m;
  }

  private void dispatchWheel(SimWindow.Event e, long now, boolean rotary) {
    MotionEvent.PointerProperties props = new MotionEvent.PointerProperties();
    props.id = 0;
    props.toolType = MotionEvent.TOOL_TYPE_MOUSE;
    MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
    coords.x = e.x();
    coords.y = e.y();
    // On a watch the wheel is the crown: rotary input (what Wear's rotary scrolling reads), not a mouse wheel.
    if (rotary) props.toolType = MotionEvent.TOOL_TYPE_UNKNOWN;
    coords.setAxisValue(rotary ? MotionEvent.AXIS_SCROLL : MotionEvent.AXIS_VSCROLL, e.value());
    MotionEvent m = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1,
        new MotionEvent.PointerProperties[] {props}, new MotionEvent.PointerCoords[] {coords},
        0, 0, 1f, 1f, 0, 0, rotary ? InputDevice.SOURCE_ROTARY_ENCODER : InputDevice.SOURCE_MOUSE, 0);
    List<View> roots = rootViews();
    // Rotary input goes to the focused window, as keys do; a mouse wheel to the topmost.
    View top = rotary ? keyTarget(roots) : null;
    for (int i = roots.size() - 1; !rotary && i >= 0 && top == null; i--) {
      if (!isUntouchable(roots.get(i))) top = roots.get(i);  // not an untouchable overlay's
    }
    if (top != null) {
      int[] at = position(top);
      m.offsetLocation(-at[0], -at[1]);  // raw on the screen, x and y in the window
      top.dispatchGenericMotionEvent(m);
    }
    m.recycle();
  }

  /** A raw key press; the window sends meta 0, and the `key` command can add modifiers. */
  private void sendKey(int code, int meta, long now) {
    List<View> roots = rootViews();
    View root = keyTarget(roots);
    if (root == null) return;
    if (NATIVE_GLES_INPUT && meta == 0 && (code == KeyEvent.KEYCODE_SPACE || code == KeyEvent.KEYCODE_DEL
        || code == KeyEvent.KEYCODE_FORWARD_DEL) && editInput(root, null, code)) return;
    // As a hardware keyboard sends a shortcut: each modifier pressed first and released last, and every event
    // marked as coming from a keyboard. Compose ignores Ctrl+A and the like without that.
    int[] modifiers = {KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_META_LEFT};
    int[] masks = {KeyEvent.META_CTRL_ON, KeyEvent.META_SHIFT_ON, KeyEvent.META_ALT_ON, KeyEvent.META_META_ON};
    int held = 0;
    for (int i = 0; i < modifiers.length; i++) {
      if ((meta & masks[i]) == 0) continue;
      held |= masks[i] | metaSide(masks[i]);
      sendKeyEvent(root, keyboardEvent(now, KeyEvent.ACTION_DOWN, modifiers[i], held));
    }
    sendKeyEvent(root, keyboardEvent(now, KeyEvent.ACTION_DOWN, code, meta));
    sendKeyEvent(root, keyboardEvent(now, KeyEvent.ACTION_UP, code, meta));
    for (int i = modifiers.length - 1; i >= 0; i--) {
      if ((meta & masks[i]) == 0) continue;
      held &= ~(masks[i] | metaSide(masks[i]));
      sendKeyEvent(root, keyboardEvent(now, KeyEvent.ACTION_UP, modifiers[i], held));
    }
  }

  /** A key event to its window, unless leaving touch mode used it up (TouchMode.key: a device's early input stage). */
  private static void sendKeyEvent(View root, KeyEvent k) {
    if (!TouchMode.key(root, k)) root.dispatchKeyEvent(k);
  }

  private static int metaSide(int mask) {
    return mask == KeyEvent.META_CTRL_ON ? KeyEvent.META_CTRL_LEFT_ON : mask == KeyEvent.META_SHIFT_ON ? KeyEvent.META_SHIFT_LEFT_ON
        : mask == KeyEvent.META_ALT_ON ? KeyEvent.META_ALT_LEFT_ON : KeyEvent.META_META_LEFT_ON;
  }

  private static KeyEvent keyboardEvent(long now, int action, int code, int meta) {
    return new KeyEvent(now, now, action, code, 0, meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
  }

  /**
   * The window key events go to: the topmost window that is shown, has a size and takes focus (no FLAG_NOT_FOCUSABLE),
   * as a device's input dispatcher gives keys to the focused window. An empty overlay added after the activity's window
   * (issue 123) is hidden or zero-sized, so it gets no keys, and a focusable dialog above the activity gets them. Window
   * focus is not used: in a snapshot run the activity's window keeps it while a dialog is on top. Null when none qualifies.
   */
  static View keyTarget(List<View> roots) {
    for (int i = roots.size() - 1; i >= 0; i--) {
      View r = roots.get(i);
      if (r.getVisibility() != View.VISIBLE || r.getWidth() == 0 || r.getHeight() == 0) continue;
      ViewGroup.LayoutParams lp = r.getLayoutParams();
      if (lp instanceof WindowManager.LayoutParams wl && (wl.flags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0) continue;
      return r;
    }
    return null;
  }

  /** PASTED: text put in whole, as an IME commits it; its key events keep touch mode (FLAG_KEEP_TOUCH_MODE), as an IME's do. */
  private void sendChar(char ch, long now, boolean pasted) {
    List<View> roots = rootViews();
    View root = keyTarget(roots);
    if (root == null) return;
    // debt: CHAR carries one UTF-16 unit. Send supplementary characters through a whole-text event when available.
    if (NATIVE_GLES_INPUT && !Character.isSurrogate(ch) && editInput(root, String.valueOf(ch), 0)) return;
    KeyEvent[] events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(new char[] {ch});
    if (events != null) {
      for (KeyEvent k : events) {
        sendKeyEvent(root, pasted ? KeyEvent.changeFlags(k, k.getFlags() | KeyEvent.FLAG_KEEP_TOUCH_MODE) : k);
      }
    }
  }

  private static boolean editInput(View root, String text, int code) {
    View editor = root.findFocus();
    // Keep Android text widgets on their normal hardware-key path.
    if (editor == null || editor instanceof TextView) return false;
    InputConnection connection = editor.onCreateInputConnection(new EditorInfo());
    if (connection == null) return false;
    try {
      if (text != null) return connection.commitText(text, 1);
      if (code == KeyEvent.KEYCODE_SPACE) return connection.commitText(" ", 1);
      CharSequence selection = connection.getSelectedText(0);
      if (selection != null && selection.length() != 0) return connection.commitText("", 1);
      return connection.deleteSurroundingTextInCodePoints(
          code == KeyEvent.KEYCODE_DEL ? 1 : 0, code == KeyEvent.KEYCODE_FORWARD_DEL ? 1 : 0);
    } finally {
      connection.closeConnection();
    }
  }

  // ---------------------------------------------------------------- rendering

  /**
   * Whether the first frame can be drawn: the bottom window that is shown and has a size is laid out. Windows that are
   * hidden or empty do not count, as on a device: an app's overlay added before its activity that never gets a size
   * (an empty ComposeView, 0x0) was the bottom window, and the first frame waited for it for good (issue 83).
   */
  private static boolean laidOut(List<View> roots) {
    for (View r : roots) {
      if (HwRenderer.drawn(r) && r.getHeight() != 0) return !r.isLayoutRequested();
    }
    return false;
  }

  /**
   * Whether the screen needs a new frame: a window that is drawn has changed, or the windows drawn are not those of
   * the last frame (one was added, removed, shown or hidden). Hidden windows do not count: HwRenderer skips them, so
   * nothing clears their dirty flags, and a window below the top activity that was invalidated after it was hidden (a
   * video screen's: its status bar background) made every loop turn draw a frame, 150-400 a second, no vsync waited for.
   */
  private boolean needsFrame(List<View> roots) {
    int n = 0;
    for (View r : roots) {
      if (!HwRenderer.drawn(r)) continue;
      if (r.isDirty() || n >= lastDrawn.size() || lastDrawn.get(n) != r) return true;
      n++;
    }
    return n != lastDrawn.size();
  }

  /** The windows the last frame drew, bottom to top. */
  private List<View> lastDrawn = List.of();

  /** Where a window sits on screen, from its layout params (the window manager's job on a device). */
  private int[] position(View root) {
    return position(root, root.getWidth(), root.getHeight());
  }

  /** Where a window of this size goes: its gravity and offsets on the display. */
  private int[] position(View root, int rw, int rh) {
    int x = 0;
    int y = 0;
    if (root.getLayoutParams() instanceof WindowManager.LayoutParams appLp) {
      // The window's attributes as ViewRootImpl sends them (mWindowAttributes: adjustLayoutParamsForCompatibility
      // drops the status bar from the fitted types for FLAG_LAYOUT_IN_SCREEN, FLAG_TRANSLUCENT_STATUS and the like),
      // which Robolectric sized the frame from; the app's own params otherwise.
      WindowManager.LayoutParams lp = windowAttributes(root, appLp);
      // As the window manager places it (WindowLayout.computeFrames): in the parent frame, the display less the
      // insets of the types and sides the window fits (a dialog's system bars, unless hidden; none for an
      // edge-to-edge activity window), by its gravity, offsets and margins, then kept on that frame
      // (Gravity.applyDisplay). An axis with no pull to either side (NO_GRAVITY, the default) is centred. On the whole
      // display, a dialog with BOTTOM gravity sat over the navigation bar (issue 506). Not done: the display cutout's
      // safe area, an IME-inset parent frame and multi-window modes.
      // A sub-window (a PopupWindow: a panel attached to its activity's window) is placed in the window it is attached
      // to, unless FLAG_LAYOUT_IN_SCREEN, and kept on the display frame all the same, except with FLAG_LAYOUT_NO_LIMITS
      // (a popup with clipping off), whose display frame has no bounds.
      android.graphics.Rect display = displayFrame(lp);
      android.graphics.Rect attached = attachedFrame(root, lp);
      boolean inScreen = (lp.flags & WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN) != 0;
      android.graphics.Rect parent = attached != null && !inScreen ? attached : display;
      android.graphics.Rect out = new android.graphics.Rect();
      int gravity = Gravity.getAbsoluteGravity(lp.gravity, root.getLayoutDirection());
      Gravity.apply(gravity, rw, rh, parent, (int) (lp.x + lp.horizontalMargin * parent.width()),
          (int) (lp.y + lp.verticalMargin * parent.height()), out);
      boolean noLimits = (lp.flags & WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS) != 0
          && lp.type != WindowManager.LayoutParams.TYPE_SYSTEM_ERROR;
      if (!noLimits) Gravity.applyDisplay(gravity, display, out);
      x = out.left;
      y = out.top;
    }
    return new int[] {x, y};
  }

  /** ViewRootImpl's copy of a window's attributes, or the params given when it has none. */
  private static WindowManager.LayoutParams windowAttributes(View root, WindowManager.LayoutParams lp) {
    ViewRootImpl vri = root.getViewRootImpl();
    if (vri == null) return lp;
    try {
      Object attrs = WINDOW_ATTRIBUTES.get(vri);
      return attrs instanceof WindowManager.LayoutParams a ? a : lp;
    } catch (IllegalAccessException e) {
      return lp;
    }
  }

  private static final java.lang.reflect.Field WINDOW_ATTRIBUTES;

  static {
    try {
      WINDOW_ATTRIBUTES = ViewRootImpl.class.getDeclaredField("mWindowAttributes");
      WINDOW_ATTRIBUTES.setAccessible(true);
    } catch (NoSuchFieldException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  /**
   * The display less the insets this window fits ({@code getFitInsetsTypes}, {@code getFitInsetsSides}, visible ones
   * unless it ignores visibility). The bars come from the display's SystemUi: a window's own insets state has them
   * clipped to the frame Robolectric gave it.
   */
  private android.graphics.Rect displayFrame(WindowManager.LayoutParams lp) {
    android.graphics.Rect display = new android.graphics.Rect(0, 0, w, h);
    int types = lp.getFitInsetsTypes();
    if (types == 0) return display;
    android.graphics.Insets in = SystemBars.fitInsets(types, lp.isFitInsetsIgnoringVisibility());
    int sides = lp.getFitInsetsSides();
    return new android.graphics.Rect(
        (sides & WindowInsets.Side.LEFT) != 0 ? in.left : 0,
        (sides & WindowInsets.Side.TOP) != 0 ? in.top : 0,
        w - ((sides & WindowInsets.Side.RIGHT) != 0 ? in.right : 0),
        h - ((sides & WindowInsets.Side.BOTTOM) != 0 ? in.bottom : 0));
  }

  /**
   * For a sub-window (TYPE_APPLICATION_PANEL and the like, whose token is its parent window's), where Host shows the
   * window it is attached to; null for any other window, or when that window is not found.
   */
  private android.graphics.Rect attachedFrame(View root, WindowManager.LayoutParams lp) {
    if (lp.type < WindowManager.LayoutParams.FIRST_SUB_WINDOW || lp.type > WindowManager.LayoutParams.LAST_SUB_WINDOW
        || lp.token == null) {
      return null;
    }
    for (View r : rootViews()) {
      if (r == root || r.getWindowToken() != lp.token) continue;
      int[] at = position(r);
      return new android.graphics.Rect(at[0], at[1], at[0] + r.getWidth(), at[1] + r.getHeight());
    }
    return null;
  }

  /** The clock when the last frame was drawn (ms). */
  private long lastRenderMs;

  /**
   * Under a frame rate cap, a frame only once the clock reaches the cap's grid line after the last one. The
   * Choreographer's frames fall on those lines already (alignFrameDelay); this holds back the rest, windows dirtied
   * outside a traversal (a View invalidated from another handler, a TextureView's new picture), which otherwise drew
   * on any loop turn, up to 120 a second.
   */
  private static boolean capAllowsFrame(long lastMs) {
    long hz = gridHz();
    if (hz >= 120) return true;
    return SystemClock.uptimeMillis() >= lineAfter(lineAtOrBefore(lastMs, hz), hz);
  }

  private boolean capAllowsFrame() {
    if (postInputFrames > 0 || fastTransitionMs > 0) return true;
    return capAllowsFrame(lastRenderMs);
  }

  private boolean deferRaster() {
    return !firstFrame && Boolean.getBoolean("apksim.lazyRaster")
        && !SimWindow.displayAvailable() && !FrameStream.active() && !FlightRecorder.screen
        && !SharedSurface.active();
  }

  private void flushRaster() {
    if (!rasterDirty && !hw.isSurfaceTrimmed()) return;
    hw.draw(rootViews(), this::position);
    rasterDirty = false;
  }

  private void render(List<View> roots) {
    settledTreeFrame = -1;
    lastRenderMs = SystemClock.uptimeMillis();
    lastDrawn = roots.stream().filter(HwRenderer::drawn).toList();
    if (deferRaster()) {
      hw.recordOnly(roots);
      rasterDirty = true;
    } else {
      hw.draw(roots, this::position);
      rasterDirty = false;
    }
    frames++;
    Inspect.frame(frames, roots);  // `ui rev`
    if (postInputFrames > 0) postInputFrames--;
  }

  /** The display changed size (rotation, resizing, another device): the renderer, the window and screenshots follow. */
  private void resizeDisplay(int newW, int newH, boolean actualSize) {
    w = newW;
    h = newH;
    hw.resize(w, h, actualSize);
  }

  /** What a replay uses of the Host: commands, the latest frame, the frame count, the exit. */
  private Replay.HostSide replaySide() {
    return new Replay.HostSide() {
      @Override
      public String run(String[] command) throws Exception {
        return runCommand(command);
      }

      @Override
      public Bitmap screen() {
        flushRaster();
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        boolean[] got = {false};
        hw.withLatestFrame(pixels -> {
          if (pixels.capacity() < w * h * 4) return;
          pixels.rewind();
          b.copyPixelsFromBuffer(pixels);
          pixels.rewind();
          got[0] = true;
        });
        if (got[0]) return b;
        b.recycle();
        return null;
      }

      @Override
      public long frames() {
        return frames;
      }

      @Override
      public void exit(int code, String why) {
        Host.exit(code, why);
      }
    };
  }

  /**
   * {@code display}: as a device's screencap, with the drawn system UI (keyboard, bars) over the app, if there is a window.
   * The bitmap is made for the shot and freed after it: kept for the life of the instance it held a display's worth of
   * native memory (5.9 MB on a phone, 16 MB on a tablet) that only screenshots use.
   */
  /**
   * The screen in the skin's frame (shot --skin): the frame turned and scaled as the window draws it, the app's
   * pixels at its screen, clipped to its corners or mask; transparent outside the device.
   */
  private void saveSkinned(String path, Skinning.Layout l) throws Exception {
    flushRaster();
    Bitmap screen = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    Bitmap out = Bitmap.createBitmap(l.outerW(), l.outerH(), Bitmap.Config.ARGB_8888);
    try {
      hw.withLatestFrame(pixels -> {
        pixels.rewind();
        screen.copyPixelsFromBuffer(pixels);
        pixels.rewind();
      });
      android.graphics.Canvas c = new android.graphics.Canvas(out);
      android.graphics.Paint smooth = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG | android.graphics.Paint.ANTI_ALIAS_FLAG);
      android.graphics.RectF at = new android.graphics.RectF(l.screenX(), l.screenY(), l.screenX() + w, l.screenY() + h);
      byte[] maskPng = Skinning.maskImage();
      // The hole, black (what a few pixels between it and the display show, as a device's glass), and the app's pixels
      // in it, in one layer clipped to the screen's shape: its rounded corners, or its mask turned and stretched over
      // the hole, as the window stretches it. Outside that shape both stay transparent.
      android.graphics.RectF hole = new android.graphics.RectF(l.holeX(), l.holeY(), l.holeX() + l.holeW(), l.holeY() + l.holeH());
      int layer = c.saveLayer(hole, null);
      if (maskPng == null && l.cornerRadius() > 0) {
        android.graphics.Path round = new android.graphics.Path();
        round.addRoundRect(hole, l.cornerRadius(), l.cornerRadius(), android.graphics.Path.Direction.CW);
        c.clipPath(round);
      }
      c.drawColor(android.graphics.Color.BLACK);
      c.drawBitmap(screen, l.screenX(), l.screenY(), null);
      if (maskPng != null) {
        Bitmap mask = android.graphics.BitmapFactory.decodeByteArray(maskPng, 0, maskPng.length);
        android.graphics.Paint dstIn = new android.graphics.Paint(smooth);
        dstIn.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN));
        int q = l.quarterTurns();
        int tw = q % 2 == 1 ? mask.getHeight() : mask.getWidth(), th = q % 2 == 1 ? mask.getWidth() : mask.getHeight();
        android.graphics.Matrix fit = turned(mask.getWidth(), mask.getHeight(), q, 1f, 0, 0);
        fit.postScale((float) l.holeW() / tw, (float) l.holeH() / th);
        fit.postTranslate(l.holeX(), l.holeY());
        c.drawBitmap(mask, fit, dstIn);
        mask.recycle();
      }
      c.restoreToCount(layer);
      int[] turns = new int[1];
      byte[] framePng = Skinning.frameImage(l, turns);
      Bitmap frame = android.graphics.BitmapFactory.decodeByteArray(framePng, 0, framePng.length);
      c.drawBitmap(frame, turned(frame.getWidth(), frame.getHeight(), turns[0], (float) l.k(), 0, 0), smooth);
      frame.recycle();
      try (FileOutputStream o = new FileOutputStream(path)) {
        out.compress(Bitmap.CompressFormat.PNG, 100, o);
      }
    } finally {
      screen.recycle();
      out.recycle();
    }
  }

  /**
   * An image of iw x ih turned by q quarter turns counterclockwise (Skinning.turnRect: q 1 puts its top edge on the
   * left), scaled by k and moved to (dx, dy).
   */
  private static android.graphics.Matrix turned(int iw, int ih, int q, float k, float dx, float dy) {
    android.graphics.Matrix m = new android.graphics.Matrix();
    float[] v = switch (q & 3) {
      case 1 -> new float[] {0, 1, 0, -1, 0, iw, 0, 0, 1};
      case 2 -> new float[] {-1, 0, iw, 0, -1, ih, 0, 0, 1};
      case 3 -> new float[] {0, -1, ih, 1, 0, 0, 0, 0, 1};
      default -> new float[] {1, 0, 0, 0, 1, 0, 0, 0, 1};
    };
    m.setValues(v);
    m.postScale(k, k);
    m.postTranslate(dx, dy);
    return m;
  }

  /** " cutout=[l,t][r,b] safe=Insets{...} corners=r,r,r,r" as the window's insets give them (a skin's: SkinShape); "" for none. */
  private static String cutoutAndCorners(android.view.WindowInsets wi) {
    StringBuilder b = new StringBuilder();
    android.view.DisplayCutout c = wi.getDisplayCutout();
    if (c != null) {
      b.append(" cutout=");
      for (android.graphics.Rect r : c.getBoundingRects()) b.append(r.toShortString());
      b.append(" safe=").append(wi.getInsets(android.view.WindowInsets.Type.displayCutout()));
    }
    StringBuilder corners = new StringBuilder();
    for (int p = 0; p < 4; p++) {
      android.view.RoundedCorner rc = wi.getRoundedCorner(p);
      corners.append(p > 0 ? "," : "").append(rc == null ? 0 : rc.getRadius());
    }
    if (!corners.toString().equals("0,0,0,0")) b.append(" corners=").append(corners);
    return b.toString();
  }

  private void saveFrame(String path, boolean display) throws Exception {
    flushRaster();
    Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    try {
      hw.withLatestFrame(pixels -> {
        pixels.rewind();
        bitmap.copyPixelsFromBuffer(pixels);
        pixels.rewind();
      });
      if (display && SimWindow.displayAvailable()) {
        ByteBuffer shot = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder());
        if (SimWindow.displayImage(shot, w, h)) {
          shot.rewind();
          bitmap.copyPixelsFromBuffer(shot);
        }
      }
      try (FileOutputStream out = new FileOutputStream(path)) {
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
      }
    } finally {
      bitmap.recycle();
    }
  }

  // ---------------------------------------------------------------- control channel

  /** A Mac menu item (Device, Features, Debug...): the same as its control command. */
  private void menuCommand(int tag) {
    String cmd = DeviceControls.menuCommand(tag);
    if (cmd == null) return;
    try {
      System.err.println("[apksim] menu: " + cmd + " -> " + runCommand(cmd.split(" ")));
    } catch (Crashes.AppCrash crash) {
      System.err.println("[apksim] menu: " + cmd + ": the app crashed");
      throw crash;  // to Host's crash path, as a command's
    } catch (Exception ex) {
      System.err.println("[apksim] menu: " + cmd + " failed: " + ex);
    }
  }

  /**
   * Puts each window where Host shows it as far as its views know: AttachInfo's window position, which
   * getLocationOnScreen, accessibility's boundsInScreen and the window's matrix to the screen read, and the frame's top
   * left, which ViewRootImpl copies into it on each traversal. Robolectric's window session places a window that is
   * not full-screen (a centred dialog) inside the bars' insets, not where the window manager would (with
   * useRequestedSize off, a display-sized frame at lp.x/lp.y), so its views reported positions inside the window as
   * screen positions: a dialog's nodes sat at the top left, where `tap-text` and UiAutomator then tapped.
   * The frame's size is left as it is (it sets the window's measure specs and insets); a relayout puts Robolectric's
   * frame back, and the next loop turn moves it again.
   */
  private void syncWindowPositions(List<View> roots) {
    for (View root : roots) {
      ViewRootImpl vr = root.getViewRootImpl();
      if (vr == null) continue;
      try {
        Object attach = WindowPosition.ATTACH.get(vr);
        if (attach == null) continue;
        int[] at = position(root);
        android.graphics.Rect frame = (android.graphics.Rect) WindowPosition.FRAME.get(vr);
        if (frame.left != at[0] || frame.top != at[1]) frame.offsetTo(at[0], at[1]);
        if (WindowPosition.LEFT.getInt(attach) != at[0] || WindowPosition.TOP.getInt(attach) != at[1]) {
          WindowPosition.LEFT.setInt(attach, at[0]);
          WindowPosition.TOP.setInt(attach, at[1]);
        }
      } catch (IllegalAccessException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  /** ViewRootImpl's mAttachInfo and mWinFrame and AttachInfo's mWindowLeft/mWindowTop, looked up once. */
  private static final class WindowPosition {
    static final java.lang.reflect.Field ATTACH;
    static final java.lang.reflect.Field FRAME;
    static final java.lang.reflect.Field LEFT;
    static final java.lang.reflect.Field TOP;

    static {
      try {
        ATTACH = ViewRootImpl.class.getDeclaredField("mAttachInfo");
        FRAME = ViewRootImpl.class.getDeclaredField("mWinFrame");
        Class<?> info = Class.forName("android.view.View$AttachInfo", false, ViewRootImpl.class.getClassLoader());
        LEFT = info.getDeclaredField("mWindowLeft");
        TOP = info.getDeclaredField("mWindowTop");
        for (java.lang.reflect.Field f : new java.lang.reflect.Field[] {ATTACH, FRAME, LEFT, TOP}) f.setAccessible(true);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  /**
   * A window's top left on the screen: where Host places it in a running instance (its views learn it each loop turn,
   * {@link #syncWindowPositions}, so this does not wait for that), else where the window manager put it (test runs).
   * Main thread.
   */
  static int[] screenPosition(View root) {
    int[] at = screenPositionIfRunning(root);
    if (at != null) return at;
    at = new int[2];
    root.getLocationOnScreen(at);
    return at;
  }

  /** Where Host shows a window, or null when no Host is running (a test run). Main thread. */
  static int[] screenPositionIfRunning(View root) {
    Host h = current;
    return h == null ? null : h.position(root);
  }

  /** Where Host will show a window once it is laid out at this size (a relayout's, measured), or null. */
  static int[] screenPositionIfRunning(View root, int width, int height) {
    Host h = current;
    return h == null ? null : h.position(root, width, height);
  }

  /**
   * A control command from code already on the main thread (UiAutomation.executeShellCommand from a test or app
   * callback), which cannot wait for the loop to take it from Control.QUEUE. Null when no Host is running.
   */
  static String runOnMain(String[] a) throws Exception {
    Host h = current;
    return h == null ? null : h.runCommand(a);
  }

  private String runCommand(String[] a) throws Exception {
    FlightRecorder.commandRan(a);
    switch (a[0]) {
      case "rec" -> {
        return recorder.command(a);
      }
      case "replay" -> {
        return Replay.commandNow();
      }
      case "tap" -> {
        float x = Float.parseFloat(a[1]);
        float y = Float.parseFloat(a[2]);
        pendingScript.add(new SimWindow.Event(SimWindow.DOWN, x, y, 0));
        pendingScript.add(new SimWindow.Event(SimWindow.UP, x, y, 0));
      }
      case "swipe", "drag" -> {
        // swipe X1 Y1 X2 Y2 [MS]: a finger moving over that much real time (300 ms by default, as `input swipe`) and
        // lifting at the end point as a device does, so the release velocity flings in proportion. drag: the same,
        // a fixed series of points, then still for 120 ms and 24 moves (or 250 ms) before lifting, so it never flings: a
        // scroll by a fixed distance (Drag).
        long ms = a.length > 5 ? Long.parseLong(a[5]) : 300;
        drags.add(new Drag(Float.parseFloat(a[1]), Float.parseFloat(a[2]), Float.parseFloat(a[3]), Float.parseFloat(a[4]), ms, a[0].equals("drag")));
        pendingScript.add(new SimWindow.Event(DRAG, Float.parseFloat(a[1]), Float.parseFloat(a[2]), 0));
        return "ok";
      }
      case "fast-drag" -> {
        // Synchronous drag in simulated time (scripts/crawl.py): same fixed series of points and zero-fling hold
        // moves as `drag`, without sleeping real wall time between intermediate frames.
        float x1 = Float.parseFloat(a[1]), y1 = Float.parseFloat(a[2]);
        float x2 = Float.parseFloat(a[3]), y2 = Float.parseFloat(a[4]);
        long ms = a.length > 5 ? Long.parseLong(a[5]) : 300;
        fastDrag(x1, y1, x2, y2, ms);
        return "ok";
      }
      case "touch" -> {
        // touch down|move|up|cancel X Y: one finger's event, for input that arrives as separate events
        // (UiAutomation's injectInputEvent from an instrumentation started over adb).
        int type = switch (a[1]) {
          case "down" -> SimWindow.DOWN;
          case "move" -> SimWindow.MOVE;
          case "up" -> SimWindow.UP;
          case "cancel" -> SimWindow.CANCEL;
          default -> throw new IllegalArgumentException("touch down|move|up|cancel X Y");
        };
        pendingScript.add(new SimWindow.Event(type, Float.parseFloat(a[2]), Float.parseFloat(a[3]), 0));
      }
      case "wheel" -> pendingScript.add(new SimWindow.Event(SimWindow.WHEEL, Float.parseFloat(a[1]), Float.parseFloat(a[2]), Float.parseFloat(a[3])));
      case "type" -> {
        for (char ch : String.join(" ", java.util.Arrays.copyOfRange(a, 1, a.length)).toCharArray()) {
          pendingScript.add(new SimWindow.Event(SimWindow.CHAR, 0, 0, ch));
        }
      }
      case "type64" -> {
        // type64 BASE64: UTF-8 text typed as it is, spaces included (a command line splits on whitespace).
        String text = new String(java.util.Base64.getDecoder().decode(a.length > 1 ? a[1] : ""), java.nio.charset.StandardCharsets.UTF_8);
        text.codePoints().forEach(cp -> {
          for (char ch : Character.toChars(cp)) pendingScript.add(new SimWindow.Event(SimWindow.CHAR, 0, 0, ch));
        });
      }
      case "back" -> pendingScript.add(new SimWindow.Event(SimWindow.BACK, 0, 0, 0));
      case "backgesture" -> {
        return backGesture(a);
      }
      case "pinch" -> {
        // pinch CX CY FROM TO [ms]: two fingers FROM px apart, moving to TO px apart around CX,CY (zoom in: TO > FROM).
        float cx = Float.parseFloat(a[1]);
        float cy = Float.parseFloat(a[2]);
        float from = Float.parseFloat(a[3]);
        float to = Float.parseFloat(a[4]);
        int steps = Math.max(2, (a.length > 5 ? Integer.parseInt(a[5]) : 300) / 8);
        pendingScript.add(new SimWindow.Event(SimWindow.TOUCH2_CENTRE, cx, cy, 0));
        pendingScript.add(new SimWindow.Event(SimWindow.TOUCH2_DOWN, cx - from / 2, cy, 0));
        for (int i = 1; i <= steps; i++) {
          float d = from + (to - from) * i / steps;
          pendingScript.add(new SimWindow.Event(SimWindow.TOUCH2_MOVE, cx - d / 2, cy, 0));
        }
        pendingScript.add(new SimWindow.Event(SimWindow.TOUCH2_UP, cx - to / 2, cy, 0));
      }
      case "rotary" -> {
        // rotary N: the crown turned N notches (positive: clockwise, scrolling down), as rotary input on any device.
        float n = Float.parseFloat(a[1]);
        pendingScript.add(new SimWindow.Event(SimWindow.ROTARY, 0, 0, -n));
      }
      case "key" -> {
        // key NAME [COUNT] [ctrl|shift|alt|meta ...]: a raw key, such as DEL, MOVE_END or A with ctrl.
        int code = KeyEvent.keyCodeFromString("KEYCODE_" + a[1].toUpperCase());
        if (code == KeyEvent.KEYCODE_UNKNOWN) return "unknown key: " + a[1];
        int count = 1;
        int meta = 0;
        for (int i = 2; i < a.length; i++) {
          switch (a[i]) {
            case "ctrl" -> meta |= KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
            case "shift" -> meta |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
            case "alt" -> meta |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
            case "meta" -> meta |= KeyEvent.META_META_ON | KeyEvent.META_META_LEFT_ON;
            default -> count = Integer.parseInt(a[i]);
          }
        }
        for (int i = 0; i < count; i++) pendingScript.add(new SimWindow.Event(SimWindow.KEY, meta, 0, code));
      }
      case "paste" -> {
        // Queued with the other scripted input rather than through the window, so a tap sent after a paste
        // lands after the last pasted character (a sign-in's Connect after its password).
        String text = SimWindow.clipboardText();
        int n = 0;
        for (char ch : text == null ? new char[0] : text.toCharArray()) {
          if (ch == '\n' || ch == '\r') continue;  // A copied password often carries a trailing newline.
          pendingScript.add(new SimWindow.Event(SimWindow.CHAR, 0, SimWindow.PASTED, ch));
          n++;
        }
        return "pasted " + n + " characters";
      }
      case "shot" -> {
        // shot FILE: the app's pixels; --display: as the display shows them (bars, keyboard); --skin: in the skin's frame.
        boolean display = a.length > 2 && a[1].equals("--display");
        boolean skinned = a.length > 2 && a[1].equals("--skin");
        if (skinned) {
          Skinning.Layout l = Skinning.layout(w, h, SkinShape.rotation);
          if (l == null) return "error: no skin (skin NAME, or --skin at launch)";
          saveSkinned(a[2], l);
        } else {
          saveFrame(display ? a[2] : a[1], display);
        }
      }
      case "restart" -> {
        return restart(a.length > 1 ? a[1] : null);
      }
      case "autofill" -> {
        // autofill [on|off]: where the saved sign-in is (Autofill.state); scripts/crawl.py --autofill waits for it before
        // reading a screen, stops it looking once a start's sign-in is settled, and has it look again after its restarts.
        // `autofill fill FIELDS`: sign in with values the sender hands over instead (Autofill.given), --no-autofill too:
        // that switch keeps the owner's saved sign-ins out of an instance, and these are not theirs.
        String op = a.length > 1 ? a[1] : "";
        if (op.equals("fill")) {
          Autofill given = a.length == 3 ? Autofill.given(a[2]) : null;
          if (given == null) return "error: autofill fill FIELDS (URL-encoded: Label=value&...&submit=Button)";
          autofill = given;
          System.err.println("[apksim] autofill given: " + given.names());
          return given.state();
        }
        if (!op.isEmpty() && !op.equals("on") && !op.equals("off")) return "error: autofill [on|off|fill FIELDS]";
        if (autofill != null) {
          if (op.equals("off")) return autofill.disarm();
          if (op.equals("on")) autofill.rearm();
          return autofill.state();
        }
        return Boolean.getBoolean("apksim.noAutofill") ? "off (--no-autofill)" : "none: no saved sign-in for this app";
      }
      case "diff" -> {
        // diff GOLDEN.png ACTUAL.png [MAP.png] [DELTA]: how many pixels differ by more than DELTA in any channel.
        return ImageDiff.compare(a[1], a[2], a.length > 3 ? a[3] : null, a.length > 4 ? Integer.parseInt(a[4]) : 0);
      }
      case "wshot" -> SimWindow.windowSnapshot(a[1]);
      case "quit" -> {
        if (a.length > 1 && a[1].equals("fast")) {
          Storage.deleteScratch();
          Standby.halt(0);
        }
        exit(0, "quit command");
      }
      case "ping" -> {
        return "pong";
      }
      case "ui" -> {
        // ui [rev | tree | node ID | at X Y | names | recompositions | attributes]: the UI hierarchy for an inspector
        // (Inspect). From the control channel, `rev`, `tree` and `at` are answered without waiting for this loop.
        ClassLoader loader = stack.isEmpty() ? app.getClassLoader() : stack.peek().get().getClass().getClassLoader();
        return Inspect.command(a, rootViews(), w, h, stack.isEmpty() ? null : stack.peek().get().getClass().getName(), loader);
      }
      case "activity" -> {
        return stack.isEmpty() ? "none" : stack.peek().get().getClass().getName();
      }
      case "stack" -> {
        // stack: the activity stack from the top, "Class=resumed|paused|stopped|finishing; ..." (adb's dumpsys activity).
        return Dumpsys.stackLine(stack);
      }
      case "ui-tree" -> {
        // Combined activity + `nodes tree` in one control round-trip (scripts/crawl.py).
        // `ui-tree fast` skips TextTruncation reflection (only needed by font-scale/locale sweeps).
        if (stack.isEmpty()) return "none";
        String act = stack.peek().get().getClass().getName();
        boolean checkTruncation = !(a.length > 1 && a[1].equals("fast"));
        if (!checkTruncation && settledTreeFrame == frames && settledTreeBody != null
            && act.equals(settledTreeAct) && pendingScript.isEmpty() && drag == null) {
          return act + "\u001d" + settledTreeBody;
        }
        String body = Nodes.tree(AccessibleWindows.reported(rootViews()), checkTruncation);
        if (!checkTruncation && pendingScript.isEmpty() && drag == null) {
          settledTreeFrame = frames;
          settledTreeAct = act;
          settledTreeBody = body;
        }
        return act + "\u001d" + body;
      }
      case "windows" -> {
        StringBuilder b = new StringBuilder();
        for (View r : rootViews()) b.append(ViewTree.window(r, position(r))).append("; ");
        return b.toString();
      }
      case "viewtree" -> {
        // viewtree [FILE]: every view of every window, one per line (ViewTree). A reply is one line, so it joins them
        // with "; " (indentation kept); FILE gets them as lines.
        String tree = ViewTree.dump(rootViews(), this::position);
        if (a.length < 2) return tree.strip().replace("\n", "; ");
        Files.writeString(Storage.absolute(a[1]), tree);
        return "ok, " + tree.lines().count() + " lines in " + Storage.absolute(a[1]);
      }
      case "selftest" -> {
        // selftest [file]: libwebrtc's native scaler (19 arguments: stack arguments must be translated; needs an APK with
        // libwebrtc), and with a file, MediaCodec as media players use it: H.264 (.h264) or HEVC (.h265) to a Surface,
        // AAC (.aac, ADTS) or MP3 (.mp3) through AudioTrack to the speakers.
        String r;
        try {
          r = dev.apksim.video.SelfTest.scale();
        } catch (ReflectiveOperationException | LinkageError e) {
          r = "scale: no libwebrtc in this app";
        }
        r += " | " + dev.apksim.video.SelfTest.colour();
        if (a.length > 1) r += " | " + dev.apksim.video.SelfTest.file(app, a[1]);
        return r;
      }
      case "tap-text" -> {
        // tap-text TEXT: a tap at the centre of the first element showing TEXT (or described by it).
        String text = String.join(" ", java.util.Arrays.copyOfRange(a, 1, a.length));
        int[] at = Nodes.centreOf(AccessibleWindows.reported(rootViews()), text);
        if (at == null) return "not found: " + text;
        pendingScript.add(new SimWindow.Event(SimWindow.DOWN, at[0], at[1], 0));
        pendingScript.add(new SimWindow.Event(SimWindow.UP, at[0], at[1], 0));
        return "tapped " + at[0] + "," + at[1];
      }
      case "nodes" -> {
        // The windows accessibility reports (none a touch-modal or full-screen window covers); `nodes all`: every one.
        // `nodes tree [all] [ids]`: every node with its depth, class, id and flags (Nodes.tree), for scripts/crawl.py;
        // `ids` adds each node's id in `ui tree`.
        boolean tree = a.length > 1 && a[1].equals("tree");
        boolean all = false, ids = false;
        for (int i = tree ? 2 : 1; i < a.length; i++) {
          all |= a[i].equals("all");
          ids |= tree && a[i].equals("ids");
        }
        java.util.List<View> roots = all ? rootViews() : AccessibleWindows.reported(rootViews());
        return tree ? Nodes.tree(roots, true, ids) : Nodes.dump(roots);
      }
      case "logcat" -> {
        // logcat on|off: the app's android.util.Log output to this process's stderr (Robolectric drops it otherwise).
        org.robolectric.shadows.ShadowLog.stream = a.length > 1 && a[1].equals("off") ? null : System.err;
        return "ok";
      }
      case "video" -> {
        // video: decode and draw counts; video on|blank: the mode codecs configured from now on take (Features).
        return a.length > 1 ? Features.videoCommand(a[1]) : Features.describe() + " | " + dev.apksim.video.VideoSurfaces.report();
      }
      case "audio" -> {
        // audio [on|mute]: sound on or silent from now on, open tracks included (Features).
        return Features.audioCommand(a);
      }
      case "vsync" -> {
        return SimWindow.remoteVsync(a);
      }
      case "maxfps" -> {
        String r = Features.maxFpsCommand(a);
        applyFrameDelay(firstFrame);
        return r;
      }
      case "webrtclog" -> {
        // libwebrtc's own log (ICE, networks, codecs) to stderr: webrtclog [verbose|info|warning|error].
        Class<?> logging = Class.forName("org.webrtc.Logging", true, Host.class.getClassLoader());
        Class<?> severity = Class.forName("org.webrtc.Logging$Severity", true, Host.class.getClassLoader());
        Object level = severity.getField("LS_" + (a.length > 1 ? a[1] : "info").toUpperCase()).get(null);
        logging.getMethod("enableLogToDebugOutput", severity).invoke(null, level);
        return "ok";
      }
      case "touchmode" -> {
        return TouchMode.command(a);
      }
      case "screenreader" -> {
        return ScreenReader.command(a);  // issue 805
      }
      case "slop" -> {
        android.view.ViewConfiguration vc = android.view.ViewConfiguration.get(app);
        return "touch=" + vc.getScaledTouchSlop() + " paging=" + vc.getScaledPagingTouchSlop() + " doubleTap=" + vc.getScaledDoubleTapSlop()
            + " minFling=" + vc.getScaledMinimumFlingVelocity() + " maxFling=" + vc.getScaledMaximumFlingVelocity();
      }
      case "insets" -> {
        // What the app sees: system bar insets as delivered to each root view.
        StringBuilder b = new StringBuilder();
        for (View r : rootViews()) {
          android.view.WindowInsets wi = r.getRootWindowInsets();
          b.append(r.getClass().getSimpleName()).append(' ').append(wi == null ? "null"
              : wi.getInsets(android.view.WindowInsets.Type.systemBars()) + " ime=" + wi.getInsets(android.view.WindowInsets.Type.ime())
                  + cutoutAndCorners(wi))
              .append("; ");
        }
        return b.toString();
      }
      case "frames" -> {
        String held = " | off-vsync frames=" + offVsyncFrames + " held for their vsync=" + heldForVsync;
        offVsyncFrames = heldForVsync = 0;
        return hw.frameIntervals() + " | " + SimWindow.vsyncStats() + held;
      }
      case "display" -> {
        return SimWindow.displayInfo();
      }
      case "shaders" -> {
        return TrackedRuntimeShader.report() + " effects: runtime=" + dev.apksim.gpu.GpuEffects.runtimeEffects + " blur=" + dev.apksim.gpu.GpuEffects.otherEffects;
      }
      case "fps" -> {
        // Frames that reached the window since the last `fps`, and what each stage cost on average.
        long now = System.nanoTime();
        double secs = (now - windowStart) / 1e9;
        long shown = hw.presented - windowPresented;
        double n = Math.max(1, shown) * 1e6;
        String r = String.format("fps=%.1f frames=%d overBudget=%d | main: looper=%.2f record=%.2f (gpu=%.2f: wait=%.2f copy=%.2f) syncWait=%.2f | raster=%.2f present=%.2f",
            shown / secs, shown, hw.overBudget, looperNanos / n, hw.recordNanos / n, TrackedRuntimeShader.renderNanos / n,
            TrackedRuntimeShader.collectNanos / n, TrackedRuntimeShader.publishNanos / n,
            hw.syncWaitNanos / n, hw.renderNanos / n, hw.presentNanos / n);
        windowStart = now;
        windowPresented = hw.presented;
        hw.overBudget = 0;
        hw.recordNanos = 0;
        hw.renderNanos = 0;
        hw.presentNanos = 0;
        hw.syncWaitNanos = 0;
        looperNanos = 0;
        TrackedRuntimeShader.renderNanos = 0;
        TrackedRuntimeShader.collectNanos = 0;
        TrackedRuntimeShader.publishNanos = 0;
        return r;
      }
      case "stats" -> {
        Runtime rt = Runtime.getRuntime();
        // clockAheadMs: how far SystemClock has run ahead of real time since the loop started (negative: behind, from
        // stalls it does not replay). It should stay within a frame or two; app timers fire early by as much.
        long ahead = SystemClock.uptimeMillis() - clockBaseMs - (System.nanoTime() - clockBaseNanos) / 1_000_000L;
        // footprintMb: the process as the system counts it (Footprint), which Java's heap figure is a fraction of.
        long fp = Footprint.bytes();
        return String.format("frames=%d heapUsedMb=%d footprintMb=%d cpuMs=%d pid=%d data=%s clockAheadMs=%d lastDown=%s inputMerged=%d", frames,
            (rt.totalMemory() - rt.freeMemory()) >> 20, fp < 0 ? -1 : fp >> 20, Footprint.cpuMs(),
            ProcessHandle.current().pid(), dataDir, ahead, lastDown, inputMerged);
      }
      case "redraw" -> {
        // Draws a frame now even if nothing changed (a frame stream that just started needs the current screen).
        for (View r : rootViews()) r.invalidate();
      }
      default -> {
        String r = controls.run(a);
        return r != null ? r : "unknown command: " + a[0];
      }
    }
    return "ok";
  }
}
