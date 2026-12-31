package com.qareeb.app
import android.app.*
import android.content.*
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.view.*
import android.widget.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {
    private lateinit var net: Net
    private lateinit var label: TextView
    private lateinit var bar: ProgressBar
    private lateinit var list: LinearLayout
    private lateinit var lock: WifiManager.MulticastLock
    private var target: Peer? = null
    private var lastPct = -1

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun button(t: String, f: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; setOnClickListener { f() } }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        lock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).createMulticastLock("q")
        lock.acquire()
        label = TextView(this).apply { textSize = 18f; text = "افتح التطبيق على الجهازين في نفس شبكة الواي فاي" }
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        list = column()
        val root = column().apply { layoutDirection = View.LAYOUT_DIRECTION_RTL; setPadding(40, 40, 40, 40) }
        root.addView(label); root.addView(bar)
        root.addView(button("تحديث الأجهزة") { net.refresh() })
        root.addView(ScrollView(this).apply { addView(list) })
        setContentView(root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        net = Net(this); net.start()
    }
    override fun onDestroy() { net.stop(); lock.release(); super.onDestroy() }

    fun status(s: String) = runOnUiThread { label.text = s; lastPct = -1 }
    fun progress(name: String, done: Long, total: Long) = runOnUiThread {
        val p = if (total > 0) (done * 100 / total).toInt() else 0
        if (p != lastPct) { lastPct = p; bar.progress = p; label.text = "$name  $p%" }
    }
    fun showPeers() = runOnUiThread {
        list.removeAllViews()
        net.peers.values.forEach { p -> list.addView(button("${p.alias}  (${p.ip})") { choose(p) }) }
    }
    private fun choose(p: Peer) {
        AlertDialog.Builder(this).setItems(arrayOf("إرسال ملفات", "إرسال نص")) { _, w ->
            if (w == 0) {
                target = p
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 1)
            } else {
                val e = EditText(this)
                AlertDialog.Builder(this).setView(e).setPositiveButton("إرسال") { _, _ ->
                    if (e.text.isNotEmpty()) net.send(p, emptyList(), e.text.toString())
                }.show()
            }
        }.show()
    }
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        val c = data?.clipData
        val uris: List<Uri> = if (c != null) (0 until c.itemCount).map { c.getItemAt(it).uri } else listOfNotNull(data?.data)
        val p = target ?: return
        if (uris.isNotEmpty()) net.send(p, uris, null)
    }
    fun ask(msg: String): Boolean {
        val q = ArrayBlockingQueue<Boolean>(1)
        var d: AlertDialog? = null
        runOnUiThread {
            d = AlertDialog.Builder(this).setMessage(msg).setCancelable(false)
                .setPositiveButton("قبول") { _, _ -> q.offer(true) }
                .setNegativeButton("رفض") { _, _ -> q.offer(false) }.show()
        }
        val ok = q.poll(60, TimeUnit.SECONDS) ?: false
        runOnUiThread { d?.dismiss() }
        return ok
    }
    fun message(who: String, text: String) = runOnUiThread {
        AlertDialog.Builder(this).setTitle(who).setMessage(text).setPositiveButton("نسخ") { _, _ ->
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("q", text))
        }.setNegativeButton("إغلاق", null).show()
    }
}
