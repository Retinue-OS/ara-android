package os.retinue.ara.ime

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import os.retinue.ara.data.AraStore
import os.retinue.ara.data.Endpoint
import os.retinue.ara.data.credentials
import os.retinue.ara.net.AraHttp

/** A text from the instance, or why there is none. */
sealed interface KeyboardResult {
    /** [replaces]: the text replaces the field's text that was sent along (Process only). */
    data class Text(val text: String, val replaces: Boolean = false) : KeyboardResult
    data class Issue(val issue: KeyboardIssue) : KeyboardResult
}

/**
 * The Ara keyboard's two calls to the instance shown in the foreground: a
 * take to be transcribed, and the draft to be processed. Both go only to that
 * endpoint's origin, with its client certificate and sign-in, as the health
 * upload does (see [AraHttp]).
 */
class AraKeyboardClient(private val context: Context) {

    private val store = AraStore(context)

    suspend fun process(draft: String, field: FieldContext?, target: FieldTarget?): KeyboardResult = call { _, base ->
        Request.Builder()
            .url(AraKeyboardLogic.processUrl(base))
            .post(AraKeyboardLogic.processBody(draft, field, target).toRequestBody(JSON))
            .build()
    }

    suspend fun transcribe(audio: File, mime: String): KeyboardResult = call { _, base ->
        Request.Builder()
            .url(AraKeyboardLogic.transcribeUrl(base))
            .post(audio.asRequestBody(mime.toMediaType()))
            .build()
    }

    private suspend fun call(build: (Endpoint, String) -> Request): KeyboardResult = withContext(Dispatchers.IO) {
        val endpoint = store.settingsNow().current ?: return@withContext KeyboardResult.Issue(KeyboardIssue.NoEndpoint)
        val base = endpoint.base ?: return@withContext KeyboardResult.Issue(KeyboardIssue.NoEndpoint)
        try {
            val client = AraHttp.build(
                context,
                endpoint.certificateAlias,
                TimeUnit.SECONDS.toMillis(TIMEOUT_S),
                endpoint.credentials(),
                endpoint.origin,
            )
            client.newCall(build(endpoint, base)).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext KeyboardResult.Issue(AraKeyboardLogic.issueFor(resp.code))
                val body = resp.body?.string().orEmpty()
                val text = AraKeyboardLogic.replyText(body)
                    ?: return@withContext KeyboardResult.Issue(KeyboardIssue.Failed)
                KeyboardResult.Text(text, AraKeyboardLogic.replyReplaces(body))
            }
        } catch (e: Exception) {
            Log.w(TAG, "keyboard request to ${endpoint.hostLabel} failed: ${e.message}")
            KeyboardResult.Issue(KeyboardIssue.Unavailable)
        }
    }

    private companion object {
        const val TAG = "AraKeyboard"
        // Process runs a model; the server's own bound is 90 s.
        const val TIMEOUT_S = 120L
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
