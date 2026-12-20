package org.citra.citra_emu.spatial

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.preference.PreferenceManager
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.VideoComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.SurfaceRenderTexture
import com.pico.spatial.core.ecs.resource.VideoMaterial
import com.pico.spatial.core.ecs.video.DisplayMode
import com.pico.spatial.core.ecs.video.VideoDimensionMode
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import kotlinx.coroutines.delay
import org.citra.citra_emu.CitraApplication
import org.citra.citra_emu.NativeLibrary
import org.citra.citra_emu.utils.DirectoryInitialization
import org.citra.citra_emu.utils.GameHelper
import org.citra.citra_emu.utils.PermissionsHandler
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

private const val TAG = "CitraSpatialPoC"
private val nativeInitialized = AtomicBoolean(false)
private external fun setSpatialLayout(topOnly: Boolean)

private fun initTurnipDriverIfAvailable(internalDir: File) {
    val zipFile = listOf(
        File("/sdcard/3DS/DRV/Turnip_Gen8_V41.zip"),
        File("/sdcard/3DS/CFG/gpu_drivers/Turnip_Gen8_V41.zip"),
    ).firstOrNull { it.exists() && it.isFile } ?: return

    val driverDir = File(internalDir, "gpu_driver").apply { mkdirs() }
    val redirectDir = File(internalDir, "gpu/vk_file_redirect").apply { mkdirs() }
    var libName: String? = driverDir.listFiles()?.firstOrNull { it.name.endsWith(".so") }?.name

    if (libName == null) {
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val outFile = File(driverDir, File(entry.name).name)
                    outFile.outputStream().use { out -> zis.copyTo(out) }
                    if (outFile.name.endsWith(".so")) {
                        libName = outFile.name
                    }
                }
                entry = zis.nextEntry
            }
        }
    }

    if (libName != null) {
        val hookLibPath = CitraApplication.appContext.applicationInfo.nativeLibraryDir + "/"
        NativeLibrary.initializeGpuDriver(
            hookLibPath,
            driverDir.absolutePath + "/",
            libName,
            redirectDir.absolutePath + "/",
        )
        Log.i(TAG, "Loaded custom Turnip driver: $libName from ${zipFile.name}")
    }
}

private fun ensureNativeInitialized(topScreenOnly: Boolean) {
    val internalDir = File(DirectoryInitialization.internalUserPath)
    File(internalDir, "config").mkdirs()
    File(internalDir, "log").mkdirs()
    setSpatialLayout(topScreenOnly)

    if (nativeInitialized.compareAndSet(false, true)) {
        val fileUri = Uri.fromFile(internalDir).toString()
        PermissionsHandler.setCitraDirectory(fileUri)
        DirectoryInitialization.userPath = fileUri
        NativeLibrary.createLogFile()
        NativeLibrary.logUserDirectory(internalDir.absolutePath)
        NativeLibrary.createConfigFile()
        runCatching { initTurnipDriverIfAvailable(internalDir) }
            .onFailure { Log.w(TAG, "initTurnipDriverIfAvailable: ${it.message}") }
        Log.i(TAG, "Native logging & config initialized at ${internalDir.absolutePath} (getUserDirectory=${NativeLibrary.getUserDirectory()})")
    }
}

// 3DS top screen is 400x240 (5:3). Side-by-side full stereo at 2x = 1600x480 (800x480 per eye).
private const val SURFACE_WIDTH_PX = 1600
private const val SURFACE_HEIGHT_PX = 480

// Plane dimensions in SpatialView (5:3 aspect ratio)
private const val PLANE_WIDTH_M = 0.60f
private const val PLANE_HEIGHT_M = 0.36f
// Keep the opaque video plane in front of the Compose background to avoid z-fighting.
private const val VIDEO_OFFSET_M = 0.01f

private fun Entity.applyVideoMode(stereo: Boolean): DisplayMode {
    val video = components[VideoComponent::class.java] ?: return DisplayMode.NONE
    val requested = if (stereo) DisplayMode.STEREO else DisplayMode.MONO
    video.setDisplayMode(requested)
    val actual = video.getDisplayMode()
    Log.i(TAG, "VideoComponent entity=$id requested=$requested actual=$actual")
    return actual
}

data class PocRomItem(
    val name: String,
    val path: String,
)

fun spatialPocApp(scope: SpatialAppScope) = with(scope) {
    DefaultWindowContainer {
        SpatialPocScreen(
            modifier = Modifier.windowConstraints(
                minWidth = 800.dp,
                maxWidth = 1800.dp,
                minHeight = 520.dp,
                maxHeight = 1100.dp,
            ),
        )
    }
}

private fun discoverRoms(): List<PocRomItem> {
    val found = LinkedHashMap<String, PocRomItem>()
    val exts = setOf("3ds", "cci", "cxi", "app", "elf", "axf")

    // Scan the PoC directory even when the standard frontend has no SAF grant.
    val romRoot = File("/sdcard/3DS/ROM")
    if (romRoot.exists() && romRoot.isDirectory) {
        romRoot.walkTopDown().maxDepth(3).forEach { f ->
            if (f.isFile && f.extension.lowercase() in exts) {
                found[f.absolutePath] = PocRomItem(f.nameWithoutExtension, f.absolutePath)
            }
        }
    }

    val prefs = PreferenceManager.getDefaultSharedPreferences(CitraApplication.appContext)
    if (!prefs.getString(GameHelper.KEY_GAME_PATH, null).isNullOrBlank()) {
        runCatching {
            GameHelper.getGames().forEach { game ->
                if (game.path.isNotBlank() && game.path !in found) {
                    found[game.path] = PocRomItem(game.title.ifBlank { game.filename }, game.path)
                }
            }
        }.onFailure { Log.w(TAG, "Cannot read game library", it) }
    }
    return found.values.sortedBy { it.name.lowercase() }
}

@Composable
fun SpatialPocScreen(modifier: Modifier = Modifier) {
    var roms by remember { mutableStateOf<List<PocRomItem>>(emptyList()) }
    var activeRom by remember { mutableStateOf<PocRomItem?>(null) }
    var isRunning by remember { mutableStateOf(false) }
    var isPaused by remember { mutableStateOf(false) }
    var isStereo by remember { mutableStateOf(true) }
    var topScreenOnly by remember { mutableStateOf(true) }
    var statusText by remember { mutableStateOf("Initializing SurfaceRenderTexture...") }

    var fpsText by remember { mutableStateOf("--") }
    var speedPct by remember { mutableDoubleStateOf(0.0) }

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var disposed by remember { mutableStateOf(false) }
    var stopping by remember { mutableStateOf(false) }
    var renderSurface by remember { mutableStateOf<Surface?>(null) }
    var videoEntity by remember { mutableStateOf<Entity?>(null) }
    var surfaceRenderTexture by remember { mutableStateOf<SurfaceRenderTexture?>(null) }

    fun releaseVideo() {
        videoEntity?.destroy()
        surfaceRenderTexture?.close()
        videoEntity = null
        surfaceRenderTexture = null
        renderSurface = null
    }

    fun stopRom() {
        if (!isRunning) return
        stopping = true
        statusText = "Stopping emulation..."
        // stopEmulation needs the native window, which is not ready during system.Load.
        fun stopWhenReady() {
            if (!stopping || !isRunning) return
            if (NativeLibrary.isRunning()) NativeLibrary.stopEmulation()
            else mainHandler.postDelayed(::stopWhenReady, 50)
        }
        stopWhenReady()
    }

    LaunchedEffect(Unit) {
        ensureNativeInitialized(topScreenOnly)
        roms = discoverRoms()
        Log.i(TAG, "Discovered ${roms.size} ROMs for Spatial PoC")
    }

    // Create Entity + VideoComponent + SurfaceRenderTexture once
    DisposableEffect(Unit) {
        val srt = SurfaceRenderTexture(SURFACE_WIDTH_PX, SURFACE_HEIGHT_PX, 3)
        val mesh = MeshResource.createPlane(PLANE_WIDTH_M, PLANE_HEIGHT_M, 0.0f)
        val videoMat = VideoMaterial(
            BlendingMode.OPAQUE,
            VideoDimensionMode.SIDE_BY_SIDE,
            MaterialCullingMode.BACK,
            Color4.BLACK,
        )
        if (srt.valid && videoMat.valid) {
            videoMat.bindSurfaceRenderTexture(srt)
        }
        val surface = srt.acquireSurface()
        val entity = Entity().apply {
            val transform = TransformComponent()
            transform.setPosition(Vector3(0f, 0f, 0f))
            transform.setScaleVector(Vector3(1f, 1f, 1f))
            components[TransformComponent::class.java] = transform
            components[VideoComponent::class.java] = VideoComponent(mesh, videoMat)
        }

        surfaceRenderTexture = srt
        renderSurface = surface
        videoEntity = entity
        statusText =
            "SRT valid=${srt.valid}, Surface valid=${surface?.isValid == true} (${SURFACE_WIDTH_PX}x${SURFACE_HEIGHT_PX})"
        Log.i(TAG, statusText)

        onDispose {
            disposed = true
            if (!isRunning) releaseVideo()
            else if (!stopping) stopRom()
        }
    }

    // Poll FPS & emulation speed while running
    LaunchedEffect(isRunning, isPaused) {
        while (isRunning) {
            delay(500)
            if (!isPaused && !stopping && NativeLibrary.isRunning()) {
                runCatching {
                    val stats = NativeLibrary.getPerfStats()
                    if (stats.size >= 3) {
                        fpsText = String.format("%.1f", stats[1])
                        speedPct = stats[2] * 100.0
                    }
                }
            }
        }
        fpsText = "--"
        speedPct = 0.0
    }

    fun startRom(rom: PocRomItem) {
        val surf = renderSurface
        if (surf == null || !surf.isValid) {
            statusText = "Error: SurfaceRenderTexture surface is invalid!"
            return
        }
        if (isRunning || disposed) return

        activeRom = rom
        isPaused = false
        statusText = "Launching ${rom.name} on Vulkan -> SurfaceRenderTexture..."
        Log.i(TAG, statusText)

        NativeLibrary.surfaceChanged(surf, true)
        isRunning = true
        val nativeRomPath = if (rom.path.startsWith("/")) {
            "!${rom.path}"
        } else {
            rom.path
        }
        Thread(
            {
                Log.i(TAG, "Starting NativeLibrary.run($nativeRomPath)")
                try {
                    NativeLibrary.run(nativeRomPath)
                } finally {
                    NativeLibrary.surfaceDestroyed()
                    Log.i(TAG, "NativeLibrary.run finished")
                    mainHandler.post {
                        isRunning = false
                        stopping = false
                        isPaused = false
                        activeRom = null
                        statusText = "Stopped. Select a ROM to test."
                        if (disposed) releaseVideo()
                    }
                }
            },
            "NativeEmulationSpatialPoC",
        ).start()
    }

    fun toggleStereo() {
        val mode = videoEntity?.applyVideoMode(!isStereo) ?: return
        isStereo = mode == DisplayMode.STEREO
        statusText = "DisplayMode -> $mode"
    }

    fun toggleLayout() {
        if (isRunning && !NativeLibrary.isRunning()) return
        topScreenOnly = !topScreenOnly
        setSpatialLayout(topScreenOnly)
        if (isRunning) NativeLibrary.updateFramebuffer(false)
        statusText = "Layout -> ${if (topScreenOnly) "Top Only (SBS)" else "Default (Top+Bottom)"}"
    }

    val baseWidth = 840.dp
    val baseHeight = 504.dp
    val density = LocalDensity.current
    var viewScaleX by remember { mutableStateOf(1f) }
    var viewScaleY by remember { mutableStateOf(1f) }

    PicoTheme {
        Column(
            modifier = modifier
                .fillMaxSize()
                .background(Color(0xE6181A20), RoundedCornerShape(24.dp))
                .clip(RoundedCornerShape(24.dp))
                .padding(16.dp),
        ) {
            // Header & telemetry bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Citra3D Spatial PoC (Stage 0: Vulkan -> SurfaceRenderTexture SBS 3D)",
                        color = Color.White,
                        fontSize = 20.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "$statusText | FPS: $fpsText (${String.format("%.0f", speedPct)}%)",
                        color = Color(0xFFB0BEC5),
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PocButton(if (isStereo) "Mode: 3D SBS" else "Mode: 2D Mono") { toggleStereo() }
                    PocButton(if (topScreenOnly) "Layout: Top" else "Layout: Dual") { toggleLayout() }
                    if (isRunning && !stopping) {
                        PocButton(if (isPaused) "Resume" else "Pause") {
                            if (!NativeLibrary.isRunning()) return@PocButton
                            isPaused = !isPaused
                            if (isPaused) NativeLibrary.pauseEmulation() else NativeLibrary.unPauseEmulation()
                        }
                        PocButton("Stop") { stopRom() }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Main split: left = ROM list, right = 3D SpatialView
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // ROM Selector Sidebar
                Column(
                    modifier = Modifier
                        .width(260.dp)
                        .fillMaxHeight()
                        .background(Color(0xFF23262E), RoundedCornerShape(16.dp))
                        .padding(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "ROMs (${roms.size})",
                            color = Color.White,
                            fontSize = 16.sp,
                        )
                        PocButton("Refresh") { roms = discoverRoms() }
                    }
                    Spacer(modifier = Modifier.height(8.dp))

                    if (roms.isEmpty()) {
                        Text(
                            text = "No ROMs found in /sdcard/3DS/ROM.\nGrant MANAGE_EXTERNAL_STORAGE via adb if needed.",
                            color = Color(0xFF90A4AE),
                            fontSize = 13.sp,
                        )
                    } else {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(roms, key = { it.path }) { rom ->
                                val selected = activeRom?.path == rom.path
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (selected) Color(0xFF3D8BFF) else Color(0xFF2E323D))
                                        .clickable(enabled = !isRunning) { startRom(rom) }
                                        .padding(horizontal = 10.dp, vertical = 10.dp),
                                ) {
                                    Text(
                                        text = rom.name,
                                        color = Color.White,
                                        fontSize = 14.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                // 3D Stereo Surface Viewport
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black)
                        .onSizeChanged { size ->
                            val bw = with(density) { baseWidth.toPx() }
                            val bh = with(density) { baseHeight.toPx() }
                            if (bw > 0f && bh > 0f) {
                                val uniform = minOf(size.width / bw, size.height / bh)
                                viewScaleX = uniform
                                viewScaleY = uniform
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    val entity = videoEntity
                    if (entity != null) {
                        SpatialView(
                            modifier = Modifier
                                .size(baseWidth, baseHeight)
                                .graphicsLayer {
                                    cameraDistance = Float.MAX_VALUE
                                    scaleX = viewScaleX
                                    scaleY = viewScaleY
                                    transformOrigin = TransformOrigin.Center
                                }
                                .background(Color.Transparent),
                            initial = { content, _ ->
                                content.addEntity(entity)
                                // PICO resolves the native component through its owning entity.
                                isStereo = entity.applyVideoMode(isStereo) == DisplayMode.STEREO
                                val globalPos = entity.convertPositionTo(Vector3.ZERO, null)
                                entity.components[TransformComponent::class.java]?.apply {
                                    setPosition(Vector3(position.x, position.y, VIDEO_OFFSET_M - globalPos.z))
                                }
                                Log.i(TAG, "Video plane z=${entity.convertPositionTo(Vector3.ZERO, null).z}")
                            },
                            update = { _, _ -> },
                        )
                    }

                    if (!isRunning) {
                        Text(
                            text = "Select a 3DS ROM on the left to launch\nVulkan -> SurfaceRenderTexture (3D SBS)",
                            color = Color(0xCCFFFFFF),
                            fontSize = 18.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PocButton(label: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        size = ButtonDefaults.Min,
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(0xFF3D8BFF),
            contentColor = Color.White,
        ),
    ) {
        Text(text = label, fontSize = 14.sp)
    }
}
