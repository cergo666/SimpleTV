package io.mediacast.simpletv.data

import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PlaylistRepositoryTest {
    @Test
    fun bundledChannelOrderAndResolution() =
        runBlocking {
            val dir = Files.createTempDirectory("simpletv-channel-order-").toFile()
            try {
                val settings = Settings(JsonSettingsStore(File(dir, "settings.json")))
                val assets = File("../desktop/assets")
                val repo = PlaylistRepository(dir, settings, assetStreamResolver = { path -> File(assets, path).inputStream() })
                val list = ChannelArranger.arrange(repo.loadMerged(), ChannelArranger.Options(true, true, true))
                assertEquals("Россия 1 HD", list[1].name)
                assertEquals("Матч! HD", list[2].name)
                assertEquals(1, list.count { it.name in setOf("UDAR HD", "УДАР HD") })
                assertEquals("Кино", list.single { it.name == "FilmBox" }.group)
                assertEquals(2, list[1].variants.count { it.sourceId == "wink" })
                assertEquals(2, list[2].variants.count { it.sourceId == "wink" })
                assertTrue(list[1].variants.none { "/CH_RUSSIA1/" in it.url })
                assertTrue(list[2].variants.none { "/CH_MATCHTV/" in it.url })
                assertTrue(list.none { it.key in setOf("матч тв", "матч", "матч hd отт") })
                assertTrue(list[19].name.startsWith("МУЗ-ТВ", ignoreCase = true))
                val rest = list.drop(20)
                val sports = rest.takeWhile { it.group.startsWith("Спорт") }
                val movies = rest.drop(sports.size).takeWhile { it.group == "Кино" }
                assertTrue(sports.size > 10 && movies.size > 30)
                assertEquals(sports, rest.filter { it.group.startsWith("Спорт") })
                assertEquals(movies, rest.filter { it.group == "Кино" })
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun onlineSnapshotAddsChannelsAndArchiveWithoutReplacingBundledMetadata() =
        runBlocking {
            val dir = Files.createTempDirectory("simpletv-playlist-merge-").toFile()
            try {
                val settings = Settings(JsonSettingsStore(File(dir, "settings.json")))
                settings.sources = Defaults.sources.map { it.copy(enabled = it.id == "beeline") }
                val url = "https://example.invalid/channel495.isml/manifest.mpd"
                val bundled =
                    "#EXTM3U\n#EXTINF:-1 tvg-id=\"fixture\" tvg-logo=\"https://example.invalid/logo.png\",Россия К HD\n$url\n" +
                        "#EXTINF:-1,Bundled Only\nhttps://example.invalid/local.mpd\n"
                val assetResolver: (String) -> java.io.InputStream? = { path ->
                    bundled.byteInputStream().takeIf { path == "playlists/beeline.m3u" }
                }
                val repo = PlaylistRepository(dir, settings, assetStreamResolver = assetResolver)
                val update =
                    File(dir, "online.m3u").apply {
                        writeText(
                            "#EXTM3U\n#EXTINF:-1 catchup-days=\"2\",Россия К\n$url\n" +
                                "#EXTINF:-1,Online Only\nhttps://example.invalid/online.mpd\n",
                        )
                    }
                val source = settings.sources.first()
                val fixture = source.copy(urls = listOf(source.urls.first(), update.absolutePath))
                assertTrue(repo.needsBundledUpdate())
                assertEquals(2, repo.loadMerged().size)
                val published = 1_798_761_600_000L
                assertTrue(!repo.needsBundledUpdate(published + 1))
                assertTrue(repo.needsBundledUpdate(published + 7 * 86_400_000L))
                repo.refreshOne(fixture) {}
                val merged = repo.loadMerged()
                assertEquals(3, merged.size)
                val culture = merged.single { it.key == "россия к" }
                assertEquals("Россия К HD", culture.name)
                assertEquals("fixture", culture.tvgId)
                assertEquals("https://example.invalid/logo.png", culture.logo)
                assertEquals(
                    2.0,
                    culture.variants
                        .single()
                        .catchup
                        ?.days,
                )

                update.writeText("<html>unavailable</html>")
                assertFailsWith<IllegalStateException> { repo.refreshOne(fixture) {} }
                val reopened = PlaylistRepository(dir, settings, assetStreamResolver = assetResolver)
                assertEquals(merged, reopened.loadMerged())
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun bundledUpdateReplacesThePreviousCultureVariantAndKeepsItsKey() =
        runBlocking {
            val dir = Files.createTempDirectory("simpletv-playlist-test-").toFile()
            try {
                val settings = Settings(JsonSettingsStore(File(dir, "settings.json")))
                val custom = SourceConfig("custom", "Custom", listOf("https://example.invalid/list.m3u"))
                val retired = SourceConfig("tricolor", "Триколор", emptyList(), builtIn = true)
                settings.sources = Defaults.sources.map { if (it.id == "smotrim") it.copy(enabled = true) else it } + retired + custom
                assertEquals(Defaults.sources.map { it.id } + "custom", settings.sources.map { it.id })

                val repo =
                    PlaylistRepository(dir, settings, assetStreamResolver = { path ->
                        when (path) {
                            "playlists/wink.m3u" -> "#EXTM3U\n#EXTINF:-1 group-title=\"Федеральные\",Первый канал\nhttps://example.invalid/one.m3u8\n"
                            "playlists/beeline.m3u" -> "#EXTM3U\n#EXTINF:-1,Россия К HD\nhttps://example.invalid/channel495.isml/manifest.mpd\n#EXTINF:-1 group-title=\"Билайн\",Первый канал\nhttps://example.invalid/one.mpd\n"
                            "playlists/smotrim.m3u" -> "#EXTM3U\n#EXTINF:-1,Россия К HD\nhttps://example.invalid/kultura-hd/index.m3u8\n"
                            else -> null
                        }?.byteInputStream()
                    })
                File(dir, "sources/beeline.json").writeText(
                    """[{"n":"Россия К","g":"","u":"https://old.invalid/kultura","s":"beeline","sn":"Beeline"}]""",
                )

                val channels = repo.loadMerged()
                val culture = channels.single { it.key == "россия к" }
                assertEquals("Россия К HD", culture.name)
                assertEquals(listOf("beeline", "smotrim"), culture.variants.map { it.sourceId })
                assertEquals("https://example.invalid/channel495.isml/manifest.mpd", culture.variants.first().url)
                val first = channels.single { it.key == "первый канал" }
                assertEquals("Федеральные", first.group)
                assertEquals("beeline", first.variants.first().sourceId)
            } finally {
                dir.deleteRecursively()
            }
        }
}
