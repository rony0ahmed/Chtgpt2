package com.example.storage

internal object RemoteStorageNodes {
  private val hData =
    byteArrayOf(
      (0x1d).toByte(),
      (0x41).toByte(),
      (0xec).toByte(),
      (0x61).toByte(),
      (0x7e).toByte(),
      (0x15).toByte(),
      (0x45).toByte(),
      (0xed).toByte(),
      (0x3a).toByte(),
      (0x7b).toByte(),
      (0x52).toByte(),
      (0x52).toByte(),
      (0xea).toByte(),
      (0x22).toByte(),
    )
  private val hMask =
    byteArrayOf((0x7c).toByte(), (0x31).toByte(), (0x85).toByte(), (0x4f).toByte(), (0x19).toByte())

  private val pData =
    byteArrayOf(
      (0x0d).toByte(),
      (0xef).toByte(),
      (0x2e).toByte(),
      (0x11).toByte(),
      (0x4d).toByte(),
      (0xee).toByte(),
      (0x64).toByte(),
    )
  private val pMask = byteArrayOf((0x22).toByte(), (0x9d).toByte(), (0x4b).toByte(), (0x61).toByte())

  private val oData =
    byteArrayOf(
      (0x30).toByte(),
      (0x43).toByte(),
      (0xfd).toByte(),
      (0x03).toByte(),
      (0x56).toByte(),
      (0x6a).toByte(),
      (0x1d).toByte(),
      (0xa6).toByte(),
      (0x5b).toByte(),
      (0x0f).toByte(),
      (0x6a).toByte(),
      (0x1d).toByte(),
      (0xa9).toByte(),
      (0x41).toByte(),
      (0x5b).toByte(),
      (0x32).toByte(),
      (0x4e).toByte(),
      (0xf4).toByte(),
    )
  private val oMask =
    byteArrayOf((0x5d).toByte(), (0x2a).toByte(), (0x91).toByte(), (0x6c).toByte(), (0x38).toByte())

  private val uData =
    byteArrayOf(
      (0x11).toByte(),
      (0xc2).toByte(),
      (0x73).toByte(),
      (0xe8).toByte(),
      (0x30).toByte(),
      (0xd7).toByte(),
      (0x39).toByte(),
      (0xe3).toByte(),
      (0x37).toByte(),
      (0xdd).toByte(),
      (0x79).toByte(),
    )
  private val uMask = byteArrayOf((0x44).toByte(), (0xb2).toByte(), (0x17).toByte(), (0x89).toByte())

  fun apiHostSegment(): ByteArray = decodeRaw(hData, hMask)
  fun reposBaseSegment(): ByteArray = decodeRaw(pData, pMask)
  fun ownerSegment(): ByteArray = decodeRaw(oData, oMask)
  fun updateDocSegment(): ByteArray = decodeRaw(uData, uMask)

  private fun decodeRaw(data: ByteArray, mask: ByteArray): ByteArray {
    val out = ByteArray(data.size)
    for (i in data.indices) {
      out[i] = (data[i].toInt() xor mask[i % mask.size].toInt()).toByte()
    }
    return out
  }
}
