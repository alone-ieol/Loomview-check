package com.loomview.app.data.datastore

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import org.json.JSONObject
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

// C-3: a corrupted settings file is replaced with defaults instead of
// throwing on every read/write (which would break settings and wallpaper apply).
private val Context.dataStore by preferencesDataStore(
    name = "loomview_settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * 集中管理所有使用者可調設定，以及「目前作為桌布的 HTML 檔案 Uri」這個核心狀態。
 *
 * 注意：這裡只存 Uri 字串本身，不快取、不解析、不驗證檔案內容。
 * WallpaperService 啟動時只是把這個 Uri 丟給 WebView.loadUrl()，
 * 內容能不能正常渲染完全是該 HTML 自己的事。
 */
@Singleton
class SettingsDataStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private object Keys {
        val WALLPAPER_URI = stringPreferencesKey("wallpaper_uri")
        val RENDER_QUALITY = stringPreferencesKey("render_quality") // NATIVE / STANDARD / BATTERY_SAVER
        val FPS_CAP = intPreferencesKey("fps_cap") // 15 / 30 / 60
        val PAUSE_WHEN_SCREEN_OFF = booleanPreferencesKey("pause_when_screen_off")
        val DOWNGRADE_ON_LOW_BATTERY = booleanPreferencesKey("downgrade_on_low_battery")
        val DEFAULT_FOLDER_URI = stringPreferencesKey("default_folder_uri")
        val APP_THEME = stringPreferencesKey("app_theme") // LIGHT / DARK / SYSTEM
        val APP_LANGUAGE = stringPreferencesKey("app_language") // SYSTEM / EN / ZH_TW
        val ASSET_FOLDER_LINKS = stringPreferencesKey("asset_folder_links") // JSON: htmlUri -> treeUri
    }

    /**
     * A damaged settings file (IOException while reading) falls back to the defaults instead of throwing
     * into every collector; the wallpaper service and the UI both collect these flows.
     */
    private val safeData: Flow<Preferences> =
        context.dataStore.data.catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }

    /**
     * Unknown stored names (an enum value that a later version renamed or removed) fall back to the
     * default instead of crashing in valueOf().
     */
    private inline fun <reified E : Enum<E>> String?.toEnumOr(default: E): E =
        this?.let { name -> enumValues<E>().firstOrNull { it.name == name } } ?: default

    val wallpaperUri: Flow<String?> =
        safeData.map { it[Keys.WALLPAPER_URI] }

    suspend fun setWallpaperUri(uri: String) {
        context.dataStore.edit { it[Keys.WALLPAPER_URI] = uri }
    }

    val renderQuality: Flow<RenderQuality> =
        safeData.map { prefs -> prefs[Keys.RENDER_QUALITY].toEnumOr(RenderQuality.STANDARD) }

    suspend fun setRenderQuality(quality: RenderQuality) {
        context.dataStore.edit { it[Keys.RENDER_QUALITY] = quality.name }
    }

    val fpsCap: Flow<Int> =
        safeData.map { it[Keys.FPS_CAP] ?: 30 }

    suspend fun setFpsCap(fps: Int) {
        context.dataStore.edit { it[Keys.FPS_CAP] = fps }
    }

    val pauseWhenScreenOff: Flow<Boolean> =
        safeData.map { it[Keys.PAUSE_WHEN_SCREEN_OFF] ?: true }

    suspend fun setPauseWhenScreenOff(enabled: Boolean) {
        context.dataStore.edit { it[Keys.PAUSE_WHEN_SCREEN_OFF] = enabled }
    }

    val downgradeOnLowBattery: Flow<Boolean> =
        safeData.map { it[Keys.DOWNGRADE_ON_LOW_BATTERY] ?: true }

    suspend fun setDowngradeOnLowBattery(enabled: Boolean) {
        context.dataStore.edit { it[Keys.DOWNGRADE_ON_LOW_BATTERY] = enabled }
    }

    val defaultFolderUri: Flow<String?> =
        safeData.map { it[Keys.DEFAULT_FOLDER_URI] }

    suspend fun setDefaultFolderUri(uri: String) {
        context.dataStore.edit { it[Keys.DEFAULT_FOLDER_URI] = uri }
    }

    val appTheme: Flow<AppTheme> =
        safeData.map { prefs -> prefs[Keys.APP_THEME].toEnumOr(AppTheme.SYSTEM) }

    suspend fun setAppTheme(theme: AppTheme) {
        context.dataStore.edit { it[Keys.APP_THEME] = theme.name }
    }

    val appLanguage: Flow<AppLanguage> =
        safeData.map { prefs -> prefs[Keys.APP_LANGUAGE].toEnumOr(AppLanguage.SYSTEM) }

    suspend fun setAppLanguage(language: AppLanguage) {
        context.dataStore.edit { it[Keys.APP_LANGUAGE] = language.name }
    }

    /**
     * Asset folder links: HTML document URI -> SAF tree URI the user linked
     * to it in the Viewer. Only that tree is served to that document via the
     * virtual asset origin. A malformed stored value reads as no links.
     */
    val assetFolderLinks: Flow<Map<String, String>> =
        safeData.map { prefs -> decodeAssetFolderLinks(prefs[Keys.ASSET_FOLDER_LINKS]) }

    suspend fun setAssetFolderLink(htmlUri: String, treeUri: String) {
        context.dataStore.edit { prefs ->
            val links = decodeAssetFolderLinks(prefs[Keys.ASSET_FOLDER_LINKS]).toMutableMap()
            links[htmlUri] = treeUri
            prefs[Keys.ASSET_FOLDER_LINKS] = JSONObject(links as Map<*, *>).toString()
        }
    }

    suspend fun removeAssetFolderLink(htmlUri: String) {
        context.dataStore.edit { prefs ->
            val links = decodeAssetFolderLinks(prefs[Keys.ASSET_FOLDER_LINKS]).toMutableMap()
            links.remove(htmlUri)
            prefs[Keys.ASSET_FOLDER_LINKS] = JSONObject(links as Map<*, *>).toString()
        }
    }

    private fun decodeAssetFolderLinks(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return try {
            val json = JSONObject(raw)
            json.keys().asSequence().associateWith { json.getString(it) }
        } catch (_: Exception) {
            emptyMap()
        }
    }
}

enum class RenderQuality { NATIVE, STANDARD, BATTERY_SAVER }
enum class AppTheme { LIGHT, DARK, SYSTEM }
enum class AppLanguage { SYSTEM, EN, ZH_TW }
