package com.interviewassistant.android

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner

class InterviewApplication : Application(), ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()

    internal val interviewSession by lazy {
        ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory.getInstance(this))
            .get(InterviewViewModel::class.java)
    }

    internal val technicalVocabularyController by lazy {
        TechnicalVocabularyController.create(this)
    }

    internal val voiceprintController by lazy {
        VoiceprintController.create(this)
    }

    internal val historyController by lazy {
        InterviewHistoryController.create(this)
    }
}

internal val Context.interviewSession: InterviewViewModel
    get() = (applicationContext as InterviewApplication).interviewSession
