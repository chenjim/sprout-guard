package com.tjz.padguard.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.remote.WeChatOfficialPushClient
import com.tjz.padguard.remote.WeChatPushConfig
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 平板/手机内嵌「微信测试号一键扫码自动配置」页面：
 * - 在受控应用内部以桌面 UA 打开腾讯官方测试号登录页，家长直接用手机微信扫平板屏幕即可登录；
 * - 严格域名沙箱（仅允许 *.weixin.qq.com / *.wx.qq.com），杜绝越狱外跳；
 * - 登录成功后自动提取页面中的 appID 与 appsecret，并自动点击填充提交「青芽守护提醒」模板，
 *   同时提供底部手动确认保存栏作为兜底。
 */
class WeChatSandboxAutoSetupActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var tvStepHint: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var bottomBar: LinearLayout
    private lateinit var tvDetectedInfo: TextView
    private lateinit var btnSaveNow: TextView
    private lateinit var successPanel: LinearLayout
    private lateinit var tvSuccessDetail: TextView
    private lateinit var btnResendTest: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private val finishedSaved = AtomicBoolean(false)
    private var templateSubmitAttempted = false

    @Volatile
    private var detectedAppId: String = ""
    @Volatile
    private var detectedAppSecret: String = ""
    @Volatile
    private var detectedTemplateId: String = ""

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || finishedSaved.get()) return
            injectExtractionScript()
            uiHandler.postDelayed(this, 1500L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val colorCard = ContextCompat.getColor(this, R.color.bg_card)
        val colorCanvas = ContextCompat.getColor(this, R.color.bg_canvas)
        val colorInkPrimary = ContextCompat.getColor(this, R.color.ink_primary)
        val colorInkSecondary = ContextCompat.getColor(this, R.color.ink_secondary)
        val colorBrand = ContextCompat.getColor(this, R.color.brand_primary)
        val colorGreen = ContextCompat.getColor(this, R.color.apple_green)
        val colorDivider = ContextCompat.getColor(this, R.color.divider_line)
        val colorTrack = ContextCompat.getColor(this, R.color.bg_segment_track)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colorCanvas)
        }

        // 顶栏
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(colorCard)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "微信测试号一键配置"
            textSize = 16.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
        })
        tvStepHint = TextView(this).apply {
            text = "第 1 步：请用家长手机微信扫下方二维码登录"
            textSize = 12f
            setTextColor(colorBrand)
            setPadding(0, dp(2), 0, 0)
        }
        titleCol.addView(tvStepHint)
        topBar.addView(titleCol)

        topBar.addView(TextView(this).apply {
            text = "关闭"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkSecondary)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(colorTrack)
            }
            setOnClickListener {
                if (finishedSaved.get()) {
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_SAVED, true))
                }
                finish()
            }
        })
        root.addView(topBar)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
        }
        root.addView(progressBar)

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = true
                displayZoomControls = false
                setSupportZoom(true)
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                userAgentString = DESKTOP_CHROME_UA
            }
            addJavascriptInterface(SandboxJsBridge(), "SproutSandboxBridge")
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    progressBar.progress = newProgress
                    progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return true
                    return !isAllowedWeChatHost(uri)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (url != null && url.contains("sandbox", ignoreCase = true) && !url.contains("sandbox/login")) {
                        tvStepHint.text = "第 2 步：已登录！正在自动读取 AppID/Secret 并创建模板..."
                        injectExtractionScript()
                    }
                }
            }
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        root.addView(webView)

        // 底部识别状态与兜底保存栏
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(colorCard)
            setPadding(dp(16), dp(10), dp(16), dp(12))
            visibility = View.GONE
        }
        root.addView(View(this).apply {
            setBackgroundColor(colorDivider)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })
        tvDetectedInfo = TextView(this).apply {
            textSize = 12.5f
            setTextColor(colorInkPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        btnSaveNow = TextView(this).apply {
            text = "保存并返回"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(colorGreen)
            }
            setOnClickListener { saveAndFinish(autoTriggered = false) }
        }
        bottomBar.addView(tvDetectedInfo)
        bottomBar.addView(btnSaveNow)
        root.addView(bottomBar)

        // 配置完成结果卡片（不自动闪关，让家长明确看到绑定结果与微信测试推送状态）
        successPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(28), dp(24), dp(28))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            visibility = View.GONE
        }
        val resultCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(colorCard)
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(colorCard)
            }
            setPadding(dp(24), dp(26), dp(24), dp(24))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                val maxW = dp(460)
                if (resources.displayMetrics.widthPixels > maxW + dp(48)) {
                    width = maxW
                }
            }
        }
        resultCard.addView(TextView(this).apply {
            text = "✅"
            textSize = 42f
            gravity = Gravity.CENTER
        })
        resultCard.addView(TextView(this).apply {
            text = "微信测试号已配置完成"
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(colorInkPrimary)
            setPadding(0, dp(10), 0, dp(8))
        })
        tvSuccessDetail = TextView(this).apply {
            text = "正在自动绑定已关注家长并发送微信测试卡片..."
            textSize = 14f
            gravity = Gravity.CENTER
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextColor(colorInkSecondary)
            setPadding(0, 0, 0, dp(20))
        }
        resultCard.addView(tvSuccessDetail)

        btnResendTest = TextView(this).apply {
            text = "没收到？重发测试卡片"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(colorBrand)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(colorCanvas)
                setStroke(dp(1), colorDivider)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            visibility = View.GONE
            setOnClickListener {
                val latest = PolicyStore.get(this@WeChatSandboxAutoSetupActivity).getWeChatPushConfig()
                if (latest.parents.isEmpty()) {
                    Toast.makeText(this@WeChatSandboxAutoSetupActivity, "暂未绑定家长账号", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                isEnabled = false
                text = "正在重新发送..."
                WeChatOfficialPushClient.sendOfficialTestMessageAsync(
                    this@WeChatSandboxAutoSetupActivity,
                    latest
                ) { pushRes ->
                    isEnabled = true
                    text = "没收到？重发测试卡片"
                    if (pushRes.isSuccess) {
                        tvSuccessDetail.text = "已向 ${latest.parents.joinToString("、") { it.name }} 重新发送测试卡片！\n请查看手机微信，确认收到后点下方按钮返回。"
                    } else {
                        tvSuccessDetail.text = "重发失败：${pushRes.exceptionOrNull()?.message}\n请检查手机网络或返回后手动测试。"
                    }
                }
            }
        }
        resultCard.addView(btnResendTest)

        val btnDoneReturn = TextView(this).apply {
            text = "完成了，返回"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(13), dp(16), dp(13))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(colorGreen)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                setResult(RESULT_OK, Intent().putExtra(EXTRA_SAVED, true))
                finish()
            }
        }
        resultCard.addView(btnDoneReturn)
        successPanel.addView(resultCard)
        root.addView(successPanel)

        setContentView(root)
        OemCompatibility.applyPageWindowPolicy(this, root, applyBottomInset = true)
        webView.loadUrl(WeChatOfficialPushClient.SANDBOX_LOGIN_URL)
        uiHandler.postDelayed(pollRunnable, 2000L)
    }

    private fun isAllowedWeChatHost(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "https" && scheme != "http") return false
        val host = uri.host?.lowercase().orEmpty()
        return host == "mp.weixin.qq.com" ||
            host == "open.weixin.qq.com" ||
            host.endsWith(".weixin.qq.com") ||
            host.endsWith(".wx.qq.com")
    }

    private fun injectExtractionScript() {
        val tplTitle = WeChatOfficialPushClient.RECOMMENDED_TEMPLATE_TITLE
        val tplBodyJs = WeChatOfficialPushClient.RECOMMENDED_TEMPLATE_BODY
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
        val shouldTryCreateTpl = if (templateSubmitAttempted) "false" else "true"
        val js = """
            (function(){
              try {
                var txt = document.body ? (document.body.innerText || '') : '';
                if (!txt) return;
                var idMatch = txt.match(/appID[\s：:]*([a-zA-Z0-9_-]{12,32})/i) || txt.match(/\b(wx[0-9a-fA-F]{14,20})\b/);
                var secMatch = txt.match(/appsecret[\s：:]*([0-9a-fA-F]{32})/i);
                var appId = idMatch ? idMatch[1].trim() : '';
                var appSecret = secMatch ? secMatch[1].trim() : '';
                if (!appId || !appSecret) return;

                var hasTemplate = false;
                var tplId = '';
                var rows = document.querySelectorAll('tr');
                for (var i = 0; i < rows.length; i++) {
                  var rtxt = rows[i].innerText || '';
                  if (rtxt.indexOf('青芽') >= 0 || rtxt.indexOf('{{title.DATA}}') >= 0) {
                    hasTemplate = true;
                    var cells = rows[i].querySelectorAll('td');
                    if (cells.length > 0) {
                      var cand = (cells[0].innerText || '').trim();
                      if (cand.length >= 20 && cand.indexOf(' ') < 0) tplId = cand;
                    }
                    break;
                  }
                }
                if (!hasTemplate) {
                  var allTd = document.querySelectorAll('td');
                  for (var j = 0; j < allTd.length; j++) {
                    var c = (allTd[j].innerText || '').trim();
                    if (/^[A-Za-z0-9_-]{30,50}$/.test(c)) {
                      hasTemplate = true;
                      tplId = c;
                      break;
                    }
                  }
                }

                var triggeredCreate = false;
                if (!hasTemplate && $shouldTryCreateTpl) {
                  var btns = document.querySelectorAll('a,button,input[type=button]');
                  for (var k = 0; k < btns.length; k++) {
                    var label = (btns[k].innerText || btns[k].value || '').trim();
                    if (label.indexOf('新增测试模板') >= 0) {
                      btns[k].click();
                      triggeredCreate = true;
                      setTimeout(function(){
                        try {
                          var titleInput = document.querySelector('input[name*=title],input[id*=title],.dialog input[type=text]');
                          var contentArea = document.querySelector('textarea[name*=content],textarea[id*=content],.dialog textarea,textarea');
                          if (titleInput) {
                            titleInput.value = "$tplTitle";
                            titleInput.dispatchEvent(new Event('input', {bubbles:true}));
                          }
                          if (contentArea) {
                            contentArea.value = "$tplBodyJs";
                            contentArea.dispatchEvent(new Event('input', {bubbles:true}));
                          }
                          var subBtns = document.querySelectorAll('a,button,input[type=button],input[type=submit]');
                          for (var m = 0; m < subBtns.length; m++) {
                            var sl = (subBtns[m].innerText || subBtns[m].value || '').trim();
                            if (sl === '提交' || sl === '确定' || sl === '保存') {
                              subBtns[m].click();
                              break;
                            }
                          }
                        } catch(_e){}
                      }, 450);
                      break;
                    }
                  }
                }
                SproutSandboxBridge.onExtracted(appId, appSecret, tplId, hasTemplate, triggeredCreate);
              } catch(e){}
            })();
        """.trimIndent()
        runCatching { webView.evaluateJavascript(js, null) }
    }

    private inner class SandboxJsBridge {
        @JavascriptInterface
        fun onExtracted(
            appId: String,
            appSecret: String,
            templateId: String,
            hasTemplate: Boolean,
            triggeredCreate: Boolean
        ) {
            if (WeChatPushConfig.validateAppId(appId) != null ||
                WeChatPushConfig.validateAppSecret(appSecret) != null
            ) {
                return
            }
            detectedAppId = appId.trim()
            detectedAppSecret = appSecret.trim()
            if (templateId.isNotBlank()) detectedTemplateId = templateId.trim()
            if (triggeredCreate) templateSubmitAttempted = true

            uiHandler.post {
                if (isFinishing || isDestroyed || finishedSaved.get()) return@post
                bottomBar.visibility = View.VISIBLE
                tvDetectedInfo.text = "已识别 AppID：${WeChatPushConfig.maskSecret(detectedAppId)}" +
                    if (hasTemplate) " · 模板已就绪" else " · 正在创建模板..."
                if (hasTemplate) {
                    tvStepHint.text = "已自动读取凭据与模板，正在保存..."
                    saveAndFinish(autoTriggered = true)
                } else if (triggeredCreate) {
                    tvStepHint.text = "已自动填充「青芽守护提醒」模板，等待页面刷新..."
                } else {
                    tvStepHint.text = "已读取 AppID/Secret！若尚未建模板请点页面「新增测试模板」或直接点下方保存"
                }
            }
        }
    }

    private fun saveAndFinish(autoTriggered: Boolean) {
        if (detectedAppId.isBlank() || detectedAppSecret.isBlank()) return
        if (!finishedSaved.compareAndSet(false, true)) return
        uiHandler.removeCallbacks(pollRunnable)

        val store = PolicyStore.get(this)
        val cur = store.getWeChatPushConfig()
        val updated = cur.copy(
            appId = detectedAppId,
            appSecret = detectedAppSecret,
            templateId = detectedTemplateId.ifBlank { cur.templateId }
        )
        store.saveWeChatPushConfig(updated)
        AuditLogStore.get(this).logEvent(
            AuditEventType.POLICY_CHANGE,
            "平板内嵌网页自动配置微信测试号",
            "AppID=${WeChatPushConfig.maskSecret(detectedAppId)}"
        )

        // 切换到清晰的成功提示界面，不再自动闪关
        tvStepHint.text = "配置已完成，请确认手机微信收到测试提醒后点击返回"
        webView.visibility = View.GONE
        bottomBar.visibility = View.GONE
        progressBar.visibility = View.GONE
        successPanel.visibility = View.VISIBLE
        tvSuccessDetail.text = if (autoTriggered) {
            "已自动读取测试号凭据与消息模板！\n正在同步已关注家长并发送测试卡片..."
        } else {
            "测试号凭据已保存！\n正在同步已关注家长并发送测试卡片..."
        }

        // 方案 1：私有测试号内已有已关注的家人微信时，直接全部自动绑定并立刻发送测试卡片
        val appCtx = applicationContext
        val savedAppId = detectedAppId
        val savedSecret = detectedAppSecret
        Thread {
            val res = WeChatOfficialPushClient.listFollowerOpenIdsSync(savedAppId, savedSecret)
            val followers = res.getOrDefault(emptyList()).distinct()
            var latest = PolicyStore.get(appCtx).getWeChatPushConfig()
            var added = 0
            if (followers.isNotEmpty() && latest.appId == savedAppId) {
                val nowSec = System.currentTimeMillis() / 1000L
                for (oid in followers) {
                    if (latest.parents.none { it.openId == oid }) {
                        val label = when (latest.parents.size) {
                            0 -> "爸爸"
                            1 -> "妈妈"
                            else -> "家长${latest.parents.size + 1}"
                        }
                        latest = latest.upsertParent(oid, label, nowSec)
                        added += 1
                    }
                }
                if (added > 0 || latest.parents.isNotEmpty()) {
                    latest = latest.copy(enabled = true)
                    PolicyStore.get(appCtx).saveWeChatPushConfig(latest)
                }
            }
            val finalCfg = latest
            if (finalCfg.parents.isNotEmpty()) {
                val names = finalCfg.parents.joinToString("、") { it.name }
                WeChatOfficialPushClient.sendOfficialTestMessageAsync(appCtx, finalCfg) { pushRes ->
                    uiHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        btnResendTest.visibility = View.VISIBLE
                        tvSuccessDetail.text = if (pushRes.isSuccess) {
                            "已自动绑定家长：$names\n已向手机微信发送一条测试卡片，请确认收到后点击下方「完成了，返回」。"
                        } else {
                            "已自动绑定家长：$names\n测试卡片发送失败（${pushRes.exceptionOrNull()?.message}），可点下方重试。"
                        }
                    }
                }
            } else {
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    btnResendTest.visibility = View.GONE
                    tvSuccessDetail.text = "测试号凭据与模板已保存！\n当前暂未检测到已关注家长，请点下方返回后点击「微信扫码绑定家长」完成关注。"
                }
            }
        }.apply { isDaemon = true; start() }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(pollRunnable)
        runCatching {
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SAVED = "extra_saved"
        private const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    }
}
