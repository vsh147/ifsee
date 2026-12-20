package io.github.vsh147.ifsee

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.view.View
import android.view.accessibility.AccessibilityManager
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import io.github.vsh147.ifsee.databinding.ActivityMainBinding
import io.github.vsh147.ifsee.model.Rule
import io.github.vsh147.ifsee.model.RulesJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: RulesRepository
    private lateinit var adapter: RulesAdapter
    private val logWriter by lazy { EventLogWriter.get(this) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val json = RulesJson.json

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = RulesRepository(this)
        adapter = RulesAdapter(
            onEnabledChange = { rule, enabled ->
                scope.launch { repository.upsert(rule.copy(enabled = enabled)) }
            },
            onEdit = { openRule(it) },
            onDelete = { confirmDelete(it) }
        )
        binding.rulesRecycler.layoutManager = LinearLayoutManager(this)
        binding.rulesRecycler.adapter = adapter

        scope.launch {
            repository.rulesFlow.collect { adapter.submitList(it) }
        }

        binding.openSettingsButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.addRuleButton.setOnClickListener {
            openRule(Rule(name = getString(R.string.new_rule), packageName = ""))
        }
        binding.galleryButton.setOnClickListener {
            val intent = Intent(Intent.ACTION_VIEW, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(intent)
        }
        binding.openLogButton.setOnClickListener {
            startActivity(Intent(this, LogActivity::class.java))
        }
        binding.shareLogButton.setOnClickListener { LogSharer.share(this, logWriter.getFile()) }
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun updateStatus() {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        val component = ComponentName(this, DumpService::class.java).flattenToString()
        val isEnabledInSettings = enabled.split(':').any { it.equals(component, ignoreCase = true) }
        val isRunning = isServiceRunning()

        binding.statusText.setText(
            when {
                !isEnabledInSettings -> R.string.service_disabled
                isRunning -> R.string.service_enabled
                else -> R.string.service_not_running
            }
        )
        binding.statusWarningText.visibility =
            if (isEnabledInSettings && !isRunning) View.VISIBLE else View.GONE
    }

    private fun isServiceRunning(): Boolean {
        val expected = ComponentName(this, DumpService::class.java)
        val manager = getSystemService(AccessibilityManager::class.java) ?: return false
        val running = try {
            manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        } catch (_: Exception) {
            return false
        }
        return running.any { info ->
            val id = info.id ?: return@any false
            val service = ComponentName.unflattenFromString(id) ?: return@any false
            service.packageName == expected.packageName &&
                service.className == expected.className
        }
    }

    private fun openRule(rule: Rule) {
        val intent = Intent(this, RuleActivity::class.java)
            .putExtra(RuleActivity.EXTRA_RULE_JSON, json.encodeToString(rule))
        startActivity(intent)
    }

    private fun confirmDelete(rule: Rule) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_rule_title)
            .setMessage(R.string.delete_rule_message)
            .setPositiveButton(R.string.delete) { _, _ ->
                scope.launch { repository.delete(rule.id) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
