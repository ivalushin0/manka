package app.manka.core

import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The stored SharedPreferences XML, read without the framework.
 *
 * A file the framework cannot parse is silently reset by Android (the corrupt file may be
 * renamed to `manka.xml.bak`), so it has to be recognised before anything opens or writes it.
 */
object SettingsXml {

    sealed interface Result {
        data class Ok(val entries: Map<String, Any?>) : Result
        data class Broken(val error: String) : Result
    }

    fun parse(text: String): Result {
        if (text.isBlank()) return Result.Broken("файл пуст")
        val document = try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.setNamespaceAware(false)
            factory.setValidating(false)
            factory.setExpandEntityReferences(false)
            runCatching { factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            factory.newDocumentBuilder().parse(InputSource(StringReader(text)))
        } catch (e: Exception) {
            return Result.Broken(e.message ?: e.javaClass.simpleName)
        }
        val root = document.documentElement ?: return Result.Broken("нет корневого элемента")
        if (root.tagName != "map") return Result.Broken("корневой элемент <${root.tagName}> вместо <map>")

        val entries = LinkedHashMap<String, Any?>()
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType != Node.ELEMENT_NODE) continue
            val element = node as Element
            val name = element.getAttribute("name")
            if (name.isEmpty()) return Result.Broken("запись без имени")
            when (element.tagName) {
                "boolean" -> {
                    val raw = element.getAttribute("value")
                    val value = when (raw) {
                        "true" -> true
                        "false" -> false
                        else -> return Result.Broken("ключ $name: неверное boolean «$raw»")
                    }
                    entries[name] = value
                }
                "int" -> {
                    val value = element.getAttribute("value").toIntOrNull()
                        ?: return Result.Broken("ключ $name: неверное int «${element.getAttribute("value")}»")
                    entries[name] = value
                }
                "long" -> {
                    val value = element.getAttribute("value").toLongOrNull()
                        ?: return Result.Broken("ключ $name: неверное long «${element.getAttribute("value")}»")
                    entries[name] = value
                }
                "float" -> {
                    val value = element.getAttribute("value").toFloatOrNull()
                        ?: return Result.Broken("ключ $name: неверное float «${element.getAttribute("value")}»")
                    entries[name] = value
                }
                "string" -> entries[name] = element.textContent ?: ""
                "set" -> {
                    val items = LinkedHashSet<String>()
                    val inner = element.childNodes
                    for (j in 0 until inner.length) {
                        val child = inner.item(j)
                        if (child.nodeType != Node.ELEMENT_NODE) continue
                        val item = child as Element
                        if (item.tagName != "string") {
                            return Result.Broken("ключ $name: элемент <${item.tagName}> внутри набора")
                        }
                        items += item.textContent ?: ""
                    }
                    entries[name] = items
                }
                // the framework ignores unknown elements as well
                else -> Unit
            }
        }
        return Result.Ok(entries)
    }
}
