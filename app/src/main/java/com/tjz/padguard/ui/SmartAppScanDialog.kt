package com.tjz.padguard.ui

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.AppPolicyInheritance
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.policy.SmartAppClassifier
import java.util.concurrent.Executors

/**
 * 开箱 / 应用管理一键智能扫描弹窗（手机端底部 Sheet，平板端居中）：
 * - 后台线程扫描全机已安装应用，按「学习 / 音频 / 视频 / 游戏 / 工具」分组展示；
 * - 所有应用默认【不勾选】，由家长亲自勾选确认后一键批量添加，安全零误放。
 */
object SmartAppScanDialog {

    private data class CandidateApp(
        val packageName: String,
        val label: String,
        val suggestedCategoryId: String
    )

    fun show(activity: Activity, onImported: () -> Unit) {
        val store = PolicyStore.get(activity)
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val isPhone = OemCompatibility.isPhone(activity)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                if (isPhone) {
                    val r = dp(26).toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                } else {
                    cornerRadius = dp(22).toFloat()
                }
                setColor(Color.WHITE)
            }
            if (isPhone) setPadding(dp(18), dp(10), dp(18), dp(22))
            else setPadding(dp(22), dp(20), dp(22), dp(20))
        }

        val dialog = AlertDialog.Builder(activity).setView(root).create()

        if (isPhone) {
            root.addView(View(activity).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(Color.parseColor("#D1D1D6"))
                }
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(10)
                }
            })
        }

        // 标题栏
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "智能扫描本机常用应用"
            textSize = 18.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
        })
        titleCol.addView(TextView(activity).apply {
            text = "自动识别分类，默认全部不勾选，请按需勾选后一键添加"
            textSize = 12f
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        header.addView(TextView(activity).apply {
            text = "✕"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(activity, R.color.bg_segment_track))
            }
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)

        // 加载中占位
        val loadingBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, dp(36), 0, dp(36))
            addView(ProgressBar(activity).apply {
                isIndeterminate = true
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            })
            addView(TextView(activity).apply {
                text = "正在智能识别本机应用…"
                textSize = 13.5f
                setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
                setPadding(0, dp(10), 0, 0)
            })
        }
        root.addView(loadingBox)

        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(6))
        }
        val maxListHeight = (activity.resources.displayMetrics.heightPixels * 0.52f).toInt()
        val scrollView = ScrollView(activity).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                maxListHeight
            ).apply { topMargin = dp(8) }
            addView(listContainer)
        }
        root.addView(scrollView)

        val btnConfirm = TextView(activity).apply {
            text = "请先勾选要添加的应用"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            alpha = 0.5f
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.brand_primary))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(46)
            ).apply { topMargin = dp(12) }
            visibility = View.GONE
        }
        root.addView(btnConfirm)

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.35f)
            if (isPhone) {
                setGravity(Gravity.BOTTOM)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                val widthPx = minOf(dp(440), (activity.resources.displayMetrics.widthPixels * 0.90f).toInt())
                setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }

        val executor = Executors.newSingleThreadExecutor()
        dialog.setOnDismissListener { executor.shutdownNow() }

        val appCtx = activity.applicationContext
        val selfPkg = activity.packageName
        executor.execute {
            val pm = appCtx.packageManager
            val existingRules = store.getAllRules()
            val categories = store.getCategories()
            val catMap = categories.associateBy { it.id }

            val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolves = runCatching {
                pm.queryIntentActivities(query, PackageManager.MATCH_ALL)
            }.getOrDefault(emptyList())

            val candidates = resolves
                .map { it.activityInfo.packageName }
                .distinct()
                .filter { pkg ->
                    pkg != selfPkg &&
                        !OemCompatibility.isSystemHomePackage(appCtx, pkg) &&
                        !OemCompatibility.isSensitiveSettingsOrInstaller(appCtx, pkg) &&
                        existingRules[pkg]?.allowedInLauncher != true
                }
                .mapNotNull { pkg ->
                    val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return@mapNotNull null
                    val label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(pkg)
                    val matchedCat = SmartAppClassifier.classifyAppInfo(ai, label) ?: return@mapNotNull null
                    val finalCatId = if (catMap.containsKey(matchedCat)) matchedCat else categories.first().id
                    CandidateApp(pkg, label, finalCatId)
                }
                .sortedWith(compareBy({ catMap[it.suggestedCategoryId]?.sortOrder ?: 99 }, { it.label }))

            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return@runOnUiThread
                loadingBox.visibility = View.GONE
                scrollView.visibility = View.VISIBLE
                btnConfirm.visibility = View.VISIBLE

                if (candidates.isEmpty()) {
                    listContainer.addView(TextView(activity).apply {
                        text = "未发现新的待分类常用应用（或均已添加到儿童桌面）。\n你也可以在「应用与分类」列表中手动勾选任意应用。"
                        textSize = 13.5f
                        gravity = Gravity.CENTER
                        setLineSpacing(dp(4).toFloat(), 1f)
                        setTextColor(ContextCompat.getColor(activity, R.color.ink_muted))
                        setPadding(dp(14), dp(36), dp(14), dp(36))
                    })
                    btnConfirm.text = "知道了"
                    btnConfirm.alpha = 1f
                    btnConfirm.setOnClickListener { dialog.dismiss() }
                    return@runOnUiThread
                }

                val selectedMap = linkedMapOf<String, CandidateApp>()
                fun updateConfirmButton() {
                    val count = selectedMap.size
                    btnConfirm.text = if (count > 0) "一键添加所选应用（$count 个）" else "请先勾选要添加的应用"
                    btnConfirm.alpha = if (count > 0) 1.0f else 0.48f
                }

                val grouped = candidates.groupBy { it.suggestedCategoryId }
                categories.forEach { cat ->
                    val groupApps = grouped[cat.id].orEmpty()
                    if (groupApps.isEmpty()) return@forEach

                    val groupCheckboxes = mutableListOf<CheckBox>()
                    val groupHeader = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(4), dp(10), dp(4), dp(6))
                    }
                    groupHeader.addView(View(activity).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(Color.parseColor(cat.palette.textHex))
                        }
                        layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(7) }
                    })
                    groupHeader.addView(TextView(activity).apply {
                        text = "${cat.name}（识别到 ${groupApps.size} 个）"
                        textSize = 14f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    val btnToggleAll = TextView(activity).apply {
                        text = "全选本组"
                        textSize = 12f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(ContextCompat.getColor(activity, R.color.brand_primary))
                        setPadding(dp(8), dp(4), dp(8), dp(4))
                        setOnClickListener {
                            val allChecked = groupCheckboxes.all { it.isChecked }
                            val target = !allChecked
                            groupCheckboxes.forEach { cb -> cb.isChecked = target }
                            (it as TextView).text = if (target) "取消本组" else "全选本组"
                        }
                    }
                    groupHeader.addView(btnToggleAll)
                    listContainer.addView(groupHeader)

                    val groupCard = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = GradientDrawable().apply {
                            cornerRadius = dp(14).toFloat()
                            setColor(ContextCompat.getColor(activity, R.color.bg_canvas))
                        }
                        setPadding(dp(10), dp(4), dp(10), dp(4))
                    }
                    groupApps.forEach { cand ->
                        val cb = CheckBox(activity).apply {
                            text = cand.label
                            textSize = 14f
                            setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
                            isChecked = false // 默认全部不勾选，由家长确认
                            setPadding(dp(4), dp(8), dp(4), dp(8))
                            setOnCheckedChangeListener { _, checked ->
                                if (checked) selectedMap[cand.packageName] = cand
                                else selectedMap.remove(cand.packageName)
                                updateConfirmButton()
                            }
                        }
                        groupCheckboxes.add(cb)
                        groupCard.addView(cb)
                    }
                    listContainer.addView(groupCard)
                }

                updateConfirmButton()
                btnConfirm.setOnClickListener {
                    if (selectedMap.isEmpty()) {
                        Toast.makeText(activity, "请至少勾选 1 个应用", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    val existing = store.getAllRules()
                    selectedMap.values.forEach { cand ->
                        val prev = existing[cand.packageName]
                        val rule = (prev ?: AppRule(
                            packageName = cand.packageName,
                            appLabel = cand.label,
                            allowedInLauncher = true,
                            categoryId = cand.suggestedCategoryId,
                            policyMode = AppPolicyInheritance.FOLLOW_CATEGORY
                        )).copy(
                            appLabel = cand.label,
                            allowedInLauncher = true,
                            categoryId = cand.suggestedCategoryId
                        )
                        store.saveRule(rule)
                    }
                    AuditLogStore.get(activity).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "智能扫描批量添加 ${selectedMap.size} 个应用",
                        selectedMap.values.joinToString("、") { it.label }
                    )
                    KioskController.syncEnforcementPolicies(activity)
                    Toast.makeText(activity, "已添加 ${selectedMap.size} 个应用到青芽守护桌面", Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                    onImported()
                }
            }
        }
    }
}
