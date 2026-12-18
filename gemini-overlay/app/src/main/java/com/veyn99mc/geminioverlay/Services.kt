package com.veyn99mc.geminioverlay

import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.content.Intent

class AssistantVoiceInteractionService : VoiceInteractionService()

class AssistantSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AssistantSession(this)
}

class AssistantSession(context: android.content.Context) : VoiceInteractionSession(context) {
    override fun onHandleAssist(state: AssistState) {
        // Duoc goi bang long-press power / vuot goc: mo Gemini ngay, mic chi mo trong Gemini.
        GeminiLauncher.launch(context)
        hide()
    }
}

/** Bat buoc phai co de dang ky tro ly; app khong tu nghe giong noi. */
class StubRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        listener?.error(android.speech.SpeechRecognizer.ERROR_CLIENT)
    }
    override fun onCancel(listener: Callback?) {}
    override fun onStopListening(listener: Callback?) {}
}
