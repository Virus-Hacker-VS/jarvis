package com.jarvis.assistant.ui.apps

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.databinding.ActivityAppDrawerBinding
import com.jarvis.assistant.databinding.ItemAppGridBinding
import com.jarvis.assistant.util.ThemeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-screen launcher app grid with instant search, pinned & recent quick bar,
 * and long-press launcher actions (Pin/Unpin, App Info, Uninstall).
 */
class AppDrawerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_INITIAL_QUERY = "extra_initial_query"
    }

    private lateinit var binding: ActivityAppDrawerBinding
    private val preferences by lazy { JarvisApp.instance.preferences }
    private val allApps = mutableListOf<AppEntry>()
    private lateinit var adapter: AppGridAdapter
    private var appsLoaded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        binding = ActivityAppDrawerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applyDynamicBackground(binding.root)

        adapter = AppGridAdapter { entry -> launchApp(entry) }
        binding.rvApps.layoutManager = GridLayoutManager(this, gridSpanCount())
        binding.rvApps.adapter = adapter
        binding.rvApps.setHasFixedSize(true)

        binding.btnAppsBack.setOnClickListener { closeWithTransition() }
        binding.etAppSearch.doAfterTextChanged { filterApps(it?.toString().orEmpty()) }
        binding.etAppSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard()
                true
            } else {
                false
            }
        }

        val initialQuery = intent.getStringExtra(EXTRA_INITIAL_QUERY)?.trim().orEmpty()
        if (initialQuery.isNotEmpty()) {
            binding.etAppSearch.setText(initialQuery)
            binding.etAppSearch.setSelection(initialQuery.length)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                closeWithTransition()
            }
        })

        binding.tvAppsCount.text = "Loading apps…"
        loadApps()
    }

    override fun onResume() {
        super.onResume()
        if (appsLoaded) renderQuickStrip()
    }

    private fun closeWithTransition() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.fade_in_fast, R.anim.slide_down_out)
    }

    private fun gridSpanCount(): Int {
        val widthDp = resources.configuration.screenWidthDp
        return (widthDp / 76).coerceIn(4, 6)
    }

    private fun loadApps() {
        lifecycleScope.launch {
            val apps = withContext(Dispatchers.IO) { loadInstalledApps() }
            if (isFinishing || isDestroyed) return@launch
            allApps.clear()
            allApps.addAll(apps)
            appsLoaded = true
            renderQuickStrip()
            filterApps(binding.etAppSearch.text?.toString().orEmpty())
        }
    }

    private fun loadInstalledApps(): List<AppEntry> {
        val result = mutableListOf<AppEntry>()
        try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(intent, 0)
            }
            val seen = mutableSetOf<String>()
            for (info in resolved) {
                val pkg = info.activityInfo?.packageName ?: continue
                if (pkg == packageName || !seen.add(pkg)) continue
                try {
                    val icon = loadGridIcon(info.loadIcon(packageManager))
                    result.add(
                        AppEntry(
                            label = info.loadLabel(packageManager).toString().ifBlank { pkg },
                            packageName = pkg,
                            icon = icon
                        )
                    )
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
        return result.sortedBy { it.label.lowercase() }
    }

    private fun loadGridIcon(source: Drawable): Drawable {
        return try {
            val size = (64 * resources.displayMetrics.density).toInt().coerceAtLeast(64)
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            source.setBounds(0, 0, size, size)
            source.draw(canvas)
            BitmapDrawable(resources, bitmap)
        } catch (_: Throwable) {
            source
        }
    }

    private fun renderQuickStrip() {
        if (!appsLoaded) return
        val byPkg = allApps.associateBy { it.packageName }
        val pinned = preferences.pinnedApps.mapNotNull { byPkg[it] }.sortedBy { it.label.lowercase() }
        val recent = preferences.getRecentApps(8)
            .filter { it !in preferences.pinnedApps }
            .mapNotNull { byPkg[it] }
        val quickList = (pinned + recent).take(10)

        if (quickList.isEmpty()) {
            binding.quickAppsSection.visibility = View.GONE
            return
        }

        binding.quickAppsSection.visibility = View.VISIBLE
        binding.quickAppsRow.removeAllViews()
        val textColor = themeColor(R.attr.themeTextPrimary)
        val pinnedSet = preferences.pinnedApps

        quickList.forEach { entry ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = ContextCompat.getDrawable(this@AppDrawerActivity, R.drawable.bg_ref_row_icon)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(dp(68), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(8)
                }
            }
            card.addView(ImageView(this).apply {
                setImageDrawable(entry.icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            })
            card.addView(TextView(this).apply {
                text = if (entry.packageName in pinnedSet) "★ ${entry.label}" else entry.label
                setTextColor(textColor)
                textSize = 10f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, 0)
            })
            card.setOnClickListener { launchApp(entry) }
            card.setOnLongClickListener {
                showAppActionsDialog(entry)
                true
            }
            binding.quickAppsRow.addView(card)
        }
    }

    private fun filterApps(query: String) {
        if (!appsLoaded) return
        val clean = query.trim().lowercase()
        val filtered = if (clean.isEmpty()) {
            allApps.toList()
        } else {
            allApps.filter {
                it.label.lowercase().contains(clean) ||
                    it.packageName.lowercase().contains(clean)
            }
        }
        adapter.submit(filtered)
        binding.tvAppsCount.text = if (clean.isEmpty()) {
            "${allApps.size} apps • long-press to pin or manage"
        } else {
            "${filtered.size} of ${allApps.size} apps"
        }
        binding.tvAppsEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun launchApp(entry: AppEntry) {
        val launch = packageManager.getLaunchIntentForPackage(entry.packageName)
        if (launch == null) {
            Toast.makeText(this, "${entry.label} launch nahi ho paya.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            preferences.recordAppLaunch(entry.packageName)
            startActivity(launch)
            finish()
        } catch (t: Throwable) {
            Toast.makeText(
                this,
                "${entry.label} launch failed: ${t.message}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun showAppActionsDialog(entry: AppEntry) {
        val isPinned = entry.packageName in preferences.pinnedApps
        val options = arrayOf(
            if (isPinned) "Unpin from Quick Bar" else "Pin to Quick Bar",
            "App Info",
            "Uninstall"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(entry.label)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val nowPinned = preferences.togglePinnedApp(entry.packageName)
                        renderQuickStrip()
                        Toast.makeText(
                            this,
                            if (nowPinned) "Pinned ${entry.label}" else "Unpinned ${entry.label}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    1 -> openAppInfo(entry)
                    2 -> uninstallApp(entry)
                }
            }
            .show()
    }

    private fun openAppInfo(entry: AppEntry) {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${entry.packageName}")
                }
            )
        } catch (_: Throwable) {
        }
    }

    private fun uninstallApp(entry: AppEntry) {
        try {
            startActivity(
                Intent(Intent.ACTION_DELETE).apply {
                    data = Uri.parse("package:${entry.packageName}")
                }
            )
        } catch (_: Throwable) {
            Toast.makeText(this, "Uninstall prompt open nahi hua.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.hideSoftInputFromWindow(binding.etAppSearch.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    private fun themeColor(attr: Int): Int {
        val tv = TypedValue()
        theme.resolveAttribute(attr, tv, true)
        return tv.data
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private data class AppEntry(
        val label: String,
        val packageName: String,
        val icon: Drawable
    )

    private inner class AppGridAdapter(
        private val onClick: (AppEntry) -> Unit
    ) : RecyclerView.Adapter<AppGridAdapter.Holder>() {

        private val items = mutableListOf<AppEntry>()

        fun submit(newItems: List<AppEntry>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val itemBinding = ItemAppGridBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return Holder(itemBinding)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val entry = items[position]
            holder.binding.ivAppIcon.setImageDrawable(entry.icon)
            holder.binding.tvAppLabel.text = entry.label
            holder.binding.root.setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                view.animate().scaleX(0.9f).scaleY(0.9f).setDuration(70L).withEndAction {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(140L)
                        .setInterpolator(OvershootInterpolator(1.2f)).start()
                    onClick(entry)
                }.start()
            }
            holder.binding.root.setOnLongClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                showAppActionsDialog(entry)
                true
            }
        }

        override fun getItemCount(): Int = items.size

        inner class Holder(val binding: ItemAppGridBinding) :
            RecyclerView.ViewHolder(binding.root)
    }
}
