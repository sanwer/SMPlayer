package com.sanwer.smplayer

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sanwer.smplayer.databinding.ActivitySettingsBinding

/** 设置页：播放偏好、权限状态、存储清理与主题，改动即时生效并持久化。 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    /** 音频权限是否已在本页申请过；用于区分"还没问过"与"已被永久拒绝"。 */
    private var audioPermissionRequested = false

    private val audioPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            audioPermissionRequested = true
            updatePermissionStatus()
            if (granted) Toast.makeText(this, R.string.permission_already_granted, Toast.LENGTH_SHORT).show()
        }

    /** 媒体目录授权：歌词、重命名与写标签都经它访问共享目录里的文件。 */
    private val mediaDirPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@registerForActivityResult
            if (MediaDirAccess.saveGrant(this, uri)) {
                Toast.makeText(this, R.string.media_dir_granted, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, R.string.media_dir_grant_failed, Toast.LENGTH_LONG).show()
            }
            updatePermissionStatus()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 强调色是主题叠加，必须在解析布局前应用
        theme.applyStyle(AppSettings.accentMode(this).overlayRes, true)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.settingsToolbar.setNavigationOnClickListener { finish() }

        binding.autoPlaySwitch.isChecked = AppSettings.autoPlay(this)
        binding.autoPlaySwitch.setOnCheckedChangeListener { _, checked ->
            AppSettings.setAutoPlay(this, checked)
        }
        binding.autoPlayRow.setOnClickListener { binding.autoPlaySwitch.toggle() }

        binding.rememberPositionSwitch.isChecked = AppSettings.rememberPosition(this)
        binding.rememberPositionSwitch.setOnCheckedChangeListener { _, checked ->
            AppSettings.setRememberPosition(this, checked)
        }
        binding.rememberPositionRow.setOnClickListener {
            binding.rememberPositionSwitch.toggle()
        }

        binding.startupModeRow.setOnClickListener { showStartupModeDialog() }
        updateStartupModeValue()

        binding.autoSkipSwitch.isChecked = AppSettings.autoSkipErrors(this)
        binding.autoSkipSwitch.setOnCheckedChangeListener { _, checked ->
            AppSettings.setAutoSkipErrors(this, checked)
        }
        binding.autoSkipRow.setOnClickListener { binding.autoSkipSwitch.toggle() }

        binding.pauseNoisySwitch.isChecked = AppSettings.pauseOnNoisy(this)
        binding.pauseNoisySwitch.setOnCheckedChangeListener { _, checked ->
            AppSettings.setPauseOnNoisy(this, checked)
        }
        binding.pauseNoisyRow.setOnClickListener { binding.pauseNoisySwitch.toggle() }

        binding.resumeFocusSwitch.isChecked = AppSettings.resumeOnFocusGain(this)
        binding.resumeFocusSwitch.setOnCheckedChangeListener { _, checked ->
            AppSettings.setResumeOnFocusGain(this, checked)
        }
        binding.resumeFocusRow.setOnClickListener { binding.resumeFocusSwitch.toggle() }

        binding.sleepActionRow.setOnClickListener { showSleepActionDialog() }
        updateSleepActionValue()

        binding.themeRow.setOnClickListener { showThemeDialog() }
        updateThemeValue()

        binding.accentRow.setOnClickListener { showAccentDialog() }
        updateAccentValue()

        binding.lyricPaletteRow.setOnClickListener { showLyricPaletteDialog() }
        updateLyricPaletteValue()

        binding.lyricEnabledSwitch.isChecked = AppSettings.lyricsEnabled(this)
        binding.lyricEnabledSwitch.setOnCheckedChangeListener { _, checked ->
            AppSettings.setLyricsEnabled(this, checked)
        }
        binding.lyricEnabledRow.setOnClickListener { binding.lyricEnabledSwitch.toggle() }

        setupLyricNotificationRow()

        binding.lyricSizeRow.setOnClickListener { showLyricSizeDialog() }
        updateLyricSizeValue()

        binding.lyricOffsetRow.setOnClickListener { showLyricOffsetDialog() }
        updateLyricOffsetValue()

        binding.lyricKaraokeSwitch.isChecked = AppSettings.lyricKaraoke(this)
        binding.lyricKaraokeSwitch.setOnCheckedChangeListener { _, checked ->
            AppSettings.setLyricKaraoke(this, checked)
        }
        binding.lyricKaraokeRow.setOnClickListener { binding.lyricKaraokeSwitch.toggle() }

        binding.lyricEmbeddedSwitch.isChecked = AppSettings.lyricEmbedded(this)
        binding.lyricEmbeddedSwitch.setOnCheckedChangeListener { _, checked ->
            AppSettings.setLyricEmbedded(this, checked)
        }
        binding.lyricEmbeddedRow.setOnClickListener { binding.lyricEmbeddedSwitch.toggle() }

        binding.minDurationRow.setOnClickListener { showMinDurationDialog() }
        updateMinDurationValue()

        binding.playbackLogSwitch.isChecked = AppSettings.playbackLog(this)
        binding.playbackLogSwitch.setOnCheckedChangeListener { _, checked ->
            AppSettings.setPlaybackLog(this, checked)
        }
        binding.playbackLogRow.setOnClickListener { binding.playbackLogSwitch.toggle() }

        // 权限中心：三项各自展示当前状态，点击去对应的系统页面
        binding.permissionAudioRow.setOnClickListener { onAudioPermissionClick() }
        binding.permissionAllFilesRow.setOnClickListener { onMediaDirClick() }
        binding.permissionNotificationRow.setOnClickListener { openNotificationSettings() }
        updatePermissionStatus()

        // 隐私：查看完整政策文本、撤回同意
        binding.privacyPolicyRow.setOnClickListener {
            startActivity(Intent(this, PrivacyActivity::class.java))
        }
        binding.withdrawPrivacyRow.setOnClickListener { confirmWithdrawPrivacy() }
        binding.licenseRow.setOnClickListener {
            startActivity(Intent(this, LicenseActivity::class.java))
        }

        binding.clearPlaybackRow.setOnClickListener { confirmClearPlayback() }
        binding.clearArtworkCacheRow.setOnClickListener { clearArtworkCache() }
    }

    override fun onResume() {
        super.onResume()
        // 从系统权限页返回后状态可能已变化
        updatePermissionStatus()
        updateLyricNotificationState()
        updateLyricOffsetValue()
    }

    // ---------------- 权限 ----------------

    private fun updatePermissionStatus() {
        applyPermissionStatus(binding.permissionAudioStatus, hasAudioPermission())
        applyPermissionStatus(binding.permissionAllFilesStatus, hasMediaDir())
        applyPermissionStatus(binding.permissionNotificationStatus, hasNotificationPermission())
    }

    private fun applyPermissionStatus(view: TextView, granted: Boolean) {
        view.setText(
            if (granted) R.string.permission_status_granted else R.string.permission_status_denied
        )
        view.setTextColor(
            if (granted) ThemeColors.accent(this)
            else ContextCompat.getColor(this, R.color.song_title)
        )
    }

    private fun audioPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, audioPermission()) ==
            PackageManager.PERMISSION_GRANTED

    /** 已授权只作提示；被永久拒绝时只能去应用详情页手动开启，否则重新弹系统授权框。 */
    private fun onAudioPermissionClick() {
        if (hasAudioPermission()) {
            Toast.makeText(this, R.string.permission_already_granted, Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            audioPermissionRequested &&
            !shouldShowRequestPermissionRationale(audioPermission())
        ) {
            openAppDetails()
            return
        }
        audioPermissionLauncher.launch(audioPermission())
    }

    /** 媒体目录是否已授权：Android 11 起 .lrc 读取、重命名与写标签都依赖它。 */
    private fun hasMediaDir(): Boolean = MediaDirAccess.isGranted(this)

    private fun onMediaDirClick() {
        if (hasMediaDir()) {
            Toast.makeText(this, R.string.permission_already_granted, Toast.LENGTH_SHORT).show()
            return
        }
        mediaDirPicker.launch(null)
    }

    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return NotificationManagerCompat.from(this).areNotificationsEnabled()
    }

    /** 跳到本应用的通知设置页；系统没有该页面时退回应用详情页。 */
    private fun openNotificationSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            openAppDetails()
            return
        }
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        if (runCatching { startActivity(intent) }.isSuccess) return
        openAppDetails()
    }

    private fun openAppDetails() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", packageName, null))
        runCatching { startActivity(intent) }
    }

    // ---------------- 通知栏歌词 ----------------

    /**
     * 媒体卡片由播放通知承载：通知不可用时开关置灰并写明原因，
     * 否则用户打开了也看不到任何效果。
     */
    private fun setupLyricNotificationRow() {
        updateLyricNotificationState()
        binding.lyricNotificationRow.setOnClickListener {
            if (!hasNotificationPermission()) {
                Toast.makeText(
                    this,
                    R.string.settings_lyric_notification_unavailable,
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            binding.lyricNotificationSwitch.toggle()
        }
    }

    private fun updateLyricNotificationState() {
        val available = hasNotificationPermission()
        // 置灰时同步取消勾选，但不写回偏好：权限恢复后仍按用户原来的选择生效
        binding.lyricNotificationSwitch.setOnCheckedChangeListener(null)
        binding.lyricNotificationSwitch.isChecked =
            available && AppSettings.lyricNotification(this)
        binding.lyricNotificationSwitch.isEnabled = available
        binding.lyricNotificationRow.isEnabled = available
        binding.lyricNotificationSwitch.setOnCheckedChangeListener { _, checked ->
            AppSettings.setLyricNotification(this, checked)
        }
        binding.lyricNotificationDesc.setText(
            if (available) {
                R.string.settings_lyric_notification_desc
            } else {
                R.string.settings_lyric_notification_unavailable
            }
        )
    }

    // ---------------- 隐私 ----------------

    /** 撤回同意后，主界面在下次回到前台时重建为未同意状态，不再扫描与恢复播放。 */
    private fun confirmWithdrawPrivacy() {
        if (!AppSettings.privacyAccepted(this)) {
            Toast.makeText(this, R.string.settings_privacy_not_accepted, Toast.LENGTH_SHORT).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_privacy_withdraw)
            .setMessage(R.string.settings_privacy_withdraw_confirm)
            .setPositiveButton(R.string.settings_privacy_withdraw_value) { _, _ ->
                AppSettings.clearPrivacyAccepted(this)
                Toast.makeText(
                    this,
                    R.string.settings_privacy_withdraw_done,
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton(R.string.rename_cancel, null)
            .show()
    }

    // ---------------- 存储 ----------------

    /** 清除上次播放：停止当前播放并丢弃队列快照与进度，交给播放服务统一清理。 */
    private fun confirmClearPlayback() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_clear_playback)
            .setMessage(R.string.settings_clear_playback_confirm)
            .setPositiveButton(R.string.settings_clear_action) { _, _ ->
                val intent = Intent(this, PlaybackService::class.java)
                    .setAction(PlaybackService.ACTION_CLEAR_STATE)
                runCatching { startService(intent) }
                Toast.makeText(this, R.string.settings_clear_playback_done, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.rename_cancel, null)
            .show()
    }

    private fun clearArtworkCache() {
        SongAdapter.clearArtworkCache()
        Toast.makeText(this, R.string.settings_clear_artwork_cache_done, Toast.LENGTH_SHORT).show()
    }

    // ---------------- 播放行为 ----------------

    /** 启动播放模式：沿用上次，或每次启动固定为列表循环 / 单曲循环 / 随机。 */
    private fun showStartupModeDialog() {
        val modes = StartupPlayMode.values()
        val labels = modes.map { getString(it.labelRes) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_startup_mode)
            .setSingleChoiceItems(
                labels,
                modes.indexOf(AppSettings.startupPlayMode(this))
            ) { dialog, which ->
                dialog.dismiss()
                AppSettings.setStartupPlayMode(this, modes[which])
                updateStartupModeValue()
            }
            .setNegativeButton(R.string.rename_cancel, null)
            .show()
    }

    private fun updateStartupModeValue() {
        binding.startupModeValue.setText(AppSettings.startupPlayMode(this).labelRes)
    }

    /** 睡眠到点行为：只暂停播放，或暂停并退出界面。 */
    private fun showSleepActionDialog() {
        val actions = SleepAction.values()
        val labels = actions.map { getString(it.labelRes) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_sleep_action)
            .setSingleChoiceItems(labels, actions.indexOf(AppSettings.sleepAction(this))) { dialog, which ->
                dialog.dismiss()
                AppSettings.setSleepAction(this, actions[which])
                updateSleepActionValue()
            }
            .setNegativeButton(R.string.rename_cancel, null)
            .show()
    }

    private fun updateSleepActionValue() {
        binding.sleepActionValue.setText(AppSettings.sleepAction(this).labelRes)
    }

    /** 最小时长：过滤铃声、录音与提示音，默认 30 秒。 */    private fun showMinDurationDialog() {
        val options = MIN_DURATION_OPTIONS
        val labels = options.map { seconds ->
            if (seconds <= 0) getString(R.string.duration_unlimited)
            else getString(R.string.duration_seconds, seconds)
        }.toTypedArray()
        val current = AppSettings.minDurationSeconds(this)
        val checked = options.indexOf(current).let {
            if (it < 0) options.indexOf(AppSettings.DEFAULT_MIN_DURATION_SECONDS) else it
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_min_duration)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                AppSettings.setMinDurationSeconds(this, options[which])
                updateMinDurationValue()
            }
            .setNegativeButton(R.string.rename_cancel, null)
            .show()
    }

    private fun updateMinDurationValue() {
        val seconds = AppSettings.minDurationSeconds(this)
        binding.minDurationValue.text = if (seconds <= 0) {
            getString(R.string.duration_unlimited)
        } else {
            getString(R.string.duration_seconds, seconds)
        }
    }

    /** 主题三选：跟随系统 / 浅色 / 深色，选中后立即生效并持久化。 */
    private fun showThemeDialog() {
        val modes = ThemeMode.values()
        val labels = modes.map { getString(it.labelRes) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_theme)
            .setSingleChoiceItems(labels, modes.indexOf(AppSettings.themeMode(this))) { dialog, which ->
                dialog.dismiss()
                val mode = modes[which]
                if (mode == AppSettings.themeMode(this)) return@setSingleChoiceItems
                AppSettings.setThemeMode(this, mode)
                updateThemeValue()
                // 立即生效：夜间模式切换会让界面自动重建
                AppCompatDelegate.setDefaultNightMode(mode.nightMode)
            }
            .setNegativeButton(R.string.rename_cancel, null)
            .show()
    }

    private fun updateThemeValue() {
        binding.themeValue.setText(AppSettings.themeMode(this).labelRes)
    }

    // ---------------- 外观：强调色与歌词配色 ----------------

    /** 强调色切换会重建本页，让状态栏、开关与按钮立即换色。 */
    private fun showAccentDialog() {
        val modes = AccentMode.values()
        val labels = modes.map { getString(it.labelRes) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_accent)
            .setSingleChoiceItems(labels, modes.indexOf(AppSettings.accentMode(this))) { dialog, which ->
                dialog.dismiss()
                val mode = modes[which]
                if (mode == AppSettings.accentMode(this)) return@setSingleChoiceItems
                AppSettings.setAccentMode(this, mode)
                recreate()
            }
            .setNegativeButton(R.string.rename_cancel, null)
            .show()
    }

    private fun updateAccentValue() {
        binding.accentValue.setText(AppSettings.accentMode(this).labelRes)
    }

    private fun showLyricPaletteDialog() {
        val palettes = LyricPalette.values()
        val labels = palettes.map { getString(it.labelRes) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_lyric_palette)
            .setSingleChoiceItems(
                labels,
                palettes.indexOf(AppSettings.lyricPalette(this))
            ) { dialog, which ->
                dialog.dismiss()
                AppSettings.setLyricPalette(this, palettes[which])
                updateLyricPaletteValue()
            }
            .setNegativeButton(R.string.rename_cancel, null)
            .show()
    }

    private fun updateLyricPaletteValue() {
        binding.lyricPaletteValue.setText(AppSettings.lyricPalette(this).labelRes)
    }

    // ---------------- 歌词 ----------------

    private fun showLyricSizeDialog() {
        val current = AppSettings.lyricTextSizeSp(this)
        val checked = LYRIC_SIZE_OPTIONS.indexOfFirst { it == current }
            .let { if (it < 0) 1 else it }
        val labels = LYRIC_SIZE_LABELS.map { getString(it) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_lyric_size)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                AppSettings.setLyricTextSizeSp(this, LYRIC_SIZE_OPTIONS[which])
                updateLyricSizeValue()
            }
            .setNegativeButton(R.string.rename_cancel, null)
            .show()
    }

    private fun updateLyricSizeValue() {
        val current = AppSettings.lyricTextSizeSp(this)
        val index = LYRIC_SIZE_OPTIONS.indexOfFirst { it == current }
            .let { if (it < 0) 1 else it }
        binding.lyricSizeValue.setText(LYRIC_SIZE_LABELS[index])
    }

    /** 偏移单选：0.25 秒一档，正值为歌词提前；下方一句话说明上次调整写到了哪里。 */
    private fun showLyricOffsetDialog() {
        val current = AppSettings.lyricOffsetMs(this)
        val checked = LYRIC_OFFSET_OPTIONS.indexOf(current)
            .let { if (it < 0) LYRIC_OFFSET_OPTIONS.indexOf(0L) else it }
        val labels = LYRIC_OFFSET_OPTIONS.map { lyricOffsetLabel(this, it) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_lyric_offset)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                AppSettings.setLyricOffsetMs(this, LYRIC_OFFSET_OPTIONS[which])
                updateLyricOffsetValue()
            }
            .setNegativeButton(R.string.rename_cancel, null)
            .show()
    }

    private fun updateLyricOffsetValue() {
        binding.lyricOffsetValue.text = lyricOffsetLabel(this, AppSettings.lyricOffsetMs(this))
        val note = AppSettings.lyricOffsetNote(this)
        binding.lyricOffsetNote.visibility = if (note == null) View.GONE else View.VISIBLE
        when (note) {
            LyricOffsetNote.FILE ->
                binding.lyricOffsetNote.setText(R.string.settings_lyric_offset_note_file)

            LyricOffsetNote.LOCAL ->
                binding.lyricOffsetNote.setText(R.string.settings_lyric_offset_note_local)

            LyricOffsetNote.RESET ->
                binding.lyricOffsetNote.setText(R.string.settings_lyric_offset_note_reset)

            null -> Unit
        }
    }

    private companion object {
        /** 可选的最小时长（秒），0 表示不限制。 */
        val MIN_DURATION_OPTIONS = listOf(0, 15, 30, 45, 60)

        /** 歌词字号档位（sp）与对应名称。 */
        val LYRIC_SIZE_OPTIONS = listOf(14f, 18f, 21f, 24f)
        val LYRIC_SIZE_LABELS = listOf(
            R.string.lyric_size_small,
            R.string.lyric_size_normal,
            R.string.lyric_size_large,
            R.string.lyric_size_xlarge
        )

        /** 歌词全局偏移档位（毫秒），正值表示歌词提前。 */
        val LYRIC_OFFSET_OPTIONS = listOf(-1000L, -750L, -500L, -250L, 0L, 250L, 500L, 750L, 1000L)
    }
}
