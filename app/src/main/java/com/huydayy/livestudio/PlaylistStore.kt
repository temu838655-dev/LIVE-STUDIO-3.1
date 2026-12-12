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

internal data class SavedPlaylist(
    val name: String,
    val tracks: List<SavedPlaylistTrack>
)

private val Context.studioPlaylistDataStore by preferencesDataStore(
    name = "studio_playlist"
)

/** Small, ordered playlist persistence. Document read grants remain managed by Android. */
internal class PlaylistStore(context: Context) {
    private val appContext = context.applicationContext
    private val playlistKey = stringPreferencesKey("tracks_v1")
    private val namedPlaylistsKey = stringPreferencesKey("named_playlists_v1")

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


    /** Loads named playlists; migrates the previous single-playlist format when needed. */
    suspend fun loadAll(): List<SavedPlaylist> {
        val preferences = appContext.studioPlaylistDataStore.data.first()
        val encoded = preferences[namedPlaylistsKey]
        if (!encoded.isNullOrBlank()) {
            return try {
                val array = JSONArray(encoded)
                buildList {
                    for (index in 0 until array.length()) {
                        val item = array.optJSONObject(index) ?: continue
                        val name = item.optString("name").trim().takeIf(String::isNotEmpty) ?: continue
                        val tracksArray = item.optJSONArray("tracks") ?: JSONArray()
                        val tracks = buildList {
                            for (trackIndex in 0 until tracksArray.length()) {
                                val track = tracksArray.optJSONObject(trackIndex) ?: continue
                                val uri = track.optString("uri").takeIf(String::isNotBlank) ?: continue
                                val trackName = track.optString("name", "Bản nhạc")
                                val size = if (track.isNull("size")) null else track.optLong("size")
                                add(SavedPlaylistTrack(uri, trackName, size))
                            }
                        }
                        add(SavedPlaylist(name, tracks))
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }
        val legacyTracks = load()
        return if (legacyTracks.isEmpty()) emptyList() else listOf(SavedPlaylist("Playlist 1", legacyTracks))
    }

    suspend fun saveAll(playlists: List<SavedPlaylist>) {
        val array = JSONArray()
        playlists.forEach { playlist ->
            val tracks = JSONArray()
            playlist.tracks.forEach { track ->
                tracks.put(
                    JSONObject()
                        .put("uri", track.uri)
                        .put("name", track.name)
                        .put("size", track.sizeBytes ?: JSONObject.NULL)
                )
            }
            array.put(JSONObject().put("name", playlist.name).put("tracks", tracks))
        }
        appContext.studioPlaylistDataStore.edit { preferences ->
            preferences[namedPlaylistsKey] = array.toString()
        }
    }

    suspend fun clear() {
        appContext.studioPlaylistDataStore.edit { preferences ->
            preferences.remove(playlistKey)
        }
    }
}
