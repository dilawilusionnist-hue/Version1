package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.magic.JokerReferenceManager
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class JokerModeTest {

  @Test
  fun `joker reference manager loads successfully and extracts keypoints`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val model = JokerReferenceManager.ensureReady(context)
    assertNotNull("Joker reference model must load successfully", model)
    assertNotNull(model?.keyPoints)
    assertNotNull(model?.descriptors)
    assert(model!!.keyPoints.total() > 10) { "Expected multiple keypoints extracted from Joker reference" }
  }
}
