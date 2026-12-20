package org.citra.citra_emu.spatial

import com.pico.spatial.ui.foundation.dsl.launch
import org.citra.citra_emu.CitraApplication

class SpatialCitraApplication : CitraApplication() {
    override fun onCreate() {
        super.onCreate()
        launch(::spatialPocApp)
    }
}
