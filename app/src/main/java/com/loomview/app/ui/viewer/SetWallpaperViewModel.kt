package com.loomview.app.ui.viewer

import android.net.Uri
import androidx.lifecycle.ViewModel
import com.loomview.app.data.datastore.SettingsDataStore
import com.loomview.app.util.UrlPolicy
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class SetWallpaperViewModel @Inject constructor(
    private val settingsDataStore: SettingsDataStore,
) : ViewModel() {

    suspend fun applyAsWallpaper(uri: Uri) {
        // SECURITY: only content:// documents may be stored as the wallpaper source (see UrlPolicy).
        // ViewerActivity already refuses other schemes; this is a second, independent check.
        if (!UrlPolicy.isAllowedSource(uri)) return
        settingsDataStore.setWallpaperUri(uri.toString())
    }
}
