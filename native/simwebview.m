// Local Android WebView rendering with a per-view, non-persistent WebKit instance.
#import <Cocoa/Cocoa.h>
#import <WebKit/WebKit.h>
#include <jni.h>

static JavaVM *jvm;
static WKContentRuleListStore *ruleStore;
static NSString *scratchDirectory;
static jclass shadowClass;
static jmethodID loaded, display, evaluated, message, resource;

static void onMain(dispatch_block_t work) {
  CFRunLoopRef main = CFRunLoopGetMain();
  CFRunLoopPerformBlock(main, kCFRunLoopCommonModes, work);
  CFRunLoopWakeUp(main);
}

static JNIEnv *callbackEnv(void) {
  JNIEnv *env = NULL;
  if ((*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) return env;
  return (*jvm)->AttachCurrentThreadAsDaemon(jvm, (void **)&env, NULL) == JNI_OK ? env : NULL;
}

static NSString *readString(JNIEnv *env, jstring text) {
  if (!text) return nil;
  const jchar *chars = (*env)->GetStringChars(env, text, NULL);
  if (!chars) return nil;
  NSString *value = [NSString stringWithCharacters:chars length:(NSUInteger)(*env)->GetStringLength(env, text)];
  (*env)->ReleaseStringChars(env, text, chars);
  return value;
}

static jstring javaString(JNIEnv *env, NSString *text) {
  if (!text) return NULL;
  NSData *utf16 = [text dataUsingEncoding:NSUTF16LittleEndianStringEncoding];
  return (*env)->NewString(env, utf16.bytes, (jsize)text.length);
}

static BOOL allowedURL(NSURL *url) {
  if ([url.scheme isEqualToString:@"apksim-asset"]) return [url.host isEqualToString:@"appassets.androidplatform.net"];
  if ([url.scheme isEqualToString:@"difile"]) return YES;
  return [url.absoluteString isEqualToString:@"about:blank"];
}

@interface SimWebView : NSObject <WKNavigationDelegate, WKScriptMessageHandler, WKURLSchemeHandler>
@property(nonatomic) jlong identifier;
@property(nonatomic) jlong page;
@property(nonatomic) BOOL closed;
@property(nonatomic) BOOL snapshotPending;
@property(nonatomic) BOOL snapshotNeeded;
@property(nonatomic) BOOL rulesReady;
@property(nonatomic) BOOL javascript;
@property(nonatomic) BOOL navigationFinished;
@property(nonatomic) BOOL documentLoaded;
@property(nonatomic) BOOL notified;
@property(nonatomic, strong) WKWebView *web;
@property(nonatomic, strong) WKNavigation *navigation;
@property(nonatomic, copy) dispatch_block_t waitingNavigation;
@property(nonatomic, strong) NSMutableDictionary<NSNumber *, id<WKURLSchemeTask>> *requests;
- (void)snapshot;
- (void)notifyLoaded;
@end

static NSMutableDictionary<NSNumber *, SimWebView *> *peers;
static jlong nextRequest;

@implementation SimWebView

- (void)webView:(WKWebView *)web decidePolicyForNavigationAction:(WKNavigationAction *)action
    preferences:(WKWebpagePreferences *)preferences
    decisionHandler:(void (^)(WKNavigationActionPolicy, WKWebpagePreferences *))decide {
  preferences.allowsContentJavaScript = self.javascript;
  decide(action.targetFrame != nil && allowedURL(action.request.URL)
      ? WKNavigationActionPolicyAllow : WKNavigationActionPolicyCancel, preferences);
}

- (void)webView:(WKWebView *)web didFinishNavigation:(WKNavigation *)navigation {
  if (self.closed || navigation != self.navigation) return;
  self.navigationFinished = YES;
  [self notifyLoaded];
}

- (void)notifyLoaded {
  if (self.notified || !self.navigationFinished || (self.javascript && !self.documentLoaded)) return;
  self.notified = YES;
  JNIEnv *env = callbackEnv();
  if (env) (*env)->CallStaticVoidMethod(env, shadowClass, loaded, self.identifier, self.page, JNI_TRUE);
  [self snapshot];
}

- (void)webView:(WKWebView *)web startURLSchemeTask:(id<WKURLSchemeTask>)task {
  NSURL *url = task.request.URL;
  if (self.closed || !allowedURL(url) || ![task.request.HTTPMethod isEqualToString:@"GET"]) {
    [task didFailWithError:[NSError errorWithDomain:NSURLErrorDomain code:NSURLErrorUnsupportedURL userInfo:nil]];
    return;
  }
  JNIEnv *env = callbackEnv();
  if (!env) {
    [task didFailWithError:[NSError errorWithDomain:NSURLErrorDomain code:NSURLErrorResourceUnavailable userInfo:nil]];
    return;
  }
  jlong request = ++nextRequest;
  self.requests[@(request)] = task;
  jstring location = javaString(env, url.absoluteString);
  (*env)->CallStaticVoidMethod(env, shadowClass, resource, self.identifier, request, location,
      (jboolean)[url isEqual:task.request.mainDocumentURL]);
  (*env)->DeleteLocalRef(env, location);
}

- (void)webView:(WKWebView *)web stopURLSchemeTask:(id<WKURLSchemeTask>)task {
  NSArray<NSNumber *> *keys = [self.requests allKeysForObject:task];
  [self.requests removeObjectsForKeys:keys];
}

- (void)userContentController:(WKUserContentController *)controller didReceiveScriptMessage:(WKScriptMessage *)event {
  if (self.closed || !event.frameInfo.mainFrame || !allowedURL(self.web.URL)) return;
  if ([event.name isEqualToString:@"apksimRender"]) {
    if ([event.body isEqual:@(self.page)]) {
      self.documentLoaded = YES;
      [self notifyLoaded];
    }
    [self snapshot];
  } else if ([event.name isEqualToString:@"apksimBridge"] && [event.body isKindOfClass:NSString.class]) {
    NSString *body = event.body;
    if (body.length > 262144) return;
    JNIEnv *env = callbackEnv();
    if (!env) return;
    jstring content = javaString(env, body);
    (*env)->CallStaticVoidMethod(env, shadowClass, message, self.identifier, self.page, content);
    (*env)->DeleteLocalRef(env, content);
  }
}

- (void)snapshot {
  if (self.closed || !self.web.URL) return;
  if (self.snapshotPending) {
    self.snapshotNeeded = YES;
    return;
  }
  self.snapshotPending = YES;
  jlong page = self.page;
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC / 25), dispatch_get_main_queue(), ^{
    if (self.closed || self.page != page) {
      self.snapshotPending = NO;
      if (self.snapshotNeeded) {
        self.snapshotNeeded = NO;
        [self snapshot];
      }
      return;
    }
    [self.web takeSnapshotWithConfiguration:nil completionHandler:^(NSImage *image, NSError *error) {
      self.snapshotPending = NO;
      if (self.snapshotNeeded) {
        self.snapshotNeeded = NO;
        [self snapshot];
      }
      if (!image || self.closed || self.page != page) return;
      CGImageRef cg = [image CGImageForProposedRect:NULL context:nil hints:nil];
      if (!cg) return;
      NSBitmapImageRep *bitmap = [[NSBitmapImageRep alloc] initWithCGImage:cg];
      NSData *png = [bitmap representationUsingType:NSBitmapImageFileTypePNG properties:@{}];
      JNIEnv *env = callbackEnv();
      if (!env || png.length == 0 || png.length > 32 * 1024 * 1024) return;
      jbyteArray data = (*env)->NewByteArray(env, (jsize)png.length);
      if (!data) return;
      (*env)->SetByteArrayRegion(env, data, 0, (jsize)png.length, png.bytes);
      (*env)->CallStaticVoidMethod(env, shadowClass, display, self.identifier, page, data);
      (*env)->DeleteLocalRef(env, data);
    }];
  });
}
@end

#define JNI(name) Java_dev_apksim_webkit_ShadowSimWebView_##name

JNIEXPORT void JNICALL JNI(nativeInit)(JNIEnv *env, jclass type, jstring scratch) {
  scratchDirectory = readString(env, scratch);
  (*env)->GetJavaVM(env, &jvm);
  shadowClass = (*env)->NewGlobalRef(env, type);
  loaded = (*env)->GetStaticMethodID(env, type, "loaded", "(JJZ)V");
  display = (*env)->GetStaticMethodID(env, type, "display", "(JJ[B)V");
  evaluated = (*env)->GetStaticMethodID(env, type, "evaluated", "(JJLjava/lang/String;)V");
  message = (*env)->GetStaticMethodID(env, type, "message", "(JJLjava/lang/String;)V");
  resource = (*env)->GetStaticMethodID(env, type, "resource", "(JJLjava/lang/String;Z)V");
}

JNIEXPORT void JNICALL JNI(nativeOpen)(JNIEnv *env, jclass type, jlong identifier, jboolean javascript) {
  onMain(^{
    [NSApplication sharedApplication];
    if (!peers) peers = [NSMutableDictionary new];
    SimWebView *peer = [SimWebView new];
    peer.identifier = identifier;
    peer.requests = [NSMutableDictionary new];
    peers[@(identifier)] = peer;
    WKWebViewConfiguration *config = [WKWebViewConfiguration new];
    config.websiteDataStore = WKWebsiteDataStore.nonPersistentDataStore;
    config.defaultWebpagePreferences.allowsContentJavaScript = javascript;
    [config setURLSchemeHandler:peer forURLScheme:@"apksim-asset"];
    [config setURLSchemeHandler:peer forURLScheme:@"difile"];
    [config.userContentController addScriptMessageHandler:peer name:@"apksimBridge"];
    [config.userContentController addScriptMessageHandler:peer contentWorld:WKContentWorld.defaultClientWorld
        name:@"apksimRender"];
    peer.web = [[WKWebView alloc] initWithFrame:NSMakeRect(0, 0, 320, 480) configuration:config];
    peer.web.navigationDelegate = peer;
    // Only locally intercepted resources go through WebKit. The APK's other network calls still use apksim.
    NSString *rules = @"["
        "{\"trigger\":{\"url-filter\":\"^https?://\"},\"action\":{\"type\":\"block\"}},"
        "{\"trigger\":{\"url-filter\":\"^wss?://\"},\"action\":{\"type\":\"block\"}},"
        "{\"trigger\":{\"url-filter\":\"^file://\"},\"action\":{\"type\":\"block\"}}]";
    if (!ruleStore) {
      NSURL *directory = [NSURL fileURLWithPath:[scratchDirectory stringByAppendingPathComponent:@"webview-rules"]
          isDirectory:YES];
      ruleStore = [WKContentRuleListStore storeWithURL:directory];
    }
    [ruleStore compileContentRuleListForIdentifier:@"apksim-local-webview-v1"
        encodedContentRuleList:rules completionHandler:^(WKContentRuleList *list, NSError *error) {
      if (peer.closed) return;
      if (!list) {
        peer.waitingNavigation = nil;
        fputs("[apksim] WebView could not initialize its local content rules\n", stderr);
        return;
      }
      [config.userContentController addContentRuleList:list];
      peer.rulesReady = YES;
      dispatch_block_t work = peer.waitingNavigation;
      peer.waitingNavigation = nil;
      if (work) work();
    }];
  });
}

JNIEXPORT void JNICALL JNI(nativeNavigate)(JNIEnv *env, jclass type, jlong identifier, jlong page,
    jstring destination, jstring html, jstring bridge, jboolean javascript, jstring userAgent) {
  NSURL *url = [NSURL URLWithString:readString(env, destination)];
  NSString *markup = readString(env, html);
  NSString *interfaces = readString(env, bridge);
  NSString *agent = readString(env, userAgent);
  onMain(^{
    SimWebView *peer = peers[@(identifier)];
    if (!peer || !allowedURL(url)) return;
    dispatch_block_t work = ^{
      peer.page = page;
      peer.javascript = javascript;
      peer.navigationFinished = NO;
      peer.documentLoaded = NO;
      peer.notified = NO;
      peer.web.customUserAgent = agent;
      WKUserContentController *content = peer.web.configuration.userContentController;
      [content removeAllUserScripts];
      if (javascript) {
        [content addUserScript:[[WKUserScript alloc] initWithSource:interfaces
            injectionTime:WKUserScriptInjectionTimeAtDocumentStart forMainFrameOnly:YES]];
        NSString *observe = [NSString stringWithFormat:@"(()=>{"
            "const send=value=>window.webkit.messageHandlers.apksimRender.postMessage(value);"
            "const paint=()=>send('');"
            "new MutationObserver(paint).observe(document,{subtree:true,childList:true,attributes:true,characterData:true});"
            "addEventListener('scroll',paint,true);addEventListener('load',paint,true);"
            "addEventListener('load',()=>send(%lld),{once:true});})();", (long long)page];
        [content addUserScript:[[WKUserScript alloc] initWithSource:observe
            injectionTime:WKUserScriptInjectionTimeAtDocumentStart forMainFrameOnly:YES
            inContentWorld:WKContentWorld.defaultClientWorld]];
      }
      peer.navigation = markup ? [peer.web loadHTMLString:markup baseURL:url]
                               : [peer.web loadRequest:[NSURLRequest requestWithURL:url]];
    };
    if (peer.rulesReady) work();
    else peer.waitingNavigation = work;
  });
}

JNIEXPORT void JNICALL JNI(nativeResize)(JNIEnv *env, jclass type, jlong identifier, jfloat width, jfloat height) {
  onMain(^{
    SimWebView *peer = peers[@(identifier)];
    if (!peer) return;
    peer.web.frame = NSMakeRect(0, 0, width, height);
    [peer snapshot];
  });
}

JNIEXPORT void JNICALL JNI(nativeStop)(JNIEnv *env, jclass type, jlong identifier) {
  onMain(^{
    SimWebView *peer = peers[@(identifier)];
    peer.waitingNavigation = nil;
    [peer.web stopLoading];
  });
}

JNIEXPORT void JNICALL JNI(nativeClose)(JNIEnv *env, jclass type, jlong identifier) {
  onMain(^{
    SimWebView *peer = peers[@(identifier)];
    if (!peer) return;
    peer.closed = YES;
    peer.waitingNavigation = nil;
    [peer.web stopLoading];
    [peer.web.configuration.userContentController removeScriptMessageHandlerForName:@"apksimBridge"];
    [peer.web.configuration.userContentController removeScriptMessageHandlerForName:@"apksimRender"
        contentWorld:WKContentWorld.defaultClientWorld];
    peer.web = nil;
    [peers removeObjectForKey:@(identifier)];
  });
}

JNIEXPORT void JNICALL JNI(nativeEvaluate)(JNIEnv *env, jclass type, jlong identifier, jlong request, jstring script) {
  NSString *source = readString(env, script);
  if (!source) return;
  onMain(^{
    SimWebView *peer = peers[@(identifier)];
    [peer.web evaluateJavaScript:source completionHandler:^(id value, NSError *error) {
      if (peer.closed) return;
      [peer snapshot];
      if (request == 0) return;
      JNIEnv *callback = callbackEnv();
      if (!callback) return;
      NSData *json = value ? [NSJSONSerialization dataWithJSONObject:value options:NSJSONWritingFragmentsAllowed error:nil] : nil;
      NSString *result = json ? [[NSString alloc] initWithData:json encoding:NSUTF8StringEncoding] : @"null";
      jstring text = javaString(callback, result);
      (*callback)->CallStaticVoidMethod(callback, shadowClass, evaluated, identifier, request, text);
      (*callback)->DeleteLocalRef(callback, text);
    }];
  });
}

JNIEXPORT void JNICALL JNI(nativeResource)(JNIEnv *env, jclass type, jlong identifier, jlong request,
    jint status, jstring mime, jstring charset, jbyteArray data) {
  NSString *contentType = readString(env, mime) ?: @"application/octet-stream";
  NSString *encoding = readString(env, charset);
  if (encoding.length) contentType = [contentType stringByAppendingFormat:@"; charset=%@", encoding];
  jsize size = (*env)->GetArrayLength(env, data);
  NSMutableData *body = [NSMutableData dataWithLength:(NSUInteger)size];
  if (size) (*env)->GetByteArrayRegion(env, data, 0, size, body.mutableBytes);
  onMain(^{
    SimWebView *peer = peers[@(identifier)];
    id<WKURLSchemeTask> task = peer.requests[@(request)];
    if (!task) return;
    [peer.requests removeObjectForKey:@(request)];
    NSHTTPURLResponse *response = [[NSHTTPURLResponse alloc] initWithURL:task.request.URL
        statusCode:status >= 200 && status <= 599 ? status : 200 HTTPVersion:@"HTTP/1.1"
        headerFields:@{@"Content-Type": contentType}];
    [task didReceiveResponse:response];
    [task didReceiveData:body];
    [task didFinish];
  });
}

JNIEXPORT void JNICALL JNI(nativePointer)(JNIEnv *env, jclass type, jlong identifier,
    jfloat x, jfloat y, jfloat scroll, jboolean tap) {
  NSString *js = tap
      ? [NSString stringWithFormat:@"(()=>{const e=document.elementFromPoint(%g,%g);if(e){e.focus();e.click();}})()", x, y]
      : [NSString stringWithFormat:@"window.scrollBy(0,%g)", scroll];
  onMain(^{
    SimWebView *peer = peers[@(identifier)];
    [peer.web evaluateJavaScript:js completionHandler:^(id value, NSError *error) { [peer snapshot]; }];
  });
}
