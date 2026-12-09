package com.oxvenzz.upscaleroffs

import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity

/** The first screen: pick a tool. */
class HomeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        if (savedInstanceState == null) CrashLog.showLast(this)
        val shapes = findViewById<ShapesView>(R.id.shapes)

        val title = findViewById<TextView>(R.id.homeTitle)
        title.post {
            val width = title.paint.measureText("Oxmo")
            title.paint.shader = LinearGradient(0f, 0f, width, 0f,
                Color.parseColor("#6C47FF"), Color.parseColor("#00E5FF"), Shader.TileMode.CLAMP)
            title.invalidate()
        }

        // Intro: "Oxmo" fades in over the black screen, then the animated shapes appear
        val intro = findViewById<View>(R.id.intro)
        val introTitle = findViewById<TextView>(R.id.introTitle)
        val introSub = findViewById<TextView>(R.id.introSub)
        if (savedInstanceState == null) {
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

        fun onTap(view: View, action: () -> Unit) {
            view.setOnClickListener {
                shapes.celebrate()
                view.animate().scaleX(0.94f).scaleY(0.94f).setDuration(80).withEndAction {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                }.start()
                action()
            }
        }
        onTap(findViewById(R.id.openUpscale)) { startActivity(Intent(this, MainActivity::class.java)) }
        onTap(findViewById(R.id.openSeparate)) { startActivity(Intent(this, SeparateActivity::class.java)) }
        onTap(findViewById(R.id.menu)) { showMenu() }
        onTap(findViewById(R.id.kill)) {
            // Close the app completely: remove it from Recents and stop its process (and any work in it)
            CrashLog.userKill(this)
            finishAndRemoveTask()
            window.decorView.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 250)
        }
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
            show("About", "Oxmo\nOffline tools: photo upscaler and music separator\n\nDeveloper: Oxcozmovenzz")
        }
        row("📄   Licenses") {
            show("Licenses", asset("model_credit.txt") + "\n\n" + asset("separate_credit.txt") + "\n\n" + asset("licenses.txt"))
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
            .getOrDefault("")

    private fun show(title: String, text: String) {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title).setMessage(text).setPositiveButton("Close", null).show()
    }
}
