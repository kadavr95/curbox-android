package neth.iecal.curbox.trackers

import neth.iecal.curbox.hardcoded.URL_BAR_ID_LIST
import neth.iecal.curbox.utils.KeywordMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebsiteObservationTest {
    private val chrome = "com.android.chrome"
    private val redditPatterns = KeywordMatcher.compileKeywords(listOf("reddit.com"))

    private fun read(
        text: String?,
        focused: Boolean = false,
        packageName: String = chrome
    ): WebsiteObservation? = WebsiteObservation.fromUrlBar(
        packageName,
        text,
        focused,
        URL_BAR_ID_LIST.getValue(packageName).ignoreWhileFocused
    )

    @Test
    fun chromeInlineAutocompleteIsNotAnObservedWebsite() {
        assertNull(read("reddit.com", focused = true))
        assertNull(read("https://www.reddit.com/r/android", focused = true))
    }

    @Test
    fun typingRedmondWithRedditAutocompleteDoesNotMatchRedditRule() {
        val observations = listOf(
            read("example.com"),
            read("reddit.com", focused = true),
            read("redmond", focused = true),
            read("https://www.google.com/search?q=redmond")
        )

        assertEquals(2, observations.filterNotNull().size)
        assertFalse(observations.filterNotNull().any {
            KeywordMatcher.matchesPatterns(redditPatterns, it.urlIdentifier)
        })
    }

    @Test
    fun openingRedditAfterAcceptingAutocompleteStillMatchesRule() {
        assertNull(read("reddit.com", focused = true))

        val opened = read("https://www.reddit.com/r/android")!!

        assertEquals("reddit.com", opened.domain)
        assertTrue(KeywordMatcher.matchesPatterns(redditPatterns, opened.urlIdentifier))
    }

    @Test
    fun editingClearsCandidateAndCancellingRestoresTheSamePage() {
        val original = read("example.com")!!

        assertNull(read("reddit.com", focused = true))
        assertEquals(original, read("example.com"))
    }

    @Test
    fun clearingAddressDoesNotProduceAWebsite() {
        assertNull(read("", focused = true))
        assertNull(read(null))
        assertNull(read(""))
        assertNull(read("   "))
    }

    @Test
    fun pendingRedditObservationDoesNotMatchAnEditingAddress() {
        val pending = read("reddit.com")!!

        assertNotEquals(pending, read("reddit.com", focused = true))
    }

    @Test
    fun pendingRedditObservationDoesNotMatchAnotherPage() {
        val pending = read("reddit.com")!!

        assertNotEquals(pending, read("https://www.google.com/search?q=redmond"))
    }

    @Test
    fun urlPathsQueriesAndFragmentsRemainAvailableToRules() {
        val observed = read("https://www.reddit.com/r/android?sort=new#comments")!!

        assertEquals("reddit.com", observed.domain)
        assertEquals("reddit.com/r/android?sort=new#comments", observed.urlIdentifier)
        assertTrue(KeywordMatcher.matchesPatterns(
            KeywordMatcher.compileKeywords(listOf("/r/android")),
            observed.urlIdentifier
        ))
    }

    @Test
    fun pastedAddressAndSelectedSuggestionUseTheSameNormalization() {
        assertEquals(read("reddit.com"), read("https://www.reddit.com/"))
    }

    @Test
    fun addressWithinDescriptiveTextIsStillExtracted() {
        assertEquals(read("reddit.com/r/android"), read("Address: (https://reddit.com/r/android)"))
    }

    @Test
    fun otherBrowsersKeepTheirExistingFocusBehavior() {
        val firefox = "org.mozilla.firefox"

        assertFalse(URL_BAR_ID_LIST.getValue(firefox).ignoreWhileFocused)
        assertNotNull(read("reddit.com", focused = true, packageName = firefox))
    }

    @Test
    fun identicalAddressesInDifferentBrowsersAreDifferentObservations() {
        assertNotEquals(read("reddit.com"), read("reddit.com", packageName = "org.mozilla.firefox"))
    }

    @Test
    fun plainKeywordStillMatchesACommittedDomainLabel() {
        val patterns = KeywordMatcher.compileKeywords(listOf("dimini"))

        assertNull(read("https://www.dimini.ru", focused = true))
        assertTrue(KeywordMatcher.matchesPatterns(patterns, read("https://www.dimini.ru")!!.urlIdentifier))
        assertTrue(KeywordMatcher.matchesPatterns(patterns, read("https://sub.dimini.ru/about")!!.urlIdentifier))
    }

    @Test
    fun wildcardKeywordStillMatchesACommittedSearchQuery() {
        val url = "https://www.google.com/search?q=dimini"
        val patterns = KeywordMatcher.compileKeywords(listOf("*dimini*"))

        assertNull(read(url, focused = true))
        assertTrue(KeywordMatcher.matchesPatterns(patterns, read(url)!!.urlIdentifier))
    }

    @Test
    fun regexKeywordStillMatchesACommittedSearchQuery() {
        val url = "https://www.google.com/search?q=dimini"
        val patterns = KeywordMatcher.compileKeywords(listOf("r:dimini"))

        assertNull(read(url, focused = true))
        assertTrue(KeywordMatcher.matchesPatterns(patterns, read(url)!!.urlIdentifier))
    }

    @Test
    fun domainAndPathRuleStillMatchesTheCommittedAddress() {
        val patterns = KeywordMatcher.compileKeywords(listOf("reddit.com/r/android"))

        assertTrue(KeywordMatcher.matchesPatterns(
            patterns,
            read("https://www.reddit.com/r/android?sort=new#comments")!!.urlIdentifier
        ))
        assertFalse(KeywordMatcher.matchesPatterns(
            patterns,
            read("https://www.reddit.com/r/gaming")!!.urlIdentifier
        ))
    }
}
