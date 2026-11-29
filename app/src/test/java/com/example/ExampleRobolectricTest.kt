package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.magic.CardAssetLoader
import com.example.magic.CardCompositor
import com.example.model.DetectedCardQuad
import com.example.model.PlayingCard
import com.example.model.PointF2D
import com.example.model.Rank
import com.example.model.Suit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
  fun `load all 52 Bicycle card assets and composite onto photo`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val photo = Bitmap.createBitmap(800, 1000, Bitmap.Config.ARGB_8888)
    photo.eraseColor(Color.rgb(65, 58, 52))

    val quad =
      DetectedCardQuad(
        topLeft = PointF2D(0.32f, 0.34f),
        topRight = PointF2D(0.68f, 0.32f),
        bottomRight = PointF2D(0.70f, 0.72f),
        bottomLeft = PointF2D(0.30f, 0.74f),
      )

    for (suit in Suit.entries) {
      for (rank in Rank.entries) {
        val card = PlayingCard(suit, rank)
        val cardBmp = CardAssetLoader.loadCardBitmap(context, card)
        assertTrue(cardBmp.width > 50)
        assertTrue(cardBmp.height > 80)
        cardBmp.recycle()
      }
    }

    val composited =
      CardCompositor.compositeCard(
        context = context,
        source = photo,
        quad = quad,
        card = PlayingCard(Suit.DIAMONDS, Rank.EIGHT),
      )
    assertNotNull(composited)
    assertEquals(800, composited.width)
    assertEquals(1000, composited.height)
    composited.recycle()
    photo.recycle()
  }
}
