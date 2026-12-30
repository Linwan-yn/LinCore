package moe.shizuku.privileged.api.ui.browser

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewAssetLoader
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.net.URLConnection
import kotlinx.coroutines.runBlocking
import moe.shizuku.privileged.api.core.DiagnosticLog
import moe.shizuku.privileged.api.core.ModuleStore
import moe.shizuku.privileged.api.core.ShizukuManager
import moe.shizuku.privileged.api.ui.theme.LinShizukuTheme
import moe.shizuku.privileged.api.util.ActivityTransitions
import org.json.JSONObject
import java.io.File

/**
 * 等 WebView 有非零宽高之后再加载首屏。
 *
 * 这不是保守写法，是必须的：WebView 刚被 addView 时宽高是 0，此时 loadUrl，
 * 页面里 `window.innerHeight` / `100vh` / `getBoundingClientRect()` 全按 0 算，
 * 模块一旦把结果缓存进 JS 变量（很常见），整个首屏布局就固定成塌陷状态，
 * 后面 WebView 有了尺寸也不会重算 —— 用户看到的就是「上面两张卡，下面一片黑」。
 */
private fun WebView.loadWhenSized(target: String) {
    if (width > 0 && height > 0) {
        loadUrl(target)
        return
    }
    val listener = object : android.view.View.OnLayoutChangeListener {
        override fun onLayoutChange(
            v: android.view.View,
            left: Int, top: Int, right: Int, bottom: Int,
            oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
        ) {
            if (v.width > 0 && v.height > 0) {
                v.removeOnLayoutChangeListener(this)
                (v as WebView).loadUrl(target)
            }
        }
    }
    addOnLayoutChangeListener(listener)
}

/** 模块 WebUI 的虚拟域根：https://lin.webui/ */
private val WEBUI_HTTPS_ROOT = "https://${ModuleStore.WEBUI_HOST}/"

/**
 * 把 https://lin.webui/ 下的请求映射到 app 缓存目录里的模块 WebUI 副本。
 *
 * 相当于 KernelSU 的 SuFilePathHandler（那边用 root shell 的 SuFileInputStream 直接流式读
 * /data/adb/modules/<id>/webroot，一个字节都不落地）。我们拿不到那样的免拷贝读取通道
 * （shell 写不了 app 私有目录，app 也读不了模块目录），所以是「先同步一份到缓存、再由这里
 * 按需流式读」。缓存只在模块内容变化时才重建（见 ModuleStore.webuiUrl 的指纹判断），
 * 平时打开 WebUI 是零复制，只剩 WebView 自己那几个请求。
 *
 * 好处不止是快：
 *  - 有了 https 安全上下文，模块里 fetch('config.json') 之类不会再被 CORS 拦；
 *  - localStorage 按单一 origin 存，不再「每个页面各存一份」；
 *  - 页面拿到的 location.protocol 是 https，与 KernelSU 环境下一致，模块不会把自己
 *    误判成「浏览器预览」而关掉功能。
 */
private class WebUiPathHandler(private val root: File) : WebViewAssetLoader.PathHandler {

    override fun handle(path: String): WebResourceResponse? {
        val rel = path.trimStart('/')
        if (rel.isEmpty()) return notFound()
        val rootCanon = runCatching { root.canonicalFile }.getOrNull() ?: return notFound()
        val file = runCatching { File(rootCanon, rel).canonicalFile }.getOrNull() ?: return notFound()
        // 防目录穿越：解析后的真实路径必须仍在 WebUI 根目录内
        if (!file.path.startsWith(rootCanon.path + File.separator)) return notFound()
        if (!file.isFile) return notFound()
        val mime = guessMime(rel)
        return runCatching {
            WebResourceResponse(
                mime,
                if (isTextual(mime)) "utf-8" else null,
                200,
                "OK",
                // no-store：模块更新后缓存目录被整体重建，不能让 WebView 还拿旧的字节
                mapOf("Cache-Control" to "no-store"),
                file.inputStream()
            )
        }.getOrNull()
    }

    private fun notFound(): WebResourceResponse = WebResourceResponse(
        "text/plain", "utf-8", 404, "Not Found",
        emptyMap(), ByteArrayInputStream(ByteArray(0))
    )

    private fun isTextual(mime: String): Boolean =
        mime.startsWith("text/") || mime.endsWith("javascript") || mime.endsWith("json") ||
            mime.endsWith("xml") || mime.endsWith("svg+xml")

    private fun guessMime(name: String): String {
        URLConnection.guessContentTypeFromName(name)?.let { return it }
        return when (name.substringAfterLast('.', "").lowercase()) {
            "js", "mjs" -> "application/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "html", "htm" -> "text/html"
            "svg" -> "image/svg+xml"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "wasm" -> "application/wasm"
            else -> "application/octet-stream"
        }
    }
}

class BrowserActivity : ComponentActivity() {

    companion object {
        /**
         * 给浏览器 Intent 打一个稳定的文档标识。
         *
         * 配合 AndroidManifest 里的 `documentLaunchMode="intoExisting"`：
         * 同一个标识再次打开时，系统会复用最近任务里已有的那张卡片，
         * 而不是在后台再堆一张同模块的卡。KernelSU 的 WebUIActivity 用的是同一套
         * （`documentLaunchMode="intoExisting"` + `taskAffinity="<pkg>.webui"` +
         * `autoRemoveFromRecents="true"`），所以它每个模块恰好一张卡，退出即消失。
         */
        fun withDocumentKey(intent: Intent, key: String): Intent {
            intent.data = android.net.Uri.parse("lincore://doc/" + android.net.Uri.encode(key))
            return intent
        }
    }

    private var webView: WebView? = null

    // P1-1 修复：当前页面是否处于受信任的模块本地 file:// 上下文（持有 ksu 桥）。
    // 仅模块本地页面持桥；导航离开（https 或其他路径）立即移除桥，防止远程页面
    // 或越界页面获得服务端命令执行权限。
    private var trustedLocal = false

    // P1-1 修复：模块 ID 提升为成员（导航白名单 handleModuleNavigation 需要）
    private var moduleId: String? = null

    /** 当前待回答的 JS 弹窗。WebView 默认弹窗是系统白底方角对话框，与深色 WebUI 完全脱节。 */
    private var jsDialog by mutableStateOf<JsDialogRequest?>(null)

    /** 已解析出来的页面地址；空串表示还在后台解析（此时界面显示加载态）。 */
    private val resolvedUrl = mutableStateOf("")

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // 90i 轮：移除 WebView 内核预热——Chromium 预载会让 App 进程常驻 RES 增加数十 MB；
        // 模块 WebUI 按需创建（首开慢数百 ms，换取前后台内存占用显著下降）

        val urlExtra = intent.getStringExtra("url")
        val title = intent.getStringExtra("title") ?: "浏览器"
        moduleId = intent.getStringExtra("module_id")

        // 最近任务里的卡片标题。模块 WebUI 写成「LinCore - 模块名」，
        // 和 KernelSU 的「KernelSU - 模块名」同款：后台切回来一眼能认出是哪个模块，
        // 而不是一排都叫「LinCore」的缩略图。
        if (moduleId != null) {
            runCatching {
                val label = "LinCore - $title"
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    setTaskDescription(
                        android.app.ActivityManager.TaskDescription.Builder().setLabel(label).build()
                    )
                } else {
                    @Suppress("DEPRECATION")
                    setTaskDescription(android.app.ActivityManager.TaskDescription(label))
                }
            }
        }
        // 87 轮：模块 WebUI 隐藏顶栏（全屏展示网页内容）；通用浏览器保留顶栏
        val hideTopBar = moduleId != null

        // URL 可能在界面上场之后才定下来。
        // 模块 WebUI 首次打开要先扫模块、同步 webroot、读配置做首帧主题（首开一两秒），
        // 这段以前是在列表页的点击回调里同步跑的，用户点完「WEBUI」界面直接僵住。
        // 现在改成：点击立刻起本页（转场马上开始），URL 在这里的后台线程算，
        // 算完之前显示加载态。
        if (!urlExtra.isNullOrBlank()) resolvedUrl.value = urlExtra
        else if (moduleId == null) resolvedUrl.value = "https://shizuku.rikka.app/"

        setContent {
            LinShizukuTheme {
                LaunchedEffect(Unit) {
                    val mid = moduleId
                    if (resolvedUrl.value.isBlank() && mid != null) {
                        val u = withContext(Dispatchers.IO) {
                            ModuleStore.webuiUrlById(applicationContext, mid)
                        }
                        if (u.isBlank()) {
                            Toast.makeText(
                                this@BrowserActivity,
                                "该模块没有可用的 WebUI（缺入口文件或声明为 http）",
                                Toast.LENGTH_SHORT
                            ).show()
                            finishWithTransition()
                        } else {
                            resolvedUrl.value = u
                        }
                    }
                }
                BrowserScreen(
                    title = title,
                    url = resolvedUrl.value,
                    hideTopBar = hideTopBar,
                    moduleId = moduleId,
                    jsDialog = jsDialog,
                    onJsDialog = { jsDialog = it },
                    onJsDialogAnswer = { ok, text ->
                        jsDialog?.answer?.invoke(ok, text)
                        jsDialog = null
                    },
                    onBack = { finishWithTransition() },
                    onWebViewCreated = { view ->
                        webView = view
                        // Lin 模块本地 WebUI：注入 ksu 兼容桥（KernelSU/AxManager WebUI 协议）
                        // 90af：模块目录优先内部自有路径（新装模块），老路径兼容
                        // P1-1 修复：仅对模块本地 file:// 页面注入 ksu 桥；
                        // 远程 https:// 模块页面只读浏览、不持桥（防远程页面获得命令执行权限）
                        // P1-1 修复：局部变量规避成员可变属性的智能转换限制
                        val mid = moduleId
                        if (mid != null) {
                            // 本地模块页的两种形态：
                            // 1) file:///…（旧路径，仍兼容）
                            // 2) https://lin.webui/…（虚拟域，文件由 WebViewAssetLoader 从缓存读）
                            // 虚拟域是 https，所以必须在这里显式认出来，否则会被当成远程页面不给桥。
                            val isLocalModulePage =
                                resolvedUrl.value.startsWith("file:") ||
                                    resolvedUrl.value.startsWith(WEBUI_HTTPS_ROOT)
                            if (isLocalModulePage) {
                                val dir = ModuleStore.moduleFileDir(this, mid)
                                view.addJavascriptInterface(LinModuleJsBridge(this, view, dir), "ksu")
                                trustedLocal = true
                            }
                        }
                    },
                    onShouldOverrideUrlLoading = { v, req -> handleModuleNavigation(v, req) }
                )
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView?.canGoBack() == true) {
            webView?.goBack()
        } else {
            finishWithTransition()
        }
    }

    private fun finishWithTransition() {
        ActivityTransitions.finishWithAnimation(this)
    }

    /**
     * P1-1 修复：模块 WebUI 导航白名单（类作用域实现，可访问受信任状态与上下文）。
     *  - file:// 仅限本模块 webui 缓存目录内：保持/恢复 ksu 桥
     *  - https:// 允许浏览（如跳转官网/远程 API），但离开受信任上下文即移除 ksu 桥，
     *    远程页面永远无命令执行权限
     *  - http:// 明文及 intent/javascript/data/geo 等一律拦截
     *  - 非模块场景（通用浏览器）：仅放行 http/https
     */
    private fun handleModuleNavigation(view: WebView?, request: WebResourceRequest?): Boolean {
        val target = request?.url ?: return false
        val targetStr = target.toString()
        val scheme = target.scheme ?: ""
        val mid = moduleId
        if (mid != null) {
            // 与 ModuleStore.webuiUrl 同口径：Uri.fromFile 得到 file:///…，比 File.toURI()
            // 的 file:/… 更接近 WebView 实际回传的 URL 形式，前缀比对才不会恒为 false。
            val webuiRoot = android.net.Uri.fromFile(
                File(applicationContext.cacheDir, "webui_$mid")
            ).toString() + "/"
            when {
                // 虚拟域必须排在下面的通用 https 分支之前：它虽然是 https，
                // 但依然是本模块自己的页面，要保留 ksu 桥，不能被当成远程页面踢掉。
                scheme == "https" && targetStr.startsWith(WEBUI_HTTPS_ROOT) -> {
                    if (!trustedLocal) {
                        runCatching {
                            val dir = ModuleStore.moduleFileDir(this, mid)
                            view?.addJavascriptInterface(LinModuleJsBridge(this, view, dir), "ksu")
                            trustedLocal = true
                        }
                    }
                    view?.loadUrl(targetStr)
                }
                scheme == "file" && targetStr.startsWith(webuiRoot) -> {
                    if (!trustedLocal) {
                        runCatching {
                            val dir = ModuleStore.moduleFileDir(this, mid)
                            view?.addJavascriptInterface(LinModuleJsBridge(this, view, dir), "ksu")
                            trustedLocal = true
                        }
                    }
                    view?.loadUrl(targetStr)
                }
                scheme == "https" -> {
                    if (trustedLocal) {
                        runCatching {
                            view?.removeJavascriptInterface("ksu")
                            trustedLocal = false
                        }
                    }
                    view?.loadUrl(targetStr)
                }
                else -> {
                    // 越界 file 或 http/intent 等：拦截，并移除桥
                    if (trustedLocal) {
                        runCatching {
                            view?.removeJavascriptInterface("ksu")
                            trustedLocal = false
                        }
                    }
                }
            }
            return true
        }
        // 通用浏览器：放行 http/https，以及 App 自带只读资源（assets 里的内置页面）。
        // assets 内容随 APK 一起签名，不含可变外部输入，放行不引入越权面。
        if (scheme == "http" || scheme == "https" ||
            targetStr.startsWith("file:///android_asset/")
        ) {
            view?.loadUrl(targetStr)
        }
        return true
    }
}

/**
 * 90v 轮：页面加载完成后注入的 JS。
 * - ksu.execPromise(cmd, opts) → Promise<{errno, stdout, stderr}>（KsuWebUI 现代模块可用 await）
 * - window.__lin_webview_info：WebView 兼容性探测（fixed/vh 是否可用），供模块条件降级
 */
private val JS_PROMISE_WRAPPER: String = """
(function() {
  var b = window.ksu;
  if (!b || !b.exec || b.execPromise) return;
  b.execPromise = function(cmd, opts) {
    return new Promise(function(resolve) {
      var n = 'cbp' + Date.now() + Math.floor(Math.random() * 1e6);
      window[n] = function(errno, out, err) {
        try { delete window[n]; } catch (e) { window[n] = undefined; }
        resolve({ errno: errno, stdout: out || '', stderr: err || '' });
      };
      b.exec(cmd, opts || '{}', n);
    });
  };
})();
"""

private val JS_COMPAT_PROBE: String = """
(function() {
  if (window.__lin_webview_info) return;
  var info = {
    webviewVersion: (navigator.userAgent.match(/Chrome\/(\d+)/) || [])[1] || 'unknown',
    fixedSupported: true,
    vhSupported: true,
    innerHeight: window.innerHeight,
    devicePixelRatio: window.devicePixelRatio
  };
  try {
    var el = document.createElement('div');
    el.style.cssText = 'position:fixed;bottom:0;left:0;width:1px;height:1px;';
    document.body.appendChild(el);
    var r = el.getBoundingClientRect();
    info.fixedSupported = r.bottom > 0 && Math.abs(r.bottom - window.innerHeight) < 2;
    document.body.removeChild(el);
  } catch (e) {}
  try {
    var d = document.createElement('div');
    d.style.cssText = 'height:50vh;position:absolute;top:-9999px;';
    document.body.appendChild(d);
    var h = d.getBoundingClientRect().height;
    document.body.removeChild(d);
    info.vhSupported = Math.abs(h - window.innerHeight * 0.5) < 2;
  } catch (e) {}
  window.__lin_webview_info = info;
  try { if (window.console) console.log('[Lin WebView]', JSON.stringify(info)); } catch (e) {}
})();
"""

/**
 * 90w 轮：vh 单位兜底 polyfill（幂等，节流防抖）。
 * 针对 WebView 渲染引擎的 vh 塌陷（height/min-height/max-height/top/bottom 中 vh 计算为 0 或错误），
 * 将元素内联样式中的 vh 声明换算为基于 window.innerHeight 的真实 px，
 * 修复 fixed/flex 容器高度塌陷导致的界面截断/空白。仅处理含 vh 的样式声明，不触碰其他布局。
 */
private val JS_VH_POLYFILL: String = """
(function() {
  if (window.__lin_vh_polyfilled) return;
  window.__lin_vh_polyfilled = true;
  // 只在 WebView 真的算错 vh 时才跑。这段会遍历 document.querySelectorAll('*') 并为每个
  // 元素 getComputedStyle，再用 MutationObserver 盯全树 style/class —— 主题切换恰好会
  // 触发成千上万次 style/class 变更，每次都排一次全树扫描，深色/浅色切换因此卡顿。
  // 现代 Chromium（Chrome 90+）vh 计算早就正常，这一步在绝大多数机器上纯属白烧 CPU，
  // 先读兼容探测结果，正常就直接退出。
  var probe = window.__lin_webview_info;
  if (!probe || probe.vhSupported !== false) return;
  var PROPS = ['height', 'min-height', 'max-height', 'top', 'bottom'];
  var timer = null;
  function fix() {
    timer = null;
    var h = window.innerHeight || document.documentElement.clientHeight;
    if (!h) return;
    var els = document.querySelectorAll('*');
    for (var i = 0; i < els.length; i++) {
      var el = els[i];
      var cs = getComputedStyle(el);
      var changed = false;
      for (var j = 0; j < PROPS.length; j++) {
        var p = PROPS[j];
        var v = cs.getPropertyValue(p);
        if (v && v.indexOf('vh') !== -1) {
          el.style.setProperty(p, (parseFloat(v) * h / 100) + 'px', 'important');
          changed = true;
        }
      }
      if (changed) el.setAttribute('data-lin-vh-fixed', '1');
    }
  }
  function schedule() {
    if (timer) return;
    timer = setTimeout(fix, 300);
  }
  fix();
  window.addEventListener('resize', schedule);
  if (window.MutationObserver) {
    new MutationObserver(function() { schedule(); }).observe(
      document.documentElement,
      { childList: true, subtree: true, attributes: true, attributeFilter: ['style', 'class'] }
    );
  }
})();
"""

/**
 * 90x 轮：通用 flex 列布局兜底（幂等，节流）。
 * 针对 WebView 中 html/body height:100% 基准错误导致的 flex 滚动区（如 .main{flex:1;overflow-y:auto}）
 * 高度塌陷——症状为内容只显示顶部一小段后截断、页面无法滚动。
 * 强制 html/body 高度 = window.innerHeight，并把 body 直接子元素中 flex:1 且可滚动的容器
 * 显式设为剩余高度（可视高 - 固定头部）。仅作用于匹配布局的页面，不触碰其他样式。
 */
private val JS_LAYOUT_FIX: String = """
(function() {
  if (window.__lin_layout_fixed) return;
  window.__lin_layout_fixed = true;
  // 同 vh polyfill：布局正常时完全不介入。旧实现在每个 DOM 变动后都排一次全树
  // getComputedStyle 扫描，滚动列表、切页、切主题都会持续触发，是 WebUI 掉帧的主要来源。
  var probe = window.__lin_webview_info;
  if (!probe || probe.vhSupported !== false) return;
  var timer = null;
  function fix() {
    timer = null;
    var b = document.body;
    var de = document.documentElement;
    if (!b || !de) return;
    var h = window.innerHeight || de.clientHeight;
    if (!h) return;
    var bcs = window.getComputedStyle(b);
    // 仅处理 flex 列布局（body 直接子元素含 flex:1 滚动容器，如 GAME OPTIMIZER 的 .main）
    if (bcs.flexDirection !== 'column') return;
    var growScroll = null;
    var kids = b.children;
    var i;
    for (i = 0; i < kids.length; i++) {
      var cs = window.getComputedStyle(kids[i]);
      if (cs.position === 'fixed' || cs.position === 'absolute') continue;
      var canScroll = cs.overflowY === 'auto' || cs.overflowY === 'scroll' || cs.overflow === 'auto' || cs.overflow === 'scroll';
      if (cs.flexGrow === '1' && canScroll) { growScroll = kids[i]; break; }
    }
    // 无内部滚动容器（body 文档流直接滚动型）→ 完全不干预，保持原生滚动
    if (!growScroll) return;
    // 有内部滚动容器 → 强制 html/body 高度=视口，滚动容器设剩余高度
    de.style.height = h + 'px';
    b.style.height = h + 'px';
    var used = 0;
    for (i = 0; i < kids.length; i++) {
      var el = kids[i];
      var cs2 = window.getComputedStyle(el);
      if (cs2.position === 'fixed' || cs2.position === 'absolute') continue;
      if (cs2.flexShrink === '0') used += el.offsetHeight || 0;
    }
    var avail = h - used;
    if (avail > 0) {
      growScroll.style.height = avail + 'px';
      growScroll.style.maxHeight = avail + 'px';
      growScroll.style.flex = '0 0 auto';
    }
  }
  fix();
  window.addEventListener('resize', function() { if (timer) return; timer = setTimeout(fix, 200); });
  if (window.MutationObserver) {
    new MutationObserver(function() { if (timer) return; timer = setTimeout(fix, 300); }).observe(
      document.documentElement, { childList: true, subtree: true }
    );
  }
})();
"""

/**
 * `Miuix.rescan()` 合帧。
 *
 * 模块在主题/风格切换时（theme.js 的 refreshShape）会调一次 `Miuix.rescan()`，
 * 那个函数会遍历全 DOM 重新打圆角标记。用户连点主题卡片时，几次切换连着进来，
 * 就是几次全树遍历，叠加在样式重算上，表现成"点一下卡一下"。
 * 这里把它合到同一 tick 只跑一次：调用方不读返回值，延迟执行不改变语义。
 * 自身幂等（__linThrottled），重复注入安全，所以放在总门控之外单独执行。
 */
private val JS_MIUIX_THROTTLE: String = """
(function() {
  var m = window.Miuix;
  if (!m || typeof m.rescan !== 'function' || m.__linThrottled) return;
  var orig = m.rescan.bind(m);
  var queued = 0;
  m.rescan = function() {
    if (queued) return;
    queued = 1;
    setTimeout(function() {
      queued = 0;
      try { orig(); } catch (e) {}
    }, 0);
  };
  m.__linThrottled = 1;
})();
"""

/**
 * 四个兼容层合并成一次注入。`evaluateJavascript` 每次都是跨进程 IPC，分四次调用会在
 * 首屏最敏感的几百毫秒里抢主线程；合成一次后仍是幂等 IIFE，重复注入无副作用。
 */
private val JS_ALL: String =
    "(function(){if(window.__linAllInjected)return;window.__linAllInjected=1;\n" +
        JS_PROMISE_WRAPPER + "\n;" + JS_COMPAT_PROBE + "\n;" + JS_VH_POLYFILL + "\n;" + JS_LAYOUT_FIX +
        "\n})();\n;" + JS_MIUIX_THROTTLE

/**
 * 拦截 `ax://kernelsu.js`（AxManager WebUI 的 ESM 桥）时返回的模块实现。
 *
 * 模块的 bridge.js 会按 Axeron → `import("ax://kernelsu.js")` → `import("kernelsu")` →
 * `window.ksu` 的顺序探测，前两级在没有对应宿主时是**各 1.5 秒超时**，等于每次打开
 * WebUI 都白等 3 秒才连上 Shell。这里把这两级直接满足掉，指向我们的 ksu 桥，
 * 首屏立即可用，而且宿主标识会正确显示为 KernelSU（而不是兜底的 direct）。
 */
private val JS_KSU_MODULE: String = """
export async function exec(cmd) {
  try {
    return await new Promise(function(resolve, reject) {
      var n = '__ax_' + Date.now() + Math.floor(Math.random() * 1e6);
      window[n] = function(errno, out, err) {
        try { delete window[n]; } catch (e) { window[n] = undefined; }
        resolve({ errno: errno, stdout: out || '', stderr: err || '' });
      };
      if (!window.ksu || !window.ksu.exec) { delete window[n]; reject(new Error('no ksu bridge')); return; }
      window.ksu.exec(cmd, '{}', n);
    });
  } catch (e) {
    return { errno: -1, stdout: '', stderr: String((e && e.message) || e) };
  }
}
export function execSync(cmd) {
  try { return window.ksu ? window.ksu.execSync(cmd) : ''; } catch (e) { return ''; }
}
export function toast(msg) {
  try { if (window.ksu) window.ksu.toast(msg); } catch (e) {}
}
export function moduleInfo() {
  try { return JSON.parse(window.ksu.moduleInfo()); } catch (e) { return {}; }
}
export function moduleEnabled() {
  try { return !!window.ksu.moduleEnabled(); } catch (e) { return false; }
}
export function download(url, path, cb) {
  try { if (window.ksu) window.ksu.download(url, path, cb); } catch (e) {}
}
export default { exec, execSync, toast, moduleInfo, moduleEnabled, download };
"""

/** WebView 的 JS 弹窗（alert / confirm / prompt）请求。 */
private class JsDialogRequest(
    val message: String,
    val isConfirm: Boolean,
    val isPrompt: Boolean,
    val defaultValue: String,
    val answer: (ok: Boolean, text: String) -> Unit
)

/**
 * Lin 模块 WebUI 的 ksu 兼容桥（KernelSU / AxManager WebUI 协议）：
 * - ksu.exec(cmd, '{}', cbName)：异步执行 shell 命令，回调 (errno, stdout, stderr)
 * - ksu.execSync(cmd)：同步执行 shell 命令，直接返回 stdout 字符串
 * - ksu.moduleInfo()：返回模块信息（moduleDir / moduleId / name / version）
 * - ksu.moduleEnabled()：返回模块当前是否启用
 * - ksu.toast(msg)：在设备上弹出提示
 * - ksu.download(url, path, cbName)：将远程文件下载到模块目录（KernelSU 协议）
 */
private class LinModuleJsBridge(
    private val context: Context,
    private val webView: WebView,
    private val moduleDir: File
) {
    private val moduleId: String = moduleDir.name

    /**
     * 桥命令的工作目录前缀（fix35）。
     *
     * 模块 WebUI 里的相对路径（`freezer_report.sh`、`scripts/xxx`、`config/`）指向的是模块
     * **自己部署出来**的运行目录，不是包内原始文件所在的运行时副本：
     * 真·Magisk 模块的脚本会按 `id -u` 分家 —— root 铺 `/data/local/tmp/<id>`、
     * 非 root 铺 `/data/local/tmp/<id>.<uid>`。fix34 把桥固定 cd 到运行时副本后，
     * 页面能找到 module.prop/自检基础项（BRIDGE_OK / DIR_OK），但
     * freezer_report.sh、冻结引擎脚本、config 目录这些都「无输出」——因为它们只在部署目录里。
     *
     * 所以这里在 shell 内按顺序挑第一个存在的目录，App 侧不做任何 stat
     * （`/data/local/tmp` 属 shell，App 连目录都过不去）。顺序按模块自己的惯例：
     * `<id>.<uid>` → `<id>` → 运行时副本。
     */
    private val workDirPrelude: String by lazy {
        val rt = moduleDir.absolutePath
        val dep = "/data/local/tmp/$moduleId"
        "d='$rt'; " +
            "u=\$(id -u 2>/dev/null || echo 2000); " +
            "for c in '$dep.\$u' '$dep'; do [ -d \"\$c\" ] && d=\"\$c\" && break; done; " +
            "cd \"\$d\""
    }
    // 模块 WebUI 命令执行线程池。原来是单线程（假设 WebUI 串行调用），实测不行：
    // 页面里的状态轮询（freezer_report / svc_status / 内存概览）会长时间占住唯一线程，
    // 这时候点深色开关，它的配置读写只能排在后面，界面表现为「点了半天不动、开关不翻」。
    // 放到 3 条并行线程，读状态与写配置互不堵；命令之间没有共享状态，多线程是安全的。
    private val execPool: java.util.concurrent.ExecutorService =
        // 4 个线程：首屏一般并发 4~6 条 exec，3 个会排到最后两条明显延后；
        // 但也不能无上限 —— 服务端执行命令本身是有排队的，并发开太大反而把
        // 后面几条推到页面自己的超时线外，结果是「一部分数据永远不回来」。
        java.util.concurrent.Executors.newFixedThreadPool(4) { r ->
            Thread(r, "lin-module-jsbridge")
        }

    @JavascriptInterface
    fun moduleInfo(): String {
        return try {
            // 读 module.json（Lin 原生）或 module.prop（Magisk/KernelSU 兼容）取名称/版本
            val json = runBlocking { ShizukuManager.runCommand("cat '${moduleDir.absolutePath}/module.json' 2>/dev/null") }
            val prop = if (json.isBlank()) {
                runBlocking { ShizukuManager.runCommand("cat '${moduleDir.absolutePath}/module.prop' 2>/dev/null") }
            } else ""
            var name = moduleId
            var version = ""
            if (json.isNotBlank()) {
                try {
                    val j = JSONObject(json)
                    name = j.optString("name").ifBlank { name }
                    version = j.optString("version")
                } catch (_: Throwable) {}
            } else if (prop.isNotBlank()) {
                prop.lines().forEach { line ->
                    val idx = line.indexOf('=')
                    if (idx <= 0) return@forEach
                    val k = line.substring(0, idx).trim()
                    val v = line.substring(idx + 1).trim()
                    if (k == "name" && v.isNotBlank()) name = v
                    if (k == "version" && v.isNotBlank()) version = v
                }
            }
            JSONObject()
                .put("moduleId", moduleId)
                .put("moduleDir", moduleDir.absolutePath)
                .put("name", name)
                .put("version", version)
                .toString()
        } catch (_: Throwable) {
            try {
                JSONObject().put("moduleId", moduleId).put("moduleDir", moduleDir.absolutePath).toString()
            } catch (_: Throwable) { "{}" }
        }
    }

    @JavascriptInterface
    fun moduleEnabled(): Boolean {
        return try {
            ModuleStore.isEnabled(context, moduleId)
        } catch (_: Throwable) {
            false
        }
    }

    /** 异步执行：回调 window[cbName](errno, stdout, stderr)（AxManager 兼容）。
     *  90v 轮：errno 由真实进程退出码提供（此前恒为 0，模块无法判断命令失败），
     *  超时/未完成返回 -1。 */
    @JavascriptInterface
    fun exec(cmd: String, opts: String, callbackName: String) {
        // 命令在 Shizuku 服务端经 `sh -c` 执行（管道/PATH 天然支持，见 runCommandStreamingEx）；
        // 内部 20s 空闲超时，外层再留缓冲防回调丢失
        // 页面 JS 侧有自己的超时（bridge.js 默认 5 秒，部分调用显式传 20-70 秒）。
        // 我们必须赶在它放弃之前把回调发出去：一旦晚到，页面那边的 Promise 已经 reject、
        // 回调名也被删掉，结果就是「命令其实执行了，界面却判失败」（保存设置后弹
        // 「仅预览，未保存」、开关不翻）。所以按 opts.timeout 反推内部超时，留 400ms 余量。
        val jsTimeoutMs = runCatching { JSONObject(opts).optLong("timeout", 5_000L) }
            .getOrDefault(5_000L)
        // 留 1.2s 余量给回调 post + 跨进程 evaluateJavascript，保证页面侧永远先收到结果
        val innerTimeoutMs = (jsTimeoutMs - 1_200L).coerceIn(1_200L, 120_000L)

        val t0 = System.currentTimeMillis()
        val future = execPool.submit<Triple<String, String, Int>> {
            val stdout = StringBuilder()
            val stderr = StringBuilder()
            var errno = 0
            // 真实退出码：进程退出码本身（StreamResult.exitCode）在「服务端没连上 / 走兼容通道」
            // 时会是 null，一换算就成 -1，于是任何成功的写盘都被判成失败 ——
            // 模块 WebUI 保存设置后回读 ok=false，界面就弹「风格仅预览，未保存」并且不切高亮。
            // 这里在命令末尾追加一个退出码标记行，从 stdout 里取，比依赖 exitCode 可靠。
            val rcMark = "__LIN_RC__:"
            var markedRc = -1
            try {
                runBlocking {
                    // P1-1 修复：命令锁定在模块目录上下文执行（与 KernelSU WebUI 语义一致），
                    // 防止页面命令依赖/影响全局路径
                    // { ... } 包一层：多行命令按块执行，$? 取的是整块的状态
                    val scopedCmd = "$workDirPrelude && { $cmd\n}; __lin_rc=\$?; echo \"$rcMark\$__lin_rc\""
                    // 有 root 就显式以 root 执行：这类模块的脚本会按 `id -u` 分家
                    // （root 用 /data/local/tmp/<id>，非 root 用 <id>.<uid>），
                    // 安装阶段是以 root 铺的运行时目录，这里若落到 shell(2000) 会去读
                    // 一个从不存在的 <id>.2000 → 首页内存/冻结/引擎全显示「—」。
                    val r = ShizukuManager.runCommandStreamingEx(
                        scopedCmd,
                        identity = if (ShizukuManager.isRooted())
                            ShizukuManager.ExecIdentity.ROOT
                        else ShizukuManager.ExecIdentity.AUTO,
                        onLine = { line, isErr ->
                            if (!isErr && line.startsWith(rcMark)) {
                                markedRc = line.substring(rcMark.length).trim().toIntOrNull() ?: -1
                            } else if (isErr) {
                                stderr.appendLine(line)
                            } else {
                                stdout.appendLine(line)
                            }
                        },
                        timeoutMs = innerTimeoutMs
                    )
                    errno = if (markedRc >= 0) markedRc else (r.exitCode ?: -1)
                }
            } catch (e: Throwable) {
                stderr.appendLine("错误: ${e.message}")
                errno = 127
            }
            Triple(stdout.toString(), stderr.toString(), errno)
        }
        try {
            val (out, err, errno) = try {
                future.get(innerTimeoutMs + 300L, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                future.cancel(true)
                Triple("", "«命令超时（${innerTimeoutMs}ms）»", -1)
            }
            // 耗时埋点：WebUI 的「操作延迟」到底花在哪，靠这条日志说话。
            // 如果大量命令都在 200~400ms 而实际脚本只要几十毫秒，那就是 su 每次 fork
            // 的固定开销（identity=ROOT 会走 su -c），不是模块脚本慢。
            runCatching {
                DiagnosticLog.append(
                    "[WebUI] exec ${System.currentTimeMillis() - t0}ms rc=$errno " +
                        "cmd=${cmd.lineSequence().firstOrNull()?.take(70) ?: ""}"
                )
            }
            val safeOut = if (out.length > 200_000) out.take(200_000) + "\n«输出过长已截断»" else out
            val safeErr = if (err.length > 20_000) err.take(20_000) + "\n«输出过长已截断»" else err
            webView.post {
                try {
                    webView.evaluateJavascript(
                        "window['$callbackName']($errno, ${JSONObject.quote(safeOut)}, ${JSONObject.quote(safeErr)});",
                        null
                    )
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    /**
     * 异步执行的二参重载：KernelSU 的模块大量写成 `ksu.exec(cmd, 'cbName')`。
     * 只提供三参版本时，这种调用在 WebView 里会抛
     * 「No matching JavaScript interface method」，模块直接卡在首屏。
     */
    @JavascriptInterface
    fun exec(cmd: String, callbackName: String) {
        exec(cmd, "{}", callbackName)
    }

    /**
     * 流式执行（KernelSU 的 ksu.spawn）：边跑边把 stdout / stderr 逐行推回页面。
     *
     * 页面侧约定（与 KernelSU 一致）：
     *   window[cb] = { stdout: <emitter>, stderr: <emitter>, emit(){} }
     *   收到数据 → cb.stdout.emit('data', line)
     *   进程结束 → cb.emit('exit', code)；非 0 时再 cb.emit('error', err)
     *
     * 与 exec 的区别是它不占住调用方 —— 长任务（装模块、刷配置、跑压测）可以在页面上
     * 实时看到进度，而不是先转圈再一次性出结果。
     */
    @JavascriptInterface
    fun spawn(command: String, args: String, options: String?, callbackFunc: String) {
        // 参数拼接：与 KernelSU 同口径（逐个空格分隔，不额外加引号）
        val full = StringBuilder()
        runCatching {
            val cwd = JSONObject(options ?: "{}").optString("cwd")
            if (cwd.isNotEmpty()) full.append("cd ").append(cwd).append("; ")
        }
        full.append(command)
        runCatching {
            val arr = org.json.JSONArray(args)
            for (i in 0 until arr.length()) full.append(' ').append(arr.getString(i))
        }
        val cmd = full.toString()

        fun emit(suffix: String, js: String) {
            webView.post {
                runCatching {
                    webView.evaluateJavascript(
                        "(function(){try{window['$callbackFunc']$suffix.$js}catch(e){}})();", null
                    )
                }
            }
        }

        execPool.submit {
            var code = -1
            try {
                runBlocking {
                    val r = ShizukuManager.runCommandStreamingEx(
                        "$workDirPrelude && { $cmd\n}; __lin_rc=\$?; echo \"__LIN_RC__:\$__lin_rc\"",
                        identity = if (ShizukuManager.isRooted())
                            ShizukuManager.ExecIdentity.ROOT
                        else ShizukuManager.ExecIdentity.AUTO,
                        onLine = { line, isErr ->
                            if (!isErr && line.startsWith("__LIN_RC__:")) {
                                code = line.substringAfter(':').trim().toIntOrNull() ?: code
                            } else if (isErr) {
                                emit(".stderr", "emit('data', ${JSONObject.quote(line)})")
                            } else {
                                emit(".stdout", "emit('data', ${JSONObject.quote(line)})")
                            }
                        },
                        // 流式任务不设硬上限，交给页面自己取消；这里只防永久挂死
                        timeoutMs = 10 * 60_000L
                    )
                    if (code < 0) code = r.exitCode ?: -1
                }
            } catch (e: Throwable) {
                emit(".stderr", "emit('data', ${JSONObject.quote("错误: ${e.message}")})")
                code = 127
            }
            emit("", "emit('exit', $code)")
        }
    }

    /** 同步执行：直接返回 stdout（KsuWebUI 协议 exec(cmd) → String）。 */
    @JavascriptInterface
    fun execSync(cmd: String): String {
        return try {
            // P1-1 修复：命令锁定在模块目录上下文执行
            runBlocking { ShizukuManager.runCommand("$workDirPrelude && $cmd") }
        } catch (e: Throwable) {
            "错误: ${e.message}"
        }
    }

    /** 设备 Toast 提示（KernelSU 协议 ksu.toast）。 */
    @JavascriptInterface
    fun toast(msg: String) {
        try {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {}
    }
}

/**
 * 页面加载进度（2dp 覆盖层）。
 *
 * 单独成一个 composable 是关键：`progressState` 只在这里被读，Compose 的重组范围就
 * 被压在这条线以内。放在 BrowserScreen 体里读的话，onProgressChanged 每 1% 都会让
 * 整个界面（含 WebView 的宿主层）重组一次。
 * 外框高度恒为 2dp、不随进度出现/消失变化，避免 WebView 被重新测量。
 */
@Composable
private fun PageProgressBar(progress: androidx.compose.runtime.MutableIntState, modifier: Modifier = Modifier) {
    val value = progress.intValue
    val visible = value in 1..99
    Box(modifier.fillMaxWidth().height(2.dp)) {
        if (visible) {
            LinearProgressIndicator(
                progress = { value / 100f },
                modifier = Modifier.fillMaxWidth().height(2.dp),
                trackColor = androidx.compose.ui.graphics.Color.Transparent,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowserScreen(
    title: String,
    url: String,
    hideTopBar: Boolean,
    // WebUI 虚拟域需要知道是哪个模块，才能把 https://lin.webui/ 映射到对应缓存目录
    moduleId: String?,
    jsDialog: JsDialogRequest?,
    onJsDialog: (JsDialogRequest) -> Unit,
    onJsDialogAnswer: (Boolean, String) -> Unit,
    onBack: () -> Unit,
    onWebViewCreated: (WebView) -> Unit,
    // P1-1 修复：导航拦截回调（由类作用域实现白名单，可访问受信任状态与上下文）
    onShouldOverrideUrlLoading: (WebView?, WebResourceRequest?) -> Boolean = { _, _ -> false }
) {
    val progressState = remember { mutableIntStateOf(0) }
    var currentUrl by remember { mutableStateOf(url) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var fileChooserCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    // 模块 WebUI 文件上传（input type=file）支持（KsuWebUI 同款）
    val fileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        fileChooserCallback?.onReceiveValue(uri?.let { arrayOf(it) })
        fileChooserCallback = null
    }

    // Intercept system back: navigate web history first, then close activity.
    BackHandler(enabled = canGoBack) {
        // WebView back is handled via the activity's onBackPressed; this BackHandler
        // prevents the default finish when web history exists.
    }

    // 顶栏必须占文档流高度，内容从它底边之下开始 —— 这是硬约束。
    // 原先用 Scaffold(topBar = ...)，靠「算出来的」innerPadding 给内容让位：
    // 只要某个 ROM / insets 组合把它算成 0，WebView 就直接顶到 y = 0，
    // 整块被顶栏盖住，表现就是「时 (H)」那一行从顶栏下面钻出来。
    // 改成把顶栏和内容放进同一个 Column：顶栏按测量高度占位，内容 weight(1f)
    // 吃剩下的高度，起点由布局本身决定，物理上不存在与顶栏重叠的可能。
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
      Column(modifier = Modifier.fillMaxSize()) {
            // 87 轮：模块 WebUI 隐藏顶栏（标题/返回/后退/前进/刷新），网页内容从状态栏下方开始全屏展示
            if (!hideTopBar) {
                TopAppBar(
                    title = { Text(title, fontWeight = FontWeight.SemiBold, maxLines = 1) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = { /* webView?.goBack() */ },
                            enabled = canGoBack
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, "后退")
                        }
                        IconButton(
                            onClick = { /* webView?.goForward() */ },
                            enabled = canGoForward
                        ) {
                            Icon(Icons.Filled.ArrowForward, "前进")
                        }
                        IconButton(onClick = { /* webView?.reload() */ }) {
                            Icon(Icons.Filled.Refresh, "刷新")
                        }
                    },
                    scrollBehavior = scrollBehavior
                )
            }
        // 进度条从 Column 里挪出来，做成固定 2dp 的覆盖层：
        // 原来按 1..99 插入 / 移除，每次出现和消失都改变 WebView 的高度，触发整页测量与
        // 重排；再叠上 onProgressChanged 每 1% 就把整个 BrowserScreen 重组一次（一次加载
        // 上百次），加载时那种"一顿一顿"就是这么来的。现在高度恒定，只剩一条 2dp 的线在重绘。
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    // 起点完全由 Column 的测量决定：顶栏占多少，这里就从多少开始。
                    // 隐藏顶栏（模块 WebUI）时补状态栏与手势条；显示顶栏时顶栏已含状态栏，
                    // 这里只补手势条，避免底部内容被导航条压住。
                    .then(
                        if (hideTopBar) Modifier.windowInsetsPadding(WindowInsets.systemBars)
                        else Modifier.navigationBarsPadding()
                    )
                    .clipToBounds()
                    // 给透明的 WebView 垫一层主题底色：深浅切换时先由这层换色，
                    // WebView 重绘完成后无缝盖上去，不会露出白底闪一下。
                    .background(MaterialTheme.colorScheme.background)
            ) {
                // 地址还没解析出来（模块 WebUI 首次要在后台同步文件）：
                // 先给个加载态，别让 WebView 带着空 URL 起来 —— 空 URL 起 WebView 会
                // 先显示一个 about:blank 的空白面，地址确定后又整块重载，白闪两次。
                if (url.isBlank()) {
                    androidx.compose.foundation.layout.Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = androidx.compose.ui.Alignment.Center
                    ) {
                        androidx.compose.material3.Text(
                            text = "正在准备 WebUI…",
                            style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                            color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                AndroidView(
                    factory = { ctx ->
                        // WebUI 虚拟域（对标 KernelSU 的 mui.kernelsu.org）：
                        // 页面 URL 是 https://lin.webui/webroot/index.html，但请求根本不发到网络，
                        // 全部在这里被 WebViewAssetLoader 截住、直接从 app 缓存目录流式读出。
                        // 换来的是 https 安全上下文 —— fetch 同目录资源不再被 CORS 拦、
                        // localStorage 按单一 origin 存、crypto.subtle 可用。
                        // 同时这些文件是「按需读」的，不再每次打开都整目录重拷一遍。
                        val assetLoader = moduleId?.let { mid ->
                            runCatching {
                                WebViewAssetLoader.Builder()
                                    .setDomain(ModuleStore.WEBUI_HOST)
                                    .addPathHandler(
                                        "/",
                                        WebUiPathHandler(
                                            File(ctx.applicationContext.cacheDir, "webui_$mid")
                                        )
                                    )
                                    .build()
                            }.getOrNull()
                        }
                        WebView(ctx).apply {
                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                databaseEnabled = true
                                cacheMode = WebSettings.LOAD_DEFAULT
                                userAgentString = "$userAgentString ShizukuDeepMod/3.0"
                                // 90v 轮（WebView 兼容性落地）：position:fixed + vh 塌陷根因修复。
                                // 90w 轮曾改 false，90x 轮实测恢复 true：GAME OPTIMIZER 等模块均声明
                                // viewport meta（width=device-width），true 下按 meta 渲染最标准，
                                // false 反而忽略 meta 细节；loadWithOverviewMode=false 保持无整页缩放。
                                useWideViewPort = true
                                loadWithOverviewMode = false
                                setSupportZoom(false)
                                builtInZoomControls = false
                                setInitialScale(0)
                                // 91 轮（网页加载提速）：显式启用渲染进程高优先级，让首屏
                                // 绘制/布局线程优先调度（Chromium 默认 NORMAL，低端机首屏
                                // 常被后台任务抢占）。同时关闭不必要的同时多窗口支持。
                                setSupportMultipleWindows(false)
                                // 离屏预栅格化：WebUI 大多是长列表/长面板，滚动时把刚滑出
                                // 屏幕的部分保留为栅格，避免每帧重新光栅化 —— 这是滚动掉帧的
                                // 常见来源。代价是几十 MB 显存，换来滚动明显更稳。
                                setOffscreenPreRaster(true)
                                // 本地 file:// 模块页面允许加载 http 资源（如远程版本检查/图标）
                                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                                // 本地模块 WebUI（file:// web/index.html 及同目录资源）
                                allowFileAccess = true
                                allowContentAccess = true
                                @Suppress("DEPRECATION")
                                setAllowFileAccessFromFileURLs(true)
                                // P1-1 修复：关闭 file 页面万能跨域访问。此前 file:// 模块页面
                                // 可 fetch 任意远程 URL 并读取内容（绕过 CORS），远程投毒页面
                                // 可静默回传设备数据；改为与 Web 标准一致（远程 API 需 https+CORS）。
                                @Suppress("DEPRECATION")
                                setAllowUniversalAccessFromFileURLs(false)
                                // 滚动跟手：去掉边缘拉伸光晕与滚动条，滚动时少两层绘制。
                                // WebView 的 overscroll 发光在深色页面上尤其明显，会盖出
                                // 一圈灰蓝色渐变，观感上像是掉帧。
                                mediaPlaybackRequiresUserGesture = true
                                // 页面自己管深浅（data-theme + 自己的 CSS），必须关掉 WebView 的
                                // 「算法暗化」：系统处于深色时它会把页面再做一次反色，
                                // 于是模块的深色样式被反色成浅色、开关显示深色页面却是浅色；
                                // 而且每次主题切换都多一轮全页重绘，是掉帧的来源之一。
                                if (android.os.Build.VERSION.SDK_INT >= 33) {
                                    try {
                                        setAlgorithmicDarkeningAllowed(false)
                                    } catch (_: Throwable) {}
                                } else {
                                    try {
                                        @Suppress("DEPRECATION")
                                        forceDark = WebSettings.FORCE_DARK_OFF
                                    } catch (_: Throwable) {}
                                }
                            }
                            overScrollMode = android.view.View.OVER_SCROLL_NEVER
                            isVerticalScrollBarEnabled = false
                            isHorizontalScrollBarEnabled = false
                            // 背景透明：由外层 Compose 容器的主题底色透出。深浅色切换时
                            // WebView 重绘前会短暂露出自己的背景，白色就是那一下「闪白」。
                            setBackgroundColor(android.graphics.Color.TRANSPARENT)
                            // 渲染进程按「前台重要」对待：切主题/换页时整棵树要重算样式，
                            // 排在后台优先级上会被系统压帧（体感就是点了开关半天不翻）。
                            // API 26+ 才有；旧内核反射找不到就跳过。
                            if (android.os.Build.VERSION.SDK_INT >= 26) {
                                try {
                                    setRendererPriorityPolicy(
                                        android.webkit.WebView.RENDERER_PRIORITY_IMPORTANT,
                                        false
                                    )
                                } catch (_: Throwable) {}
                            }
                            // 91 轮（网页加载提速）：渲染进程优先级提到 HIGH，首屏绘制更快。
                            // WebView.setRenderPriority 在各 ROM/SDK 存在差异（P 起标记废弃、
                            // 部分定制内核直接移除），用反射静默调用，失败不影响加载。
                            try {
                                val wvClass = Class.forName("android.webkit.WebView")
                                val prioClass = wvClass.classes.firstOrNull {
                                    it.simpleName == "RendererPriority"
                                }
                                if (prioClass != null) {
                                    val high = prioClass.getField("HIGH").get(null)
                                    wvClass.getMethod("setRenderPriority", prioClass)
                                        .invoke(null, high)
                                }
                            } catch (_: Throwable) {}
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean {
                                    // P1-1 修复：导航拦截交由类作用域的白名单实现
                                    // （可访问受信任状态 trustedLocal、模块上下文与 Activity）
                                    if (onShouldOverrideUrlLoading(view, request)) return true
                                    request?.url?.let { view?.loadUrl(it.toString()) }
                                    return true
                                }

                                // 拦截模块 WebUI 的 ESM 桥请求（ax://kernelsu.js 与裸名 kernelsu）：
                                // 不拦的话 bridge.js 两级 import 各要等 1.5 秒超时才落到 window.ksu，
                                // 每次打开 WebUI 都白屏等 3 秒。这里直接返回基于 ksu 的等价模块。
                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): android.webkit.WebResourceResponse? {
                                    val u = request?.url?.toString() ?: return null
                                    val hit = when {
                                        u.startsWith("ax://kernelsu.js") -> true
                                        u.endsWith("/kernelsu.js") -> true
                                        u.endsWith("/kernelsu") -> true
                                        else -> false
                                    }
                                    if (!hit) {
                                        // 虚拟域请求交给 loader；其它域名它会自己返回 null，
                                        // 继续走 WebView 默认流程。
                                        val reqUrl = request?.url ?: return null
                                        return runCatching {
                                            assetLoader?.shouldInterceptRequest(reqUrl)
                                        }.getOrNull()
                                    }
                                    return try {
                                        android.webkit.WebResourceResponse(
                                            "application/javascript",
                                            "UTF-8",
                                            JS_KSU_MODULE.byteInputStream()
                                        )
                                    } catch (_: Throwable) {
                                        null
                                    }
                                }

                                override fun doUpdateVisitedHistory(
                                    view: WebView?,
                                    url: String?,
                                    isReload: Boolean
                                ) {
                                    canGoBack = view?.canGoBack() == true
                                    canGoForward = view?.canGoForward() == true
                                }

                                // 91 轮（网页加载提速）：首帧绘制完成即注入兼容层 JS，
                                // 比 onPageFinished 平均提前数百 ms 可用；onPageFinished
                                // 仍兜底注入（全部 JS 幂等，重复注入无副作用）。
                                override fun onPageCommitVisible(view: WebView?, url: String?) {
                                    super.onPageCommitVisible(view, url)
                                    try {
                                        view?.evaluateJavascript(JS_ALL, null)
                                    } catch (_: Throwable) {}
                                }

                                // 90v 轮：页面加载完成后注入 ksu.execPromise 封装与
                                // window.__lin_webview_info 兼容性探测（供模块条件降级）
                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    try {
                                        view?.evaluateJavascript(JS_ALL, null)
                                    } catch (_: Throwable) {}
                                }
                            }
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    progressState.intValue = newProgress
                                }

                                override fun onShowFileChooser(
                                    webView: WebView?,
                                    filePathCallback: ValueCallback<Array<Uri>>?,
                                    fileChooserParams: FileChooserParams?
                                ): Boolean {
                                    fileChooserCallback = filePathCallback
                                    fileLauncher.launch(arrayOf("*/*"))
                                    return true
                                }

                                // 接管 JS 弹窗，改用 Material3 圆角对话框渲染。
                                // 不接管时 WebView 会弹系统原生白底方角框，标题还带
                                // 「网址为“file://”的网页显示」，与深色 WebUI 完全脱节。
                                override fun onJsAlert(
                                    view: WebView?,
                                    url: String?,
                                    message: String?,
                                    result: JsResult?
                                ): Boolean {
                                    if (result == null) return false
                                    onJsDialog(
                                        JsDialogRequest(
                                            message = message.orEmpty(),
                                            isConfirm = false,
                                            isPrompt = false,
                                            defaultValue = ""
                                        ) { _, _ -> runCatching { result.confirm() } }
                                    )
                                    return true
                                }

                                override fun onJsConfirm(
                                    view: WebView?,
                                    url: String?,
                                    message: String?,
                                    result: JsResult?
                                ): Boolean {
                                    if (result == null) return false
                                    onJsDialog(
                                        JsDialogRequest(
                                            message = message.orEmpty(),
                                            isConfirm = true,
                                            isPrompt = false,
                                            defaultValue = ""
                                        ) { ok, _ ->
                                            runCatching { if (ok) result.confirm() else result.cancel() }
                                        }
                                    )
                                    return true
                                }

                                override fun onJsPrompt(
                                    view: WebView?,
                                    url: String?,
                                    message: String?,
                                    defaultValue: String?,
                                    result: JsPromptResult?
                                ): Boolean {
                                    if (result == null) return false
                                    onJsDialog(
                                        JsDialogRequest(
                                            message = message.orEmpty(),
                                            isConfirm = false,
                                            isPrompt = true,
                                            defaultValue = defaultValue.orEmpty()
                                        ) { ok, text ->
                                            runCatching {
                                                if (ok) result.confirm(text) else result.cancel()
                                            }
                                        }
                                    )
                                    return true
                                }
                            }
                            // ksu 桥必须先于页面脚本就绪，所以在 loadUrl 之前挂上：
                            // 反过来的顺序页面首屏执行 ensureBridge() 时可能还看不到 window.ksu，
                            // 于是 WebUI 直接落进「浏览器预览 · 没有 Shell 通道」。
                            onWebViewCreated(this)
                            // 必须等 WebView 拿到真实宽高再加载首屏。
                            // 高度为 0 时加载，模块页面读到的 window.innerHeight 就是 0，
                            // 它按 0 高度算出来的布局会永久塌陷 —— 表现是首屏只剩顶上
                            // 一两张卡、下面整片空白，后面即使 WebView 有了尺寸也不会重算
                            // （模块把高度缓存进了变量，只认 DOMContentLoaded 那一次）。
                            // KernelSU 的 WebUIScreen 也是等 onLayoutChange 拿到非零尺寸才 loadUrl。
                            loadWhenSized(url)
                            canGoBack = canGoBack()
                            canGoForward = canGoForward()
                        }
                    },
                    update = { view ->
                        // 尺寸没就绪时不提前加载，否则同样会踩上面的塌陷
                        if (currentUrl != url && view.width > 0 && view.height > 0) {
                            view.loadUrl(url)
                            currentUrl = url
                        }
                    },
                    // 90j 修复：WebView 必须显式 destroy() 才会释放 Chromium native 内存
                    // （内核/渲染器数十 MB）；Compose 组合移除时 onRelease 触发，关闭
                    // 模块 WebUI 后不再把渲染器常驻进程（此前多开累积→SWAP 暴涨）
                    onRelease = { view -> (view as WebView).destroy() },
                    modifier = Modifier.fillMaxSize()
                )
                }
                PageProgressBar(progressState, Modifier.align(Alignment.TopCenter))
            }
      }
    }

    // JS 弹窗（alert / confirm / prompt）：不用 WebView 自带的系统对话框 ——
    // 那个是白底方角、标题还带「网址为“file://”的网页显示」，在深色模块页里像贴了张纸。
    // 这里换成 Material3 圆角对话框，颜色跟随当前深浅主题。
    val dialog = jsDialog
    if (dialog != null) {
        var input by remember(dialog) { mutableStateOf(dialog.defaultValue) }
        AlertDialog(
            onDismissRequest = { onJsDialogAnswer(false, input) },
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = {
                Text(
                    text = when {
                        dialog.isPrompt -> "输入"
                        dialog.isConfirm -> "确认"
                        else -> "提示"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column {
                    Text(
                        text = dialog.message,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState())
                    )
                    if (dialog.isPrompt) {
                        Spacer(Modifier.height(12.dp))
                        OutlinedTextField(
                            value = input,
                            onValueChange = { input = it },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { onJsDialogAnswer(true, input) }) { Text("确定") }
            },
            dismissButton = if (dialog.isConfirm || dialog.isPrompt) {
                { TextButton(onClick = { onJsDialogAnswer(false, input) }) { Text("取消") } }
            } else null
        )
    }
}
