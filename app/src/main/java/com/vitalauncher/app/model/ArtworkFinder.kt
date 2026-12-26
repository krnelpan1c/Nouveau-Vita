package com.vitalauncher.app.model

import android.content.Context
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import kotlin.coroutines.coroutineContext

private const val PREFS_NAME = "steamgriddb"
private const val KEY_API_KEY = "api_key"
private const val TIMEOUT_MS = 10_000
private const val MAX_IMAGE_BYTES = 30L * 1024 * 1024
private const val MAX_TRIES = 3

/** The kinds of artwork a card can use. [steamAssets] are Steam's names for it, best first. */
enum class ArtworkKind(val label: String, val steamAssets: List<String>, val gridDbPath: String, val gridDbQuery: String) {
    HERO("Hero", listOf("library_hero_2x", "library_hero"), "heroes", ""),
    HEADER("Header", listOf("header_2x", "header"), "grids", "?dimensions=920x430,460x215"),
}

sealed interface ArtworkResult {
    /** [file] is temporary, and the caller's to delete. */
    class Found(val file: File, val game: String, val official: Boolean) : ArtworkResult
    data object NotFound : ArtworkResult

    /** Steam has nothing, and SteamGridDB can't be asked without a working key. */
    class NeedsKey(val rejected: Boolean) : ArtworkResult
}

/**
 * Finds artwork for a game by name: Steam's own if the game is sold there, otherwise the highest
 * rated upload on SteamGridDB. Steam needs no account, but SteamGridDB needs the user's API key.
 */
class ArtworkFinder(
    private val context: Context,
    private val steamStore: String = "https://store.steampowered.com",
    private val steamApi: String = "https://api.steampowered.com",
    private val steamImages: String = "https://shared.steamstatic.com/store_item_assets",
    private val gridDb: String = "https://www.steamgriddb.com/api/v2",
) {
    private class Game(val id: Int, val name: String)
    private class HttpException(val code: Int) : IOException("HTTP $code")

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var apiKey: String
        get() = prefs.getString(KEY_API_KEY, null).orEmpty()
        // A pasted key can bring line breaks along, which aren't allowed in a header.
        set(value) = prefs.edit().putString(KEY_API_KEY, value.filter { it in '!'..'~' }).apply()

    /** @throws IOException if a service can't be reached. */
    suspend fun find(title: String, kind: ArtworkKind): ArtworkResult = withContext(Dispatchers.IO) {
        val key = apiKey
        try {
            var steamGame = findOnSteam(title)
            var gridDbGame: Game? = null
            if (steamGame == null && key.isNotEmpty()) {
                // SteamGridDB also knows abbreviations and other spellings, so try Steam again with its name.
                gridDbGame = findOnGridDb(title, key)
                steamGame = gridDbGame?.let { findOnSteam(it.name) }
            }
            steamGame?.let { game ->
                download(officialUrls(game.id, kind))?.let { return@withContext ArtworkResult.Found(it, game.name, official = true) }
            }
            if (key.isEmpty()) return@withContext ArtworkResult.NeedsKey(rejected = false)
            val game = gridDbGame ?: steamGame ?: return@withContext ArtworkResult.NotFound
            val source = if (gridDbGame != null) "game" else "steam"
            val urls = gridDbUrls("$gridDb/${kind.gridDbPath}/$source/${game.id}${kind.gridDbQuery}", key)
            download(urls)?.let { ArtworkResult.Found(it, game.name, official = false) } ?: ArtworkResult.NotFound
        } catch (e: HttpException) {
            if (e.code != HttpURLConnection.HTTP_UNAUTHORIZED) throw e
            ArtworkResult.NeedsKey(rejected = true)
        }
    }

    /** Only an exact match counts, since Steam's search returns something for almost any app's name. */
    private fun findOnSteam(title: String): Game? {
        val wanted = simplified(title)
        if (wanted.isEmpty()) return null
        val items = JSONObject(getText("$steamStore/api/storesearch/?l=english&cc=US&term=${encoded(title)}"))
            .optJSONArray("items") ?: return null
        return (0 until items.length()).map(items::getJSONObject)
            .firstOrNull { it.optString("type") == "app" && simplified(it.optString("name")) == wanted }
            ?.let { Game(it.getInt("id"), it.getString("name")) }
    }

    private fun officialUrls(appId: Int, kind: ArtworkKind): List<String> {
        val request = """{"ids":[{"appid":$appId}],"context":{"language":"english","country_code":"US"},""" +
            """"data_request":{"include_assets":true}}"""
        val assets = JSONObject(getText("$steamApi/IStoreBrowseService/GetItems/v1/?input_json=${encoded(request)}"))
            .optJSONObject("response")?.optJSONArray("store_items")?.optJSONObject(0)?.optJSONObject("assets")
            ?: return emptyList()
        val format = assets.optString("asset_url_format")
        if ("\${FILENAME}" !in format) return emptyList()
        return kind.steamAssets.map(assets::optString).filter(String::isNotEmpty)
            .map { "$steamImages/${format.replace("\${FILENAME}", it)}" }
    }

    private fun findOnGridDb(title: String, key: String): Game? {
        // A slash would end the path early even when encoded.
        val term = encoded(title.replace('/', ' ').replace('\\', ' ').trim())
        if (term.isEmpty()) return null
        val found = gridDbData("$gridDb/search/autocomplete/$term", key)
        return (found.firstOrNull { simplified(it.optString("name")) == simplified(title) } ?: found.firstOrNull())
            ?.let { Game(it.getInt("id"), it.getString("name")) }
    }

    private fun gridDbUrls(url: String, key: String): List<String> =
        gridDbData(url, key).sortedByDescending { it.optInt("score") }.map { it.optString("url") }.filter(String::isNotEmpty)

    private fun gridDbData(url: String, key: String): List<JSONObject> {
        val data = try {
            JSONObject(getText(url, key)).optJSONArray("data")
        } catch (e: HttpException) {
            if (e.code == HttpURLConnection.HTTP_NOT_FOUND) null else throw e
        } ?: return emptyList()
        return (0 until data.length()).mapNotNull(data::optJSONObject)
    }

    /** Saves the first of [urls] that turns out to be a usable image. */
    private suspend fun download(urls: List<String>): File? {
        for (url in urls.take(MAX_TRIES)) {
            val file = File.createTempFile("artwork", null, context.cacheDir)
            var usable = false
            try {
                open(url).use { input -> file.outputStream().use { input.copyAtMost(MAX_IMAGE_BYTES, it) } }
                coroutineContext.ensureActive()
                val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, size)
                usable = size.outWidth > 0 && size.outHeight > 0
                if (usable) return file
            } catch (_: HttpException) {
                // Listed but gone: try the next one.
            } finally {
                if (!usable) file.delete()
            }
        }
        return null
    }

    private fun getText(url: String, key: String? = null): String =
        open(url, key).use { it.readBytes().toString(Charsets.UTF_8) }

    private fun open(url: String, key: String? = null): InputStream {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        connection.setRequestProperty("User-Agent", "Android")
        if (key != null) {
            connection.setRequestProperty("Authorization", "Bearer $key")
            // Never hand the key on to wherever a redirect leads.
            connection.instanceFollowRedirects = false
        }
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw HttpException(code)
            return object : FilterInputStream(connection.inputStream) {
                override fun close() {
                    super.close()
                    connection.disconnect()
                }
            }
        } catch (e: Exception) {
            connection.disconnect()
            throw e
        }
    }

    private fun InputStream.copyAtMost(limit: Long, out: OutputStream) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = read(buffer)
            if (read < 0) return
            total += read
            if (total > limit) throw IOException("Image too large")
            out.write(buffer, 0, read)
        }
    }

    private companion object {
        val TRADEMARKS = Regex("[™®©]")
        val MARKS = Regex("\\p{M}")
        val NOT_ALPHANUMERIC = Regex("[^\\p{L}\\p{N}]")

        fun encoded(text: String): String =
            URLEncoder.encode(text.replace(TRADEMARKS, ""), "UTF-8").replace("+", "%20")

        /** [title] without the case, accents, punctuation and spacing that stores disagree on. */
        fun simplified(title: String): String =
            Normalizer.normalize(title.replace(TRADEMARKS, "").replace("&", "and"), Normalizer.Form.NFKD)
                .replace(MARKS, "").lowercase(Locale.ROOT).replace(NOT_ALPHANUMERIC, "")
    }
}
