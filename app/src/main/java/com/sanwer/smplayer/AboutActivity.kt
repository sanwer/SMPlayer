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

/** 关于页：版本、技术信息、开源许可与版权；作者名可跳转作者主页。 */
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

        // 版权行里的作者名做成可点链接：下划线 + 主题色给点击反馈，点按走系统浏览器
        linkAuthorName(binding.copyrightText)
        // 链接文字较小，整行都可点，保证触控区不小于 48dp
        binding.copyrightText.setOnClickListener { openUrl(AUTHOR_URL) }

        linkify(binding.libvlcLicense, LIBVLC_URL)
        linkify(binding.uiLicense, ANDROIDX_URL)
    }

    /** 把版权行里的作者名变成可点链接，跳转作者主页。 */
    private fun linkAuthorName(view: TextView) {
        val name = getString(R.string.about_value_author)
        val start = view.text.lastIndexOf(name)
        if (start < 0) return
        val text = SpannableString(view.text)
        text.setSpan(
            object : ClickableSpan() {
                override fun onClick(widget: View) = openUrl(AUTHOR_URL)

                override fun updateDrawState(ds: TextPaint) {
                    ds.color = ThemeColors.accent(this@AboutActivity)
                    ds.isUnderlineText = true
                }
            },
            start,
            start + name.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        view.movementMethod = LinkMovementMethod.getInstance()
        view.text = text
    }

    /** 把说明文字里的地址变成可点链接；文案里没有地址时保持纯文本。 */
    private fun linkify(view: TextView, url: String) {
        val start = view.text.indexOf(url)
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
            start + url.length,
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
        const val AUTHOR_URL = "https://sanwer.com"
        const val LIBVLC_URL = "https://www.videolan.org"
        const val ANDROIDX_URL = "https://developer.android.com/jetpack"
    }
}
