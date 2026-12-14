package com.sanwer.smplayer

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.sanwer.smplayer.databinding.ActivityAboutBinding

/** 关于页：版本、技术信息、开源许可与版权；项目地址可跳转 GitHub。 */
class AboutActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 与其它页面一致：先叠加已保存的强调色，再解析布局
        theme.applyStyle(AppSettings.accentMode(this).overlayRes, true)
        val binding = ActivityAboutBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.aboutToolbar.setNavigationOnClickListener { finish() }
        val versionName = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        binding.versionText.text = getString(R.string.about_version, versionName)

        linkify(binding.projectLink, getString(R.string.about_value_project), PROJECT_URL)
    }

    /**
     * 把说明文字里的 [textToLink] 变成可点链接，点按打开 [url]。
     * 显示文字不一定带协议前缀，因此匹配串与跳转地址分开传入；文案里没有匹配串时保持纯文本。
     */
    private fun linkify(view: TextView, textToLink: String, url: String) {
        val start = view.text.indexOf(textToLink)
        if (start < 0) return
        val text = SpannableString(view.text)
        text.setSpan(
            object : ClickableSpan() {
                override fun onClick(widget: View) = openUrl(url)

                override fun updateDrawState(ds: TextPaint) {
                    ds.color = ThemeColors.accent(this@AboutActivity)
                    ds.isUnderlineText = true
                }
            },
            start,
            start + textToLink.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        view.movementMethod = LinkMovementMethod.getInstance()
        view.text = text
    }

    /** 打开外部链接；设备没有可用浏览器时只提示，不崩溃。 */
    private fun openUrl(url: String) {
        val opened = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.isSuccess
        if (!opened) {
            Toast.makeText(this, R.string.about_link_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private companion object {
        const val PROJECT_URL = "https://github.com/sanwer/SMPlayer"
    }
}
