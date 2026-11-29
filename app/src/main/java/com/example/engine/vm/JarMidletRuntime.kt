package com.example.engine.vm

import com.example.data.model.J2meGame
import com.example.data.model.ResolutionProfile
import com.example.engine.DetectedInputProfile
import com.example.engine.GameHapticsController
import com.example.engine.J2meFramebuffer
import com.example.engine.J2meKeyCode
import com.example.engine.RetroToneSynth
import com.example.engine.games.J2meMidletGame
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Runs a resolution-verified (240x320 or 320x240) J2ME .jar MIDlet inside KafeME's
 * full pure-Kotlin CLDC 1.1 / MIDP 2.0 virtual machine.
 */
class JarMidletRuntime(
    private val game: J2meGame,
    private val rmsRootDir: File,
    private val synth: RetroToneSynth,
    private val haptics: GameHapticsController? = null
) : J2meMidletGame {

    override val resolution: ResolutionProfile = game.resolution
    override var softKeyLeftLabel: String = "L"
    override var softKeyRightLabel: String = "R"

    @Volatile
    override var inputProfile: DetectedInputProfile = DetectedInputProfile.NOKIA_DEFAULT
        private set

    @Volatile
    private var interpreter: JvmInterpreter? = null
    private var bootThread: Thread? = null
    private var inputExecutor: ExecutorService? = null
    private var elapsed = 0f

    @Volatile
    private var exitListener: (() -> Unit)? = null

    @Volatile
    private var autoSaveListener: (() -> Unit)? = null

    @Volatile
    override var hasRequestedExit: Boolean = false
        private set

    override fun setExitListener(listener: (() -> Unit)?) {
        exitListener = listener
    }

    override fun setAutoSaveListener(listener: (() -> Unit)?) {
        autoSaveListener = listener
    }

    override fun startApp() {
        destroyApp()
        hasRequestedExit = false
        val path = game.jarLocalPath ?: return
        val file = File(path)
        if (!file.exists()) return

        val gameRmsDir = File(rmsRootDir, "game_${game.id}").apply { mkdirs() }
        val vm = JvmInterpreter(
            jarFile = file,
            screenWidth = resolution.width,
            screenHeight = resolution.height,
            synth = synth,
            rmsRootDir = gameRmsDir,
            haptics = haptics,
            onMidletExit = {
                hasRequestedExit = true
                exitListener?.invoke()
            },
            onAutoSaved = {
                autoSaveListener?.invoke()
            },
            onInputProfileDetected = { detected ->
                inputProfile = detected
            }
        )
        interpreter = vm
        inputExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(null, r, "KafeME-Input-${game.id}", 2L * 1024L * 1024L).apply {
                isDaemon = true
                setUncaughtExceptionHandler { _, _ -> }
            }
        }

        // Boot MIDlet on a dedicated 2MB-stack VM thread so heavy loading never overflows or blocks UI
        bootThread = Thread(
            null,
            {
                try {
                    vm.loadAndStart(game.midletClass)
                } catch (_: Throwable) {
                    // Protect Android process from uncaught VM errors/OOM during heavy game boot
                }
            },
            "KafeME-Boot-${game.id}",
            2L * 1024L * 1024L
        ).apply {
            isDaemon = true
            setUncaughtExceptionHandler { _, _ -> }
            start()
        }
    }

    override fun reset() {
        elapsed = 0f
        startApp()
    }

    override fun keyPressed(keyCode: Int) {
        val vm = interpreter ?: return
        runCatching {
            inputExecutor?.execute {
                try {
                    vm.dispatchKeyPressed(keyCode)
                } catch (_: Throwable) {
                    // Never let an uncaught VM exception during keyPressed kill the Android process
                }
            }
        }
    }

    override fun keyReleased(keyCode: Int) {
        val vm = interpreter ?: return
        runCatching {
            inputExecutor?.execute {
                try {
                    vm.dispatchKeyReleased(keyCode)
                } catch (_: Throwable) {
                    // Never let an uncaught VM exception during keyReleased kill the Android process
                }
            }
        }
    }

    override fun tick(deltaSeconds: Float) {
        elapsed += deltaSeconds
        val vm = interpreter ?: return
        if (vm.hasMidletExited()) {
            hasRequestedExit = true
            return
        }
        vm.tickHost()
        inputProfile = vm.inputProfile
        softKeyLeftLabel = vm.leftSoftKeyLabel
        softKeyRightLabel = vm.rightSoftKeyLabel
    }

    override fun paint(fb: J2meFramebuffer) {
        val vm = interpreter
        if (vm != null && vm.hasRenderedFrame()) {
            vm.copyFrontBufferTo(fb)
            return
        }

        // Clean retro boot screen while the JAR's MIDlet initializes & paints its first frame
        fb.fillVerticalGradient(0, 0, fb.width, fb.height, 0xFF141622.toInt(), 0xFF0C0D14.toInt())
        fb.drawText(game.title.take(24), fb.width / 2, fb.height / 2 - 22, 0xFFFFFFFF.toInt(), centered = true)
        fb.drawText(
            "${resolution.label} MIDP-2.0",
            fb.width / 2,
            fb.height / 2 - 6,
            0xFFC0C4FF.toInt(),
            centered = true
        )
        val dots = ".".repeat(((elapsed * 3f).toInt() % 3) + 1)
        fb.drawText(
            "BOOTING VM$dots",
            fb.width / 2,
            fb.height / 2 + 14,
            0xFFA3A5B5.toInt(),
            centered = true
        )
    }

    override fun saveProgress() {
        interpreter?.flushSaves()
    }

    override fun onPauseLifecycle() {
        interpreter?.gracefulSaveAndPause()
    }

    override fun onResumeLifecycle() {
        interpreter?.resumeFromPause()
    }

    override fun setAudioEnabled(enabled: Boolean) {
        interpreter?.setAudioEnabled(enabled)
    }

    override fun setGameHapticsEnabled(enabled: Boolean) {
        haptics?.enabled = enabled
        interpreter?.setGameHapticsEnabled(enabled)
    }

    override fun destroyApp() {
        val vm = interpreter
        interpreter = null
        vm?.gracefulDestroyAndSave()
        inputExecutor?.shutdownNow()
        inputExecutor = null
        bootThread?.interrupt()
        bootThread = null
    }
}
