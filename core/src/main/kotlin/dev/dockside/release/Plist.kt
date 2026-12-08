package dev.dockside.release

import org.w3c.dom.Element
import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Reads XML property lists (Info.plist, PrivacyInfo.xcprivacy): dictionaries become maps, arrays
 * lists, `<true/>`/`<false/>` booleans, and everything else its text.
 */
object Plist {
    fun read(file: File): Map<String, Any?>? = runCatching { parse(file.readText()) }.getOrNull()

    fun parse(xml: String): Map<String, Any?>? {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        }
        val doc = factory.newDocumentBuilder().parse(xml.byteInputStream())
        val dict = doc.documentElement.childElements().firstOrNull() ?: return null
        @Suppress("UNCHECKED_CAST")
        return value(dict) as? Map<String, Any?>
    }

    private fun value(e: Element): Any? = when (e.tagName) {
        "dict" -> {
            val out = LinkedHashMap<String, Any?>()
            val children = e.childElements()
            var i = 0
            while (i + 1 < children.size) {
                if (children[i].tagName == "key") out[children[i].textContent] = value(children[i + 1])
                i += 2
            }
            out
        }
        "array" -> e.childElements().map { value(it) }
        "true" -> true
        "false" -> false
        else -> e.textContent
    }

    private fun Element.childElements(): List<Element> {
        val out = mutableListOf<Element>()
        val nodes = childNodes
        for (i in 0 until nodes.length) (nodes.item(i) as? Element)?.let(out::add)
        return out
    }
}
