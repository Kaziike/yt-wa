package com.kaz.litetube.ui

import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.kaz.litetube.R
import com.kaz.litetube.databinding.DialogSettingsBinding
import com.kaz.litetube.network.AdBlockEngine
import com.kaz.litetube.network.WebResourceCacheManager
import com.kaz.litetube.settings.AppSettings

object SettingsBottomSheet {

    fun show(
        activity: AppCompatActivity,
        onSettingsChanged: () -> Unit,
        onClearWebViewsCache: () -> Unit,
        onReloadActiveWebView: () -> Unit,
        onDownloadCurrentVideo: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val dialog = BottomSheetDialog(activity)
        val binding = DialogSettingsBinding.inflate(activity.layoutInflater)
        dialog.setContentView(binding.root)

        binding.switchAdBlock.isChecked = AppSettings.isAdBlockEnabled(activity)
        binding.switchSponsorBlock.isChecked = AppSettings.isSponsorBlockEnabled(activity)
        binding.switchReturnDislike.isChecked = AppSettings.isReturnDislikeEnabled(activity)
        binding.switchBackgroundPlay.isChecked = AppSettings.isBackgroundPlayEnabled(activity)
        binding.switchAutoPip.isChecked = AppSettings.isAutoPipEnabled(activity)
        binding.switchPreloadCache.isChecked = AppSettings.isPreloadCacheEnabled(activity)

        fun refreshCacheLabel() {
            AppSettings.computeFormattedCacheSizeAsync(activity) { formattedSize ->
                if (dialog.isShowing) {
                    binding.tvCacheSize.text = activity.getString(R.string.setting_cache_size_format, formattedSize)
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
            AppSettings.clearAppCacheAsync(activity) { formattedSize ->
                if (dialog.isShowing) {
                    binding.tvCacheSize.text = activity.getString(R.string.setting_cache_size_format, formattedSize)
                    binding.btnClearCache.isEnabled = true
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
