package com.example.engine

import android.webkit.JavascriptInterface
import org.json.JSONObject

class ExtensionJsBridge(
  private val tabIndex: Int,
  private val extensionManager: ExtensionManager,
) {
  @JavascriptInterface
  fun storageGet(extId: String, keysJson: String): String {
    return extensionManager.storageGet(extId, keysJson)
  }

  @JavascriptInterface
  fun storageSet(extId: String, itemsJson: String) {
    extensionManager.storageSet(extId, itemsJson)
  }

  @JavascriptInterface
  fun storageRemove(extId: String, keysJson: String) {
    extensionManager.storageRemove(extId, keysJson)
  }

  @JavascriptInterface
  fun storageClear(extId: String) {
    extensionManager.storageClear(extId)
  }

  @JavascriptInterface
  fun sendRuntimeMessage(extId: String, messageJson: String): String {
    return extensionManager.handleRuntimeMessage(extId, tabIndex, messageJson)
  }

  @JavascriptInterface
  fun dispatchRuntimeMessageAsync(extId: String, reqId: String, messageJson: String) {
    extensionManager.dispatchRuntimeMessageToBackground(extId, tabIndex, reqId, messageJson, 0, "")
  }

  @JavascriptInterface
  fun dispatchRuntimeMessageFromFrame(
    extId: String,
    reqId: String,
    frameId: Int,
    frameUrl: String,
    messageJson: String,
  ) {
    extensionManager.dispatchRuntimeMessageToBackground(extId, tabIndex, reqId, messageJson, frameId, frameUrl)
  }

  @JavascriptInterface
  fun replyRuntimeMessage(extId: String, targetTabIndex: Int, reqId: String, replyJson: String) {
    extensionManager.onBackgroundRuntimeReply(extId, targetTabIndex, reqId, replyJson)
  }

  @JavascriptInterface
  fun takeRuntimeReply(reqId: String): String? {
    return extensionManager.takeRuntimeReply(reqId)
  }

  @JavascriptInterface
  fun sendTabMessage(extId: String, targetTabIndex: Int, messageJson: String) {
    extensionManager.dispatchMessageToTab(extId, targetTabIndex, "", messageJson, -1)
  }

  @JavascriptInterface
  fun sendTabMessageAsync(extId: String, targetTabIndex: Int, reqId: String, messageJson: String) {
    extensionManager.dispatchMessageToTab(extId, targetTabIndex, reqId, messageJson, -1)
  }

  @JavascriptInterface
  fun sendTabMessageToFrameAsync(
    extId: String,
    targetTabIndex: Int,
    targetFrameId: Int,
    reqId: String,
    messageJson: String,
  ) {
    extensionManager.dispatchMessageToTab(extId, targetTabIndex, reqId, messageJson, targetFrameId)
  }

  @JavascriptInterface
  fun queryTabsJson(): String {
    return extensionManager.queryTabsJson()
  }

  @JavascriptInterface
  fun captureVisibleTab(extId: String, reqId: String, tabId: Int, format: String, quality: Int) {
    extensionManager.captureVisibleTabAsync(extId, reqId, tabId, format, quality)
  }

  @JavascriptInterface
  fun getContextsJson(extId: String, filterJson: String): String {
    return extensionManager.getContextsJson(extId, filterJson)
  }

  @JavascriptInterface
  fun nativeFetchAsync(
    extId: String,
    reqId: String,
    url: String,
    method: String,
    headersJson: String,
    body: String,
  ) {
    extensionManager.executeNativeFetchAsync(extId, reqId, url, method, headersJson, body, bodyIsBase64 = false)
  }

  @JavascriptInterface
  fun nativeFetchBinaryAsync(
    extId: String,
    reqId: String,
    url: String,
    method: String,
    headersJson: String,
    bodyBase64: String,
  ) {
    extensionManager.executeNativeFetchAsync(extId, reqId, url, method, headersJson, bodyBase64, bodyIsBase64 = true)
  }

  @JavascriptInterface
  fun takeFetchReply(reqId: String): String? {
    return extensionManager.takeFetchReply(reqId)
  }

  @JavascriptInterface
  fun createOffscreen(extId: String, relUrl: String) {
    extensionManager.openOffscreenWebView(extId, relUrl)
  }

  @JavascriptInterface
  fun closeOffscreen(extId: String) {
    extensionManager.closeOffscreenWebView(extId)
  }

  @JavascriptInterface
  fun hasOffscreen(extId: String): Boolean {
    return extensionManager.hasOffscreenWebView(extId)
  }

  @JavascriptInterface
  fun requestMainFrameEval(extId: String, relPath: String) {
    extensionManager.evalAssetInMainFrame(tabIndex, extId, relPath)
  }

  @JavascriptInterface
  fun requestMainFrameEvalFiles(extId: String, filesJson: String) {
    extensionManager.evalRuleInMainFrame(tabIndex, extId, filesJson)
  }

  @JavascriptInterface
  fun executeScripting(
    extId: String,
    reqId: String,
    targetTabId: Int,
    allFrames: Boolean,
    funcStr: String,
    argsJson: String,
    filesJson: String,
  ) {
    extensionManager.executeScriptingInTab(
      extId = extId,
      reqId = reqId,
      targetTabId = targetTabId,
      allFrames = allFrames,
      frameIdsJson = "[]",
      funcStr = funcStr,
      argsJson = argsJson,
      filesJson = filesJson,
    )
  }

  @JavascriptInterface
  fun executeScriptingTargeted(
    extId: String,
    reqId: String,
    targetTabId: Int,
    allFrames: Boolean,
    frameIdsJson: String,
    funcStr: String,
    argsJson: String,
    filesJson: String,
  ) {
    extensionManager.executeScriptingInTab(
      extId = extId,
      reqId = reqId,
      targetTabId = targetTabId,
      allFrames = allFrames,
      frameIdsJson = frameIdsJson,
      funcStr = funcStr,
      argsJson = argsJson,
      filesJson = filesJson,
    )
  }

  @JavascriptInterface
  fun scriptingManageContentScripts(extId: String, action: String, payloadJson: String): String {
    return extensionManager.manageDynamicContentScripts(extId, action, payloadJson)
  }

  @JavascriptInterface
  fun scriptingInsertCss(
    extId: String,
    targetTabId: Int,
    allFrames: Boolean,
    frameIdsJson: String,
    cssText: String,
    filesJson: String,
  ) {
    extensionManager.insertCssInTab(extId, targetTabId, allFrames, frameIdsJson, cssText, filesJson)
  }

  @JavascriptInterface
  fun registerFrame(frameId: Int, frameUrl: String, parentFrameId: Int) {
    extensionManager.registerTabFrame(tabIndex, frameId, frameUrl, parentFrameId)
  }

  @JavascriptInterface
  fun getTabFramesJson(tabId: Int): String {
    return extensionManager.getTabFramesJson(tabId)
  }

  @JavascriptInterface
  fun dnrManageRules(extId: String, scopeType: String, action: String, payloadJson: String): String {
    return extensionManager.manageDnrRules(extId, scopeType, action, payloadJson)
  }

  @JavascriptInterface
  fun readTextAsset(extId: String, relPath: String): String {
    return extensionManager.readTextAsset(extId, relPath).orEmpty()
  }

  @JavascriptInterface
  fun readAssetMeta(extId: String, relPath: String): String {
    return extensionManager.readAssetMeta(extId, relPath)
  }

  @JavascriptInterface
  fun readAssetChunk(extId: String, relPath: String, offset: Long, length: Int): String {
    return extensionManager.readAssetChunkBase64(extId, relPath, offset, length)
  }

  @JavascriptInterface
  fun logEvent(extId: String, level: String, message: String) {
    val cleanMsg = message.trim()
    if (cleanMsg.isBlank()) return
    val safeLevel = level.trim().ifBlank { "info" }.uppercase()
    val extName = extensionManager.extensions.value.firstOrNull { it.id == extId }?.name ?: extId
    val formatted =
      JSONObject()
        .apply {
          put("extId", extId)
          put("level", safeLevel)
          put("message", cleanMsg)
        }
        .toString()
    extensionManager.emitLog(tabIndex, safeLevel, "[Ext:$extName] $cleanMsg ($formatted)")
  }
}
