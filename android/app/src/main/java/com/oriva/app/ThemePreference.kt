package com.oriva.app

import android.content.Context
import com.oriva.design.ThemeMode
import com.oriva.app.api.orivaPreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.map

class ThemePreference(context: Context) {
    private val preferences = context.applicationContext.orivaPreferences
    private val key = stringPreferencesKey("theme_mode")
    val mode = preferences.data.map { ThemeMode.fromValue(it[key]) }
    suspend fun save(value: ThemeMode) { preferences.edit { it[key] = value.value } }
}
