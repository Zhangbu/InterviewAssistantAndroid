package com.interviewassistant.android

import android.app.Application
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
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
    fun mainActivityViewModelsExposeApplicationConstructorRequiredByAndroidX() {
        listOf(
            ProjectLibraryViewModel::class.java,
            MockInterviewViewModel::class.java,
            AppUpdateViewModel::class.java,
            InterviewViewModel::class.java,
        ).forEach { viewModelClass ->
            assertNotNull(
                "${viewModelClass.name} must expose the (Application) constructor required by AndroidX",
                viewModelClass.getConstructor(Application::class.java),
            )
        }
    }
}
