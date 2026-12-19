package info.plateaukao.einkbro.viewmodel

// Persisted provider IDs must keep their historical values.
enum class TRANSLATE_API {
    GOOGLE, LLM, OPENAI, GEMINI,
}

fun String.unescape(): String {
    return this.replace("\\\\n", "\n")
        .replace("\\n", "\n")
        .replace("\\t", "\t")
        .replace("\\\"", "\"")
        .replace("\\'", "'")
        .replace("\\\\", "\\")
        .replace("\\u003c", "<")
        .replace("\\u003e", ">")
}
