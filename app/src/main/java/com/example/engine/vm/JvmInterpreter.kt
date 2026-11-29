package com.example.engine.vm

import com.example.engine.DetectedInputProfile
import com.example.engine.GameHapticsController
import com.example.engine.J2meFramebuffer
import com.example.engine.J2meInputDetector
import com.example.engine.J2meKeyCode
import com.example.engine.RetroToneSynth
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

/**
 * Records actual runtime graphics dimensions while running a JAR headlessly in a background
 * resolution probe (using a neutral 480x640 offscreen canvas so hardcoded 320x240 / 240x320 /
 * 176x220 / 128x160 games reveal their true native viewport regardless of wrong metadata).
 */
class ResolutionProbeRecorder(
    val probeWidth: Int,
    val probeHeight: Int
) {
    val clipOrFillVotes = ConcurrentHashMap<Pair<Int, Int>, Int>()
    val offscreenBufferVotes = ConcurrentHashMap<Pair<Int, Int>, Int>()
    val drawExtentVotes = ConcurrentHashMap<Pair<Int, Int>, Int>()
    val decodedImageVotes = ConcurrentHashMap<Pair<Int, Int>, Int>()
    val paintedBoundsVotes = ConcurrentHashMap<Pair<Int, Int>, Int>()
    val paintFrames = AtomicInteger(0)
    val getWidthCalls = AtomicInteger(0)
    val getHeightCalls = AtomicInteger(0)

    private fun addVote(map: ConcurrentHashMap<Pair<Int, Int>, Int>, w: Int, h: Int, weight: Int) {
        if (w < 96 || h < 96 || w > 1024 || h > 1024) return
        if (w == probeWidth && h == probeHeight) return
        val key = w to h
        map.merge(key, weight) { a, b -> a + b }
    }

    fun recordClipOrFill(x: Int, y: Int, w: Int, h: Int) {
        if (w == probeWidth && h == probeHeight) return
        if (x in -4..4 && y in -4..4 && w >= 120 && h >= 120) {
            addVote(clipOrFillVotes, w, h, 3)
        }
    }

    fun recordOffscreenBuffer(w: Int, h: Int) {
        if (w == probeWidth && h == probeHeight) return
        if (w >= 120 && h >= 120) {
            addVote(offscreenBufferVotes, w, h, 5)
        }
    }

    fun recordDecodedImage(w: Int, h: Int) {
        if (w >= 120 && h >= 120) {
            addVote(decodedImageVotes, w, h, 2)
        }
    }

    fun recordDrawExtent(x: Int, y: Int, w: Int, h: Int) {
        if (w == probeWidth && h == probeHeight) return
        if (w >= 120 && h >= 120) {
            val weight = if (x in -4..4 && y in -4..4) 3 else 1
            addVote(drawExtentVotes, w, h, weight)
        }
    }

    fun recordPaintedFrame(fb: J2meFramebuffer, sentinelArgb: Int) {
        paintFrames.incrementAndGet()
        val px = fb.pixels
        val w = fb.width
        val h = fb.height
        if (px.size < w * h) return

        // Use the bottom-right corner pixel as the background color (either untouched sentinel or
        // the solid clear color if the game did fillRect(0, 0, getWidth(), getHeight())).
        val cornerColor = px[(h - 1) * w + (w - 1)]
        val bgColor = if (cornerColor == sentinelArgb) sentinelArgb else cornerColor

        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1
        // Step by 2 pixels for ultra-fast scan (<0.3ms on 480x640)
        var y = 0
        while (y < h) {
            val rowOff = y * w
            var x = 0
            while (x < w) {
                if (px[rowOff + x] != bgColor) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
                x += 2
            }
            y += 2
        }

        if (maxX > minX && maxY > minY) {
            // Refine right/bottom edges by 1px to avoid 2px stepping rounding error
            if (maxX + 1 < w && px[maxY * w + maxX + 1] != bgColor) maxX++
            if (maxY + 1 < h && px[(maxY + 1) * w + maxX] != bgColor) maxY++

            val spanW = maxX - minX + 1
            val spanH = maxY - minY + 1
            // Ignore full-probe-canvas fills (meaning game dynamically filled 480x640)
            if (spanW < w - 16 || spanH < h - 16) {
                val snapped = snapNearKnownResolution(spanW, spanH)
                if (snapped != null) {
                    addVote(paintedBoundsVotes, snapped.first, snapped.second, 4)
                } else {
                    val extentW = maxX + 1
                    val extentH = maxY + 1
                    val snappedExtent = snapNearKnownResolution(extentW, extentH)
                    if (snappedExtent != null) {
                        addVote(paintedBoundsVotes, snappedExtent.first, snappedExtent.second, 4)
                    } else if (spanW >= 110 && spanH >= 110) {
                        addVote(paintedBoundsVotes, extentW, extentH, 1)
                    }
                }
            }
        }
    }

    fun hasStrongSignal(): Boolean {
        val frames = paintFrames.get()
        if (frames < 1) return false
        val maxKnown = listOf(clipOrFillVotes, offscreenBufferVotes, drawExtentVotes, paintedBoundsVotes)
            .flatMap { it.entries }
            .filter { isExactKnownResolution(it.key) }
            .maxOfOrNull { it.value } ?: 0
        return (frames >= 2 && maxKnown >= 6) || frames >= 6
    }

    companion object {
        private val KNOWN_RESOLUTIONS = listOf(
            240 to 320,
            320 to 240,
            128 to 160,
            160 to 128,
            128 to 128,
            132 to 176,
            176 to 208,
            176 to 220,
            220 to 176,
            208 to 208,
            240 to 240,
            240 to 400,
            400 to 240,
            240 to 432,
            352 to 416,
            360 to 640,
            640 to 360
        )

        fun isExactKnownResolution(dim: Pair<Int, Int>): Boolean = dim in KNOWN_RESOLUTIONS

        fun snapNearKnownResolution(w: Int, h: Int): Pair<Int, Int>? {
            for ((kw, kh) in KNOWN_RESOLUTIONS) {
                if (kotlin.math.abs(w - kw) <= 6 && kotlin.math.abs(h - kh) <= 6) {
                    return kw to kh
                }
            }
            return null
        }
    }
}

/**
 * High-performance pure-Kotlin CLDC 1.1 / MIDP 2.0 JVM bytecode interpreter.
 * Executes real J2ME .jar archives without DexClassLoader (100% Play-policy compliant):
 * - Full JVM opcode set (int/long/float/double, switches, multianewarray, exceptions)
 * - Pre-resolved constant pool & cached method dispatch for heavy Gameloft/MIDP games
 * - Multi-threaded java.lang.Thread execution with 2MB VM stacks and safe exception isolation
 * - Double-buffered Canvas / GameCanvas rendering with live key states and key events
 */
class JvmInterpreter(
    private val jarFile: File,
    val screenWidth: Int,
    val screenHeight: Int,
    private val synth: RetroToneSynth,
    rmsRootDir: File,
    private val haptics: GameHapticsController? = null,
    private val onMidletExit: (() -> Unit)? = null,
    private val onAutoSaved: (() -> Unit)? = null,
    private val onInputProfileDetected: ((DetectedInputProfile) -> Unit)? = null,
    val probeMode: Boolean = false,
    val probeRecorder: ResolutionProbeRecorder? = null
) {
    private val classes = ConcurrentHashMap<String, ParsedClassFile>()
    private val resources = ConcurrentHashMap<String, ByteArray>()
    private val manifestProperties = ConcurrentHashMap<String, String>()
    private val staticFields = ConcurrentHashMap<String, Any>()
    private val fieldKeyCache = ConcurrentHashMap<String, String>()
    private val methodCache = ConcurrentHashMap<String, Any>()
    private val initializedClasses = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val activeThreads = Collections.synchronizedList(ArrayList<Thread>())
    private val serialQueue = ConcurrentLinkedQueue<() -> Unit>()
    private val running = AtomicBoolean(true)
    private val midletExited = AtomicBoolean(false)
    private val repaintRequested = AtomicBoolean(true)
    private val hasPaintedOnce = AtomicBoolean(false)
    private val keyStateMask = AtomicInteger(0)

    internal val backBuffer: J2meFramebuffer = if (probeMode) {
        J2meFramebuffer.createOffscreen(screenWidth, screenHeight)
    } else {
        J2meFramebuffer(screenWidth, screenHeight)
    }
    private val frontBuffer: J2meFramebuffer = if (probeMode) {
        J2meFramebuffer.createOffscreen(screenWidth, screenHeight)
    } else {
        J2meFramebuffer(screenWidth, screenHeight)
    }
    internal val gameCanvasBuffer: J2meFramebuffer = if (probeMode) {
        J2meFramebuffer.createOffscreen(screenWidth, screenHeight)
    } else {
        J2meFramebuffer(screenWidth, screenHeight)
    }
    private val bufferLock = Any()

    internal val mediaManager = J2meMediaPlayerManager(this, synth, rmsRootDir).apply {
        if (probeMode) setGlobalAudioEnabled(false)
    }
    private val bridge = MidpNativeBridge(this, rmsRootDir)

    private val currentVmThread = ThreadLocal<VmObject>()
    private val mainThreadFallback = VmObject("java/lang/Thread")

    @Volatile
    var canvasObject: VmObject? = null
        private set

    @Volatile
    var midletObject: VmObject? = null
        private set

    @Volatile
    var loadedClassCount: Int = 0
        private set

    @Volatile
    var leftSoftKeyLabel: String = "L"
        private set

    @Volatile
    var rightSoftKeyLabel: String = "R"
        private set

    @Volatile
    var statusMessage: String = "Loading MIDP-2.0 archive..."
        private set

    @Volatile
    var inputProfile: DetectedInputProfile = DetectedInputProfile.NOKIA_DEFAULT
        private set

    fun loadAndStart(entryMidletClass: String): Boolean {
        return try {
            ZipFile(jarFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val bytes = zip.getInputStream(entry).readBytes()
                    when {
                        entry.name.equals("META-INF/MANIFEST.MF", ignoreCase = true) -> {
                            parseManifest(bytes)
                        }
                        entry.name.endsWith(".class", ignoreCase = true) -> {
                            ClassFileParser.parse(bytes)?.let { parsed ->
                                classes[parsed.thisClassName] = parsed
                            }
                        }
                        else -> {
                            val clean = entry.name.removePrefix("/")
                            resources[clean] = bytes
                            resources["/$clean"] = bytes
                        }
                    }
                }
            }
            loadedClassCount = classes.size

            // Auto-detect whether this JAR expects Nokia, Motorola, or Siemens key codes
            // BEFORE any static initializers, constructors, or startApp() execute.
            val detectedInput = J2meInputDetector.detect(classes, manifestProperties, jarFile.name)
            inputProfile = detectedInput
            onInputProfileDetected?.invoke(detectedInput)

            val normalized = entryMidletClass.replace('.', '/')
            val midletCls = classes[normalized]
                ?: classes.values.firstOrNull { isSubclassOf(it.thisClassName, "javax/microedition/midlet/MIDlet") }
                ?: classes.values.firstOrNull()

            if (midletCls != null && running.get()) {
                ensureClassInitialized(midletCls.thisClassName)
                val obj = VmObject(midletCls.thisClassName)
                midletObject = obj
                runCatching { invokeVirtual(obj, "<init>", "()V", arrayOf(obj), unlimitedSteps = !probeMode) }
                runCatching { invokeVirtual(obj, "startApp", "()V", arrayOf(obj), unlimitedSteps = !probeMode) }
            }

            // If startApp() didn't call Display.setCurrent yet, locate the primary Canvas subclass
            if (canvasObject == null && running.get()) {
                val canvasCls = classes.values.firstOrNull { cls ->
                    isSubclassOf(cls.thisClassName, "javax/microedition/lcdui/Canvas") ||
                        isSubclassOf(cls.thisClassName, "com/nokia/mid/ui/FullCanvas") ||
                        cls.findMethod("paint") != null
                }
                if (canvasCls != null) {
                    val cObj = instantiateClass(canvasCls.thisClassName)
                    if (cObj != null) {
                        setCurrentDisplayable(cObj)
                    }
                }
            }

            // Drain any queued showNotify / sizeChanged / callSerially callbacks after startApp finishes
            drainSerialQueue()

            // Trigger an initial paint immediately
            serviceRepaintNow()
            drainSerialQueue()
            statusMessage = "Running ($loadedClassCount classes)"
            true
        } catch (ex: Throwable) {
            statusMessage = "VM Error: ${ex.message}"
            false
        }
    }

    fun stopAll() {
        running.set(false)
        haptics?.cancel()
        mediaManager.releaseAll()
        if (!probeMode) {
            bridge.flushAllRecordStores()
        }
        synchronized(activeThreads) {
            activeThreads.forEach { t -> runCatching { t.interrupt() } }
            activeThreads.clear()
        }
    }

    fun requestStop() {
        running.set(false)
    }

    fun requestMidletExit() {
        if (probeMode) {
            running.set(false)
            return
        }
        haptics?.cancel()
        mediaManager.releaseAll()
        bridge.flushAllRecordStores()
        onAutoSaved?.invoke()
        running.set(false)
        synchronized(activeThreads) {
            activeThreads.forEach { t -> runCatching { t.interrupt() } }
        }
        if (midletExited.compareAndSet(false, true)) {
            onMidletExit?.invoke()
        }
    }

    fun hasMidletExited(): Boolean = midletExited.get()

    fun notifyAutoSaved() {
        if (!probeMode) onAutoSaved?.invoke()
    }

    fun flushSaves() {
        if (probeMode) return
        bridge.flushAllRecordStores()
        onAutoSaved?.invoke()
    }

    fun setAudioEnabled(enabled: Boolean) {
        if (!probeMode) {
            mediaManager.setGlobalAudioEnabled(enabled)
        }
    }

    fun setGameHapticsEnabled(enabled: Boolean) {
        if (!probeMode) {
            haptics?.enabled = enabled
        }
    }

    internal fun vibrateDevice(durationMs: Long, intensityPercent: Int = 78): Boolean {
        if (probeMode) return false
        return haptics?.vibrate(durationMs, intensityPercent) ?: false
    }

    internal fun cancelVibration() {
        if (!probeMode) haptics?.cancel()
    }

    internal fun isVibrationSupported(): Boolean {
        if (probeMode) return false
        return haptics?.isSupported() ?: false
    }

    fun gracefulSaveAndPause() {
        haptics?.cancel()
        mediaManager.pauseAll()
        if (!running.get() || probeMode) {
            if (!probeMode) bridge.flushAllRecordStores()
            return
        }
        val t = Thread(
            null,
            {
                try {
                    canvasObject?.let { invokeVirtual(it, "hideNotify", "()V", arrayOf(it)) }
                    midletObject?.let { invokeVirtual(it, "pauseApp", "()V", arrayOf(it)) }
                } catch (_: Throwable) {
                }
            },
            "KafeME-PauseSave",
            1024L * 1024L
        )
        t.isDaemon = true
        t.start()
        runCatching { t.join(450L) }
        bridge.flushAllRecordStores()
        onAutoSaved?.invoke()
    }

    fun resumeFromPause() {
        if (!running.get() || probeMode) return
        mediaManager.resumePaused()
        canvasObject?.let { disp ->
            serialQueue.offer {
                try {
                    invokeVirtual(disp, "showNotify", "()V", arrayOf(disp))
                } catch (_: Throwable) {
                }
                requestRepaint()
            }
        }
    }

    fun gracefulDestroyAndSave() {
        if (!probeMode && !midletExited.get() && running.get()) {
            val midlet = midletObject
            if (midlet != null) {
                val t = Thread(
                    null,
                    {
                        try {
                            invokeVirtual(midlet, "destroyApp", "(Z)V", arrayOf(midlet, 1))
                        } catch (_: Throwable) {
                        }
                    },
                    "KafeME-DestroySave",
                    1024L * 1024L
                )
                t.isDaemon = true
                t.start()
                runCatching { t.join(550L) }
            }
        }
        mediaManager.releaseAll()
        if (!probeMode) {
            bridge.flushAllRecordStores()
            onAutoSaved?.invoke()
        }
        stopAll()
    }

    fun isRunning(): Boolean = running.get()

    fun hasRenderedFrame(): Boolean = hasPaintedOnce.get()

    fun copyFrontBufferTo(dst: J2meFramebuffer) {
        synchronized(bufferLock) {
            dst.copyFrom(frontBuffer)
        }
    }

    fun tickHost() {
        if (!running.get()) return
        if (repaintRequested.getAndSet(false)) {
            serviceRepaintNow()
        }
        drainSerialQueue()
    }

    fun enqueueSerially(runnable: VmObject) {
        if (!running.get()) return
        serialQueue.offer {
            try {
                invokeVirtual(runnable, "run", "()V", arrayOf(runnable), unlimitedSteps = !probeMode)
            } catch (_: Throwable) {
            }
        }
    }

    private fun drainSerialQueue() {
        var count = 0
        while (running.get() && count++ < 16) {
            val task = serialQueue.poll() ?: break
            try {
                task()
            } catch (_: Throwable) {
            }
        }
    }

    fun requestRepaint() {
        repaintRequested.set(true)
    }

    fun servicePendingRepaint() {
        if (repaintRequested.getAndSet(false)) {
            serviceRepaintNow()
        }
    }

    fun serviceRepaintNow() {
        val disp = canvasObject ?: return
        if (!running.get()) return
        val paintTarget = resolveMethod(disp.className, "paint", "(Ljavax/microedition/lcdui/Graphics;)V")
            ?: resolveMethod(disp.className, "paint", null)

        if (paintTarget != null) {
            synchronized(bufferLock) {
                backBuffer.resetState()
                if (probeMode) {
                    backBuffer.clearRaw(PROBE_SENTINEL_ARGB)
                }
                val g = VmGraphics(backBuffer)
                try {
                    executeMethod(
                        cls = paintTarget.first,
                        method = paintTarget.second,
                        args = arrayOf(disp, g),
                        depth = 0,
                        unlimitedSteps = !probeMode
                    )
                } catch (_: Throwable) {
                }
                if (probeMode) {
                    probeRecorder?.recordPaintedFrame(backBuffer, PROBE_SENTINEL_ARGB)
                }
                frontBuffer.copyFrom(backBuffer)
                hasPaintedOnce.set(true)
            }
            return
        }

        // High-level MIDP Displayable fallback (List / Form / Alert — e.g. language selector menus)
        if (isHighLevelDisplayable(disp)) {
            synchronized(bufferLock) {
                backBuffer.resetState()
                renderHighLevelDisplayable(disp, backBuffer)
                frontBuffer.copyFrom(backBuffer)
                hasPaintedOnce.set(true)
            }
        }
    }

    fun getGameCanvasGraphics(): VmGraphics {
        gameCanvasBuffer.resetState()
        if (probeMode) {
            gameCanvasBuffer.clearRaw(PROBE_SENTINEL_ARGB)
        }
        return VmGraphics(gameCanvasBuffer)
    }

    fun copyGameCanvasTo(dst: J2meFramebuffer) {
        synchronized(bufferLock) {
            dst.copyFrom(gameCanvasBuffer)
        }
    }

    fun flushGameCanvas() {
        synchronized(bufferLock) {
            if (probeMode) {
                probeRecorder?.recordPaintedFrame(gameCanvasBuffer, PROBE_SENTINEL_ARGB)
            }
            frontBuffer.copyFrom(gameCanvasBuffer)
            hasPaintedOnce.set(true)
        }
    }

    fun setCurrentDisplayable(disp: VmObject) {
        val prev = canvasObject
        canvasObject = disp
        updateSoftKeyLabelsFor(disp)
        serialQueue.offer {
            if (prev != null && prev !== disp) {
                try { invokeVirtual(prev, "hideNotify", "()V", arrayOf(prev)) } catch (_: Throwable) {}
            }
            try { invokeVirtual(disp, "sizeChanged", "(II)V", arrayOf(disp, screenWidth, screenHeight)) } catch (_: Throwable) {}
            try { invokeVirtual(disp, "showNotify", "()V", arrayOf(disp)) } catch (_: Throwable) {}
            repaintRequested.set(true)
        }
        repaintRequested.set(true)
    }

    fun updateSoftKeyLabelsFor(disp: VmObject) {
        @Suppress("UNCHECKED_CAST")
        val cmds = disp.getField("__commands") as? List<VmObject> ?: emptyList()
        val positive = cmds.firstOrNull { ((it.getField("__cmdType") as? Int) ?: 1) in setOf(4, 8, 1) }
            ?: cmds.firstOrNull()
        val negative = cmds.firstOrNull { ((it.getField("__cmdType") as? Int) ?: 1) in setOf(2, 3, 7, 6) }
            ?: cmds.getOrNull(1)
        leftSoftKeyLabel = (positive?.getField("__cmdLabel") as? String)?.take(8)?.ifBlank { "L" } ?: "L"
        rightSoftKeyLabel = (negative?.getField("__cmdLabel") as? String)?.take(8)?.ifBlank { "R" } ?: "R"
    }

    fun dispatchKeyPressed(keyCode: Int) {
        try {
            updateKeyBitmask(keyCode, pressed = true)
            val disp = canvasObject ?: return

            if (isHighLevelDisplayable(disp)) {
                handleHighLevelKey(disp, keyCode)
                repaintRequested.set(true)
                return
            }

            // Translate canonical KafeME control key into the auto-detected Nokia / Motorola / Siemens key code
            val deviceKeyCode = inputProfile.translateControlKey(keyCode)

            // Dispatch to Canvas.keyPressed(int) with unlimitedSteps so heavy menu -> New Game transitions never truncate
            val hasCanvasKey = resolveMethod(disp.className, "keyPressed", "(I)V") != null
            if (hasCanvasKey) {
                invokeVirtual(disp, "keyPressed", "(I)V", arrayOf(disp, deviceKeyCode), unlimitedSteps = !probeMode)
            }
            // Also fire CommandListener if softkey L or R was pressed and commands are attached
            if (keyCode == J2meKeyCode.KEY_SOFT_LEFT || keyCode == J2meKeyCode.KEY_SOFT_RIGHT) {
                dispatchSoftKeyCommand(disp, isLeft = (keyCode == J2meKeyCode.KEY_SOFT_LEFT))
            }
            repaintRequested.set(true)
        } catch (_: Throwable) {
            // Protect caller from uncaught VM errors during key dispatch
        }
    }

    fun dispatchKeyReleased(keyCode: Int) {
        try {
            updateKeyBitmask(keyCode, pressed = false)
            val disp = canvasObject ?: return
            if (!isHighLevelDisplayable(disp)) {
                val deviceKeyCode = inputProfile.translateControlKey(keyCode)
                invokeVirtual(disp, "keyReleased", "(I)V", arrayOf(disp, deviceKeyCode), unlimitedSteps = !probeMode)
            }
            repaintRequested.set(true)
        } catch (_: Throwable) {
        }
    }

    fun getGameCanvasKeyStates(): Int = keyStateMask.get()

    fun getCurrentVmThread(): VmObject = currentVmThread.get() ?: mainThreadFallback

    private fun updateKeyBitmask(keyCode: Int, pressed: Boolean) {
        val bit = when (keyCode) {
            J2meKeyCode.KEY_NUM2, J2meKeyCode.KEY_UP -> 1 shl 1       // UP_PRESSED
            J2meKeyCode.KEY_NUM4, J2meKeyCode.KEY_LEFT -> 1 shl 2     // LEFT_PRESSED
            J2meKeyCode.KEY_NUM6, J2meKeyCode.KEY_RIGHT -> 1 shl 5    // RIGHT_PRESSED
            J2meKeyCode.KEY_NUM8, J2meKeyCode.KEY_DOWN -> 1 shl 6     // DOWN_PRESSED
            J2meKeyCode.KEY_NUM5, J2meKeyCode.KEY_FIRE -> 1 shl 8     // FIRE_PRESSED
            J2meKeyCode.KEY_NUM1 -> (1 shl 9) or (1 shl 1) or (1 shl 2)   // GAME_A + UP + LEFT
            J2meKeyCode.KEY_NUM3 -> (1 shl 10) or (1 shl 1) or (1 shl 5)  // GAME_B + UP + RIGHT
            J2meKeyCode.KEY_NUM7 -> (1 shl 11) or (1 shl 6) or (1 shl 2)  // GAME_C + DOWN + LEFT
            J2meKeyCode.KEY_NUM9 -> (1 shl 12) or (1 shl 6) or (1 shl 5)  // GAME_D + DOWN + RIGHT
            else -> 0
        }
        if (bit == 0) return
        while (true) {
            val prev = keyStateMask.get()
            val next = if (pressed) (prev or bit) else (prev and bit.inv())
            if (keyStateMask.compareAndSet(prev, next)) break
        }
    }

    fun startVmThread(threadObj: VmObject, runnableObj: VmObject) {
        if (!running.get()) return
        val thread = Thread(
            null,
            {
                currentVmThread.set(threadObj)
                threadObj.setField("__alive", true)
                try {
                    val resolved = resolveMethod(runnableObj.className, "run", "()V")
                    if (resolved != null) {
                        executeMethod(
                            cls = resolved.first,
                            method = resolved.second,
                            args = arrayOf(runnableObj),
                            depth = 0,
                            unlimitedSteps = !probeMode
                        )
                    }
                } catch (_: Throwable) {
                    // Never let an uncaught VM exception/Error crash the Android host process
                } finally {
                    threadObj.setField("__alive", false)
                    currentVmThread.remove()
                }
            },
            "KafeME-VM-${runnableObj.className}",
            2L * 1024L * 1024L
        )
        thread.isDaemon = true
        thread.setUncaughtExceptionHandler { _, _ -> }
        threadObj.setField("__hostThread", thread)
        activeThreads.add(thread)
        thread.start()
    }

    fun startVmTimerTask(timerObj: VmObject, taskObj: VmObject, delayMs: Long, periodMs: Long) {
        if (!running.get()) return
        val thread = Thread(
            null,
            {
                val vmThread = VmObject("java/lang/Thread")
                currentVmThread.set(vmThread)
                try {
                    val clampedDelay = if (probeMode) delayMs.coerceAtMost(10L) else delayMs.coerceAtMost(5_000L)
                    if (clampedDelay > 0L) Thread.sleep(clampedDelay)
                    while (running.get() && timerObj.getField("__cancelled") != true && taskObj.getField("__cancelled") != true) {
                        val startNs = System.nanoTime()
                        try {
                            invokeVirtual(taskObj, "run", "()V", arrayOf(taskObj), unlimitedSteps = !probeMode)
                        } catch (_: Throwable) {
                        }
                        if (periodMs <= 0L) break
                        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                        val targetPeriod = if (probeMode) periodMs.coerceAtMost(12L) else periodMs
                        val sleepMs = (targetPeriod - elapsedMs).coerceAtLeast(1L)
                        Thread.sleep(sleepMs)
                    }
                } catch (_: InterruptedException) {
                } catch (_: Throwable) {
                } finally {
                    currentVmThread.remove()
                }
            },
            "KafeME-Timer-${taskObj.className}",
            2L * 1024L * 1024L
        )
        thread.isDaemon = true
        thread.setUncaughtExceptionHandler { _, _ -> }
        activeThreads.add(thread)
        thread.start()
    }

    private fun isHighLevelDisplayable(disp: VmObject): Boolean {
        val c = disp.className
        return c == "javax/microedition/lcdui/List" ||
            c == "javax/microedition/lcdui/Form" ||
            c == "javax/microedition/lcdui/Alert" ||
            c == "javax/microedition/lcdui/TextBox" ||
            isSubclassOf(c, "javax/microedition/lcdui/List") ||
            isSubclassOf(c, "javax/microedition/lcdui/Form") ||
            isSubclassOf(c, "javax/microedition/lcdui/Alert")
    }

    private fun dispatchSoftKeyCommand(disp: VmObject, isLeft: Boolean) {
        val listener = disp.getField("__cmdListener") as? VmObject ?: return
        @Suppress("UNCHECKED_CAST")
        val cmds = disp.getField("__commands") as? List<VmObject> ?: return
        if (cmds.isEmpty()) return
        val chosen = if (isLeft) {
            cmds.firstOrNull { ((it.getField("__cmdType") as? Int) ?: 1) in setOf(4, 8, 1) } ?: cmds.first()
        } else {
            cmds.firstOrNull { ((it.getField("__cmdType") as? Int) ?: 1) in setOf(2, 3, 7, 6) } ?: cmds.last()
        }
        invokeVirtual(
            listener,
            "commandAction",
            "(Ljavax/microedition/lcdui/Command;Ljavax/microedition/lcdui/Displayable;)V",
            arrayOf(listener, chosen, disp),
            unlimitedSteps = !probeMode
        )
    }

    private fun handleHighLevelKey(disp: VmObject, keyCode: Int) {
        @Suppress("UNCHECKED_CAST")
        val items = (disp.getField("__items") as? MutableList<String>) ?: mutableListOf()
        val selected = (disp.getField("__selectedIndex") as? Int) ?: 0
        when (keyCode) {
            J2meKeyCode.KEY_NUM2, J2meKeyCode.KEY_UP -> {
                if (items.isNotEmpty()) {
                    disp.setField("__selectedIndex", (selected - 1 + items.size) % items.size)
                }
            }
            J2meKeyCode.KEY_NUM8, J2meKeyCode.KEY_DOWN -> {
                if (items.isNotEmpty()) {
                    disp.setField("__selectedIndex", (selected + 1) % items.size)
                }
            }
            J2meKeyCode.KEY_NUM5, J2meKeyCode.KEY_FIRE, J2meKeyCode.KEY_SOFT_LEFT -> {
                val listener = disp.getField("__cmdListener") as? VmObject
                val selectCmd = (disp.getField("__selectCmd") as? VmObject)
                    ?: VmObject("javax/microedition/lcdui/Command").apply {
                        setField("__cmdLabel", "SELECT")
                        setField("__cmdType", 1)
                    }
                if (listener != null) {
                    @Suppress("UNCHECKED_CAST")
                    val cmds = disp.getField("__commands") as? List<VmObject> ?: emptyList()
                    val cmd = if (disp.className.endsWith("List") && keyCode != J2meKeyCode.KEY_SOFT_LEFT) {
                        selectCmd
                    } else {
                        cmds.firstOrNull { ((it.getField("__cmdType") as? Int) ?: 1) in setOf(4, 8, 1) }
                            ?: cmds.firstOrNull()
                            ?: selectCmd
                    }
                    invokeVirtual(
                        listener,
                        "commandAction",
                        "(Ljavax/microedition/lcdui/Command;Ljavax/microedition/lcdui/Displayable;)V",
                        arrayOf(listener, cmd, disp),
                        unlimitedSteps = !probeMode
                    )
                } else {
                    val next = disp.getField("__nextDisplayable") as? VmObject
                    if (next != null) setCurrentDisplayable(next)
                }
            }
            J2meKeyCode.KEY_SOFT_RIGHT -> {
                dispatchSoftKeyCommand(disp, isLeft = false)
            }
        }
    }

    private fun renderHighLevelDisplayable(disp: VmObject, fb: J2meFramebuffer) {
        fb.fillVerticalGradient(0, 0, fb.width, fb.height, 0xFF1A1D2E.toInt(), 0xFF11131E.toInt())
        val title = (disp.getField("__title") as? String)?.ifBlank { "MIDP MENU" } ?: "MIDP MENU"
        fb.fillRect(0, 0, fb.width, 22, 0xFF2E3354.toInt())
        fb.drawText(title.take(28), fb.width / 2, 7, 0xFFFFFFFF.toInt(), centered = true)

        @Suppress("UNCHECKED_CAST")
        val items = (disp.getField("__items") as? List<String>) ?: emptyList()
        val selected = ((disp.getField("__selectedIndex") as? Int) ?: 0).coerceIn(0, (items.size - 1).coerceAtLeast(0))
        val alertText = disp.getField("__alertText") as? String

        if (alertText != null && alertText.isNotBlank()) {
            val words = alertText.chunked((fb.width - 24) / 6)
            words.take(10).forEachIndexed { idx, line ->
                fb.drawText(line, 12, 34 + idx * 14, 0xFFE5E6F0.toInt())
            }
        } else {
            val maxVisible = ((fb.height - 52) / 18).coerceAtLeast(1)
            val startIdx = (selected - maxVisible / 2).coerceIn(0, (items.size - maxVisible).coerceAtLeast(0))
            val endIdx = (startIdx + maxVisible).coerceAtMost(items.size)
            for (i in startIdx until endIdx) {
                val y = 30 + (i - startIdx) * 18
                val isSel = i == selected
                if (isSel) {
                    fb.fillRect(6, y - 2, fb.width - 12, 16, 0xFF47508A.toInt())
                }
                val label = items[i].take((fb.width - 24) / 6)
                fb.drawText(label, 12, y + 2, if (isSel) 0xFFFFFFFF.toInt() else 0xFFC5C7D4.toInt())
            }
        }

        fb.fillRect(0, fb.height - 18, fb.width, 18, 0xFF1E2133.toInt())
        fb.drawText(leftSoftKeyLabel, 6, fb.height - 13, 0xFFC0C4FF.toInt())
        fb.drawText(rightSoftKeyLabel, fb.width - rightSoftKeyLabel.length * 6 - 6, fb.height - 13, 0xFFC0C4FF.toInt())
    }

    fun activeThreadCount(): Int = synchronized(activeThreads) {
        activeThreads.count { it.isAlive }
    }

    fun hasClass(internalName: String): Boolean = classes.containsKey(internalName)

    fun loadResourceBytes(path: String, contextClass: String? = null): ByteArray? {
        val raw = path.trim().replace('\\', '/')
        val normalized = raw.replace(Regex("/+"), "/")
        if (!normalized.startsWith("/") && contextClass != null) {
            val pkg = contextClass.substringBeforeLast('/', "")
            if (pkg.isNotEmpty()) {
                val rel = "$pkg/$normalized"
                resources[rel]?.let { return it }
                resources["/$rel"]?.let { return it }
            }
        }
        val noSlash = normalized.removePrefix("/")
        resources[normalized]?.let { return it }
        resources[noSlash]?.let { return it }
        resources["/$noSlash"]?.let { return it }
        val lower = noSlash.lowercase()
        return resources.entries.firstOrNull { it.key.removePrefix("/").lowercase() == lower }?.value
    }

    fun getManifestProperty(key: String): String? =
        manifestProperties[key] ?: manifestProperties.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value

    fun playTone(freqHz: Float, durationMs: Int, volume: Float = 0.48f) {
        if (probeMode || !mediaManager.globalAudioEnabled) return
        synth.playTone(freqHz, durationMs, volume)
    }

    fun instantiateClass(className: String): VmObject? {
        val norm = className.replace('.', '/')
        val cls = classes[norm] ?: return null
        ensureClassInitialized(norm)
        val obj = VmObject(norm)
        invokeVirtual(obj, "<init>", "()V", arrayOf(obj), unlimitedSteps = !probeMode)
        return obj
    }

    private fun parseManifest(bytes: ByteArray) {
        val lines = String(bytes, Charsets.UTF_8).lines()
        var currentKey: String? = null
        val currentVal = StringBuilder()
        for (line in lines) {
            if (line.startsWith(" ") && currentKey != null) {
                currentVal.append(line.substring(1))
            } else {
                if (currentKey != null) manifestProperties[currentKey] = currentVal.toString().trim()
                val colon = line.indexOf(':')
                if (colon > 0) {
                    currentKey = line.substring(0, colon).trim()
                    currentVal.clear()
                    currentVal.append(line.substring(colon + 1).trim())
                } else {
                    currentKey = null
                    currentVal.clear()
                }
            }
        }
        if (currentKey != null) manifestProperties[currentKey] = currentVal.toString().trim()
    }

    private fun ensureClassInitialized(className: String) {
        if (initializedClasses.contains(className)) return
        val cls = classes[className] ?: return
        synchronized(cls) {
            if (!initializedClasses.add(className)) return
            cls.superClassName?.let { ensureClassInitialized(it) }
            // Populate ConstantValue static final fields before running <clinit>
            for (field in cls.fields) {
                if ((field.accessFlags and 0x0008) != 0 && field.constantValue != null) {
                    staticFields["$className.${field.name}:${field.descriptor}"] = field.constantValue
                }
            }
            cls.findMethod("<clinit>", "()V")?.let { clinit ->
                try {
                    executeMethod(cls, clinit, emptyArray(), depth = 0, unlimitedSteps = !probeMode)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun resolveFieldKey(startOwner: String, name: String, desc: String): String {
        val cacheKey = "$startOwner#$name:$desc"
        fieldKeyCache[cacheKey]?.let { return it }
        var cur: String? = startOwner
        var guard = 0
        while (cur != null && guard++ < 24) {
            val cls = classes[cur] ?: break
            if (cls.hasField(name, desc)) {
                val resolved = "$cur.$name:$desc"
                fieldKeyCache[cacheKey] = resolved
                return resolved
            }
            for (iface in cls.interfaces) {
                if (classes[iface]?.hasField(name, desc) == true) {
                    val resolved = "$iface.$name:$desc"
                    fieldKeyCache[cacheKey] = resolved
                    return resolved
                }
            }
            cur = cls.superClassName
        }
        val fallback = "$startOwner.$name:$desc"
        fieldKeyCache[cacheKey] = fallback
        return fallback
    }

    private fun isSubclassOf(className: String?, targetName: String): Boolean {
        if (className == null) return false
        if (className == targetName || targetName == "java/lang/Object") return true
        if (className == "javax/microedition/media/Player" && targetName == "javax/microedition/media/Controllable") return true
        if ((className == "javax/microedition/media/control/VolumeControl" ||
                className == "javax/microedition/media/control/ToneControl") &&
            targetName == "javax/microedition/media/Control"
        ) return true
        var cur = className
        var guard = 0
        while (cur != null && guard++ < 24) {
            if (cur == targetName) return true
            val cls = classes[cur] ?: break
            if (targetName in cls.interfaces) return true
            cur = cls.superClassName
        }
        return false
    }

    private fun isExceptionMatch(thrownClass: String, catchType: String?): Boolean {
        if (catchType == null) return true
        if (thrownClass == catchType || catchType == "java/lang/Throwable") return true
        if (catchType == "java/lang/Exception") return !thrownClass.endsWith("Error")
        if (isSubclassOf(thrownClass, catchType)) return true
        return when (catchType) {
            "java/io/IOException" -> thrownClass == "java/io/EOFException" ||
                thrownClass == "java/io/UTFDataFormatException" ||
                thrownClass == "java/io/UnsupportedEncodingException"
            "javax/microedition/rms/RecordStoreException" ->
                thrownClass.startsWith("javax/microedition/rms/")
            "java/lang/RuntimeException" -> thrownClass == "java/lang/NullPointerException" ||
                thrownClass == "java/lang/IllegalArgumentException" ||
                thrownClass == "java/lang/NumberFormatException" ||
                thrownClass == "java/lang/IndexOutOfBoundsException" ||
                thrownClass == "java/lang/ArrayIndexOutOfBoundsException" ||
                thrownClass == "java/lang/StringIndexOutOfBoundsException" ||
                thrownClass == "java/lang/ClassCastException" ||
                thrownClass == "java/lang/ArithmeticException" ||
                thrownClass == "java/lang/IllegalStateException" ||
                thrownClass == "java/lang/SecurityException" ||
                thrownClass == "java/lang/NegativeArraySizeException"
            "java/lang/IndexOutOfBoundsException" ->
                thrownClass == "java/lang/ArrayIndexOutOfBoundsException" ||
                    thrownClass == "java/lang/StringIndexOutOfBoundsException"
            "java/lang/IllegalArgumentException" ->
                thrownClass == "java/lang/NumberFormatException"
            else -> false
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun resolveMethod(
        startClassName: String,
        name: String,
        descriptor: String?
    ): Pair<ParsedClassFile, ParsedMethod>? {
        val key = if (descriptor != null) "$startClassName#$name$descriptor" else "$startClassName#$name"
        val cached = methodCache[key]
        if (cached != null) {
            return if (cached === METHOD_MISS_SENTINEL) null else cached as Pair<ParsedClassFile, ParsedMethod>
        }
        var cur: String? = startClassName
        var guard = 0
        while (cur != null && guard++ < 24) {
            val cls = classes[cur] ?: break
            val exact = cls.findMethod(name, descriptor)
            if (exact != null) {
                val pair = cls to exact
                methodCache[key] = pair
                return pair
            }
            cur = cls.superClassName
        }
        methodCache[key] = METHOD_MISS_SENTINEL
        return null
    }

    internal fun invokeVirtual(
        receiver: VmObject,
        name: String,
        desc: String,
        args: Array<Any?>,
        unlimitedSteps: Boolean = !probeMode
    ): Any? {
        val resolved = resolveMethod(receiver.className, name, desc) ?: return null
        return executeMethod(resolved.first, resolved.second, args, depth = 0, unlimitedSteps = unlimitedSteps)
    }

    private fun asInt(v: Any?): Int = when (v) {
        is Int -> v
        is Number -> v.toInt()
        is Boolean -> if (v) 1 else 0
        is Char -> v.code
        else -> 0
    }

    private fun asLong(v: Any?): Long = when (v) {
        is Long -> v
        is Number -> v.toLong()
        else -> 0L
    }

    private fun asFloat(v: Any?): Float = when (v) {
        is Float -> v
        is Number -> v.toFloat()
        else -> 0f
    }

    private fun asDouble(v: Any?): Double = when (v) {
        is Double -> v
        is Number -> v.toDouble()
        else -> 0.0
    }

    private fun isCat2(v: Any?): Boolean = v is Long || v is Double

    private fun executeMethod(
        cls: ParsedClassFile,
        method: ParsedMethod,
        args: Array<Any?>,
        depth: Int,
        unlimitedSteps: Boolean = false
    ): Any? {
        val code = method.code ?: return null
        if (depth > 320 || !running.get()) return null

        val locals = arrayOfNulls<Any>(maxOf(method.maxLocals + 8, args.size * 2 + 8))
        val isStaticMethod = (method.accessFlags and 0x0008) != 0
        val paramTypes = method.paramTypes
        var localSlot = 0
        var argIdx = 0
        if (!isStaticMethod && argIdx < args.size) {
            locals[localSlot++] = args[argIdx++]
        }
        for (pType in paramTypes) {
            val argVal = if (argIdx < args.size) args[argIdx++] else defaultValueForChar(pType)
            locals[localSlot] = when (pType) {
                'J' -> asLong(argVal)
                'D' -> asDouble(argVal)
                'F' -> asFloat(argVal)
                'I', 'B', 'S', 'C', 'Z' -> asInt(argVal)
                else -> argVal
            }
            localSlot += if (pType == 'J' || pType == 'D') 2 else 1
        }

        // Flat array operand stack + primitive stack pointer: zero boxing/ArrayList overhead
        val stack = arrayOfNulls<Any>(maxOf(24, method.maxStack + 16))
        var sp = 0

        val resolvedMembers = cls.resolvedMembers
        val resolvedClassNames = cls.resolvedClassNames
        val resolvedLdcs = cls.resolvedLdcs
        val hasExHandlers = method.exceptionHandlers.isNotEmpty()
        val codeLen = code.size

        var pc = 0
        var steps = 0L
        val maxSteps = when {
            probeMode -> 4_000_000L
            unlimitedSteps -> Long.MAX_VALUE
            else -> 100_000_000L
        }

        while (pc in 0 until codeLen && steps < maxSteps) {
            steps++
            if ((steps and 0xFFFFL) == 0L) {
                if (!running.get() || Thread.currentThread().isInterrupted) break
            }

            val op = code[pc].toInt() and 0xFF
            try {
                when (op) {
                    0x00 -> pc++ // nop
                    0x01 -> { stack[sp++] = null; pc++ } // aconst_null
                    0x02 -> { stack[sp++] = -1; pc++ }
                    0x03 -> { stack[sp++] = 0; pc++ }
                    0x04 -> { stack[sp++] = 1; pc++ }
                    0x05 -> { stack[sp++] = 2; pc++ }
                    0x06 -> { stack[sp++] = 3; pc++ }
                    0x07 -> { stack[sp++] = 4; pc++ }
                    0x08 -> { stack[sp++] = 5; pc++ }
                    0x09 -> { stack[sp++] = 0L; pc++ }
                    0x0A -> { stack[sp++] = 1L; pc++ }
                    0x0B -> { stack[sp++] = 0f; pc++ }
                    0x0C -> { stack[sp++] = 1f; pc++ }
                    0x0D -> { stack[sp++] = 2f; pc++ }
                    0x0E -> { stack[sp++] = 0.0; pc++ }
                    0x0F -> { stack[sp++] = 1.0; pc++ }
                    0x10 -> { stack[sp++] = code[pc + 1].toInt(); pc += 2 } // bipush
                    0x11 -> {
                        stack[sp++] = (code[pc + 1].toInt() shl 8) or (code[pc + 2].toInt() and 0xFF)
                        pc += 3
                    } // sipush
                    0x12 -> {
                        val idx = code[pc + 1].toInt() and 0xFF
                        stack[sp++] = if (idx < resolvedLdcs.size) resolvedLdcs[idx] else 0
                        pc += 2
                    }
                    0x13, 0x14 -> {
                        val idx = ((code[pc + 1].toInt() and 0xFF) shl 8) or (code[pc + 2].toInt() and 0xFF)
                        stack[sp++] = if (idx < resolvedLdcs.size) resolvedLdcs[idx] else 0
                        pc += 3
                    }

                    // Loads
                    0x15, 0x16, 0x17, 0x18, 0x19 -> {
                        val idx = code[pc + 1].toInt() and 0xFF
                        stack[sp++] = if (idx < locals.size) locals[idx] else null
                        pc += 2
                    }
                    0x1A, 0x1E, 0x22, 0x26, 0x2A -> { stack[sp++] = locals[0]; pc++ }
                    0x1B, 0x1F, 0x23, 0x27, 0x2B -> { stack[sp++] = locals[1]; pc++ }
                    0x1C, 0x20, 0x24, 0x28, 0x2C -> { stack[sp++] = locals[2]; pc++ }
                    0x1D, 0x21, 0x25, 0x29, 0x2D -> { stack[sp++] = locals[3]; pc++ }

                    // Array loads
                    0x2E, 0x2F, 0x30, 0x31, 0x32, 0x33, 0x34, 0x35 -> {
                        val idx = asInt(stack[--sp])
                        val arr = stack[--sp]
                        val value: Any? = when (arr) {
                            is IntArray -> if (idx in arr.indices) arr[idx] else if (hasExHandlers) throw arrayOob() else 0
                            is ByteArray -> if (idx in arr.indices) arr[idx].toInt() else if (hasExHandlers) throw arrayOob() else 0
                            is ShortArray -> if (idx in arr.indices) arr[idx].toInt() else if (hasExHandlers) throw arrayOob() else 0
                            is CharArray -> if (idx in arr.indices) arr[idx].code else if (hasExHandlers) throw arrayOob() else 0
                            is BooleanArray -> if (idx in arr.indices) (if (arr[idx]) 1 else 0) else if (hasExHandlers) throw arrayOob() else 0
                            is LongArray -> if (idx in arr.indices) arr[idx] else if (hasExHandlers) throw arrayOob() else 0L
                            is FloatArray -> if (idx in arr.indices) arr[idx] else if (hasExHandlers) throw arrayOob() else 0f
                            is DoubleArray -> if (idx in arr.indices) arr[idx] else if (hasExHandlers) throw arrayOob() else 0.0
                            is Array<*> -> if (idx in arr.indices) arr[idx] else if (hasExHandlers) throw arrayOob() else null
                            null -> if (hasExHandlers) throw VmThrowable(VmObject("java/lang/NullPointerException")) else 0
                            else -> 0
                        }
                        stack[sp++] = value
                        pc++
                    }

                    // Stores
                    0x36, 0x37, 0x38, 0x39, 0x3A -> {
                        locals[code[pc + 1].toInt() and 0xFF] = stack[--sp]
                        pc += 2
                    }
                    0x3B, 0x3F, 0x43, 0x47, 0x4B -> { locals[0] = stack[--sp]; pc++ }
                    0x3C, 0x40, 0x44, 0x48, 0x4C -> { locals[1] = stack[--sp]; pc++ }
                    0x3D, 0x41, 0x45, 0x49, 0x4D -> { locals[2] = stack[--sp]; pc++ }
                    0x3E, 0x42, 0x46, 0x4A, 0x4E -> { locals[3] = stack[--sp]; pc++ }

                    // Array stores
                    0x4F, 0x50, 0x51, 0x52, 0x53, 0x54, 0x55, 0x56 -> {
                        val value = stack[--sp]
                        val idx = asInt(stack[--sp])
                        val arr = stack[--sp]
                        when (arr) {
                            is IntArray -> if (idx in arr.indices) arr[idx] = asInt(value) else if (hasExHandlers) throw arrayOob()
                            is ByteArray -> if (idx in arr.indices) arr[idx] = asInt(value).toByte() else if (hasExHandlers) throw arrayOob()
                            is ShortArray -> if (idx in arr.indices) arr[idx] = asInt(value).toShort() else if (hasExHandlers) throw arrayOob()
                            is CharArray -> if (idx in arr.indices) arr[idx] = asInt(value).toChar() else if (hasExHandlers) throw arrayOob()
                            is BooleanArray -> if (idx in arr.indices) arr[idx] = asInt(value) != 0 else if (hasExHandlers) throw arrayOob()
                            is LongArray -> if (idx in arr.indices) arr[idx] = asLong(value) else if (hasExHandlers) throw arrayOob()
                            is FloatArray -> if (idx in arr.indices) arr[idx] = asFloat(value) else if (hasExHandlers) throw arrayOob()
                            is DoubleArray -> if (idx in arr.indices) arr[idx] = asDouble(value) else if (hasExHandlers) throw arrayOob()
                            is Array<*> -> {
                                @Suppress("UNCHECKED_CAST")
                                if (idx in arr.indices) (arr as Array<Any?>)[idx] = value else if (hasExHandlers) throw arrayOob()
                            }
                            null -> if (hasExHandlers) throw VmThrowable(VmObject("java/lang/NullPointerException"))
                        }
                        pc++
                    }

                    // Stack manipulation
                    0x57 -> { if (sp > 0) sp--; pc++ } // pop
                    0x58 -> { // pop2
                        val top = if (sp > 0) stack[--sp] else null
                        if (!isCat2(top) && sp > 0) sp--
                        pc++
                    }
                    0x59 -> { // dup
                        val top = if (sp > 0) stack[sp - 1] else null
                        stack[sp++] = top
                        pc++
                    }
                    0x5A -> { // dup_x1
                        val v1 = stack[--sp]; val v2 = stack[--sp]
                        stack[sp++] = v1; stack[sp++] = v2; stack[sp++] = v1
                        pc++
                    }
                    0x5B -> { // dup_x2
                        val v1 = stack[--sp]; val v2 = stack[--sp]
                        if (isCat2(v2)) {
                            stack[sp++] = v1; stack[sp++] = v2; stack[sp++] = v1
                        } else {
                            val v3 = stack[--sp]
                            stack[sp++] = v1; stack[sp++] = v3; stack[sp++] = v2; stack[sp++] = v1
                        }
                        pc++
                    }
                    0x5C -> { // dup2
                        val v1 = stack[--sp]
                        if (isCat2(v1)) {
                            stack[sp++] = v1; stack[sp++] = v1
                        } else {
                            val v2 = stack[--sp]
                            stack[sp++] = v2; stack[sp++] = v1; stack[sp++] = v2; stack[sp++] = v1
                        }
                        pc++
                    }
                    0x5D -> { // dup2_x1
                        val v1 = stack[--sp]
                        if (isCat2(v1)) {
                            val v2 = stack[--sp]
                            stack[sp++] = v1; stack[sp++] = v2; stack[sp++] = v1
                        } else {
                            val v2 = stack[--sp]; val v3 = stack[--sp]
                            stack[sp++] = v2; stack[sp++] = v1; stack[sp++] = v3; stack[sp++] = v2; stack[sp++] = v1
                        }
                        pc++
                    }
                    0x5E -> { // dup2_x2
                        val v1 = stack[--sp]
                        if (isCat2(v1)) {
                            val v2 = stack[--sp]
                            if (isCat2(v2)) {
                                stack[sp++] = v1; stack[sp++] = v2; stack[sp++] = v1
                            } else {
                                val v3 = stack[--sp]
                                stack[sp++] = v1; stack[sp++] = v3; stack[sp++] = v2; stack[sp++] = v1
                            }
                        } else {
                            val v2 = stack[--sp]; val v3 = stack[--sp]
                            if (isCat2(v3)) {
                                stack[sp++] = v2; stack[sp++] = v1; stack[sp++] = v3; stack[sp++] = v2; stack[sp++] = v1
                            } else {
                                val v4 = stack[--sp]
                                stack[sp++] = v2; stack[sp++] = v1; stack[sp++] = v4; stack[sp++] = v3; stack[sp++] = v2; stack[sp++] = v1
                            }
                        }
                        pc++
                    }
                    0x5F -> { // swap
                        val v1 = stack[--sp]; val v2 = stack[--sp]
                        stack[sp++] = v1; stack[sp++] = v2
                        pc++
                    }

                    // Arithmetic: int
                    0x60 -> { val b = asInt(stack[--sp]); val a = asInt(stack[--sp]); stack[sp++] = a + b; pc++ }
                    0x64 -> { val b = asInt(stack[--sp]); val a = asInt(stack[--sp]); stack[sp++] = a - b; pc++ }
                    0x68 -> { val b = asInt(stack[--sp]); val a = asInt(stack[--sp]); stack[sp++] = a * b; pc++ }
                    0x6C -> {
                        val b = asInt(stack[--sp]); val a = asInt(stack[--sp])
                        stack[sp++] = if (b != 0) a / b else if (hasExHandlers) throw VmThrowable(VmObject("java/lang/ArithmeticException")) else 0
                        pc++
                    }
                    0x70 -> {
                        val b = asInt(stack[--sp]); val a = asInt(stack[--sp])
                        stack[sp++] = if (b != 0) a % b else if (hasExHandlers) throw VmThrowable(VmObject("java/lang/ArithmeticException")) else 0
                        pc++
                    }
                    0x74 -> { stack[sp - 1] = -asInt(stack[sp - 1]); pc++ }
                    0x78 -> { val b = asInt(stack[--sp]); val a = asInt(stack[--sp]); stack[sp++] = a shl (b and 0x1F); pc++ }
                    0x7A -> { val b = asInt(stack[--sp]); val a = asInt(stack[--sp]); stack[sp++] = a shr (b and 0x1F); pc++ }
                    0x7C -> { val b = asInt(stack[--sp]); val a = asInt(stack[--sp]); stack[sp++] = a ushr (b and 0x1F); pc++ }
                    0x7E -> { val b = asInt(stack[--sp]); val a = asInt(stack[--sp]); stack[sp++] = a and b; pc++ }
                    0x80 -> { val b = asInt(stack[--sp]); val a = asInt(stack[--sp]); stack[sp++] = a or b; pc++ }
                    0x82 -> { val b = asInt(stack[--sp]); val a = asInt(stack[--sp]); stack[sp++] = a xor b; pc++ }
                    0x84 -> {
                        val idx = code[pc + 1].toInt() and 0xFF
                        val inc = code[pc + 2].toInt()
                        locals[idx] = asInt(locals[idx]) + inc
                        pc += 3
                    }

                    // Arithmetic: long
                    0x61 -> { val b = asLong(stack[--sp]); val a = asLong(stack[--sp]); stack[sp++] = a + b; pc++ }
                    0x65 -> { val b = asLong(stack[--sp]); val a = asLong(stack[--sp]); stack[sp++] = a - b; pc++ }
                    0x69 -> { val b = asLong(stack[--sp]); val a = asLong(stack[--sp]); stack[sp++] = a * b; pc++ }
                    0x6D -> { val b = asLong(stack[--sp]); val a = asLong(stack[--sp]); stack[sp++] = if (b != 0L) a / b else 0L; pc++ }
                    0x71 -> { val b = asLong(stack[--sp]); val a = asLong(stack[--sp]); stack[sp++] = if (b != 0L) a % b else 0L; pc++ }
                    0x75 -> { stack[sp - 1] = -asLong(stack[sp - 1]); pc++ }
                    0x79 -> { val b = asInt(stack[--sp]); val a = asLong(stack[--sp]); stack[sp++] = a shl (b and 0x3F); pc++ }
                    0x7B -> { val b = asInt(stack[--sp]); val a = asLong(stack[--sp]); stack[sp++] = a shr (b and 0x3F); pc++ }
                    0x7D -> { val b = asInt(stack[--sp]); val a = asLong(stack[--sp]); stack[sp++] = a ushr (b and 0x3F); pc++ }
                    0x7F -> { val b = asLong(stack[--sp]); val a = asLong(stack[--sp]); stack[sp++] = a and b; pc++ }
                    0x81 -> { val b = asLong(stack[--sp]); val a = asLong(stack[--sp]); stack[sp++] = a or b; pc++ }
                    0x83 -> { val b = asLong(stack[--sp]); val a = asLong(stack[--sp]); stack[sp++] = a xor b; pc++ }

                    // Arithmetic: float & double
                    0x62 -> { val b = asFloat(stack[--sp]); val a = asFloat(stack[--sp]); stack[sp++] = a + b; pc++ }
                    0x66 -> { val b = asFloat(stack[--sp]); val a = asFloat(stack[--sp]); stack[sp++] = a - b; pc++ }
                    0x6A -> { val b = asFloat(stack[--sp]); val a = asFloat(stack[--sp]); stack[sp++] = a * b; pc++ }
                    0x6E -> { val b = asFloat(stack[--sp]); val a = asFloat(stack[--sp]); stack[sp++] = a / b; pc++ }
                    0x72 -> { val b = asFloat(stack[--sp]); val a = asFloat(stack[--sp]); stack[sp++] = a % b; pc++ }
                    0x76 -> { stack[sp - 1] = -asFloat(stack[sp - 1]); pc++ }
                    0x63 -> { val b = asDouble(stack[--sp]); val a = asDouble(stack[--sp]); stack[sp++] = a + b; pc++ }
                    0x67 -> { val b = asDouble(stack[--sp]); val a = asDouble(stack[--sp]); stack[sp++] = a - b; pc++ }
                    0x6B -> { val b = asDouble(stack[--sp]); val a = asDouble(stack[--sp]); stack[sp++] = a * b; pc++ }
                    0x6F -> { val b = asDouble(stack[--sp]); val a = asDouble(stack[--sp]); stack[sp++] = a / b; pc++ }
                    0x73 -> { val b = asDouble(stack[--sp]); val a = asDouble(stack[--sp]); stack[sp++] = a % b; pc++ }
                    0x77 -> { stack[sp - 1] = -asDouble(stack[sp - 1]); pc++ }

                    // Conversions
                    0x85 -> { stack[sp - 1] = asInt(stack[sp - 1]).toLong(); pc++ }
                    0x86 -> { stack[sp - 1] = asInt(stack[sp - 1]).toFloat(); pc++ }
                    0x87 -> { stack[sp - 1] = asInt(stack[sp - 1]).toDouble(); pc++ }
                    0x88 -> { stack[sp - 1] = asLong(stack[sp - 1]).toInt(); pc++ }
                    0x89 -> { stack[sp - 1] = asLong(stack[sp - 1]).toFloat(); pc++ }
                    0x8A -> { stack[sp - 1] = asLong(stack[sp - 1]).toDouble(); pc++ }
                    0x8B -> { stack[sp - 1] = asFloat(stack[sp - 1]).toInt(); pc++ }
                    0x8C -> { stack[sp - 1] = asFloat(stack[sp - 1]).toLong(); pc++ }
                    0x8D -> { stack[sp - 1] = asFloat(stack[sp - 1]).toDouble(); pc++ }
                    0x8E -> { stack[sp - 1] = asDouble(stack[sp - 1]).toInt(); pc++ }
                    0x8F -> { stack[sp - 1] = asDouble(stack[sp - 1]).toLong(); pc++ }
                    0x90 -> { stack[sp - 1] = asDouble(stack[sp - 1]).toFloat(); pc++ }
                    0x91 -> { stack[sp - 1] = asInt(stack[sp - 1]).toByte().toInt(); pc++ }
                    0x92 -> { stack[sp - 1] = asInt(stack[sp - 1]) and 0xFFFF; pc++ }
                    0x93 -> { stack[sp - 1] = asInt(stack[sp - 1]).toShort().toInt(); pc++ }

                    // Comparisons
                    0x94 -> { val b = asLong(stack[--sp]); val a = asLong(stack[--sp]); stack[sp++] = a.compareTo(b); pc++ }
                    0x95, 0x96 -> {
                        val b = asFloat(stack[--sp]); val a = asFloat(stack[--sp])
                        stack[sp++] = if (a.isNaN() || b.isNaN()) (if (op == 0x96) 1 else -1) else a.compareTo(b)
                        pc++
                    }
                    0x97, 0x98 -> {
                        val b = asDouble(stack[--sp]); val a = asDouble(stack[--sp])
                        stack[sp++] = if (a.isNaN() || b.isNaN()) (if (op == 0x98) 1 else -1) else a.compareTo(b)
                        pc++
                    }

                    // Branches
                    0x99 -> { pc += if (asInt(stack[--sp]) == 0) readS2(code, pc + 1) else 3 }
                    0x9A -> { pc += if (asInt(stack[--sp]) != 0) readS2(code, pc + 1) else 3 }
                    0x9B -> { pc += if (asInt(stack[--sp]) < 0) readS2(code, pc + 1) else 3 }
                    0x9C -> { pc += if (asInt(stack[--sp]) >= 0) readS2(code, pc + 1) else 3 }
                    0x9D -> { pc += if (asInt(stack[--sp]) > 0) readS2(code, pc + 1) else 3 }
                    0x9E -> { pc += if (asInt(stack[--sp]) <= 0) readS2(code, pc + 1) else 3 }
                    0x9F -> { val b = asInt(stack[--sp]); val a = asInt(stack[--sp]); pc += if (a == b) readS2(code, pc + 1) else 3 }
                    0xA0 -> { val b = asInt(stack[--sp]); val a = asInt(stack[--sp]); pc += if (a != b) readS2(code, pc + 1) else 3 }
                    0xA1 -> { val b = asInt(stack[--sp]); val a = asInt(stack[--sp]); pc += if (a < b) readS2(code, pc + 1) else 3 }
                    0xA2 -> { val b = asInt(stack[--sp]); val a = asInt(stack[--sp]); pc += if (a >= b) readS2(code, pc + 1) else 3 }
                    0xA3 -> { val b = asInt(stack[--sp]); val a = asInt(stack[--sp]); pc += if (a > b) readS2(code, pc + 1) else 3 }
                    0xA4 -> { val b = asInt(stack[--sp]); val a = asInt(stack[--sp]); pc += if (a <= b) readS2(code, pc + 1) else 3 }
                    0xA5 -> { val b = stack[--sp]; val a = stack[--sp]; pc += if (a === b) readS2(code, pc + 1) else 3 }
                    0xA6 -> { val b = stack[--sp]; val a = stack[--sp]; pc += if (a !== b) readS2(code, pc + 1) else 3 }
                    0xA7 -> { pc += readS2(code, pc + 1) } // goto
                    0xC8 -> { pc += readS4(code, pc + 1) } // goto_w
                    0xA8 -> { stack[sp++] = pc + 3; pc += readS2(code, pc + 1) } // jsr
                    0xA9 -> { pc = asInt(locals[code[pc + 1].toInt() and 0xFF]) } // ret

                    // tableswitch
                    0xAA -> {
                        val key = asInt(stack[--sp])
                        val pad = (4 - ((pc + 1) and 3)) and 3
                        val base = pc + 1 + pad
                        val defaultOff = readS4(code, base)
                        val low = readS4(code, base + 4)
                        val high = readS4(code, base + 8)
                        pc += if (key in low..high) readS4(code, base + 12 + (key - low) * 4) else defaultOff
                    }

                    // lookupswitch
                    0xAB -> {
                        val key = asInt(stack[--sp])
                        val pad = (4 - ((pc + 1) and 3)) and 3
                        val base = pc + 1 + pad
                        val defaultOff = readS4(code, base)
                        val npairs = readS4(code, base + 4)
                        var jump = defaultOff
                        var p = 0
                        while (p < npairs) {
                            val pairKey = readS4(code, base + 8 + p * 8)
                            if (pairKey == key) {
                                jump = readS4(code, base + 12 + p * 8)
                                break
                            }
                            p++
                        }
                        pc += jump
                    }

                    // Returns
                    0xAC, 0xAD, 0xAE, 0xAF, 0xB0 -> return if (sp > 0) stack[--sp] else null
                    0xB1 -> return null

                    // Fields (using pre-resolved constant pool entries for maximum speed)
                    0xB2 -> { // getstatic
                        val m = resolvedMembers[readU2(code, pc + 1)]
                        if (m != null) {
                            if (!m.ownerInitialized) {
                                ensureClassInitialized(m.owner)
                                m.ownerInitialized = true
                            }
                            stack[sp++] = resolveStaticField(m.owner, m.name, m.descriptor)
                        } else {
                            stack[sp++] = null
                        }
                        pc += 3
                    }
                    0xB3 -> { // putstatic
                        val m = resolvedMembers[readU2(code, pc + 1)]
                        val value = stack[--sp]
                        if (m != null) {
                            if (!m.ownerInitialized) {
                                ensureClassInitialized(m.owner)
                                m.ownerInitialized = true
                            }
                            val fieldKey = resolveFieldKey(m.owner, m.name, m.descriptor)
                            staticFields[fieldKey] = value ?: VmObject.NULL_SENTINEL
                        }
                        pc += 3
                    }
                    0xB4 -> { // getfield
                        val m = resolvedMembers[readU2(code, pc + 1)]
                        val target = stack[--sp] as? VmObject
                        if (m != null) {
                            val fieldKey = resolveFieldKey(m.owner, m.name, m.descriptor)
                            stack[sp++] = target?.getField(fieldKey) ?: defaultValueForDesc(m.descriptor)
                        } else {
                            stack[sp++] = null
                        }
                        pc += 3
                    }
                    0xB5 -> { // putfield
                        val m = resolvedMembers[readU2(code, pc + 1)]
                        val value = stack[--sp]
                        val target = stack[--sp] as? VmObject
                        if (m != null && target != null) {
                            val fieldKey = resolveFieldKey(m.owner, m.name, m.descriptor)
                            target.setField(fieldKey, value)
                        }
                        pc += 3
                    }

                    // Method invocations
                    0xB6, 0xB7, 0xB8, 0xB9 -> {
                        val m = resolvedMembers[readU2(code, pc + 1)]
                        val isStatic = op == 0xB8
                        val isSpecial = op == 0xB7
                        if (m != null) {
                            if (isStatic && !m.ownerInitialized) {
                                ensureClassInitialized(m.owner)
                                m.ownerInitialized = true
                            }
                            val argCount = m.argCount
                            val totalArgs = argCount + if (isStatic) 0 else 1
                            val callArgs = arrayOfNulls<Any>(totalArgs)
                            val offset = if (isStatic) 0 else 1
                            var idx = argCount - 1
                            while (idx >= 0) {
                                callArgs[idx + offset] = stack[--sp]
                                idx--
                            }
                            if (!isStatic) {
                                callArgs[0] = stack[--sp]
                            }
                            val ret = dispatchInvoke(
                                owner = m.owner,
                                name = m.name,
                                desc = m.descriptor,
                                args = callArgs,
                                isStatic = isStatic,
                                isSpecial = isSpecial,
                                depth = depth + 1,
                                unlimitedSteps = unlimitedSteps
                            )
                            if (!m.isVoidReturn) {
                                stack[sp++] = ret
                            }
                        }
                        pc += if (op == 0xB9) 5 else 3
                    }

                    // Object & Array creation
                    0xBB -> { // new
                        val clsName = resolvedClassNames[readU2(code, pc + 1)] ?: "java/lang/Object"
                        ensureClassInitialized(clsName)
                        stack[sp++] = VmObject(clsName)
                        pc += 3
                    }
                    0xBC -> { // newarray
                        val rawLen = asInt(stack[--sp])
                        if (rawLen < 0) throw VmThrowable(VmObject("java/lang/NegativeArraySizeException"))
                        val atype = code[pc + 1].toInt() and 0xFF
                        val maxCap = if (atype == 8) 8_388_608 else 2_097_152
                        val len = rawLen.coerceAtMost(maxCap)
                        stack[sp++] = when (atype) {
                            4 -> BooleanArray(len)
                            5 -> CharArray(len)
                            6 -> FloatArray(len)
                            7 -> DoubleArray(len)
                            8 -> ByteArray(len)
                            9 -> ShortArray(len)
                            10 -> IntArray(len)
                            11 -> LongArray(len)
                            else -> IntArray(len)
                        }
                        pc += 2
                    }
                    0xBD -> { // anewarray
                        val rawLen = asInt(stack[--sp])
                        if (rawLen < 0) throw VmThrowable(VmObject("java/lang/NegativeArraySizeException"))
                        val len = rawLen.coerceAtMost(2_097_152)
                        stack[sp++] = arrayOfNulls<Any>(len)
                        pc += 3
                    }
                    0xBE -> { // arraylength
                        val arr = stack[--sp]
                        val len = when (arr) {
                            is IntArray -> arr.size
                            is ByteArray -> arr.size
                            is ShortArray -> arr.size
                            is CharArray -> arr.size
                            is BooleanArray -> arr.size
                            is LongArray -> arr.size
                            is FloatArray -> arr.size
                            is DoubleArray -> arr.size
                            is Array<*> -> arr.size
                            null -> if (hasExHandlers) throw VmThrowable(VmObject("java/lang/NullPointerException")) else 0
                            else -> 0
                        }
                        stack[sp++] = len
                        pc++
                    }
                    0xBF -> { // athrow
                        val thrown = stack[--sp]
                        val vmEx = (thrown as? VmObject) ?: VmObject("java/lang/Exception")
                        throw VmThrowable(vmEx)
                    }
                    0xC0 -> { // checkcast
                        pc += 3
                    }
                    0xC1 -> { // instanceof
                        val targetType = resolvedClassNames[readU2(code, pc + 1)] ?: "java/lang/Object"
                        val obj = stack[--sp]
                        val matches = when (obj) {
                            null -> false
                            is VmObject -> isSubclassOf(obj.className, targetType) || obj.className == targetType
                            is String -> targetType == "java/lang/String" || targetType == "java/lang/Object"
                            is ByteArray -> targetType == "[B" || targetType == "java/lang/Object"
                            is ShortArray -> targetType == "[S" || targetType == "java/lang/Object"
                            is IntArray -> targetType == "[I" || targetType == "java/lang/Object"
                            is LongArray -> targetType == "[J" || targetType == "java/lang/Object"
                            is FloatArray -> targetType == "[F" || targetType == "java/lang/Object"
                            is DoubleArray -> targetType == "[D" || targetType == "java/lang/Object"
                            is CharArray -> targetType == "[C" || targetType == "java/lang/Object"
                            is BooleanArray -> targetType == "[Z" || targetType == "java/lang/Object"
                            is Array<*> -> targetType.startsWith("[") || targetType == "java/lang/Object"
                            else -> targetType == "java/lang/Object"
                        }
                        stack[sp++] = if (matches) 1 else 0
                        pc += 3
                    }
                    0xC2, 0xC3 -> { if (sp > 0) sp--; pc++ } // monitorenter / monitorexit
                    0xC4 -> { // wide
                        val subOp = code[pc + 1].toInt() and 0xFF
                        val idx = readU2(code, pc + 2)
                        when (subOp) {
                            0x15, 0x16, 0x17, 0x18, 0x19 -> {
                                stack[sp++] = if (idx < locals.size) locals[idx] else null
                                pc += 4
                            }
                            0x36, 0x37, 0x38, 0x39, 0x3A -> {
                                locals[idx] = stack[--sp]
                                pc += 4
                            }
                            0x84 -> {
                                val inc = readS2(code, pc + 4)
                                locals[idx] = asInt(locals[idx]) + inc
                                pc += 6
                            }
                            else -> pc += 4
                        }
                    }
                    0xC5 -> { // multianewarray
                        val typeName = resolvedClassNames[readU2(code, pc + 1)] ?: "[Ljava/lang/Object;"
                        val dims = code[pc + 3].toInt() and 0xFF
                        val counts = IntArray(dims)
                        for (d in dims - 1 downTo 0) counts[d] = asInt(stack[--sp]).coerceIn(0, 131072)
                        stack[sp++] = createMultiArray(typeName, counts, 0)
                        pc += 4
                    }
                    0xC6 -> { pc += if (stack[--sp] == null) readS2(code, pc + 1) else 3 }
                    0xC7 -> { pc += if (stack[--sp] != null) readS2(code, pc + 1) else 3 }
                    else -> pc++
                }
            } catch (ex: VmThrowable) {
                val handler = method.exceptionHandlers.firstOrNull { h ->
                    pc >= h.startPc && pc < h.endPc && isExceptionMatch(ex.vmObj.className, h.catchType)
                }
                if (handler != null) {
                    sp = 0
                    stack[sp++] = ex.vmObj
                    pc = handler.handlerPc
                } else {
                    throw ex
                }
            }
        }
        return null
    }

    private fun arrayOob(): VmThrowable = VmThrowable(VmObject("java/lang/ArrayIndexOutOfBoundsException"))

    private fun readU2(code: ByteArray, offset: Int): Int =
        ((code[offset].toInt() and 0xFF) shl 8) or (code[offset + 1].toInt() and 0xFF)

    private fun readS2(code: ByteArray, offset: Int): Int =
        (code[offset].toInt() shl 8) or (code[offset + 1].toInt() and 0xFF)

    private fun readS4(code: ByteArray, offset: Int): Int =
        ((code[offset].toInt() and 0xFF) shl 24) or
            ((code[offset + 1].toInt() and 0xFF) shl 16) or
            ((code[offset + 2].toInt() and 0xFF) shl 8) or
            (code[offset + 3].toInt() and 0xFF)

    private fun dispatchInvoke(
        owner: String,
        name: String,
        desc: String,
        args: Array<Any?>,
        isStatic: Boolean,
        isSpecial: Boolean,
        depth: Int,
        unlimitedSteps: Boolean
    ): Any? {
        if (owner.startsWith("[")) {
            val (handled, res) = bridge.invokeNative(owner, name, desc, args, isStatic)
            if (handled) return res
        }
        if (isStatic || isSpecial || owner.startsWith("java/") || owner.startsWith("javax/microedition/") || owner.startsWith("com/nokia/mid/")) {
            val receiver = if (!isStatic && !isSpecial) args.getOrNull(0) as? VmObject else null
            val nativeClass = if (receiver != null && classes.containsKey(receiver.className)) {
                null // Prefer user subclass override first for virtual dispatch!
            } else {
                owner
            }
            if (nativeClass != null) {
                val (handled, res) = bridge.invokeNative(nativeClass, name, desc, args, isStatic)
                if (handled) return res
            }
        }

        val lookupStart = when {
            isStatic || isSpecial -> owner
            args.getOrNull(0) is VmObject -> (args[0] as VmObject).className
            else -> owner
        }

        val resolved = resolveMethod(lookupStart, name, desc)
        if (resolved != null) {
            return executeMethod(
                cls = resolved.first,
                method = resolved.second,
                args = args,
                depth = depth,
                unlimitedSteps = unlimitedSteps
            )
        }

        val fallbackOwners = buildNativeOwnerCandidates(lookupStart, owner)
        for (cand in fallbackOwners) {
            val (handled, res) = bridge.invokeNative(cand, name, desc, args, isStatic)
            if (handled) return res
        }

        return defaultReturnForDesc(desc)
    }

    private fun buildNativeOwnerCandidates(startClass: String, declaredOwner: String): List<String> {
        val list = ArrayList<String>(4)
        var cur: String? = startClass
        var guard = 0
        while (cur != null && guard++ < 16) {
            if (!classes.containsKey(cur)) list.add(cur)
            cur = classes[cur]?.superClassName
        }
        if (declaredOwner !in list) list.add(declaredOwner)
        if ("java/lang/Object" !in list) list.add("java/lang/Object")
        return list
    }

    private fun createMultiArray(typeDesc: String, dims: IntArray, depth: Int): Any {
        val len = dims[depth]
        if (depth == dims.lastIndex) {
            val elemType = typeDesc.drop(dims.size)
            return when {
                elemType.startsWith("I") -> IntArray(len)
                elemType.startsWith("B") -> ByteArray(len)
                elemType.startsWith("S") -> ShortArray(len)
                elemType.startsWith("C") -> CharArray(len)
                elemType.startsWith("Z") -> BooleanArray(len)
                elemType.startsWith("J") -> LongArray(len)
                elemType.startsWith("F") -> FloatArray(len)
                elemType.startsWith("D") -> DoubleArray(len)
                else -> arrayOfNulls<Any>(len)
            }
        }
        return Array<Any?>(len) { createMultiArray(typeDesc, dims, depth + 1) }
    }

    private fun defaultValueForChar(ch: Char): Any? = when (ch) {
        'I', 'B', 'S', 'C', 'Z' -> 0
        'J' -> 0L
        'F' -> 0f
        'D' -> 0.0
        else -> null
    }

    private fun defaultValueForDesc(desc: String): Any? = when (desc.firstOrNull()) {
        'I', 'B', 'S', 'C', 'Z' -> 0
        'J' -> 0L
        'F' -> 0f
        'D' -> 0.0
        else -> null
    }

    private fun resolveStaticField(owner: String, name: String, desc: String): Any? {
        if (owner == "java/lang/System" && (name == "out" || name == "err")) {
            return VmObject("java/io/PrintStream")
        }
        if (owner == "java/lang/Boolean") {
            if (name == "TRUE") return VmObject("java/lang/Boolean").apply { setField("value", true) }
            if (name == "FALSE") return VmObject("java/lang/Boolean").apply { setField("value", false) }
        }
        if (owner == "javax/microedition/lcdui/List" && name == "SELECT_COMMAND") {
            return VmObject("javax/microedition/lcdui/Command").apply {
                setField("__cmdLabel", "SELECT")
                setField("__cmdType", 1)
            }
        }
        if (owner == "javax/microedition/media/Manager" && name == "TONE_DEVICE_LOCATOR") {
            return "device://tone"
        }
        if (owner == "javax/microedition/media/PlayerListener") {
            return when (name) {
                "STARTED" -> "started"
                "STOPPED" -> "stopped"
                "END_OF_MEDIA" -> "endOfMedia"
                "CLOSED" -> "closed"
                "ERROR" -> "error"
                "VOLUME_CHANGED" -> "volumeChanged"
                "DEVICE_AVAILABLE" -> "deviceAvailable"
                "DEVICE_UNAVAILABLE" -> "deviceUnavailable"
                else -> name.lowercase()
            }
        }
        val key = resolveFieldKey(owner, name, desc)
        val raw = staticFields[key]
        if (raw != null) return if (raw === VmObject.NULL_SENTINEL) null else raw
        return defaultValueForDesc(desc)
    }

    private fun defaultReturnForDesc(desc: String): Any? {
        val ret = desc.substringAfter(')', "V")
        return if (ret == "V") null else defaultValueForDesc(ret)
    }

    companion object {
        private val METHOD_MISS_SENTINEL = Any()
        private const val PROBE_SENTINEL_ARGB = 0xFF010203.toInt()
    }
}
