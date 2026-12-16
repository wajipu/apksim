# Native code: the ELF loader, the bionic shim, the window

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Code notes
- `ElfLoader`, `Natives`: load the APK's arm64 `.so` files through `native/`.
- `ApplicationInfo.nativeLibraryDir` (and `nativeLibraryRootDir`) is the folder the libraries are extracted to
  (`ShadowSimPackageParser` for the launch's own APK, `ElfLoader.libraryDir`), extracted when the package is parsed,
  before the Application exists. Robolectric left it null: SoLoader (React Native) makes a `File` of it in
  `Application.onCreate` and threw a NullPointerException. A device leaves it empty when the APK keeps its libraries
  uncompressed; a full folder only lets SoLoader find them by path, and its `System.load(path)` reaches `ElfLoader` by
  file name. The cache folder is named for the APK's contents (`ApkCache.key`), so `lib/.extracted`, written once every
  library is out, makes a later launch one stat (extracting cost the test app's cold launch 2-4 ms on the main thread);
  a library missing from a marked folder is extracted again, once a process. `System.mapLibraryName` in app code is
  `Natives.mapLibraryName`, `libNAME.so` as on Android (the JDK's gives `libNAME.dylib`; SoLoader looked for that).
- `JNI_OnLoad` runs at a library's first `System.load`/`loadLibrary`, even when it is already in the process as another
  library's DT_NEEDED (`Module.jni_onload_done`), as ART keeps its own list of libraries loaded from Java. Before it
  ran only for a library not loaded yet: libfbjni, which React Native's libreactnative needs and `HybridData` then loads,
  never registered its natives (`UnsatisfiedLinkError: NativeRunnable.run()` on the JS thread). `onloadfixture.c` /
  `NativeLoaderTest.jniOnLoadRunsForALibraryFirstLoadedAsADependency`.
- `__fwrite_chk` (FORTIFY's fwrite, React Native's glog): `fwrite`, aborting as bionic does when the write would read
  past the caller's buffer. Was a stub returning 0.
- Exported `Java_*` functions are registered by `ElfLoader.bindJavaSymbols` (JNI's by-name lookup cannot see ELF
  symbols). An overload's long name (`Java_cls_method__SIG`) is matched by mangling each native method's argument
  descriptor as JNI does: `/` `_`, `_` `_1`, `;` `_2`, `[` `_3`, and every other character but ASCII letters and
  digits `_0xxxx` (lowercase hex). Before, only the first four were escaped, so an overload whose signature named a
  nested class (`Outer$Inner`, `_00024` in the symbol) or any other such character was never bound
  (UnsatisfiedLinkError at its first call; issue 813). `loaderfixture.c` `overloaded` /
  `NativeLoaderTest.overloadedNativesWithANestedClassInTheSignatureAreBound`. JNI's own table is HotSpot's apart from the
  varargs slots and RegisterNatives (`jnibridge.c`), so `IsAssignableFrom(clazz1, clazz2)` is HotSpot's, and right: "can
  clazz1 be cast to clazz2", as ART's `c2->IsAssignableFrom(c1)` (issue 812 read it the other way round);
  `loaderfixture.c` `assignable` / `NativeLoaderTest.isAssignableFromFollowsTheJniSpec` pins it.
- `ioctl` (Mac only; Linux has glibc's) translates Linux request numbers: FIONBIO, FIONREAD, FIOASYNC, and FIOCLEX/
  FIONCLEX as `fcntl(F_SETFD)` without reading the third argument, which those two do not take (libuv's `uv__cloexec`
  leaves a stale value there: issue 829, a SIGSEGV in `net_ioctl`, which copied an interface name from it before even
  looking at the request). `net_ioctl` handles only SIOCGIFFLAGS, SIOCGIFINDEX and SIOCGIFMTU and answers ENOTTY for
  anything else without touching the argument. `syscall(SYS_ioctl)` goes the same way. `loaderfixture.c` `ioctl` /
  `NativeLoaderTest.ioctlCloexecIgnoresItsThirdArgument`.
- Bionic-only names a large libuv-based library imports (issue 829; Mac and Linux): `__fgets_chk`, `__fread_chk`,
  `__pread_chk`, `__pwrite_chk`, `__readlink_chk` and `__strncpy_chk2`, which abort as bionic does when the call would
  go past the compiler's buffer size and otherwise make the call (glibc's own `__fgets_chk` and `__fread_chk` take
  their arguments in another order, so Linux must not find them by name); `__assert2` (assert: logs bionic's
  `F/libc: file:line: function: assertion "x" failed`, then aborts); `__get_h_errno` (the host's h_errno: macOS's
  global, glibc's per-thread one); libandroid's `ATrace_beginSection`, `endSection`, `isEnabled` (false),
  `begin`/`endAsyncSection` and `setCounter` as no-ops. `loaderfixture.c` `bionicExtras` /
  `NativeLoaderTest.bionicFortifyHErrnoAndATraceWork`.
- `simwindow.m`: Cocoa window and IOSurface present, input queue, Cmd+V paste, `wshot` self-capture.
- `threadqos.c`: the main, drawing and VM threads' priority, with a window or headless (`ThreadQos`, launch.md
  "Launches on a busy machine").
- `elfloader.c`, `bionic.c`, `jnibridge.c`: the Android ELF loader, bionic→libSystem shim, and a JNI table wrapper
  for the AAPCS-vs-Apple varargs difference (chosen by caller address).
- `bionic.c` also has `timerfd_create`/`timerfd_settime` (Mac only, Linux has glibc's: a pipe fed by a thread per
  timer, freed when ELF code calls `close` on it (`net_close`; not `dup2` over it); expirations are added up and written as one 8-byte count while the pipe
  is empty, and `timerfd_settime` clears a count not yet read; no `timerfd_gettime`, no epoll) and a SIGABRT handler
  that logs `[apksim] exit 134: native abort: MESSAGE` (the message from `android_set_abort_message`, a C++ uncaught
  exception's text): before, a native abort ended the process with nothing after the library's own line (issue 477).
  Mac only (Linux has no such line yet). It replaces the JVM's own SIGABRT disposition, so a JVM-internal abort prints it too.
- `setpriority` (Mac only) answers 0 and changes nothing: macOS refuses a Linux tid with ESRCH, and Flutter's engine logs a
  failure for each thread it sets a priority on. `loaderfixture.c` `priority` / `NativeLoaderTest.setpriorityOnOwnThreadsSucceeds`.
- `bionic_events.c` (Mac only; Linux has glibc's), what Dart's event handler (every Flutter app aborted at `pipe2`,
  `eventhandler_linux.cc: Pipe creation failed`) and Rust's mio need: `pipe2` (O_CLOEXEC, O_NONBLOCK; other flags
  EINVAL); `eventfd` (EFD_SEMAPHORE, EFD_NONBLOCK, EFD_CLOEXEC), a counter kept here behind one end of a socket pair
  that is sent a byte at every write adding to it (an edge for edge-triggered epoll each time, as on Linux: mio's
  waker writes without reading) and drained when it goes back to zero, so poll, epoll and ALooper see it readable
  exactly while it is not, and always writable (a pipe's read end never polls writable); ELF code's `read`, `write`, `__read_chk` and `__write_chk` check
  a byte per fd (`efd_mark`) and, for an eventfd, read or add to the counter (8 bytes or EINVAL, 2^64-1 EINVAL,
  overflow EAGAIN or a wait); `epoll_create`/`create1`/`ctl`/`wait`/`pwait` on a kqueue: EVFILT_READ for EPOLLIN or a
  socket's EPOLLRDHUP (EPOLLRDHUP alone: NOTE_LOWAT at INT32_MAX, so only end of stream fires; events no filter
  stands for, such as 0, are taken and report nothing), EVFILT_WRITE for
  EPOLLOUT, udata the caller's epoll_data; EPOLLET is EV_CLEAR, EPOLLONESHOT EV_DISPATCH (the fd's other knote is
  disabled once one fires, until EPOLL_CTL_MOD); the two filters' results for one fd merged into one event, at most
  `maxevents` knotes read per wait so no edge-triggered event is dropped; a pipe with no writer is EPOLLHUP, with no
  reader EPOLLERR, a socket's end of stream EPOLLIN | EPOLLRDHUP; EEXIST, ENOENT, EBADF, EINVAL (the epoll fd itself)
  and EPERM (regular files and folders) as Linux. `net_close` (every close of ELF code) frees an eventfd or epoll
  instance and forgets a closed fd in every instance, and so does `dup2` over one. Not done: an eventfd or watched fd `dup`ed (the copy is a plain
  socket, and epoll does not follow it), `dup3`, EPOLLPRI, EPOLLEXCLUSIVE and EPOLLWAKEUP (ignored), the signal mask of
  `epoll_pwait` (the JVM's), EPOLLHUP for an fd registered without EPOLLIN. `loaderfixture.c` `pipe2`,
  `eventfd`, `epoll` / `NativeLoaderTest.pipe2TakesLinuxFlags`, `eventfdCountsLikeLinux`, `epollLevelEdgeAndOneShot`.
- Also for Flutter (Mac only): `__system_property_find` answers NULL for every name, as `__system_property_get`
  answers "" (no property has a value; Linux's shim did so already), and `__system_property_read_callback`/`_read` take
  the NULL (before, the stub's -1 came back as a pointer); `sched_setaffinity` succeeds and changes nothing,
  `sched_getaffinity` gives every CPU, `__sched_cpucount` (CPU_COUNT) counts them, `pthread_getschedparam` gives
  SCHED_OTHER (Linux's 0) at 0; `__openat_2`, `lseek64`, `malloc_usable_size` (`malloc_size`), and `__gnu_strerror_r`
  (Mac and Linux, issue 801: translates Android errno with `a2d_errno` on macOS, unlike host `strerror` fallthrough,
  and falls back to `Unknown error N`).
  `loaderfixture.c` `properties`, `priority`, `libcNames`.
- `assets.c` (Mac and Linux): libandroid's asset calls, through the app's own Java AssetManager
  (`dev.apksim.NativeAssets`), so native code sees the assets the app's Java code sees: `AAssetManager_fromJava` (one
  pointer per Java AssetManager, held by a weak reference so native code does not keep it alive), `AAssetManager_open` (the asset read whole into memory of
  ours, whatever the mode: what a device does for a compressed asset with ACCESS_BUFFER; NULL for a missing asset or a
  folder), `AAsset_getBuffer`, `read`, `seek`/`seek64` (Android's `handleSeek`: before the start or past the end is -1),
  `getLength`/`64`, `getRemainingLength`/`64`, `isAllocated` (always 1), `close`; `AAsset_openFileDescriptor`/`64` a
  dup of the APK's descriptor with the stored asset's start and length (`AssetManager.openFd`), -1 for a compressed one
  as on a device; `AAssetManager_openDir` and `AAssetDir_getNextFileName`/`rewind`/`close` (files only, no subfolders;
  a missing folder is an empty one). Only open, openDir and openFileDescriptor call Java; a thread the JVM never saw is
  attached as a daemon at its first call and detached when it ends. Before, every Flutter app crashed in `libflutter.so` when
  `AAssetManager_open` gave the stub's -1 as a pointer (it reads `flutter_assets/FontManifest.json` and
  `NativeAssetsManifest.json` this way). Not done: nothing is mapped or streamed, whatever the mode: an open holds the
  asset in the Java heap (read whole) and then in native memory, so a very large one (a game's pack file) can fail to
  open where a device streams it; `AAssetManager_fromJava`'s small structs are never freed. `loaderfixture.c` `assets` (the test app's `loader-fixture/`
  assets, on the test's thread and a native one) / `NativeLoaderTest.assetsReadThroughLibandroid`.
- On macOS the ELF shim maps process-private unnamed POSIX semaphores to atomic counts and address
  waits. The embedded Flutter engine uses them to schedule frames. Its file checks reach the Android
  layout converter for `fstatat64`. The JNI bridge accepts slash-separated class names for ELF calls to
  `ClassLoader.loadClass(String)`, preserving the receiving loader's class lookup and delegation.
- Native EGL, GLES and the surface-backed `ANativeWindow` calls are available with ANGLE on macOS
  (rendering.md). Flutter previously crashed after EGL display initialization failed. Remaining gaps
  include `ANativeWindow_lock` and `ANativeWindow_unlockAndPost` for software rendering,
  `inotify_init1`, `inotify_add_watch`, `inotify_rm_watch`, `accept4`, `sendfile64` and, in some apps,
  `__poll_chk`, `posix_fadvise`, `sched_getcpu` and `libvulkan.so`'s `vk*`. Android's system fonts
  for native Skia (`/system/etc/fonts.xml`) are also pending.
- `elfloader.c` logs, once per library as it loads, the imports nothing implements (neither another loaded library,
  `bionic_lookup` nor the host): `[apksim] lib/arm64-v8a/NAME.so: N imports have no implementation: a, b, c` (names
  counted once each, the list cut at ~400 characters with `(list cut)`, weak imports left out); each gets a stub that logs `native code called unsupported function:
  NAME` when called. Before (issue 523) the line named the symbol only, without its library, and every relocation of it.
  The test app's fixtures print none.
- `alooper.c` (Mac and Linux): the NDK's `ALooper_*` (prepare, forThread, acquire, release, addFd, removeFd,
  pollOnce, pollAll, wake), which native SDKs run their event loops on (issue 477: Mapbox's common library ended the
  app at `ALooper_prepare`). Watched fds are polled with poll(2), level-triggered as epoll is, with Android's
  `Looper::pollOnce` results: idents for fds without a callback (`ALOOPER_PREPARE_ALLOW_NON_CALLBACKS`), callbacks
  unregistered when they return 0, `ALOOPER_POLL_WAKE` for `ALooper_wake`, and an fd added from another thread
  watched at once. A thread with a Java Looper (the main thread, a HandlerThread) gets one backed by it, found by
  `forThread` without `prepare`, as on a device: an `apksim-alooper` thread polls its fds and posts an asynchronous
  message to that Looper (`NativeLoopers`) that runs the ready callbacks there, then waits for it before polling
  again (a message a test reset dropped is posted again after a second; a looper that quit stops its watcher). An fd
  closed without `removeFd` is forgotten, as epoll forgets it. `ALooper_pollOnce` on a Java-backed looper's own
  thread also works, beside the watcher (unusual on a device). Not done: `ALooper_addFd` of an epoll fd,
  `AChoreographer`, `AInputQueue`. `NativeLoaderTest`'s looper tests check a native thread (timerfd, idents, wake),
  the main thread and a HandlerThread.
- JNA and libffi (PR 830; an app using JNA with Rust UniFFI and SQLCipher reaches its welcome screen): JNA picks its
  library from `System.getProperty`, so the translator sends app code's calls of it from `com.sun.jna.*` classes to
  `AppProperties` (`os.name` Linux, `os.arch` aarch64 or x86_64 for the APK's ABI, `java.vm.name` Dalvik, and others
  as a device reports them), and `Platform.isAndroid()` loads the APK's `libjnidispatch.so`; other app code
  (Objenesis, Mockito) keeps the host's values. `ElfLoader`'s demangling finds an overload's `__` separator from the
  right and skips `__0`/`__1`/`__2` (a method name starting with an escaped character:
  `Java_com_sun_jna_Native__1getPointer` is `Native._getPointer`). On the Mac, `bionic.c`'s `mmap` answers a refused
  RWX anonymous mapping with EACCES (macOS gives EINVAL/ENOMEM; libffi falls back to dual-mapped closures only on
  EACCES), and gives libffi's dual mapping (an RX then an RW `MAP_SHARED` mapping of one unlinked temporary file,
  which macOS refuses RX) an anonymous RW region with an RX alias made by `mach_vm_remap`, handed out as the RW half
  when that mapping is asked for (at most 64 RX halves waiting for theirs). `elfloader.c` redirects NDK compiler-rt's
  `__aarch64_sync_cache_range` and `__clear_cache` to `sys_icache_invalidate`: they read `CTR_EL0`, which macOS traps
  at EL0 (SIGILL after libffi writes a trampoline).
- `jnigraphics.c` (Mac and Linux): libjnigraphics' `AndroidBitmap_*` for ELF code, through `NativeBitmaps` (see "Video").

## Rules
- macOS (16 KB pages) never makes a page writable and executable at once: `mprotect`/`mmap` refuse RWX, and MAP_JIT
  memory is writable or executable per thread, never both (checked: a thread executing a MAP_JIT page it may write
  faults). A 4 KB-aligned `.so` (an NDK before r27) has 16 KB pages holding the end of its code and what lld put
  after it, RELRO first: `elfloader.c` makes such pages read+execute once relocated, which a device's linker does to
  RELRO anyway. Writable `.data`/`.bss` on a page with code (`code_page_conflict`: a RELRO under ~12 KB, as in
  libevent's in a Flipper debug build, or `-z norelro`) is refused by default before anything is mapped: a catchable
  UnsatisfiedLinkError naming the APK entry, the rebuild (16 KB pages) and the switch. `--move-shared-data`
  (`-Dapksim.moveSharedData`, warm launches too; ElfLoader hands it to the native side before each load) moves it
  instead (`plan_data_move`): from its 4 KB page to the end of the image, the file's bytes are copied to pages after
  the image, a multiple of 16 KB on, so low 12 bits stay; the code's adrp (and adr/ldr-literal, if still within 1 MB)
  of moved pages is repointed (`patch_moved_refs`, executable sections only); relocations, symbol lookups and the
  dynamic section go through `at()`; dl_iterate_phdr's view follows the move (program headers, the dynamic section's
  address entries, moved symbols' st_value, then read as they are: `symbols_moved`); .eh_frame's PC-relative
  personality and LSDA pointers and each LSDA's type-table entries (typed catches) are repointed (`move_eh_frame`,
  `move_lsda`). What cannot be repointed (code after the moved data, an adr/ldr out of reach, an unwind pointer it
  cannot rewrite) refuses the library; a failed load gives its range back. A line on stderr names each moved library.
  Opt-in only because references with no relocation and no recognisable instruction cannot all be found: clang's
  relative lookup tables (offsets from a table in .rodata to globals), other link-time offsets in data, address
  differences folded into immediates, a one-past-the-end pointer at the moved boundary, data words in code that look
  like adrp. Each review of the move found another class. `--skip-library NAME` makes the app's
  `System.loadLibrary(NAME)` throw without trying (`ElfLoader.skipped`; not DT_NEEDED or dlopen). Every loader error
  names the library's APK entry (`lib/arm64-v8a/NAME.so`) (issue 137).
- A `.so`'s code pages are mapped from the extracted file (`elfloader.c` `load_segment`), not copied, so pages nothing
  patches stay clean (a large app's WebRTC library: 6.1 of 10.9 MB). macOS refuses `mmap(PROT_EXEC)` of a file but
  allows `mprotect` to read+execute of a private file mapping; if refused, the range is copied as before. Never rewrite
  an extracted `.so` in place (ElfLoader renames a new file over it).
- Nothing may change the process locale once the JVM runs threads: macOS's `setlocale` swaps the global locale under
  any thread in `vsnprintf` (a JIT compiler thread crashed in `localeconv_l` while a standby booted, under load). The
  launcher sets `LC_NUMERIC=en_US.UTF-8` on macOS, the value libandroid_runtime's `JNI_OnLoad` sets, so its
  `setlocale` changes nothing. Check new native libraries for `setlocale` imports (`nm -u`).
