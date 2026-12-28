package com.shushino.voicediary.data.manager

import android.content.Context
import androidx.annotation.Keep
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.draftDataStore: DataStore<Preferences> by preferencesDataStore(name = "draft_prefs")

// @Keep: this class crosses Gson reflection; R8 renaming its fields would corrupt
// drafts saved by earlier builds (keys would no longer match).
@Keep
data class EntryDraft(
    val title: String,
    val body: String,
    val mood: String,
    val tags: List<String>
)

@Singleton
class DraftManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val files: PrivateFiles
) {
    private val gson = Gson()

    private object Keys {
        val DRAFT = stringPreferencesKey("entry_draft")
    }

    private fun encode(json: String) = "sealed:" + java.util.Base64.getEncoder()
        .encodeToString(files.sealDraft(json.toByteArray()))

    suspend fun migrate() {
        context.draftDataStore.edit { prefs ->
            val old = prefs[Keys.DRAFT] ?: return@edit
            if (!old.startsWith("sealed:")) prefs[Keys.DRAFT] = encode(old)
        }
    }

    private fun key(id: Long?) = if (id == null) Keys.DRAFT else stringPreferencesKey("entry_draft_$id")

    fun draftFlow(id: Long?): Flow<EntryDraft?> = context.draftDataStore.data.map { preferences ->
        preferences[key(id)]?.let { decodeDraft(it, files) }
    }

    suspend fun saveDraft(draft: EntryDraft, id: Long?) {
        context.draftDataStore.edit { preferences ->
            preferences[key(id)] = encode(gson.toJson(draft))
        }
    }

    suspend fun clearDraft(id: Long?) {
        context.draftDataStore.edit { preferences ->
            preferences.remove(key(id))
        }
    }
}

internal fun decodeDraft(raw: String, files: PrivateFiles): EntryDraft {
    val text = if (raw.startsWith("sealed:")) {
        files.openDraft(java.util.Base64.getDecoder().decode(raw.removePrefix("sealed:"))).decodeToString()
    } else raw
    val draft = requireNotNull(Gson().fromJson(text, EntryDraft::class.java))
    // Gson can populate non-null Kotlin properties with null.
    requireNotNull(draft.title)
    requireNotNull(draft.body)
    requireNotNull(draft.mood)
    requireNotNull(draft.tags).forEach { requireNotNull(it) }
    return draft
}
