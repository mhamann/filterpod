package app.filterpod.shared.data

import app.filterpod.shared.model.Category
import app.filterpod.shared.model.FilterProfile
import app.filterpod.shared.model.Settings
import app.filterpod.shared.model.Severity
import app.filterpod.shared.model.WordOverride

/**
 * Built-in filter profiles, ported from src/data/defaults.ts.
 *
 * Padding is deliberately asymmetric and generous: whisper word timestamps carry
 * roughly 100-400ms of error, and the failure that matters is clipping the front of a
 * flagged word — so more pad after than before, accepting a sliver of clean audio lost
 * around each skip.
 */
val DEFAULT_PROFILES: List<FilterProfile> = listOf(
    FilterProfile(
        id = "family",
        name = "Family",
        severities = listOf(Severity.MILD, Severity.MODERATE, Severity.STRONG),
        categories = listOf(
            Category.PROFANITY, Category.SEXUAL, Category.SLUR,
            Category.BLASPHEMY, Category.SCATOLOGICAL, Category.CUSTOM,
        ),
        padBeforeSec = 0.22,
        padAfterSec = 0.32,
        mergeGapSec = 0.6,
    ),
    FilterProfile(
        id = "standard",
        name = "Standard",
        // `scatological` belongs here: it covers the most
        // common moderate profanity in podcast speech. Only `blasphemy` is left to
        // Family.
        severities = listOf(Severity.MODERATE, Severity.STRONG),
        categories = listOf(
            Category.PROFANITY, Category.SEXUAL, Category.SLUR,
            Category.SCATOLOGICAL, Category.CUSTOM,
        ),
        padBeforeSec = 0.2,
        padAfterSec = 0.3,
        mergeGapSec = 0.45,
    ),
    FilterProfile(
        id = "strong-only",
        name = "Strong only",
        severities = listOf(Severity.STRONG),
        categories = listOf(
            Category.PROFANITY, Category.SEXUAL, Category.SLUR,
            Category.SCATOLOGICAL, Category.CUSTOM,
        ),
        padBeforeSec = 0.18,
        padAfterSec = 0.28,
        mergeGapSec = 0.35,
    ),
    FilterProfile(
        id = "off",
        name = "Off",
        severities = emptyList(),
        categories = emptyList(),
        padBeforeSec = 0.0,
        padAfterSec = 0.0,
        mergeGapSec = 0.0,
    ),
)

val DEFAULT_SETTINGS = Settings()

/**
 * Bumping either constant invalidates existing filter maps so they regenerate.
 * Values match the TypeScript app: maps imported at cutover must stay valid.
 *
 * 4: every map before this one was timed against a decode that could start seconds
 * away from where it claimed. Their spans point at the wrong audio — the word plays
 * and clean speech just after it is cut instead — so they cannot be trusted as a head
 * start, however complete they look.
 *
 * 5: and every map before this one recorded nothing about which copy of the audio it
 * was timed against, so none of them can be checked against the copy being played.
 * An ad-supported episode is assembled per request; a map that outlives its copy puts
 * every cut in the wrong place while still looking complete.
 */
const val ENGINE_VERSION = "5"
const val WORDLIST_VERSION = "1"

/**
 * The wordlist version a map is stamped with, the user's own words included.
 *
 * A map records the outcome of matching, not what was said, so a word blocked after an
 * episode was analyzed is not in its map — and the map would go on claiming the episode
 * was fully checked while that word played. With no overrides this is [WORDLIST_VERSION]
 * unchanged, so libraries that never used the feature keep every map they have.
 */
fun wordlistVersionFor(overrides: List<WordOverride>): String {
    if (overrides.isEmpty()) return WORDLIST_VERSION
    val rules = overrides
        .map { "${it.term}|${it.action}|${it.severity}|${it.category}" }
        .sorted()
        .joinToString("\n")
    return "$WORDLIST_VERSION+${fnv1a(rules)}"
}
