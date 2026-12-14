package com.sanwer.smplayer

import android.app.Application

/**
 * 进程入口：在创建任何界面之前先应用已保存的主题，
 * 保证冷启动时不会先闪一下系统主题再切换。
 */
class SmPlayerApp : Application() {

    override fun onCreate() {
        super.onCreate()
        AppSettings.applyTheme(this)
    }
}
