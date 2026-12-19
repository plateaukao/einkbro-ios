package info.plateaukao.einkbro.view.dialog.compose

import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.UIKitView
import info.plateaukao.einkbro.browser.Assets
import kotlinx.cinterop.readValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.delay
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import platform.CoreGraphics.CGRectZero
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration

/** Render image Markdown and Mermaid fences in the AI result dialog. */
@OptIn(ExperimentalEncodingApi::class, ExperimentalForeignApi::class)
@Composable
actual fun RichMarkdownResponse(markdown: String, modifier: Modifier) {
    val webView = remember { WKWebView(CGRectZero.readValue(), WKWebViewConfiguration()) }
    LaunchedEffect(markdown) {
        // A streamed answer can change several times per second. Coalesce
        // updates so WebKit is not reloading the document for every token.
        delay(250)
        val encoded = Base64.encode(markdown.encodeToByteArray())
        val html = """
            <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <style>
              body { margin: 10px; background: white; color: black; font: 15px -apple-system, sans-serif; overflow-wrap: anywhere; }
              img { max-width: 100%; height: auto; display: block; margin: 6px 0; }
              pre { white-space: pre-wrap; overflow-wrap: anywhere; }
              .mermaid-diagram { border: 1px solid #ddd; padding: 8px; overflow-x: auto; }
              .mermaid-diagram svg { max-width: 100%; height: auto; }
            </style><script>${Assets.get("marked.min.js")}</script>
            <script>${Assets.get("mermaid_render.js")}</script></head><body><div id="content"></div>
            <script>
              const source = new TextDecoder().decode(Uint8Array.from(atob('$encoded'), c => c.charCodeAt(0)));
              const content = document.getElementById('content');
              content.innerHTML = marked.parse(source);
              content.querySelectorAll('script,style,iframe,object,embed,form').forEach(node => node.remove());
              content.querySelectorAll('*').forEach(node => Array.from(node.attributes).forEach(attr => {
                if (attr.name.toLowerCase().startsWith('on') ||
                    ((attr.name === 'href' || attr.name === 'src') && /^\\s*javascript:/i.test(attr.value))) {
                  node.removeAttribute(attr.name);
                }
              }));
              EinkbroMermaid.renderBlocks(content);
            </script></body></html>
        """.trimIndent()
        webView.loadHTMLString(html, baseURL = null)
    }
    UIKitView(factory = { webView }, modifier = modifier.height(360.dp))
}
