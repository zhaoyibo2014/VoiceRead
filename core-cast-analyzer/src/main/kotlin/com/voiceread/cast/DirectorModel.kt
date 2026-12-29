package com.voiceread.cast

import java.io.File
import java.security.MessageDigest

/** Text-only models. IDs and paths are independent of the Qwen3-TTS voice engine. */
enum class DirectorModel(
    val id: String, val scale: String, val size: Long, val displaySize: String, val sha256: String
) {
    STANDARD("director_qwen3_17b", "1.7B", 1_107_409_472L, "1.11 GB",
        "b139949c5bd74937ad8ed8c8cf3d9ffb1e99c866c823204dc42c0d91fa181897"),
    DETAILED("director_qwen3_4b", "4B", 2_497_281_312L, "2.50 GB",
        "f6f851777709861056efcdad3af01da38b31223a3ba26e61a4f8bf3a2195813a"),
    LIGHT("director_qwen3_06b", "0.6B", 396_705_472L, "397 MB",
        "ac2d97712095a558e31573f62f466a3f9d93990898b0ec79d7c974c1780d524a");

    val fileName get() = "Qwen3-$scale-Q4_K_M.gguf"
    val repo get() = "unsloth/Qwen3-$scale-GGUF"
    val url get() = "https://huggingface.co/$repo/resolve/main/$fileName"
    fun installedAt(root: File) = File(root, "director/$fileName")
    fun verify(file: File, checkStop: () -> Unit = {}) {
        require(file.isFile && file.length() == size) { "Invalid model size" }
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val block = ByteArray(256 * 1024)
            while (true) {
                checkStop()
                val n = input.read(block)
                if (n < 0) break
                hash.update(block, 0, n)
            }
        }
        require(hash.digest().joinToString("") { "%02x".format(it) } == sha256) { "Invalid model checksum" }
    }
}
