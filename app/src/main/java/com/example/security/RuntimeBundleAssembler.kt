package com.example.security

import android.util.Base64
import android.webkit.WebResourceResponse
import com.example.engine.PipelineChunkGamma
import com.example.model.PayloadSliceAlpha
import com.example.storage.CacheBlockBeta
import com.example.ui.theme.RenderFragmentDelta
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.Arrays
import java.util.Locale
import java.util.zip.GZIPInputStream

internal object RuntimeBundleAssembler {

  private data class BundleSpec(
    val tag: String,
    val tagNum: Int,
    val shardCount: Int,
    val mimeType: String,
  )

  private fun lookupSpec(pathHash12: String): BundleSpec? =
    when (pathHash12) {
      "310b2aeec929" -> BundleSpec("p0", 0, 1, "text/html")
      "ffa5b716b5a5" -> BundleSpec("p1", 1, 1, "application/json")
      "c870697fa9d8" -> BundleSpec("p2", 2, 3, "application/javascript")
      "0401ef050bfd" -> BundleSpec("p3", 3, 3, "application/javascript")
      "38d16224821d" -> BundleSpec("p4", 4, 2, "application/javascript")
      "fedd96f29961" -> BundleSpec("p5", 5, 2, "application/javascript")
      "dd49a436c505" -> BundleSpec("p6", 6, 4, "application/javascript")
      "bb06783fccd7" -> BundleSpec("p7", 7, 19, "application/javascript")
      "a96d919ab1b5" -> BundleSpec("p8", 8, 25, "application/javascript")
      else -> null
    }

  fun handlesAsset(relativePath: String): Boolean {
    val clean = normalizePath(relativePath)
    if (clean.isEmpty()) return false
    return lookupSpec(sha256Prefix12(clean)) != null
  }

  fun openAssetBytes(relativePath: String, isAccessUnlocked: () -> Boolean): ByteArray? {
    val clean = normalizePath(relativePath)
    val spec = lookupSpec(sha256Prefix12(clean)) ?: return null
    if (!isAccessUnlocked()) return null
    return assembleAndDecode(spec)
  }

  fun openAssetResponse(relativePath: String, isAccessUnlocked: () -> Boolean): WebResourceResponse? {
    val clean = normalizePath(relativePath)
    val spec = lookupSpec(sha256Prefix12(clean)) ?: return null
    if (!isAccessUnlocked()) {
      return WebResourceResponse(
        "text/plain",
        "utf-8",
        403,
        "Forbidden",
        mapOf("Cache-Control" to "no-store"),
        ByteArrayInputStream(ByteArray(0)),
      )
    }
    val bytes = assembleAndDecode(spec) ?: return null
    val headers =
      mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Cross-Origin-Resource-Policy" to "cross-origin",
        "Cache-Control" to "no-store, no-cache",
      )
    return WebResourceResponse(
      spec.mimeType,
      "utf-8",
      200,
      "OK",
      headers,
      ByteArrayInputStream(bytes),
    )
  }

  private fun assembleAndDecode(spec: BundleSpec): ByteArray? {
    val b64Builder = StringBuilder(spec.shardCount * 2400)
    for (idx in 0 until spec.shardCount) {
      val key = "${spec.tag}_$idx"
      val bucket = (idx + spec.tagNum) % 5
      val chunk =
        when (bucket) {
          0 -> PayloadSliceAlpha.resolve(key)
          1 -> CacheBlockBeta.resolve(key)
          2 -> PipelineChunkGamma.resolve(key)
          3 -> RenderFragmentDelta.resolve(key)
          else -> VerifySegmentEpsilon.resolve(key)
        } ?: return null
      b64Builder.append(chunk)
    }

    val encBytes = Base64.decode(b64Builder.toString(), Base64.DEFAULT)
    val key = deriveFileKey(spec.tag)
    val gzBytes = ByteArray(encBytes.size)
    try {
      val klen = key.size
      val tagLen = spec.tag.length
      for (i in encBytes.indices) {
        val mask = key[i % klen].toInt() and 0xFF
        val step = (i * 31 + tagLen) and 0xFF
        gzBytes[i] = ((encBytes[i].toInt() and 0xFF) xor mask xor step).toByte()
      }
      return GZIPInputStream(ByteArrayInputStream(gzBytes)).use { it.readBytes() }
    } finally {
      Arrays.fill(encBytes, 0.toByte())
      Arrays.fill(key, 0.toByte())
      Arrays.fill(gzBytes, 0.toByte())
    }
  }

  private fun deriveFileKey(tag: String): ByteArray {
    val s0 = PayloadSliceAlpha.seedPart()
    val s1 = CacheBlockBeta.seedPart()
    val s2 = PipelineChunkGamma.seedPart()
    val s3 = RenderFragmentDelta.seedPart()
    val tagBytes = tag.toByteArray(Charsets.UTF_8)
    val combined = ByteArray(s0.size + s1.size + s2.size + s3.size + tagBytes.size)
    return try {
      var pos = 0
      System.arraycopy(s0, 0, combined, pos, s0.size); pos += s0.size
      System.arraycopy(s1, 0, combined, pos, s1.size); pos += s1.size
      System.arraycopy(s2, 0, combined, pos, s2.size); pos += s2.size
      System.arraycopy(s3, 0, combined, pos, s3.size); pos += s3.size
      System.arraycopy(tagBytes, 0, combined, pos, tagBytes.size)
      MessageDigest.getInstance("SHA-256").digest(combined)
    } finally {
      Arrays.fill(s0, 0.toByte())
      Arrays.fill(s1, 0.toByte())
      Arrays.fill(s2, 0.toByte())
      Arrays.fill(s3, 0.toByte())
      Arrays.fill(combined, 0.toByte())
    }
  }

  private fun normalizePath(raw: String): String {
    return raw.trim().trimStart('/').substringBefore('?').substringBefore('#').lowercase(Locale.US)
  }

  private fun sha256Prefix12(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return digest.take(6).joinToString("") { "%02x".format(it) }
  }
}
