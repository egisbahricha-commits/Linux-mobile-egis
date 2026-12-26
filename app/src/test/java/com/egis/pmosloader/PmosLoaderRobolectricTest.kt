package com.egis.pmosloader

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.egis.pmosloader.data.RootfsManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PmosLoaderRobolectricTest {

  @Test
  fun `app name and initial rootfs check`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertTrue("Expected PmosLoader app_name", appName == "PmosLoader")

    val manager = RootfsManager(context)
    assertFalse("Rootfs should not be installed initially", manager.checkRootfsInstalled())
  }
}
