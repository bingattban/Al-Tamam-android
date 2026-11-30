package org.xmlpull.v1
import java.io.InputStream
interface XmlPullParser {
    val eventType: Int
    val name: String
    fun setFeature(name: String, state: Boolean)
    fun nextToken(): Int
    fun setInput(input: InputStream, encoding: String)
    fun getAttributeValue(namespace: String?, name: String): String?
    fun nextText(): String
    fun next(): Int
    companion object {
        const val FEATURE_PROCESS_DOCDECL = "http://xmlpull.org/v1/doc/features.html#process-docdecl"
        const val DOCDECL = 10
        const val START_TAG = 2
        const val END_TAG = 3
        const val END_DOCUMENT = 1
    }
}
