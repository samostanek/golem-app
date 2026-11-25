package app.golem.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** The app's one preferences file (favourites, SSH settings). */
internal val Context.golemStore by preferencesDataStore("golem")

/** Starred shot numbers, kept on the phone. */
class Favourites(context: Context) {
    private val store = context.applicationContext.golemStore
    private val key = stringSetPreferencesKey("favourite_shots")

    val shots: Flow<Set<Int>> = store.data.map { p -> p[key].orEmpty().mapNotNull(String::toIntOrNull).toSet() }

    suspend fun toggle(n: Int) {
        store.edit { p ->
            val cur = p[key].orEmpty()
            p[key] = if (n.toString() in cur) cur - n.toString() else cur + n.toString()
        }
    }
}
