package com.oxvenzz.upscaleroffs

import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model: UpscaleViewModel by viewModels()
    private val picker = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) model.pick(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        if (savedInstanceState == null) CrashLog.showLast(this)
        val shapes = findViewById<ShapesView>(R.id.shapes)
        val preview = findViewById<CompareView>(R.id.preview)
        val progress = findViewById<ProgressBar>(R.id.progress)
        val message = findViewById<TextView>(R.id.message)
        val group = findViewById<RadioGroup>(R.id.models)
        val pick = findViewById<View>(R.id.pick)
        val upscale = findViewById<View>(R.id.upscale)
        val cancel = findViewById<View>(R.id.cancel)
        val save = findViewById<View>(R.id.save)
        val cropSelect = findViewById<View>(R.id.cropSelect)
        val cropRun = findViewById<View>(R.id.cropRun)
        val fullView = findViewById<View>(R.id.fullView)

        // Intro: "Oxmo" fades in over the black screen, then the animated shapes appear
        val intro = findViewById<View>(R.id.intro)
        val introTitle = findViewById<TextView>(R.id.introTitle)
        val introSub = findViewById<TextView>(R.id.introSub)
        if (savedInstanceState == null && intent.getBooleanExtra("intro", false)) {
            val textWidth = introTitle.paint.measureText("Oxmo")
            introTitle.paint.shader = LinearGradient(0f, 0f, textWidth, 0f,
                Color.parseColor("#6C47FF"), Color.parseColor("#00E5FF"), Shader.TileMode.CLAMP)
            introTitle.alpha = 0f
            introTitle.scaleX = 0.8f
            introTitle.scaleY = 0.8f
            introSub.alpha = 0f
            introTitle.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(700).start()
            introSub.animate().alpha(1f).setStartDelay(500).setDuration(500).start()
            intro.animate().alpha(0f).setStartDelay(1900).setDuration(450)
                .withEndAction { intro.visibility = View.GONE }.start()
            intro.setOnClickListener { // tap to skip
                intro.animate().cancel()
                intro.visibility = View.GONE
            }
        } else {
            intro.visibility = View.GONE
        }

        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        model.mode = prefs.getString("mode", null) ?: if (prefs.getBoolean("cpuOnly", false)) "cpu" else "auto"
        model.autoSave = prefs.getBoolean("autoSave", true)
        model.format = prefs.getString("format", null) ?: "safetensors"

        val installed = assets.list("")?.toSet() ?: emptySet()
        val ids = mapOf("fast" to R.id.fast, "medium" to R.id.medium,
            "heavy" to R.id.heavy, "ultra" to R.id.ultra)
        val choices = ids.map { (name, id) -> findViewById<RadioButton>(id) to name }
        group.check(ids.getValue(model.modelName))
        choices.forEach { (button, name) ->
            val available = "$name.param" in installed
            button.alpha = if (available) 1f else 0.4f
            button.setOnClickListener {
                shapes.celebrate()
                if (available) {
                    model.modelName = name
                } else {
                    group.check(ids.getValue(model.modelName))
                    Toast.makeText(this, "This model has not been added yet", Toast.LENGTH_SHORT).show()
                }
            }
        }

        fun onTap(view: View, action: () -> Unit) {
            view.setOnClickListener {
                shapes.celebrate()
                view.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).withEndAction {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                }.start()
                action()
            }
        }
        onTap(pick) {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        onTap(upscale) { model.upscale() }
        onTap(cancel) { model.cancel() }
        onTap(save) { model.save() }
        onTap(cropSelect) { model.setView("select") }
        onTap(cropRun) {
            // in the "select" view the square under the frame is used; otherwise the last square (or the middle)
            val square = if (model.state.value.view == "select") preview.frameRect() else null
            model.cropTest(square)
        }
        onTap(fullView) { model.setView("full") }
        onTap(findViewById(R.id.menu)) { showMenu() }
        onTap(findViewById(R.id.kill)) {
            // Close the app completely: remove it from Recents and stop its process (and any work in it)
            CrashLog.userKill(this)
            finishAndRemoveTask()
            window.decorView.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 250)
        }

        lifecycleScope.launch {
            model.state.collect { s ->
                val photo = s.input
                val piece = s.cropIn
                when {
                    s.view == "crop" && piece != null -> preview.setContent(piece, s.cropOut, null, 0, null)
                    s.view == "select" && photo != null ->
                        preview.setContent(photo, null, null, UpscaleEngine.cropSize(photo.width, photo.height), s.cropRect)
                    else -> preview.setContent(photo, s.preview, s.output, 0, null)
                }
                progress.progress = (s.progress * 100).toInt()
                message.text = s.message ?: if (s.busy) {
                    "Working... ${(s.progress * 100).toInt()}%" + (if (s.device.isNotEmpty()) "  \u00B7  ${s.device}" else "") +
                        (if (s.eta.isNotEmpty()) "  \u00B7  ${s.eta}" else "")
                } else if (s.view == "select" && s.input != null) {
                    "Move the photo under the frame, pinch to zoom, then tap Test crop"
                } else ""
                shapes.setPaused(s.working)
                if (s.working) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                choices.forEach { (button, _) -> button.isEnabled = !s.busy }
                pick.isEnabled = !s.busy
                upscale.isEnabled = !s.busy && s.input != null
                cancel.isEnabled = s.busy
                save.isEnabled = !s.busy && s.output != null && !s.saved && s.view != "crop"
                cropSelect.isEnabled = !s.busy && s.input != null && s.view != "select"
                cropRun.isEnabled = !s.busy && s.input != null
                fullView.isEnabled = !s.busy && s.input != null && s.view != "full"
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        UpscaleEngine.focused = hasFocus
    }

    override fun onStart() {
        super.onStart()
        UpscaleEngine.visible = true
    }

    override fun onStop() {
        super.onStop()
        UpscaleEngine.visible = false
        UpscaleEngine.releaseLater()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun showMenu() {
        val dialog = Dialog(this)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.sheet)
            setPadding(dp(20), dp(16), dp(20), dp(28))
        }
        fun row(label: String, action: () -> Unit) {
            val view = TextView(this).apply {
                text = label
                textSize = 17f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), 0, dp(18), 0)
                setBackgroundResource(R.drawable.chip)
                setOnClickListener { dialog.dismiss(); action() }
            }
            val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56))
            params.topMargin = dp(10)
            sheet.addView(view, params)
        }
        row("ℹ️   About") {
            show("About", "Oxmo\nOffline 4x image upscaler\n\nDeveloper: Oxcozmovenzz")
        }
        row("📄   Licenses") {
            show("Licenses", asset("model_credit.txt") + "\n\n" + asset("licenses.txt"))
        }
        val modeNames = mapOf(
            "auto" to "Auto (best for your phone)",
            "hybrid" to "CPU+GPU together",
            "gpu" to "GPU only",
            "cpu" to "CPU only"
        )
        row("\uD83D\uDE80   Processing: ${modeNames.getValue(model.mode)} (tap to change)") {
            val order = listOf("auto", "hybrid", "gpu", "cpu")
            model.mode = order[(order.indexOf(model.mode) + 1) % order.size]
            getSharedPreferences("settings", MODE_PRIVATE).edit().putString("mode", model.mode).apply()
            Toast.makeText(this, modeNames.getValue(model.mode), Toast.LENGTH_SHORT).show()
        }
        row(if (model.autoSave) "\uD83D\uDCBE   Auto-save to gallery: On" else "\uD83D\uDCBE   Auto-save to gallery: Off") {
            model.autoSave = !model.autoSave
            getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("autoSave", model.autoSave).apply()
            Toast.makeText(this, if (model.autoSave) "Auto-save on" else "Auto-save off", Toast.LENGTH_SHORT).show()
        }
        row("\uD83D\uDCE6   Medium file: .${model.format} (tap to change)") {
            val installed = assets.list("")?.toSet() ?: emptySet()
            if ("medium_pth.param" !in installed) {
                Toast.makeText(this, "The .pth version is not in this build", Toast.LENGTH_SHORT).show()
            } else {
                model.format = if (model.format == "pth") "safetensors" else "pth"
                getSharedPreferences("settings", MODE_PRIVATE).edit().putString("format", model.format).apply()
                Toast.makeText(this, "Medium: .${model.format}", Toast.LENGTH_SHORT).show()
            }
        }
        row("⚡   Which model?") {
            val installed = assets.list("")?.toSet() ?: emptySet()
            fun status(name: String) = if ("$name.param" in installed) "" else "  (not added in this build)"
            fun called(title: String): String {
                val found = modelOf(title)
                return if (found.isEmpty()) "" else "Model: $found\n"
            }
            val twoFiles = if ("medium_pth.param" in installed)
                "Two files of this model: .safetensors and .pth (choose in the menu).\n" else ""
            show("Models",
                "Fast" + status("fast") + "\n" + called("Fast") +
                    "Clean, natural upscaling for good-quality photos. Best when the picture is already sharp and has little noise.\n\n" +
                "Medium" + status("medium") + "\n" + called("Medium") + twoFiles +
                    "Detailed photo result. Handles JPEG compression and slight blur, so saved or shared photos come out cleaner.\n\n" +
                "Heavy" + status("heavy") + "\n" + called("Heavy") +
                    "Photo restoration. Cleans up noise, lens blur and JPEG/WebP compression, so photos from the web or messengers look clearer.\n\n" +
                "Ultra" + status("ultra") + "\n" + called("Ultra") +
                    "Photo restoration like Heavy: removes noise, lens blur and JPEG/WebP compression, and is also trained on downscaled, low-resolution images.\n\n" +
                "Processing time depends on your phone and the image size.\n\n" +
                "Tip: Select crop + Test crop upscales just a small square, so you can compare models and modes in seconds. " +
                "On a result, drag the line to compare before and after, and pinch to zoom.")
        }
        dialog.setContentView(sheet)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            attributes.windowAnimations = android.R.style.Animation_InputMethod
        }
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    /** Model name from the credits text: "Medium model: 4xNomos8kSC by ..." gives "4xNomos8kSC". */
    private fun modelOf(title: String): String {
        val match = Regex("^$title model: (\\S+)", RegexOption.MULTILINE).find(asset("model_credit.txt"))
        return match?.groupValues?.get(1) ?: ""
    }

    private fun asset(name: String): String =
        runCatching { assets.open(name).bufferedReader().use { it.readText() } }
            .getOrDefault("Not available")

    private fun show(title: String, text: String) {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title).setMessage(text).setPositiveButton("Close", null).show()
    }
}
