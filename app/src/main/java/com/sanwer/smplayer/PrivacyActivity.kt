package com.sanwer.smplayer

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.sanwer.smplayer.databinding.ActivityPrivacyBinding

/** 隐私政策完整页：首启弹窗、主界面空状态与菜单都可进入；只展示本机文本。 */
class PrivacyActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 与其它页面一致：先叠加已保存的强调色，再解析布局
        theme.applyStyle(AppSettings.accentMode(this).overlayRes, true)
        val binding = ActivityPrivacyBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.privacyToolbar.setNavigationOnClickListener { finish() }
        binding.privacyVersion.text =
            getString(R.string.privacy_version, AppSettings.PRIVACY_POLICY_VERSION)
        setupContactRow(binding)
    }

    /** 联系邮箱未配置时整段隐藏，不留空行。 */
    private fun setupContactRow(binding: ActivityPrivacyBinding) {
        val email = getString(R.string.about_contact_email).trim()
        if (email.isEmpty()) return
        binding.privacyContact.text = getString(R.string.privacy_contact_email, email)
        binding.privacyContact.visibility = View.VISIBLE
    }
}
