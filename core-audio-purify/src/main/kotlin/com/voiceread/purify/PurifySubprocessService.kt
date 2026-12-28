package com.voiceread.purify

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.ResultReceiver
import com.voiceread.book.tr
import java.io.File
import java.util.concurrent.Executors

/**
 * 独立短暂子进程（android:process=":purify"）：
 * 仅在新建/刻录声线时拉起，净化并提取完 .vrvoice 后立即调用 Process.killProcess() 销毁进程，
 * 确保主进程与系统 0 MB ONNX Runtime 内存残留！
 */
class PurifySubprocessService : Service() {
    companion object {
        const val EXTRA_INPUT_FILE = "input_file"
        const val EXTRA_OUTPUT_DIR = "output_dir"
        const val EXTRA_GTCRN_PATH = "gtcrn_path"
        const val EXTRA_VAD_PATH = "vad_path"
        const val EXTRA_SV_MODEL_PATH = "sv_model_path"
        const val EXTRA_SV_TOKENS_PATH = "sv_tokens_path"
        const val EXTRA_RECEIVER = "receiver"

        const val RESULT_OK = 1
        const val RESULT_ERROR = -1

        const val KEY_CLEAN_WAV = "clean_wav"
        const val KEY_RAW_WAV = "raw_wav"
        const val KEY_REF_TEXT = "ref_text"
        const val KEY_GENDER = "gender"
        const val KEY_F0_HZ = "f0_hz"
        const val KEY_DURATION_SEC = "duration_sec"
        const val KEY_ELAPSED_MS = "elapsed_ms"
        const val KEY_ERROR_MSG = "error_msg"
    }

    private val executor = Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopAndKillProcess()
            return START_NOT_STICKY
        }
        val inputPath = intent.getStringExtra(EXTRA_INPUT_FILE)
        val outDirPath = intent.getStringExtra(EXTRA_OUTPUT_DIR)
        @Suppress("DEPRECATION")
        val receiver = intent.getParcelableExtra<ResultReceiver>(EXTRA_RECEIVER)

        if (inputPath.isNullOrBlank() || outDirPath.isNullOrBlank()) {
            receiver?.send(RESULT_ERROR, Bundle().apply { putString(KEY_ERROR_MSG, tr("缺少输入/输出路径", "Missing input/output path")) })
            stopAndKillProcess()
            return START_NOT_STICKY
        }

        val paths = PurifyPaths(
            gtcrnModelPath = intent.getStringExtra(EXTRA_GTCRN_PATH),
            sileroVadModelPath = intent.getStringExtra(EXTRA_VAD_PATH),
            senseVoiceModelPath = intent.getStringExtra(EXTRA_SV_MODEL_PATH),
            senseVoiceTokensPath = intent.getStringExtra(EXTRA_SV_TOKENS_PATH)
        )

        executor.execute {
            try {
                val res = PurifyPipeline.process(File(inputPath), File(outDirPath), paths)
                val data = Bundle().apply {
                    putString(KEY_CLEAN_WAV, res.cleanRefWav24kPath)
                    putString(KEY_RAW_WAV, res.rawPreviewWav24kPath)
                    putString(KEY_REF_TEXT, res.refText)
                    putString(KEY_GENDER, res.detectedGender.code)
                    putFloat(KEY_F0_HZ, res.f0MedianHz)
                    putFloat(KEY_DURATION_SEC, res.durationSec)
                    putLong(KEY_ELAPSED_MS, res.elapsedMs)
                }
                receiver?.send(RESULT_OK, data)
            } catch (t: Throwable) {
                receiver?.send(RESULT_ERROR, Bundle().apply {
                    putString(KEY_ERROR_MSG, t.message ?: t.javaClass.simpleName)
                })
            } finally {
                stopAndKillProcess()
            }
        }
        return START_NOT_STICKY
    }

    private fun stopAndKillProcess() {
        stopSelf()
        // 延迟 150ms 确保 Binder ResultReceiver 事务投递完毕后彻底杀死子进程，操作系统 100% 回收全部内存
        Thread {
            runCatching { Thread.sleep(150) }
            Process.killProcess(Process.myPid())
        }.start()
    }
}
