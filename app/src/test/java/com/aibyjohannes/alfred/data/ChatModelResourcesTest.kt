package com.aibyjohannes.alfred.data

import com.aibyjohannes.alfred.core.engine.OpenRouterChatEngine
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ChatModelResourcesTest {
    @Test
    fun `remote model arrays start with GLM 5_3 Flash default and stay aligned`() {
        val file = listOf(
            File("app/src/main/res/values/arrays.xml"),
            File("src/main/res/values/arrays.xml")
        ).first(File::exists)
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val arrays = document.getElementsByTagName("string-array")

        fun itemsFor(name: String): List<String> {
            val items = (0 until arrays.length)
                .map { arrays.item(it) as Element }
                .first { it.getAttribute("name") == name }
                .getElementsByTagName("item")
            return (0 until items.length).map { items.item(it).textContent.trim() }
        }

        val values = itemsFor("model_values")
        val labels = itemsFor("model_labels")
        val shortLabels = itemsFor("model_short_labels")
        val toolbarLabels = itemsFor("model_toolbar_labels")

        assertEquals(
            listOf(
                OpenRouterChatEngine.DEFAULT_MODEL,
                OpenRouterChatEngine.GPT_FALLBACK_MODEL,
                OpenRouterChatEngine.DEEPSEEK_FALLBACK_MODEL
            ),
            values
        )
        assertEquals(
            listOf(
                "GLM 5.3 Flash (Default)",
                "GPT-6 Luna",
                "DeepSeek V4.1 Flash"
            ),
            labels
        )
        assertEquals(
            listOf(
                "GLM 5.3 Flash",
                "GPT-6 Luna",
                "DeepSeek V4.1 Flash"
            ),
            shortLabels
        )
        assertEquals(
            listOf(
                "GLM 5.3 Flash",
                "GPT-6 Luna",
                "DS V4.1 Flash"
            ),
            toolbarLabels
        )
    }
}
