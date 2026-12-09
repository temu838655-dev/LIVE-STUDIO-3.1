package com.huydayy.livestudio

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

internal data class SavedPlaylistTrack(
    val uri: String,
    val name: String,
    val sizeBytes: Long?
)

private val Context.studioPlaylistDataStore by preferencesDataStore(
    name = "studio_playlist"
)

/** Small, ordered playlist persistence. Document read grants remain managed by Android. */
internal class PlaylistStore(context: Context) {
    private val appContext = context.applicationContext
    private val playlistKey = stringPreferencesKey("tracks_v1")

    suspend fun load(): List<SavedPlaylistTrack> {
        val encoded = appContext.studioPlaylistDataStore.data.first()[playlistKey]
            ?: return emptyList()
        return try {
            val array = JSONArray(encoded)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val uri = item.optString("uri").takeIf(String::isNotBlank) ?: continue
                    val name = item.optString("name", "Bản nhạc")
                    val size = if (item.isNull("size")) null else item.optLong("size")
                    add(SavedPlaylistTrack(uri, name, size))
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun save(tracks: List<SavedPlaylistTrack>) {
        val array = JSONArray()
        tracks.forEach { track ->
            array.put(
                JSONObject()
                    .put("uri", track.uri)
                    .put("name", track.name)
                    .put("size", track.sizeBytes ?: JSONObject.NULL)
            )
        }
        appContext.studioPlaylistDataStore.edit { preferences ->
            preferences[playlistKey] = array.toString()
        }
    }

    suspend fun clear() {
        appContext.studioPlaylistDataStore.edit { preferences ->
            preferences.remove(playlistKey)
        }
    }
}
