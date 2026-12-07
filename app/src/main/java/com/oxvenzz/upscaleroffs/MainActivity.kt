package com.oxvenzz.upscaleroffs

import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Color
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
        val shapes = findViewById<ShapesView>(R.id.shapes)
        val preview = findViewById<ImageView>(R.id.preview)
        val progress = findViewById<ProgressBar>(R.id.progress)
        val message = findViewById<TextView>(R.id.message)
        val group = findViewById<RadioGroup>(R.id.models)
        val pick = findViewById<View>(R.id.pick)
        val upscale = findViewById<View>(R.id.upscale)
        val cancel = findViewById<View>(R.id.cancel)
        val save = findViewById<View>(R.id.save)

        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        model.mode = prefs.getString("mode", null) ?: if (prefs.getBoolean("cpuOnly", false)) "cpu" else "auto"
        model.autoSave = prefs.getBoolean("autoSave", true)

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
        onTap(findViewById(R.id.menu)) { showMenu() }

        lifecycleScope.launch {
            model.state.collect { s ->
                preview.setImageBitmap(s.preview ?: s.input)
                progress.progress = (s.progress * 100).toInt()
                message.text = s.message ?: if (s.busy) {
                    "Working... ${(s.progress * 100).toInt()}%" + (if (s.device.isNotEmpty()) "  \u00B7  ${s.device}" else "") +
                        (if (s.eta.isNotEmpty()) "  \u00B7  ${s.eta}" else "")
                } else ""
                shapes.setPaused(s.working)
                if (s.working) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                choices.forEach { (button, _) -> button.isEnabled = !s.busy }
                pick.isEnabled = !s.busy
                upscale.isEnabled = !s.busy && s.input != null
                cancel.isEnabled = s.busy
                save.isEnabled = !s.busy && s.output != null && !s.saved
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
            show("About", "Upscaler\nOffline 4x image upscaler\n\nDeveloper: Oxcozmovenzz")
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
        row("⚡   Which model?") {
            show("Models", "Fast: quickest, less detail.\nHeavy: more detail, much slower.\n" +
                "Medium and Ultra: available when added by the developer.\n\n" +
                "Processing time depends on your phone and the image size.")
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

    private fun asset(name: String): String =
        runCatching { assets.open(name).bufferedReader().use { it.readText() } }
            .getOrDefault("Not available")

    private fun show(title: String, text: String) {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title).setMessage(text).setPositiveButton("Close", null).show()
    }
}
