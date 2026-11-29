package com.example.wheelmic

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.File
import java.util.Locale

class MicTapService : AccessibilityService() {
    companion object {
        const val ACTION_TAP_MIC = "com.example.wheelmic.ACTION_TAP_MIC"
        private const val TAG = "WheelMic"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var tapRequested = false
    private var attempts = 0
    private var clickInProgress = false
    private fun log(message: String) = Log.i(TAG, message)

    private data class Candidate(
        val bounds: Rect,
        val windowType: Int,
        val packageName: String,
        val score: Int,
        val node: AccessibilityNodeInfo
    )

    private val requestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_TAP_MIC) return
            log("Received mic tap request")
            tapRequested = true
            attempts = 0
            clickInProgress = false
            tryTapFloatingMic()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        log("Accessibility service connected; cross-device mic detection active")
        val restorePrefs = getSharedPreferences(RestorePrefs.PREFS_NAME, MODE_PRIVATE)
        if (!restorePrefs.contains(RestorePrefs.KEY_RESTORE_AFTER_RESTART)) {
            // Enabling this AccessibilityService in Android settings is the user's
            // opt-in to restore this same service after a head-unit restart.
            restorePrefs.edit().putBoolean(RestorePrefs.KEY_RESTORE_AFTER_RESTART, true).apply()
        }
        val filter = IntentFilter(ACTION_TAP_MIC)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(requestReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(requestReceiver, filter)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (tapRequested) tryTapFloatingMic()
    }

    private fun tryTapFloatingMic() {
        if (!tapRequested || clickInProgress) return
        if (attempts >= 30) {
            log("Assistant microphone not found after $attempts attempts")
            tapRequested = false
            return
        }
        attempts++

        // Floating controls are exposed as different AccessibilityWindowInfo types
        // by different Android/Topway firmware builds. Do not assume TYPE_SYSTEM.
        val allWindows = windows
        if (attempts == 1) {
            log("Searching ${allWindows.size} accessibility windows: " +
                allWindows.joinToString { "type=${it.type}, title=${it.title}" })
        }

        val candidates = allWindows.asSequence().flatMap { window ->
            val root = window.root
            if (root == null) emptySequence()
            else findMicNodes(root).asSequence().mapNotNull { node ->
                val bounds = Rect().also(node::getBoundsInScreen)
                val packageName = node.packageName?.toString().orEmpty()
                val description = node.contentDescription?.toString().orEmpty()
                val text = node.text?.toString().orEmpty()
                val score = micLabelScore(description, text, window.type)
                if (score <= 0 || packageName == packageNameForHelper() ||
                    !node.isVisibleToUser || !node.isEnabled || bounds.isEmpty ||
                    bounds.width() > 120 || bounds.height() > 120
                ) {
                    null
                } else {
                    Candidate(
                        bounds = bounds,
                        windowType = window.type,
                        packageName = packageName,
                        score = score,
                        node = AccessibilityNodeInfo.obtain(node)
                    )
                }
            }
        }.toList()

        val candidate = candidates.maxWithOrNull(
            compareBy<Candidate> { it.score }
                .thenByDescending { -(it.bounds.width().toLong() * it.bounds.height()) }
        )
        if (candidate == null) {
            if (attempts == 1) log("No recognizable assistant mic control found; retrying")
            handler.postDelayed({ tryTapFloatingMic() }, 150L)
            return
        }

        log("Targeting mic at ${candidate.bounds}, package=${candidate.packageName}, " +
            "windowType=${candidate.windowType}, score=${candidate.score}, " +
            "clickable=${candidate.node.isClickable}")
        clickInProgress = true
        handler.postDelayed({
            val clicked = candidate.node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            log("Mic ACTION_CLICK returned $clicked")
            if (clicked) {
                completeMicTap()
            } else {
                // Only inject a coordinate gesture at a positively identified mic node.
                val b = candidate.bounds
                val path = Path().apply { moveTo(b.exactCenterX(), b.exactCenterY()) }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, 100))
                    .build()
                val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        log("Mic tap completed via gesture; playing listening cue")
                        completeMicTap()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        log("Mic tap gesture was cancelled")
                        clickInProgress = false
                        handler.postDelayed({ tryTapFloatingMic() }, 150L)
                    }
                }, handler)
                log("dispatchGesture returned $dispatched")
                if (!dispatched) {
                    clickInProgress = false
                    handler.postDelayed({ tryTapFloatingMic() }, 150L)
                }
            }
        }, 100L)
    }

    private fun packageNameForHelper(): String = packageName

    private fun micLabelScore(description: String, text: String, windowType: Int): Int {
        val label = "$description $text".trim().lowercase(Locale.ROOT)
        if (label.isBlank()) return 0

        val labelScore = when {
            "assistant microphone" in label || "assistant mic" in label -> 100
            "microphone" in label || "מיקרופון" in label -> 80
            "voice input" in label || "start listening" in label || "התחל להאזין" in label -> 70
            label == "mic" || label.contains(" mic ") -> 60
            else -> 0
        }
        if (labelScore == 0) return 0

        // Prefer system/overlay windows, but accept application windows too because
        // some firmware exposes floating assistant widgets as TYPE_APPLICATION.
        return labelScore + if (windowType == AccessibilityWindowInfo.TYPE_SYSTEM) 10 else 0
    }

    private fun completeMicTap() {
        log("Assistant mic activation completed; playing listening cue")
        tapRequested = false
        clickInProgress = false
        playListeningBeep()
    }

    private fun playListeningBeep() {
        var player: MediaPlayer? = null
        var toneFile: File? = null
        try {
            val encoded = assets.open("google_open.wav.b64").bufferedReader().use { it.readText() }
            val audioFile = File(cacheDir, "voice_search_open.wav")
            toneFile = audioFile
            audioFile.writeBytes(Base64.decode(encoded, Base64.DEFAULT))
            val mediaPlayer = MediaPlayer()
            player = mediaPlayer
            mediaPlayer.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            mediaPlayer.setDataSource(audioFile.absolutePath)
            mediaPlayer.setOnCompletionListener {
                it.release()
                audioFile.delete()
            }
            mediaPlayer.setOnErrorListener { mp, _, _ ->
                mp.release()
                audioFile.delete()
                true
            }
            mediaPlayer.prepare()
            mediaPlayer.start()
        } catch (error: Exception) {
            log("Listening cue playback failed; using short system beep: ${error.message}")
            try { player?.release() } catch (_: IllegalStateException) {}
            toneFile?.delete()
            val fallback = ToneGenerator(AudioManager.STREAM_MUSIC, 55)
            fallback.startTone(ToneGenerator.TONE_PROP_BEEP, 100)
            handler.postDelayed({ fallback.release() }, 250L)
        }
    }

    private fun findMicNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            val description = node.contentDescription?.toString().orEmpty()
            val text = node.text?.toString().orEmpty()
            if (micLabelScore(description, text, AccessibilityWindowInfo.TYPE_APPLICATION) > 0) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                log("Found possible mic node at $bounds in ${node.packageName}; " +
                    "description='$description', text='$text', clickable=${node.isClickable}")
                found += node
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let(stack::add)
        }
        return found
    }

    override fun onInterrupt() {
        tapRequested = false
        clickInProgress = false
    }

    override fun onDestroy() {
        try { unregisterReceiver(requestReceiver) } catch (_: IllegalArgumentException) {}
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
