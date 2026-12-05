package com.interviewassistant.android

import android.app.Application
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call

internal data class ProjectLibraryState(val documents: List<ProjectDocument> = emptyList(), val busy: Boolean = false, val notice: String = "")

class ProjectLibraryViewModel(application: Application) : AndroidViewModel(application) {
    private val library = ProjectLibrary(application)
    private val loaded = runCatching { library.load() }
    private val mutable = MutableStateFlow(ProjectLibraryState(loaded.getOrDefault(emptyList()),
        notice = if (loaded.isFailure) "项目资料读取失败，原资料未覆盖" else ""))
    internal val state = mutable.asStateFlow()
    private val main = Handler(Looper.getMainLooper())
    private var request: Call? = null

    fun notice(text: String) { mutable.value = mutable.value.copy(notice = text) }

    private fun persist(documents: List<ProjectDocument>) {
        library.save(documents)
        mutable.value = mutable.value.copy(documents = documents)
    }

    fun importDocument(uri: Uri) {
        if (mutable.value.busy) return
        if (mutable.value.documents.size >= 30) { notice("最多保存 30 份项目资料，请先删除旧资料"); return }
        mutable.value = mutable.value.copy(busy = true, notice = "")
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { ResumeImporter.read(getApplication(), uri) } }
            result.onSuccess { imported ->
                runCatching {
                    if (mutable.value.documents.none { it.name == imported.name && it.text == imported.text }) {
                        persist(mutable.value.documents + ProjectDocument(imported.id, imported.name, imported.text))
                    }
                    notice("项目资料已保存，可用于本地检索")
                }.onFailure { notice(it.message ?: "项目资料保存失败") }
            }.onFailure { notice(it.message ?: "项目资料导入失败") }
            mutable.value = mutable.value.copy(busy = false)
        }
    }

    fun removeDocument(id: String) {
        if (mutable.value.busy) return
        runCatching { persist(mutable.value.documents.filterNot { it.id == id }) }
            .onFailure { notice(it.message ?: "删除失败") }
    }

    internal fun summarizeDocument(id: String, credentials: Credentials, language: String) {
        if (mutable.value.busy) return
        val document = mutable.value.documents.firstOrNull { it.id == id } ?: return
        if (selectedTextProvider(credentials) == null) { notice("请先配置并选择文本 AI 服务商和模型"); return }
        mutable.value = mutable.value.copy(busy = true, notice = "正在生成项目摘要")
        val answer = StringBuilder()
        request = runCatching { InterviewNetwork.requestAnswer(credentials, projectSummaryPrompt(document.text, language),
            "Summarize the supplied project material.", purpose = AnswerPurpose.PROJECT_SUMMARY,
            onToken = { token -> if (answer.length < 4_000) answer.append(token.take(4_000 - answer.length)) }, onDone = { error ->
                main.post {
                    runCatching {
                        val updated = if (error == null) {
                            applyProjectSummaryResult(mutable.value.documents, id, answer.toString())
                        } else null
                        if (updated != null) {
                            persist(updated)
                            notice("项目摘要已保存")
                        } else {
                            notice(error ?: "没有生成摘要")
                        }
                    }.onFailure { notice(it.message ?: "摘要保存失败") }
                    mutable.value = mutable.value.copy(busy = false)
                    request = null
                }
            }) }.getOrElse {
                mutable.value = mutable.value.copy(busy = false, notice = "项目摘要请求无法启动，请检查服务配置")
                null
            }
    }

    override fun onCleared() { request?.cancel(); super.onCleared() }
}
