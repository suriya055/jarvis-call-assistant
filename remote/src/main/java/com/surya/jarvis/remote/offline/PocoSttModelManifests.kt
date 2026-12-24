package com.surya.jarvis.remote.offline

object PocoSttModelManifests {

    val SHERPA_ZIPFORMER_EN_20M_INT8: Map<String, String> = mapOf(
        "decoder-epoch-99-avg-1.int8.onnx" to "21e2a2acd961b3ac72f55be2f10f1a285e1b0b0ba010d7c0b6eab141411b163c",
        "encoder-epoch-99-avg-1.int8.onnx" to "3810755ce7c3ab26b42a8bcf39d191308fa27fb0f53358823ba46141d03b7eb3",
        "joiner-epoch-99-avg-1.int8.onnx" to "e085d73b593cf9b0707f370dbd656d58327d3fe36d80d849202ef81df02cb01e",
        "tokens.txt" to "49e3c2646595fd907228b3c6787069658f67b17377c60aeb8619c4551b2316fb"
    )

    val JARVIS_WHISPER_TINY_INT8: Map<String, String> = mapOf(
        "jarvis-whisper-tiny-encoder.int8.onnx" to "5bd2bd44e6d866bb7caa6a4dd97c636355a33aa5a07a6b20d66b4329c0a76e70",
        "jarvis-whisper-tiny-decoder.int8.onnx" to "6bfe1be221ab65138b96f077a94bc4ccdc73f641535a955a6dd3b4daca6782e2",
        "jarvis-whisper-tiny-tokens.txt" to "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126"
    )

    val SHERPA_WHISPER_SMALL_INT8: Map<String, String> = mapOf(
        "small-encoder.int8.onnx" to "4cbe7b22fa9026b843b60a68640c747de05bafb1a11b57edc0e66c232d9f33a9",
        "small-decoder.int8.onnx" to "acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee",
        "small-tokens.txt" to "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126"
    )
}
