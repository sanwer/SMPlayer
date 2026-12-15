package com.sanwer.smplayer

import android.os.Bundle
import androidx.annotation.RawRes
import androidx.appcompat.app.AppCompatActivity
import com.sanwer.smplayer.databinding.ActivityLicenseBinding

/** 开源许可页：第三方组件声明（含 Apache-2.0 全文）与 LGPL 2.1 全文，文本随安装包提供，可离线阅读。 */
class LicenseActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 与其它页面一致：先叠加已保存的强调色，再解析布局
        theme.applyStyle(AppSettings.accentMode(this).overlayRes, true)
        val binding = ActivityLicenseBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.licenseToolbar.setNavigationOnClickListener { finish() }
        binding.noticesText.text = readRaw(R.raw.third_party_notices)
        binding.lgplText.text = readRaw(R.raw.lgpl_2_1)
    }

    /** 许可文本全部随包提供：只读安装包内的 raw 资源，离线也能看到全文。 */
    private fun readRaw(@RawRes resId: Int): String =
        resources.openRawResource(resId).bufferedReader().use { it.readText() }
}
