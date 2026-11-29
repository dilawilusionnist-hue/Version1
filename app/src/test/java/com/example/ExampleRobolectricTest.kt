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
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("Arcana", appName)
  }

  @Test
  fun `load and validate all 52 Bicycle card assets`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val summary = CardAssetValidator.validateAll(context)
    assertEquals(52, summary.totalCount)
    assertEquals(
      "Invalid assets: ${summary.reports.filter { !it.isValid }.map { "${it.card.assetFileName}:${it.issueReason}" }}",
      52,
      summary.validCount,
    )
    assertEquals(1500, summary.expectedWidth)
    assertEquals(2100, summary.expectedHeight)

    // Spot check corner cards cleanly
    for (card in listOf(
      PlayingCard(Suit.CLUBS, Rank.TEN),
      PlayingCard(Suit.HEARTS, Rank.SEVEN),
      PlayingCard(Suit.HEARTS, Rank.ACE),
      PlayingCard(Suit.DIAMONDS, Rank.ACE),
      PlayingCard(Suit.SPADES, Rank.ACE),
    )) {
      val bmp = CardAssetLoader.loadCardBitmap(context, card)
      assertEquals(1500, bmp.width)
      assertEquals(2100, bmp.height)
      bmp.recycle()
    }
  }
}
