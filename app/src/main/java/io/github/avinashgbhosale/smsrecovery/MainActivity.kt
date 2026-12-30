package io.github.avinashgbhosale.smsrecovery

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateFormat
import android.text.format.Formatter
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import io.github.avinashgbhosale.smsrecovery.core.RecoveredMessage
import io.github.avinashgbhosale.smsrecovery.core.Source
import java.util.Date

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var search: EditText
    private lateinit var rootButton: Button
    private lateinit var filesButton: Button

    private var all: List<RecoveredMessage> = emptyList()
    private var shown: List<RecoveredMessage> = emptyList()
    private val adapter = MessageAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        progress = findViewById(R.id.progress)
        search = findViewById(R.id.search)
        rootButton = findViewById(R.id.scan_root)
        filesButton = findViewById(R.id.scan_files)

        val list = findViewById<ListView>(R.id.list)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ -> showMessage(shown[position]) }

        rootButton.setOnClickListener {
            status.setText(R.string.status_requesting_root)
            runScan { it.scanWithRoot() }
        }
        filesButton.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            startActivityForResult(intent, REQUEST_OPEN)
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = applyFilter()
        })

        @Suppress("UNCHECKED_CAST", "DEPRECATION")
        (lastNonConfigurationInstance as? List<RecoveredMessage>)?.let {
            all = it
            if (it.isNotEmpty()) search.visibility = View.VISIBLE
            applyFilter()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRetainNonConfigurationInstance(): Any = all

    private fun runScan(work: (Scanner) -> ScanResult) {
        setBusy(true)
        Thread {
            val scanner = Scanner(applicationContext) { name ->
                runOnUiThread { status.text = getString(R.string.status_scanning, name) }
            }
            val outcome = runCatching { work(scanner) }
            runOnUiThread {
                setBusy(false)
                outcome.fold(::showResult) { e ->
                    status.text = when (e) {
                        is NoRootException -> getString(R.string.status_no_root)
                        is NoDatabaseException -> getString(R.string.status_no_db)
                        else -> getString(R.string.status_failed, e.message ?: e.javaClass.simpleName)
                    }
                }
            }
        }.start()
    }

    private fun setBusy(busy: Boolean) {
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        rootButton.isEnabled = !busy
        filesButton.isEnabled = !busy
    }

    private fun showResult(result: ScanResult) {
        all = result.messages
        val size = Formatter.formatShortFileSize(this, result.bytesScanned)
        status.text = if (all.isEmpty()) {
            getString(R.string.status_done_none, size)
        } else {
            resources.getQuantityString(R.plurals.status_done, all.size, all.size, size) +
                if (result.liveSmsSeen) "" else getString(R.string.status_no_live)
        }
        search.visibility = if (all.isEmpty()) View.GONE else View.VISIBLE
        applyFilter()
    }

    private fun applyFilter() {
        val q = search.text.toString().trim()
        shown = if (q.isEmpty()) all else all.filter {
            it.address.contains(q, ignoreCase = true) || it.body.contains(q, ignoreCase = true)
        }
        adapter.notifyDataSetChanged()
    }

    private fun sender(m: RecoveredMessage) = m.address.ifEmpty { getString(R.string.unknown_sender) }

    private fun meta(m: RecoveredMessage): String {
        val date = Date(m.date)
        val parts = mutableListOf("${DateFormat.getMediumDateFormat(this).format(date)} ${DateFormat.getTimeFormat(this).format(date)}")
        when (m.box) {
            1 -> parts.add(getString(R.string.box_received))
            2 -> parts.add(getString(R.string.box_sent))
        }
        parts.add(getString(if (m.source == Source.RECEIVE_LOG) R.string.source_log else R.string.source_free))
        return parts.joinToString(" · ")
    }

    private fun showMessage(m: RecoveredMessage) {
        AlertDialog.Builder(this)
            .setTitle(sender(m))
            .setMessage("${meta(m)}\n\n${m.body}")
            .setPositiveButton(R.string.close, null)
            .setNeutralButton(R.string.copy) { _, _ ->
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(sender(m), m.body))
                Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.export -> {
            if (all.isEmpty()) {
                Toast.makeText(this, R.string.nothing_to_export, Toast.LENGTH_SHORT).show()
            } else {
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/csv")
                    .putExtra(Intent.EXTRA_TITLE, "recovered-sms.csv")
                startActivityForResult(intent, REQUEST_EXPORT)
            }
            true
        }
        R.id.about -> {
            AlertDialog.Builder(this).setTitle(R.string.app_name).setMessage(R.string.about_text)
                .setPositiveButton(R.string.close, null).show()
            true
        }
        else -> super.onOptionsItemSelected(item)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQUEST_OPEN -> {
                val uris = ArrayList<Uri>()
                data.clipData?.let { clip -> for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri) }
                if (uris.isEmpty()) data.data?.let(uris::add)
                if (uris.isNotEmpty()) runScan { it.scanFiles(uris) }
            }
            REQUEST_EXPORT -> data.data?.let(::export)
        }
    }

    private fun export(uri: Uri) {
        val messages = all
        Thread {
            val outcome = runCatching {
                contentResolver.openOutputStream(uri)!!.bufferedWriter().use { w ->
                    w.write("\uFEFF")
                    w.write(Csv.render(messages))
                }
            }
            runOnUiThread {
                val text = outcome.fold({ getString(R.string.exported, messages.size) }) {
                    getString(R.string.status_failed, it.message ?: it.javaClass.simpleName)
                }
                Toast.makeText(this, text, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private inner class MessageAdapter : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: layoutInflater.inflate(R.layout.item_message, parent, false)
            val m = shown[position]
            view.findViewById<TextView>(R.id.sender).text = sender(m)
            view.findViewById<TextView>(R.id.meta).text = meta(m)
            view.findViewById<TextView>(R.id.body).text = m.body
            return view
        }
    }

    companion object {
        private const val REQUEST_OPEN = 1
        private const val REQUEST_EXPORT = 2
    }
}
