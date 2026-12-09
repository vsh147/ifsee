package io.github.vsh147.ifsee

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import io.github.vsh147.ifsee.databinding.ActivityLogBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LogActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLogBinding
    private lateinit var adapter: LogAdapter
    private val logWriter by lazy { EventLogWriter.get(this) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLogBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.inflateMenu(R.menu.log_menu)
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_share_log -> {
                    LogSharer.share(this, logWriter.getFile())
                    true
                }
                R.id.action_refresh_log -> {
                    loadLog(scrollToTop = true)
                    true
                }
                R.id.action_clear_log -> {
                    confirmClear()
                    true
                }
                else -> false
            }
        }

        adapter = LogAdapter()
        binding.logRecycler.layoutManager = LinearLayoutManager(this)
        binding.logRecycler.adapter = adapter
        binding.logRecycler.addItemDecoration(
            DividerItemDecoration(this, DividerItemDecoration.VERTICAL)
        )

        loadLog(scrollToTop = false)
    }

    private fun loadLog(scrollToTop: Boolean) {
        scope.launch {
            val records = withContext(Dispatchers.IO) {
                val file = logWriter.getFile()
                if (!file.exists() || file.length() == 0L) {
                    emptyList()
                } else {
                    val text = try {
                        file.readText(Charsets.UTF_8)
                    } catch (e: Exception) {
                        ""
                    }
                    EventLogParser.parse(text).takeLast(MAX_RECORDS).asReversed()
                }
            }
            adapter.submitList(records) {
                if (scrollToTop && records.isNotEmpty()) {
                    binding.logRecycler.scrollToPosition(0)
                }
            }
            binding.emptyText.visibility = if (records.isEmpty()) View.VISIBLE else View.GONE
            binding.logRecycler.visibility = if (records.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle(R.string.clear_log_title)
            .setMessage(R.string.clear_log_message)
            .setPositiveButton(R.string.clear_log) { _, _ -> clearLog() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun clearLog() {
        scope.launch {
            withContext(Dispatchers.IO) { logWriter.clear() }
            loadLog(scrollToTop = true)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val MAX_RECORDS = 200
    }
}
