package com.example.model

enum class Suit(
  val digit: Int,
  val symbol: String,
  val displayName: String,
  val assetCode: String,
  val isRed: Boolean,
) {
  SPADES(1, "♠", "Spades", "S", false),
  HEARTS(2, "♥", "Hearts", "H", true),
  CLUBS(3, "♣", "Clubs", "C", false),
  DIAMONDS(4, "♦", "Diamonds", "D", true);

  companion object {
    fun fromDigit(digit: Int): Suit? = entries.firstOrNull { it.digit == digit }
  }
}

enum class Rank(
  val code: Int,
  val cornerLabel: String,
  val fullName: String,
) {
  ACE(1, "A", "Ace"),
  TWO(2, "2", "2"),
  THREE(3, "3", "3"),
  FOUR(4, "4", "4"),
  FIVE(5, "5", "5"),
  SIX(6, "6", "6"),
  SEVEN(7, "7", "7"),
  EIGHT(8, "8", "8"),
  NINE(9, "9", "9"),
  TEN(10, "10", "10"),
  JACK(11, "J", "Jack"),
  QUEEN(12, "Q", "Queen"),
  KING(13, "K", "King");

  companion object {
    fun fromCode(code: Int): Rank? = entries.firstOrNull { it.code == code }
  }
}

data class PlayingCard(
  val suit: Suit,
  val rank: Rank,
  val isJoker: Boolean = false,
) {
  val label: String
    get() = if (isJoker) "Joker" else "${rank.fullName} of ${suit.displayName}"

  val shortDisplay: String
    get() = if (isJoker) "JK" else "${rank.cornerLabel}${suit.symbol}"

  /** Matches extracted Bicycle asset filename in assets/cards/, e.g. AS.png, 2H.png, 10D.png, KC.png, JOKER.png */
  val assetFileName: String
    get() = if (isJoker) "JOKER.png" else "${rank.cornerLabel}${suit.assetCode}.png"

  companion object {
    val JOKER = PlayingCard(suit = Suit.SPADES, rank = Rank.ACE, isJoker = true)
    val ALL_52: List<PlayingCard> =
      Suit.entries.flatMap { suit -> Rank.entries.map { rank -> PlayingCard(suit = suit, rank = rank) } }
    val ALL_DECK: List<PlayingCard> = ALL_52 + JOKER
  }
}

object PasscodeParser {
  /**
   * 4-digit encoding:
   * - Special: 0000 = Joker
   * - Digit 1: Suit (1 = Spades, 2 = Hearts, 3 = Clubs, 4 = Diamonds)
   * - Digit 2: Any digit 0-9, completely ignored
   * - Digits 3-4: Rank in two digits (01 = Ace, 02-10 = number, 11 = Jack, 12 = Queen, 13 = King)
   */
  fun parse(pin: String): PlayingCard? {
    if (pin.length != 4 || !pin.all { it.isDigit() }) return null
    if (pin == "0000") return PlayingCard.JOKER
    val suitDigit = pin[0].digitToIntOrNull() ?: return null
    val suit = Suit.fromDigit(suitDigit) ?: return null
    val rankCode = pin.substring(2, 4).toIntOrNull() ?: return null
    val rank = Rank.fromCode(rankCode) ?: return null
    return PlayingCard(suit = suit, rank = rank)
  }
}
