package android.util

import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamReader

/** Host-only XML adapter for exercising the production reader, not an Android runtime. */
object Xml { fun newPullParser(): XmlPullParser = HostPullParser() }
private class HostPullParser : XmlPullParser {
    private var docdeclDisabled = false
    override fun setFeature(name: String, state: Boolean) {
        require(name == XmlPullParser.FEATURE_PROCESS_DOCDECL && !state)
        docdeclDisabled = true
    }
    private lateinit var reader: XMLStreamReader
    override val eventType: Int get() = when (reader.eventType) {
        XMLStreamConstants.DTD -> XmlPullParser.DOCDECL
        XMLStreamConstants.START_ELEMENT -> XmlPullParser.START_TAG
        XMLStreamConstants.END_ELEMENT -> XmlPullParser.END_TAG
        XMLStreamConstants.END_DOCUMENT -> XmlPullParser.END_DOCUMENT
        else -> 0
    }
    override val name: String get() = reader.localName
    override fun setInput(input: InputStream, encoding: String) {
        check(docdeclDisabled) { "DTD processing must be explicitly disabled" }
        val factory = XMLInputFactory.newFactory()
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false)
        factory.setProperty("javax.xml.stream.isSupportingExternalEntities", false)
        reader = factory.createXMLStreamReader(input, encoding)
    }
    override fun getAttributeValue(namespace: String?, name: String): String? =
        reader.getAttributeValue(namespace ?: "", name)
    override fun nextText(): String = reader.elementText
    override fun nextToken(): Int = next()
    override fun next(): Int { reader.next(); return eventType }
}
