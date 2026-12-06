package com.example.model

import com.example.magic.BlankCardProcessor
import com.example.magic.JokerCardProcessor

enum class PerformanceCardType {
  WHITE_CARD,
  JOKER_CARD,
}

sealed interface VerifiedCardTarget {
  val detectMs: Long

  data class WhiteCard(
    val target: BlankCardProcessor.VerifiedBlankCardTarget,
  ) : VerifiedCardTarget {
    override val detectMs: Long get() = target.detectMs
  }

  data class JokerCard(
    val target: JokerCardProcessor.VerifiedJokerTarget,
  ) : VerifiedCardTarget {
    override val detectMs: Long get() = target.detectMs
  }
}
