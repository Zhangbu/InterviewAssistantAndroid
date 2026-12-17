package com.interviewassistant.android

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One request at a time preserves spoken order, while capture continues into the local queue. */
internal class DeepSeekTranscription(
    private val credentials: Credentials,
    private val client: okhttp3.OkHttpClient = InterviewNetwork.client,
    private val classifySpeaker: (ByteArray) -> SpeakerIdentity = { SpeakerIdentity.UNCERTAIN },
) {
    private val generation = TranscriptStore.begin()
    private val pending = ArrayDeque<SpeechSegment>()
    private var recognized = ""
    private var recognizedSpeaker = SpeakerIdentity.UNCERTAIN
    private var failedUtterance = false
    private var stopped = false
    private var call: Call? = null
    private val segmenter = SpeechSegmenter { audio ->
        if (pending.size >= 32) {
            stop()
            TranscriptStore.update(generation) { it.copy(active = false, status = "转写积压过多，已暂停。请检查网络后重新开始。",
                stage = AssistPipelineStage.ASR_ERROR) }
        } else {
            pending.addLast(audio)
            submitNext()
        }
    }

    init { TranscriptStore.update(generation) { it.copy(status = "DeepSeek 连续收听中，停顿后自动转写",
        active = true, stage = AssistPipelineStage.WAITING_FOR_SPEECH) } }

    @Synchronized fun sendAudio(samples: ShortArray, count: Int) {
        if (!stopped) segmenter.accept(samples, count)
    }

    private fun submitNext() {
        if (stopped || call != null || pending.isEmpty()) return
        val segment = pending.removeFirst()
        TranscriptStore.update(generation) { it.copy(stage = AssistPipelineStage.SPEECH_SEGMENT_READY) }
        if (failedUtterance || segment.pcm.isEmpty()) {
            completeSegment(segment, null, null)
            submitNext()
            return
        }
        val audio = segment.pcm
        val wave = ByteBuffer.allocate(44 + audio.size).order(ByteOrder.LITTLE_ENDIAN)
        wave.put("RIFF".toByteArray()).putInt(36 + audio.size).put("WAVEfmt ".toByteArray())
        wave.putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000)
        wave.putShort(2).putShort(16).put("data".toByteArray()).putInt(audio.size).put(audio)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "question.wav", wave.array().toRequestBody("audio/wav".toMediaType())).build()
        val request = Request.Builder().url("https://api.deepseek.com/v1/tools/asr")
            .header("Authorization", "Bearer " + credentials.deepSeekAsrKey).post(body).build()
        TranscriptStore.update(generation) { it.copy(status = "DeepSeek 正在转写，继续收听中",
            stage = AssistPipelineStage.ASR_IN_FLIGHT) }
        call = client.newCall(request).also { current ->
            current.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = finish(call, segment, null, "转写网络错误，本题未保存；继续收听中")
                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        if (!it.isSuccessful) {
                            finish(call, segment, null, "DeepSeek 转写失败 HTTP " + it.code)
                            return
                        }
                        val text = runCatching { JSONObject(it.body?.string().orEmpty()).optString("text").trim() }
                        if (text.isFailure) {
                            finish(call, segment, null, "DeepSeek 转写响应无效")
                        } else {
                            finish(call, segment, text.getOrNull(), null)
                        }
                    }
                }
            })
        }
    }

    @Synchronized private fun finish(completed: Call, segment: SpeechSegment, text: String?, error: String?) {
        if (stopped || call !== completed) return
        call = null
        // Authentication/quota errors require intervention; avoid repeated billable attempts.
        if (error?.matches(Regex(".*HTTP (401|402|403|429)$")) == true) {
            stopped = true
            pending.clear()
            recognized = ""
            TranscriptStore.update(generation) { it.copy(active = false, partial = "",
                status = error + "，已暂停，请检查配置或额度", stage = AssistPipelineStage.ASR_ERROR) }
            return
        }
        completeSegment(segment, text, error)
        submitNext()
    }

    private fun completeSegment(segment: SpeechSegment, text: String?, error: String?) {
        if (error != null) { failedUtterance = true; recognized = "" }
        if (!failedUtterance && !text.isNullOrBlank()) {
            recognized = listOf(recognized, text).filter { it.isNotBlank() }.joinToString(" ")
            val segmentSpeaker = if (segment.pcm.isEmpty()) SpeakerIdentity.UNCERTAIN else runCatching {
                classifySpeaker(segment.pcm)
            }.getOrDefault(SpeakerIdentity.UNCERTAIN)
            recognizedSpeaker = mergeSpeakerIdentity(recognizedSpeaker, segmentSpeaker)
        }
        TranscriptStore.update(generation) {
            when {
                failedUtterance -> it.copy(partial = "", status = error ?: "本题转写不完整，等待下一题",
                    stage = AssistPipelineStage.ASR_ERROR)
                segment.continuation -> it.copy(partial = recognized, lastSpeaker = recognizedSpeaker,
                    status = if (recognized.isBlank())
                    "本段未识别到语音，本题尚未确认" else "长问题继续收听中，停顿后确认",
                    stage = when {
                        error != null -> AssistPipelineStage.ASR_ERROR
                        recognized.isBlank() -> AssistPipelineStage.ASR_NO_TEXT
                        else -> AssistPipelineStage.SPEECH_SEGMENT_READY
                    })
                recognized.isNotBlank() -> {
                    val alignedSpeakers = if (it.finalizedSpeakers.size == it.finalized.size) {
                        it.finalizedSpeakers
                    } else {
                        List(it.finalized.size) { SpeakerIdentity.UNCERTAIN }
                    }
                    val now = System.currentTimeMillis()
                    val alignedTimestamps = if (it.finalizedTimestamps.size == it.finalized.size) {
                        it.finalizedTimestamps
                    } else {
                        List(it.finalized.size) { now }
                    }
                    it.copy(status = "DeepSeek 连续收听中",
                        finalized = (it.finalized + recognized).takeLast(100),
                        finalizedSpeakers = (alignedSpeakers + recognizedSpeaker).takeLast(100),
                        finalizedTimestamps = (alignedTimestamps + now).takeLast(100),
                        source = TranscriptEntrySource.DEEPSEEK_ASR,
                        lastSpeaker = recognizedSpeaker,
                        finalizedCount = it.finalizedCount + 1,
                        partial = "", stage = AssistPipelineStage.TRANSCRIPT_FINALIZED)
                }
                else -> it.copy(partial = "", status = "本段未识别到语音，本题未保存；继续收听中",
                    stage = if (error != null) AssistPipelineStage.ASR_ERROR else AssistPipelineStage.ASR_NO_TEXT)
            }
        }
        if (!segment.continuation) { recognized = ""; recognizedSpeaker = SpeakerIdentity.UNCERTAIN; failedUtterance = false }
    }

    @Synchronized fun stop() {
        stopped = true
        call?.cancel()
        call = null
        pending.clear()
        recognized = ""
        failedUtterance = false
        TranscriptStore.update(generation) { it.copy(active = false, partial = "") }
    }
}
