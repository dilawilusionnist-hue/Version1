package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.magic.CardAssetLoader
import com.example.magic.CardAssetValidator
import com.example.model.PlayingCard
import com.example.model.Rank
import com.example.model.Suit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string and creator resources from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("Mind-Print", appName)
    assertEquals("Created by: THE DW", context.getString(R.string.created_by_the_dw))
    assertTrue(R.drawable.img_creator_logo != 0)
  }

  @Test
  fun `load and validate all 53 Bicycle card assets including Joker`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val summary = CardAssetValidator.validateAll(context)
    assertEquals(53, summary.totalCount)
    assertEquals(
      "Invalid assets: ${summary.reports.filter { !it.isValid }.map { "${it.card.assetFileName}:${it.issueReason}" }}",
      53,
      summary.validCount,
    )
    assertEquals(1500, summary.expectedWidth)
    assertEquals(2100, summary.expectedHeight)

    // Spot check corner cards + new AS + JOKER cleanly
    for (card in listOf(
      PlayingCard(Suit.CLUBS, Rank.TEN),
      PlayingCard(Suit.HEARTS, Rank.SEVEN),
      PlayingCard(Suit.HEARTS, Rank.ACE),
      PlayingCard(Suit.DIAMONDS, Rank.ACE),
      PlayingCard(Suit.SPADES, Rank.ACE),
      PlayingCard.JOKER,
    )) {
      val bmp = CardAssetLoader.loadCardBitmap(context, card)
      assertEquals(1500, bmp.width)
      assertEquals(2100, bmp.height)
      bmp.recycle()
    }
  }
}
