package com.kaz.litetube.ui

import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.kaz.litetube.R
import com.kaz.litetube.databinding.DialogDownloadBinding
import com.kaz.litetube.databinding.ItemDownloadOptionBinding
import com.kaz.litetube.download.DownloadFormatUtils
import com.kaz.litetube.download.DownloadMediaKind
import com.kaz.litetube.download.DownloadOption
import com.kaz.litetube.download.ExtractedVideoInfo
import com.kaz.litetube.download.VideoStreamExtractor

object DownloadBottomSheet {

    fun show(
        activity: AppCompatActivity,
        videoId: String,
        initialTitle: String,
        initialChannel: String,
        onSelectDownload: (title: String, option: DownloadOption) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (videoId.isBlank()) return

        val dialog = BottomSheetDialog(activity)
        val binding = DialogDownloadBinding.inflate(activity.layoutInflater)
        dialog.setContentView(binding.root)

        binding.tvDownloadVideoTitle.text = initialTitle.ifBlank { videoId }
        binding.tvDownloadVideoMeta.text = initialChannel
        binding.tvDownloadVideoMeta.visibility = if (initialChannel.isBlank()) View.GONE else View.VISIBLE

        var loadGeneration = 0

        fun renderInfo(info: ExtractedVideoInfo) {
            binding.tvDownloadVideoTitle.text = info.title
            val metaParts = buildList {
                if (info.channel.isNotBlank()) add(info.channel)
                DownloadFormatUtils.formatDuration(info.durationSec)
                    .takeIf { it.isNotEmpty() }
                    ?.let { add(it) }
            }
            if (metaParts.isNotEmpty()) {
                binding.tvDownloadVideoMeta.text = metaParts.joinToString(" • ")
                binding.tvDownloadVideoMeta.visibility = View.VISIBLE
            } else {
                binding.tvDownloadVideoMeta.visibility = View.GONE
            }

            val videoOptions = info.options.filter { it.kind != DownloadMediaKind.AUDIO_ONLY }
            val audioOptions = info.options.filter { it.kind == DownloadMediaKind.AUDIO_ONLY }

            binding.containerVideoOptions.removeAllViews()
            binding.containerAudioOptions.removeAllViews()

            if (videoOptions.isNotEmpty()) {
                binding.tvVideoSectionHeader.visibility = View.VISIBLE
                binding.containerVideoOptions.visibility = View.VISIBLE
                for (opt in videoOptions) {
                    addOptionRow(activity, binding.containerVideoOptions, info.title, opt) { selectedTitle, selectedOpt ->
                        dialog.dismiss()
                        onSelectDownload(selectedTitle, selectedOpt)
                    }
                }
            } else {
                binding.tvVideoSectionHeader.visibility = View.GONE
                binding.containerVideoOptions.visibility = View.GONE
            }

            if (audioOptions.isNotEmpty()) {
                binding.tvAudioSectionHeader.visibility = View.VISIBLE
                binding.containerAudioOptions.visibility = View.VISIBLE
                for (opt in audioOptions) {
                    addOptionRow(activity, binding.containerAudioOptions, info.title, opt) { selectedTitle, selectedOpt ->
                        dialog.dismiss()
                        onSelectDownload(selectedTitle, selectedOpt)
                    }
                }
            } else {
                binding.tvAudioSectionHeader.visibility = View.GONE
                binding.containerAudioOptions.visibility = View.GONE
            }

            binding.layoutDownloadLoading.visibility = View.GONE
            binding.layoutDownloadError.visibility = View.GONE
            binding.layoutDownloadOptions.visibility = View.VISIBLE
        }

        fun loadStreams() {
            val currentGen = ++loadGeneration
            binding.layoutDownloadLoading.visibility = View.VISIBLE
            binding.layoutDownloadError.visibility = View.GONE
            binding.layoutDownloadOptions.visibility = View.GONE

            VideoStreamExtractor.extractAsync(
                videoId = videoId,
                fallbackTitle = initialTitle,
                fallbackChannel = initialChannel
            ) { result ->
                activity.runOnUiThread {
                    if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    if (currentGen != loadGeneration) return@runOnUiThread

                    result.onSuccess { info ->
                        renderInfo(info)
                    }.onFailure { err ->
                        val msg = when (err) {
                            is VideoStreamExtractor.LiveStreamNotSupportedException ->
                                activity.getString(R.string.download_error_live)
                            is VideoStreamExtractor.NoDownloadableStreamsException ->
                                activity.getString(R.string.download_error_no_streams)
                            else ->
                                activity.getString(R.string.download_error_generic)
                        }
                        binding.tvDownloadError.text = msg
                        binding.layoutDownloadLoading.visibility = View.GONE
                        binding.layoutDownloadOptions.visibility = View.GONE
                        binding.layoutDownloadError.visibility = View.VISIBLE
                    }
                }
            }
        }

        binding.btnDownloadRetry.setOnClickListener { loadStreams() }
        binding.btnCloseDownload.setOnClickListener { dialog.dismiss() }

        dialog.show()
        loadStreams()
    }

    private fun addOptionRow(
        activity: AppCompatActivity,
        parent: LinearLayout,
        videoTitle: String,
        option: DownloadOption,
        onClick: (String, DownloadOption) -> Unit
    ) {
        val itemBinding = ItemDownloadOptionBinding.inflate(activity.layoutInflater, parent, false)
        itemBinding.tvOptionBadge.text = option.containerLabel
        itemBinding.tvOptionTitle.text = option.qualityLabel
        itemBinding.tvOptionDetail.text = option.detailLabel
        itemBinding.root.setOnClickListener {
            onClick(videoTitle, option)
        }
        parent.addView(itemBinding.root)
    }

    fun showStartedToast(activity: AppCompatActivity, title: String, option: DownloadOption) {
        Toast.makeText(
            activity,
            activity.getString(R.string.download_started_toast, title, option.qualityLabel),
            Toast.LENGTH_SHORT
        ).show()
    }
}
