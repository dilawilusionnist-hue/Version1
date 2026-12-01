package com.example

import com.example.model.PasscodeParser
import com.example.model.PlayingCard
import com.example.model.Rank
import com.example.model.Suit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PasscodeParserTest {

  @Test
  fun parsesExamplesCorrectly() {
    val joker = PasscodeParser.parse("0000")
    assertTrue(joker?.isJoker == true)
    assertEquals("Joker", joker?.label)
    assertEquals("JK", joker?.shortDisplay)
    assertEquals("JOKER.png", joker?.assetFileName)

    val eightDiamonds = PasscodeParser.parse("4708")
    assertEquals(Suit.DIAMONDS, eightDiamonds?.suit)
    assertEquals(Rank.EIGHT, eightDiamonds?.rank)
    assertFalse(eightDiamonds?.isJoker == true)

    val aceSpades = PasscodeParser.parse("1001")
    assertEquals(Suit.SPADES, aceSpades?.suit)
    assertEquals(Rank.ACE, aceSpades?.rank)

    val kingHearts = PasscodeParser.parse("2913")
    assertEquals(Suit.HEARTS, kingHearts?.suit)
    assertEquals(Rank.KING, kingHearts?.rank)

    val queenClubs = PasscodeParser.parse("3512")
    assertEquals(Suit.CLUBS, queenClubs?.suit)
    assertEquals(Rank.QUEEN, queenClubs?.rank)
  }

  @Test
  fun secondDigitIsCompletelyIgnoredAcrossAll52Cards() {
    for (suit in Suit.entries) {
      for (rank in Rank.entries) {
        val rankStr = rank.code.toString().padStart(2, '0')
        for (ignored in '0'..'9') {
          val card = PasscodeParser.parse("${suit.digit}$ignored$rankStr")
          assertEquals(suit, card?.suit)
          assertEquals(rank, card?.rank)
        }
      }
    }
  }

  @Test
  fun rejectsInvalidPasscodes() {
    assertNull(PasscodeParser.parse("0101"))
    assertNull(PasscodeParser.parse("5101"))
    assertNull(PasscodeParser.parse("1200"))
    assertNull(PasscodeParser.parse("1214"))
    assertNull(PasscodeParser.parse("9999"))
    assertNull(PasscodeParser.parse("123"))
    assertNull(PasscodeParser.parse("12345"))
  }

  @Test
  fun assetFileNamesMatchExpectedNaming() {
    assertEquals("JOKER.png", PasscodeParser.parse("0000")?.assetFileName)
    assertEquals("AS.png", PasscodeParser.parse("1001")?.assetFileName)
    assertEquals("2H.png", PasscodeParser.parse("2502")?.assetFileName)
    assertEquals("10D.png", PasscodeParser.parse("4910")?.assetFileName)
    assertEquals("KC.png", PasscodeParser.parse("3113")?.assetFileName)
    assertEquals(53, PlayingCard.ALL_DECK.size)
  }
}
