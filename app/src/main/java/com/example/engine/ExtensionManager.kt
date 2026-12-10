package com.example.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.model.ContentScriptRule
import com.example.model.DnrQueryRedirectRule
import com.example.model.InstalledExtension
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

class ExtensionManager(private val context: Context) {

  companion object {
    const val VIRTUAL_ASSET_HOST = "ext-assets.local"
    const val VIRTUAL_ASSET_ORIGIN = "https://ext-assets.local"
    const val INLINE_SCRIPT_MAX_BYTES = 24 * 1024
    const val DEFAULT_CHUNK_SIZE = 262_144

    fun findZipOffset(bytes: ByteArray): Int {
      require(bytes.size >= 4) { "File too small to be a valid .zip or .crx extension" }
      if (isPkZipHeader(bytes, 0)) return 0

      // Chrome CRX2 / CRX3 header ("Cr24")
      if (
        bytes[0] == 0x43.toByte() &&
          bytes[1] == 0x72.toByte() &&
          bytes[2] == 0x32.toByte() &&
          bytes[3] == 0x34.toByte() &&
          bytes.size >= 16
      ) {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val version = bb.getInt(4)
        if (version == 3) {
          val headerSize = bb.getInt(8)
          val offset = 12 + headerSize
          if (offset in 12 until bytes.size - 4 && isPkZipHeader(bytes, offset)) return offset
        } else if (version == 2) {
          val pubKeyLen = bb.getInt(8)
          val sigLen = bb.getInt(12)
          val offset = 16 + pubKeyLen + sigLen
          if (offset in 16 until bytes.size - 4 && isPkZipHeader(bytes, offset)) return offset
        }
      }

      // Scan for PK\x03\x04 ZIP local file header signature
      val limit = minOf(bytes.size - 4, 262_144)
      for (i in 0..limit) {
        if (isPkZipHeader(bytes, i)) {
          return i
        }
      }
      error("Unsupported file format: expected .zip or .crx extension")
    }

    private fun isPkZipHeader(bytes: ByteArray, index: Int): Boolean {
      return index >= 0 &&
        index + 3 < bytes.size &&
        bytes[index] == 0x50.toByte() &&
        bytes[index + 1] == 0x4B.toByte() &&
        bytes[index + 2] == 0x03.toByte() &&
        bytes[index + 3] == 0x04.toByte()
    }

    fun matchGlobPattern(pattern: String, url: String): Boolean {
      val p = pattern.trim()
      if (p == "<all_urls>" || p == "*") return true
      val parsed = parseMatchPattern(p) ?: return false
      return parsed.matches(url)
    }

    private fun parseMatchPattern(pattern: String): Regex? {
      val schemeSep = pattern.indexOf("://")
      if (schemeSep <= 0) return null
      val scheme = pattern.substring(0, schemeSep)
      val rest = pattern.substring(schemeSep + 3)
      val slashIdx = rest.indexOf('/')
      val host = if (slashIdx >= 0) rest.substring(0, slashIdx) else rest
      val path = if (slashIdx >= 0) rest.substring(slashIdx) else "/*"

      val schemeRegex =
        when (scheme) {
          "*" -> "https?"
          "http" -> "http"
          "https" -> "https"
          else -> Regex.escape(scheme)
        }

      val hostRegex =
        when {
          host == "*" -> "[^/]+"
          host.startsWith("*.") -> "(?:[^/]+\\.)?${Regex.escape(host.removePrefix("*."))}"
          else -> Regex.escape(host)
        }

      val pathRegex =
        buildString {
          for (ch in path) {
            if (ch == '*') append(".*") else append(Regex.escape(ch.toString()))
          }
        }

      return Regex("^$schemeRegex://$hostRegex$pathRegex$", RegexOption.IGNORE_CASE)
    }
  }

  private data class PendingBgMessage(
    val slotIndex: Int,
    val reqId: String,
    val msgJson: String,
    val frameId: Int = 0,
    val frameUrl: String = "",
  )

  private data class PendingDispatch(
    val extId: String,
    val slotIndex: Int,
    val remaining: AtomicInteger,
    val resolved: AtomicBoolean = AtomicBoolean(false),
  )

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val mainHandler = Handler(Looper.getMainLooper())
  private val baseDir = File(context.filesDir, "extensions").apply { mkdirs() }
  private val registryFile = File(baseDir, "registry.json")
  private val storageLocks = ConcurrentHashMap<String, Any>()
  private val storageCaches = ConcurrentHashMap<String, ConcurrentHashMap<String, Any>>()
  private val runtimeKvGlobal = ConcurrentHashMap<String, ConcurrentHashMap<String, Any>>()
  private val runtimeKvTabScoped = ConcurrentHashMap<String, ConcurrentHashMap<String, Any>>()

  private data class TabFrameInfo(
    val frameId: Int,
    val url: String,
    val parentFrameId: Int,
  )

  private val bgContainer = FrameLayout(context)
  private val bgWebViews = ConcurrentHashMap<String, WebView>()
  private val bgReadyFlags = ConcurrentHashMap<String, Boolean>()
  private val offscreenWebViews = ConcurrentHashMap<String, WebView>()
  private val offscreenReadyFlags = ConcurrentHashMap<String, Boolean>()
  private val pendingBgMessages = ConcurrentHashMap<String, ConcurrentLinkedQueue<PendingBgMessage>>()
  private val pendingOffscreenMessages = ConcurrentHashMap<String, ConcurrentLinkedQueue<PendingBgMessage>>()
  private val pendingDispatches = ConcurrentHashMap<String, PendingDispatch>()
  private val resolvedRuntimeReplies = ConcurrentHashMap<String, String>()
  private val resolvedFetchReplies = ConcurrentHashMap<String, String>()
  private val tabFrames = ConcurrentHashMap<Int, ConcurrentHashMap<Int, TabFrameInfo>>()
  private val dynamicContentScripts = ConcurrentHashMap<String, MutableList<ContentScriptRule>>()
  private val dynamicDnrRules = ConcurrentHashMap<String, MutableList<Pair<Int, DnrQueryRedirectRule>>>()
  private val sessionDnrRules = ConcurrentHashMap<String, MutableList<Pair<Int, DnrQueryRedirectRule>>>()
  private var activePopupRef: WeakReference<Pair<String, WebView>>? = null

  private val _extensions = MutableStateFlow<List<InstalledExtension>>(emptyList())
  val extensions: StateFlow<List<InstalledExtension>> = _extensions.asStateFlow()

  private val revisionCounter = AtomicLong(1L)
  private val _revision = MutableStateFlow(1L)
  val revision: StateFlow<Long> = _revision.asStateFlow()

  @Volatile private var cachedDocStartRevision: Long = -1L
  @Volatile private var cachedDocStartScript: String = ""

  var onExtensionLog: ((slotIndex: Int, level: String, message: String) -> Unit)? = null
  var onStorageChanged: ((extId: String, changesJson: String) -> Unit)? = null
  var onTabUrlsProvider: (() -> List<String>)? = null
  var onActiveTabIndexProvider: (() -> Int)? = null
  var onCaptureTabProvider: ((slotIndex: Int, format: String, quality: Int, callback: (String?) -> Unit) -> Unit)? = null
  var onResolveTabRuntimeMessage: ((slotIndex: Int, extId: String, reqId: String, replyJson: String) -> Unit)? = null
  var onDispatchToTab: ((slotIndex: Int, extId: String, reqId: String, targetFrameId: Int, messageJson: String) -> Unit)? = null
  var onExecuteScriptInTab: ((slotIndex: Int, extId: String, allFrames: Boolean, targetFrameId: Int, jsCode: String) -> Unit)? = null
  var onEvaluateInMainFrame: ((slotIndex: Int, jsCode: String) -> Unit)? = null

  init {
    loadRegistry()
  }

  fun getBackgroundContainer(): FrameLayout = bgContainer

  fun registerActivePopup(extId: String?, webView: WebView?) {
    activePopupRef = if (extId != null && webView != null) WeakReference(extId to webView) else null
  }

  fun emitLog(slotIndex: Int, level: String, message: String) {
    onExtensionLog?.invoke(if (slotIndex in 0..3) slotIndex else 0, level, message)
  }

  private fun bumpRevision() {
    cachedDocStartRevision = -1L
    val next = revisionCounter.incrementAndGet()
    _revision.value = next
  }

  private fun getStorageLock(extId: String): Any =
    storageLocks.getOrPut(extId) { Any() }

  private fun storageFileFor(extId: String): File =
    File(File(baseDir, extId), "storage_local.json")

  private fun loadRegistry() {
    if (!registryFile.exists()) return
    runCatching {
      val arr = JSONArray(registryFile.readText(Charsets.UTF_8))
      val list = mutableListOf<InstalledExtension>()
      for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val dirPath = obj.optString("directoryPath")
        if (dirPath.isBlank() || !File(dirPath).exists()) continue
        val rootDir = File(dirPath)
        val manifestFile = findManifestFile(rootDir)
        val manifestText =
          obj.optString("manifestJson").takeIf { it.isNotBlank() }
            ?: manifestFile?.takeIf { it.exists() }?.readText(Charsets.UTF_8)
            ?: "{}"
        val dnrRules =
          if (obj.has("dnrRedirectRules")) {
            parseDnrRules(obj.optJSONArray("dnrRedirectRules"))
          } else {
            runCatching { parseDnrRulesFromManifest(rootDir, JSONObject(manifestText)) }
              .getOrDefault(emptyList())
          }
        list.add(
          InstalledExtension(
            id = obj.optString("id"),
            name = obj.optString("name", "Extension"),
            version = obj.optString("version", "1.0"),
            description = obj.optString("description", ""),
            enabled = obj.optBoolean("enabled", true),
            directoryPath = dirPath,
            popupPath = obj.optString("popupPath").takeIf { it.isNotBlank() },
            backgroundScripts = jsonToList(obj.optJSONArray("backgroundScripts")),
            contentScripts = parseRules(obj.optJSONArray("contentScripts")),
            iconPath = obj.optString("iconPath").takeIf { it.isNotBlank() },
            optionsPath = obj.optString("optionsPath").takeIf { it.isNotBlank() },
            fileCount = obj.optInt("fileCount", computeDirStats(rootDir).first),
            totalSizeBytes = obj.optLong("totalSizeBytes", computeDirStats(rootDir).second),
            backgroundModule = obj.optBoolean("backgroundModule", false),
            backgroundPage = obj.optString("backgroundPage").takeIf { it.isNotBlank() },
            dnrRedirectRules = dnrRules,
            manifestJson = manifestText,
          )
        )
      }
      _extensions.value = list
      bumpRevision()
    }
  }

  @Synchronized
  private fun saveRegistry(list: List<InstalledExtension>) {
    val arr = JSONArray()
    for (ext in list) {
      arr.put(
        JSONObject().apply {
          put("id", ext.id)
          put("name", ext.name)
          put("version", ext.version)
          put("description", ext.description)
          put("enabled", ext.enabled)
          put("directoryPath", ext.directoryPath)
          put("popupPath", ext.popupPath.orEmpty())
          put("iconPath", ext.iconPath.orEmpty())
          put("optionsPath", ext.optionsPath.orEmpty())
          put("fileCount", ext.fileCount)
          put("totalSizeBytes", ext.totalSizeBytes)
          put("backgroundModule", ext.backgroundModule)
          put("backgroundPage", ext.backgroundPage.orEmpty())
          put("backgroundScripts", JSONArray(ext.backgroundScripts))
          put("manifestJson", ext.manifestJson)
          val csArr = JSONArray()
          for (cs in ext.contentScripts) {
            csArr.put(
              JSONObject().apply {
                put("matches", JSONArray(cs.matches))
                put("excludeMatches", JSONArray(cs.excludeMatches))
                put("jsFiles", JSONArray(cs.jsFiles))
                put("cssFiles", JSONArray(cs.cssFiles))
                put("runAt", cs.runAt)
                put("allFrames", cs.allFrames)
                put("matchAboutBlank", cs.matchAboutBlank)
                put("includeGlobs", JSONArray(cs.includeGlobs))
                put("excludeGlobs", JSONArray(cs.excludeGlobs))
              }
            )
          }
          put("contentScripts", csArr)
          val dnrArr = JSONArray()
          for (dnr in ext.dnrRedirectRules) {
            dnrArr.put(
              JSONObject().apply {
                put("regexFilter", dnr.regexFilter)
                put("resourceTypes", JSONArray(dnr.resourceTypes))
                put("queryParams", JSONObject(dnr.queryParams))
              }
            )
          }
          put("dnrRedirectRules", dnrArr)
        }
      )
    }
    registryFile.writeText(arr.toString(), Charsets.UTF_8)
  }

  suspend fun installFromUri(uri: Uri): Result<InstalledExtension> =
    withContext(Dispatchers.IO) {
      runCatching {
        val rawBytes =
          context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: error("Unable to read selected extension file")
        installFromBytes(rawBytes).getOrThrow()
      }
    }

  fun installFromBytes(rawBytes: ByteArray): Result<InstalledExtension> = runCatching {
    val zipOffset = findZipOffset(rawBytes)
    val stagingDir = File(baseDir, "_staging_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }

    try {
      unzipSafely(rawBytes, zipOffset, stagingDir)

      val manifestFile = findManifestFile(stagingDir) ?: error("manifest.json not found in archive")
      val extractedRoot = manifestFile.parentFile ?: stagingDir
      val manifestText = manifestFile.readText(Charsets.UTF_8)
      val manifest = JSONObject(manifestText)

      val name = manifest.optString("name", "Custom Extension").ifBlank { "Custom Extension" }
      val version = manifest.optString("version", "1.0.0").ifBlank { "1.0.0" }
      val description = manifest.optString("description", "")
      val extId = deriveExtensionId(manifest, name)

      // Tear down old runner before replacing files on reinstall
      stopBackgroundRunner(extId)

      val targetDir = File(baseDir, extId)
      val existingStorageFile = File(targetDir, "storage_local.json")
      val preservedStorageBytes =
        if (existingStorageFile.exists() && existingStorageFile.isFile) {
          runCatching { existingStorageFile.readBytes() }.getOrNull()
        } else {
          null
        }

      if (targetDir.exists()) {
        targetDir.deleteRecursively()
      }
      targetDir.mkdirs()

      copyDirectoryContents(extractedRoot, targetDir)

      // Preserve existing storage_local.json on reinstall
      val targetStorageFile = File(targetDir, "storage_local.json")
      if (preservedStorageBytes != null) {
        targetStorageFile.writeBytes(preservedStorageBytes)
      }
      storageCaches.remove(extId)

      val popupPath =
        manifest.optJSONObject("action")?.optString("default_popup")?.takeIf { it.isNotBlank() }
          ?: manifest.optJSONObject("browser_action")?.optString("default_popup")?.takeIf { it.isNotBlank() }
          ?: manifest.optJSONObject("page_action")?.optString("default_popup")?.takeIf { it.isNotBlank() }

      val optionsPath =
        manifest.optJSONObject("options_ui")?.optString("page")?.takeIf { it.isNotBlank() }
          ?: manifest.optString("options_page").takeIf { it.isNotBlank() }

      val iconsObj = manifest.optJSONObject("icons")
      val iconPath =
        if (iconsObj != null) {
          iconsObj
            .keys()
            .asSequence()
            .mapNotNull { key ->
              val path = iconsObj.optString(key)
              if (path.isNotBlank()) (key.toIntOrNull() ?: 0) to path else null
            }
            .maxByOrNull { it.first }
            ?.second
        } else {
          null
        }

      val bgScripts = mutableListOf<String>()
      var bgModule = false
      var bgPage: String? = null
      var bgDefaults: JSONObject? = null
      val bgObj = manifest.optJSONObject("background")
      if (bgObj != null) {
        val sw = bgObj.optString("service_worker")
        if (sw.isNotBlank()) bgScripts.add(cleanRelativePath(sw))
        bgModule = bgObj.optString("type").equals("module", ignoreCase = true)
        bgPage = bgObj.optString("page").takeIf { it.isNotBlank() }?.let(::cleanRelativePath)
        bgDefaults = bgObj.optJSONObject("defaults")
        val scriptsArr = bgObj.optJSONArray("scripts")
        if (scriptsArr != null) {
          for (i in 0 until scriptsArr.length()) {
            val s = scriptsArr.optString(i)
            if (s.isNotBlank()) bgScripts.add(cleanRelativePath(s))
          }
        }
      } else {
        val bgPageStr = manifest.optString("background_page")
        if (bgPageStr.isNotBlank()) bgPage = cleanRelativePath(bgPageStr)
      }

      val rules = mutableListOf<ContentScriptRule>()
      val csArray = manifest.optJSONArray("content_scripts")
      if (csArray != null) {
        for (i in 0 until csArray.length()) {
          val cs = csArray.optJSONObject(i) ?: continue
          rules.add(
            ContentScriptRule(
              matches = jsonToList(cs.optJSONArray("matches")),
              excludeMatches = jsonToList(cs.optJSONArray("exclude_matches")),
              jsFiles = jsonToList(cs.optJSONArray("js")).map(::cleanRelativePath),
              cssFiles = jsonToList(cs.optJSONArray("css")).map(::cleanRelativePath),
              runAt = cs.optString("run_at", "document_idle"),
              allFrames = cs.optBoolean("all_frames", false),
              matchAboutBlank = cs.optBoolean("match_about_blank", false) || cs.optBoolean("match_origin_as_fallback", false),
              includeGlobs = jsonToList(cs.optJSONArray("include_globs")),
              excludeGlobs = jsonToList(cs.optJSONArray("exclude_globs")),
            )
          )
        }
      }

      val dnrRules = parseDnrRulesFromManifest(targetDir, manifest)
      val (fileCount, totalSizeBytes) = computeDirStats(targetDir)

      val existingEntry = _extensions.value.firstOrNull { it.id == extId }
      val installed =
        InstalledExtension(
          id = extId,
          name = name,
          version = version,
          description = description,
          enabled = existingEntry?.enabled ?: true,
          directoryPath = targetDir.absolutePath,
          popupPath = (popupPath ?: optionsPath)?.let(::cleanRelativePath),
          backgroundScripts = bgScripts,
          contentScripts = rules,
          iconPath = iconPath?.let(::cleanRelativePath),
          optionsPath = optionsPath?.let(::cleanRelativePath),
          fileCount = fileCount,
          totalSizeBytes = totalSizeBytes,
          backgroundModule = bgModule,
          backgroundPage = bgPage,
          dnrRedirectRules = dnrRules,
          manifestJson = manifestText,
        )

      val updated = _extensions.value.filterNot { it.id == extId } + installed
      _extensions.value = updated
      saveRegistry(updated)

      val seededFromDefaults = seedInitialStorageIfEmpty(installed, bgDefaults)
      mainHandler.post { runCatching { syncBackgroundRunners(fireInstallForExtId = if (seededFromDefaults) null else extId) } }

      bumpRevision()
      installed
    } finally {
      stagingDir.deleteRecursively()
    }
  }

  private fun seedInitialStorageIfEmpty(ext: InstalledExtension, bgDefaults: JSONObject?): Boolean {
    val existing = loadStorageMap(ext.id)
    if (existing.isNotEmpty()) return false

    if (bgDefaults != null && bgDefaults.length() > 0) {
      storageSet(ext.id, bgDefaults.toString())
      emitLog(0, "INFO", "[Ext:${ext.name}] Seeded initial storage from manifest defaults")
      return true
    }
    return false
  }

  @SuppressLint("SetJavaScriptEnabled")
  fun syncBackgroundRunners(fireInstallForExtId: String? = null) {
    val active =
      _extensions.value.filter {
        it.enabled && (it.backgroundScripts.isNotEmpty() || !it.backgroundPage.isNullOrBlank())
      }
    val activeIds = active.map { it.id }.toSet()

    for (existingId in bgWebViews.keys.toList()) {
      if (existingId !in activeIds) {
        stopBackgroundRunner(existingId)
      }
    }

    for (ext in active) {
      if (bgWebViews.containsKey(ext.id)) {
        if (fireInstallForExtId == ext.id) {
          bgWebViews[ext.id]?.let { wv ->
            wv.post { wv.evaluateJavascript("window.__atFireOnInstalled && window.__atFireOnInstalled('install');", null) }
          }
        }
        continue
      }
      runCatching {
        bgReadyFlags[ext.id] = false
        val wv = createWorkerContextWebView(ext, markBgReadyOnFinish = true, fireInstallOnLoad = (fireInstallForExtId == ext.id))
        bgWebViews[ext.id] = wv
        bgContainer.addView(wv, FrameLayout.LayoutParams(1, 1))

        val entryPath =
          if (!ext.backgroundPage.isNullOrBlank()) cleanRelativePath(ext.backgroundPage)
          else "_bg_runtime.html"
        wv.loadUrl("$VIRTUAL_ASSET_ORIGIN/${ext.id}/$entryPath")
        emitLog(0, "INFO", "[Ext:${ext.name}] Background runtime started")
      }
    }
  }

  private fun stopBackgroundRunner(extId: String) {
    bgReadyFlags.remove(extId)
    pendingBgMessages.remove(extId)
    bgWebViews.remove(extId)?.let { wv ->
      mainHandler.post {
        bgContainer.removeView(wv)
        runCatching {
          wv.stopLoading()
          wv.destroy()
        }
      }
    }
    closeOffscreenWebView(extId)
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun createWorkerContextWebView(
    ext: InstalledExtension,
    markBgReadyOnFinish: Boolean = false,
    markOffscreenReadyOnFinish: Boolean = false,
    fireInstallOnLoad: Boolean = false,
  ): WebView {
    val shimScript = buildExtensionRuntimeShimJs(ext, isBackground = true)
    return WebView(context).apply {
      setBackgroundColor(0x00000000)
      if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
        runCatching {
          val workerProfile = ProfileStore.getInstance().getOrCreateProfile("meta_workers")
          WebViewCompat.setProfile(this, workerProfile.name)
        }
      }
      settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        databaseEnabled = true
        allowFileAccess = true
        allowContentAccess = true
        cacheMode = WebSettings.LOAD_NO_CACHE
        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        javaScriptCanOpenWindowsAutomatically = true
        mediaPlaybackRequiresUserGesture = false
        val baseUa = userAgentString ?: ""
        userAgentString = baseUa.replace("; wv)", ")").replace(" wv", "")
      }
      runCatching {
        val cm =
          if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            ProfileStore.getInstance().getOrCreateProfile("meta_workers").cookieManager
          } else {
            CookieManager.getInstance()
          }
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(this, true)
      }
      addJavascriptInterface(ExtensionJsBridge(-1, this@ExtensionManager), "__AT_EXT_BRIDGE__")

      if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
        runCatching {
          WebViewCompat.addDocumentStartJavaScript(this, shimScript, setOf("*"))
        }
      }

      webChromeClient =
        object : WebChromeClient() {
          override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
            if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
              emitLog(
                0,
                "ERROR",
                "[Ext:${ext.name}] ${consoleMessage.message()} (line ${consoleMessage.lineNumber()})",
              )
            }
            return super.onConsoleMessage(consoleMessage)
          }
        }

      webViewClient =
        object : WebViewClient() {
          override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
          ): WebResourceResponse? = interceptRequest(request)

          override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
              view.evaluateJavascript(shimScript, null)
            }
          }

          override fun onPageFinished(view: WebView, url: String?) {
            super.onPageFinished(view, url)
            view.postDelayed(
              {
                if (markBgReadyOnFinish) {
                  val storageEmpty = loadStorageMap(ext.id).isEmpty()
                  if (fireInstallOnLoad || storageEmpty) {
                    view.evaluateJavascript(
                      "window.__atFireOnInstalled && window.__atFireOnInstalled('install');",
                      null,
                    )
                  } else {
                    view.evaluateJavascript(
                      "window.__atFireOnStartup && window.__atFireOnStartup();",
                      null,
                    )
                  }
                  if (bgWebViews[ext.id] === view && bgReadyFlags[ext.id] != true) {
                    bgReadyFlags[ext.id] = true
                    flushPendingBgMessages(ext.id)
                    emitLog(0, "INFO", "[Ext:${ext.name}] Background ready")
                  }
                }
                if (markOffscreenReadyOnFinish && offscreenWebViews[ext.id] === view) {
                  offscreenReadyFlags[ext.id] = true
                  flushPendingOffscreenMessages(ext.id)
                }
              },
              140L,
            )
          }

          override fun onRenderProcessGone(
            view: WebView,
            detail: android.webkit.RenderProcessGoneDetail,
          ): Boolean {
            emitLog(0, "WARN", "[Ext:${ext.name}] Background worker renderer restarted (didCrash=${detail.didCrash()})")
            mainHandler.post {
              if (bgWebViews[ext.id] === view) {
                bgWebViews.remove(ext.id)
                bgReadyFlags[ext.id] = false
                bgContainer.removeView(view)
                runCatching { view.destroy() }
                syncBackgroundRunners()
              } else if (offscreenWebViews[ext.id] === view) {
                offscreenWebViews.remove(ext.id)
                offscreenReadyFlags.remove(ext.id)
                bgContainer.removeView(view)
                runCatching { view.destroy() }
              }
            }
            return true
          }
        }
    }
  }

  fun openOffscreenWebView(extId: String, relUrl: String) {
    val ext = _extensions.value.firstOrNull { it.id == extId } ?: return
    mainHandler.post {
      closeOffscreenWebView(extId)
      runCatching {
        offscreenReadyFlags[extId] = false
        val cleanRel = cleanRelativePath(Uri.decode(relUrl.substringAfter("$VIRTUAL_ASSET_HOST/$extId/", relUrl)))
        val offWv = createWorkerContextWebView(ext, markOffscreenReadyOnFinish = true)
        offscreenWebViews[extId] = offWv
        bgContainer.addView(offWv, FrameLayout.LayoutParams(1, 1))
        offWv.loadUrl("$VIRTUAL_ASSET_ORIGIN/$extId/$cleanRel")
        emitLog(0, "INFO", "[Ext:${ext.name}] Offscreen document loaded ($cleanRel)")
      }
    }
  }

  fun closeOffscreenWebView(extId: String) {
    offscreenReadyFlags.remove(extId)
    pendingOffscreenMessages.remove(extId)
    offscreenWebViews.remove(extId)?.let { wv ->
      mainHandler.post {
        bgContainer.removeView(wv)
        runCatching {
          wv.stopLoading()
          wv.destroy()
        }
      }
    }
  }

  fun hasOffscreenWebView(extId: String): Boolean = offscreenWebViews.containsKey(extId)

  private fun flushPendingBgMessages(extId: String) {
    val queue = pendingBgMessages[extId] ?: return
    while (true) {
      val item = queue.poll() ?: break
      dispatchRuntimeMessageToBackground(extId, item.slotIndex, item.reqId, item.msgJson, item.frameId, item.frameUrl)
    }
  }

  private fun flushPendingOffscreenMessages(extId: String) {
    val queue = pendingOffscreenMessages[extId] ?: return
    val offWv = offscreenWebViews[extId] ?: return
    while (true) {
      val item = queue.poll() ?: break
      val activeIdx = (onActiveTabIndexProvider?.invoke() ?: 0).coerceIn(0, 3)
      val topUrl = (onTabUrlsProvider?.invoke()?.getOrNull(item.slotIndex.coerceIn(0, 3))) ?: "about:blank"
      val callJs =
        "window.__atDispatchBgMessage && window.__atDispatchBgMessage(${JSONObject.quote(item.reqId)}, ${item.slotIndex}, ${JSONObject.quote(item.msgJson)}, ${item.frameId}, ${JSONObject.quote(item.frameUrl)}, ${JSONObject.quote(topUrl)}, $activeIdx);"
      offWv.post { offWv.evaluateJavascript(callJs, null) }
    }
  }

  fun dispatchRuntimeMessageToBackground(
    extId: String,
    slotIndex: Int,
    reqId: String,
    messageJson: String,
    frameId: Int = 0,
    frameUrl: String = "",
  ) {
    val bgWv = bgWebViews[extId]
    val offWv = offscreenWebViews[extId]
    val isBgReady = bgWv != null && bgReadyFlags[extId] == true
    val isOffReady = offWv != null && offscreenReadyFlags[extId] == true
    val hasBgSpec =
      _extensions.value.any {
        it.id == extId && it.enabled && (it.backgroundScripts.isNotEmpty() || !it.backgroundPage.isNullOrBlank())
      }
    if (!isBgReady && !isOffReady && (bgWv != null || hasBgSpec)) {
      pendingBgMessages.getOrPut(extId) { ConcurrentLinkedQueue() }
        .add(PendingBgMessage(slotIndex, reqId, messageJson, frameId, frameUrl))
      if (bgWv == null) {
        mainHandler.post { syncBackgroundRunners() }
      }
      return
    }
    val targets = mutableListOf<WebView>()
    if (bgWv != null && isBgReady) targets.add(bgWv)
    var queuedOffscreen = false
    if (offWv != null) {
      if (isOffReady) {
        targets.add(offWv)
      } else {
        queuedOffscreen = true
        pendingOffscreenMessages.getOrPut(extId) { ConcurrentLinkedQueue() }
          .add(PendingBgMessage(slotIndex, reqId, messageJson, frameId, frameUrl))
      }
    }
    val totalExpected = targets.size + if (queuedOffscreen) 1 else 0
    if (totalExpected == 0) {
      resolveRuntimeReply(extId, slotIndex, reqId, "null")
      return
    }
    val activeIdx = (onActiveTabIndexProvider?.invoke() ?: 0).coerceIn(0, 3)
    val effectiveSlot = if (slotIndex in 0..3) slotIndex else activeIdx
    val topUrl = (onTabUrlsProvider?.invoke()?.getOrNull(effectiveSlot)) ?: "about:blank"
    pendingDispatches[reqId] = PendingDispatch(extId, slotIndex, AtomicInteger(totalExpected))
    val callJs =
      "window.__atDispatchBgMessage && window.__atDispatchBgMessage(${JSONObject.quote(reqId)}, $slotIndex, ${JSONObject.quote(messageJson)}, $frameId, ${JSONObject.quote(frameUrl)}, ${JSONObject.quote(topUrl)}, $activeIdx);"
    for (target in targets) {
      target.post { target.evaluateJavascript(callJs, null) }
    }
  }

  fun notifyTabLifecycle(slotIndex: Int, status: String, url: String) {
    if (slotIndex !in 0..3 || !url.startsWith("http")) return
    val tabId = 1000 + slotIndex
    val activeIdx = (onActiveTabIndexProvider?.invoke() ?: 0).coerceIn(0, 3)
    val js =
      "window.__atNotifyTabEvent && window.__atNotifyTabEvent($tabId, $slotIndex, ${JSONObject.quote(status)}, ${JSONObject.quote(url)}, ${slotIndex == activeIdx});"
    for (wv in bgWebViews.values) {
      wv.post { wv.evaluateJavascript(js, null) }
    }
  }

  fun onBackgroundRuntimeReply(extId: String, targetTabIndex: Int, reqId: String, replyJson: String) {
    val dispatch = pendingDispatches[reqId]
    if (dispatch == null) {
      if (replyJson != "__NO_HANDLER__") {
        resolveRuntimeReply(extId, targetTabIndex, reqId, replyJson)
      }
      return
    }
    if (replyJson == "__NO_HANDLER__") {
      if (dispatch.remaining.decrementAndGet() <= 0 && dispatch.resolved.compareAndSet(false, true)) {
        pendingDispatches.remove(reqId)
        resolveRuntimeReply(extId, targetTabIndex, reqId, "null")
      }
    } else if (dispatch.resolved.compareAndSet(false, true)) {
      pendingDispatches.remove(reqId)
      resolveRuntimeReply(extId, targetTabIndex, reqId, replyJson)
    }
  }

  private fun resolveRuntimeReply(extId: String, slotIndex: Int, reqId: String, replyJson: String) {
    if (resolvedRuntimeReplies.size > 500) {
      val it = resolvedRuntimeReplies.keys.iterator()
      var evicted = 0
      while (it.hasNext() && evicted < 150) {
        it.next()
        it.remove()
        evicted++
      }
    }
    resolvedRuntimeReplies[reqId] = replyJson
    if (slotIndex in 0..3) {
      onResolveTabRuntimeMessage?.invoke(slotIndex, extId, reqId, replyJson)
    } else {
      val js =
        "window.__atResolveRuntimeReply && window.__atResolveRuntimeReply(${JSONObject.quote(extId)}, ${JSONObject.quote(reqId)}, ${JSONObject.quote(replyJson)});"
      activePopupRef?.get()?.let { (pExtId, pwv) ->
        if (pExtId == extId) pwv.post { pwv.evaluateJavascript(js, null) }
      }
      bgWebViews[extId]?.let { wv -> wv.post { wv.evaluateJavascript(js, null) } }
      offscreenWebViews[extId]?.let { wv -> wv.post { wv.evaluateJavascript(js, null) } }
    }
  }

  fun takeRuntimeReply(reqId: String): String? = resolvedRuntimeReplies.remove(reqId)

  fun dispatchMessageToTab(
    extId: String,
    targetTabIndex: Int,
    reqId: String,
    messageJson: String,
    targetFrameId: Int = -1,
  ) {
    val activeIdx = (onActiveTabIndexProvider?.invoke() ?: 0).coerceIn(0, 3)
    val slot = if (targetTabIndex in 0..3) targetTabIndex else activeIdx
    onDispatchToTab?.invoke(slot, extId, reqId, targetFrameId, messageJson)
  }

  fun queryTabsJson(): String {
    val urls = onTabUrlsProvider?.invoke() ?: List(4) { "about:blank" }
    val activeIdx = (onActiveTabIndexProvider?.invoke() ?: 0).coerceIn(0, (urls.size - 1).coerceAtLeast(0))
    val arr = JSONArray()
    for (i in urls.indices) {
      val u = urls[i]
      arr.put(
        JSONObject().apply {
          put("id", 1000 + i)
          put("windowId", 1)
          put("index", i)
          put("active", i == activeIdx)
          put("highlighted", i == activeIdx)
          put("status", "complete")
          put("url", u)
        }
      )
    }
    return arr.toString()
  }

  fun captureVisibleTabAsync(extId: String, reqId: String, tabId: Int, format: String, quality: Int) {
    val activeIdx = (onActiveTabIndexProvider?.invoke() ?: 0).coerceIn(0, 3)
    val slot = if (tabId >= 1000) (tabId - 1000) % 4 else activeIdx
    val provider = onCaptureTabProvider
    if (provider == null) {
      resolveRuntimeReply(extId, -1, reqId, "null")
      return
    }
    provider.invoke(slot, format, quality) { dataUrl ->
      val reply = if (dataUrl.isNullOrBlank()) "null" else JSONObject.quote(dataUrl)
      resolveRuntimeReply(extId, -1, reqId, reply)
    }
  }

  fun getContextsJson(extId: String, filterJson: String): String {
    val filter = runCatching { JSONObject(filterJson) }.getOrNull()
    val wantedTypes =
      filter?.optJSONArray("contextTypes")?.let { arr ->
        (0 until arr.length()).map { arr.optString(it).uppercase(Locale.US) }.toSet()
      } ?: emptySet()
    val arr = JSONArray()
    if (bgWebViews.containsKey(extId) && (wantedTypes.isEmpty() || "BACKGROUND" in wantedTypes)) {
      arr.put(
        JSONObject().apply {
          put("contextType", "BACKGROUND")
          put("contextId", "bg_$extId")
          put("documentUrl", "$VIRTUAL_ASSET_ORIGIN/$extId/_bg_runtime.html")
          put("documentOrigin", VIRTUAL_ASSET_ORIGIN)
        }
      )
    }
    if (offscreenWebViews.containsKey(extId) && (wantedTypes.isEmpty() || "OFFSCREEN_DOCUMENT" in wantedTypes)) {
      arr.put(
        JSONObject().apply {
          put("contextType", "OFFSCREEN_DOCUMENT")
          put("contextId", "offscreen_$extId")
          put("documentUrl", offscreenWebViews[extId]?.url ?: "$VIRTUAL_ASSET_ORIGIN/$extId/offscreen.html")
          put("documentOrigin", VIRTUAL_ASSET_ORIGIN)
        }
      )
    }
    if (activePopupRef?.get()?.first == extId && (wantedTypes.isEmpty() || "POPUP" in wantedTypes)) {
      arr.put(
        JSONObject().apply {
          put("contextType", "POPUP")
          put("contextId", "popup_$extId")
          put("documentUrl", activePopupRef?.get()?.second?.url ?: "$VIRTUAL_ASSET_ORIGIN/$extId/popup.html")
          put("documentOrigin", VIRTUAL_ASSET_ORIGIN)
        }
      )
    }
    return arr.toString()
  }

  fun executeNativeFetchAsync(
    extId: String,
    reqId: String,
    url: String,
    method: String,
    headersJson: String,
    body: String,
    bodyIsBase64: Boolean = false,
  ) {
    scope.launch {
      val resultJson =
        try {
          val hMap = mutableMapOf<String, String>()
          val obj = runCatching { JSONObject(headersJson) }.getOrNull()
          if (obj != null) {
            val it = obj.keys()
            while (it.hasNext()) {
              val k = it.next()
              hMap[k] = obj.optString(k)
            }
          }
          val resp = NativeHttpClient.execute(url, method, hMap, body, bodyIsBase64 = bodyIsBase64)
          val b64 = Base64.encodeToString(resp.bodyBytes, Base64.NO_WRAP)
          JSONObject()
            .apply {
              put("status", resp.status)
              put("statusText", resp.statusText)
              put("bodyText", resp.bodyText)
              put("bodyBase64", b64)
              put("contentType", resp.headers["content-type"] ?: "application/octet-stream")
              put("headers", JSONObject(resp.headers))
            }
            .toString()
        } catch (t: Throwable) {
          JSONObject().apply { put("error", t.message ?: "Fetch failed") }.toString()
        }

      if (resolvedFetchReplies.size > 300) {
        resolvedFetchReplies.clear()
      }
      resolvedFetchReplies[reqId] = resultJson
      val evalJs =
        "window.__atResolveNativeFetch && window.__atResolveNativeFetch(${JSONObject.quote(reqId)}, ${JSONObject.quote(resultJson)});"
      bgWebViews[extId]?.let { wv -> wv.post { wv.evaluateJavascript(evalJs, null) } }
      offscreenWebViews[extId]?.let { wv -> wv.post { wv.evaluateJavascript(evalJs, null) } }
      activePopupRef?.get()?.let { (pExtId, pwv) ->
        if (pExtId == extId) pwv.post { pwv.evaluateJavascript(evalJs, null) }
      }
    }
  }

  fun takeFetchReply(reqId: String): String? = resolvedFetchReplies.remove(reqId)

  fun evalAssetInMainFrame(slotIndex: Int, extId: String, relPath: String) {
    evalRuleInMainFrame(slotIndex, extId, JSONArray().put(relPath).toString())
  }

  fun evalRuleInMainFrame(slotIndex: Int, extId: String, filesJson: String) {
    if (slotIndex !in 0..3) return
    val ext = _extensions.value.firstOrNull { it.id == extId && it.enabled } ?: return
    val filesArr = runCatching { JSONArray(filesJson) }.getOrNull() ?: return
    val combined = StringBuilder()
    for (i in 0 until filesArr.length()) {
      val rel = filesArr.optString(i)
      val code = readTextAsset(extId, rel) ?: continue
      combined.append(sanitizeJsLineSeparators(code)).append("\n;\n")
    }
    if (combined.isEmpty()) return
    val manifestObj = runCatching { JSONObject(ext.manifestJson) }.getOrNull()
      ?: JSONObject().put("name", ext.name).put("version", ext.version)
    val i18nMap = loadI18nMessages(ext)
    val wrapped =
      """
      (function(){
        try {
          var __c = window.__atBuildChromeShim ? window.__atBuildChromeShim(${JSONObject.quote(extId)}, ${sanitizeJsLineSeparators(manifestObj.toString())}, ${sanitizeJsLineSeparators(i18nMap.toString())}, false) : (window.chrome || {});
          var __w = window.__atScopedWorker || window.Worker;
          var __f = window.__atScopedFetch || window.fetch;
          (function(chrome, browser, Worker, fetch){
            $combined
          })(__c, __c, __w, __f);
        } catch(e) {
          try { window.__AT_EXT_BRIDGE__ && window.__AT_EXT_BRIDGE__.logEvent(${JSONObject.quote(extId)}, 'ERROR', 'MainFrameEval error: ' + (e && e.message || e)); } catch(_){}
        }
      })();
      """.trimIndent()
    onEvaluateInMainFrame?.invoke(slotIndex, wrapped)
  }

  fun manageDynamicContentScripts(extId: String, action: String, payloadJson: String): String {
    val list = dynamicContentScripts.getOrPut(extId) { mutableListOf() }
    synchronized(list) {
      when (action.lowercase(Locale.US)) {
        "register", "update" -> {
          val arr = runCatching { JSONArray(payloadJson) }.getOrNull() ?: return "[]"
          for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val dId = obj.optString("id").ifBlank { "dyn_${i}_${System.currentTimeMillis()}" }
            list.removeAll { it.dynamicId == dId }
            list.add(
              ContentScriptRule(
                matches = jsonToList(obj.optJSONArray("matches")),
                excludeMatches = jsonToList(obj.optJSONArray("excludeMatches")),
                jsFiles = jsonToList(obj.optJSONArray("js")).map(::cleanRelativePath),
                cssFiles = jsonToList(obj.optJSONArray("css")).map(::cleanRelativePath),
                runAt = obj.optString("runAt", "document_idle"),
                allFrames = obj.optBoolean("allFrames", false),
                matchAboutBlank = obj.optBoolean("matchOriginAsFallback", false),
                dynamicId = dId,
              )
            )
          }
          bumpRevision()
          return "[]"
        }
        "unregister" -> {
          val obj = runCatching { JSONObject(payloadJson) }.getOrNull()
          val ids = jsonToList(obj?.optJSONArray("ids")).toSet()
          if (ids.isEmpty()) list.clear() else list.removeAll { it.dynamicId in ids }
          bumpRevision()
          return "[]"
        }
        "get" -> {
          val arr = JSONArray()
          for (rule in list) {
            arr.put(
              JSONObject().apply {
                put("id", rule.dynamicId.orEmpty())
                put("matches", JSONArray(rule.matches))
                put("excludeMatches", JSONArray(rule.excludeMatches))
                put("js", JSONArray(rule.jsFiles))
                put("css", JSONArray(rule.cssFiles))
                put("runAt", rule.runAt)
                put("allFrames", rule.allFrames)
              }
            )
          }
          return arr.toString()
        }
        else -> return "[]"
      }
    }
  }

  fun manageDnrRules(extId: String, scopeType: String, action: String, payloadJson: String): String {
    val store = if (scopeType == "session") sessionDnrRules else dynamicDnrRules
    val list = store.getOrPut(extId) { mutableListOf() }
    synchronized(list) {
      when (action.lowercase(Locale.US)) {
        "update" -> {
          val obj = runCatching { JSONObject(payloadJson) }.getOrNull() ?: return "[]"
          val removeIds = jsonToList(obj.optJSONArray("removeRuleIds")).mapNotNull { it.toIntOrNull() }.toSet()
          val removeArr = obj.optJSONArray("removeRuleIds")
          val removeIntSet = mutableSetOf<Int>()
          removeIntSet.addAll(removeIds)
          if (removeArr != null) {
            for (i in 0 until removeArr.length()) removeIntSet.add(removeArr.optInt(i))
          }
          if (removeIntSet.isNotEmpty()) {
            list.removeAll { it.first in removeIntSet }
          }
          val addArr = obj.optJSONArray("addRules")
          if (addArr != null) {
            for (i in 0 until addArr.length()) {
              val rule = addArr.optJSONObject(i) ?: continue
              val id = rule.optInt("id", i + 1)
              val act = rule.optJSONObject("action") ?: continue
              if (!act.optString("type").equals("redirect", ignoreCase = true)) continue
              val paramsArr =
                act.optJSONObject("redirect")
                  ?.optJSONObject("transform")
                  ?.optJSONObject("queryTransform")
                  ?.optJSONArray("addOrReplaceParams")
                  ?: continue
              val qp = LinkedHashMap<String, String>()
              for (k in 0 until paramsArr.length()) {
                val pObj = paramsArr.optJSONObject(k) ?: continue
                val pKey = pObj.optString("key")
                val pVal = pObj.optString("value")
                if (pKey.isNotBlank()) qp[pKey] = pVal
              }
              if (qp.isEmpty()) continue
              val cond = rule.optJSONObject("condition") ?: continue
              val rx =
                cond.optString("regexFilter").ifBlank {
                  val uf = cond.optString("urlFilter")
                  if (uf.isNotBlank()) convertDnrUrlFilterToRegex(uf) else ""
                }
              if (rx.isBlank()) continue
              val rTypes = jsonToList(cond.optJSONArray("resourceTypes"))
              list.removeAll { it.first == id }
              list.add(id to DnrQueryRedirectRule(rx, rTypes, qp))
            }
          }
          bumpRevision()
          return "[]"
        }
        "get" -> {
          val arr = JSONArray()
          for ((id, rule) in list) {
            arr.put(
              JSONObject().apply {
                put("id", id)
                put("condition", JSONObject().put("regexFilter", rule.regexFilter))
              }
            )
          }
          return arr.toString()
        }
        else -> return "[]"
      }
    }
  }

  fun clearTabFrames(slotIndex: Int) {
    if (slotIndex in 0..3) {
      tabFrames.remove(slotIndex)
      runtimeKvTabScoped.keys.filter { it.endsWith(":$slotIndex") }.forEach {
        runtimeKvTabScoped.remove(it)
      }
    }
  }

  fun registerTabFrame(slotIndex: Int, frameId: Int, frameUrl: String, parentFrameId: Int) {
    if (slotIndex !in 0..3 || !frameUrl.startsWith("http")) return
    val map = tabFrames.getOrPut(slotIndex) { ConcurrentHashMap() }
    if (map.size > 64) map.clear()
    map[frameId] = TabFrameInfo(frameId, frameUrl, parentFrameId)
  }

  fun getTabFramesJson(tabId: Int): String {
    val activeIdx = (onActiveTabIndexProvider?.invoke() ?: 0).coerceIn(0, 3)
    val slot = if (tabId >= 1000) (tabId - 1000) % 4 else activeIdx
    val framesMap = tabFrames[slot]
    val arr = JSONArray()
    if (framesMap == null || !framesMap.containsKey(0)) {
      val topUrl = (onTabUrlsProvider?.invoke()?.getOrNull(slot)) ?: "about:blank"
      arr.put(
        JSONObject().apply {
          put("frameId", 0)
          put("parentFrameId", -1)
          put("url", topUrl)
          put("errorOccurred", false)
        }
      )
    }
    framesMap?.values?.sortedBy { it.frameId }?.forEach { info ->
      arr.put(
        JSONObject().apply {
          put("frameId", info.frameId)
          put("parentFrameId", info.parentFrameId)
          put("url", info.url)
          put("errorOccurred", false)
        }
      )
    }
    return arr.toString()
  }

  fun insertCssInTab(
    extId: String,
    targetTabId: Int,
    allFrames: Boolean,
    frameIdsJson: String,
    cssText: String,
    filesJson: String,
  ) {
    val activeIdx = (onActiveTabIndexProvider?.invoke() ?: 0).coerceIn(0, 3)
    val slot = if (targetTabId >= 1000) (targetTabId - 1000) % 4 else activeIdx
    val ext = _extensions.value.firstOrNull { it.id == extId && it.enabled } ?: return
    val cssBuilder = StringBuilder()
    if (cssText.isNotBlank()) cssBuilder.append(cssText).append("\n")
    val filesArr = runCatching { JSONArray(filesJson) }.getOrNull()
    if (filesArr != null) {
      for (i in 0 until filesArr.length()) {
        val txt = readTextAsset(ext.id, filesArr.optString(i)) ?: continue
        cssBuilder.append(txt).append("\n")
      }
    }
    if (cssBuilder.isBlank()) return
    val frameIds = mutableListOf<Int>()
    runCatching {
      val arr = JSONArray(frameIdsJson)
      for (i in 0 until arr.length()) frameIds.add(arr.optInt(i, -1))
    }
    val targetSpecificNonTopFrame = frameIds.firstOrNull { it > 0 } ?: -1
    val runAllFrames = allFrames || targetSpecificNonTopFrame > 0
    val js =
      """
      (function(){
        try {
          var host = document.head || document.body;
          if (!host) return;
          var st = document.createElement('style');
          st.textContent = ${JSONObject.quote(sanitizeJsLineSeparators(cssBuilder.toString()))};
          host.appendChild(st);
        } catch(_){}
      })();
      """.trimIndent()
    onExecuteScriptInTab?.invoke(slot, extId, runAllFrames, targetSpecificNonTopFrame, js)
      ?: onEvaluateInMainFrame?.invoke(slot, js)
  }

  fun executeScriptingInTab(
    extId: String,
    reqId: String,
    targetTabId: Int,
    allFrames: Boolean,
    frameIdsJson: String,
    funcStr: String,
    argsJson: String,
    filesJson: String,
  ) {
    val activeIdx = (onActiveTabIndexProvider?.invoke() ?: 0).coerceIn(0, 3)
    val slot = if (targetTabId >= 1000) (targetTabId - 1000) % 4 else activeIdx
    val ext = _extensions.value.firstOrNull { it.id == extId && it.enabled }
    if (ext == null) {
      resolveRuntimeReply(extId, -1, reqId, "[]")
      return
    }
    val frameIds = mutableListOf<Int>()
    runCatching {
      val arr = JSONArray(frameIdsJson)
      for (i in 0 until arr.length()) {
        frameIds.add(arr.optInt(i, -1))
      }
    }
    val targetSpecificNonTopFrame = frameIds.firstOrNull { it > 0 } ?: -1
    val runAllFrames = allFrames || targetSpecificNonTopFrame > 0
    val replyFrameFilter = if (targetSpecificNonTopFrame > 0) targetSpecificNonTopFrame else 0

    val manifestObj = runCatching { JSONObject(ext.manifestJson) }.getOrNull()
      ?: JSONObject().put("name", ext.name).put("version", ext.version)
    val i18nMap = loadI18nMessages(ext)
    val filesArr = runCatching { JSONArray(filesJson) }.getOrNull()
    val codeToRun = StringBuilder()
    if (filesArr != null && filesArr.length() > 0) {
      for (i in 0 until filesArr.length()) {
        val fPath = filesArr.optString(i)
        val txt = readTextAsset(extId, fPath) ?: continue
        codeToRun.append(sanitizeJsLineSeparators(txt)).append("\n;\n")
      }
    }
    val reqIdQuoted = JSONObject.quote(reqId)
    val extIdQuoted = JSONObject.quote(extId)
    val js =
      if (codeToRun.isNotEmpty()) {
        """
        (function(){
          var __fid = Number(window.__atFrameId || 0);
          var __sendReply = function(val) {
            try {
              var B = window.__AT_EXT_BRIDGE__;
              if (B && B.replyRuntimeMessage && (__fid === $replyFrameFilter)) {
                B.replyRuntimeMessage($extIdQuoted, -1, $reqIdQuoted, JSON.stringify([{ frameId: __fid, result: val === undefined ? null : val }]));
              }
            } catch(_){}
          };
          try {
            var __c = window.__atBuildChromeShim ? window.__atBuildChromeShim($extIdQuoted, ${sanitizeJsLineSeparators(manifestObj.toString())}, ${sanitizeJsLineSeparators(i18nMap.toString())}, false) : (window.chrome || {});
            var __w = window.__atScopedWorker || window.Worker;
            var __f = window.__atScopedFetch || window.fetch;
            (function(chrome, browser, Worker, fetch){
              $codeToRun
            })(__c, __c, __w, __f);
            __sendReply(null);
          } catch(e) {
            try { window.__AT_EXT_BRIDGE__ && window.__AT_EXT_BRIDGE__.logEvent($extIdQuoted, 'ERROR', 'Scripting exec error: ' + (e && e.message || e)); } catch(_){}
            __sendReply(null);
          }
        })();
        """.trimIndent()
      } else if (funcStr.isNotBlank()) {
        """
        (function(){
          var __fid = Number(window.__atFrameId || 0);
          var __sendReply = function(val) {
            try {
              var B = window.__AT_EXT_BRIDGE__;
              if (B && B.replyRuntimeMessage && (__fid === $replyFrameFilter)) {
                B.replyRuntimeMessage($extIdQuoted, -1, $reqIdQuoted, JSON.stringify([{ frameId: __fid, result: val === undefined ? null : val }]));
              }
            } catch(_){}
          };
          try {
            var __c = window.__atBuildChromeShim ? window.__atBuildChromeShim($extIdQuoted, ${sanitizeJsLineSeparators(manifestObj.toString())}, ${sanitizeJsLineSeparators(i18nMap.toString())}, false) : (window.chrome || {});
            var __w = window.__atScopedWorker || window.Worker;
            var __f = window.__atScopedFetch || window.fetch;
            var __res = (function(chrome, browser, Worker, fetch){
              var __fn = ($funcStr);
              var __args = ${sanitizeJsLineSeparators(argsJson.ifBlank { "[]" })};
              return __fn.apply(null, __args);
            })(__c, __c, __w, __f);
            Promise.resolve(__res).then(function(v){ __sendReply(v); }, function(){ __sendReply(null); });
          } catch(e){
            try { window.__AT_EXT_BRIDGE__ && window.__AT_EXT_BRIDGE__.logEvent($extIdQuoted, 'ERROR', 'Scripting func error: ' + (e && e.message || e)); } catch(_){}
            __sendReply(null);
          }
        })();
        """.trimIndent()
      } else {
        ""
      }
    if (js.isNotBlank()) {
      val executor = onExecuteScriptInTab
      if (executor != null) {
        executor.invoke(slot, extId, runAllFrames, targetSpecificNonTopFrame, js)
      } else {
        onEvaluateInMainFrame?.invoke(slot, js)
        resolveRuntimeReply(extId, -1, reqId, "[{\"frameId\":0,\"result\":null}]")
      }
    } else {
      resolveRuntimeReply(extId, -1, reqId, "[{\"frameId\":0,\"result\":null}]")
    }
  }

  fun maybeInterceptSubframeHtml(
    request: WebResourceRequest,
    cookieManager: CookieManager,
    slotIndex: Int,
    userAgent: String,
  ): WebResourceResponse? {
    if (request.isForMainFrame) return null
    if (!request.method.equals("GET", ignoreCase = true)) return null
    val url = request.url?.toString().orEmpty()
    if (!url.startsWith("http://") && !url.startsWith("https://")) return null

    val lower = url.lowercase(Locale.US)
    val pathOnly = (request.url?.path ?: "").lowercase(Locale.US)
    val accept = request.requestHeaders["Accept"] ?: request.requestHeaders["accept"] ?: ""

    val isNonDocSubresource =
      pathOnly.endsWith(".js") ||
        pathOnly.endsWith(".mjs") ||
        pathOnly.endsWith(".css") ||
        pathOnly.endsWith(".png") ||
        pathOnly.endsWith(".jpg") ||
        pathOnly.endsWith(".jpeg") ||
        pathOnly.endsWith(".gif") ||
        pathOnly.endsWith(".webp") ||
        pathOnly.endsWith(".svg") ||
        pathOnly.endsWith(".woff") ||
        pathOnly.endsWith(".woff2") ||
        pathOnly.endsWith(".wasm") ||
        pathOnly.contains("/recaptcha/api2/payload") ||
        pathOnly.contains("/recaptcha/enterprise/payload") ||
        pathOnly.contains("/recaptcha/api2/reload") ||
        pathOnly.contains("/recaptcha/enterprise/reload") ||
        pathOnly.contains("/recaptcha/api2/userverify") ||
        pathOnly.contains("/recaptcha/enterprise/userverify") ||
        pathOnly.contains("/recaptcha/api2/clr") ||
        pathOnly.contains("/recaptcha/enterprise/clr") ||
        pathOnly.contains("/recaptcha/api2/replaceimage") ||
        pathOnly.contains("/recaptcha/enterprise/replaceimage") ||
        pathOnly.contains("/recaptcha/api2/log") ||
        pathOnly.contains("/recaptcha/enterprise/log") ||
        pathOnly.contains("/recaptcha/api2/webworker") ||
        pathOnly.contains("/recaptcha/enterprise/webworker")
    if (isNonDocSubresource) return null

    val isCaptchaDoc =
      pathOnly.contains("/recaptcha/") ||
        lower.contains("hcaptcha.com") ||
        lower.contains("challenges.cloudflare.com") ||
        lower.contains("fbsbx.com/captcha") ||
        lower.contains("facebook.com/captcha") ||
        lower.contains("meta.com/captcha")
    if (!isCaptchaDoc) return null
    val looksHtml = accept.contains("text/html", ignoreCase = true) || isCaptchaDoc
    if (!looksHtml) return null

    val hasAnyEnabledExt = _extensions.value.any { it.enabled }
    if (!hasAnyEnabledExt) return null

    return runCatching {
      val reqBuilder = Request.Builder().url(url)
      var hasUa = false
      var hasLang = false
      var hasAccept = false
      for ((k, v) in request.requestHeaders) {
        if (
          !k.equals("Accept-Encoding", ignoreCase = true) &&
            !k.equals("Host", ignoreCase = true) &&
            !k.equals("Content-Length", ignoreCase = true) &&
            !k.equals("Connection", ignoreCase = true)
        ) {
          if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
          if (k.equals("Accept-Language", ignoreCase = true)) hasLang = true
          if (k.equals("Accept", ignoreCase = true)) hasAccept = true
          runCatching { reqBuilder.header(k, v) }
        }
      }
      if (!hasUa) {
        reqBuilder.header(
          "User-Agent",
          userAgent.ifBlank {
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
          },
        )
      }
      if (!hasLang) reqBuilder.header("Accept-Language", "en-US,en;q=0.9")
      if (!hasAccept) reqBuilder.header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
      val cookieHeader = cookieManager.getCookie(url)
      if (!cookieHeader.isNullOrBlank()) {
        runCatching { reqBuilder.header("Cookie", cookieHeader) }
      }
      val frameCookieJar =
        object : CookieJar {
          override fun loadForRequest(u: HttpUrl): List<Cookie> {
            val raw = cookieManager.getCookie(u.toString()).orEmpty()
            if (raw.isBlank()) return emptyList()
            return raw.split(";").mapNotNull { part ->
              val trimmed = part.trim()
              val eq = trimmed.indexOf('=')
              if (eq <= 0) return@mapNotNull null
              val name = trimmed.substring(0, eq).trim()
              val value = trimmed.substring(eq + 1).trim()
              if (name.isEmpty()) return@mapNotNull null
              runCatching {
                Cookie.Builder().name(name).value(value).domain(u.host).path("/").build()
              }.getOrNull()
            }
          }

          override fun saveFromResponse(u: HttpUrl, cookies: List<Cookie>) {
            val s = u.toString()
            for (c in cookies) {
              runCatching { cookieManager.setCookie(s, c.toString()) }
            }
          }
        }
      NativeHttpClient.client
        .newBuilder()
        .cookieJar(frameCookieJar)
        .build()
        .newCall(reqBuilder.build())
        .execute()
        .use { resp ->
          val finalUrl = resp.request.url.toString()
          for (sc in resp.headers("Set-Cookie")) {
            if (sc.isNotBlank()) {
              cookieManager.setCookie(url, sc)
              if (finalUrl != url) cookieManager.setCookie(finalUrl, sc)
            }
          }
          val contentType = resp.header("Content-Type").orEmpty()
          if (!resp.isSuccessful || !contentType.contains("text/html", ignoreCase = true)) {
            if (isCaptchaDoc) {
              emitLog(slotIndex, "WARN", "[ExtSubframe] Captcha frame HTTP ${resp.code} ($contentType) for ${pathOnly.take(40)}")
            }
            return@use null
          }
          val rawHtml = resp.body?.string() ?: return@use null
          // Strip meta CSP so extension scripts, new Function (>24KB lazy load), WASM, and Workers can run inside captcha frames
          val strippedHtml =
            rawHtml.replace(
              Regex("<meta[^>]*http-equiv\\s*=\\s*[\"']?Content-Security-Policy[\"']?[^>]*>", RegexOption.IGNORE_CASE),
              "",
            )
          WebResourceResponse(
            "text/html",
            "UTF-8",
            200,
            "OK",
            emptyMap(),
            ByteArrayInputStream(strippedHtml.toByteArray(Charsets.UTF_8)),
          )
        }
    }.onFailure { err ->
      if (isCaptchaDoc) {
        emitLog(slotIndex, "WARN", "[ExtSubframe] Intercept failed for ${pathOnly.take(40)}: ${err.message}")
      }
    }.getOrNull()
  }

  fun toggleExtension(extId: String, enabled: Boolean) {
    val updated =
      _extensions.value.map { if (it.id == extId) it.copy(enabled = enabled) else it }
    _extensions.value = updated
    saveRegistry(updated)
    mainHandler.post { runCatching { syncBackgroundRunners() } }
    bumpRevision()
  }

  fun removeExtension(extId: String) {
    stopBackgroundRunner(extId)
    val target = _extensions.value.firstOrNull { it.id == extId }
    val updated = _extensions.value.filterNot { it.id == extId }
    _extensions.value = updated
    saveRegistry(updated)
    storageCaches.remove(extId)
    storageLocks.remove(extId)
    runtimeKvGlobal.remove(extId)
    runtimeKvTabScoped.keys.filter { it.startsWith("${extId}:") }.forEach { runtimeKvTabScoped.remove(it) }
    dynamicContentScripts.remove(extId)
    dynamicDnrRules.remove(extId)
    sessionDnrRules.remove(extId)
    if (target != null) {
      runCatching { File(target.directoryPath).deleteRecursively() }
    }
    bumpRevision()
  }

  fun destroyAll() {
    for (extId in bgWebViews.keys.toList()) {
      stopBackgroundRunner(extId)
    }
  }

  fun listExtensionFiles(ext: InstalledExtension): List<Pair<String, Long>> {
    val root = File(ext.directoryPath)
    if (!root.exists()) return emptyList()
    val prefix = root.absolutePath.trimEnd(File.separatorChar) + File.separator
    return root
      .walkTopDown()
      .filter { it.isFile }
      .map { f -> f.absolutePath.removePrefix(prefix).replace('\\', '/') to f.length() }
      .sortedBy { it.first }
      .toList()
  }

  fun readTextAsset(extId: String, relPath: String): String? {
    return readBytesAsset(extId, relPath)?.toString(Charsets.UTF_8)
  }

  fun readBytesAsset(extId: String, relPath: String): ByteArray? {
    val file = resolveAssetFile(extId, relPath) ?: return null
    return runCatching { file.readBytes() }.getOrNull()
  }

  fun readAssetMeta(extId: String, relPath: String): String {
    val file = resolveAssetFile(extId, relPath)
      ?: return JSONObject().apply {
        put("ok", false)
        put("error", "Asset not found: $relPath")
      }.toString()
    val size = file.length()
    val chunks = ((size + DEFAULT_CHUNK_SIZE - 1) / DEFAULT_CHUNK_SIZE).coerceAtLeast(1L)
    return JSONObject()
      .apply {
        put("ok", true)
        put("size", size)
        put("mimeType", guessMimeType(relPath))
        put("chunkSize", DEFAULT_CHUNK_SIZE)
        put("chunks", chunks)
      }
      .toString()
  }

  fun readAssetChunkBase64(extId: String, relPath: String, offset: Long, length: Int): String {
    val file = resolveAssetFile(extId, relPath) ?: return ""
    val safeOffset = offset.coerceAtLeast(0L)
    val safeLen = length.coerceIn(1, 2 * 1024 * 1024)
    return runCatching {
      RandomAccessFile(file, "r").use { raf ->
        val total = raf.length()
        if (safeOffset >= total) return ""
        val toRead = minOf(safeLen.toLong(), total - safeOffset).toInt()
        val buf = ByteArray(toRead)
        raf.seek(safeOffset)
        raf.readFully(buf)
        Base64.encodeToString(buf, Base64.NO_WRAP)
      }
    }.getOrDefault("")
  }

  private fun resolveAssetFile(extId: String, relPath: String): File? {
    val ext = _extensions.value.firstOrNull { it.id.equals(extId, ignoreCase = true) } ?: return null
    val decoded = Uri.decode(relPath.substringBefore('?').substringBefore('#'))
    val clean = cleanRelativePath(decoded)
    if (clean.isBlank()) return null
    val root = File(ext.directoryPath)
    val file = File(root, clean)
    if (!file.exists() || !file.isFile) return null
    val canonicalRoot = root.canonicalPath + File.separator
    if (!file.canonicalPath.startsWith(canonicalRoot)) return null
    return file
  }

  fun interceptRequest(request: WebResourceRequest): WebResourceResponse? {
    val uri = request.url ?: return null
    val host = uri.host?.lowercase(Locale.US) ?: return null
    if (host != VIRTUAL_ASSET_HOST) return null

    val corsHeaders =
      mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS",
        "Access-Control-Allow-Headers" to "*",
        "Cross-Origin-Resource-Policy" to "cross-origin",
      )
    if (request.method.equals("OPTIONS", ignoreCase = true)) {
      return WebResourceResponse(
        "text/plain",
        "utf-8",
        204,
        "No Content",
        corsHeaders,
        ByteArrayInputStream(ByteArray(0)),
      )
    }

    val rawPath = uri.path?.trimStart('/').orEmpty()
    if (rawPath.isBlank()) return null
    val slashIdx = rawPath.indexOf('/')
    if (slashIdx <= 0 || slashIdx >= rawPath.length - 1) return null
    val extId = rawPath.substring(0, slashIdx)
    val relPath = rawPath.substring(slashIdx + 1)

    if (relPath.equals("_bg_runtime.html", ignoreCase = true)) {
      val ext = _extensions.value.firstOrNull { it.id.equals(extId, ignoreCase = true) } ?: return null
      val scriptsHtml =
        ext.backgroundScripts.joinToString("\n") { rel ->
          val cleanRel = cleanRelativePath(rel)
          val js = readTextAsset(ext.id, cleanRel).orEmpty()
          val looksModule =
            ext.backgroundModule ||
              Regex("(?m)^\\s*(?:import(?:\\s+|\\s*[{*'\"])|export(?:\\s+|\\s*[{*]))")
                .containsMatchIn(js)
          val typeAttr = if (looksModule) " type=\"module\"" else ""
          "<script$typeAttr src=\"$VIRTUAL_ASSET_ORIGIN/${ext.id}/$cleanRel\"></script>"
        }
      val html =
        """
        <!DOCTYPE html><html><head><meta charset="utf-8"></head><body>
        $scriptsHtml
        </body></html>
        """.trimIndent()
      return WebResourceResponse("text/html", "UTF-8", 200, "OK", corsHeaders, ByteArrayInputStream(html.toByteArray(Charsets.UTF_8)))
    }

    val rawBytes = readBytesAsset(extId, relPath) ?: return null
    val mime = guessMimeType(relPath)
    val bytes =
      if (mime == "text/html") {
        rawBytes.toString(Charsets.UTF_8)
          .replace(
            Regex("<meta[^>]*http-equiv\\s*=\\s*[\"']?Content-Security-Policy[\"']?[^>]*>", RegexOption.IGNORE_CASE),
            "",
          )
          .toByteArray(Charsets.UTF_8)
      } else {
        rawBytes
      }
    val encoding =
      if (
        mime.startsWith("text/") ||
          mime == "application/javascript" ||
          mime == "application/json" ||
          mime == "image/svg+xml"
      ) {
        "UTF-8"
      } else {
        null
      }
    return WebResourceResponse(mime, encoding, 200, "OK", corsHeaders, ByteArrayInputStream(bytes))
  }

  private fun loadStorageMap(extId: String): ConcurrentHashMap<String, Any> {
    return storageCaches.getOrPut(extId) {
      val map = ConcurrentHashMap<String, Any>()
      val file = storageFileFor(extId)
      if (file.exists() && file.isFile) {
        runCatching {
          val obj = JSONObject(file.readText(Charsets.UTF_8))
          val it = obj.keys()
          while (it.hasNext()) {
            val k = it.next()
            val v = obj.get(k)
            if (v != JSONObject.NULL) {
              map[k] = v
            }
          }
        }
      }
      map
    }
  }

  private fun persistStorageMap(extId: String, map: ConcurrentHashMap<String, Any>) {
    val dir = File(baseDir, extId)
    if (!dir.exists()) return
    val obj = JSONObject()
    for ((k, v) in map) {
      obj.put(k, v)
    }
    storageFileFor(extId).writeText(obj.toString(), Charsets.UTF_8)
  }

  fun storageGet(extId: String, keysJson: String): String {
    synchronized(getStorageLock(extId)) {
      val map = loadStorageMap(extId)
      val out = JSONObject()
      val trimmed = keysJson.trim()
      if (trimmed.isEmpty() || trimmed == "null") {
        for ((k, v) in map) {
          out.put(k, v)
        }
        return out.toString()
      }
      if (trimmed.startsWith("[")) {
        val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: return "{}"
        for (i in 0 until arr.length()) {
          val k = arr.optString(i)
          if (k.isNotEmpty() && map.containsKey(k)) {
            out.put(k, map[k])
          }
        }
        return out.toString()
      }
      if (trimmed.startsWith("{")) {
        val defaults = runCatching { JSONObject(trimmed) }.getOrNull() ?: return "{}"
        val it = defaults.keys()
        while (it.hasNext()) {
          val k = it.next()
          out.put(k, map[k] ?: defaults.get(k))
        }
        return out.toString()
      }
      val singleKey = trimmed.trim('"')
      if (singleKey.isNotEmpty() && map.containsKey(singleKey)) {
        out.put(singleKey, map[singleKey])
      }
      return out.toString()
    }
  }

  fun storageSet(extId: String, itemsJson: String): String {
    val incoming = runCatching { JSONObject(itemsJson) }.getOrNull() ?: return "{}"
    val changes = JSONObject()
    synchronized(getStorageLock(extId)) {
      val map = loadStorageMap(extId)
      val it = incoming.keys()
      while (it.hasNext()) {
        val k = it.next()
        val newVal = incoming.get(k)
        val oldVal = map[k]
        val entry = JSONObject()
        if (oldVal != null) entry.put("oldValue", oldVal)
        if (newVal == JSONObject.NULL) {
          map.remove(k)
        } else {
          map[k] = newVal
          entry.put("newValue", newVal)
        }
        changes.put(k, entry)
      }
      persistStorageMap(extId, map)
    }
    val changesStr = changes.toString()
    if (changes.length() > 0) {
      notifyStorageChangedEverywhere(extId, changesStr)
    }
    return changesStr
  }

  fun storageRemove(extId: String, keysJson: String): String {
    val trimmed = keysJson.trim()
    val keys = mutableListOf<String>()
    if (trimmed.startsWith("[")) {
      val arr = runCatching { JSONArray(trimmed) }.getOrNull()
      if (arr != null) {
        for (i in 0 until arr.length()) {
          val k = arr.optString(i)
          if (k.isNotEmpty()) keys.add(k)
        }
      }
    } else {
      val single = trimmed.trim('"')
      if (single.isNotEmpty()) keys.add(single)
    }
    if (keys.isEmpty()) return "{}"

    val changes = JSONObject()
    synchronized(getStorageLock(extId)) {
      val map = loadStorageMap(extId)
      for (k in keys) {
        val oldVal = map.remove(k)
        if (oldVal != null) {
          changes.put(k, JSONObject().apply { put("oldValue", oldVal) })
        }
      }
      persistStorageMap(extId, map)
    }
    val changesStr = changes.toString()
    if (changes.length() > 0) {
      notifyStorageChangedEverywhere(extId, changesStr)
    }
    return changesStr
  }

  fun storageClear(extId: String): String {
    val changes = JSONObject()
    synchronized(getStorageLock(extId)) {
      val map = loadStorageMap(extId)
      for ((k, oldVal) in map) {
        changes.put(k, JSONObject().apply { put("oldValue", oldVal) })
      }
      map.clear()
      persistStorageMap(extId, map)
    }
    val changesStr = changes.toString()
    if (changes.length() > 0) {
      notifyStorageChangedEverywhere(extId, changesStr)
    }
    return changesStr
  }

  private fun notifyStorageChangedEverywhere(extId: String, changesJson: String) {
    val bgJs =
      "window.__atNotifyStorageChanged && window.__atNotifyStorageChanged(${JSONObject.quote(extId)}, ${JSONObject.quote(changesJson)});"
    bgWebViews[extId]?.let { wv -> wv.post { wv.evaluateJavascript(bgJs, null) } }
    offscreenWebViews[extId]?.let { wv -> wv.post { wv.evaluateJavascript(bgJs, null) } }
    activePopupRef?.get()?.let { (pExtId, pwv) ->
      if (pExtId == extId) pwv.post { pwv.evaluateJavascript(bgJs, null) }
    }
    onStorageChanged?.invoke(extId, changesJson)
  }

  fun handleRuntimeMessage(extId: String, tabIndex: Int, messageJson: String): String {
    val msg = runCatching { JSONObject(messageJson) }.getOrNull()
      ?: return JSONObject().put("ok", false).put("error", "Invalid message JSON").toString()

    val op =
      msg.optString("type").ifBlank { msg.optString("action").ifBlank { msg.optString("cmd") } }
        .uppercase(Locale.US)
    val payload = msg.optJSONObject("label") ?: msg
    val tabSpecific = payload.optBoolean("tab_specific", msg.optBoolean("tab_specific", false))
    val key = payload.optString("key").ifBlank { msg.optString("key") }

    return when (op) {
      "KV_SET" -> {
        if (key.isBlank()) {
          JSONObject().put("ok", false).put("error", "Missing key").toString()
        } else {
          val value =
            when {
              payload.has("value") -> payload.get("value")
              msg.has("value") -> msg.get("value")
              else -> JSONObject.NULL
            }
          val store =
            if (tabSpecific) {
              runtimeKvTabScoped.getOrPut("$extId:$tabIndex") { ConcurrentHashMap() }
            } else {
              runtimeKvGlobal.getOrPut(extId) { ConcurrentHashMap() }
            }
          if (value == JSONObject.NULL) {
            store.remove(key)
          } else {
            store[key] = value
          }
          JSONObject().apply {
            put("status", "success")
            put("ok", true)
            put("key", key)
            put("value", value)
            put("tab_specific", tabSpecific)
          }.toString()
        }
      }
      "KV_GET" -> {
        if (key.isBlank()) {
          JSONObject().put("ok", false).put("error", "Missing key").toString()
        } else {
          val store =
            if (tabSpecific) {
              runtimeKvTabScoped["$extId:$tabIndex"]
            } else {
              runtimeKvGlobal[extId]
            }
          var found = store?.get(key)
          if (found == null && !tabSpecific) {
            found = loadStorageMap(extId)[key]
          }
          JSONObject().apply {
            put("status", "success")
            put("ok", true)
            put("key", key)
            put("value", found ?: JSONObject.NULL)
            put("tab_specific", tabSpecific)
          }.toString()
        }
      }
      else -> JSONObject().apply {
        put("status", "success")
        put("ok", true)
        put("received", true)
      }.toString()
    }
  }

  fun buildDocumentStartScript(): String {
    val currentRev = _revision.value
    if (cachedDocStartRevision == currentRev && cachedDocStartScript.isNotEmpty()) {
      return cachedDocStartScript
    }
    val enabledExts = _extensions.value.filter { it.enabled }
    val script = compileDocumentStartScript(enabledExts)
    cachedDocStartScript = script
    cachedDocStartRevision = currentRev
    return script
  }

  fun buildPopupInitScript(extId: String): String {
    val ext = _extensions.value.firstOrNull { it.id == extId } ?: return ""
    return buildExtensionRuntimeShimJs(ext, isBackground = false)
  }

  private fun compileDocumentStartScript(enabledExts: List<InstalledExtension>): String {
    if (enabledExts.isEmpty()) {
      return "/* No active user extensions */"
    }

    val allDnrRules =
      enabledExts.flatMap { ext ->
        val dynRules = dynamicDnrRules[ext.id]?.map { it.second }.orEmpty()
        val sesRules = sessionDnrRules[ext.id]?.map { it.second }.orEmpty()
        (ext.dnrRedirectRules + dynRules + sesRules).map { rule ->
          JSONObject().apply {
            put("regexFilter", rule.regexFilter)
            put("resourceTypes", JSONArray(rule.resourceTypes))
            put("queryParams", JSONObject(rule.queryParams))
          }
        }
      }

    val sb = StringBuilder()
    sb.append("(function(){\n")

    // 1. DeclarativeNetRequest queryTransform hooks (HTMLIFrameElement.src, Element.setAttribute, sub-frame location)
    if (allDnrRules.isNotEmpty()) {
      val dnrJson = sanitizeJsLineSeparators(JSONArray(allDnrRules).toString())
      sb.append(buildDnrHookJs(dnrJson)).append("\n")
    }

    // 2. Resilient window.fetch, XMLHttpRequest, HTMLScriptElement CSP bypass, and Worker fallbacks for https://ext-assets.local/<extId>/<path>
    sb.append(buildFetchAndWorkerFallbackJs()).append("\n")

    // 3. Shared chrome.* shim factory + storage.onChanged + runtime reply + port + scripting relay
    sb.append(buildSharedShimFactoryJs()).append("\n")

    // 4. Register each enabled extension's matching content scripts (manifest + scripting.registerContentScripts)
    for (ext in enabledExts) {
      val combinedRules = ext.contentScripts + dynamicContentScripts[ext.id].orEmpty()
      if (combinedRules.isEmpty()) continue
      val manifestObj = runCatching { JSONObject(ext.manifestJson) }.getOrNull()
        ?: JSONObject().apply {
          put("manifest_version", 3)
          put("name", ext.name)
          put("version", ext.version)
          put("description", ext.description)
        }
      val i18nMap = loadI18nMessages(ext)

      sb.append("(function(){\n")
      sb.append("  var EXT_ID = ").append(JSONObject.quote(ext.id)).append(";\n")
      sb.append("  var EXT_MANIFEST = ").append(sanitizeJsLineSeparators(manifestObj.toString())).append(";\n")
      sb.append("  var EXT_I18N = ").append(sanitizeJsLineSeparators(i18nMap.toString())).append(";\n")
      sb.append("  var __extChrome = window.__atBuildChromeShim(EXT_ID, EXT_MANIFEST, EXT_I18N, false);\n")
      sb.append("  var __href = String(window.location.href || '');\n")
      sb.append("  var __isTop = (window === window.top);\n")

      for ((ruleIdx, rule) in combinedRules.withIndex()) {
        if (rule.matches.isEmpty()) continue
        val matchesJson = sanitizeJsLineSeparators(JSONArray(rule.matches).toString())
        val excludesJson = sanitizeJsLineSeparators(JSONArray(rule.excludeMatches).toString())
        val incGlobsJson = sanitizeJsLineSeparators(JSONArray(rule.includeGlobs).toString())
        val excGlobsJson = sanitizeJsLineSeparators(JSONArray(rule.excludeGlobs).toString())

        sb.append("  (function(){\n")
        sb.append("    if (!").append(rule.allFrames).append(" && !__isTop) return;\n")
        sb.append("    if (!window.__atMatchesRule(__href, ").append(matchesJson).append(", ").append(excludesJson).append(", ").append(rule.matchAboutBlank).append(", ").append(incGlobsJson).append(", ").append(excGlobsJson).append(")) return;\n")

        val cssBlock = StringBuilder()
        for (cssRel in rule.cssFiles) {
          val cssText = readTextAsset(ext.id, cssRel) ?: continue
          val safeId = "__atCss_${ext.id}_${ruleIdx}_${cssRel}".replace(Regex("[^a-zA-Z0-9_]"), "_")
          cssBlock.append(
            """
            (function(){
              var injectCss = function(){
                try {
                  if (document.getElementById('$safeId')) return true;
                  var host = document.head || document.body;
                  if (!host) return false;
                  var st = document.createElement('style');
                  st.id = '$safeId';
                  st.textContent = ${JSONObject.quote(sanitizeJsLineSeparators(cssText))};
                  host.appendChild(st);
                  return true;
                } catch(e){ return false; }
              };
              if (!injectCss()) {
                var __obs = null;
                var __tryCss = function() {
                  if (injectCss() && __obs) { try { __obs.disconnect(); } catch(_){} __obs = null; }
                };
                if (typeof MutationObserver === 'function' && document.documentElement) {
                  try {
                    __obs = new MutationObserver(__tryCss);
                    __obs.observe(document.documentElement, { childList: true });
                  } catch(_){}
                }
                document.addEventListener('DOMContentLoaded', __tryCss, { once: true });
              }
            })();
            """.trimIndent()
          ).append("\n")
        }

        val ruleKey = "__atRuleRan_${ext.id}_$ruleIdx".replace(Regex("[^a-zA-Z0-9_]"), "_")
        val validFiles = rule.jsFiles.mapNotNull { rel -> readBytesAsset(ext.id, rel)?.let { rel to it } }

        val jsRunner = StringBuilder()
        jsRunner.append(cssBlock)
        if (validFiles.isNotEmpty()) {
          val totalRuleBytes = validFiles.sumOf { it.second.size }
          val hasLargeFile = validFiles.any { it.second.size > INLINE_SCRIPT_MAX_BYTES }
          val hasModuleSyntax = validFiles.any { (_, bytes) ->
            val preview = bytes.take(minOf(bytes.size, 8192)).toByteArray().toString(Charsets.UTF_8)
            Regex("(?m)^\\s*(?:import(?:\\s+|\\s*[{*'\"])|export(?:\\s+|\\s*[{*]))")
              .containsMatchIn(preview)
          }
          jsRunner.append("if (!window['$ruleKey']) {\n")
          jsRunner.append("  window['$ruleKey'] = true;\n")
          jsRunner.append("  var __B = window.__AT_EXT_BRIDGE__;\n")

          // Emit 1 diagnostic line when matching a captcha iframe
          jsRunner.append("  try {\n")
          jsRunner.append("    if (!__isTop && /recaptcha|hcaptcha|turnstile|arkose/i.test(__href) && __B && __B.logEvent) {\n")
          jsRunner.append("      __B.logEvent(EXT_ID, 'INFO', 'Matched captcha frame: ' + __href.slice(0, 90));\n")
          jsRunner.append("    }\n")
          jsRunner.append("  } catch(_){}\n")

          if (hasModuleSyntax) {
            // Only module scripts injected via <script type="module"> need window.chrome/browser
            jsRunner.append("  try {\n")
            jsRunner.append("    if (!window.chrome || typeof window.chrome !== 'object') window.chrome = {};\n")
            jsRunner.append("    Object.assign(window.chrome, __extChrome);\n")
            jsRunner.append("    if (!window.browser || typeof window.browser !== 'object') window.browser = {};\n")
            jsRunner.append("    Object.assign(window.browser, __extChrome);\n")
            jsRunner.append("  } catch(_){}\n")
            for ((jsRel, _) in validFiles) {
              val assetUrl = "$VIRTUAL_ASSET_ORIGIN/${ext.id}/${cleanRelativePath(jsRel)}"
              jsRunner.append("  (function(){\n")
              jsRunner.append("    var appendMod = function(){\n")
              jsRunner.append("      var host = document.head || document.body;\n")
              jsRunner.append("      if (!host) return false;\n")
              jsRunner.append("      var s = document.createElement('script');\n")
              jsRunner.append("      s.type = 'module';\n")
              jsRunner.append("      s.src = ").append(JSONObject.quote(assetUrl)).append(";\n")
              jsRunner.append("      host.appendChild(s);\n")
              jsRunner.append("      return true;\n")
              jsRunner.append("    };\n")
              jsRunner.append("    if (!appendMod()) document.addEventListener('DOMContentLoaded', appendMod, { once: true });\n")
              jsRunner.append("  })();\n")
            }
          } else if (!hasLargeFile && totalRuleBytes <= INLINE_SCRIPT_MAX_BYTES) {
            // Execute all small scripts in this rule inside ONE isolated scope (no window.chrome pollution)
            jsRunner.append("  try {\n")
            jsRunner.append("    var __w = window.__atScopedWorker || window.Worker;\n")
            jsRunner.append("    var __f = window.__atScopedFetch || window.fetch;\n")
            jsRunner.append("    (function(chrome, browser, Worker, fetch){\n")
            for ((jsRel, bytes) in validFiles) {
              val rawJs = sanitizeJsLineSeparators(bytes.toString(Charsets.UTF_8))
              jsRunner.append("      // --- ").append(jsRel).append(" ---\n")
              jsRunner.append(rawJs).append("\n;\n")
            }
            jsRunner.append("    })(__extChrome, __extChrome, __w, __f);\n")
            jsRunner.append("  } catch(e) { try { __B && __B.logEvent && __B.logEvent(EXT_ID, 'ERROR', 'CS error (rule $ruleIdx): ' + (e && e.message || e)); } catch(_){} }\n")
          } else {
            // Lazy-load large scripts (> 24 KB) via __AT_EXT_BRIDGE__ in ONE isolated scope per rule
            val validFileNamesJson = sanitizeJsLineSeparators(JSONArray(validFiles.map { it.first }).toString())
            jsRunner.append("  var __runRuleBridge = function(retryCount){\n")
            jsRunner.append("    var __br = window.__AT_EXT_BRIDGE__;\n")
            jsRunner.append("    if (!__br || !__br.readTextAsset) {\n")
            jsRunner.append("      if ((retryCount || 0) < 20) { setTimeout(function(){ __runRuleBridge((retryCount || 0) + 1); }, 50); }\n")
            jsRunner.append("      return;\n")
            jsRunner.append("    }\n")
            jsRunner.append("    try {\n")
            jsRunner.append("      var __parts = [];\n")
            for ((jsRel, bytes) in validFiles) {
              if (bytes.size <= INLINE_SCRIPT_MAX_BYTES) {
                val inlineTxt = sanitizeJsLineSeparators(bytes.toString(Charsets.UTF_8))
                jsRunner.append("      __parts.push(").append(JSONObject.quote(inlineTxt)).append(");\n")
              } else {
                jsRunner.append("      var __c_").append(jsRel.replace(Regex("[^a-zA-Z0-9_]"), "_"))
                  .append(" = __br.readTextAsset(EXT_ID, ").append(JSONObject.quote(jsRel)).append(");\n")
                jsRunner.append("      if (__c_").append(jsRel.replace(Regex("[^a-zA-Z0-9_]"), "_"))
                  .append(") __parts.push(__c_").append(jsRel.replace(Regex("[^a-zA-Z0-9_]"), "_")).append(");\n")
              }
            }
            jsRunner.append("      var __combined = __parts.join('\\n;\\n');\n")
            jsRunner.append("      if (__combined) {\n")
            jsRunner.append("        try {\n")
            jsRunner.append("          var __w = window.__atScopedWorker || window.Worker;\n")
            jsRunner.append("          var __f = window.__atScopedFetch || window.fetch;\n")
            jsRunner.append("          var __fn = new Function('chrome', 'browser', 'Worker', 'fetch', __combined);\n")
            jsRunner.append("          __fn(__extChrome, __extChrome, __w, __f);\n")
            jsRunner.append("        } catch(evalErr) {\n")
            jsRunner.append("          if (__isTop && __br.requestMainFrameEvalFiles) {\n")
            jsRunner.append("            __br.requestMainFrameEvalFiles(EXT_ID, ").append(JSONObject.quote(validFileNamesJson)).append(");\n")
            jsRunner.append("          } else {\n")
            jsRunner.append("            throw evalErr;\n")
            jsRunner.append("          }\n")
            jsRunner.append("        }\n")
            jsRunner.append("      }\n")
            jsRunner.append("    } catch(e) { try { __br && __br.logEvent && __br.logEvent(EXT_ID, 'ERROR', 'Lazy CS error (rule $ruleIdx): ' + (e && e.message || e)); } catch(_){} }\n")
            jsRunner.append("  };\n")
            jsRunner.append("  __runRuleBridge(0);\n")
          }
          jsRunner.append("}\n")
        }

        when (rule.runAt) {
          "document_start" -> {
            sb.append(jsRunner)
          }
          "document_end" -> {
            sb.append("    var __runDeferred = function(){\n")
            sb.append(jsRunner)
            sb.append("    };\n")
            sb.append("    if (document.readyState === 'loading') {\n")
            sb.append("      document.addEventListener('DOMContentLoaded', __runDeferred, { once: true });\n")
            sb.append("      window.addEventListener('load', __runDeferred, { once: true });\n")
            sb.append("    } else {\n")
            sb.append("      __runDeferred();\n")
            sb.append("    }\n")
          }
          else -> {
            // document_idle: run after DOM & async page scripts render (window.load, with 750ms post-DOMContentLoaded safety fallback)
            sb.append("    var __runDeferred = function(){\n")
            sb.append(jsRunner)
            sb.append("    };\n")
            sb.append("    if (document.readyState === 'complete') {\n")
            sb.append("      __runDeferred();\n")
            sb.append("    } else {\n")
            sb.append("      window.addEventListener('load', __runDeferred, { once: true });\n")
            sb.append("      if (document.readyState === 'loading') {\n")
            sb.append("        document.addEventListener('DOMContentLoaded', function(){ setTimeout(__runDeferred, 450); }, { once: true });\n")
            sb.append("      } else {\n")
            sb.append("        setTimeout(__runDeferred, 250);\n")
            sb.append("      }\n")
            sb.append("    }\n")
          }
        }
        sb.append("  })();\n")
      }

      sb.append("})();\n")
    }

    sb.append("})();\n")
    return sb.toString()
  }

  private fun buildExtensionRuntimeShimJs(ext: InstalledExtension, isBackground: Boolean): String {
    val manifestObj = runCatching { JSONObject(ext.manifestJson) }.getOrNull()
      ?: JSONObject().apply {
        put("manifest_version", 3)
        put("name", ext.name)
        put("version", ext.version)
        put("description", ext.description)
      }
    val i18nMap = loadI18nMessages(ext)
    return buildString {
      append("(function(){\n")
      append(buildFetchAndWorkerFallbackJs(isBackground = isBackground, bgExtId = ext.id)).append("\n")
      append(buildSharedShimFactoryJs()).append("\n")
      append("var __c = window.__atBuildChromeShim(")
      append(JSONObject.quote(ext.id)).append(", ")
      append(sanitizeJsLineSeparators(manifestObj.toString())).append(", ")
      append(sanitizeJsLineSeparators(i18nMap.toString())).append(", ")
      append(if (isBackground) "true" else "false")
      append(");\n")
      if (isBackground) {
        append(
          """
          self.clients = self.clients || {
            matchAll: function(){ return Promise.resolve([]); },
            claim: function(){ return Promise.resolve(); }
          };
          self.skipWaiting = self.skipWaiting || function(){ return Promise.resolve(); };
          if (typeof window.importScripts !== 'function') {
            window.importScripts = function() {
              for (var i = 0; i < arguments.length; i++) {
                var p = String(arguments[i] || '').replace(/^\/+/, '');
                var u = p.indexOf('://') >= 0 ? p : ('$VIRTUAL_ASSET_ORIGIN/' + ${JSONObject.quote(ext.id)} + '/' + p);
                var xhr = new XMLHttpRequest();
                xhr.open('GET', u, false);
                xhr.send(null);
                if (xhr.status >= 200 && xhr.status < 400 && xhr.responseText) {
                  (0, eval)(xhr.responseText);
                }
              }
            };
          }
          """.trimIndent()
        ).append("\n")
      }
      append("if (!window.chrome || typeof window.chrome !== 'object') window.chrome = {};\n")
      append("try { Object.assign(window.chrome, __c); } catch(_) { window.chrome = __c; }\n")
      append("if (!window.browser || typeof window.browser !== 'object') window.browser = {};\n")
      append("try { Object.assign(window.browser, __c); } catch(_) { window.browser = __c; }\n")
      append("})();\n")
    }
  }

  private fun buildDnrHookJs(dnrRulesJson: String): String {
    return """
      if (!window.__atDnrHooksInstalled) {
        window.__atDnrHooksInstalled = true;
        var __dnrRules = $dnrRulesJson;
        var __applyDnr = function(rawUrl, resType) {
          try {
            if (!rawUrl || typeof rawUrl !== 'string') return rawUrl;
            if (!/^https?:\/\//i.test(rawUrl)) return rawUrl;
            var cur = rawUrl;
            for (var i = 0; i < __dnrRules.length; i++) {
              var r = __dnrRules[i];
              if (r.resourceTypes && r.resourceTypes.length > 0 && r.resourceTypes.indexOf(resType) === -1) continue;
              var re;
              try { re = new RegExp(r.regexFilter, 'i'); } catch(_) { continue; }
              if (!re.test(cur)) continue;
              var u = new URL(cur);
              var qp = r.queryParams || {};
              var keys = Object.keys(qp);
              var changed = false;
              for (var j = 0; j < keys.length; j++) {
                var k = keys[j];
                var v = String(qp[k]);
                if (u.searchParams.get(k) !== v) {
                  u.searchParams.set(k, v);
                  changed = true;
                }
              }
              if (changed) cur = u.toString();
            }
            return cur;
          } catch(e) { return rawUrl; }
        };

        if (window !== window.top) {
          var rewrittenSelf = __applyDnr(String(window.location.href || ''), 'sub_frame');
          if (rewrittenSelf && rewrittenSelf !== window.location.href) {
            var __didRedir = false;
            try { __didRedir = sessionStorage.getItem('__atDnrDone') === rewrittenSelf; } catch(_){}
            if (!__didRedir) {
              try { sessionStorage.setItem('__atDnrDone', rewrittenSelf); } catch(_){}
              try { window.location.replace(rewrittenSelf); return; } catch(e){}
            }
          }
        }

        try {
          var srcDesc = Object.getOwnPropertyDescriptor(HTMLIFrameElement.prototype, 'src');
          if (srcDesc && srcDesc.set) {
            var origSet = srcDesc.set;
            Object.defineProperty(HTMLIFrameElement.prototype, 'src', {
              configurable: true,
              enumerable: srcDesc.enumerable,
              get: srcDesc.get,
              set: function(val) {
                return origSet.call(this, __applyDnr(String(val || ''), 'sub_frame'));
              }
            });
          }
        } catch(e){}

        try {
          var origSetAttr = Element.prototype.setAttribute;
          Element.prototype.setAttribute = function(name, value) {
            if (this instanceof HTMLIFrameElement && String(name).toLowerCase() === 'src') {
              value = __applyDnr(String(value || ''), 'sub_frame');
            }
            return origSetAttr.call(this, name, value);
          };
        } catch(e){}
      }
    """.trimIndent()
  }

  private fun buildFetchAndWorkerFallbackJs(isBackground: Boolean = false, bgExtId: String = ""): String {
    val bgFlag = if (isBackground) "true" else "false"
    return """
      if (!window.__atReadExtAssetBytes) {
        window.__atReadExtAssetBytes = function(urlStr) {
          var B = window.__AT_EXT_BRIDGE__;
          if (!B || !B.readAssetMeta || !B.readAssetChunk) return null;
          var m = /^https:\/\/ext-assets\.local\/([^\/]+)\/(.+)$/i.exec(urlStr);
          if (!m) return null;
          var extId = m[1];
          var relPath = m[2].split('?')[0].split('#')[0];
          var meta = JSON.parse(B.readAssetMeta(extId, relPath) || '{}');
          if (!meta.ok) return null;
          var total = Number(meta.size || 0);
          var chunkSize = Number(meta.chunkSize || 262144);
          var out = new Uint8Array(total);
          var offset = 0;
          while (offset < total) {
            var b64 = B.readAssetChunk(extId, relPath, offset, chunkSize);
            if (!b64) break;
            var bin = atob(b64);
            for (var i = 0; i < bin.length && (offset + i) < total; i++) {
              out[offset + i] = bin.charCodeAt(i);
            }
            offset += bin.length;
            if (bin.length === 0) break;
          }
          return { bytes: out, mime: meta.mimeType || 'application/octet-stream' };
        };
      }

      if (!window.__atScopedWorker && typeof window.Worker === 'function') {
        var __OrigWorker = window.Worker;
        var __AtWorker = function(scriptURL, options) {
          try {
            var u = typeof scriptURL === 'string' ? scriptURL : ((scriptURL && (scriptURL.href || scriptURL.url)) || String(scriptURL || ''));
            var m = /^https:\/\/ext-assets\.local\/([^\/]+)\/(.+)$/i.exec(u);
            var B = window.__AT_EXT_BRIDGE__;
            if (m && B && B.readTextAsset && location.origin !== 'https://ext-assets.local') {
              var relRaw = m[2].split('?')[0].split('#')[0];
              var code = B.readTextAsset(m[1], relRaw);
              if (code) {
                var slashPos = relRaw.lastIndexOf('/');
                var dirRel = slashPos >= 0 ? relRaw.slice(0, slashPos + 1) : '';
                var baseDir = '$VIRTUAL_ASSET_ORIGIN/' + m[1] + '/' + dirRel;
                var rewritten = code;
                if (options && options.type === 'module') {
                  rewritten = rewritten.replace(/(\bfrom\s*|import\s*\(\s*)(['"])(\.{1,2}\/[^'"]+)\2/g, function(all, prefix, q, rel) {
                    try { return prefix + q + new URL(rel, baseDir).href + q; } catch(_) { return all; }
                  });
                }
                var workerBoot =
                  "(function(){\n" +
                  "  var __b = " + JSON.stringify(baseDir) + ";\n" +
                  "  var __res = function(x){ if (typeof x !== 'string') return x; if (/^(https?:|blob:|data:)/i.test(x)) return x; try { return new URL(x, __b).href; } catch(_){ return x; } };\n" +
                  "  if (typeof self.importScripts === 'function') {\n" +
                  "    var __oi = self.importScripts;\n" +
                  "    self.importScripts = function(){ var a = []; for (var i = 0; i < arguments.length; i++) a.push(__res(arguments[i])); return __oi.apply(self, a); };\n" +
                  "  }\n" +
                  "  if (typeof self.fetch === 'function') {\n" +
                  "    var __of = self.fetch;\n" +
                  "    self.fetch = function(inp, init){ if (typeof inp === 'string') inp = __res(inp); else if (inp && inp.href) inp = __res(inp.href); return __of.call(self, inp, init); };\n" +
                  "  }\n" +
                  "  if (typeof self.XMLHttpRequest === 'function') {\n" +
                  "    var __ox = self.XMLHttpRequest.prototype.open;\n" +
                  "    self.XMLHttpRequest.prototype.open = function(m, url){ var args = Array.prototype.slice.call(arguments); if (typeof url === 'string') args[1] = __res(url); return __ox.apply(this, args); };\n" +
                  "  }\n" +
                  "})();\n";
                var blobUrl = URL.createObjectURL(new Blob([workerBoot + rewritten], { type: 'application/javascript' }));
                return new __OrigWorker(blobUrl, options);
              }
            }
          } catch(e){}
          return new __OrigWorker(scriptURL, options);
        };
        __AtWorker.prototype = __OrigWorker.prototype;
        window.__atScopedWorker = __AtWorker;
        if ($bgFlag) {
          window.Worker = __AtWorker;
        }
      }

      if ($bgFlag && !window.__atScriptCspFallback) {
        window.__atScriptCspFallback = true;
        window.addEventListener('error', function(ev) {
          var t = ev && ev.target;
          if (!t || t.tagName !== 'SCRIPT') return;
          var s = String(t.src || '');
          var m = /^https:\/\/ext-assets\.local\/([^\/]+)\/(.+)$/i.exec(s);
          if (!m) return;
          if (window === window.top && window.__AT_EXT_BRIDGE__ && window.__AT_EXT_BRIDGE__.requestMainFrameEval) {
            try {
              window.__AT_EXT_BRIDGE__.requestMainFrameEval(m[1], m[2].split('?')[0].split('#')[0]);
              setTimeout(function(){ try { t.dispatchEvent(new Event('load')); } catch(_){} }, 20);
            } catch(_){}
          }
        }, true);
      }

      if ($bgFlag && !window.__atXhrWrapped && typeof window.XMLHttpRequest === 'function') {
        window.__atXhrWrapped = true;
        var __OrigXhrOpen = XMLHttpRequest.prototype.open;
        var __OrigXhrSend = XMLHttpRequest.prototype.send;
        XMLHttpRequest.prototype.open = function(method, url) {
          this.__atUrl = typeof url === 'string' ? url : ((url && (url.href || url.url)) || String(url || ''));
          this.__atAsync = arguments.length >= 3 ? Boolean(arguments[2]) : true;
          return __OrigXhrOpen.apply(this, arguments);
        };
        XMLHttpRequest.prototype.send = function(body) {
          var xhr = this;
          var u = String(xhr.__atUrl || '');
          if (/^https:\/\/ext-assets\.local\//i.test(u)) {
            var fulfillFromBridge = function() {
              try {
                var asset = window.__atReadExtAssetBytes && window.__atReadExtAssetBytes(u);
                if (!asset) return false;
                var rt = String(xhr.responseType || '').toLowerCase();
                var textVal = '';
                try { textVal = new TextDecoder('utf-8').decode(asset.bytes); } catch(_){}
                var respVal = textVal;
                if (rt === 'arraybuffer') respVal = asset.bytes.buffer;
                else if (rt === 'blob') respVal = new Blob([asset.bytes], { type: asset.mime });
                else if (rt === 'json') { try { respVal = JSON.parse(textVal); } catch(_) { respVal = null; } }
                Object.defineProperty(xhr, 'readyState', { configurable: true, get: function(){ return 4; } });
                Object.defineProperty(xhr, 'status', { configurable: true, get: function(){ return 200; } });
                Object.defineProperty(xhr, 'statusText', { configurable: true, get: function(){ return 'OK'; } });
                Object.defineProperty(xhr, 'responseURL', { configurable: true, get: function(){ return u; } });
                Object.defineProperty(xhr, 'response', { configurable: true, get: function(){ return respVal; } });
                if (rt === '' || rt === 'text') {
                  Object.defineProperty(xhr, 'responseText', { configurable: true, get: function(){ return textVal; } });
                }
                if (typeof xhr.onreadystatechange === 'function') try { xhr.onreadystatechange(); } catch(_){}
                if (typeof xhr.onload === 'function') try { xhr.onload(); } catch(_){}
                xhr.dispatchEvent(new Event('load'));
                xhr.dispatchEvent(new Event('loadend'));
                return true;
              } catch(_) { return false; }
            };
            xhr.addEventListener('error', function(ev) {
              if (fulfillFromBridge()) {
                try { ev.stopImmediatePropagation(); } catch(_){}
              }
            }, true);
          }
          return __OrigXhrSend.apply(this, arguments);
        };
      }

      if (!window.__atScopedFetch && typeof window.fetch === 'function') {
        var __origFetch = window.fetch.bind(window);
        var __pendingNativeFetch = {};
        var __nativeFetchSeq = 1;
        window.__atResolveNativeFetch = function(reqId, resultJson) {
          var cb = __pendingNativeFetch[reqId];
          if (!cb) return;
          delete __pendingNativeFetch[reqId];
          try {
            var r = JSON.parse(resultJson);
            if (r.error) cb.reject(new Error(r.error));
            else cb.resolve(r);
          } catch(e) { cb.reject(e); }
        };

        var __readViaBridge = function(urlStr) {
          var asset = window.__atReadExtAssetBytes && window.__atReadExtAssetBytes(urlStr);
          if (!asset) return null;
          return new Response(asset.bytes.buffer, {
            status: 200,
            statusText: 'OK',
            headers: {
              'Content-Type': asset.mime,
              'Access-Control-Allow-Origin': '*',
              'Cross-Origin-Resource-Policy': 'cross-origin'
            }
          });
        };

        var __extractHeaders = function(hdrs) {
          var out = {};
          if (!hdrs) return out;
          try {
            if (typeof Headers !== 'undefined' && hdrs instanceof Headers) {
              hdrs.forEach(function(v, k){ out[k] = v; });
            } else if (Array.isArray(hdrs)) {
              for (var i = 0; i < hdrs.length; i++) {
                if (hdrs[i] && hdrs[i].length >= 2) out[hdrs[i][0]] = hdrs[i][1];
              }
            } else if (typeof hdrs === 'object') {
              Object.keys(hdrs).forEach(function(k){ out[k] = hdrs[k]; });
            }
          } catch(e){}
          return out;
        };

        var __atFetchFn = function(input, init) {
          var isReq = typeof Request !== 'undefined' && input instanceof Request;
          var urlStr = typeof input === 'string' ? input : ((input && (input.href || input.url)) || '');
          if (!urlStr && input && typeof input.toString === 'function') {
            var s = input.toString();
            if (/^https?:\/\//i.test(s)) urlStr = s;
          }
          if (/^https:\/\/ext-assets\.local\//i.test(urlStr)) {
            return __origFetch(input, init).then(function(resp) {
              if (resp && resp.ok) return resp;
              var fb = __readViaBridge(urlStr);
              return fb || resp;
            }).catch(function(err) {
              var fb = __readViaBridge(urlStr);
              if (fb) return fb;
              throw err;
            });
          }
          if ($bgFlag && /^https?:\/\//i.test(urlStr)) {
            var B = window.__AT_EXT_BRIDGE__;
            if (B && B.nativeFetchAsync) {
              return new Promise(function(res, rej) {
                var id = 'nf_' + (__nativeFetchSeq++) + '_' + Date.now();
                var done = false;
                var timer = null;
                var finish = function(fn, val) {
                  if (done) return;
                  done = true;
                  if (timer !== null) { clearInterval(timer); timer = null; }
                  delete __pendingNativeFetch[id];
                  fn(val);
                };
                __pendingNativeFetch[id] = {
                  resolve: function(r) {
                    var toBytes = function() {
                      var bin = atob(r.bodyBase64 || '');
                      var arr = new Uint8Array(bin.length);
                      for (var i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
                      return arr;
                    };
                    var hdrs = r.headers || {};
                    var headersObj = null;
                    try { headersObj = typeof Headers === 'function' ? new Headers(hdrs) : null; } catch(_){}
                    if (!headersObj) {
                      headersObj = {
                        get: function(n){ return hdrs[String(n || '').toLowerCase()] || null; },
                        has: function(n){ return String(n || '').toLowerCase() in hdrs; },
                        forEach: function(cb){ Object.keys(hdrs).forEach(function(k){ cb(hdrs[k], k, headersObj); }); }
                      };
                    }
                    var respObj = {
                      ok: r.status >= 200 && r.status < 300,
                      status: r.status,
                      statusText: r.statusText || '',
                      url: urlStr,
                      headers: headersObj,
                      clone: function(){ return respObj; },
                      text: function(){
                        if (r.bodyText) return Promise.resolve(r.bodyText);
                        try { return Promise.resolve(new TextDecoder('utf-8').decode(toBytes())); } catch(e){ return Promise.resolve(''); }
                      },
                      json: function(){
                        var txt = r.bodyText || new TextDecoder('utf-8').decode(toBytes());
                        return Promise.resolve(JSON.parse(txt));
                      },
                      arrayBuffer: function(){ return Promise.resolve(toBytes().buffer); },
                      blob: function(){ return Promise.resolve(new Blob([toBytes()], { type: r.contentType || 'application/octet-stream' })); }
                    };
                    finish(res, respObj);
                  },
                  reject: function(e){ finish(rej, e); }
                };
                if (B.takeFetchReply) {
                  timer = setInterval(function(){
                    if (done) return;
                    try {
                      var rep = B.takeFetchReply(id);
                      if (rep) window.__atResolveNativeFetch(id, String(rep));
                    } catch(e){}
                  }, 40);
                }
                var reqMethod = (init && init.method) || (isReq && input.method) || 'GET';
                var reqHdrs = __extractHeaders((init && init.headers) || (isReq && input.headers));
                var rawBody = init && init.body;
                if (rawBody !== undefined && rawBody !== null && (rawBody instanceof ArrayBuffer || ArrayBuffer.isView(rawBody)) && B.nativeFetchBinaryAsync) {
                  var u8 = rawBody instanceof ArrayBuffer ? new Uint8Array(rawBody) : new Uint8Array(rawBody.buffer, rawBody.byteOffset, rawBody.byteLength);
                  var chs = [];
                  for (var bi = 0; bi < u8.length; bi += 16384) {
                    chs.push(String.fromCharCode.apply(null, u8.subarray(bi, Math.min(u8.length, bi + 16384))));
                  }
                  B.nativeFetchBinaryAsync(${JSONObject.quote(bgExtId)}, id, urlStr, reqMethod, JSON.stringify(reqHdrs), btoa(chs.join('')));
                } else {
                  var bodyStr = '';
                  if (rawBody !== undefined && rawBody !== null) {
                    bodyStr = typeof rawBody === 'string' ? rawBody : String(rawBody);
                  }
                  B.nativeFetchAsync(${JSONObject.quote(bgExtId)}, id, urlStr, reqMethod, JSON.stringify(reqHdrs), bodyStr);
                }
              });
            }
          }
          return __origFetch(input, init);
        };
        window.__atScopedFetch = __atFetchFn;
        if ($bgFlag) {
          window.fetch = __atFetchFn;
        }
      }
    """.trimIndent()
  }

  private fun buildSharedShimFactoryJs(): String {
    return """
      if (typeof window.__atFrameId === 'undefined') {
        if (window === window.top) {
          window.__atFrameId = 0;
        } else {
          var __fh = 1;
          var __fSrc = String(window.location.href || '') + '_' + String(Math.random());
          for (var __fi = 0; __fi < __fSrc.length; __fi++) {
            __fh = ((__fh * 31) + __fSrc.charCodeAt(__fi)) & 0x7fffffff;
          }
          window.__atFrameId = (__fh % 900000) + 100;
        }
        try {
          var __rfB = window.__AT_EXT_BRIDGE__;
          if (__rfB && __rfB.registerFrame && /^https?:\/\//i.test(String(location.href || ''))) {
            __rfB.registerFrame(Number(window.__atFrameId || 0), String(location.href || ''), (window === window.top) ? -1 : 0);
          }
        } catch(_){}
      }

      if (!window.__atMatchesRule) {
        var __patternToRegex = function(pat) {
          pat = String(pat || '').trim();
          if (pat === '<all_urls>' || pat === '*') return /^https?:\/\/.+$/i;
          var sep = pat.indexOf('://');
          if (sep <= 0) return null;
          var scheme = pat.slice(0, sep);
          var rest = pat.slice(sep + 3);
          var slash = rest.indexOf('/');
          var host = slash >= 0 ? rest.slice(0, slash) : rest;
          var path = slash >= 0 ? rest.slice(slash) : '/*';
          var esc = function(s) { return s.replace(/[.*+?^${'$'}{}()|[\]\\]/g, '\\${'$'}&'); };
          var sRx = scheme === '*' ? 'https?' : esc(scheme);
          var hRx = host === '*' ? '[^/]+' : (host.indexOf('*.') === 0 ? '(?:[^/]+\\.)?' + esc(host.slice(2)) : esc(host));
          var pRx = '';
          for (var i = 0; i < path.length; i++) {
            pRx += (path[i] === '*') ? '.*' : esc(path[i]);
          }
          try { return new RegExp('^' + sRx + '://' + hRx + pRx + '${'$'}', 'i'); } catch(e) { return null; }
        };
        var __globToRegex = function(g) {
          var esc = function(s) { return s.replace(/[.+^${'$'}{}()|[\]\\]/g, '\\${'$'}&'); };
          var out = '^';
          for (var i = 0; i < g.length; i++) {
            if (g[i] === '*') out += '.*';
            else if (g[i] === '?') out += '.';
            else out += esc(g[i]);
          }
          try { return new RegExp(out + '${'$'}', 'i'); } catch(_) { return null; }
        };
        window.__atGlobToRegex = __globToRegex;
        window.__atPatternToRegex = __patternToRegex;
        window.__atMatchesRule = function(url, matches, excludes, matchAboutBlank, incGlobs, excGlobs) {
          var effUrl = String(url || '');
          if (!/^https?:\/\//i.test(effUrl)) {
            if (matchAboutBlank && document.referrer && /^https?:\/\//i.test(document.referrer)) {
              effUrl = document.referrer;
            } else {
              return false;
            }
          }
          var ok = false;
          for (var i = 0; i < matches.length; i++) {
            var pat = String(matches[i] || '');
            var rx = __patternToRegex(pat);
            if (rx && rx.test(effUrl)) { ok = true; break; }
            var patLower = pat.toLowerCase();
            if (patLower.indexOf('/recaptcha/') >= 0) {
              var variants = [
                pat.replace(/\/recaptcha\/api2/i, '/recaptcha/enterprise'),
                pat.replace(/google\.com\/recaptcha/i, 'recaptcha.net/recaptcha'),
                pat.replace(/recaptcha\.net\/recaptcha/i, 'google.com/recaptcha'),
                pat.replace(/google\.com\/recaptcha\/api2/i, 'recaptcha.net/recaptcha/enterprise'),
                pat.replace(/recaptcha\.net\/recaptcha\/api2/i, 'google.com/recaptcha/enterprise')
              ];
              for (var v = 0; v < variants.length; v++) {
                var vRx = __patternToRegex(variants[v]);
                if (vRx && vRx.test(effUrl)) { ok = true; break; }
              }
              if (ok) break;
            }
          }
          if (!ok) return false;
          for (var j = 0; j < excludes.length; j++) {
            var ex = __patternToRegex(excludes[j]);
            if (ex && ex.test(effUrl)) return false;
          }
          if (Array.isArray(incGlobs) && incGlobs.length > 0) {
            var gOk = false;
            for (var gi = 0; gi < incGlobs.length; gi++) {
              var gr = __globToRegex(incGlobs[gi]);
              if (gr && gr.test(effUrl)) { gOk = true; break; }
            }
            if (!gOk) return false;
          }
          if (Array.isArray(excGlobs) && excGlobs.length > 0) {
            for (var ge = 0; ge < excGlobs.length; ge++) {
              var ger = __globToRegex(excGlobs[ge]);
              if (ger && ger.test(effUrl)) return false;
            }
          }
          return true;
        };
      }

      if (!window.__atStorageListenersByExt) {
        window.__atStorageListenersByExt = {};
        window.__atMsgListenersByExt = {};
        window.__atPortListenersByExt = {};
        window.__atTabUpdatedListenersByExt = {};
        window.__atWebNavCommittedByExt = {};
        window.__atWebNavCompletedByExt = {};
        window.__atPortsById = {};
        window.__atPendingRuntimeReplies = {};
        window.__atSeenRelays = {};
        window.__atNotifyStorageChanged = function(extId, changesJson) {
          var list = window.__atStorageListenersByExt[extId];
          if (list && list.length) {
            try {
              var ch = JSON.parse(changesJson || '{}');
              for (var i = 0; i < list.length; i++) {
                try { list[i](ch, 'local'); } catch(e){}
              }
            } catch(e){}
          }
        };
        window.__atNotifyTabEvent = function(tabId, slotIndex, status, url, isActive) {
          var tabObj = { id: tabId, index: slotIndex, windowId: 1, active: Boolean(isActive), status: status, url: url };
          var chInfo = status === 'loading' ? { status: 'loading', url: url } : { status: 'complete' };
          Object.keys(window.__atTabUpdatedListenersByExt).forEach(function(eid) {
            var ls = window.__atTabUpdatedListenersByExt[eid] || [];
            for (var i = 0; i < ls.length; i++) {
              try { ls[i](tabId, chInfo, tabObj); } catch(_){}
            }
          });
          if (status === 'loading') {
            Object.keys(window.__atWebNavCommittedByExt).forEach(function(eid) {
              var ls = window.__atWebNavCommittedByExt[eid] || [];
              for (var i = 0; i < ls.length; i++) {
                try { ls[i]({ tabId: tabId, frameId: 0, url: url, timeStamp: Date.now() }); } catch(_){}
              }
            });
          } else if (status === 'complete') {
            Object.keys(window.__atWebNavCompletedByExt).forEach(function(eid) {
              var ls = window.__atWebNavCompletedByExt[eid] || [];
              for (var i = 0; i < ls.length; i++) {
                try { ls[i]({ tabId: tabId, frameId: 0, url: url, timeStamp: Date.now() }); } catch(_){}
              }
            });
          }
        };
        window.__atResolveRuntimeReply = function(extId, reqId, replyJson) {
          var map = window.__atPendingRuntimeReplies[extId];
          if (map && map[reqId]) {
            var fn = map[reqId];
            delete map[reqId];
            try {
              var parsed = (replyJson === undefined || replyJson === '' || replyJson === 'null') ? undefined : JSON.parse(replyJson);
              fn(parsed);
            } catch(e) { fn(undefined); }
          }
        };
        window.__atDispatchToContent = function(extId, reqId, msgJson, targetFrameId) {
          var B = window.__AT_EXT_BRIDGE__;
          if (typeof msgJson === 'undefined' && typeof reqId === 'string' && reqId.indexOf('{') === 0) {
            msgJson = reqId;
            reqId = '';
          }
          if (typeof targetFrameId === 'number' && targetFrameId >= 0 && window.__atFrameId !== targetFrameId) {
            return;
          }
          var msg = {};
          try { msg = JSON.parse(msgJson || '{}'); } catch(e){}
          if (msg && msg.__atPortOp) {
            var port = window.__atPortsById[msg.portId];
            if (msg.__atPortOp === 'post' && port && port.__msgListeners) {
              for (var p = 0; p < port.__msgListeners.length; p++) {
                try { port.__msgListeners[p](msg.payload, port); } catch(e){}
              }
            }
            return;
          }
          var list = window.__atMsgListenersByExt[extId];
          if (list && list.length) {
            var replied = false;
            var sendResp = function(rep) {
              if (replied || !reqId) return;
              replied = true;
              try {
                if (B && B.replyRuntimeMessage) {
                  B.replyRuntimeMessage(extId, -1, String(reqId), rep === undefined ? 'null' : JSON.stringify(rep));
                }
              } catch(_){}
            };
            for (var i = 0; i < list.length; i++) {
              try {
                var r = list[i](msg, { id: extId }, sendResp);
                if (r && typeof r.then === 'function') {
                  r.then(function(val){ if (val !== undefined) sendResp(val); }, function(){});
                }
              } catch(e){}
            }
          }
        };
        window.__atExecRelayScript = function(extId, jsCode, targetFrameId) {
          if (typeof targetFrameId === 'number' && targetFrameId > 0 && window.__atFrameId !== targetFrameId) {
            return;
          }
          try {
            (0, eval)(jsCode);
          } catch(e) {
            try {
              var B = window.__AT_EXT_BRIDGE__;
              B && B.logEvent && B.logEvent(extId, 'ERROR', 'Subframe scripting err: ' + (e && e.message || e));
            } catch(_){}
          }
        };
        window.addEventListener('message', function(ev) {
          var d = ev && ev.data;
          if (!d || !d.__atExtRelay) return;
          if (d.uid) {
            if (window.__atSeenRelays[d.uid]) return;
            window.__atSeenRelays[d.uid] = 1;
          }
          if (d.__atExtRelay === 'storage') window.__atNotifyStorageChanged(d.extId, d.a);
          else if (d.__atExtRelay === 'resolve') window.__atResolveRuntimeReply(d.extId, d.a, d.b);
          else if (d.__atExtRelay === 'contentMsg') window.__atDispatchToContent(d.extId, d.a, d.b, typeof d.f === 'number' ? d.f : -1);
          else if (d.__atExtRelay === 'execScript') window.__atExecRelayScript(d.extId, d.a, typeof d.f === 'number' ? d.f : -1);
          for (var i = 0; i < window.frames.length; i++) {
            try { window.frames[i].postMessage(d, '*'); } catch(e){}
          }
        });
      }

      if (!window.__atBuildChromeShim) {
        window.__atBuildChromeShim = function(extId, manifestObj, i18nMap, isBg) {
          var getB = function() { return window.__AT_EXT_BRIDGE__; };
          var msgListeners = window.__atMsgListenersByExt[extId] || (window.__atMsgListenersByExt[extId] = []);
          var portListeners = window.__atPortListenersByExt[extId] || (window.__atPortListenersByExt[extId] = []);
          var tabUpdListeners = window.__atTabUpdatedListenersByExt[extId] || (window.__atTabUpdatedListenersByExt[extId] = []);
          var wnCommittedListeners = window.__atWebNavCommittedByExt[extId] || (window.__atWebNavCommittedByExt[extId] = []);
          var wnCompletedListeners = window.__atWebNavCompletedByExt[extId] || (window.__atWebNavCompletedByExt[extId] = []);
          var installedListeners = [];
          var startupListeners = [];
          var installedFiredReason = null;
          var startupFired = false;
          var offscreenWaiters = [];
          var alarmListeners = [];
          var memSessionStore = {};
          var storageListeners = window.__atStorageListenersByExt[extId] || (window.__atStorageListenersByExt[extId] = []);
          var pendingReplies = window.__atPendingRuntimeReplies[extId] || (window.__atPendingRuntimeReplies[extId] = {});
          var reqSeq = 1;
          var portSeq = 1;

          var makeStorageArea = function() {
            return {
              get: function(keys, cb) {
                if (typeof keys === 'function') { cb = keys; keys = null; }
                if (keys === undefined) keys = null;
                var B = getB();
                var r = {};
                try {
                  var kArg = keys === null ? 'null' : JSON.stringify(keys);
                  r = JSON.parse((B && B.storageGet) ? B.storageGet(extId, kArg) : '{}');
                } catch(e){}
                if (typeof cb === 'function') setTimeout(function(){ try { cb(r); } catch(_){} }, 0);
                return Promise.resolve(r);
              },
              set: function(items, cb) {
                var B = getB();
                try {
                  if (B && B.storageSet) B.storageSet(extId, JSON.stringify(items || {}));
                } catch(e){}
                if (typeof cb === 'function') setTimeout(function(){ try { cb(); } catch(_){} }, 0);
                return Promise.resolve();
              },
              remove: function(keys, cb) {
                var B = getB();
                try {
                  var arr = Array.isArray(keys) ? keys : [keys];
                  if (B && B.storageRemove) B.storageRemove(extId, JSON.stringify(arr));
                } catch(e){}
                if (typeof cb === 'function') setTimeout(function(){ try { cb(); } catch(_){} }, 0);
                return Promise.resolve();
              },
              clear: function(cb) {
                var B = getB();
                try {
                  if (B && B.storageClear) B.storageClear(extId);
                } catch(e){}
                if (typeof cb === 'function') setTimeout(function(){ try { cb(); } catch(_){} }, 0);
                return Promise.resolve();
              },
              getBytesInUse: function(keys, cb) {
                if (typeof keys === 'function') cb = keys;
                if (typeof cb === 'function') setTimeout(function(){ try { cb(0); } catch(_){} }, 0);
                return Promise.resolve(0);
              }
            };
          };

          var sessionArea = {
            get: function(keys, cb) {
              if (typeof keys === 'function') { cb = keys; keys = null; }
              var r = {};
              if (keys == null) r = Object.assign({}, memSessionStore);
              else if (typeof keys === 'string') { if (keys in memSessionStore) r[keys] = memSessionStore[keys]; }
              else if (Array.isArray(keys)) keys.forEach(function(k){ if (k in memSessionStore) r[k] = memSessionStore[k]; });
              else if (typeof keys === 'object') Object.keys(keys).forEach(function(k){ r[k] = (k in memSessionStore) ? memSessionStore[k] : keys[k]; });
              if (typeof cb === 'function') setTimeout(function(){ try { cb(r); } catch(_){} }, 0);
              return Promise.resolve(r);
            },
            set: function(obj, cb) {
              Object.assign(memSessionStore, obj || {});
              if (typeof cb === 'function') setTimeout(function(){ try { cb(); } catch(_){} }, 0);
              return Promise.resolve();
            },
            remove: function(keys, cb) {
              (Array.isArray(keys) ? keys : [keys]).forEach(function(k){ delete memSessionStore[k]; });
              if (typeof cb === 'function') setTimeout(function(){ try { cb(); } catch(_){} }, 0);
              return Promise.resolve();
            },
            clear: function(cb) { memSessionStore = {}; if (typeof cb === 'function') cb(); return Promise.resolve(); }
          };

          var localArea = makeStorageArea();
          var syncArea = makeStorageArea();

          var sendMsg = function(a, b, c) {
            var B = getB();
            var msg = a;
            var cb = typeof b === 'function' ? b : (typeof c === 'function' ? c : undefined);
            if (typeof a === 'string' && arguments.length >= 2 && typeof b !== 'function') {
              msg = b;
              cb = typeof c === 'function' ? c : undefined;
            }
            var op = msg && (msg.type || msg.action || msg.cmd || '');
            var opUp = String(op).toUpperCase();
            if (opUp === 'KV_SET' || opUp === 'KV_GET') {
              var syncRes = undefined;
              try {
                var raw = (B && B.sendRuntimeMessage) ? B.sendRuntimeMessage(extId, JSON.stringify(msg || {})) : '{}';
                syncRes = JSON.parse(raw || '{}');
              } catch(e){}
              if (typeof cb === 'function') setTimeout(function(){ cb(syncRes); }, 0);
              return Promise.resolve(syncRes);
            }

            if (B && (B.dispatchRuntimeMessageFromFrame || B.dispatchRuntimeMessageAsync)) {
              var reqId = 'rm_' + extId + '_' + (reqSeq++) + '_' + Date.now();
              return new Promise(function(resolve) {
                var done = false;
                var pollTimer = null;
                var finish = function(val) {
                  if (done) return;
                  done = true;
                  if (pollTimer !== null) { clearInterval(pollTimer); pollTimer = null; }
                  delete pendingReplies[reqId];
                  resolve(val);
                  if (typeof cb === 'function') { try { cb(val); } catch(e){} }
                };
                pendingReplies[reqId] = finish;
                if (B.takeRuntimeReply) {
                  pollTimer = setInterval(function(){
                    if (done) return;
                    try {
                      var rep = B.takeRuntimeReply(reqId);
                      if (rep !== null && rep !== undefined) {
                        window.__atResolveRuntimeReply(extId, reqId, String(rep));
                      }
                    } catch(e){}
                  }, 40);
                }
                setTimeout(function(){ if (!done) finish(undefined); }, 45000);
                var payloadStr = JSON.stringify(msg === undefined ? {} : msg);
                if (B.dispatchRuntimeMessageFromFrame) {
                  B.dispatchRuntimeMessageFromFrame(extId, reqId, Number(window.__atFrameId || 0), String(location.href || ''), payloadStr);
                } else {
                  B.dispatchRuntimeMessageAsync(extId, reqId, payloadStr);
                }
              });
            }

            var res = undefined;
            try {
              var rawFallback = (B && B.sendRuntimeMessage) ? B.sendRuntimeMessage(extId, JSON.stringify(msg === undefined ? {} : msg)) : '{}';
              res = JSON.parse(rawFallback || '{}');
            } catch(e){}
            if (typeof cb === 'function') setTimeout(function(){ cb(res); }, 0);
            return Promise.resolve(res);
          };

          var dispatchMsgToBridge = function(B, id, payload) {
            if (B && B.dispatchRuntimeMessageFromFrame) {
              B.dispatchRuntimeMessageFromFrame(extId, id, Number(window.__atFrameId || 0), String(location.href || ''), payload);
            } else if (B && B.dispatchRuntimeMessageAsync) {
              B.dispatchRuntimeMessageAsync(extId, id, payload);
            }
          };

          var makeClientPort = function(opts) {
            var pId = 'port_' + extId + '_' + (portSeq++) + '_' + Date.now();
            var pName = (opts && opts.name) || 'port';
            var pListeners = [];
            var discListeners = [];
            var portObj = {
              name: pName,
              __msgListeners: pListeners,
              postMessage: function(m) {
                dispatchMsgToBridge(getB(), 'pm_' + (reqSeq++), JSON.stringify({ __atPortOp: 'post', portId: pId, portName: pName, payload: m }));
              },
              onMessage: { addListener: function(fn){ if (typeof fn === 'function') pListeners.push(fn); }, removeListener: function(fn){ var i = pListeners.indexOf(fn); if (i >= 0) pListeners.splice(i, 1); }, hasListener: function(fn){ return pListeners.indexOf(fn) >= 0; } },
              onDisconnect: { addListener: function(fn){ if (typeof fn === 'function') discListeners.push(fn); }, removeListener: function(){} },
              disconnect: function(){ delete window.__atPortsById[pId]; }
            };
            window.__atPortsById[pId] = portObj;
            dispatchMsgToBridge(getB(), 'pc_' + (reqSeq++), JSON.stringify({ __atPortOp: 'connect', portId: pId, portName: pName }));
            return portObj;
          };

          if (isBg) {
            window.__atFireOnInstalled = function(reason) {
              installedFiredReason = reason || 'install';
              for (var i = 0; i < installedListeners.length; i++) {
                try { installedListeners[i]({ reason: installedFiredReason }); } catch(e){}
              }
            };
            window.__atFireOnStartup = function() {
              startupFired = true;
              for (var i = 0; i < startupListeners.length; i++) {
                try { startupListeners[i](); } catch(e){}
              }
            };
            window.__atDispatchBgMessage = function(reqId, fromSlot, msgJson, fromFrameId, fromUrl, topUrl, activeSlotIdx, retryAttempt) {
              if (typeof fromFrameId === 'undefined') fromFrameId = 0;
              if (typeof fromUrl === 'undefined') fromUrl = '';
              if (typeof topUrl === 'undefined') topUrl = 'about:blank';
              if (typeof activeSlotIdx === 'undefined') activeSlotIdx = 0;
              var B = getB();
              var msg = JSON.parse(msgJson || '{}');
              var slotNum = Number(fromSlot) >= 0 ? Number(fromSlot) : Number(activeSlotIdx || 0);
              var frameOrigin = '';
              try { if (fromUrl) frameOrigin = new URL(fromUrl).origin; } catch(_){}
              var sender = {
                id: extId,
                frameId: Number(fromFrameId || 0),
                url: fromUrl || topUrl || undefined,
                origin: frameOrigin || undefined,
                tab: { id: 1000 + slotNum, index: slotNum, windowId: 1, active: slotNum === Number(activeSlotIdx), url: topUrl }
              };

              if (msg && msg.__atPortOp === 'connect') {
                if (portListeners.length === 0 && (retryAttempt || 0) < 15) {
                  setTimeout(function(){ window.__atDispatchBgMessage(reqId, fromSlot, msgJson, fromFrameId, fromUrl, topUrl, activeSlotIdx, (retryAttempt || 0) + 1); }, 100);
                  return;
                }
                var srvListeners = [];
                var srvPort = {
                  name: msg.portName || 'port',
                  sender: sender,
                  __msgListeners: srvListeners,
                  postMessage: function(m) {
                    var payloadStr = JSON.stringify({ __atPortOp: 'post', portId: msg.portId, payload: m });
                    if (B && B.sendTabMessageToFrameAsync && Number(fromSlot) >= 0) {
                      B.sendTabMessageToFrameAsync(extId, Number(fromSlot), Number(fromFrameId || 0), '', payloadStr);
                    } else if (B && B.sendTabMessage && Number(fromSlot) >= 0) {
                      B.sendTabMessage(extId, Number(fromSlot), payloadStr);
                    } else {
                      window.__atDispatchToContent(extId, '', payloadStr, -1);
                    }
                  },
                  onMessage: { addListener: function(fn){ if (typeof fn === 'function') srvListeners.push(fn); }, removeListener: function(){} },
                  onDisconnect: { addListener: function(){}, removeListener: function(){} },
                  disconnect: function(){ delete window.__atPortsById[msg.portId]; }
                };
                window.__atPortsById[msg.portId] = srvPort;
                for (var pi = 0; pi < portListeners.length; pi++) {
                  try { portListeners[pi](srvPort); } catch(e){}
                }
                if (B && B.replyRuntimeMessage) B.replyRuntimeMessage(extId, Number(fromSlot), String(reqId), 'null');
                return;
              }

              if (msg && msg.__atPortOp === 'post') {
                var pObj = window.__atPortsById[msg.portId];
                if (pObj && pObj.__msgListeners) {
                  for (var li = 0; li < pObj.__msgListeners.length; li++) {
                    try { pObj.__msgListeners[li](msg.payload, pObj); } catch(e){}
                  }
                }
                if (B && B.replyRuntimeMessage) B.replyRuntimeMessage(extId, Number(fromSlot), String(reqId), 'null');
                return;
              }

              var replied = false;
              var sendResponse = function(reply) {
                if (replied) return;
                replied = true;
                if (B && B.replyRuntimeMessage) {
                  var outJson = reply === undefined ? 'null' : JSON.stringify(reply);
                  B.replyRuntimeMessage(extId, Number(fromSlot), String(reqId), outJson);
                }
              };
              if (msgListeners.length === 0 && (retryAttempt || 0) < 20) {
                setTimeout(function(){ window.__atDispatchBgMessage(reqId, fromSlot, msgJson, fromFrameId, fromUrl, topUrl, activeSlotIdx, (retryAttempt || 0) + 1); }, 100);
                return;
              }
              var anyAsync = false;
              var promises = [];
              for (var i = 0; i < msgListeners.length; i++) {
                try {
                  var r = msgListeners[i](msg, sender, sendResponse);
                  if (r === true) anyAsync = true;
                  else if (r && typeof r.then === 'function') {
                    anyAsync = true;
                    promises.push(Promise.resolve(r).then(function(val){
                      if (val !== undefined && !replied) sendResponse(val);
                    }, function(){}));
                  }
                } catch(e) {
                  if (B && B.logEvent) B.logEvent(extId, 'ERROR', 'onMessage err: ' + (e && e.message || e));
                }
              }
              if (promises.length > 0) {
                Promise.all(promises).then(function(){
                  if (!replied) {
                    replied = true;
                    if (B && B.replyRuntimeMessage) B.replyRuntimeMessage(extId, Number(fromSlot), String(reqId), '__NO_HANDLER__');
                  }
                });
              } else if (!anyAsync && !replied) {
                replied = true;
                if (B && B.replyRuntimeMessage) B.replyRuntimeMessage(extId, Number(fromSlot), String(reqId), '__NO_HANDLER__');
              }
            };
          }

          var noopEv = function() {
            return { addListener: function(){}, removeListener: function(){}, hasListener: function(){ return false; } };
          };

          var getTabsList = function() {
            var B = getB();
            try {
              if (B && B.queryTabsJson) {
                var parsed = JSON.parse(B.queryTabsJson() || '[]');
                if (Array.isArray(parsed) && parsed.length > 0) return parsed;
              }
            } catch(_){}
            return [{ id: 1000, windowId: 1, index: 0, active: true, highlighted: true, status: 'complete', url: location.href }];
          };

          var getActiveTabId = function() {
            var arr = getTabsList();
            for (var i = 0; i < arr.length; i++) {
              if (arr[i].active) return arr[i].id;
            }
            return 1000;
          };

          var shim = {
            extension: {
              getURL: function(p) { return '$VIRTUAL_ASSET_ORIGIN/' + extId + '/' + String(p || '').replace(/^\/+/, ''); },
              inIncognitoContext: false,
              lastError: null
            },
            runtime: {
              id: extId,
              lastError: null,
              getURL: function(p) {
                return '$VIRTUAL_ASSET_ORIGIN/' + extId + '/' + String(p || '').replace(/^\/+/, '');
              },
              getManifest: function() { return manifestObj; },
              getContexts: function(filter, cb) {
                if (typeof filter === 'function') { cb = filter; filter = {}; }
                var B = getB();
                var res = [];
                try {
                  if (B && B.getContextsJson) res = JSON.parse(B.getContextsJson(extId, JSON.stringify(filter || {})) || '[]');
                } catch(_){}
                if (typeof cb === 'function') setTimeout(function(){ cb(res); }, 0);
                return Promise.resolve(res);
              },
              sendMessage: sendMsg,
              connect: makeClientPort,
              onConnect: { addListener: function(fn){ if (typeof fn === 'function') portListeners.push(fn); }, removeListener: function(){} },
              onConnectExternal: noopEv(),
              onMessage: {
                addListener: function(fn) { if (typeof fn === 'function' && msgListeners.indexOf(fn) === -1) msgListeners.push(fn); },
                removeListener: function(fn) { var i = msgListeners.indexOf(fn); if (i >= 0) msgListeners.splice(i, 1); },
                hasListener: function(fn) { return msgListeners.indexOf(fn) >= 0; }
              },
              onMessageExternal: noopEv(),
              onInstalled: {
                addListener: function(fn) {
                  if (typeof fn === 'function' && installedListeners.indexOf(fn) === -1) {
                    installedListeners.push(fn);
                    if (installedFiredReason) {
                      var reasonNow = installedFiredReason;
                      setTimeout(function(){ try { fn({ reason: reasonNow }); } catch(_){} }, 0);
                    }
                  }
                },
                removeListener: function(fn) { var i = installedListeners.indexOf(fn); if (i >= 0) installedListeners.splice(i, 1); },
                hasListener: function(fn) { return installedListeners.indexOf(fn) >= 0; }
              },
              onStartup: {
                addListener: function(fn) {
                  if (typeof fn === 'function' && startupListeners.indexOf(fn) === -1) {
                    startupListeners.push(fn);
                    if (startupFired) setTimeout(function(){ try { fn(); } catch(_){} }, 0);
                  }
                },
                removeListener: function(fn) { var i = startupListeners.indexOf(fn); if (i >= 0) startupListeners.splice(i, 1); },
                hasListener: function(fn) { return startupListeners.indexOf(fn) >= 0; }
              },
              onSuspend: noopEv(),
              onUpdateAvailable: noopEv(),
              getPlatformInfo: function(cb){ var r = { os: 'android', arch: 'arm', nacl_arch: 'arm' }; if (cb) cb(r); return Promise.resolve(r); },
              setUninstallURL: function(u, cb){ if (cb) cb(); return Promise.resolve(); },
              openOptionsPage: function(cb){ if (cb) cb(); return Promise.resolve(); },
              requestUpdateCheck: function(cb){ var r = { status: 'no_update' }; if (cb) cb('no_update'); return Promise.resolve(r); }
            },
            storage: {
              local: localArea,
              sync: syncArea,
              managed: localArea,
              session: sessionArea,
              onChanged: {
                addListener: function(fn) { if (typeof fn === 'function' && storageListeners.indexOf(fn) === -1) storageListeners.push(fn); },
                removeListener: function(fn) { var i = storageListeners.indexOf(fn); if (i >= 0) storageListeners.splice(i, 1); },
                hasListener: function(fn) { return storageListeners.indexOf(fn) >= 0; }
              }
            },
            offscreen: {
              Reason: { DOM_PARSER: 'DOM_PARSER', DOM_SCRAPING: 'DOM_SCRAPING', AUDIO_PLAYBACK: 'AUDIO_PLAYBACK', BLOBS: 'BLOBS', WORKERS: 'WORKERS', CLIPBOARD: 'CLIPBOARD', TESTING: 'TESTING' },
              hasDocument: function(cb) {
                var B = getB();
                var has = (B && B.hasOffscreen) ? Boolean(B.hasOffscreen(extId)) : false;
                if (typeof cb === 'function') cb(has);
                return Promise.resolve(has);
              },
              createDocument: function(opts, cb) {
                var B = getB();
                if (B && B.createOffscreen && opts && opts.url) B.createOffscreen(extId, String(opts.url));
                return new Promise(function(resolve){
                  setTimeout(function(){ if (typeof cb === 'function') cb(); resolve(); }, 450);
                });
              },
              closeDocument: function(cb) {
                var B = getB();
                if (B && B.closeOffscreen) B.closeOffscreen(extId);
                if (typeof cb === 'function') cb();
                return Promise.resolve();
              }
            },
            scripting: {
              executeScript: function(opts, cb) {
                var B = getB();
                var reqId = 'sc_' + extId + '_' + (reqSeq++) + '_' + Date.now();
                var tId = (opts && opts.target && opts.target.tabId) || getActiveTabId();
                var allF = Boolean(opts && opts.target && opts.target.allFrames);
                var frameIdsJ = JSON.stringify((opts && opts.target && opts.target.frameIds) || []);
                var fStr = (opts && typeof opts.func === 'function') ? opts.func.toString() : '';
                var argsJ = JSON.stringify((opts && opts.args) || []);
                var filesJ = JSON.stringify((opts && opts.files) || []);
                if (B && (B.executeScriptingTargeted || B.executeScripting)) {
                  return new Promise(function(resolve) {
                    var done = false;
                    var poll = null;
                    var finish = function(val) {
                      if (done) return;
                      done = true;
                      if (poll !== null) { clearInterval(poll); poll = null; }
                      delete pendingReplies[reqId];
                      var outArr = Array.isArray(val) ? val : [{ frameId: 0, result: val === undefined ? null : val }];
                      resolve(outArr);
                      if (typeof cb === 'function') try { cb(outArr); } catch(_){}
                    };
                    pendingReplies[reqId] = finish;
                    if (B.takeRuntimeReply) {
                      poll = setInterval(function(){
                        if (done) return;
                        try {
                          var rep = B.takeRuntimeReply(reqId);
                          if (rep !== null && rep !== undefined) {
                            window.__atResolveRuntimeReply(extId, reqId, String(rep));
                          }
                        } catch(_){}
                      }, 35);
                    }
                    setTimeout(function(){ if (!done) finish([{ frameId: 0, result: null }]); }, 4000);
                    if (B.executeScriptingTargeted) {
                      B.executeScriptingTargeted(extId, reqId, Number(tId), allF, frameIdsJ, fStr, argsJ, filesJ);
                    } else {
                      B.executeScripting(extId, reqId, Number(tId), allF, fStr, argsJ, filesJ);
                    }
                  });
                }
                var out = [{ frameId: 0, result: null }];
                if (typeof cb === 'function') cb(out);
                return Promise.resolve(out);
              },
              insertCSS: function(o, cb){
                var B = getB();
                var tId = (o && o.target && o.target.tabId) || getActiveTabId();
                var allF = Boolean(o && o.target && o.target.allFrames);
                var frameIdsJ = JSON.stringify((o && o.target && o.target.frameIds) || []);
                var cssStr = (o && o.css) ? String(o.css) : '';
                var filesJ = JSON.stringify((o && o.files) || []);
                if (B && B.scriptingInsertCss) {
                  B.scriptingInsertCss(extId, Number(tId), allF, frameIdsJ, cssStr, filesJ);
                }
                if (typeof cb === 'function') cb();
                return Promise.resolve();
              },
              removeCSS: function(o, cb){ if (typeof cb === 'function') cb(); return Promise.resolve(); },
              registerContentScripts: function(scripts, cb){
                var B = getB();
                if (B && B.scriptingManageContentScripts) B.scriptingManageContentScripts(extId, 'register', JSON.stringify(scripts || []));
                if (cb) cb();
                return Promise.resolve();
              },
              updateContentScripts: function(scripts, cb){
                var B = getB();
                if (B && B.scriptingManageContentScripts) B.scriptingManageContentScripts(extId, 'update', JSON.stringify(scripts || []));
                if (cb) cb();
                return Promise.resolve();
              },
              getRegisteredContentScripts: function(filter, cb){
                if (typeof filter === 'function') { cb = filter; filter = {}; }
                var B = getB();
                var arr = [];
                try {
                  if (B && B.scriptingManageContentScripts) arr = JSON.parse(B.scriptingManageContentScripts(extId, 'get', JSON.stringify(filter || {})) || '[]');
                } catch(_){}
                if (cb) cb(arr);
                return Promise.resolve(arr);
              },
              unregisterContentScripts: function(filter, cb){
                if (typeof filter === 'function') { cb = filter; filter = {}; }
                var B = getB();
                if (B && B.scriptingManageContentScripts) B.scriptingManageContentScripts(extId, 'unregister', JSON.stringify(filter || {}));
                if (cb) cb();
                return Promise.resolve();
              }
            },
            alarms: {
              create: function(name, info){
                if (typeof name === 'object') { info = name; name = ''; }
                var delayMs = ((info && (info.delayInMinutes || info.periodInMinutes)) || 1) * 60000;
                if (delayMs > 0 && delayMs <= 60000) {
                  setTimeout(function(){
                    for (var i = 0; i < alarmListeners.length; i++) {
                      try { alarmListeners[i]({ name: name || 'alarm', scheduledTime: Date.now() }); } catch(e){}
                    }
                  }, Math.min(delayMs, 5000));
                }
              },
              get: function(n, cb){ if (typeof n === 'function') cb = n; if (cb) cb(null); return Promise.resolve(null); },
              getAll: function(cb){ if (cb) cb([]); return Promise.resolve([]); },
              clear: function(n, cb){ if (typeof n === 'function') cb = n; if (cb) cb(true); return Promise.resolve(true); },
              clearAll: function(cb){ if (cb) cb(true); return Promise.resolve(true); },
              onAlarm: { addListener: function(fn){ if (typeof fn === 'function') alarmListeners.push(fn); }, removeListener: function(){} }
            },
            permissions: {
              contains: function(p, cb) { if (typeof cb === 'function') cb(true); return Promise.resolve(true); },
              request: function(p, cb) { if (typeof cb === 'function') cb(true); return Promise.resolve(true); },
              getAll: function(cb) { var r = { origins: ['<all_urls>'], permissions: ['storage'] }; if (typeof cb === 'function') cb(r); return Promise.resolve(r); },
              remove: function(p, cb) { if (typeof cb === 'function') cb(true); return Promise.resolve(true); },
              onAdded: noopEv(),
              onRemoved: noopEv()
            },
            i18n: {
              getMessage: function(k, subs) {
                var val = (i18nMap && i18nMap[k]) || k;
                if (typeof subs === 'string' || typeof subs === 'number') {
                  val = val.replace('${'$'}1', String(subs));
                } else if (Array.isArray(subs)) {
                  for (var i = 0; i < subs.length; i++) {
                    val = val.replace('${'$'}' + (i + 1), String(subs[i]));
                  }
                }
                return val;
              },
              getUILanguage: function() { return (navigator.language || 'en-US'); },
              getAcceptLanguages: function(cb){ var r = [navigator.language || 'en-US', 'en']; if (typeof cb === 'function') cb(r); return Promise.resolve(r); }
            },
            action: {
              setBadgeText: function(o, cb){ if (typeof o === 'function') cb = o; if (typeof cb === 'function') cb(); return Promise.resolve(); },
              setBadgeBackgroundColor: function(o, cb){ if (typeof o === 'function') cb = o; if (typeof cb === 'function') cb(); return Promise.resolve(); },
              setBadgeTextColor: function(o, cb){ if (typeof o === 'function') cb = o; if (typeof cb === 'function') cb(); return Promise.resolve(); },
              setIcon: function(o, cb){ if (typeof o === 'function') cb = o; if (typeof cb === 'function') cb(); return Promise.resolve(); },
              setTitle: function(o, cb){ if (typeof o === 'function') cb = o; if (typeof cb === 'function') cb(); return Promise.resolve(); },
              setPopup: function(o, cb){ if (typeof o === 'function') cb = o; if (typeof cb === 'function') cb(); return Promise.resolve(); },
              getPopup: function(o, cb){ if (typeof o === 'function') cb = o; if (typeof cb === 'function') cb(''); return Promise.resolve(''); },
              openPopup: function(o, cb){ if (typeof o === 'function') cb = o; if (typeof cb === 'function') cb(); return Promise.resolve(); },
              getBadgeText: function(o, cb){ if (typeof o === 'function') cb = o; if (typeof cb === 'function') cb(''); return Promise.resolve(''); },
              enable: function(id, cb){ if (typeof id === 'function') cb = id; if (typeof cb === 'function') cb(); return Promise.resolve(); },
              disable: function(id, cb){ if (typeof id === 'function') cb = id; if (typeof cb === 'function') cb(); return Promise.resolve(); },
              onClicked: noopEv()
            },
            tabs: {
              query: function(q, cb){
                if (typeof q === 'function') { cb = q; q = {}; }
                var arr = getTabsList();
                if (q && typeof q === 'object' && !Array.isArray(q)) {
                  arr = arr.filter(function(t) {
                    if (typeof q.active === 'boolean' && Boolean(t.active) !== q.active) return false;
                    if (typeof q.index === 'number' && t.index !== q.index) return false;
                    if (typeof q.status === 'string' && t.status !== q.status) return false;
                    if (q.url) {
                      var pats = Array.isArray(q.url) ? q.url : [q.url];
                      if (!window.__atMatchesRule(t.url, pats, [], false, [], [])) return false;
                    }
                    return true;
                  });
                }
                if (typeof cb === 'function') cb(arr);
                return Promise.resolve(arr);
              },
              get: function(tabId, cb){
                var arr = getTabsList();
                var found = null;
                for (var i = 0; i < arr.length; i++) {
                  if (arr[i].id === Number(tabId)) { found = arr[i]; break; }
                }
                var t = found || { id: Number(tabId) || 1000, active: true, url: location.href };
                if (typeof cb === 'function') cb(t);
                return Promise.resolve(t);
              },
              captureVisibleTab: function(winId, opts, cb) {
                if (typeof winId === 'function') { cb = winId; opts = {}; winId = 1; }
                else if (typeof opts === 'function') { cb = opts; opts = typeof winId === 'object' ? winId : {}; }
                var B = getB();
                var reqId = 'cap_' + extId + '_' + (reqSeq++) + '_' + Date.now();
                var tId = getActiveTabId();
                var fmt = (opts && opts.format) || 'png';
                var qual = (opts && typeof opts.quality === 'number') ? opts.quality : 92;
                if (B && B.captureVisibleTab) {
                  return new Promise(function(resolve) {
                    var done = false;
                    var poll = null;
                    var finish = function(val) {
                      if (done) return;
                      done = true;
                      if (poll !== null) { clearInterval(poll); poll = null; }
                      delete pendingReplies[reqId];
                      resolve(val || '');
                      if (cb) try { cb(val || ''); } catch(_){}
                    };
                    pendingReplies[reqId] = finish;
                    if (B.takeRuntimeReply) {
                      poll = setInterval(function(){
                        if (done) return;
                        try {
                          var rep = B.takeRuntimeReply(reqId);
                          if (rep !== null && rep !== undefined) {
                            window.__atResolveRuntimeReply(extId, reqId, String(rep));
                          }
                        } catch(_){}
                      }, 40);
                    }
                    setTimeout(function(){ if (!done) finish(''); }, 5000);
                    B.captureVisibleTab(extId, reqId, tId, fmt, qual);
                  });
                }
                if (cb) cb('');
                return Promise.resolve('');
              },
              sendMessage: function(tabId, msg, optsOrCb, maybeCb){
                var B = getB();
                var sIdx = Number(tabId) >= 1000 ? (Number(tabId) - 1000) % 4 : 0;
                var cb = typeof optsOrCb === 'function' ? optsOrCb : (typeof maybeCb === 'function' ? maybeCb : null);
                var frameId = (optsOrCb && typeof optsOrCb === 'object' && typeof optsOrCb.frameId === 'number') ? optsOrCb.frameId : -1;
                var reqId = 'tm_' + extId + '_' + (reqSeq++) + '_' + Date.now();
                if (B && (B.sendTabMessageToFrameAsync || B.sendTabMessageAsync)) {
                  return new Promise(function(resolve) {
                    var done = false;
                    var poll = null;
                    var finish = function(val) {
                      if (done) return;
                      done = true;
                      if (poll !== null) { clearInterval(poll); poll = null; }
                      delete pendingReplies[reqId];
                      resolve(val);
                      if (cb) try { cb(val); } catch(_){}
                    };
                    pendingReplies[reqId] = finish;
                    if (B.takeRuntimeReply) {
                      poll = setInterval(function(){
                        if (done) return;
                        try {
                          var rep = B.takeRuntimeReply(reqId);
                          if (rep !== null && rep !== undefined) {
                            window.__atResolveRuntimeReply(extId, reqId, String(rep));
                          }
                        } catch(_){}
                      }, 40);
                    }
                    setTimeout(function(){ if (!done) finish(undefined); }, 6000);
                    var mStr = JSON.stringify(msg === undefined ? {} : msg);
                    if (B.sendTabMessageToFrameAsync) {
                      B.sendTabMessageToFrameAsync(extId, sIdx, frameId, reqId, mStr);
                    } else {
                      B.sendTabMessageAsync(extId, sIdx, reqId, mStr);
                    }
                  });
                }
                if (B && B.sendTabMessage) B.sendTabMessage(extId, sIdx, JSON.stringify(msg || {}));
                if (cb) cb({});
                return Promise.resolve({});
              },
              executeScript: function(tabId, details, cb){
                var B = getB();
                if (typeof tabId === 'object') { cb = details; details = tabId; tabId = getActiveTabId(); }
                var filesJ = details && details.file ? JSON.stringify([details.file]) : '[]';
                var funcStr = details && details.code ? ('function(){ ' + details.code + ' }') : '';
                if (B && B.executeScriptingTargeted) {
                  var fIds = (details && typeof details.frameId === 'number') ? JSON.stringify([details.frameId]) : '[]';
                  B.executeScriptingTargeted(extId, 'ts_' + (reqSeq++), Number(tabId) || 1000, Boolean(details && details.allFrames), fIds, funcStr, '[]', filesJ);
                } else if (B && B.executeScripting) {
                  B.executeScripting(extId, 'ts_' + (reqSeq++), Number(tabId) || 1000, Boolean(details && details.allFrames), funcStr, '[]', filesJ);
                }
                var out = [null];
                if (typeof cb === 'function') cb(out);
                return Promise.resolve(out);
              },
              insertCSS: function(a, b, cb){
                if (typeof a === 'object') { cb = b; b = a; a = getActiveTabId(); }
                if (typeof b === 'function') { cb = b; b = {}; }
                var B = getB();
                if (B && B.scriptingInsertCss && b) {
                  var fIds = typeof b.frameId === 'number' ? JSON.stringify([b.frameId]) : '[]';
                  var fFiles = b.file ? JSON.stringify([b.file]) : '[]';
                  B.scriptingInsertCss(extId, Number(a) || getActiveTabId(), Boolean(b.allFrames), fIds, String(b.code || ''), fFiles);
                }
                if (typeof cb === 'function') cb();
                return Promise.resolve();
              },
              create: function(opts, cb){ var t = { id: 1000, url: (opts && opts.url) || 'about:blank', active: true }; if (typeof cb === 'function') cb(t); return Promise.resolve(t); },
              update: function(id, opts, cb){ if (typeof id === 'object') { cb = opts; opts = id; id = 1000; } var t = { id: id || 1000, url: (opts && opts.url) || location.href, active: true }; if (typeof cb === 'function') cb(t); return Promise.resolve(t); },
              remove: function(id, cb){ if (typeof cb === 'function') cb(); return Promise.resolve(); },
              reload: function(id, opts, cb){ if (typeof id === 'function') cb = id; else if (typeof opts === 'function') cb = opts; if (typeof cb === 'function') cb(); return Promise.resolve(); },
              onUpdated: {
                addListener: function(fn){ if (typeof fn === 'function' && tabUpdListeners.indexOf(fn) === -1) tabUpdListeners.push(fn); },
                removeListener: function(fn){ var i = tabUpdListeners.indexOf(fn); if (i >= 0) tabUpdListeners.splice(i, 1); },
                hasListener: function(fn){ return tabUpdListeners.indexOf(fn) >= 0; }
              },
              onRemoved: noopEv(),
              onCreated: noopEv(),
              onActivated: noopEv(),
              onReplaced: noopEv()
            },
            windows: {
              getCurrent: function(o, cb){ if (typeof o === 'function') cb = o; var w = { id: 1, focused: true }; if (typeof cb === 'function') cb(w); return Promise.resolve(w); },
              getLastFocused: function(o, cb){ if (typeof o === 'function') cb = o; var w = { id: 1, focused: true }; if (typeof cb === 'function') cb(w); return Promise.resolve(w); },
              getAll: function(o, cb){ if (typeof o === 'function') cb = o; var a = [{ id: 1, focused: true }]; if (typeof cb === 'function') cb(a); return Promise.resolve(a); },
              onFocusChanged: noopEv()
            },
            notifications: {
              create: function(a, b, c){ var cb = typeof b === 'function' ? b : (typeof c === 'function' ? c : null); if (typeof cb === 'function') cb('n1'); return Promise.resolve('n1'); },
              clear: function(id, cb){ if (typeof cb === 'function') cb(true); return Promise.resolve(true); },
              onClicked: noopEv()
            },
            contextMenus: {
              create: function(o, cb){ if (typeof cb === 'function') cb(); return 'm1'; },
              update: function(id, p, cb){ if (typeof cb === 'function') cb(); return Promise.resolve(); },
              remove: function(id, cb){ if (typeof cb === 'function') cb(); return Promise.resolve(); },
              removeAll: function(cb){ if (typeof cb === 'function') cb(); return Promise.resolve(); },
              onClicked: noopEv()
            },
            cookies: {
              get: function(d, cb){ if (typeof cb === 'function') cb(null); return Promise.resolve(null); },
              getAll: function(d, cb){ if (typeof cb === 'function') cb([]); return Promise.resolve([]); },
              set: function(d, cb){ if (typeof cb === 'function') cb(null); return Promise.resolve(null); },
              remove: function(d, cb){ if (typeof cb === 'function') cb(null); return Promise.resolve(null); },
              onChanged: noopEv()
            },
            management: {
              getSelf: function(cb){ var m = { id: extId, name: manifestObj.name || 'Extension', version: manifestObj.version || '1.0', enabled: true, installType: 'normal' }; if (typeof cb === 'function') cb(m); return Promise.resolve(m); },
              getAll: function(cb){ if (typeof cb === 'function') cb([]); return Promise.resolve([]); }
            },
            webRequest: {
              onBeforeRequest: noopEv(),
              onBeforeSendHeaders: noopEv(),
              onHeadersReceived: noopEv(),
              onCompleted: noopEv(),
              onErrorOccurred: noopEv()
            },
            webNavigation: {
              onBeforeNavigate: noopEv(),
              onCommitted: {
                addListener: function(fn){ if (typeof fn === 'function' && wnCommittedListeners.indexOf(fn) === -1) wnCommittedListeners.push(fn); },
                removeListener: function(fn){ var i = wnCommittedListeners.indexOf(fn); if (i >= 0) wnCommittedListeners.splice(i, 1); },
                hasListener: function(fn){ return wnCommittedListeners.indexOf(fn) >= 0; }
              },
              onCompleted: {
                addListener: function(fn){ if (typeof fn === 'function' && wnCompletedListeners.indexOf(fn) === -1) wnCompletedListeners.push(fn); },
                removeListener: function(fn){ var i = wnCompletedListeners.indexOf(fn); if (i >= 0) wnCompletedListeners.splice(i, 1); },
                hasListener: function(fn){ return wnCompletedListeners.indexOf(fn) >= 0; }
              },
              onDOMContentLoaded: noopEv(),
              getAllFrames: function(d, cb){
                var B = getB();
                var tId = (d && d.tabId) ? Number(d.tabId) : getActiveTabId();
                var res = [];
                try {
                  if (B && B.getTabFramesJson) res = JSON.parse(B.getTabFramesJson(tId) || '[]');
                } catch(_){}
                if (!Array.isArray(res) || res.length === 0) res = [{ frameId: 0, parentFrameId: -1, url: location.href, errorOccurred: false }];
                if (typeof cb === 'function') cb(res);
                return Promise.resolve(res);
              }
            },
            declarativeNetRequest: {
              RuleActionType: { BLOCK: 'block', REDIRECT: 'redirect', ALLOW: 'allow', UPGRADE_SCHEME: 'upgradeScheme', MODIFY_HEADERS: 'modifyHeaders', ALLOW_ALL_REQUESTS: 'allowAllRequests' },
              ResourceType: { MAIN_FRAME: 'main_frame', SUB_FRAME: 'sub_frame', STYLESHEET: 'stylesheet', SCRIPT: 'script', IMAGE: 'image', FONT: 'font', OBJECT: 'object', XMLHTTPREQUEST: 'xmlhttprequest', PING: 'ping', MEDIA: 'media', WEBSOCKET: 'websocket', OTHER: 'other' },
              updateDynamicRules: function(o, cb){
                var B = getB();
                if (B && B.dnrManageRules) B.dnrManageRules(extId, 'dynamic', 'update', JSON.stringify(o || {}));
                if (typeof cb === 'function') cb();
                return Promise.resolve();
              },
              getDynamicRules: function(f, cb){
                if (typeof f === 'function') cb = f;
                var B = getB();
                var res = [];
                try { if (B && B.dnrManageRules) res = JSON.parse(B.dnrManageRules(extId, 'dynamic', 'get', '{}') || '[]'); } catch(_){}
                if (typeof cb === 'function') cb(res);
                return Promise.resolve(res);
              },
              updateSessionRules: function(o, cb){
                var B = getB();
                if (B && B.dnrManageRules) B.dnrManageRules(extId, 'session', 'update', JSON.stringify(o || {}));
                if (typeof cb === 'function') cb();
                return Promise.resolve();
              },
              getSessionRules: function(f, cb){
                if (typeof f === 'function') cb = f;
                var B = getB();
                var res = [];
                try { if (B && B.dnrManageRules) res = JSON.parse(B.dnrManageRules(extId, 'session', 'get', '{}') || '[]'); } catch(_){}
                if (typeof cb === 'function') cb(res);
                return Promise.resolve(res);
              },
              updateEnabledRulesets: function(o, cb){ if (typeof cb === 'function') cb(); return Promise.resolve(); },
              getEnabledRulesets: function(cb){ if (typeof cb === 'function') cb([]); return Promise.resolve([]); },
              isRegexSupported: function(o, cb){ var r = { isSupported: true }; if (typeof cb === 'function') cb(r); return Promise.resolve(r); }
            }
          };
          shim.browserAction = shim.action;
          if (isBg || location.origin === '$VIRTUAL_ASSET_ORIGIN') {
            if (!window.chrome || typeof window.chrome !== 'object') window.chrome = {};
            try { Object.assign(window.chrome, shim); } catch(_) { window.chrome = shim; }
            if (!window.browser || typeof window.browser !== 'object') window.browser = {};
            try { Object.assign(window.browser, shim); } catch(_) { window.browser = shim; }
          }
          return shim;
        };
      }
    """.trimIndent()
  }

  private fun loadI18nMessages(ext: InstalledExtension): JSONObject {
    val out = JSONObject()
    val locale = ext.manifestJson.let { raw ->
      runCatching { JSONObject(raw).optString("default_locale") }.getOrDefault("")
    }.ifBlank { "en" }
    val candidates = listOf("_locales/$locale/messages.json", "_locales/en/messages.json")
    for (rel in candidates) {
      val txt = readTextAsset(ext.id, rel) ?: continue
      val parsed = runCatching { JSONObject(txt) }.getOrNull() ?: continue
      val it = parsed.keys()
      while (it.hasNext()) {
        val k = it.next()
        val msg = parsed.optJSONObject(k)?.optString("message").orEmpty()
        if (msg.isNotEmpty()) out.put(k, msg)
      }
      if (out.length() > 0) break
    }
    return out
  }

  private fun unzipSafely(rawBytes: ByteArray, zipOffset: Int, targetDir: File) {
    val canonicalTarget = targetDir.canonicalPath + File.separator
    ZipInputStream(ByteArrayInputStream(rawBytes, zipOffset, rawBytes.size - zipOffset)).use { zis ->
      var entry = zis.nextEntry
      while (entry != null) {
        val cleanName = entry.name.replace('\\', '/').trimStart('/')
        if (cleanName.isNotEmpty()) {
          val outFile = File(targetDir, cleanName)
          val canonicalOut = outFile.canonicalPath
          if (!canonicalOut.startsWith(canonicalTarget) && canonicalOut != targetDir.canonicalPath) {
            error("Unsafe path inside extension archive: $cleanName")
          }
          if (entry.isDirectory) {
            outFile.mkdirs()
          } else {
            outFile.parentFile?.mkdirs()
            outFile.outputStream().use { zis.copyTo(it) }
          }
        }
        zis.closeEntry()
        entry = zis.nextEntry
      }
    }
  }

  private fun copyDirectoryContents(srcDir: File, destDir: File) {
    val canonicalSrc = srcDir.canonicalPath + File.separator
    srcDir.walkTopDown().forEach { item ->
      if (item == srcDir) return@forEach
      val rel = item.canonicalPath.removePrefix(canonicalSrc)
      val out = File(destDir, rel)
      if (item.isDirectory) {
        out.mkdirs()
      } else {
        out.parentFile?.mkdirs()
        item.inputStream().use { inp -> out.outputStream().use { outp -> inp.copyTo(outp) } }
      }
    }
  }

  private fun deriveExtensionId(manifest: JSONObject, name: String): String {
    val keySeed = manifest.optString("key").ifBlank { name.trim().lowercase(Locale.US) }
    val digest = MessageDigest.getInstance("SHA-256").digest(keySeed.toByteArray(Charsets.UTF_8))
    val hex = digest.take(6).joinToString("") { "%02x".format(it) }
    val slug =
      name
        .lowercase(Locale.US)
        .replace(Regex("[^a-z0-9]+"), "_")
        .trim('_')
        .take(14)
        .ifBlank { "ext" }
    return "${slug}_${hex}"
  }

  private fun findManifestFile(dir: File): File? {
    val direct = File(dir, "manifest.json")
    if (direct.exists()) return direct
    return dir.walkTopDown().maxDepth(3).firstOrNull { it.isFile && it.name == "manifest.json" }
  }

  private fun cleanRelativePath(raw: String): String =
    raw.trim().replace('\\', '/').trimStart('/').removePrefix("./")

  private fun sanitizeJsLineSeparators(js: String): String =
    js.removePrefix("\uFEFF").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

  private fun safeInlineScript(js: String): String =
    js.replace("</script", "<\\/script", ignoreCase = true)

  private fun injectHeadTag(html: String, tag: String): String {
    val headMatch = Regex("<head(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE).find(html)
    return if (headMatch != null) {
      html.replaceRange(headMatch.range, "${headMatch.value}$tag")
    } else {
      "$tag$html"
    }
  }

  private fun computeDirStats(dir: File): Pair<Int, Long> {
    if (!dir.exists()) return 0 to 0L
    var count = 0
    var bytes = 0L
    dir.walkTopDown().filter { it.isFile && it.name != "storage_local.json" }.forEach {
      count++
      bytes += it.length()
    }
    return count to bytes
  }

  private fun guessMimeType(path: String): String {
    val clean = path.substringBefore('?').substringBefore('#').lowercase(Locale.US)
    return when {
      clean.endsWith(".js") || clean.endsWith(".mjs") -> "application/javascript"
      clean.endsWith(".css") -> "text/css"
      clean.endsWith(".html") || clean.endsWith(".htm") -> "text/html"
      clean.endsWith(".json") -> "application/json"
      clean.endsWith(".wasm") -> "application/wasm"
      clean.endsWith(".onnx") || clean.endsWith(".ort") || clean.endsWith(".tflite") ->
        "application/octet-stream"
      clean.endsWith(".png") -> "image/png"
      clean.endsWith(".jpg") || clean.endsWith(".jpeg") -> "image/jpeg"
      clean.endsWith(".svg") -> "image/svg+xml"
      clean.endsWith(".woff2") -> "font/woff2"
      clean.endsWith(".woff") -> "font/woff"
      clean.endsWith(".ttf") -> "font/ttf"
      clean.endsWith(".gif") -> "image/gif"
      clean.endsWith(".webp") -> "image/webp"
      clean.endsWith(".txt") -> "text/plain"
      else -> "application/octet-stream"
    }
  }

  private fun jsonToList(arr: JSONArray?): List<String> {
    if (arr == null) return emptyList()
    val out = mutableListOf<String>()
    for (i in 0 until arr.length()) {
      val s = arr.optString(i)
      if (s.isNotBlank()) out.add(s)
    }
    return out
  }

  private fun parseRules(arr: JSONArray?): List<ContentScriptRule> {
    if (arr == null) return emptyList()
    val out = mutableListOf<ContentScriptRule>()
    for (i in 0 until arr.length()) {
      val obj = arr.optJSONObject(i) ?: continue
      out.add(
        ContentScriptRule(
          matches = jsonToList(obj.optJSONArray("matches")),
          excludeMatches = jsonToList(obj.optJSONArray("excludeMatches")),
          jsFiles = jsonToList(obj.optJSONArray("jsFiles")),
          cssFiles = jsonToList(obj.optJSONArray("cssFiles")),
          runAt = obj.optString("runAt", "document_idle"),
          allFrames = obj.optBoolean("allFrames", false),
          matchAboutBlank = obj.optBoolean("matchAboutBlank", false),
          includeGlobs = jsonToList(obj.optJSONArray("includeGlobs")),
          excludeGlobs = jsonToList(obj.optJSONArray("excludeGlobs")),
        )
      )
    }
    return out
  }

  private fun parseDnrRulesFromManifest(rootDir: File, manifest: JSONObject): List<DnrQueryRedirectRule> {
    val dnrObj = manifest.optJSONObject("declarative_net_request") ?: return emptyList()
    val resources = dnrObj.optJSONArray("rule_resources") ?: return emptyList()
    val out = mutableListOf<DnrQueryRedirectRule>()
    val canonicalRoot = rootDir.canonicalPath + File.separator
    for (i in 0 until resources.length()) {
      val resObj = resources.optJSONObject(i) ?: continue
      if (!resObj.optBoolean("enabled", true)) continue
      val relPath = cleanRelativePath(resObj.optString("path"))
      if (relPath.isBlank()) continue
      val rulesFile = File(rootDir, relPath)
      if (!rulesFile.exists() || !rulesFile.isFile) continue
      if (!rulesFile.canonicalPath.startsWith(canonicalRoot)) continue
      val rulesArr = runCatching { JSONArray(rulesFile.readText(Charsets.UTF_8)) }.getOrNull() ?: continue
      for (j in 0 until rulesArr.length()) {
        val rule = rulesArr.optJSONObject(j) ?: continue
        val action = rule.optJSONObject("action") ?: continue
        if (!action.optString("type").equals("redirect", ignoreCase = true)) continue
        val paramsArr =
          action.optJSONObject("redirect")
            ?.optJSONObject("transform")
            ?.optJSONObject("queryTransform")
            ?.optJSONArray("addOrReplaceParams")
            ?: continue
        val qParams = LinkedHashMap<String, String>()
        for (k in 0 until paramsArr.length()) {
          val pObj = paramsArr.optJSONObject(k) ?: continue
          val pKey = pObj.optString("key")
          val pVal = pObj.optString("value")
          if (pKey.isNotBlank()) qParams[pKey] = pVal
        }
        if (qParams.isEmpty()) continue
        val cond = rule.optJSONObject("condition") ?: continue
        val regexFilter =
          cond.optString("regexFilter").ifBlank {
            val urlFilter = cond.optString("urlFilter")
            if (urlFilter.isNotBlank()) convertDnrUrlFilterToRegex(urlFilter) else ""
          }
        if (regexFilter.isBlank()) continue
        val resourceTypes = jsonToList(cond.optJSONArray("resourceTypes"))
        out.add(DnrQueryRedirectRule(regexFilter, resourceTypes, qParams))
      }
    }
    return out
  }

  private fun parseDnrRules(arr: JSONArray?): List<DnrQueryRedirectRule> {
    if (arr == null) return emptyList()
    val out = mutableListOf<DnrQueryRedirectRule>()
    for (i in 0 until arr.length()) {
      val obj = arr.optJSONObject(i) ?: continue
      val regexFilter = obj.optString("regexFilter")
      if (regexFilter.isBlank()) continue
      val resourceTypes = jsonToList(obj.optJSONArray("resourceTypes"))
      val qpObj = obj.optJSONObject("queryParams")
      val qParams = LinkedHashMap<String, String>()
      if (qpObj != null) {
        val keys = qpObj.keys()
        while (keys.hasNext()) {
          val k = keys.next()
          qParams[k] = qpObj.optString(k)
        }
      }
      if (qParams.isNotEmpty()) {
        out.add(DnrQueryRedirectRule(regexFilter, resourceTypes, qParams))
      }
    }
    return out
  }

  private fun convertDnrUrlFilterToRegex(rawFilter: String): String {
    var f = rawFilter.trim()
    val anchorStartHost = f.startsWith("||")
    val anchorStart = !anchorStartHost && f.startsWith("|")
    val anchorEnd = f.endsWith("|")
    if (anchorStartHost) f = f.removePrefix("||")
    else if (anchorStart) f = f.removePrefix("|")
    if (anchorEnd && f.isNotEmpty()) f = f.dropLast(1)

    val body = buildString {
      for (ch in f) {
        when (ch) {
          '*' -> append(".*")
          '^' -> append("(?:[^a-zA-Z0-9_.%-]|$)")
          else -> append(Regex.escape(ch.toString()))
        }
      }
    }
    val prefix =
      when {
        anchorStartHost -> "^https?://(?:[^/]+\\.)?"
        anchorStart -> "^"
        else -> ""
      }
    val suffix = if (anchorEnd) "$" else ""
    return "$prefix$body$suffix"
  }
}
