package com.loomview.app.ui.viewer

import android.net.Uri
import androidx.lifecycle.ViewModel
import com.loomview.app.data.datastore.SettingsDataStore
import com.loomview.app.data.repository.HtmlFileRepository
import com.loomview.app.util.UrlPolicy
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class SetWallpaperViewModel @Inject constructor(
    private val settingsDataStore: SettingsDataStore,
    private val repository: HtmlFileRepository,
) : ViewModel() {

    /** Returns false (and stores nothing) when the file cannot be a wallpaper:
     *  non-content source, or no persisted grant to survive reboot (A-3). */
    suspend fun applyAsWallpaper(uri: Uri): Boolean {
        // SECURITY: only content:// documents may be stored as the wallpaper source (see UrlPolicy).
        // ViewerActivity already refuses other schemes; this is a second, independent check.
        if (!UrlPolicy.isAllowedSource(uri)) return false
        if (!repository.hasPersistedPermission(uri)) return false
        settingsDataStore.setWallpaperUri(uri.toString())
        return true
    }
}
