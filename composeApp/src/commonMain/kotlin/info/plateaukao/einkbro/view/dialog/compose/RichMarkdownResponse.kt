package info.plateaukao.einkbro.view.dialog.compose

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

private val imageSyntax = Regex("!\\[[^]]*]\\(\\s*https?://", RegexOption.IGNORE_CASE)
private val mermaidFence = Regex("(?m)^```mermaid\\s*$", RegexOption.IGNORE_CASE)

fun hasRichMarkdown(markdown: String): Boolean =
    imageSyntax.containsMatchIn(markdown) || mermaidFence.containsMatchIn(markdown)

@Composable
expect fun RichMarkdownResponse(markdown: String, modifier: Modifier = Modifier)
