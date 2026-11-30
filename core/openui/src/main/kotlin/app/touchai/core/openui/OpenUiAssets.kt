package app.touchai.core.openui

import android.content.Context

object OpenUiAssets {
    private const val BUNDLE_ASSET_PATH = "openui/openui-headless.min.js"
    private const val PROMPT_ASSET_PATH = "openui/intelligent-ui-system-prompt.txt"

    @Volatile
    private var cachedBundle: String? = null

    @Volatile
    private var cachedPrompt: String? = null

    fun loadHeadlessBundle(context: Context): String {
        cachedBundle?.let { return it }
        return synchronized(this) {
            cachedBundle ?: context.assets.open(BUNDLE_ASSET_PATH).bufferedReader().use { it.readText() }
                .also { cachedBundle = it }
        }
    }

    fun loadSystemPrompt(context: Context): String {
        cachedPrompt?.let { return it }
        return synchronized(this) {
            cachedPrompt ?: context.assets.open(PROMPT_ASSET_PATH).bufferedReader().use { it.readText() }
                .also { cachedPrompt = it }
        }
    }

    fun mergeInstructions(
        userInstructions: String,
        openUiSystemPrompt: String,
        enabled: Boolean,
        webSearchEnabled: Boolean = false,
    ): String {
        if (!enabled) return userInstructions
        val trimmedUser = userInstructions.trim()
        // Keep the large OpenUI system prompt + layout hint at byte 0 so prompt-cache prefixes
        // stay identical regardless of webSearch toggle or per-preset user instructions.
        return buildString {
            append(openUiSystemPrompt.trimEnd())
            append("\n\n")
            append(EDITORIAL_LAYOUT_STYLE_HINT)
            if (webSearchEnabled) {
                append("\n\n")
                append(WEB_SEARCH_PRIORITY_PREAMBLE)
            }
            if (trimmedUser.isNotEmpty()) {
                append("\n\n## User Additional Instructions\n")
                append(trimmedUser)
            }
        }
    }

    private const val WEB_SEARCH_PRIORITY_PREAMBLE =
        "## Priority Tool Rule: Web Search First\n" +
        "- Web search is ENABLED for this conversation and takes priority over jumping straight to UI generation.\n" +
        "- Whenever the user asks about real-world facts, medical/scientific topics, current events, products, prices, places, people, software/docs, or anything where up-to-date facts or real photos improve accuracy, ALWAYS call your web search tool FIRST before writing openui-lang.\n" +
        "- Do not skip web search just because the final output uses openui-lang. After web search finishes, compose the final answer in valid openui-lang grounded in the search results, reusing any verified real image URLs in Image(...) and real source URLs in Link(...)."

    private const val EDITORIAL_LAYOUT_STYLE_HINT =
        "## Mobile Editorial Layout Preference\n" +
        "- Keep pages airy and borderless: for numbered points, itemized explanations, or side-by-side media lists, separate items directly with Divider() inside a Col (or use List) rather than wrapping every single item in a Card.\n" +
        "- Reserve Card strictly for a distinct interactive tool, summary callout, or form group.\n" +
        "- Do NOT overuse SegmentedControl or tabs to hide parallel content. When explaining 2-4 parallel categories, branches, subtypes, or comparisons (e.g., two lineages, pros and cons, options), display ALL sections directly in the reading flow separated by headings and Divider() so the reader can scan everything naturally without tapping tabs.\n" +
        "- Only use SegmentedControl when switching live parameters, units, or genuinely mutually exclusive modes of an interactive tool."
}
