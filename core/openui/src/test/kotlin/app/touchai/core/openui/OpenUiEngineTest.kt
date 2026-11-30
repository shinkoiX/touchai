package app.touchai.core.openui

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OpenUiEngineTest {
    private fun loadBundleFromProjectAssets(): String {
        val candidates = listOf(
            File("src/main/assets/openui/openui-headless.min.js"),
            File("core/openui/src/main/assets/openui/openui-headless.min.js"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate openui-headless.min.js in ${File(".").absolutePath}")
        return file.readText()
    }

    @Test
    fun detectorExtractsRawAndFencedPrograms() {
        assertNull(OpenUiDetector.extractProgram("Hello **world**!"))
        val raw = "root = Col([Title(\"Hi\", \"lg\")])"
        assertEquals(raw, OpenUiDetector.extractProgram(raw))

        val fenced = "```openui\n$raw\n```"
        assertEquals(raw, OpenUiDetector.extractProgram(fenced))

        assertTrue(OpenUiDetector.looksLikeStreamingOpenUi("root ="))
        assertTrue(OpenUiDetector.looksLikeStreamingOpenUi("```openui\nroot"))
        assertEquals("", stableOpenUiProgram("root = Col([a", isStreaming = true))
        assertEquals("root = Col([a])", stableOpenUiProgram("root = Col([a])\na = Title(\"Half", isStreaming = true))
        assertEquals("root = Col([a])\na = Title(\"Done\")", stableOpenUiProgram("root = Col([a])\na = Title(\"Done\")", isStreaming = false))
    }

    @Test
    fun mergeInstructionsRespectsToggle() {
        assertEquals("Be concise.", OpenUiAssets.mergeInstructions("Be concise.", "PROMPT", enabled = false, webSearchEnabled = true))
        val bare = OpenUiAssets.mergeInstructions("  ", "PROMPT", enabled = true, webSearchEnabled = false)
        assertTrue(bare.startsWith("PROMPT"))
        assertTrue(bare.contains("## Mobile Editorial Layout Preference"))
        val merged = OpenUiAssets.mergeInstructions("Answer in Chinese.", "PROMPT", enabled = true, webSearchEnabled = false)
        assertTrue(merged.startsWith("PROMPT"))
        assertTrue(merged.contains("Answer in Chinese."))

        // Prefix up to the OpenUI prompt + layout hint must remain identical when webSearch toggles
        // so Gemini/OpenAI prompt caching hits across webSearch settings.
        val withSearch = OpenUiAssets.mergeInstructions("Answer in Chinese.", "PROMPT", enabled = true, webSearchEnabled = true)
        assertTrue(withSearch.startsWith(bare))
        assertTrue(withSearch.contains("## Priority Tool Rule: Web Search First"))
        assertTrue(withSearch.contains("Answer in Chinese."))
    }

    @Test
    fun splitDisplayMathSegmentsExtractsLatexBlocks() {
        assertNull(splitDisplayMathSegments("Plain text without math"))
        val segs = requireNotNull(splitDisplayMathSegments("Formula:\n\$\$E = mc^2\$\$\nDone"))
        assertEquals(3, segs.size)
        assertEquals(false to "Formula:", segs[0])
        assertEquals(true to "E = mc^2", segs[1])
        assertEquals(false to "Done", segs[2])
    }

    @Test
    fun quickJsParsesUnicodeObjectKeysInCharts() = runTest {
        val engine = OpenUiEngine(bundleProvider = ::loadBundleFromProjectAssets)
        try {
            val program = """
                root = Col([perfChart])
                perfChart = Chart("bar", perfData, "model", ["文本得分", "视觉得分"], null, false, 230)
                perfData = [{model: "d3 (初代)", 文本得分: 66.3, 视觉得分: 71.3}, {model: "d3-turbo", 文本得分: 67.3, 视觉得分: 72.5}]
            """.trimIndent()
            val result = engine.pushText("cjk_chart", program)
            assertNull(result.error)
            val chart = result.root!!.props.elementListProp("children").single()
            val row0 = chart.props.arrayProp("data")!!.first() as kotlinx.serialization.json.JsonObject
            assertEquals("66.3", (row0["文本得分"] as JsonPrimitive).content)
            assertEquals("71.3", (row0["视觉得分"] as JsonPrimitive).content)
            engine.disposeSession("cjk_chart")
        } finally {
            engine.close()
        }
    }

    @Test
    fun quickJsEvaluatesMediaRowReactiveStateActionsAndIntlPolyfill() = runTest {
        val engine = OpenUiEngine(bundleProvider = ::loadBundleFromProjectAssets)
        try {
            val program = """
                root = Col([title, row1, btnInc, btnReset, btnUrl, btnAsk, slider, fmt])
                ${'$'}guests = 4
                title = Title("Pasta night for " + @Plural(${'$'}guests, "guest"), "lg")
                row1 = Row([Box([Image("https://example.com/a.png", "Aneurysm", 1)]), Col([Title("1. Coiling", "md"), Text("Classic treatment", "sm")], 2)], 4, "start")
                btnInc = Button("More", @Set(${'$'}guests, @Clamp(${'$'}guests + 1, 1, 20)))
                btnReset = Button("Reset", @Reset(${'$'}guests))
                btnUrl = Button("Docs", @OpenUrl("https://openui.com"))
                btnAsk = Button("Ask", @ToAssistant("Tell me more", {count: ${'$'}guests}))
                slider = Slider(${'$'}guests, 1, 20, 1, "Guests")
                fmt = Text(@Format(12345.6, "currency", 2, "USD") + " · " + @Format(@Percent(3, 4), "percent") + " · " + @FormatDate("2026-10-09", "date"))
            """.trimIndent()

            val initial = engine.pushText("t1", program)
            assertNull(initial.error)
            val root = requireNotNull(initial.root)
            assertEquals("Col", root.typeName)
            val children = root.props.elementListProp("children")
            assertEquals("Pasta night for 4 guests", children[0].props.stringProp("text"))
            assertEquals("\$guests", children[6].props.bindingTarget("value"))
            assertEquals("\$12,345.60 · 75% · Oct 9, 2026", children[7].props.stringProp("text"))

            // Dispatch @Set action
            val incAction = requireNotNull(children[2].props.objectProp("action"))
            val afterInc = engine.dispatchAction("t1", incAction)
            assertEquals("Pasta night for 5 guests", afterInc.root!!.props.elementListProp("children")[0].props.stringProp("text"))

            // Direct setState (e.g. from Slider)
            val afterSlider = engine.setState("t1", "\$guests", JsonPrimitive(9))
            assertEquals("Pasta night for 9 guests", afterSlider.root!!.props.elementListProp("children")[0].props.stringProp("text"))

            // Dispatch @Reset action
            val resetAction = requireNotNull(children[3].props.objectProp("action"))
            val afterReset = engine.dispatchAction("t1", resetAction)
            assertEquals("Pasta night for 4 guests", afterReset.root!!.props.elementListProp("children")[0].props.stringProp("text"))

            // Dispatch @OpenUrl and @ToAssistant effects
            val urlAction = requireNotNull(children[4].props.objectProp("action"))
            val afterUrl = engine.dispatchAction("t1", urlAction)
            assertEquals(listOf(OpenUiEffect.OpenUrl("https://openui.com")), afterUrl.effects)

            val askAction = requireNotNull(children[5].props.objectProp("action"))
            val afterAsk = engine.dispatchAction("t1", askAction)
            val effect = afterAsk.effects.single() as OpenUiEffect.ToAssistant
            assertEquals("Tell me more", effect.message)
            assertNotNull(effect.context)

            engine.disposeSession("t1")
        } finally {
            engine.close()
        }
    }
}
