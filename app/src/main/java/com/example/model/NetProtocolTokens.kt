package com.example.model

internal object NetProtocolTokens {
  private val sData =
    byteArrayOf(
      (0x22).toByte(),
      (0xe5).toByte(),
      (0x58).toByte(),
      (0x07).toByte(),
      (0x39).toByte(),
      (0xab).toByte(),
      (0x03).toByte(),
      (0x58).toByte(),
    )
  private val sMask = byteArrayOf((0x4a).toByte(), (0x91).toByte(), (0x2c).toByte(), (0x77).toByte())

  private val cData =
    byteArrayOf(
      (0x1c).toByte(),
      (0xc6).toByte(),
      (0x76).toByte(),
      (0x0c).toByte(),
      (0x47).toByte(),
      (0xc0).toByte(),
      (0x77).toByte(),
      (0x16).toByte(),
      (0x40).toByte(),
      (0x8a).toByte(),
    )
  private val cMask = byteArrayOf((0x33).toByte(), (0xa5).toByte(), (0x19).toByte(), (0x62).toByte())

  private val rData =
    byteArrayOf(
      (0x6e).toByte(),
      (0xfa).toByte(),
      (0x5b).toByte(),
      (0x79).toByte(),
      (0x6c).toByte(),
    )
  private val rMask = byteArrayOf((0x51).toByte(), (0x88).toByte(), (0x3e).toByte(), (0x1f).toByte())

  private val bData =
    byteArrayOf((0x0a).toByte(), (0x73).toByte(), (0xf7).toByte(), (0x2b).toByte())
  private val bMask = byteArrayOf((0x67).toByte(), (0x12).toByte(), (0x9e).toByte(), (0x45).toByte())

  private val dData = byteArrayOf((0x06).toByte())
  private val dMask = byteArrayOf((0x29).toByte(), (0x7b).toByte())

  fun schemeSegment(): ByteArray = decodeRaw(sData, sMask)
  fun contentPrefixSegment(): ByteArray = decodeRaw(cData, cMask)
  fun refQuerySegment(): ByteArray = decodeRaw(rData, rMask)
  fun branchSegment(): ByteArray = decodeRaw(bData, bMask)
  fun dividerSegment(): ByteArray = decodeRaw(dData, dMask)

  private fun decodeRaw(data: ByteArray, mask: ByteArray): ByteArray {
    val out = ByteArray(data.size)
    for (i in data.indices) {
      out[i] = (data[i].toInt() xor mask[i % mask.size].toInt()).toByte()
    }
    return out
  }
}
