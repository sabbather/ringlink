package io.github.ringlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Napisy w dwóch językach muszą być po sobie porównywalne: aplikacja nie uruchamia się na JVM,
 * więc to jest jedyna automatyczna kontrola, że polski i angielski zasób zgadzają się co do
 * nazw i co do argumentów formatowania (inna liczba `%1$s` wywalałaby ekran w jednym z języków).
 */
class StringResourcesTest {

    private val resDir: File = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .map { File(it, "src/main/res") }
        .first { it.isDirectory }

    private fun files(locale: String): List<File> =
        File(resDir, locale).listFiles { f -> f.name.startsWith("strings") && f.name.endsWith(".xml") }.orEmpty().toList()

    private fun document(file: File): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement.apply {
            normalize()
        }

    private fun texts(locale: String, tag: String): Map<String, Element> = files(locale)
        .flatMap { file -> document(file).getElementsByTagName(tag).let { list -> (0 until list.length).map { list.item(it) as Element } } }
        .associateBy { it.getAttribute("name") }

    private fun value(e: Element): String = e.textContent.replace("\\n", " ").replace("\\\"", "\"").trim()

    /** Specyfikatory formatowania, np. %1$s — jako multizbiór, żeby kolejność mogła się różnić. */
    private fun specifiers(text: String): List<String> =
        Regex("%(\\d+\\$)?[sdf]").findAll(text.replace("%%", "")).map { it.value }.sorted().toList()

    /** Nazwa aplikacji jest taka sama w każdym języku, więc nie ma jej w tłumaczeniu. */
    private val sameInEveryLanguage = setOf("app_name")

    @Test fun `polish has every string and plural the default has, and no others`() {
        for (tag in listOf("string", "plurals")) {
            val names = texts("values", tag).keys - sameInEveryLanguage
            assertEquals("liczba <$tag> w obu językach", names, texts("values-pl", tag).keys)
            assertTrue("jest przynajmniej kilka $tag", names.size >= if (tag == "plurals") 5 else 100)
        }
    }

    @Test fun `every string takes the same arguments in both languages`() {
        val en = texts("values", "string").filterKeys { it !in sameInEveryLanguage }
        val pl = texts("values-pl", "string")
        val mismatches = en.keys.filter { specifiers(value(en.getValue(it))) != specifiers(value(pl.getValue(it))) }
        assertEquals("różne argumenty formatowania: $mismatches", emptyList<String>(), mismatches)
    }

    @Test fun `every plural item takes the same argument in both languages`() {
        val en = texts("values", "plurals")
        val pl = texts("values-pl", "plurals")
        for (name in en.keys) {
            val enItems = en.getValue(name).items()
            val plItems = pl.getValue(name).items()
            assertTrue("plik bez elementów: $name", enItems.isNotEmpty() && plItems.isNotEmpty())
            assertEquals("$name: różne argumenty w językach",
                specifiers(enItems.values.first()), specifiers(plItems.values.first()))
        }
    }

    @Test fun `polish plurals have the forms the language needs`() {
        texts("values-pl", "plurals").forEach { (name, element) ->
            val quantities = element.items().keys
            assertTrue("$name: brakuje formy many lub other — po polsku \"5 kroków\"", "many" in quantities || "other" in quantities)
        }
    }

    @Test fun `a percent in a format string is always doubled`() {
        for (locale in listOf("values", "values-pl")) {
            for (tag in listOf("string", "plurals")) {
                texts(locale, tag).forEach { (name, element) ->
                    val texts = if (tag == "plurals") element.items().values else listOf(value(element))
                    texts.forEach { text ->
                        val stray = text.replace("%%", "").replace(Regex("%(\\d+\\$)?[sdf]"), "")
                        assertTrue("$locale/$name: pojedynczy znak % w \"$text\"", '%' !in stray)
                    }
                }
            }
        }
    }

    private fun Element.items(): Map<String, String> {
        val list = getElementsByTagName("item")
        return (0 until list.length).map { list.item(it) as Element }.associate { it.getAttribute("quantity") to value(it) }
    }
}
