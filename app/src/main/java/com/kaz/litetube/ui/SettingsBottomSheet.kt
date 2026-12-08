package com.kaz.litetube.ui

import android.view.View
import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.kaz.litetube.R
import com.kaz.litetube.databinding.DialogSettingsBinding
import com.kaz.litetube.network.AdBlockEngine
import com.kaz.litetube.network.WebResourceCacheManager
import com.kaz.litetube.settings.AppSettings
import java.lang.ref.WeakReference

object SettingsBottomSheet {

    private const val AMBIENT_BLUR_STEP_PX = 5

    private var activeDialogRef: WeakReference<BottomSheetDialog>? = null

    fun show(
        activity: AppCompatActivity,
        onSettingsChanged: () -> Unit,
        onClearWebViewsCache: () -> Unit,
        onReloadActiveWebView: () -> Unit,
        onDownloadCurrentVideo: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (activeDialogRef?.get()?.isShowing == true) return

        val dialog = BottomSheetDialog(activity)
        val binding = DialogSettingsBinding.inflate(activity.layoutInflater)
        dialog.setContentView(binding.root)
        activeDialogRef = WeakReference(dialog)
        dialog.setOnDismissListener {
            if (activeDialogRef?.get() === dialog) {
                activeDialogRef = null
            }
        }

        val activityRef = WeakReference(activity)
        val dialogRef = WeakReference(dialog)
        val bindingRef = WeakReference(binding)

        binding.switchAdBlock.isChecked = AppSettings.isAdBlockEnabled(activity)
        binding.switchSponsorBlock.isChecked = AppSettings.isSponsorBlockEnabled(activity)
        binding.switchReturnDislike.isChecked = AppSettings.isReturnDislikeEnabled(activity)
        binding.switchBackgroundPlay.isChecked = AppSettings.isBackgroundPlayEnabled(activity)
        binding.switchAutoPip.isChecked = AppSettings.isAutoPipEnabled(activity)
        binding.switchPreloadCache.isChecked = AppSettings.isPreloadCacheEnabled(activity)

        val defaultBlurPx = AppSettings.getDefaultAmbientBlurPx(activity)

        fun formatAmbientBlurLabel(px: Int): String = when {
            px == 0 -> activity.getString(R.string.setting_ambient_blur_off)
            px == defaultBlurPx -> activity.getString(R.string.setting_ambient_blur_default, px)
            else -> activity.getString(R.string.setting_ambient_blur_value, px)
        }

        val initialBlurPx = AppSettings.getAmbientBlurPx(activity)
        binding.seekAmbientBlur.max = AppSettings.MAX_AMBIENT_BLUR_PX / AMBIENT_BLUR_STEP_PX
        binding.seekAmbientBlur.progress = (initialBlurPx / AMBIENT_BLUR_STEP_PX).coerceIn(0, binding.seekAmbientBlur.max)
        binding.tvAmbientBlurValue.text = formatAmbientBlurLabel(initialBlurPx)

        binding.seekAmbientBlur.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val px = progress * AMBIENT_BLUR_STEP_PX
                binding.tvAmbientBlurValue.text = formatAmbientBlurLabel(px)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val px = (seekBar?.progress ?: 0) * AMBIENT_BLUR_STEP_PX
                AppSettings.setAmbientBlurPx(activity, px)
                onSettingsChanged()
            }
        })

        fun refreshCacheLabel() {
            AppSettings.computeFormattedCacheSizeAsync(activity.applicationContext) { formattedSize ->
                val act = activityRef.get() ?: return@computeFormattedCacheSizeAsync
                val dlg = dialogRef.get() ?: return@computeFormattedCacheSizeAsync
                val bnd = bindingRef.get() ?: return@computeFormattedCacheSizeAsync
                if (dlg.isShowing && !act.isFinishing && !act.isDestroyed) {
                    bnd.tvCacheSize.text = act.getString(R.string.setting_cache_size_format, formattedSize)
                }
            }
        }

        refreshCacheLabel()

        binding.switchAdBlock.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setAdBlockEnabled(activity, isChecked)
            AdBlockEngine.isEnabled = isChecked
            onSettingsChanged()
        }

        binding.switchSponsorBlock.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setSponsorBlockEnabled(activity, isChecked)
            onSettingsChanged()
        }

        binding.switchReturnDislike.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setReturnDislikeEnabled(activity, isChecked)
            onSettingsChanged()
        }

        binding.switchBackgroundPlay.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setBackgroundPlayEnabled(activity, isChecked)
            onSettingsChanged()
        }

        binding.switchAutoPip.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setAutoPipEnabled(activity, isChecked)
            onSettingsChanged()
        }

        binding.switchPreloadCache.setOnCheckedChangeListener { _, isChecked ->
            AppSettings.setPreloadCacheEnabled(activity, isChecked)
            WebResourceCacheManager.isEnabled = isChecked
            onSettingsChanged()
        }

        binding.btnClearCache.setOnClickListener {
            binding.btnClearCache.isEnabled = false
            onClearWebViewsCache()
            AppSettings.clearAppCacheAsync(activity.applicationContext) { formattedSize ->
                val act = activityRef.get() ?: return@clearAppCacheAsync
                val dlg = dialogRef.get() ?: return@clearAppCacheAsync
                val bnd = bindingRef.get() ?: return@clearAppCacheAsync
                if (dlg.isShowing && !act.isFinishing && !act.isDestroyed) {
                    bnd.tvCacheSize.text = act.getString(R.string.setting_cache_size_format, formattedSize)
                    bnd.btnClearCache.isEnabled = true
                }
            }
        }

        binding.btnReloadInSettings.setOnClickListener {
            dialog.dismiss()
            onReloadActiveWebView()
        }

        if (onDownloadCurrentVideo != null) {
            binding.btnDownloadCurrentVideo.visibility = View.VISIBLE
            binding.btnDownloadCurrentVideo.setOnClickListener {
                dialog.dismiss()
                onDownloadCurrentVideo()
            }
        } else {
            binding.btnDownloadCurrentVideo.visibility = View.GONE
        }

        binding.btnCloseSettings.setOnClickListener { dialog.dismiss() }

        dialog.show()
    }
}
