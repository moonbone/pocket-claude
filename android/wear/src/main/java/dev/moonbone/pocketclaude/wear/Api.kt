package dev.moonbone.pocketclaude.wear

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

@Serializable
data class Command(
    val id: String,
    val status: String,
    val text: String? = null,
    val reply: String? = null,
    val error: String? = null,
    /** How the beta server routed a voice request: quick, assistant or both; null when it wasn't routed. */
    val route: String? = null,
    /** The agent run that will answer a request passed to the agent. */
    val agentRun: String? = null,
)

@Serializable
data class ActionItem(
    val text: String,
    val owner: String? = null,
    val due: String? = null,
    val state: String? = null,
)

@Serializable
data class Meeting(
    val id: String,
    val status: String,
    val title: String? = null,
    val created: String? = null,
    val actionItems: List<ActionItem> = emptyList(),
)

@Serializable
private data class CommandRequest(val text: String, val lang: String)

class ApiException(val code: Int, message: String) : IOException(message)

/** The same pocket-claude server the phone uses, straight over the watch's own network. */
class Api(context: Context) {
    private val settings = Settings(context)

    /** /pc/api, or /pc/beta/api in the beta build. */
    private fun url(path: String): HttpUrl = "${settings.serverUrl}${BuildConfig.API_PATH}$path".toHttpUrl()

    private fun request(url: HttpUrl): Request.Builder {
        if (!settings.configured) throw IOException("Not set up yet: open Pocket Claude on the phone")
        return Request.Builder().url(url).header("Authorization", "Bearer ${settings.token}")
    }

    private fun call(req: Request): String = client.newCall(req).execute().use { res ->
        val body = res.body?.string().orEmpty()
        if (!res.isSuccessful) {
            if (res.code == 401) throw ApiException(401, "The token was refused. Save it again in the phone's Settings")
            val message = runCatching { json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.content }.getOrNull()
            throw ApiException(res.code, message ?: "HTTP ${res.code}")
        }
        body
    }

    private suspend fun get(path: String) = withContext(Dispatchers.IO) { call(request(url(path)).build()) }

    private suspend fun post(path: String, body: String) = withContext(Dispatchers.IO) {
        call(request(url(path)).post(body.toRequestBody(JSON_TYPE)).build())
    }

    suspend fun health() {
        get("/health")
    }

    suspend fun command(text: String, lang: String): Command =
        json.decodeFromString(post("/commands", json.encodeToString(CommandRequest.serializer(), CommandRequest(text, lang))))

    suspend fun voice(wav: ByteArray, lang: String): Command {
        val target = url("/voice").newBuilder().addQueryParameter("lang", lang).build()
        return json.decodeFromString(withContext(Dispatchers.IO) { call(request(target).post(wav.toRequestBody(WAV_TYPE)).build()) })
    }

    suspend fun runAction(meetingId: String, index: Int): Command = json.decodeFromString(post("/meetings/$meetingId/actions/$index", "{}"))

    /** Waits out a running command. A few failed polls in a row are tolerated: the watch hops between Bluetooth and Wi-Fi. */
    suspend fun poll(start: Command, onHeard: (String) -> Unit): Command {
        var heard = start.text.orEmpty()
        var cmd = start
        var failures = 0
        val deadline = System.currentTimeMillis() + 5 * 60_000
        while (cmd.status == "running") {
            if (System.currentTimeMillis() > deadline) throw IOException("Timed out waiting for Claude")
            delay(1500)
            try {
                cmd = json.decodeFromString(get("/commands/${cmd.id}"))
                failures = 0
                if (!cmd.text.isNullOrEmpty() && cmd.text != heard) {
                    heard = cmd.text
                    onHeard(heard)
                }
            } catch (e: IOException) {
                if (e is ApiException || ++failures >= 8) throw e
            }
        }
        return cmd
    }

    suspend fun meetings(): List<Meeting> = json.decodeFromString(get("/meetings"))

    companion object {
        val json = Json { ignoreUnknownKeys = true }
        private val JSON_TYPE = "application/json".toMediaType()
        private val WAV_TYPE = "audio/wav".toMediaType()
        private val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.MINUTES)
            .build()
    }
}
