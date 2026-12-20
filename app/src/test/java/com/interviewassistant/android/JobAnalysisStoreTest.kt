package com.interviewassistant.android

import android.app.Application
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JobAnalysisStoreTest {
    private class InMemorySharedPreferences : SharedPreferences {
        val values = mutableMapOf<String, Any?>()
        var editCount = 0

        override fun getAll(): MutableMap<String, *> = values.toMutableMap()

        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue

        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues

        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue

        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue

        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue

        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue

        override fun contains(key: String): Boolean = values.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removed = mutableSetOf<String>()
            private var clearRequested = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                pending[key] = value
                return this
            }

            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = this

            override fun putInt(key: String, value: Int): SharedPreferences.Editor {
                pending[key] = value
                return this
            }

            override fun putLong(key: String, value: Long): SharedPreferences.Editor {
                pending[key] = value
                return this
            }

            override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
                pending[key] = value
                return this
            }

            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                pending[key] = value
                return this
            }

            override fun remove(key: String): SharedPreferences.Editor {
                removed += key
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                clearRequested = true
                return this
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                editCount++
                if (clearRequested) values.clear()
                removed.forEach(values::remove)
                pending.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private class FakeContext(private val prefs: SharedPreferences) : ContextWrapper(Application()) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    @Test
    fun storeLoadsEmptyWhenAbsentAndReportsCorruptedWithoutTouchingData() {
        val prefs = InMemorySharedPreferences()
        val store = JobAnalysisStore(FakeContext(prefs))
        assertEquals(JobLoadResult.Loaded(emptyList()), store.loadJobs())

        prefs.values["jobs"] = "not-json"
        prefs.values["selected_job"] = "job-1"
        assertTrue(store.loadJobs() is JobLoadResult.Corrupted)

        val blocked = runCatching { store.save(listOf(JobTarget("new")), "new") }
        assertTrue(blocked.isFailure)
        assertEquals("not-json", prefs.values["jobs"])
        assertEquals("job-1", prefs.values["selected_job"])
        assertEquals(0, prefs.editCount)
    }

    @Test
    fun storeTreatsNonArrayAndMalformedEntriesAsCorrupted() {
        val prefs = InMemorySharedPreferences()
        val store = JobAnalysisStore(FakeContext(prefs))

        prefs.values["jobs"] = "{}"
        assertTrue(store.loadJobs() is JobLoadResult.Corrupted)

        prefs.values["jobs"] = """[{"id":"ok"},{"title":"missing id"}]"""
        assertTrue(store.loadJobs() is JobLoadResult.Corrupted)

        prefs.values["jobs"] = """[{"id":"a"},{"id":"a"}]"""
        assertTrue(store.loadJobs() is JobLoadResult.Corrupted)
        assertTrue(runCatching { store.save(emptyList(), null) }.isFailure)
        assertEquals("""[{"id":"a"},{"id":"a"}]""", prefs.values["jobs"])
        assertEquals(0, prefs.editCount)
    }

    @Test
    fun storeResetExplicitlyClearsCorruptedDataAndAllowsSavingAgain() {
        val prefs = InMemorySharedPreferences()
        prefs.values["jobs"] = "not-json"
        prefs.values["selected_job"] = "job-1"
        val store = JobAnalysisStore(FakeContext(prefs))
        assertTrue(store.loadJobs() is JobLoadResult.Corrupted)

        store.resetStorage()
        assertFalse(prefs.values.containsKey("jobs"))
        assertFalse(prefs.values.containsKey("selected_job"))
        assertEquals(JobLoadResult.Loaded(emptyList()), store.loadJobs())

        store.save(listOf(JobTarget(id = "new", title = "Android")), "new")
        val loaded = store.loadJobs() as JobLoadResult.Loaded
        assertEquals(listOf(JobTarget(id = "new", title = "Android")), loaded.jobs)
        assertEquals("new", store.loadSelectedJobId())
    }

    @Test
    fun storeRoundTripsValidJobsAndSelection() {
        val prefs = InMemorySharedPreferences()
        val store = JobAnalysisStore(FakeContext(prefs))
        val jobs = listOf(JobTarget(id = "a", title = "A"), JobTarget(id = "b", title = "B"))
        store.save(jobs, "b")
        assertEquals(JobLoadResult.Loaded(jobs), store.loadJobs())
        assertEquals("b", store.loadSelectedJobId())
        assertNull(store.loadSelectedJobId()?.takeIf { it == "missing" })
    }
}
