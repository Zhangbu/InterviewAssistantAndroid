package com.interviewassistant.android

import android.app.Application
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the production AndroidX ViewModel creation contract used by MainActivity's
 * `by viewModels<...>()` delegates and InterviewApplication's ViewModelProvider.
 */
class MainActivityViewModelFactoryTest {
    @Test
    fun productionAndroidViewModelFactoryCreatesMockInterviewViewModel() {
        val application = Application()

        val viewModel = ViewModelProvider.AndroidViewModelFactory.getInstance(application)
            .create(MockInterviewViewModel::class.java)

        assertNotNull(viewModel)
        assertSame(application, viewModel.getApplication<Application>())
    }

    @Test
    fun productionAndroidViewModelFactoryCreatesScreenshotQaViewModel() {
        val application = Application()

        // Use a dedicated factory instance: AndroidViewModelFactory.getInstance(application)
        // is a process-wide singleton and would retain the first Application passed to it.
        val viewModel = ViewModelProvider.AndroidViewModelFactory(application)
            .create(ScreenshotQaViewModel::class.java)

        assertNotNull(viewModel)
        assertSame(application, viewModel.getApplication<Application>())
    }

    @Test
    fun productionAndroidViewModelFactoryCreatesJobAnalysisViewModel() {
        val application = Application()

        val viewModel = ViewModelProvider.AndroidViewModelFactory(application)
            .create(JobAnalysisViewModel::class.java)

        assertNotNull(viewModel)
        assertSame(application, viewModel.getApplication<Application>())
        // Construction must not throw even when the test Application has no real storage.
        assertTrue(viewModel.state.value.jobs.isEmpty())
    }

    @Test
    fun mainActivityViewModelsExposeApplicationConstructorRequiredByAndroidX() {
        listOf(
            ProjectLibraryViewModel::class.java,
            MockInterviewViewModel::class.java,
            ScreenshotQaViewModel::class.java,
            AppUpdateViewModel::class.java,
            InterviewViewModel::class.java,
            JobAnalysisViewModel::class.java,
        ).forEach { viewModelClass ->
            assertNotNull(
                "${viewModelClass.name} must expose the (Application) constructor required by AndroidX",
                viewModelClass.getConstructor(Application::class.java),
            )
        }
    }
}
