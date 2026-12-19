package app.nuta.musicbrainz

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Testy parsera odpowiedzi MusicBrainz. Dane wejściowe to **prawdziwe** odpowiedzi
 * `ws/2/recording/` (pobrane curlem, przycięte do pól, które parser czyta) — sztuczny JSON
 * nie sprawdziłby tego, co realnie psuło apkę: brakujących pól i jawnych JSON-owych null-i.
 */
class MusicBrainzRepositoryTest {
    /** Prawdziwa odpowiedź na zapytanie "Scream Ice MC" — drugi wpis ma `length: null`. */
    private val realResponse = """
        {
          "recordings": [
            {
              "id": "d63e776f-d7cf-4bf9-b50f-0465c90265df",
              "title": "ICE SCREAM!",
              "length": 336226,
              "artist-credit": [
                { "artist": { "id": "fe823c4b-8e98-418c-b7c3-2fc0f408d75c", "name": "Sha' Cho Mouse" } }
              ]
            },
            {
              "id": "1d0cbb61-ea66-4454-bb1a-4adef59d964e",
              "title": "Ice Scream",
              "length": null,
              "artist-credit": [
                { "artist": { "id": "511f9ced-532b-4bda-8749-e68ffbe1ab8e", "name": "Warum Joe" } }
              ]
            }
          ]
        }
    """.trimIndent()

    @Test
    fun parsesRealSearchResponse() {
        val tracks = MusicBrainzRepository.parseRecordings(realResponse)
        assertEquals(2, tracks.size)
        val first = tracks[0]
        assertEquals("d63e776f-d7cf-4bf9-b50f-0465c90265df", first.id)
        assertEquals("ICE SCREAM!", first.title)
        assertEquals(listOf("Sha' Cho Mouse"), first.artists)
        assertEquals(336226L, first.durationMs)
        assertEquals("fe823c4b-8e98-418c-b7c3-2fc0f408d75c", first.artistMbid)
    }

    @Test
    fun explicitNullLengthBecomesZeroInsteadOfCrashing() {
        // To był realny błąd: `length: null` (nie brak pola) w wynikach wyszukiwania dawał
        // durationMs=0, a odtwarzacz klampował pozycję do zera — pasek przewijania stale wracał
        // na początek. Sam parser musi to znieść bez wyjątku.
        val tracks = MusicBrainzRepository.parseRecordings(realResponse)
        assertEquals(0L, tracks[1].durationMs)
        assertEquals("Ice Scream", tracks[1].title)
    }

    @Test
    fun blankAndMalformedBodiesYieldEmptyList() {
        // Puste ciało realnie przychodzi (odpowiedzi 204/przerwane połączenie) i wcześniej
        // wysypywało parsowanie: "unexpected end of the input".
        assertTrue(MusicBrainzRepository.parseRecordings("").isEmpty())
        assertTrue(MusicBrainzRepository.parseRecordings("   ").isEmpty())
        assertTrue(MusicBrainzRepository.parseRecordings("not json at all").isEmpty())
        assertTrue(MusicBrainzRepository.parseRecordings("""{"error":"rate limited"}""").isEmpty())
        // Poprawny JSON, ale tablica zamiast obiektu — też nie może rzucić.
        assertTrue(MusicBrainzRepository.parseRecordings("""["a","b"]""").isEmpty())
    }

    @Test
    fun skipsEntriesMissingIdOrTitle() {
        val body = """
            {"recordings":[
              {"title":"Bez id","length":1000},
              {"id":"11111111-1111-1111-1111-111111111111","length":2000},
              {"id":"22222222-2222-2222-2222-222222222222","title":"Kompletny","length":3000}
            ]}
        """.trimIndent()
        val tracks = MusicBrainzRepository.parseRecordings(body)
        assertEquals(1, tracks.size)
        assertEquals("Kompletny", tracks[0].title)
    }

    @Test
    fun toleratesMissingOrNullArtistCredit() {
        val body = """
            {"recordings":[
              {"id":"33333333-3333-3333-3333-333333333333","title":"Bez artystow","length":1000},
              {"id":"44444444-4444-4444-4444-444444444444","title":"Null credit","length":1000,"artist-credit":null},
              {"id":"55555555-5555-5555-5555-555555555555","title":"Pusty credit","length":1000,"artist-credit":[]}
            ]}
        """.trimIndent()
        val tracks = MusicBrainzRepository.parseRecordings(body)
        assertEquals(3, tracks.size)
        tracks.forEach {
            assertTrue(it.artists.isEmpty(), "brak artysty powinien dać pustą listę, było ${it.artists}")
            assertNull(it.artistMbid)
        }
    }

    @Test
    fun buildsFieldedQueryRequiringEveryWord() {
        // Surowy tekst w `query=` dawał katastrofalne wyniki: dla "Haddaway What Is Love"
        // 2,2 mln trafień, na czele covery, a oryginał poza top 25. Każde słowo musi trafić
        // w tytuł ALBO w wykonawcę — bez zgadywania, które słowo jest czym.
        val built = MusicBrainzRepository.buildLuceneQuery("Haddaway What Is Love")
        assertEquals(
            """((recording:Haddaway^4 OR recording:Haddaway*) OR (artistname:Haddaway^4 OR artistname:Haddaway*)) AND """ +
                """((recording:What^4 OR recording:What*) OR (artistname:What^4 OR artistname:What*)) AND """ +
                """((recording:Is^4 OR recording:Is*) OR (artistname:Is^4 OR artistname:Is*)) AND """ +
                """((recording:Love^4 OR recording:Love*) OR (artistname:Love^4 OR artistname:Love*))""",
            built,
        )
    }

    @Test
    fun usesPrefixWildcardForPlainWords() {
        // Regresja 19.09.2026: użytkownik wpisujący fragment słowa w trakcie pisania (np.
        // "unbe" zanim doklepie "Unbelievable") widział przypadkowe trafienia zamiast
        // prawdziwego utworu. Cytowana fraza `"unbe"` szuka DOKŁADNEGO tokenu — zweryfikowane
        // curlem: dało 14 przypadkowych trafień z tytułem dosłownie "Unbe". Wildcard `unbe*`
        // (bez cudzysłowu) dał 3535 trafień z "Unbelievers"/"Unbelievable Truth" na czele.
        assertEquals(
            """(recording:unbe* OR artistname:unbe*)""",
            MusicBrainzRepository.buildLuceneQuery("unbe"),
        )
    }

    @Test
    fun exactWordOutranksPrefixMatch() {
        // Regresja 25.09.2026: "pet shop boys sin" nie pokazywało "It's a Sin" na górze —
        // `sin*` łapało też "Single", a Lucene daje wszystkim trafieniom prefiksowym ten sam
        // wynik, więc kolejność była przypadkowa. Dokładne słowo musi dostać premię.
        val built = requireNotNull(MusicBrainzRepository.buildLuceneQuery("pet shop boys sin"))
        assertTrue("recording:sin^4" in built, built)
        assertTrue("recording:sin*" in built, "prefiks musi zostać dla niedokończonych słów: $built")
        // Pojedyncze słowo to zwykle niedokończone pisanie — premia wyniosłaby na górę utwory
        // zatytułowane dosłownie "Unbe" zamiast "Unbelievable" (błąd z 19.09.2026).
        assertTrue("^" !in requireNotNull(MusicBrainzRepository.buildLuceneQuery("unbe")))
    }

    @Test
    fun wildcardWorksForWordsWithPolishDiacritics() {
        // \w w Kotlinie/JVM jest Unicode-aware — "światła" (z ogonkiem) też kwalifikuje się
        // do wildcarda, nie tylko czysty ASCII. Ważne, bo to częsty przypadek w tym projekcie
        // (użytkownicy piszą polskie tytuły), a błędna klasyfikacja cichcem cofnęłaby ich do
        // wolniejszego dopasowania dokładnego bez żadnego widocznego objawu w testach ASCII-only.
        assertEquals(
            """(recording:światła* OR artistname:światła*)""",
            MusicBrainzRepository.buildLuceneQuery("światła"),
        )
    }

    @Test
    fun fallsBackToQuotedPhraseForWordsWithSpecialCharacters() {
        // Wildcard łamie się na słowach ze znakami specjalnymi Lucene — zweryfikowane curlem:
        // "AC\/DC*" (escapowany slash + wildcard) dał 0 wyników, mimo że sam escape bez
        // wildcarda i sam wildcard bez znaków specjalnych działają osobno. Dlatego takie
        // słowa zostają przy cytowanej frazie — zachowanie sprzed tej zmiany, nadal poprawne.
        assertEquals(
            """(recording:"AC/DC" OR artistname:"AC/DC")""",
            MusicBrainzRepository.buildLuceneQuery("AC/DC"),
        )
    }

    @Test
    fun quotingNeutralizesLuceneMetacharacters() {
        // "AC/DC" musi przejść w całości: wcześniejsza próba wycinania znaków specjalnych
        // rozbijała je na osobne słowa i psuła składnię zapytania.
        val built = MusicBrainzRepository.buildLuceneQuery("AC/DC Thunderstruck")
        requireNotNull(built)
        assertTrue(built.contains("""recording:"AC/DC""""), built)
        // Cudzysłów i backslash muszą zniknąć — inaczej zamknęłyby frazę w środku.
        val messy = MusicBrainzRepository.buildLuceneQuery("a\"b c\\d")
        requireNotNull(messy)
        assertTrue(!messy.contains('\\'), messy)
        assertTrue(!messy.contains("\"b\""), messy)
        // Dwa słowa na wejściu ("a\"b" i "c\\d") dają dwie klauzule.
        assertEquals(2, messy.split(" AND ").size, messy)
    }

    @Test
    fun blankQueryBuildsNothing() {
        assertNull(MusicBrainzRepository.buildLuceneQuery(""))
        assertNull(MusicBrainzRepository.buildLuceneQuery("   "))
        // Same znaki, które usuwamy — nie zostaje żadne słowo do wyszukania.
        assertNull(MusicBrainzRepository.buildLuceneQuery(" \" \\ "))
    }

    @Test
    fun titlesOnlyQuerySearchesRecordingField() {
        // Checkbox „tylko Utwory”: bez artistname, inaczej zespół „Red Right Hand”
        // wygrywa rankingiem z utworami o tym tytule (curl 19.12.2026).
        assertEquals(
            "(recording:red^4 OR recording:red*) AND (recording:right^4 OR recording:right*) AND (recording:hand^4 OR recording:hand*)",
            MusicBrainzRepository.buildLuceneQuery("red right hand", titlesOnly = true),
        )
        assertTrue("artistname" !in requireNotNull(MusicBrainzRepository.buildLuceneQuery("red right hand", titlesOnly = true)))
        assertTrue("artistname" in requireNotNull(MusicBrainzRepository.buildLuceneQuery("red right hand")))
    }

    @Test
    fun parsesRealArtistSearchResponse() {
        // Prawdziwa odpowiedź ws/2/artist dla zapytania o Haddawaya.
        val body = """
            {"count":1,"artists":[
              {"id":"6508cf1d-4da2-4d71-81ec-0e072338991f","name":"Haddaway","score":100}
            ]}
        """.trimIndent()
        val artists = MusicBrainzRepository.parseArtists(body)
        assertEquals(1, artists.size)
        assertEquals("6508cf1d-4da2-4d71-81ec-0e072338991f", artists[0].id)
        assertEquals("Haddaway", artists[0].name)
        // MusicBrainz nie daje zdjęć w tym endpoincie — UI rysuje kafelkę z literą.
        assertNull(artists[0].imageUrl)
    }

    @Test
    fun artistParserSkipsIncompleteEntriesAndBadBodies() {
        val body = """
            {"artists":[
              {"name":"Bez id"},
              {"id":"6508cf1d-4da2-4d71-81ec-0e072338991f"},
              {"id":"11111111-1111-1111-1111-111111111111","name":"Dobry"}
            ]}
        """.trimIndent()
        assertEquals(listOf("Dobry"), MusicBrainzRepository.parseArtists(body).map { it.name })
        assertTrue(MusicBrainzRepository.parseArtists("").isEmpty())
        assertTrue(MusicBrainzRepository.parseArtists("nie json").isEmpty())
        assertTrue(MusicBrainzRepository.parseArtists("""{"error":"rate limited"}""").isEmpty())
    }

    @Test
    fun buildsArtistQueryOverNameAndAlias() {
        // Alias łapie warianty pisowni, np. gdy katalog trzyma inną formę nazwy.
        assertEquals(
            """((artist:Sigur^4 OR artist:Sigur*) OR (alias:Sigur^4 OR alias:Sigur*)) AND ((artist:Ros^4 OR artist:Ros*) OR (alias:Ros^4 OR alias:Ros*))""",
            MusicBrainzRepository.buildArtistQuery("Sigur Ros"),
        )
        assertNull(MusicBrainzRepository.buildArtistQuery("   "))
    }

    @Test
    fun recognizesHttp503FromHttpGetExceptionMessage() {
        // Regresja 12.09.2026: użytkownik zobaczył w UI "HTTP 503: {"error": "The MusicBrainz
        // web server is currently busy..."}" po wyszukaniu "because" z filtrami Utwory+Wykonawcy
        // włączonymi — czyli search() strzelał dwoma żądaniami (recording + artist) do
        // musicbrainz.org bez żadnego odstępu. Zweryfikowane curlem: dwa żądania bez odstępu
        // dają 503 niezawodnie; httpGet rzuca zwykły wyjątek w formacie "HTTP $status: $body"
        // (patrz HttpFetch.android.kt/desktop.kt), więc rozpoznanie jest po treści komunikatu.
        assertTrue(MusicBrainzRepository.isHttp503(RuntimeException(
            """HTTP 503: {"error": "The MusicBrainz web server is currently busy. Please try again later."}""",
        )))
        assertTrue(!MusicBrainzRepository.isHttp503(RuntimeException("HTTP 500: internal error")))
        assertTrue(!MusicBrainzRepository.isHttp503(RuntimeException("Unable to resolve host")))
        assertTrue(!MusicBrainzRepository.isHttp503(RuntimeException(null as String?)))
    }
}
