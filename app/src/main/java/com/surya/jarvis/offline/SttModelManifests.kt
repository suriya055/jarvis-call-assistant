package com.surya.jarvis.offline

/**
 * Pinned SHA-256 manifests for Stage 2/3 offline STT models stored in app-private filesDir/stt_models/.
 */
object SttModelManifests {

    val SHERPA_ZIPFORMER_EN_20M_INT8: Map<String, String> = mapOf(
        "decoder-epoch-99-avg-1.int8.onnx" to "21e2a2acd961b3ac72f55be2f10f1a285e1b0b0ba010d7c0b6eab141411b163c",
        "encoder-epoch-99-avg-1.int8.onnx" to "3810755ce7c3ab26b42a8bcf39d191308fa27fb0f53358823ba46141d03b7eb3",
        "joiner-epoch-99-avg-1.int8.onnx" to "e085d73b593cf9b0707f370dbd656d58327d3fe36d80d849202ef81df02cb01e",
        "tokens.txt" to "49e3c2646595fd907228b3c6787069658f67b17377c60aeb8619c4551b2316fb"
    )
}
