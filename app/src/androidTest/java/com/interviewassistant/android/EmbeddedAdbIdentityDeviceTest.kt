package com.interviewassistant.android

import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EmbeddedAdbIdentityDeviceTest {
    @Test fun cancellingAndRecreatingSessionPreservesIsolatedIdentity() {
        assumeTrue(Build.FINGERPRINT.contains("generic") || Build.HARDWARE in setOf("goldfish", "ranchu"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("embedded_adb", Context.MODE_PRIVATE)
        val wasPaired = preferences.getBoolean("paired", false)
        val publicCertificate = EmbeddedAdbIdentity(context).certificate().encoded
        try {
            assertTrue(preferences.edit().putBoolean("paired", true).commit())
            val session = EmbeddedAdbSession(context)
            val attempt = session.beginCall()
            session.cancelPendingOperations()
            assertFalse(session.finishCall(attempt))
            session.detachConnection()?.close()

            val recreated = EmbeddedAdbSession(context)
            assertTrue(recreated.paired)
            assertFalse(recreated.isConnected())
            assertArrayEquals(publicCertificate, EmbeddedAdbIdentity(context).certificate().encoded)
        } finally {
            preferences.edit().putBoolean("paired", wasPaired).commit()
        }
    }
}
