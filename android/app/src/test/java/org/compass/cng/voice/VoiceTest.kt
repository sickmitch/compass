package org.compass.cng.voice

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.math.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.compass.cng.domain.favorite.FavoritePlace
import org.compass.cng.domain.model.Coordinate
import org.junit.Assert.*
import org.junit.Test

class VoiceTest {
    @Test fun splitNavigationCommandsDoNotHideFavoritesOrRewritePlaceNames() {
        for (command in listOf("Portami", "Porta mi", "Accompagna mi", "Mostra mi", "Per favore porta mi")) {
            val query = ItalianVoiceQuery.normalize("$command al lavoro")
            assertEquals("lavoro", query)
            val work = FavoritePlace("work", "Lavoro", Coordinate(45.0, 9.0))
            assertEquals(work, FavoriteVoiceResolver.resolve(query, listOf(work)).selected)
        }
        for (name in listOf("Porta Milano", "Porta Milanese", "Porta Mimosa", "Mostra Milano"))
            assertEquals(name, ItalianVoiceQuery.normalize(name))
        // Recognition errors must not be turned into arbitrary geographic guesses.
        assertEquals("Vietro Vanni pascoli", ItalianVoiceQuery.normalize("Vietro Vanni pascoli"))
        assertEquals("Buon navigo via 5 case", ItalianVoiceQuery.normalize("Buon navigo via 5 case"))
        assertEquals("Piazza braverona", ItalianVoiceQuery.normalize("piazza braverona"))
    }

    @Test fun italianCommandsPreserveProperNamesAndOnlyConvertExplicitCivics() {
        assertEquals("lavoro", ItalianVoiceQuery.normalize("Portami al lavoro."))
        assertEquals("casa", ItalianVoiceQuery.normalize("Portami a casa"))
        assertEquals("officina", ItalianVoiceQuery.normalize("Portami all’officina"))
        assertEquals("Via Roma, 28 bis Verona", ItalianVoiceQuery.normalize("Portami in Via Roma numero ventotto bis Verona"))
        assertEquals("Via Quattro Novembre", ItalianVoiceQuery.normalize("Cerca Via Quattro Novembre"))
        assertEquals("Bar Tre Stelle", ItalianVoiceQuery.normalize("Trova Bar Tre Stelle"))
        assertEquals("Via XX Settembre, 12", ItalianVoiceQuery.normalize("Via XX Settembre civico dodici"))
        assertEquals("Via Roma, 124 Verona", ItalianVoiceQuery.normalize("Via Roma numero cento ventiquattro Verona"))
        assertEquals("Via Roma, 180", ItalianVoiceQuery.normalize("Via Roma civico centottanta"))
        assertEquals("Via Roma, 2001", ItalianVoiceQuery.normalize("Via Roma civico duemila uno"))
        assertEquals("Viale San José", ItalianVoiceQuery.normalize("viale San José"))
    }
    @Test fun roadNumbersOrdinalsAndNearbyPlaceWordsStayDistinct() {
        assertEquals("Strada statale 16 Adriatica, 42 bis", ItalianVoiceQuery.normalize(
            "Portami in Strada statale numero sedici Adriatica civico quarantadue bis",
        ))
        for (name in listOf("Via Primo Maggio", "Via 1° Maggio", "Via 4 Novembre",
            "Via delle Tre Case frazione San José", "Via Roma numero 12/A", "Via Roma numero 12 5"))
            assertEquals(name, ItalianVoiceQuery.normalize(name))
        assertEquals("Via Roma, 12 a Roverchiara", ItalianVoiceQuery.normalize(
            "Via Roma numero dodici a Roverchiara",
        ))
    }
    @Test fun exactFavoriteMatchesPrecedeExternalSearchAndCollisionsStayAmbiguous() {
        val coordinate = Coordinate(45.0, 9.0)
        val work = FavoritePlace("1", "Lavoro", coordinate)
        assertEquals(work, FavoriteVoiceResolver.resolve("lavoro", listOf(work)).selected)
        assertNull(FavoriteVoiceResolver.resolve("lavor", listOf(work)).selected)
        val cafe = listOf(FavoritePlace("2", "Caffè", coordinate), FavoritePlace("3", "Caffe", coordinate))
        assertEquals(2, FavoriteVoiceResolver.resolve("caffe", cafe).candidates.size)
        val partial = work.copy(name = "Lavoro Milano")
        assertEquals(listOf(partial), FavoriteVoiceResolver.resolve("lavoro", listOf(partial)).candidates)
        assertNull(FavoriteVoiceResolver.resolve("lavoro", listOf(partial)).selected)
    }
    @Test fun metanoIsAnIntentNotAnyPlaceNameContainingTheWord() {
        val cng = org.compass.cng.domain.fuel.FuelType.CNG
        val lpg = org.compass.cng.domain.fuel.FuelType.LPG
        assertEquals(cng, ItalianVoiceQuery.requestedFuel("distributore di metano vicino a me"))
        assertEquals(cng, ItalianVoiceQuery.requestedFuel("rifornimento CNG"))
        assertEquals(cng, ItalianVoiceQuery.requestedFuel("metano"))
        assertEquals(lpg, ItalianVoiceQuery.requestedFuel("distributore GPL"))
        assertEquals(null, ItalianVoiceQuery.requestedFuel("Via del Metano 12"))
        assertEquals(null, ItalianVoiceQuery.requestedFuel("Bar Metano"))
        val gasoline = org.compass.cng.domain.fuel.FuelType.GASOLINE
        val diesel = org.compass.cng.domain.fuel.FuelType.DIESEL
        assertEquals(gasoline, ItalianVoiceQuery.requestedFuel("distributore di benzina"))
        assertEquals(diesel, ItalianVoiceQuery.requestedFuel("gasolio"))
        assertEquals(diesel, ItalianVoiceQuery.requestedFuel("rifornimento diesel"))
        assertEquals(null, ItalianVoiceQuery.requestedFuel("distributore benzina e gasolio"))
        assertEquals(null, ItalianVoiceQuery.requestedFuel("Via Diesel 3"))
    }
    @Test fun endpointKeepsPreRollAndPausesInsideWordsBeforeFinishing() {
        val endpoint = SpeechEndpoint(VoiceTiming())
        repeat(10) { endpoint.accept(.1f) }
        repeat(10) { endpoint.accept(.9f) }
        assertEquals(10 * 512, endpoint.speechStart)
        repeat(20) { endpoint.accept(.1f) } // 640 ms: not an end-of-speech yet.
        assertFalse(endpoint.complete)
        endpoint.accept(.8f)
        repeat(46) { endpoint.accept(.1f) }
        assertFalse(endpoint.complete)
        endpoint.accept(.1f)
        assertTrue(endpoint.complete)
        assertEquals(0, endpoint.firstSample)
    }
    @Test fun numericNormalizationHandlesItalianCivicSuffixesAndPreservesNames() {
        for ((spoken, expected) in mapOf(
            "trentaquattro" to "34",
            "centoventitré" to "123",
            "trentaquattro barra due" to "34/2",
            "Via Roma civico trentaquattro barra due a Nuoro" to "Via Roma, 34/2 a Nuoro",
            "Via Roma civico trentaquattro lettera B a Nuoro" to "Via Roma, 34B a Nuoro",
            "Via Roma civico trentaquattro b" to "Via Roma, 34B",
            "Via Roma civico trentaquattro a Nuoro" to "Via Roma, 34 a Nuoro",
            "Via dei Mille, trentaquattro barra due, Trapani" to "Via dei Mille, 34/2, Trapani",
            "Piazza Quattro Novembre" to "Piazza Quattro Novembre",
            "Via Ventiquattro Maggio a Roma" to "Via Ventiquattro Maggio a Roma",
            "Bar Tre Bicchieri" to "Bar Tre Bicchieri",
            "Tre Case" to "Tre Case",
        )) assertEquals(expected, ItalianVoiceQuery.normalize(spoken))
    }

    @Test fun noiseDoesNotExtendInitialTimeoutAndCaptureStopsAtThirtySeconds() {
        val noSpeech = SpeechEndpoint(VoiceTiming())
        repeat(249) { noSpeech.accept(if (it % 2 == 0) .7f else .3f) }
        assertThrows(VoiceFailure::class.java) { noSpeech.accept(.2f) }
        assertEquals(8000 * 16, noSpeech.samples)

        val recording = SpeechEndpoint(VoiceTiming())
        repeat(937) { recording.accept(.9f) }
        assertFalse(recording.complete)
        recording.accept(.9f)
        assertTrue(recording.complete)
        assertEquals(30000 * 16, recording.lastSample)
    }
    @Test fun resamplingMaintainsTimeAndRejectsAliasFrequenciesAcrossIrregularReads() {
        for (rate in listOf(16000, 44100, 48000)) {
            fun converted(frequency: Double, chunks: Int): FloatArray {
                val pcm = ShortArray(rate) { (12000 * sin(2 * PI * frequency * it / rate)).toInt().toShort() }
                val converter = PcmResampler(rate)
                return pcm.toList().chunked(chunks).flatMap { converter.accept(it.toShortArray(), it.size).toList() }.toFloatArray()
            }
            val a = converted(1000.0, 137)
            val b = converted(1000.0, 1024)
            assertArrayEquals(a, b, .00001f)
            assertTrue(a.size in 15980..16000)
            val rms = sqrt(a.drop(100).map { it * it.toDouble() }.average())
            assertTrue(rms > .2)
            if (rate > 16000) {
                val high = converted(12000.0, 137)
                assertTrue(sqrt(high.drop(100).map { it * it.toDouble() }.average()) < .02)
            }
        }
    }
    @Test fun modelDownloadVerifiesEachFileAndResumesOnlyVerifiedFiles() {
        val root = Files.createTempDirectory("voice-test").toFile()
        try {
            val content = "fixture".toByteArray()
            val sha = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
            val names = listOf("model.int8.onnx", "tokens.txt", "vad.onnx")
            val spec = VoiceModelSpec("test", names[0], names[1], names[2],
                names.map { ModelAsset(it, "https://example.test/$it", content.size.toLong(), sha) })
            var calls = 0
            var corrupt = false
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                calls++
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body((if (corrupt) "broken!" else "fixture").toResponseBody()).build()
            }.build()
            val models = VoiceModels(root, spec, client)
            val legacy = File(root, VoiceModelCatalog.LEGACY_ID).apply { mkdir() }
            val oldModel = File(legacy, "base-encoder.int8.onnx").apply { writeText("old") }
            assertTrue(models.hasLegacyModel())
            assertFalse(models.valid(VoiceCancellation()))
            corrupt = true
            assertThrows(VoiceFailure::class.java) { models.install(VoiceCancellation()) {} }
            assertEquals("old", oldModel.readText())
            calls = 0
            corrupt = false
            models.install(VoiceCancellation()) {}
            assertEquals(3, calls)
            assertFalse(models.hasLegacyModel())
            assertTrue(models.valid(VoiceCancellation()))
            models.install(VoiceCancellation()) {}
            assertEquals(3, calls)
            models.file(names[0]).writeText("broken!")
            assertFalse(models.valid(VoiceCancellation()))
            corrupt = true
            assertThrows(VoiceFailure::class.java) { models.install(VoiceCancellation()) {} }
            assertFalse(File(models.directory, names[0] + ".part").exists())
            val token = VoiceCancellation().apply { cancel() }
            assertThrows(VoiceCancelled::class.java) { models.valid(token) }
            models.remove()
            assertFalse(models.directory.exists())
            corrupt = false
            val duringDownload = VoiceCancellation()
            assertThrows(VoiceCancelled::class.java) {
                models.install(duringDownload) { duringDownload.cancel() }
            }
            assertFalse(models.file(names[0]).exists())
            assertFalse(File(models.directory, names[0] + ".part").exists())
        } finally { root.deleteRecursively() }
    }
}
