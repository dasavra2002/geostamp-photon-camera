package com.geostamp.camera.photon

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import com.geostamp.camera.ui.GalleryScreen
import com.geostamp.camera.ui.GalleryState
import com.geostamp.camera.ui.SettingsScreen
import com.geostamp.camera.ui.theme.GeoStampTheme
import com.hinnka.mycamera.R

/**
 * GeoStamp's own screens inside the PhotonCamera app: stamp settings (watermark, GPS and
 * sensors, file names) and the photo reports gallery (map, PDF/CSV/KML, proof check).
 */
class GeoStampActivity : ComponentActivity() {

    enum class Screen { SETTINGS, GALLERY }

    private val screen = mutableStateOf(Screen.SETTINGS)

    private val locationPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        if (result.values.any { it }) GeoStamp.onLocationPermissionGranted()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GeoStamp.init(this)
        enableEdgeToEdge()
        screen.value = screenFrom(intent)
        if (savedInstanceState == null && !hasLocationPermission()) {
            locationPermission.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            )
        }
        setContent {
            GeoStampTheme(darkTheme = true) {
                val galleryScope = rememberCoroutineScope()
                val galleryState = remember { GalleryState(galleryScope) }
                var current by screen
                Scaffold(
                    bottomBar = {
                        NavigationBar {
                            NavigationBarItem(
                                selected = current == Screen.SETTINGS,
                                onClick = { current = Screen.SETTINGS },
                                icon = { Icon(Icons.Filled.Tune, contentDescription = null) },
                                label = { Text(stringResource(R.string.geostamp_tab_settings)) },
                            )
                            NavigationBarItem(
                                selected = current == Screen.GALLERY,
                                onClick = { current = Screen.GALLERY },
                                icon = { Icon(Icons.Filled.Map, contentDescription = null) },
                                label = { Text(stringResource(R.string.geostamp_tab_reports)) },
                            )
                        }
                    },
                ) { padding ->
                    Box(Modifier.fillMaxSize().padding(bottom = padding.calculateBottomPadding())) {
                        when (current) {
                            Screen.SETTINGS -> SettingsScreen(
                                settings = GeoStamp.settings,
                                repo = GeoStamp.repo,
                                cam = GeoStamp.cam,
                                geofenceManager = GeoStamp.geofences,
                                bluetoothGpsManager = GeoStamp.bluetooth,
                                onBack = { finish() },
                            )
                            Screen.GALLERY -> GalleryScreen(
                                state = galleryState,
                                settings = GeoStamp.settings,
                                repo = GeoStamp.repo,
                                onBack = { current = Screen.SETTINGS },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        screen.value = screenFrom(intent)
    }

    override fun onStart() {
        super.onStart()
        GeoStamp.start()
    }

    override fun onStop() {
        GeoStamp.stop()
        super.onStop()
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun screenFrom(intent: Intent?): Screen =
        intent?.getStringExtra(EXTRA_SCREEN)?.let { name -> Screen.entries.firstOrNull { it.name == name } }
            ?: Screen.SETTINGS

    companion object {
        private const val EXTRA_SCREEN = "geostamp_screen"

        fun intent(context: Context, screen: Screen = Screen.SETTINGS): Intent =
            Intent(context, GeoStampActivity::class.java).putExtra(EXTRA_SCREEN, screen.name)
    }
}
