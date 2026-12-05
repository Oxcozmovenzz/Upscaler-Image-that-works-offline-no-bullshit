package com.oxvenzz.upscaleroffs

import android.app.AlertDialog
import android.os.Bundle
import android.view.View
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
        val preview = findViewById<ImageView>(R.id.preview)
        val progress = findViewById<ProgressBar>(R.id.progress)
        val message = findViewById<TextView>(R.id.message)
        val pick = findViewById<View>(R.id.pick)
        val upscale = findViewById<View>(R.id.upscale)
        val cancel = findViewById<View>(R.id.cancel)
        val save = findViewById<View>(R.id.save)
        val choices = listOf(R.id.fast to "fast", R.id.heavy to "heavy")
            .map { (id, name) -> findViewById<RadioButton>(id) to name }

        choices.forEach { (button, name) ->
            button.isChecked = model.modelName == name
            button.setOnClickListener { model.modelName = name }
        }

        findViewById<View>(R.id.menu).setOnClickListener { anchor ->
            val popup = PopupMenu(this, anchor)
            popup.menu.add("About")
            popup.menu.add("Licenses")
            popup.setOnMenuItemClickListener { item ->
                if (item.title == "About") {
                    show("About", "Upscaler\nOffline 4x image upscaler\n\nDeveloper: Oxcozmovenzz")
                } else {
                    show("Licenses", asset("model_credit.txt") + "\n\n" + asset("licenses.txt"))
                }
                true
            }
            popup.show()
        }

        pick.setOnClickListener {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        upscale.setOnClickListener { model.upscale() }
        cancel.setOnClickListener { model.cancel() }
        save.setOnClickListener { model.save() }

        lifecycleScope.launch {
            model.state.collect { s ->
                preview.setImageBitmap(s.output ?: s.input)
                progress.progress = (s.progress * 100).toInt()
                message.text = s.message ?: if (s.busy) "Working... ${(s.progress * 100).toInt()}%" else ""
                choices.forEach { (button, _) -> button.isEnabled = !s.busy }
                pick.isEnabled = !s.busy
                upscale.isEnabled = !s.busy && s.input != null
                cancel.isEnabled = s.busy
                save.isEnabled = !s.busy && s.output != null
            }
        }
    }

    private fun asset(name: String): String =
        runCatching { assets.open(name).bufferedReader().use { it.readText() } }
            .getOrDefault("Not available")

    private fun show(title: String, text: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(text)
            .setPositiveButton("Close", null).show()
    }
}
