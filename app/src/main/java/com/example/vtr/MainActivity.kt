package com.example.vtr

import android.content.ContentValues
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var videoUri: Uri? = null
    private var job: Job? = null
    private val transcript = StringBuilder()

    private lateinit var status: TextView
    private lateinit var output: TextView
    private lateinit var intervalIn: EditText
    private lateinit var topIn: EditText
    private lateinit var botIn: EditText
    private lateinit var speakLive: CheckBox
    private lateinit var startBtn: Button

    private val picker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            videoUri = uri
            status.text = "Video selected. Press Start."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        tts = TextToSpeech(this) { s ->
            if (s == TextToSpeech.SUCCESS) {
                tts?.language = Locale.getDefault()
                ttsReady = true
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }

        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        }

        fun field(label: String, def: String): EditText {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(TextView(this).apply { text = label }, LinearLayout.LayoutParams(0, -2, 2f))
            val e = EditText(this).apply {
                setText(def)
                inputType = InputType.TYPE_CLASS_NUMBER
            }
            row.addView(e, LinearLayout.LayoutParams(0, -2, 1f))
            root.addView(row)
            return e
        }

        root.addView(button("1. Pick video") { picker.launch("video/*") })
        intervalIn = field("Check every (ms)", "500")
        topIn = field("Ignore top (%)", "8")
        botIn = field("Ignore bottom (%)", "8")
        speakLive = CheckBox(this).apply { text = "Speak new text while scanning"; isChecked = true }
        root.addView(speakLive)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        startBtn = button("2. Start") { start() }
        row.addView(startBtn, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(button("Stop") { stop() }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(button("Speak all") { speakAll() }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(row)

        status = TextView(this).apply { text = "Pick a video to begin." }
        root.addView(status)

        output = TextView(this).apply { textSize = 16f; setTextIsSelectable(true) }
        val scroll = ScrollView(this).apply { addView(output) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        setContentView(root)
    }

    private fun start() {
        val uri = videoUri ?: run { status.text = "Pick a video first."; return }
        if (job?.isActive == true) return
        transcript.clear()
        output.text = ""
        val interval = (intervalIn.text.toString().toLongOrNull() ?: 500L).coerceAtLeast(100L)
        val top = (topIn.text.toString().toFloatOrNull() ?: 8f).coerceIn(0f, 80f) / 100f
        val bot = (botIn.text.toString().toFloatOrNull() ?: 8f).coerceIn(0f, 80f) / 100f
        startBtn.isEnabled = false

        job = lifecycleScope.launch {
            try {
                process(uri, interval, top, bot)
                status.text = "Done."
            } catch (e: CancellationException) {
                status.text = "Stopped."
                throw e
            } catch (e: Exception) {
                status.text = "Error: ${e.message}"
            } finally {
                startBtn.isEnabled = true
                if (transcript.isNotEmpty()) save()
            }
        }
    }

    private fun stop() {
        job?.cancel()
        tts?.stop()
    }

    private fun speakAll() {
        if (!ttsReady || transcript.isEmpty()) return
        tts?.stop()
        transcript.lines().filter { it.isNotBlank() }.forEachIndexed { i, line ->
            // strip the [mm:ss] prefix when speaking
            val spoken = line.replace(Regex("^\\[\\d+:\\d+] "), "")
            tts?.speak(spoken, TextToSpeech.QUEUE_ADD, null, "all$i")
        }
    }

    private suspend fun process(uri: Uri, intervalMs: Long, topFrac: Float, botFrac: Float) {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(this, uri)
            val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            var prevSig: IntArray? = null
            var prevLines = emptyList<String>()
            var ocrCount = 0
            var t = 0L
            while (t <= durMs) {
                currentCoroutineContext().ensureActive()

                val prepared: Pair<Bitmap, IntArray>? = withContext(Dispatchers.Default) {
                    val frame = r.getFrameAtTime(t * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
                    frame?.let {
                        val c = cropAndScale(it, topFrac, botFrac)
                        Pair(c, signature(c))
                    }
                }

                if (prepared != null) {
                    val (bmp, sig) = prepared
                    val last = prevSig
                    if (last == null || sigDiff(last, sig) > 4.0) {
                        prevSig = sig
                        val lines = ocr(bmp)
                        ocrCount++
                        if (lines.isNotEmpty()) {
                            val fresh = newLines(prevLines, lines)
                            prevLines = lines
                            if (fresh.isNotEmpty()) emit(t, fresh)
                        }
                    }
                }
                status.text = "Scanning ${fmt(t)} / ${fmt(durMs)}  (OCR runs: $ocrCount)"
                t += intervalMs
            }
        } finally {
            r.release()
        }
    }

    private suspend fun ocr(bmp: Bitmap): List<String> {
        val text = recognizer.process(InputImage.fromBitmap(bmp, 0)).await()
        return text.textBlocks
            .flatMap { it.lines }
            .sortedBy { it.boundingBox?.top ?: 0 }
            .map { it.text.trim() }
            .filter { norm(it).length >= 2 }
    }

    private fun emit(tMs: Long, lines: List<String>) {
        val chunk = lines.joinToString("\n") { "[${fmt(tMs)}] $it" }
        transcript.append(chunk).append("\n")
        output.append(chunk + "\n")
        if (speakLive.isChecked && ttsReady) {
            tts?.speak(lines.joinToString(". "), TextToSpeech.QUEUE_ADD, null, "t$tMs")
        }
    }

    private fun fmt(ms: Long): String = "%02d:%02d".format(ms / 60000, (ms / 1000) % 60)

    private fun save() {
        try {
            val name = "video_text_${System.currentTimeMillis()}.txt"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/VideoTextReader")
            }
            val out = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            out?.let { u ->
                contentResolver.openOutputStream(u)?.use { it.write(transcript.toString().toByteArray()) }
            }
            status.text = "${status.text}  Saved: Download/VideoTextReader/$name"
        } catch (e: Exception) {
            status.text = "${status.text}  Save failed: ${e.message}"
        }
    }

    override fun onDestroy() {
        tts?.shutdown()
        recognizer.close()
        super.onDestroy()
    }
}
