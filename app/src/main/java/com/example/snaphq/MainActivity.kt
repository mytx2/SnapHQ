package com.example.snaphq

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.example.snaphq.video.VideoOptimizer

class MainActivity : ComponentActivity() {

    private lateinit var videoOptimizer: VideoOptimizer
    private lateinit var selectButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView

    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) {
                processVideo(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        videoOptimizer = VideoOptimizer(applicationContext)

        val density = resources.displayMetrics.density

        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0D0D0D"))
            val pad = (24 * density).toInt()
            setPadding(pad, pad, pad, pad)
        }

        val ownerText = TextView(this).apply {
            text = "Owned by my_tx2"
            setTextColor(Color.parseColor("#B0B0B0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.05f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (16 * density).toInt()
            }
        }

        val pillBackground = GradientDrawable().apply {
            setColor(Color.parseColor("#FFFC00"))
            cornerRadius = 100f * density
        }

        selectButton = Button(this).apply {
            text = "Select Video & Send to Snapchat"
            isAllCaps = false
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            background = pillBackground
            val hPad = (28 * density).toInt()
            val vPad = (16 * density).toInt()
            setPadding(hPad, vPad, hPad, vPad)
            setOnClickListener {
                pickVideoLauncher.launch("video/*")
            }
        }

        progressBar = ProgressBar(this).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (20 * density).toInt()
            }
        }

        statusText = TextView(this).apply {
            text = "Processing video..."
            setTextColor(Color.parseColor("#FFFC00"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
            }
        }

        rootLayout.addView(ownerText)
        rootLayout.addView(selectButton)
        rootLayout.addView(progressBar)
        rootLayout.addView(statusText)
        setContentView(rootLayout)

        handleIncomingShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingShare(intent)
    }

    private fun handleIncomingShare(incomingIntent: Intent?) {
        if (incomingIntent?.action == Intent.ACTION_SEND && incomingIntent.type?.startsWith("video/") == true) {
            val sharedUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                incomingIntent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                incomingIntent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (sharedUri != null) {
                processVideo(sharedUri)
            }
        }
    }

    private fun processVideo(uri: Uri) {
        setProcessingState(true)
        videoOptimizer.optimize(
            uri,
            object : VideoOptimizer.Callback {
                override fun onSuccess(savedUri: Uri) {
                    runOnUiThread {
                        setProcessingState(false)
                        videoOptimizer.shareToSnapchat(savedUri)
                    }
                }

                override fun onError(exception: Exception) {
                    runOnUiThread {
                        setProcessingState(false)
                        Toast.makeText(
                            this@MainActivity,
                            "Couldn't process that video: ${exception.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        )
    }

    private fun setProcessingState(isProcessing: Boolean) {
        selectButton.isEnabled = !isProcessing
        selectButton.alpha = if (isProcessing) 0.5f else 1.0f
        progressBar.visibility = if (isProcessing) View.VISIBLE else View.GONE
        statusText.visibility = if (isProcessing) View.VISIBLE else View.GONE
    }
}
