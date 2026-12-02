package com.taocrypt.micmask.mtkprobe

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ResultReceiver
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

class MainActivity : Activity() {
    private lateinit var pick: Button
    private lateinit var report: TextView
    private var connection: ServiceConnection? = null
    private var runId = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val logFile get() = File(filesDir, "last-probe.txt")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pick = Button(this).apply {
            text = "选择实验文件夹并运行"
            setOnClickListener { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 1) }
        }
        report = TextView(this).apply {
            setTextIsSelectable(true)
            text = if (logFile.isFile) logFile.readText() else "文件夹内应包含 stage.tflite、input.f32 和 expected.f32。"
        }
        val copy = Button(this).apply {
            text = "复制报告"
            setOnClickListener {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("RVC LiteRT", report.text))
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(pick); addView(copy)
            addView(ScrollView(this@MainActivity).apply { addView(report) })
        })
    }

    @Deprecated("Platform file picker result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val tree = data?.data ?: return
        if (requestCode != 1 || resultCode != RESULT_OK || connection != null) return
        runId = System.currentTimeMillis()
        val id = runId
        report.text = ""; logFile.writeText(""); pick.isEnabled = false
        var cpuReady = false
        val receiver = object : ResultReceiver(handler) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle) {
                if (connection == null || runId != id) return
                val message = resultData.getString("line") ?: return
                line(message)
                if (resultCode == ProbeService.CPU_READY) cpuReady = true
                if (resultCode == ProbeService.COMPLETE) finishRun()
            }
        }
        fun disconnected(reason: String) {
            if (connection == null || runId != id) return
            val saved = File(filesDir, "cpu-$id.f32").isFile
            line("probeProcess=$reason selected=${if (cpuReady || saved) "CPU" else "NONE"}")
            finishRun()
        }
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                try {
                    Messenger(service).send(Message.obtain().apply {
                        this.data = Bundle().apply {
                            putString("tree", tree.toString()); putLong("id", id); putParcelable("receiver", ProbeService.callbackProxy(receiver))
                        }
                    })
                } catch (e: android.os.RemoteException) { disconnected("binder-failed") }
            }
            override fun onServiceDisconnected(name: ComponentName) = disconnected("disconnected")
            override fun onBindingDied(name: ComponentName) = disconnected("binding-died")
        }
        connection = conn
        if (!bindService(Intent(this, ProbeService::class.java), conn, Context.BIND_AUTO_CREATE)) {
            connection = null; pick.isEnabled = true; line("无法启动实验进程")
        }
    }

    private fun line(s: String) { report.append("$s\n"); logFile.appendText("$s\n") }
    private fun finishRun() {
        connection?.let { unbindService(it) }
        connection = null
        pick.isEnabled = true
    }

    override fun onDestroy() { finishRun(); super.onDestroy() }
}
