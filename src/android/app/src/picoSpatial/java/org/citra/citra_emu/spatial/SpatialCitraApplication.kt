package org.citra.citra_emu.spatial

import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import androidx.navigation.fragment.NavHostFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.pico.spatial.ui.foundation.dsl.launch
import org.citra.citra_emu.R
import org.citra.citra_emu.adapters.SpatialGameLauncher
import org.citra.citra_emu.model.Game
import org.citra.citra_emu.utils.GpuDriverHelper
import org.citra.citra_emu.vr.VrCitraApplication

class SpatialCitraApplication : VrCitraApplication(), SpatialGameLauncher {
    override fun onCreate() {
        super.onCreate()
        launch(::spatialGameWindows)
    }

    override fun openGame(library: AppCompatActivity, game: Game) {
        if (SpatialGame.current != null) return
        if (GpuDriverHelper.customDriverData.libraryName.isNullOrBlank()) {
            // The stock Space Pro Vulkan driver can crash during pipeline creation.
            MaterialAlertDialogBuilder(library)
                .setTitle(R.string.system_gpu_driver)
                .setMessage(R.string.spatial_driver_warning)
                .setPositiveButton(R.string.gpu_driver_manager) { _, _ ->
                    val host = library.supportFragmentManager
                        .findFragmentById(R.id.fragment_container) as NavHostFragment
                    host.navController.navigate(R.id.driverManagerFragment)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(R.string.select_gpu_driver_use_default) { _, _ -> startGame(library, game) }
                .show()
            return
        }
        startGame(library, game)
    }

    private fun startGame(library: AppCompatActivity, game: Game) {
        if (SpatialGame.current != null) return
        library.startActivity(Intent(library, SpatialGameActivity::class.java).apply {
            putExtra("SelectedGame", game.path)
            putExtra("SelectedTitleId", game.titleId)
        })
        library.moveTaskToBack(true)
    }
}
