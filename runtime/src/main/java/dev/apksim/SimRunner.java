package dev.apksim;

import android.os.Bundle;
import androidx.test.platform.app.InstrumentationRegistry;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import javax.inject.Inject;
import javax.inject.Named;
import org.junit.runners.model.FrameworkMethod;
import org.junit.runners.model.InitializationError;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ResourcesMode;
import org.robolectric.annotation.SQLiteMode;
import org.robolectric.android.internal.AndroidTestEnvironment;
import org.robolectric.fakes.FakeMediaProvider;
import org.robolectric.internal.AndroidSandbox;
import org.robolectric.internal.ManifestFactory;
import org.robolectric.internal.ManifestIdentifier;
import org.robolectric.internal.ClassTracker;
import org.robolectric.internal.SandboxManager;
import org.robolectric.internal.ShadowProvider;
import org.robolectric.internal.bytecode.ClassInstrumentor;
import org.robolectric.internal.bytecode.InstrumentationConfiguration;
import org.robolectric.internal.bytecode.Interceptor;
import org.robolectric.internal.bytecode.MethodSignature;
import org.robolectric.internal.bytecode.ShadowProviders;
import org.robolectric.interceptors.AndroidInterceptors;
import org.robolectric.pluginapi.Sdk;
import org.robolectric.pluginapi.SdkPicker;
import org.robolectric.pluginapi.UsesSdk;
import org.robolectric.plugins.SdkCollection;
import org.robolectric.manifest.AndroidManifest;
import org.robolectric.pluginapi.TestEnvironmentLifecyclePlugin;
import org.robolectric.pluginapi.config.ConfigurationStrategy;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.inject.Injector;

/** Points Robolectric's framework bootstrap at the unmodified APK instead of a test project. */
public class SimRunner extends RobolectricTestRunner {
  /** Off with -Dapksim.repeatForever=false: Robolectric's cap of INFINITE repeats at 1 everywhere ({@link ShadowRepeatingAnimator}). */
  static final boolean REPEAT_FOREVER = !"false".equals(System.getProperty("apksim.repeatForever"));
  /**
   * Optional one-shot hook for overlapped cold URL launches: runs after sandbox and native runtime initialization
   * finish, awaits the background APK download, indexes the APK, and returns its {@link AndroidManifest} directly
   * into {@link SimTestEnvironment#setUpApplicationState} with zero warmup/reset overhead.
   */
  static volatile java.util.function.Supplier<AndroidManifest> deferredApkSetup;

  /**
   * Set when the manifest factory answered with no APK known (a standby's warm-up, an overlapped URL launch before
   * its download, or a runner built ahead that got there before {@link AppInfo#load}): Robolectric keeps that answer in
   * the runner's children, so Main builds the runner again once the APK is known (see Main's prebuilt runner).
   */
  static volatile boolean manifestWithoutApk;
  private static volatile boolean mediaCodecInstalled;

  public static void noteMediaCodecInstalled() {
    mediaCodecInstalled = true;
  }

  static {
    // A window gets the size its view hierarchy measured (WRAP_CONTENT), placed by its gravity, as from a device's
    // window manager, in running instances as in test runs (Instrument sets it there). Without it Robolectric's
    // window session gave a floating window that is not full-screen the display's size: a dialog-themed activity was
    // remeasured at the display's width, got a status bar inset it should not have and ended up shorter than on a
    // device (issue 506). Robolectric reads it at every relayout; --jvm -Drobolectric.windowManager.useRequestedSize=false
    // (a cold launch) keeps the old frames.
    if (System.getProperty("robolectric.windowManager.useRequestedSize") == null) {
      System.setProperty("robolectric.windowManager.useRequestedSize", "true");
    }
  }

  /**
   * One injector, so one SandboxManager and one sandbox, for every class run here. The framework is loaded once per
   * process ({@link FlatLoader}), so a second sandbox would bring a second "main thread" to a main Looper already
   * bound to the first.
   */
  private static final Injector INJECTOR = defaultInjector().bind(SandboxManager.SandboxBuilder.class, FlatSandboxBuilder.class)
      .bind(SdkPicker.class, OneSdk.class).build();

  /**
   * Every test runs on the one framework this runtime ships (API 36), whatever the APK targets. Robolectric's picker
   * takes the manifest's targetSdk when a class has no @Config(sdk): an app targeting 37, which is not enabled, had its
   * test classes left with no tests to run (Host itself carries @Config(sdk = 36)).
   */
  public static final class OneSdk implements SdkPicker {
    private final SdkCollection sdks;

    @Inject
    public OneSdk(SdkCollection sdks) {
      this.sdks = sdks;
    }

    @Override
    public List<Sdk> selectSdks(ConfigurationStrategy.Configuration configuration, UsesSdk usesSdk) {
      return List.of(sdks.getSdk(36));
    }
  }

  public SimRunner(Class<?> c) throws InitializationError {
    super(c, INJECTOR);
  }

  /**
   * Robolectric's helper runner, with the test method wrapped for failure bundles ({@link Bundles#wrap}): a failure is
   * captured there, before @After methods and rules tear the activity down. Unchanged when bundles are off.
   */
  @Override
  protected org.robolectric.internal.SandboxTestRunner.HelperTestRunner getHelperTestRunner(Class<?> bootstrapped)
      throws InitializationError {
    if (!Bundles.ON) return super.getHelperTestRunner(bootstrapped);
    return new HelperTestRunner(bootstrapped) {
      @Override
      protected org.junit.runners.model.Statement methodInvoker(FrameworkMethod method, Object test) {
        return bundled(method, super.methodInvoker(method, test));
      }
    };
  }

  /** A test method's statement with its failure bundle hook (Bundles.wrap); every helper runner here uses it. */
  static org.junit.runners.model.Statement bundled(FrameworkMethod method, org.junit.runners.model.Statement s) {
    org.junit.Test t = method.getAnnotation(org.junit.Test.class);
    return Bundles.wrap(s, t == null ? org.junit.Test.None.class : t.expected());
  }

  /** Robolectric's interceptors, with the framework's wall clock replaced by the real one ({@link WallClock}). */
  @Override
  protected Collection<Interceptor> findInterceptors() {
    List<Interceptor> all = new ArrayList<>();
    for (Interceptor i : super.findInterceptors()) {
      all.add(i instanceof AndroidInterceptors.SystemTimeInterceptor ? new WallClock() : i);
    }
    return all;
  }

  /**
   * System.currentTimeMillis in framework code is the real wall clock, as it already is in the app's own code and the
   * JDK's (Instant.now, Date, java.time). Robolectric points it at its simulated uptime, which starts 100 s after 1970,
   * so the framework thought it was January 1970 while the app knew the date: DateUtils.isToday(System
   * .currentTimeMillis()) in an app was false, android.icu.util.Calendar.getInstance() was in 1970, relative time spans
   * were 50 years long. The uptime clock (SystemClock, nanoTime, the loopers) stays Robolectric's: as on a device the
   * two are separate clocks, though here the wall clock does not jump when the simulated one skips idle time. It is
   * SimClock's, so `clock ISO` (screenshot tests) moves the framework's wall clock with the app's.
   * Public: Robolectric makes its own instance by reflection when it links a call site.
   */
  public static final class WallClock extends AndroidInterceptors.SystemTimeInterceptor {
    public WallClock() {}

    @Override
    public org.robolectric.util.Function<Object, Object> handle(MethodSignature signature) {
      if ("currentTimeMillis".equals(signature.methodName)) return (theClass, value, params) -> SimClock.currentTimeMillis();
      return super.handle(signature);
    }

    @Override
    public MethodHandle getMethodHandle(String name, MethodType type) throws NoSuchMethodException, IllegalAccessException {
      if ("currentTimeMillis".equals(name)) {
        return MethodHandles.lookup().findStatic(SimClock.class, "currentTimeMillis", MethodType.methodType(long.class));
      }
      return super.getMethodHandle(name, type);
    }
  }

  /**
   * Robolectric normally loads the framework through its own instrumenting loader, which the JVM
   * cannot archive. The framework jar is already instrumented, so everything can load straight from
   * the application class loader, which makes it eligible for class data sharing.
   */
  static final class FlatLoader extends AndroidSandbox.SdkSandboxClassLoader {
    FlatLoader(InstrumentationConfiguration config, Sdk sdk, ClassInstrumentor instrumentor) {
      super(config, sdk, instrumentor);
      // FlatLoader delegates all class and resource lookups to the system class loader, so its own inherited
      // URLClassLoader copy of the class path is unused; close it so no resource lookup opens a second set of JarFiles.
      try {
        close();
      } catch (java.io.IOException ignored) {
      }
    }

    @Override
    public Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      return ClassLoader.getSystemClassLoader().loadClass(name);
    }

    @Override
    public java.net.URL getResource(String name) {
      return ClassLoader.getSystemClassLoader().getResource(name);
    }

    @Override
    public java.util.Enumeration<java.net.URL> getResources(String name) throws java.io.IOException {
      return ClassLoader.getSystemClassLoader().getResources(name);
    }

    @Override
    public java.io.InputStream getResourceAsStream(String name) {
      return ClassLoader.getSystemClassLoader().getResourceAsStream(name);
    }
  }

  /** Builds the one sandbox this process needs, around {@link FlatLoader}. */
  public static final class FlatSandboxBuilder implements SandboxManager.SandboxBuilder {
    private final ClassInstrumentor instrumentor;
    private final ShadowProviders shadowProviders;

    @Inject
    public FlatSandboxBuilder(ClassInstrumentor instrumentor, ShadowProviders shadowProviders) {
      this.instrumentor = instrumentor;
      this.shadowProviders = shadowProviders;
    }

    @Override
    public AndroidSandbox build(InstrumentationConfiguration config, Sdk runtimeSdk, Sdk compileSdk,
        ResourcesMode.Mode resourcesMode, SQLiteMode.Mode sqliteMode) {
      Timing.detail("sandbox-build");
      return new AndroidSandbox(runtimeSdk, compileSdk, resourcesMode, new AndroidSandbox.TestEnvironmentSpec(SimTestEnvironment.class),
          new FlatLoader(config, runtimeSdk, instrumentor), shadowProviders, sqliteMode);
    }
  }

  /**
   * Robolectric's environment, with a reset between tests that works under {@link FlatLoader}. Its own reset asks the
   * framework's class loader which classes are loaded, as a {@link ClassTracker}, which the JVM's loader is not, so the
   * second test of a run (Instrument) found the first one's state. Host runs one test and never resets.
   */
  public static final class SimTestEnvironment extends AndroidTestEnvironment {
    private static final Method FIND_LOADED;

    static {
      try {
        FIND_LOADED = ClassLoader.class.getDeclaredMethod("findLoadedClass", String.class);
        FIND_LOADED.setAccessible(true);
      } catch (ReflectiveOperationException e) {
        throw new ExceptionInInitializerError(e);
      }
    }

    private static boolean isLoaded(ClassLoader loader, String name) {
      try {
        return FIND_LOADED.invoke(loader, name) != null;
      } catch (ReflectiveOperationException e) {
        return true;
      }
    }

    private final ShadowProvider[] providers;

    public SimTestEnvironment(@Named("runtimeSdk") Sdk runtimeSdk, @Named("compileSdk") Sdk compileSdk, ShadowProvider[] providers,
        TestEnvironmentLifecyclePlugin[] plugins) {
      super(runtimeSdk, compileSdk, providers, plugins);
      this.providers = providers;
    }

    /**
     * The test's configuration, with the Application the test APK's runner asks for in newApplication
     * (RunnerApplication) when it is not the manifest's. Set here, where Robolectric makes the Application: its global
     * configuration is fixed when the first runner is made, before the probe runs.
     */
    private static ConfigurationStrategy.Configuration withRunnerApplication(ConfigurationStrategy.Configuration c) {
      Class<? extends android.app.Application> chosen = RunnerApplication.chosen;
      Config base = c.get(Config.class);
      if (chosen == null || base == null || !Config.Builder.isDefaultApplication(base.application())) return c;
      Config changed = new Config.Builder(base).setApplication(chosen).build();
      java.util.Map<Class<?>, Object> map = new java.util.HashMap<>(c.map());
      map.put(Config.class, changed);
      return new ConfigurationStrategy.Configuration() {
        @Override
        public <T> T get(Class<T> key) {
          return key.cast(map.get(key));
        }

        @Override
        public java.util.Collection<Class<?>> keySet() {
          return map.keySet();
        }

        @Override
        public java.util.Map<Class<?>, Object> map() {
          return map;
        }
      };
    }

    /**
     * For a test run (Instrument), also sets the device's screen (Host does that itself) and hands the tests am
     * instrument's -e arguments, as InstrumentationRegistry does.
     */
    @Override
    public void setUpApplicationState(String testName, ConfigurationStrategy.Configuration config, AndroidManifest manifest) {
      ThreadQos.ui();  // the Android main thread, before the app's first code (Application.onCreate) runs on it
      Timing.detail("setup-app-state");
      conscryptAhead();
      java.util.function.Supplier<AndroidManifest> deferred = deferredApkSetup;
      if (deferred != null) {
        deferredApkSetup = null;
        // Native runtime (dlopen + JNI + fonts + Hyphenator) has zero APK dependency: load it while the APK downloads.
        // ShadowPickers triggered during JNI_OnLoad read ConfigurationRegistry.instance, so publish it first.
        org.robolectric.config.ConfigurationRegistry.instance = new org.robolectric.config.ConfigurationRegistry(config.map());
        org.robolectric.nativeruntime.DefaultNativeRuntimeLoader.injectAndLoad();
        manifest = deferred.get();
      }
      TimeZones.applyLaunchZone();  // --timezone: the JDK's, android.icu's and user.timezone (Joda-Time)
      // --clock: before the Application and its startup providers run, so nothing they cache saw real time.
      SimClock.applyLaunchOption();
      manifest = AppInfo.fastManifest(manifest);
      RunnerApplication.noteManifest(manifest);  // before Robolectric puts the configured Application in its place
      // --network-profile offline: no network from the start, so Application.onCreate sees none (Host's and tests').
      NetConnectivity.beforeApplication();
      if (System.getProperty("apksim.instrument") == null) {
        untracedDevice();
        realViewAnimations();
      }
      try {
        super.setUpApplicationState(testName, withRunnerApplication(config), manifest);
      } catch (Throwable crash) {
        // A running instance's Application threw while it was made or attached (constructor, static initializer,
        // attachBaseContext): on a device the main thread dies with it (Crashes). onCreate's crashes were handled
        // there (TestActivities). Returns only with -Dapksim.crashes=log; the launch then fails as before.
        if (Crashes.installed() && !Crashes.wasLogged(crash)) Crashes.mainThreadDied(crash);
        throw crash;
      }
      // A handheld's windows start in touch mode, so nothing gets initial focus (issue 424). Here, not before the
      // Application: the window manager's stand-in needs Robolectric's configuration, and no window exists yet.
      TouchMode.start();
      // --ui-inspect: Compose's inspector switch before the first composition (one property read without it).
      Inspect.start(org.robolectric.RuntimeEnvironment.getApplication().getClassLoader());
      // Test runs have no Host loop to say so: the main Looper exists now, so held adb requests may run. (A normal
      // launch waits for Host.)
      if (TestActivities.testRun()) AdbServer.frameworkReady();
      if (RealTimeClock.requested()) RealTimeClock.startTest();  // after: Looper needs Robolectric's configuration
      if (Uia.on()) Uia.startTest();  // --uia engine: accessibility is off again until this test uses UiAutomation
      Timing.detail("setup-app-state-done");
      if (System.getProperty("apksim.instrument") == null) return;
      AppCallbacks.carryOver(RuntimeEnvironment.getApplication());  // its startup is over: what it replaced goes
      RuntimeEnvironment.setQualifiers(System.getProperty("apksim.qualifiers"));
      SlotDevice.afterTestQualifiers();  // that reset a --setting system:font_scale onCreate had seen
      SystemBars.testSetUp();  // no system bars, as before, unless --status-bar/--nav-bar ask for them
      if (Boolean.getBoolean("apksim.logcat")) org.robolectric.shadows.ShadowLog.stream = System.err;
      // That replaced the log tee failure bundles read (AdbLog): put it back now, not at its watcher's next turn
      // (250 ms), which a short test can outrun.
      if (Bundles.ON) AdbLog.install();
      Bundle args = new Bundle();
      String prefix = "apksim.instrument.";
      for (String k : System.getProperties().stringPropertyNames()) {
        if (k.startsWith(prefix)) args.putString(k.substring(prefix.length()), System.getProperty(k));
      }
      // The arguments the suite's runner passed on, once its onCreate has run (TestRunnerSetup), as on a device.
      InstrumentationRegistry.registerInstance(InstrumentationRegistry.getInstrumentation(), TestRunnerSetup.arguments(args));
      initJniConstants();
      useTestApkContext();
      SimTestStorage.install();
      TestRunnerSetup.beforeFirstTest();
      TestRunnerSetup.LISTENERS.environmentReady();  // this test's start, now that its environment is set up
      try {
        Host.useDeviceGestureThresholds(RuntimeEnvironment.getApplication());  // as on a device, as Host does
      } catch (Exception e) {
        System.err.println("[apksim] gesture thresholds: " + e);
      }
    }

    private static boolean conscryptStarted;

    /**
     * Conscrypt's native library, loaded on a thread of its own as the first test environment is set up (a standby's
     * warm-up loads it on its main thread: StandbyWarmup.conscrypt). OkHttp's Android platform asks
     * Conscrypt.isAvailable() from AndroidX Startup's initializer, before Application.onCreate, which extracted and
     * loaded it on the main thread: ~200 ms of a cold launch of an app with OkHttp. Not before this point: Conscrypt
     * reads android.os.Build, whose class must initialize inside the sandbox (from Main it broke the launch).
     */
    private static synchronized void conscryptAhead() {
      if (conscryptStarted || !Boolean.parseBoolean(System.getProperty("apksim.initAhead", "true"))) return;
      conscryptStarted = true;
      Thread t = new Thread(() -> {
        try {
          Class.forName("org.conscrypt.Conscrypt", true, ClassLoader.getSystemClassLoader()).getMethod("isAvailable").invoke(null);
        } catch (Throwable e) {
          // The app finds out itself if it asks.
        }
      }, "apksim-conscrypt");
      t.setDaemon(true);
      t.start();
    }

    /**
     * A running instance is a device nobody is tracing: android.os.Trace's enabled tags are 0, so every Trace call
     * returns at once. Robolectric's ShadowTrace acts as if a trace were always being captured (TRACE_TAG_APP), keeps
     * every section in static sets for the life of the process, and throws "Section is already running" for an async
     * section (name and cookie) begun twice, which a device never does: a large app's screen-load tracker ended its
     * process. Its reset between tests (the standby's warmup is one) puts the checks back on but leaves the tags, so
     * this runs before every setup. Test runs keep Robolectric's behaviour, which a test may assert on
     * (ShadowTrace.getCurrentAsyncSections()).
     */
    private static void untracedDevice() {
      org.robolectric.shadows.ShadowTrace.doNotUseSetCrashOnIncorrectUsage(false);
      org.robolectric.shadows.ShadowTrace.setEnabled(false);
      ReflectionHelpers.setStaticField(org.robolectric.shadows.ShadowTrace.class, "tags", 0L);
    }

    /**
     * View animations (AndroidX Fragment's enter/exit, AlphaAnimation...) play as on a device in running instances:
     * the framework steps them at each frame's drawing time. Robolectric's AnimationRunner steps by the Choreographer's
     * frame delay, which Host sets to 1 ms, so a 300 ms animation took hundreds of frames after its screen was done
     * and kept `settle` busy for ~7 s. Test runs keep Robolectric's runner (a suite may assert on
     * ShadowView.getAnimations()). The flag survives ShadowView.reset(), so this runs before every setup.
     * `-Dapksim.realViewAnimations=false` turns it off.
     */
    private static void realViewAnimations() {
      if (!Boolean.parseBoolean(System.getProperty("apksim.realViewAnimations", "true"))) return;
      org.robolectric.shadows.ShadowView.setUseRealViewAnimations(true);
    }

    private static android.content.res.AssetManager testAssets;

    /**
     * InstrumentationRegistry.getInstrumentation().getContext() is the test APK's own on a device: its package and its
     * assets. Robolectric's is the app's, so a suite reading its JSON fixtures from the test APK's assets got
     * FileNotFoundException. A context over the test APK (as LiveInstrumentation gives an adb-started one), which test
     * code's Instrumentation.getContext() returns (MethodTranslator; RoboMonitoringInstrumentation's returns the app).
     */
    private static void useTestApkContext() {
      String apk = System.getProperty("apksim.testApk");
      if (apk == null) return;
      try {
        if (testAssets == null) testAssets = LiveInstrumentation.assets(java.nio.file.Path.of(apk));
        android.app.Application app = RuntimeEnvironment.getApplication();
        android.content.Context ctx = new LiveInstrumentation.PackageContext(app, System.getProperty("apksim.testPackage"),
            app.getClassLoader(), testAssets);
        TestActivities.testApkContext = ctx;
      } catch (Exception e) {
        System.err.println("[apksim] test APK context: " + e);
      }
    }

    private static boolean jniConstantsReady;

    /**
     * The framework's natives cache java.io/java.nio classes (JniConstants) on first use, in a pthread_once. Run from
     * a coroutine worker (ImageDecoder.nCreateFd under Coil, the first use in one app's test run), the lookup failed
     * and the process aborted ("Class not found: java/nio/ShortBuffer"); from the main thread it works. Host meets
     * it on the main thread first; a test run does it here, before any test starts threads.
     */
    private static void initJniConstants() {
      if (jniConstantsReady) return;
      jniConstantsReady = true;
      try {
        java.io.File f = java.io.File.createTempFile("jniconstants", ".bin");
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
          android.graphics.BitmapFactory.decodeFileDescriptor(in.getFD());  // empty file: null, after the cache is filled
        } finally {
          f.delete();
        }
      } catch (java.io.IOException e) {
        System.err.println("[apksim] JniConstants warm-up failed: " + e);
      }
    }

    /** As AndroidTestEnvironment.resetState, but with a tracker this process can answer. */
    @Override
    public void resetState() {
      ClassLoader loader = ClassLoader.getSystemClassLoader();
      // Only reset apksim subsystems whose classes were actually loaded (avoids pulling Thermal, Sensors,
      // FoldExtensions, FakeCamera, Health, etc. into a waiting standby during StandbyWarmup teardown).
      if (isLoaded(loader, "dev.apksim.SlotDevice")) SlotDevice.close();
      if (isLoaded(loader, "dev.apksim.RealTimeClock")) RealTimeClock.endTest();
      if (isLoaded(loader, "dev.apksim.Thermal")) Thermal.reset();
      if (isLoaded(loader, "dev.apksim.Sensors")) Sensors.reset();
      if (isLoaded(loader, "dev.apksim.Fold")) Fold.set(null);
      if (isLoaded(loader, "dev.apksim.FoldExtensions")) FoldExtensions.reset();
      if (isLoaded(loader, "dev.apksim.CompatTable")) CompatTable.resetCounts();
      if (isLoaded(loader, "dev.apksim.Gaps")) Gaps.reset();
      if (isLoaded(loader, "dev.apksim.net.NetFailures")) dev.apksim.net.NetFailures.reset();
      if (isLoaded(loader, "dev.apksim.camera.FakeCamera")) dev.apksim.camera.FakeCamera.reset();
      if (mediaCodecInstalled) {
        mediaCodecInstalled = false;
        dev.apksim.video.ShadowSimMediaCodec.resetInstalled();
      }
      if (System.getProperty("apksim.instrument") != null) TestActivities.beforeReset();
      Locale.setDefault(ReflectionHelpers.getField(this, "initialLocale"));
      FakeMediaProvider media = ReflectionHelpers.getField(this, "fakeMediaProvider");
      if (media != null) {
        media.shutdown();
        ReflectionHelpers.setField(AndroidTestEnvironment.class, this, "fakeMediaProvider", null);
      }
      // Only check whether the shadow class itself was actually loaded: checking target classes (e.g. Canvas)
      // causes Robolectric's Shadows.reset() to load unused shadows that have zero static state to reset.
      ClassTracker loaded = name -> name.contains("Shadow") && isLoaded(loader, name);
      RuntimeException failed = null;
      for (ShadowProvider p : providers) {
        try {
          p.reset(loaded);
        } catch (RuntimeException e) {
          if (failed == null) failed = e; else failed.addSuppressed(e);
        }
      }
      if (failed != null) throw failed;
    }
  }

  /**
   * After the test's rules and @After, before Robolectric tears the Application down: the activities it left alive are
   * finished and destroyed (TestActivities.finishLeftOpen), as AndroidJUnitRunner does after each test.
   */
  @Override
  protected void afterTest(FrameworkMethod method, java.lang.reflect.Method bootstrappedMethod) {
    try {
      if (TestActivities.testRun()) TestActivities.finishLeftOpen();
    } finally {
      super.afterTest(method, bootstrappedMethod);
    }
  }

  @Override
  protected void configureSandbox(org.robolectric.internal.bytecode.Sandbox sandbox, FrameworkMethod method) {
    org.robolectric.internal.bytecode.ShadowMap.Builder builder =
        INJECTOR.getInstance(ShadowProviders.class).getBaseShadowMap().newBuilder();
    addLazyShadows(builder);
    Class<?>[] extra = super.getExtraShadows(method);
    if (extra.length > 0) builder.addShadowClasses(extra);
    org.robolectric.internal.bytecode.ShadowMap shadowMap = builder.build();
    sandbox.replaceShadowMap(shadowMap);
    sandbox.configure(createClassHandler(shadowMap, sandbox, decorators), getInterceptors());
  }

  /**
   * Registers apksim's override shadows by class name so unused framework subsystems (Bluetooth, Camera, GLES,
   * MediaCodec, Wi-Fi, Biometrics, etc.) and their shadow classes stay unloaded until an app actually uses them.
   * Each entry is {@code {realClassName, shadowClassName, callNativeMethodsByDefault ("1"/"0")}}.
   */
  private static void addLazyShadows(org.robolectric.internal.bytecode.ShadowMap.Builder builder) {
    for (String[] s : BASE_SHADOWS) {
      org.robolectric.internal.bytecode.LazyShadows.add(builder, s[0], s[1], "1".equals(s[2]));
    }
    boolean testRun = System.getProperty("apksim.instrument") != null;
    if (!testRun && HostOs.MAC && !BeamSandbox.ON && "1".equals(System.getenv("APKSIM_WEBVIEW"))) {
      org.robolectric.internal.bytecode.LazyShadows.add(builder, "android.webkit.WebView",
          "dev.apksim.webkit.ShadowSimWebView", false);
    }
    boolean realTimeClock = Boolean.getBoolean("apksim.realtimeClock");
    if (realTimeClock) {  // --realtime-clock
      org.robolectric.internal.bytecode.LazyShadows.add(builder, "android.os.SystemClock",
          "dev.apksim.RealTimeClock$ShadowRealTimeSystemClock", false);
      org.robolectric.internal.bytecode.LazyShadows.add(builder, "android.view.DisplayEventReceiver",
          "dev.apksim.RealTimeClock$ShadowRealTimeDisplayEventReceiver", false);
      if (REPEAT_FOREVER) {  // frames at vsyncs: INFINITE can mean it
        org.robolectric.internal.bytecode.LazyShadows.add(builder, "android.animation.ValueAnimator",
            "dev.apksim.ShadowRepeatingAnimator", false);
      }
    } else if (!testRun) {
      // running instances: SystemClock.sleep takes real time, not simulated
      org.robolectric.internal.bytecode.LazyShadows.add(builder, "android.os.SystemClock",
          "dev.apksim.ShadowRealSleep", false);
      // running instances: unknown MediaPlayer sources play silently
      org.robolectric.internal.bytecode.LazyShadows.add(builder, "android.media.MediaPlayer",
          "dev.apksim.video.ShadowSimMediaPlayer", false);
      // running instances: killing the app's own process ends it
      org.robolectric.internal.bytecode.LazyShadows.add(builder, "android.os.Process",
          "dev.apksim.Exits$ShadowKillableProcess", false);
      // running instances: ParcelFileDescriptors can go to another app
      org.robolectric.internal.bytecode.LazyShadows.add(builder, "android.os.ParcelFileDescriptor",
          "dev.apksim.RemoteFds$ShadowSharedParcelFileDescriptor", false);
      // running instances: native bytes towards collection
      if (!"false".equals(System.getProperty("apksim.nativeMemory"))) {
        org.robolectric.internal.bytecode.LazyShadows.add(builder, "dalvik.system.VMRuntime",
            "dev.apksim.NativeMemory$ShadowNativeCountingVMRuntime", false);
      }
      // Host's paused Choreographer: INFINITE repeats
      if (REPEAT_FOREVER) {
        org.robolectric.internal.bytecode.LazyShadows.add(builder, "android.animation.ValueAnimator",
            "dev.apksim.ShadowRepeatingAnimator", false);
      }
      // AVDs (spinners) animate on the UI thread
      if (!"false".equals(System.getProperty("apksim.uiVectorAnimations"))) {
        org.robolectric.internal.bytecode.LazyShadows.add(builder,
            "android.graphics.drawable.AnimatedVectorDrawable$VectorDrawableAnimatorRT",
            "dev.apksim.ShadowUiThreadVectorAnimations", false);
      }
    }
    // steady when headless
    if (System.getProperty("apksim.snapshot") != null || !testRun) {
      org.robolectric.internal.bytecode.LazyShadows.add(builder, "android.widget.Editor",
          "dev.apksim.Snapshot$ShadowSteadyCaret", false);
    }
  }

  private static final String[][] BASE_SHADOWS = {
      {"android.graphics.drawable.RippleDrawable", "dev.apksim.ShadowFastRipple", "0"},
      {"android.widget.Magnifier", "dev.apksim.ShadowSimMagnifier", "0"},
      {"android.view.KeyCharacterMap", "dev.apksim.ShadowDeviceKeyCharacterMap", "0"},
      {"android.hardware.biometrics.BiometricManager", "dev.apksim.ShadowNoBiometrics", "0"},
      {"android.hardware.biometrics.BiometricPrompt", "dev.apksim.ShadowSimBiometricPrompt", "0"},
      {"android.app.UiAutomation", "dev.apksim.ShadowSimUiAutomation", "0"},
      {"android.app.ActivityClient", "dev.apksim.TestActivities$ShadowSimActivityClient", "0"},
      {"android.app.Activity", "dev.apksim.TestActivities$ShadowSimActivity", "0"},
      {"android.app.ContextImpl", "dev.apksim.TestActivities$ShadowSimContextImpl", "0"},
      {"android.os.StrictMode", "dev.apksim.TestActivities$ShadowSimStrictMode", "0"},
      {"android.opengl.GLES20", "dev.apksim.gl.ShadowSimGLES20", "0"},
      {"android.opengl.GLES30", "dev.apksim.gl.ShadowSimGLES30", "0"},
      {"android.opengl.EGL14", "dev.apksim.gl.ShadowSimEGL14", "0"},
      {"com.android.internal.policy.DecorView", "dev.apksim.TestActivities$ShadowSimDecorView", "0"},
      {"android.app.Instrumentation", "dev.apksim.TestActivities$ShadowSimInstrumentation", "0"},
      {"android.app.Application", "dev.apksim.AppCallbacks$ShadowSimApplication", "0"},
      {"android.view.TextureView", "dev.apksim.video.ShadowSimTextureView", "0"},
      {"android.view.SurfaceView", "dev.apksim.video.ShadowSimSurfaceView", "0"},
      {"android.media.MediaCodec", "dev.apksim.video.ShadowSimMediaCodec", "0"},
      {"android.media.MediaCodecList", "dev.apksim.video.ShadowSimMediaCodec$CodecList", "0"},
      {"android.media.AudioTrack", "dev.apksim.video.ShadowSimAudioTrack", "0"},
      {"android.net.LocalServerSocket", "dev.apksim.LocalSockets$ShadowSimLocalServerSocket", "0"},
      {"android.net.LocalSocket", "dev.apksim.LocalSockets$ShadowSimLocalSocket", "0"},
      {"libcore.io.Linux", "dev.apksim.LocalSockets$ShadowSimLinux", "0"},
      {"android.net.ssl.SSLSockets", "dev.apksim.ShadowSimSSLSockets", "0"},
      {"android.net.http.X509TrustManagerExtensions", "dev.apksim.ShadowSimX509TrustManagerExtensions", "0"},
      {"android.bluetooth.BluetoothAdapter", "dev.apksim.Bluetooth$ShadowSimBluetoothAdapter", "0"},
      {"android.bluetooth.le.BluetoothLeScanner", "dev.apksim.ble.Devices$ShadowSimBluetoothLeScanner", "0"},
      {"android.bluetooth.BluetoothGatt", "dev.apksim.ble.Devices$ShadowSimBluetoothGatt", "0"},
      {"android.bluetooth.BluetoothDevice", "dev.apksim.ble.Devices$ShadowSimBluetoothDevice", "0"},
      {"android.view.ViewRootImpl", "dev.apksim.ShadowSimViewRootImpl", "0"},
      {"android.view.WindowManagerImpl", "dev.apksim.ShadowSimWindowManagerImpl", "0"},
      {"android.graphics.BaseRecordingCanvas", "dev.apksim.gpu.ShadowGpuRecordingCanvas", "1"},
      {"android.graphics.RecordingCanvas", "dev.apksim.gpu.ShadowGpuRecordingCanvas$Recording", "1"},
      {"android.view.accessibility.AccessibilityManager", "dev.apksim.ShadowSimUiAutomation$ShadowSimAccessibilityManager", "0"},
      {"android.net.ConnectivityManager", "dev.apksim.ShadowSimConnectivityManager", "0"},
      {"android.content.BroadcastReceiver", "dev.apksim.ShadowSimBroadcastReceiver", "0"},
      {"android.media.AudioManager", "dev.apksim.SystemBroadcasts$ShadowSimAudioManager", "0"},
      {"android.media.session.MediaSessionManager", "dev.apksim.VolumeKeys$ShadowSimMediaSessionManager", "0"},
      {"android.net.wifi.WifiManager", "dev.apksim.SimWifi$ShadowSimWifiManager", "0"},
      {"android.app.AlarmManager", "dev.apksim.TimeZones$ShadowSimAlarmManager", "0"},
      {"android.os.PowerManager", "dev.apksim.Thermal$ShadowSimPowerManager", "0"},
      {"android.compat.Compatibility", "dev.apksim.CompatShadows$ShadowSimCompatibility", "0"},
      {"android.util.Log", "dev.apksim.LogTags$ShadowSimLog", "0"},
      {"android.app.compat.CompatChanges", "dev.apksim.CompatShadows$ShadowSimCompatChanges", "0"},
      {"android.hardware.SensorManager", "dev.apksim.Sensors$ShadowSimSensorManager", "0"},
      {"android.media.audiofx.Visualizer", "dev.apksim.AudioFx", "0"},
      {"android.hardware.camera2.impl.CameraCaptureSessionImpl", "dev.apksim.camera.ShadowSimCameraCaptureSession", "0"},
      {"android.media.ImageReader", "dev.apksim.camera.ShadowSimImageReader", "1"},
      {"android.hardware.camera2.CameraManager", "dev.apksim.camera.ShadowSimCameraManager", "0"},
      {"android.hardware.camera2.impl.CameraDeviceImpl", "dev.apksim.camera.ShadowSimCameraDevice", "0"},
      {"android.view.Surface", "dev.apksim.video.ShadowSimSurface", "1"},
      {"android.graphics.SurfaceTexture", "dev.apksim.video.ShadowSimSurfaceTexture", "0"},
      {"android.view.Display", "dev.apksim.SkinShape$ShadowSimDisplay", "0"},
      {"android.view.InsetsController", "dev.apksim.SkinShape$ShadowSimInsetsController", "0"},
      {"android.app.ApplicationPackageManager", "dev.apksim.health.ShadowSimPackageManager", "0"},
      {"android.content.pm.PackageParser", "dev.apksim.ShadowSimPackageParser", "0"},
  };

  @Override
  protected Config buildGlobalConfig() {
    return new Config.Builder().setSdk(36).build();
  }

  @Override
  protected ManifestFactory getManifestFactory(Config config) {
    return c -> {
      String apkProp = System.getProperty("apksim.apk");
      if (apkProp == null) {
        // A standby's warm-up (StandbyWarmup): no APK yet, so Robolectric's default application.
        manifestWithoutApk = true;
        return new ManifestIdentifier(null, null, null, null, List.of(), null);
      }
      Path cache = Path.of(System.getProperty("apksim.cache"));
      Path apk = Path.of(apkProp);
      String pkg = System.getProperty("apksim.package");
      return new ManifestIdentifier(pkg, cache.resolve("AndroidManifest.xml"), null, null, List.of(), apk);
    };
  }
}
