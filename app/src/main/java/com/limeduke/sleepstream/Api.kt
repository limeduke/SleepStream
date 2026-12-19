package com.limeduke.sleepstream

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import kotlin.random.Random

data class Channel(
    val login: String,
    val name: String,
    val avatar: String,
    val title: String = "",
    val game: String = "",
    val viewers: Int = 0,
    val live: Boolean = false,
    val startedAt: Long? = null,
)

/** [adFree] = the stream was fetched with an account that has Turbo or is subscribed to the channel. */
data class AudioStream(val url: String, val adFree: Boolean, val startedAt: Long?, val title: String)

class OfflineException : IOException("Stream is offline")
class ApiException(message: String) : IOException(message)
class LoginExpiredException : IOException("Login has expired")

/** The same internal API as the official web player. Unofficial, may change without notice. */
object Api {
    private const val CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko"
    private const val USER =
        "login displayName profileImageURL(width:150) stream{title createdAt viewersCount game{name}}"

    /** The most recently fetched list, in display order. */
    @Volatile
    var lastLive: List<Channel> = emptyList()
        private set

    /**
     * Followed channels that are live, via the same query as the website's sidebar.
     * (currentUser.followedLiveUsers and currentUser.follows respond with "service error".)
     */
    suspend fun followedLive(): List<Channel> {
        val data = gql(
            "query{currentUser{id} personalSections(input:{sectionInputs:[FOLLOWED_SECTION]," +
                "recommendationContext:{platform:\"web\"}}){type items{... on PersonalSectionChannel{user{$USER}}}}}",
            strict = true,
        )
        if (data.isNull("currentUser")) throw LoginExpiredException()
        val section = data.optJSONArray("personalSections").objects()
            .firstOrNull { it.optString("type") == "FOLLOWED_SECTION" }
            ?: throw ApiException("Followed list missing from response")
        val items = section.optJSONArray("items").objects()
            .mapNotNull { it.optJSONObject("user")?.toChannel() }
        note("Followed: ${items.size}, live: ${items.count { it.live }}, last live at index ${items.indexOfLast { it.live }}")
        return items.filter { it.live }.distinctBy { it.login }.sortedByDescending { it.viewers }
            .also { lastLive = it }
    }

    suspend fun displayName(): String? =
        gql("query{currentUser{displayName}}").optJSONObject("currentUser")?.optString("displayName")

    suspend fun search(query: String): List<Channel> {
        val data = gql(
            "query(\$q:String!){searchFor(userQuery:\$q,platform:\"web\",options:{targets:[{index:CHANNEL}]})" +
                "{channels{edges{item{... on User{$USER}}}}}}",
            JSONObject().put("q", query),
        )
        return data.optJSONObject("searchFor")?.optJSONObject("channels")?.optJSONArray("edges").objects()
            .mapNotNull { it.optJSONObject("item")?.toChannel() }
            .distinctBy { it.login }
            .sortedByDescending { it.live }
    }

    /** The game of the channel's current or latest broadcast. Null if the channel didn't set one. */
    suspend fun lastGame(login: String): String? =
        gql("query(\$l:String!){user(login:\$l){lastBroadcast{game{name}}}}", JSONObject().put("l", login), strict = true)
            .optJSONObject("user")?.optJSONObject("lastBroadcast")?.optJSONObject("game")
            ?.optString("name")?.ifEmpty { null }

    /** The channels that are live, in the same order as [logins]. */
    suspend fun liveAmong(logins: List<String>): List<Channel> {
        val data = gql(
            "query(\$l:[String!]){users(logins:\$l){$USER}}",
            JSONObject().put("l", JSONArray(logins)),
            strict = true,
        )
        val live = data.optJSONArray("users").objects().mapNotNull { it.toChannel() }.filter { it.live }
        return logins.mapNotNull { login -> live.find { it.login == login } }
    }

    /** The biggest streams in a game, including ones you don't follow. */
    suspend fun liveInGame(game: String): List<Channel> {
        val data = gql(
            "query(\$g:String!){game(name:\$g){streams(first:30){edges{node{broadcaster{$USER}}}}}}",
            JSONObject().put("g", game),
            strict = true,
        )
        return data.optJSONObject("game")?.optJSONObject("streams")?.optJSONArray("edges").objects()
            .mapNotNull { it.optJSONObject("node")?.optJSONObject("broadcaster")?.toChannel() }
            .filter { it.live }
    }

    suspend fun audioStream(login: String): AudioStream {
        val data = try {
            accessToken(login, Store.token)
        } catch (e: LoginExpiredException) {
            // Better audio with ads than silence in the middle of the night.
            note("Session rejected, continuing logged out")
            accessToken(login, null)
        }
        val access = data.getJSONObject("streamPlaybackAccessToken")
        val value = access.getString("value")
        val claims = JSONObject(value)
        val params = mapOf(
            "platform" to "web", "player" to "twitchweb",
            "allow_source" to "true", "allow_audio_only" to "true",
            "p" to Random.nextInt(1_000_000, 9_999_999).toString(),
            "sig" to access.getString("signature"), "token" to value,
        ).entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        val (code, body) = http("https://usher.ttvnw.net/api/channel/hls/$login.m3u8?$params")
        if (code == 404) throw OfflineException()
        if (code != 200) throw IOException("Server responded $code")
        val url = pickAudio(body) ?: throw IOException("No audio stream found")
        // The turbo and hide_ads fields in the token are false even for Turbo accounts, so the account decides.
        val turbo = data.optJSONObject("currentUser")?.optBoolean("hasTurbo") == true
        val live = data.optJSONObject("user")?.optJSONObject("stream")
        return AudioStream(url, turbo || claims.optBoolean("subscriber"), live.startedAt(), live?.optString("title").orEmpty())
    }

    /** The audio-only variant, otherwise the one with the lowest bandwidth. */
    private fun pickAudio(master: String): String? {
        val lines = master.lines()
        val variants = lines.indices.filter { lines[it].startsWith("#EXT-X-STREAM-INF") }.mapNotNull { i ->
            val url = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
            url?.let { lines[i] to it.trim() }
        }
        val best = variants.firstOrNull { "audio_only" in it.first } ?: variants.minByOrNull {
            Regex("[:,]BANDWIDTH=(\\d+)").find(it.first)?.groupValues?.get(1)?.toLongOrNull() ?: Long.MAX_VALUE
        }
        return best?.second
    }

    private suspend fun accessToken(login: String, token: String?): JSONObject {
        val data = gql(
            "query(\$l:String!){currentUser{hasTurbo} user(login:\$l){stream{createdAt title}} streamPlaybackAccessToken(channelName:\$l,params:{platform:\"web\"," +
                "playerBackend:\"mediaplayer\",playerType:\"site\"}){value signature}}",
            JSONObject().put("l", login),
            token,
        )
        if (data.isNull("streamPlaybackAccessToken")) {
            throw if (token != null) LoginExpiredException() else IOException("No playback token returned")
        }
        return data
    }

    private suspend fun gql(
        query: String,
        variables: JSONObject = JSONObject(),
        token: String? = Store.token,
        strict: Boolean = false,
    ): JSONObject = withContext(Dispatchers.IO) {
        val payload = JSONObject().put("query", query).put("variables", variables).toString()
        val headers = buildMap {
            put("Client-ID", CLIENT_ID)
            put("Content-Type", "application/json")
            put("X-Device-Id", Store.deviceId)
            if (token != null) put("Authorization", "OAuth $token")
        }
        val (code, body) = http("https://gql.twitch.tv/gql", headers, payload)
        if (code == 401) throw LoginExpiredException()
        if (code != 200) throw IOException("Server responded $code")
        val json = JSONObject(body)
        json.optJSONArray("errors")?.let { 
            note("GQL error: $it")
            if (strict) throw ApiException("Server responded with an error")
        }
        json.optJSONObject("data") ?: throw IOException("Unexpected server response")
    }

    private suspend fun http(
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 10_000
            c.readTimeout = 10_000
            headers.forEach(c::setRequestProperty)
            if (body != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            val stream = if (code < 400) c.inputStream else c.errorStream
            code to stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        } finally {
            c.disconnect()
        }
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONObject?.startedAt(): Long? =
        this?.optString("createdAt")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

    private fun JSONObject.toChannel(): Channel? {
        val login = optString("login").ifEmpty { return null }
        val stream = optJSONObject("stream")
        return Channel(
            login = login,
            name = optString("displayName").ifEmpty { login },
            avatar = optString("profileImageURL"),
            title = stream?.optString("title").orEmpty(),
            game = stream?.optJSONObject("game")?.optString("name").orEmpty(),
            viewers = stream?.optInt("viewersCount") ?: 0,
            live = stream != null,
            startedAt = stream.startedAt(),
        )
    }
}
