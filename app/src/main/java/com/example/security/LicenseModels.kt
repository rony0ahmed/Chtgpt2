package com.example.security

enum class LockReason {
  UNREGISTERED,
  OFFLINE_OR_ERROR,
  TAMPERED,
}

data class ForceUpdateInfo(
  val updateEnabled: Boolean,
  val version: String,
  val title: String,
  val message: String,
  val telegramChannelUrl: String,
  val forceJoinTelegram: Boolean,
  val updatedAt: String,
)

sealed class GateUiState {
  abstract val hwid: String

  data class Checking(
    override val hwid: String,
    val stepStage: Int = 1,
  ) : GateUiState()

  data class Locked(
    override val hwid: String,
    val reason: LockReason,
    val detailMessage: String,
  ) : GateUiState()

  data class ForceUpdate(
    override val hwid: String,
    val updateInfo: ForceUpdateInfo,
  ) : GateUiState()

  data class Unlocked(
    override val hwid: String,
    val verifiedAtMs: Long,
  ) : GateUiState()
}
