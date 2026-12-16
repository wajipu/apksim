package dev.apksim.webkit;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import dev.apksim.HostOs;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.Cleaner;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowWebView;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;
import org.robolectric.util.reflector.Reflector;

/** Presents a local Android WebView through a private macOS WebKit instance. */
@Implements(WebView.class)
public final class ShadowSimWebView extends ShadowWebView {
  private static final String ANDROID_ASSETS = "https://appassets.androidplatform.net";
  private static final String WEBKIT_ASSETS = "apksim-asset://appassets.androidplatform.net";
  private static final Pattern ASSET_URL = Pattern.compile("https:(\\\\*/\\\\*/appassets\\.androidplatform\\.net\\\\*/)");
  private static final String ANDROID_AGENT = "Mozilla/5.0 (Linux; Android 16; wv) AppleWebKit/537.36 "
      + "(KHTML, like Gecko) Version/4.0 Mobile Safari/537.36";
  private static final int MAX_RESOURCE_BYTES = 16 * 1024 * 1024;
  private static final AtomicLong IDS = new AtomicLong();
  private static final Cleaner CLEANER = Cleaner.create(work -> {
    Thread thread = new Thread(work, "apksim-webview-cleaner");
    thread.setDaemon(true);
    return thread;
  });
  private static final Map<Long, WeakReference<ShadowSimWebView>> VIEWS = new ConcurrentHashMap<>();
  private static final ExecutorService RESOURCES = Executors.newFixedThreadPool(2, work -> {
    Thread thread = new Thread(work, "apksim-webview-resource");
    thread.setDaemon(true);
    return thread;
  });
  private static final Paint FILTER = new Paint(Paint.FILTER_BITMAP_FLAG);

  static {
    System.load(HostOs.runtimeLib("libsimwebview").toString());
    nativeInit(System.getProperty("java.io.tmpdir"));
  }

  @RealObject private WebView view;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final Map<String, Object> interfaces = new TreeMap<>();
  private final Map<Long, ValueCallback<String>> evaluations = new TreeMap<>();
  private volatile long id;
  private Cleaner.Cleanable cleanup;
  private boolean destroyed;
  private long page;
  private String url;
  private Bitmap frame;
  private int width, height;
  private float scale;
  private float downY;
  private boolean displaced;

  private long open() {
    if (destroyed) return 0;
    if (id != 0) return id;
    id = IDS.incrementAndGet();
    VIEWS.put(id, new WeakReference<>(this));
    cleanup = CLEANER.register(this, new Dispose(id));
    view.setWillNotDraw(false);
    nativeOpen(id, view.getSettings().getJavaScriptEnabled());
    return id;
  }

  private record Dispose(long id) implements Runnable {
    @Override
    public void run() {
      VIEWS.remove(id);
      nativeClose(id);
    }
  }

  @Implementation
  @Override
  protected void loadUrl(String url) {
    navigate(url, null);
  }

  @Implementation
  @Override
  protected void loadUrl(String url, Map<String, String> headers) {
    navigate(url, null);
  }

  @Implementation
  @Override
  protected void loadData(String data, String mimeType, String encoding) {
    loadDataWithBaseURL(null, data, mimeType, encoding, null);
  }

  @Implementation
  @Override
  protected void loadDataWithBaseURL(String base, String data, String mimeType, String encoding, String historyUrl) {
    if ("base64".equalsIgnoreCase(encoding)) {
      try {
        data = new String(Base64.getMimeDecoder().decode(data), StandardCharsets.UTF_8);
      } catch (IllegalArgumentException invalid) {
        return;
      }
    }
    navigate(base == null ? "about:blank" : base, rewriteAssets(data));
  }

  private void navigate(String destination, String html) {
    if (destination == null) return;
    String local = localUrl(destination);
    if (local == null) return;
    long peer = open();
    if (peer == 0) return;
    url = destination;
    frame = null;
    view.invalidate();
    String agent = view.getSettings().getUserAgentString();
    nativeNavigate(peer, ++page, local, html, bridgeScript(), view.getSettings().getJavaScriptEnabled(),
        agent == null || agent.isBlank() ? ANDROID_AGENT : agent);
  }

  private static String localUrl(String url) {
    if (url.equals("about:blank") || url.startsWith("difile://")) return url;
    Uri uri = Uri.parse(url);
    if ("https".equals(uri.getScheme()) && "appassets.androidplatform.net".equals(uri.getEncodedAuthority())) {
      return WEBKIT_ASSETS + url.substring(ANDROID_ASSETS.length());
    }
    return null;
  }

  private static String rewriteAssets(String value) {
    // Android also passes asset URLs to the page inside JSON encoded as JavaScript source.
    return ASSET_URL.matcher(value).replaceAll("apksim-asset:$1");
  }

  @Implementation
  protected String getUrl() {
    return url;
  }

  @Implementation
  protected void stopLoading() {
    if (id != 0) nativeStop(id);
  }

  @Implementation
  @Override
  protected void addJavascriptInterface(Object object, String name) {
    if (!destroyed && object != null && name != null) interfaces.put(name, object);
  }

  @Implementation
  @Override
  protected void removeJavascriptInterface(String name) {
    if (name != null) interfaces.remove(name);
  }

  @Implementation
  @Override
  protected void evaluateJavascript(String script, ValueCallback<String> callback) {
    if (script == null) return;
    long peer = open();
    if (peer == 0) return;
    long request = callback == null ? 0 : IDS.incrementAndGet();
    if (callback != null) evaluations.put(request, callback);
    nativeEvaluate(peer, request, rewriteAssets(script));
  }

  @Implementation
  protected boolean setFrame(int left, int top, int right, int bottom) {
    // WebView sends layout to its provider, which is a no-op in this runtime.
    return Reflector.reflector(ViewFrame.class, view).setFrame(left, top, right, bottom);
  }

  @ForType(View.class)
  interface ViewFrame {
    @Direct boolean setFrame(int left, int top, int right, int bottom);
  }

  @Implementation
  protected void onDraw(Canvas canvas) {
    if (id == 0) return;
    int w = view.getWidth(), h = view.getHeight();
    float density = view.getResources().getDisplayMetrics().density;
    if (w > 0 && h > 0 && (long) w * h <= 4096L * 4096
        && (w != width || h != height || density != scale)) {
      width = w;
      height = h;
      scale = density;
      nativeResize(id, w / density, h / density);
    }
    if (frame != null) canvas.drawBitmap(frame, null, new Rect(0, 0, w, h), FILTER);
  }

  @Implementation(methodName = "onTouchEvent")
  protected boolean webTouch(MotionEvent event) {
    if (id == 0 || scale <= 0) return false;
    int action = event.getActionMasked();
    float y = event.getY();
    if (action == MotionEvent.ACTION_DOWN) {
      downY = y;
      displaced = false;
    } else if (action == MotionEvent.ACTION_MOVE && (displaced || Math.abs(y - downY) >= 8 * scale)) {
      nativePointer(id, event.getX() / scale, y / scale, (downY - y) / scale, false);
      downY = y;
      displaced = true;
    } else if (action == MotionEvent.ACTION_UP && !displaced) {
      nativePointer(id, event.getX() / scale, y / scale, 0, true);
    }
    return true;
  }

  @Implementation
  @Override
  protected void destroy() {
    destroyed = true;
    id = 0;
    if (cleanup != null) cleanup.clean();
    frame = null;
    interfaces.clear();
    evaluations.clear();
    super.destroy();
  }

  private String bridgeScript() {
    StringBuilder script = new StringBuilder();
    interfaces.forEach((name, target) -> {
      TreeSet<String> methods = new TreeSet<>();
      for (Method method : target.getClass().getMethods()) {
        if (method.isAnnotationPresent(JavascriptInterface.class) && method.getReturnType() == void.class) {
          methods.add(method.getName());
        }
      }
      String object = JSONObject.quote(name);
      script.append("(()=>{const bridge=Object.create(null);");
      for (String nameOfMethod : methods) {
        String method = JSONObject.quote(nameOfMethod);
        script.append("bridge[").append(method).append("]=(...args)=>{")
            .append("window.webkit.messageHandlers.apksimBridge.postMessage(JSON.stringify([")
            .append(object).append(',').append(method).append(",args]));};");
      }
      script.append("Object.defineProperty(window,").append(object)
          .append(",{value:bridge, configurable:true});})();");
    });
    return script.toString();
  }

  private void invokeBridge(String message) {
    try {
      JSONArray invocation = new JSONArray(message);
      String name = invocation.getString(1);
      Object target = interfaces.get(invocation.getString(0));
      if (target == null) return;
      JSONArray args = invocation.getJSONArray(2);
      for (Method method : target.getClass().getMethods()) {
        if (!method.getName().equals(name) || !method.isAnnotationPresent(JavascriptInterface.class)
            || method.getReturnType() != void.class || method.getParameterCount() != args.length()) continue;
        Object[] values = new Object[args.length()];
        if (!readArguments(args, method.getParameterTypes(), values)) continue;
        if (method.trySetAccessible()) method.invoke(target, values);
        return;
      }
    } catch (JSONException | ReflectiveOperationException | RuntimeException ignored) {
      // An invalid page message must not invoke another method or interrupt the host.
    }
  }

  private static boolean readArguments(JSONArray args, Class<?>[] types, Object[] values) throws JSONException {
    for (int i = 0; i < values.length; i++) {
      Object arg = args.get(i);
      Class<?> type = types[i];
      if (type == String.class && (arg instanceof String || arg == JSONObject.NULL)) {
        values[i] = arg == JSONObject.NULL ? null : arg;
      } else if (type == boolean.class && arg instanceof Boolean) {
        values[i] = arg;
      } else if (type == int.class && arg instanceof Integer) {
        values[i] = arg;
      } else if (type == double.class && arg instanceof Number number) {
        values[i] = number.doubleValue();
      } else {
        return false;
      }
    }
    return true;
  }

  private static ShadowSimWebView find(long id) {
    WeakReference<ShadowSimWebView> ref = VIEWS.get(id);
    return ref == null ? null : ref.get();
  }

  // Called by native WebKit on the host main thread, distinct from Android's main Looper.
  private static void loaded(long id, long page, boolean finished) {
    ShadowSimWebView self = find(id);
    if (self != null) self.main.post(() -> {
      if (self.id != id || self.page != page || !finished) return;
      WebViewClient client = self.view.getWebViewClient();
      if (client != null) client.onPageFinished(self.view, self.url);
    });
  }

  private static void display(long id, long page, byte[] png) {
    ShadowSimWebView self = find(id);
    if (self != null) self.main.post(() -> {
      if (self.id != id || self.page != page) return;
      self.frame = BitmapFactory.decodeByteArray(png, 0, png.length);
      self.view.invalidate();
    });
  }

  private static void evaluated(long id, long request, String result) {
    ShadowSimWebView self = find(id);
    if (self != null) self.main.post(() -> {
      ValueCallback<String> callback = self.evaluations.remove(request);
      if (callback != null && self.id == id) callback.onReceiveValue(result);
    });
  }

  private static void message(long id, long page, String content) {
    ShadowSimWebView self = find(id);
    if (self != null) self.main.post(() -> {
      if (self.id == id && self.page == page) self.invokeBridge(content);
    });
  }

  private static void resource(long id, long request, String local, boolean mainFrame) {
    ShadowSimWebView self = find(id);
    if (self == null) {
      nativeResource(id, request, 404, "text/plain", null, new byte[0]);
      return;
    }
    RESOURCES.execute(() -> self.respond(id, request, local, mainFrame));
  }

  private void respond(long id, long request, String local, boolean mainFrame) {
    String original = local.startsWith(WEBKIT_ASSETS + "/")
        ? ANDROID_ASSETS + local.substring(WEBKIT_ASSETS.length()) : local;
    WebResourceResponse response;
    try {
      WebViewClient client = view.getWebViewClient();
      response = client == null ? null : client.shouldInterceptRequest(view, new Request(Uri.parse(original), mainFrame));
    } catch (RuntimeException error) {
      response = null;
    }
    if (response != null) {
      try (InputStream stream = response.getData()) {
        byte[] bytes = stream == null ? new byte[0] : stream.readNBytes(MAX_RESOURCE_BYTES + 1);
        String mime = response.getMimeType();
        String encoding = response.getEncoding();
        if (bytes.length <= MAX_RESOURCE_BYTES) {
          if (mime != null && (mime.startsWith("text/") || mime.contains("javascript"))
              && (encoding == null || encoding.equalsIgnoreCase("UTF-8"))) {
            bytes = rewriteAssets(new String(bytes, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
          }
          nativeResource(id, request, response.getStatusCode(), mime, encoding, bytes);
          return;
        }
      } catch (IOException ignored) {}
    }
    // Only use bytes handed out by Android's own resource interceptor.
    nativeResource(id, request, 404, "text/plain", null, new byte[0]);
  }

  private record Request(Uri uri, boolean mainFrame) implements WebResourceRequest {
    @Override public Uri getUrl() { return uri; }
    @Override public boolean isForMainFrame() { return mainFrame; }
    @Override public boolean isRedirect() { return false; }
    @Override public boolean hasGesture() { return false; }
    @Override public String getMethod() { return "GET"; }
    @Override public Map<String, String> getRequestHeaders() { return Map.of(); }
  }

  private static native void nativeInit(String scratch);
  private static native void nativeOpen(long id, boolean javascript);
  private static native void nativeNavigate(long id, long page, String url, String html, String bridge,
      boolean javascript, String agent);
  private static native void nativeResize(long id, float width, float height);
  private static native void nativeStop(long id);
  private static native void nativeClose(long id);
  private static native void nativeEvaluate(long id, long request, String script);
  private static native void nativeResource(long id, long request, int status, String mime, String charset, byte[] data);
  private static native void nativePointer(long id, float x, float y, float scroll, boolean tap);
}
