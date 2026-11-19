package com.lagradost.cloudstream3.ui.browser

import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import java.io.File
import java.util.Locale

/**
 * Optional EasyList/EasyPrivacy support.
 *
 * The lists are maintained by their respective projects and are downloaded on first browser use
 * when filter-list support is enabled. CloudStream does not redistribute or modify the lists. Only the
 * small, compatible subset below (domain rules, simple path rules and element hiding) is used;
 * scriptlets and other advanced syntax are ignored rather than guessed at.
 */
object BrowserFilterLists {
    data class Rules(
        val blockedDomains: Set<String> = emptySet(),
        val allowedDomains: Set<String> = emptySet(),
        val blockedPaths: Set<String> = emptySet(),
        val allowedPaths: Set<String> = emptySet(),
        val cosmeticSelectors: Set<String> = emptySet(),
    ) {
        val isEmpty: Boolean
            get() = blockedDomains.isEmpty() &&
                    allowedDomains.isEmpty() &&
                    blockedPaths.isEmpty() &&
                    allowedPaths.isEmpty() &&
                    cosmeticSelectors.isEmpty()
    }

    private data class Source(val name: String, val url: String)

    private val sources = listOf(
        Source("easylist", "https://easylist.to/easylist/easylist.txt"),
        Source("easyprivacy", "https://easylist.to/easylist/easyprivacy.txt"),
    )

    private var cachedRules: Rules? = null

    fun rules(): Rules = cachedRules ?: loadFromDisk().also { cachedRules = it }

    /** Downloads the lists into app-private storage. Returns the number of parsed rules. */
    suspend fun refresh(): Int {
        val context = CloudStreamApp.context ?: return 0
        val directory = File(context.filesDir, "browser/adblock").apply { mkdirs() }
        val parsed = mutableListOf<Rules>()

        sources.forEach { source ->
            try {
                val body = app.get(source.url).text
                val file = File(directory, "${source.name}.txt")
                file.writeText(body)
                parsed += parse(body.lineSequence())
            } catch (t: Throwable) {
                // Keep the previous cached list when an update fails.
                logError(t)
            }
        }

        if (parsed.isEmpty()) return rules().blockedDomains.size + rules().blockedPaths.size

        cachedRules = merge(parsed)
        return cachedRules?.blockedDomains.orEmpty().size + cachedRules?.blockedPaths.orEmpty().size
    }

    fun clear() {
        cachedRules = Rules()
        val context = CloudStreamApp.context ?: return
        runCatching { File(context.filesDir, "browser/adblock").deleteRecursively() }
            .onFailure(::logError)
    }

    private fun loadFromDisk(): Rules {
        val context = CloudStreamApp.context ?: return Rules()
        val directory = File(context.filesDir, "browser/adblock")
        if (!directory.exists()) return Rules()
        val parsed = sources.mapNotNull { source ->
            val file = File(directory, "${source.name}.txt")
            if (file.exists()) runCatching { parse(file.readLines().asSequence()) }
                .onFailure(::logError)
                .getOrNull()
            else null
        }
        return if (parsed.isEmpty()) Rules() else merge(parsed)
    }

    private fun merge(groups: List<Rules>): Rules = Rules(
        blockedDomains = groups.flatMap { it.blockedDomains }.toSet(),
        allowedDomains = groups.flatMap { it.allowedDomains }.toSet(),
        blockedPaths = groups.flatMap { it.blockedPaths }.toSet(),
        allowedPaths = groups.flatMap { it.allowedPaths }.toSet(),
        cosmeticSelectors = groups.flatMap { it.cosmeticSelectors }.toSet(),
    )

    private fun parse(lines: Sequence<String>): Rules {
        val blockedDomains = mutableSetOf<String>()
        val allowedDomains = mutableSetOf<String>()
        val blockedPaths = mutableSetOf<String>()
        val allowedPaths = mutableSetOf<String>()
        val selectors = mutableSetOf<String>()

        lines.forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("!") || line.startsWith("[")) return@forEach

            val withoutModifiers = line.substringBefore('$').trim()
            if (withoutModifiers.isEmpty()) return@forEach

            val exception = withoutModifiers.startsWith("@@")
            val rule = if (exception) withoutModifiers.removePrefix("@@").trim() else withoutModifiers

            when {
                rule.startsWith("##") -> {
                    val selector = rule.removePrefix("##").trim()
                    if (selector.isNotEmpty()) selectors += selector
                }

                rule.startsWith("||") -> {
                    val host = rule.removePrefix("||")
                        .substringBefore('^')
                        .substringBefore('/')
                        .trim()
                        .lowercase(Locale.ROOT)
                    if (isValidHost(host)) {
                        if (exception) allowedDomains += host else blockedDomains += host
                    }
                }

                rule.matches(HOST_REGEX) -> {
                    val host = rule.lowercase(Locale.ROOT)
                    if (exception) allowedDomains += host else blockedDomains += host
                }

                rule.length > 2 && rule.startsWith('/') && rule.endsWith('/') -> {
                    val path = rule.trim('/').lowercase(Locale.ROOT)
                    if (path.isNotEmpty()) {
                        if (exception) allowedPaths += path else blockedPaths += path
                    }
                }
            }
        }

        return Rules(blockedDomains, allowedDomains, blockedPaths, allowedPaths, selectors)
    }

    private fun isValidHost(host: String): Boolean = HOST_REGEX.matches(host)

    private val HOST_REGEX = Regex(
        "^(?=.{1,253}$)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$",
        RegexOption.IGNORE_CASE,
    )
}
