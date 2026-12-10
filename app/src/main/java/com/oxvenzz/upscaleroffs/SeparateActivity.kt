package com.oxvenzz.upscaleroffs

import android.content.Intent
import android.graphics.Color
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/** Choose a song, split it into stems, listen to the results. */
class SeparateActivity : ComponentActivity() {
    private var player: MediaPlayer? = null
    private var playingUri: Uri? = null
    private var shownStems: List<StemFile>? = null
    private val playLabels = HashMap<Uri, TextView>()

    private val songPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {}
            stopPlayer()
            Thread { SeparateEngine.pick(applicationContext, uri) }.also { it.name = "pick-song" }.start()
        }
    }

    private val modelPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        CrashLog.stage(this@SeparateActivity, "")
        if (uri != null) {
            val selectedSix = this@SeparateActivity.getSharedPreferences("settings", MODE_PRIVATE).getBoolean("sepSix", false)
            Thread { SeparateEngine.importModel(applicationContext, uri, selectedSix) }.also { it.name = "import-model" }.start()
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_separate)
        if (savedInstanceState == null) CrashLog.showLast(this)
        val shapes = findViewById<ShapesView>(R.id.shapes)
        val songInfo = findViewById<TextView>(R.id.songInfo)
        val modelInfo = findViewById<TextView>(R.id.modelInfo)
        val message = findViewById<TextView>(R.id.message)
        val progress = findViewById<ProgressBar>(R.id.progress)
        val modeGroup = findViewById<RadioGroup>(R.id.modeGroup)
        val qualityGroup = findViewById<RadioGroup>(R.id.qualityGroup)
        val importModel = findViewById<Button>(R.id.importModel)
        val pick = findViewById<Button>(R.id.pick)
        val run = findViewById<Button>(R.id.run)
        val cancel = findViewById<Button>(R.id.cancel)
        val stemList = findViewById<LinearLayout>(R.id.stemList)

        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        var six = prefs.getBoolean("sepSix", false)
        var best = prefs.getBoolean("sepBest", true)
        modeGroup.check(if (six) R.id.stems6 else R.id.stems4)
        qualityGroup.check(if (best) R.id.best else R.id.quick)

        fun onTap(view: View, action: () -> Unit) {
            view.setOnClickListener {
                shapes.celebrate()
                view.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).withEndAction {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                }.start()
                action()
            }
        }

        var lastState = SeparateEngine.state.value
        fun render(s: SeparateState) {
            lastState = s
            val n = if (six) 6 else 4
            val ready = SeparateEngine.hasModel(this, six)
            songInfo.text = if (s.songName.isEmpty()) "No song chosen" else {
                val length = if (s.songSeconds > 0) "  ·  %d:%02d".format(s.songSeconds / 60, s.songSeconds % 60) else ""
                s.songName + length
            }
            modelInfo.text = if (ready) "$n-stem model: ready"
            else "$n-stem model: not added yet. Download ${if (six) "htdemucs_6s.onnx" else "htdemucs.onnx"} from the stem-models release of your repository, then tap Import model file."
            message.text = s.message ?: if (s.working) {
                "Separating... ${(s.progress * 100).toInt()}%" + (if (s.eta.isNotEmpty()) "  ·  ${s.eta}" else "")
            } else ""
            progress.progress = (s.progress * 100).toInt()
            shapes.setPaused(s.working)
            if (s.working) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            for (i in 0 until modeGroup.childCount) modeGroup.getChildAt(i).isEnabled = !s.busy
            for (i in 0 until qualityGroup.childCount) qualityGroup.getChildAt(i).isEnabled = !s.busy
            pick.isEnabled = !s.busy
            importModel.isEnabled = !s.busy
            run.isEnabled = !s.busy && SeparateEngine.hasSong() && ready
            cancel.isEnabled = s.working
            if (s.stems !== shownStems) {
                shownStems = s.stems
                showStems(stemList, s.stems)
            }
        }

        modeGroup.setOnCheckedChangeListener { _, id ->
            six = id == R.id.stems6
            prefs.edit().putBoolean("sepSix", six).apply()
            render(lastState)
        }
        qualityGroup.setOnCheckedChangeListener { _, id ->
            best = id == R.id.best
            prefs.edit().putBoolean("sepBest", best).apply()
        }

        onTap(pick) {
            songPicker.launch(arrayOf("audio/*", "video/*"))
        }
        onTap(importModel) {
            CrashLog.stage(this, "choosing a model file")
            modelPicker.launch(arrayOf("*/*"))
        }
        onTap(run) {
            stopPlayer()
            val context = applicationContext
            val useSix = six
            val useBest = best
            Thread { SeparateEngine.run(context, useSix, useBest) }.also { it.name = "separate" }.start()
        }
        onTap(cancel) { SeparateEngine.cancel() }
        onTap(findViewById(R.id.home)) { finish() }
        onTap(findViewById(R.id.kill)) {
            // Close the app completely: remove it from Recents and stop its process (and any work in it)
            CrashLog.userKill(this)
            finishAndRemoveTask()
            window.decorView.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 250)
        }

        lifecycleScope.launch {
            SeparateEngine.state.collect { render(it) }
        }
    }

    private fun showStems(list: LinearLayout, stems: List<StemFile>) {
        stopPlayer()
        list.removeAllViews()
        playLabels.clear()
        for (stem in stems) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.chip)
            }
            val name = TextView(this).apply {
                text = stem.name.replaceFirstChar { it.uppercase() }
                textSize = 16f
                setTextColor(Color.WHITE)
                setPadding(dp(18), 0, 0, 0)
            }
            val play = TextView(this).apply {
                text = PLAY
                textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(dp(18), 0, dp(18), 0)
                setBackgroundResource(R.drawable.btn)
                setOnClickListener { toggle(stem) }
            }
            playLabels[stem.uri] = play
            row.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(play, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply {
                marginEnd = dp(8)
            })
            list.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply {
                topMargin = dp(8)
            })
        }
    }

    private fun toggle(stem: StemFile) {
        if (playingUri == stem.uri) {
            stopPlayer()
            return
        }
        stopPlayer()
        try {
            val p = MediaPlayer()
            p.setDataSource(this, stem.uri)
            p.setOnCompletionListener { stopPlayer() }
            p.prepare()
            p.start()
            player = p
            playingUri = stem.uri
            playLabels[stem.uri]?.text = STOP
        } catch (e: Throwable) {
            Toast.makeText(this, "Could not play this file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopPlayer() {
        try { player?.release() } catch (_: Throwable) {}
        player = null
        playingUri = null
        playLabels.values.forEach { it.text = PLAY }
    }

    override fun onStop() {
        super.onStop()
        stopPlayer()
    }

    override fun onDestroy() {
        stopPlayer()
        super.onDestroy()
    }

    private companion object {
        const val PLAY = "▶  Play"
        const val STOP = "■  Stop"
    }
}
