package me.rerere.rikkahub.ui.hooks

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow

@Composable
fun rememberSharedPreferenceString(
    keyForString: String,
    defaultValue: String? = null
): MutableState<String?> {
    val context = LocalContext.current
    val prefs = remember(context) {
        context.getSharedPreferences("rikkahub.preferences", Context.MODE_PRIVATE)
    }
    val stored = remember(prefs, keyForString, defaultValue) {
        mutableStateOf(prefs.getString(keyForString, defaultValue))
    }
    DisposableEffect(prefs, keyForString, defaultValue) {
        stored.value = prefs.getString(keyForString, defaultValue)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, changedKey ->
            if (changedKey == keyForString) {
                stored.value = sp.getString(keyForString, defaultValue)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return remember(prefs, keyForString, stored) {
        object : MutableState<String?> {
            override var value: String?
                get() = stored.value
                set(value) {
                    stored.value = value
                    prefs.edit { putString(keyForString, value) }
                }

            override fun component1(): String? = value
            override fun component2(): (String?) -> Unit = { value = it }
        }
    }
}

@Composable
fun rememberSharedPreferenceBoolean(
    keyForBoolean: String,
    defaultValue: Boolean = false
): MutableState<Boolean> {
    val context = LocalContext.current
    val prefs = remember(context) {
        context.getSharedPreferences("rikkahub.preferences", Context.MODE_PRIVATE)
    }
    val stored = remember(prefs, keyForBoolean, defaultValue) {
        mutableStateOf(prefs.getBoolean(keyForBoolean, defaultValue))
    }
    DisposableEffect(prefs, keyForBoolean, defaultValue) {
        stored.value = prefs.getBoolean(keyForBoolean, defaultValue)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, changedKey ->
            if (changedKey == keyForBoolean) {
                stored.value = sp.getBoolean(keyForBoolean, defaultValue)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return remember(prefs, keyForBoolean, stored) {
        object : MutableState<Boolean> {
            override var value: Boolean
                get() = stored.value
                set(value) {
                    stored.value = value
                    prefs.edit { putBoolean(keyForBoolean, value) }
                }

            override fun component1(): Boolean = value
            override fun component2(): (Boolean) -> Unit = { value = it }
        }
    }
}

fun Context.writeStringPreference(key: String, value: String?) {
    getSharedPreferences("rikkahub.preferences", Context.MODE_PRIVATE).edit {
        putString(key, value)
    }
}

fun Context.readStringPreference(key: String, defaultValue: String? = null): String? {
    return getSharedPreferences("rikkahub.preferences", Context.MODE_PRIVATE).getString(key, defaultValue)
}

fun Context.writeBooleanPreference(key: String, value: Boolean) {
    getSharedPreferences("rikkahub.preferences", Context.MODE_PRIVATE).edit {
        putBoolean(key, value)
    }
}

fun Context.readBooleanPreference(key: String, defaultValue: Boolean = false): Boolean {
    return getSharedPreferences("rikkahub.preferences", Context.MODE_PRIVATE).getBoolean(key, defaultValue)
}

fun SharedPreferences.getStringFlowForKey(keyForString: String, defaultValue: String? = null) =
    callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (keyForString == key) {
                trySend(getString(key, defaultValue))
            }
        }
        registerOnSharedPreferenceChangeListener(listener)
        if (contains(keyForString)) {
            send(
                getString(
                    keyForString,
                    defaultValue
                )
            ) // if you want to emit an initial pre-existing value
        }
        awaitClose { unregisterOnSharedPreferenceChangeListener(listener) }
    }.buffer(Channel.UNLIMITED) // so trySend never fails

fun SharedPreferences.getBooleanFlowForKey(keyForBoolean: String, defaultValue: Boolean = false) =
    callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (keyForBoolean == key) {
                trySend(getBoolean(key, defaultValue))
            }
        }
        registerOnSharedPreferenceChangeListener(listener)
        if (contains(keyForBoolean)) {
            send(
                getBoolean(
                    keyForBoolean,
                    defaultValue
                )
            ) // if you want to emit an initial pre-existing value
        }
        awaitClose { unregisterOnSharedPreferenceChangeListener(listener) }
    }.buffer(Channel.UNLIMITED) // so trySend never fails
