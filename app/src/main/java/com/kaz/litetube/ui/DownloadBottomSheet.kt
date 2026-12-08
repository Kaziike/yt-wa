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
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.lang.ref.WeakReference
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Future

object DownloadBottomSheet {

    private var activeDialogRef: WeakReference<BottomSheetDialog>? = null

    fun show(
        activity: AppCompatActivity,
        videoId: String,
        initialTitle: String,
        initialChannel: String,
        onSelectDownload: (title: String, option: DownloadOption) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (videoId.isBlank()) return

        // Prevent duplicate stacked bottom sheets on rapid taps
        activeDialogRef?.get()?.let { existing ->
            if (existing.isShowing) {
                try { existing.dismiss() } catch (_: Exception) {}
            }
        }

        val activityRef = WeakReference(activity)
        val dialog = BottomSheetDialog(activity)
        activeDialogRef = WeakReference(dialog)

        val binding = DialogDownloadBinding.inflate(activity.layoutInflater)
        dialog.setContentView(binding.root)

        binding.tvDownloadVideoTitle.text = initialTitle.ifBlank { videoId }
        binding.tvDownloadVideoMeta.text = initialChannel
        binding.tvDownloadVideoMeta.visibility = if (initialChannel.isBlank()) View.GONE else View.VISIBLE

        var loadGeneration = 0
        var activeFuture: Future<*>? = null

        fun cancelActiveExtraction() {
            activeFuture?.cancel(true)
            activeFuture = null
        }

        fun renderInfo(hostActivity: AppCompatActivity, info: ExtractedVideoInfo) {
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
                    addOptionRow(hostActivity, binding.containerVideoOptions, info.title, opt) { selectedTitle, selectedOpt ->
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
                    addOptionRow(hostActivity, binding.containerAudioOptions, info.title, opt) { selectedTitle, selectedOpt ->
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
            cancelActiveExtraction()
            val currentGen = ++loadGeneration
            binding.layoutDownloadLoading.visibility = View.VISIBLE
            binding.layoutDownloadError.visibility = View.GONE
            binding.layoutDownloadOptions.visibility = View.GONE

            activeFuture = VideoStreamExtractor.extractAsync(
                videoId = videoId,
                fallbackTitle = initialTitle,
                fallbackChannel = initialChannel
            ) { result ->
                val host = activityRef.get() ?: return@extractAsync
                if (host.isFinishing || host.isDestroyed) return@extractAsync
                host.runOnUiThread {
                    if (!dialog.isShowing || host.isFinishing || host.isDestroyed) return@runOnUiThread
                    if (currentGen != loadGeneration) return@runOnUiThread

                    result.onSuccess { info ->
                        renderInfo(host, info)
                    }.onFailure { err ->
                        val msg = resolveErrorMessage(host, err)
                        binding.tvDownloadError.text = msg
                        binding.layoutDownloadLoading.visibility = View.GONE
                        binding.layoutDownloadOptions.visibility = View.GONE
                        binding.layoutDownloadError.visibility = View.VISIBLE
                    }
                }
            }
        }

        dialog.setOnDismissListener {
            loadGeneration++
            cancelActiveExtraction()
            if (activeDialogRef?.get() === dialog) {
                activeDialogRef = null
            }
        }

        binding.btnDownloadRetry.setOnClickListener { loadStreams() }
        binding.btnCloseDownload.setOnClickListener { dialog.dismiss() }

        dialog.show()
        loadStreams()
    }

    private fun resolveErrorMessage(activity: AppCompatActivity, err: Throwable): String {
        return when {
            err is VideoStreamExtractor.LiveStreamNotSupportedException ->
                activity.getString(R.string.download_error_live)
            err is VideoStreamExtractor.NoDownloadableStreamsException ->
                activity.getString(R.string.download_error_no_streams)
            err is ReCaptchaException || err.cause is ReCaptchaException ->
                activity.getString(R.string.download_error_rate_limited)
            err is UnknownHostException || err is SocketTimeoutException || err is ConnectException ||
                err.cause is UnknownHostException || err.cause is SocketTimeoutException || err.cause is ConnectException ->
                activity.getString(R.string.download_error_network)
            else ->
                activity.getString(R.string.download_error_generic)
        }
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
