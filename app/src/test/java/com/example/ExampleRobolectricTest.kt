package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.magic.CardAssetLoader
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
  fun `load all 52 Bicycle card assets`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    for (suit in Suit.entries) {
      for (rank in Rank.entries) {
        val card = PlayingCard(suit, rank)
        val cardBmp = CardAssetLoader.loadCardBitmap(context, card)
        assertTrue(cardBmp.width > 50)
        assertTrue(cardBmp.height > 80)
        cardBmp.recycle()
      }
    }
  }
}
