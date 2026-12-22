package com.github.damontecres.wholphin.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageCodesTest {
    @Test
    fun languageNameResolvesIso639AndBcp47Spanish() {
        val spa = languageName("spa")
        assertNotEquals("spa", spa.lowercase())
        assertEquals(spa, languageName("es"))
        assertEquals(spa, languageName("es-419"))
        assertEquals(spa, languageName("es_419"))
        assertEquals(spa, languageName("ES-419"))
    }

    @Test
    fun languageNameKeepsUnknownPlaceholders() {
        assertEquals("Unknown", languageName(null))
        assertEquals("Unknown", languageName("und"))
    }

    @Test
    fun sameLanguageMatchesSpanishVariants() {
        assertTrue("spa".sameLanguage("es"))
        assertTrue("spa".sameLanguage("es-419"))
        assertTrue("es".sameLanguage("es-419"))
        assertTrue("spa".sameLanguage("ES-419"))
        assertFalse("spa".sameLanguage("eng"))
        assertFalse("spa".sameLanguage("und"))
        assertFalse((null as String?).sameLanguage("spa"))
    }

    @Test
    fun sameLanguageMatchesOtherCultureTags() {
        assertTrue("por".sameLanguage("pt-BR"))
        assertTrue("eng".sameLanguage("en-US"))
        assertTrue("ger".sameLanguage("deu"))
        assertTrue("chi".sameLanguage("zho"))
        assertTrue("chi".sameLanguage("zh-Hans"))
        assertFalse("pt-BR".sameLanguage("spa"))
    }
}
