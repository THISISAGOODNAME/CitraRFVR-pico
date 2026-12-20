package org.citra.citra_emu.spatial

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.VideoComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.SurfaceRenderTexture
import com.pico.spatial.core.ecs.resource.VideoMaterial
import com.pico.spatial.core.ecs.video.VideoDimensionMode
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.dsl.Form
import com.pico.spatial.ui.foundation.dsl.Placement
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import com.pico.spatial.ui.foundation.dsl.WindowContainer
import com.pico.spatial.ui.foundation.dsl.WindowContainerSize
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.resize.ContainerResizeRestriction
import kotlinx.coroutines.delay
import org.citra.citra_emu.NativeLibrary
import org.citra.citra_emu.R

private const val TOP_WINDOW = "citra_top"
private const val TOUCH_WINDOW = "citra_touch"

fun spatialGameWindows(scope: SpatialAppScope) = with(scope) {
    WindowContainer(
        id = TOP_WINDOW,
        targetActivity = SpatialGameActivity::class.java,
        form = Form.Planar,
        defaultSize = WindowContainerSize(width = 1200.dp, height = 720.dp),
        defaultResizeRestriction = ContainerResizeRestriction.UniformResizable,
    ) {
        val navigator = LocalSpatialNavigator.current
        SpatialGame.current?.let { game ->
            LaunchedEffect(game) {
                try {
                    navigator.openWindowContainer(TOUCH_WINDOW, "touch")
                } catch (e: IllegalStateException) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.e(TAG, "Could not open the touch window", e)
                    game.panelFailed()
                }
            }
            Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                GameScreen(game, top = true, Modifier.aspectRatio(5f / 3f))
            }
        }
    }
    WindowContainer(
        id = TOUCH_WINDOW,
        targetActivity = SpatialTouchActivity::class.java,
        form = Form.Planar,
        defaultSize = WindowContainerSize(width = 800.dp, height = 480.dp),
        defaultResizeRestriction = ContainerResizeRestriction.UniformResizable,
        placement = {
            containers.firstOrNull { it.id == TOP_WINDOW }?.let {
                Placement.bottom(it, 24.dp)
            } ?: Placement.none()
        },
    ) {
        SpatialGame.current?.let { game ->
            PicoTheme {
                Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                    Row(Modifier.aspectRatio(5f / 3f)) {
                        // Four fifths of this window is the exact 4:3 touch region.
                        GameScreen(game, top = false, Modifier.fillMaxHeight().weight(4f))
                        Controls(game, Modifier.fillMaxHeight().weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun GameScreen(game: SpatialGame, top: Boolean, modifier: Modifier) {
    val converter = LocalPhysicalLengthConverter.current
    BoxWithConstraints(modifier) {
        val width = converter.dpToLength(maxWidth, LengthUnit.Meters)
        val height = converter.dpToLength(maxHeight, LengthUnit.Meters)
        val entity = remember(game) { Entity() }
        var meshSize by remember(game) { mutableStateOf(width to height) }
        DisposableEffect(game) {
            onDispose { game.stop() }
        }
        SpatialView(
            modifier = Modifier.fillMaxSize(),
            initial = { content, _ ->
                val texture = SurfaceRenderTexture(
                    if (top) game.stereoWidth else game.touchWidth, game.screenHeight, 3
                )
                val dimension = if (top) VideoDimensionMode.SIDE_BY_SIDE else VideoDimensionMode.MONO
                val material = VideoMaterial(BlendingMode.OPAQUE, dimension, MaterialCullingMode.BACK, Color4.BLACK)
                if (!texture.valid || !material.valid) {
                    Log.e(TAG, "Invalid PICO video resources, top=$top")
                    texture.close()
                    entity.destroy()
                    game.panelFailed()
                } else {
                    material.bindSurfaceRenderTexture(texture)
                    val transform = TransformComponent()
                    entity.components[TransformComponent::class.java] = transform
                    val mesh = MeshResource.createPlane(width, height, 0f)
                    entity.components[VideoComponent::class.java] = VideoComponent(mesh, material)
                    content.addEntity(entity)
                    // Separate the video from the window backplate to avoid z-fighting.
                    val z = entity.convertPositionTo(Vector3.ZERO, null).z
                    entity.components[TransformComponent::class.java]?.setPosition(Vector3(0f, 0f, 0.01f - z))
                    Log.i(TAG, "Attached $dimension panel ${width}m x ${height}m")
                    game.attach(GamePanel(entity, texture), top)
                }
            },
            update = { _, _ ->
                if (!game.stopping && (meshSize.first != width || meshSize.second != height)) {
                    entity.components[VideoComponent::class.java]?.setMesh(MeshResource.createPlane(width, height, 0f))
                    meshSize = width to height
                }
            },
        )
        if (!top) {
            Box(Modifier.fillMaxSize().pointerInput(game) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    try {
                        game.touch(down.position.x / size.width, down.position.y / size.height, true)
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            change.consume()
                            if (!change.pressed) break
                            game.touch(change.position.x / size.width, change.position.y / size.height, false)
                        }
                    } finally {
                        game.releaseTouch()
                    }
                }
            })
        }
    }
}

@Composable
private fun Controls(game: SpatialGame, modifier: Modifier) {
    var fps by remember { mutableStateOf("…") }
    LaunchedEffect(game) {
        while (!game.stopping) {
            delay(1000)
            if (!game.stopping && !game.paused && NativeLibrary.isRunning()) {
                val stats = NativeLibrary.getPerfStats()
                fps = "%.0f FPS".format(stats[1])
            }
        }
    }
    Column(
        modifier.background(Color(0xff182132)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("${game.resolutionFactor}× · $fps", color = Color(0xffa8c8ef), fontSize = 16.sp)
        val key = Modifier.weight(1f).fillMaxWidth()
        GameButton(stringResource(R.string.button_select), key, NativeLibrary.ButtonType.BUTTON_SELECT)
        GameButton(stringResource(R.string.button_start), key, NativeLibrary.ButtonType.BUTTON_START)
        GameButton(if (game.stereo) "3D" else "2D", key) { game.applyStereo(!game.stereo) }
        GameButton(stringResource(if (game.paused) R.string.resume_emulation else R.string.pause_emulation), key) {
            game.togglePause()
        }
        GameButton(stringResource(R.string.emulation_close_game), key, exit = true) { game.stop() }
    }
}

@Composable
private fun GameButton(
    label: String,
    modifier: Modifier,
    code: Int? = null,
    exit: Boolean = false,
    click: () -> Unit = {},
) {
    var held by remember { mutableStateOf(false) }
    val input = if (code == null) Modifier.clickable(onClick = click) else Modifier.pointerInput(code) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            if (!NativeLibrary.isRunning()) return@awaitEachGesture
            try {
                held = true
                NativeLibrary.onGamePadEvent(
                    NativeLibrary.TOUCHSCREEN_DEVICE, code, NativeLibrary.ButtonState.PRESSED
                )
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    change.consume()
                    if (!change.pressed) break
                }
            } finally {
                held = false
                if (NativeLibrary.isRunning()) {
                    NativeLibrary.onGamePadEvent(
                        NativeLibrary.TOUCHSCREEN_DEVICE, code, NativeLibrary.ButtonState.RELEASED
                    )
                }
            }
        }
    }
    val color = when {
        held -> Color(0xff3D8BFF)
        exit -> Color(0xff743343)
        else -> Color(0xff314563)
    }
    Box(modifier.clip(RoundedCornerShape(14.dp)).background(color).then(input), contentAlignment = Alignment.Center) {
        Text(label, color = Color.White, fontSize = 17.sp)
    }
}
