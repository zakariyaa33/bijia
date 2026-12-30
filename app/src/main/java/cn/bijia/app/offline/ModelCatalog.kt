package cn.bijia.app.offline

internal data class ModelFile(val name: String, val url: String, val size: Long, val sha256: String)

internal data class ModelPack(
    val id: String,
    val title: String,
    val weights: ModelFile,
    val vision: ModelFile
) {
    val bytes: Long get() = weights.size + vision.size
}

// Keep the language model and projector pinned to the same upstream revision.
// The two MiniCPM projectors have identical filenames but different contents.
private const val MINICPM_1B =
    "https://huggingface.co/openbmb/MiniCPM-V-4.7-1B-gguf/resolve/e81247fa2eac0d99e43aeac55da199221959af15"
private const val QWEN_4B =
    "https://huggingface.co/Qwen/Qwen3-VL-4B-Instruct-GGUF/resolve/1cd86afb9a95c410a6038ab3b40d8b578c892266"
private const val MINICPM_35B =
    "https://huggingface.co/openbmb/MiniCPM-V-4.7-35B-A3B-gguf/resolve/adc779c0f3c4936016d7124395ccf260ec696567"

private fun gguf(base: String, name: String, size: Long, sha256: String) =
    ModelFile(name, "$base/$name", size, sha256)

internal val modelPacks = listOf(
    ModelPack(
        id = "minicpm-v-4.7-1b",
        title = "MiniCPM-V 4.7 1B",
        weights = gguf(MINICPM_1B, "MiniCPM-V-4_7-1B-Q4_K_M.gguf", 672_003_680L,
            "f18f594747e5317ab490cff9c06339c9cfb89acbe2f02ebc48a4e167bc23576d"),
        vision = gguf(MINICPM_1B, "mmproj-model-f16.gguf", 1_110_117_984L,
            "fb9cc047a3cdad5317fd8433a4aeda2d22f00f02ca4bd93b34ad84165b25a900")
    ),
    ModelPack(
        id = "qwen3-vl-4b-instruct",
        title = "Qwen3-VL 4B Instruct",
        weights = gguf(QWEN_4B, "Qwen3VL-4B-Instruct-Q4_K_M.gguf", 2_497_281_664L,
            "66358cb18bb6b3b1b6675aa412c7a88ef01d228f481184d13668e5201c730a0a"),
        vision = gguf(QWEN_4B, "mmproj-Qwen3VL-4B-Instruct-F16.gguf", 836_180_256L,
            "256f3a43bd4205ffef48d6b92715e1e70b5b0e9aef06522584967513a9985331")
    ),
    ModelPack(
        id = "minicpm-v-4.7-35b-a3b",
        title = "MiniCPM-V 4.7 35B-A3B",
        weights = gguf(MINICPM_35B, "MiniCPM-V-4_7-35B-A3B-Q4_K_M.gguf", 21_166_255_008L,
            "9ecf91e814d7e9adc64325b1b65f8628a9b1bb8da4f61a92869ca7489bfd888e"),
        vision = gguf(MINICPM_35B, "mmproj-model-f16.gguf", 1_119_575_840L,
            "bff3b688e14c300eca273092c37c50a0ddfcc2054e079af1a0480edeed5d20f1")
    )
)
