package neth.iecal.curbox.trackers

data class WebsiteObservation(
    val packageName: String,
    val domain: String,
    val urlIdentifier: String
) {
    companion object {
        fun fromUrlBar(
            packageName: String,
            text: String?,
            isFocused: Boolean,
            ignoreWhileFocused: Boolean
        ): WebsiteObservation? {
            // Chrome includes inline autocomplete in the editable address, before navigation.
            if (ignoreWhileFocused && isFocused) return null
            if (text.isNullOrBlank()) return null

            val urlText = filterOutUrlFromPlainText(text) ?: text
            return try {
                val url = if (urlText.startsWith("http://") || urlText.startsWith("https://")) {
                    urlText
                } else {
                    "https://$urlText"
                }
                val uri = java.net.URI(url)
                val domain = (uri.host ?: urlText).lowercase().removePrefix("www.")
                // Keep paths, queries, and fragments because rules can match any of them.
                val path = uri.rawPath.orEmpty().let { if (it == "/") "" else it }
                val query = uri.rawQuery?.let { "?$it" }.orEmpty()
                val fragment = uri.rawFragment?.let { "#$it" }.orEmpty()
                WebsiteObservation(packageName, domain, "$domain$path$query$fragment")
            } catch (e: Exception) {
                WebsiteObservation(packageName, urlText, urlText)
            }
        }

        private fun filterOutUrlFromPlainText(inputText: String): String? {
            val urlRegex = Regex(
                pattern = """(?:https?://|www\.)?[^\s<>\"']+""",
                option = RegexOption.IGNORE_CASE
            )
            for (match in urlRegex.findAll(inputText)) {
                val cleanUrl = match.value
                    .trimStart('(', '[', '{')
                    .trimEnd('.', ',', ')', ']', '}', '!', ';', ':')
                val uriText = if (cleanUrl.startsWith("http://", ignoreCase = true) ||
                    cleanUrl.startsWith("https://", ignoreCase = true)
                ) cleanUrl else "https://$cleanUrl"

                val uri = runCatching { java.net.URI(uriText) }.getOrNull() ?: continue
                val host = uri.host ?: continue
                if (!host.contains('.')) continue

                val normalizedHost = host.removePrefix("www.")
                val path = uri.rawPath.orEmpty().let { if (it == "/") "" else it }
                val query = uri.rawQuery?.let { "?$it" }.orEmpty()
                val fragment = uri.rawFragment?.let { "#$it" }.orEmpty()
                return "$normalizedHost$path$query$fragment"
            }
            return null
        }
    }
}
