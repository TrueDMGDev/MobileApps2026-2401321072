package com.truedmgdev.deckline

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.ui.setupWithNavController
import com.truedmgdev.deckline.databinding.ActivityMainBinding
import com.truedmgdev.deckline.domain.model.ThemeChoice
import com.truedmgdev.deckline.ui.ConnectionViewModel
import com.truedmgdev.deckline.ui.ImmersiveController
import com.truedmgdev.deckline.ui.WorkspaceViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {
    private val viewModel: WorkspaceViewModel by viewModels()
    private val connection: ConnectionViewModel by viewModels()
    private var immersive: ImmersiveController? = null
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null
    private var networkJob: kotlinx.coroutines.Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        immersive = ImmersiveController(this, binding.root)
        val host = supportFragmentManager.findFragmentById(R.id.nav_host) as NavHostFragment
        binding.navigation.setupWithNavController(host.navController)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.state.map {
                        it.selection.device
                    }.distinctUntilChanged().collect { connection.repository.select(it) }
                }
                viewModel.preferences.collect { prefs ->
                    val mode = when (prefs.theme) {
                        ThemeChoice.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                        ThemeChoice.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                        ThemeChoice.DARK -> AppCompatDelegate.MODE_NIGHT_YES
                    }
                    if (delegate.localNightMode != mode) delegate.localNightMode = mode
                    immersive?.enabled = prefs.immersive
                }
            }
        }
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive?.apply()
    }
    override fun onStart() {
        super.onStart()
        connection.repository.foreground(true)
        val manager = getSystemService(android.net.ConnectivityManager::class.java)
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) = changed()
            override fun onLost(network: android.net.Network) = changed()
            private fun changed() {
                runOnUiThread {
                    networkJob?.cancel()
                    networkJob =
                        lifecycleScope.launch {
                            kotlinx.coroutines.delay(750)
                            connection.repository.networkChanged()
                        }
                }
            }
        }
        networkCallback = callback
        manager.registerDefaultNetworkCallback(callback)
    }
    override fun onStop() {
        networkJob?.cancel()
        networkCallback?.let {
            getSystemService(
                android.net.ConnectivityManager::class.java
            ).unregisterNetworkCallback(it)
        }
        networkCallback = null
        connection.repository.foreground(false)
        super.onStop()
    }
    override fun onResume() {
        super.onResume()
        immersive?.apply()
    }
}
