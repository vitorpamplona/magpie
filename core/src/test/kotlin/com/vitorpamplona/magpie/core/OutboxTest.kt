/*
 * Copyright (c) 2026 Vitor Pamplona
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of
 * this software and associated documentation files (the "Software"), to deal in
 * the Software without restriction, including without limitation the rights to use,
 * copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the
 * Software, and to permit persons to whom the Software is furnished to do so,
 * subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS
 * FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN
 * AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION
 * WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package com.vitorpamplona.magpie.core

import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsParameters
import com.sun.net.httpserver.HttpsServer
import com.vitorpamplona.magpie.bridge.EngineConfig
import com.vitorpamplona.magpie.core.engine.Http
import com.vitorpamplona.magpie.core.publish.ListSettings
import com.vitorpamplona.magpie.core.publish.PublishSettings
import com.vitorpamplona.magpie.core.publish.ReleaseKeyCheck
import com.vitorpamplona.magpie.core.resolve.HttpNip05Resolver
import com.vitorpamplona.magpie.core.resolve.RelayHints
import com.vitorpamplona.magpie.spec.MagpieSpec
import com.vitorpamplona.magpie.testkit.FakeMavenRepo
import com.vitorpamplona.magpie.testkit.InMemoryRelay
import com.vitorpamplona.magpie.testkit.TestIdentity
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The outbox model: a key's events live on its own relays. Index relays only say where those
 * are (its kind 10002), and a vouching domain's nostr.json can say it too.
 */
class OutboxTest {
    private val world = MagpieWorld()
    private val alice = TestIdentity.ALICE

    /** Alice's own relay; [MagpieWorld.relay] plays the index relay. */
    private val outbox = InMemoryRelay()

    /** nostr.json for example.com, listing alice as releases@ with [nip05Relays]. */
    private var nip05Relays: List<String> = emptyList()
    private val nip05 =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val body =
                    if (ex.requestURI.path.startsWith("/example.com/")) {
                        val relays = nip05Relays.joinToString(",") { "\"$it\"" }
                        "{\"names\":{\"releases\":\"${alice.pubKey}\"},\"relays\":{\"${alice.pubKey}\":[$relays]}}"
                    } else {
                        null
                    }
                if (body == null) {
                    ex.sendResponseHeaders(404, -1)
                } else {
                    val bytes = body.toByteArray()
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                ex.close()
            }
            start()
        }
    private val nip05Base = "http://127.0.0.1:${nip05.address.port}/{domain}"

    @AfterTest
    fun tearDown() {
        nip05.stop(0)
        outbox.close()
        world.close()
    }

    private fun serverList() = alice.sign(EventTemplate<Event>(1000, MagpieSpec.KIND_BLOSSOM_SERVERS, arrayOf(arrayOf("server", world.blossom.url)), ""))

    private fun relayList(vararg relays: String) = alice.sign(EventTemplate<Event>(1000, MagpieSpec.KIND_RELAY_LIST, relays.map { arrayOf("r", it) }.toTypedArray(), ""))

    private fun releasesOn(relay: InMemoryRelay) = relay.query(Filter(kinds = listOf(MagpieSpec.KIND_RELEASE))).size

    private val jar = "com/example/lib-jvm/1.0.0/lib-jvm-1.0.0.jar"

    @Test
    fun releasesLiveOnThePublishersWriteRelaysAndResolveFromThere() {
        // The index relay knows only where alice's relays are; everything else is on her own relay.
        world.relay.add(relayList(outbox.url))
        outbox.add(serverList(), relayList(outbox.url))
        val repo = FakeMavenRepo(world.dir("repo")).publish("1.0.0")

        world.publish(alice, repo.dir, "1.0.0")
        assertEquals(1, releasesOn(outbox), "the release goes to alice's write relay")
        assertEquals(0, releasesOn(world.relay), "not to the index relay")

        world.stack(alice).use { stack ->
            assertContentEquals(File(repo.dir, jar).readBytes(), stack.get(jar).bytes())
        }
    }

    @Test
    fun aDomainsNostrJsonRelaysAreEnoughWithoutIndexRelays() {
        nip05Relays = listOf(outbox.url)
        outbox.add(serverList())
        val repo = FakeMavenRepo(world.dir("repo")).publish("1.0.0")

        val (publisher, _) = world.publisher(alice, keyCheck = ReleaseKeyCheck(HttpNip05Resolver(Http.client(), nip05Base)))
        runBlocking { publisher.publish(PublishSettings(repo.dir, "com.example", "1.0.0", "lib", indexRelays = emptyList())) }
        assertEquals(1, releasesOn(outbox))

        val config =
            mapOf(
                EngineConfig.INDEX_RELAYS to "",
                EngineConfig.NIP05_BASE_URL to nip05Base,
            )
        world.stack(alice, pin = "domain", extra = config).use { stack ->
            assertContentEquals(File(repo.dir, jar).readBytes(), stack.get(jar).bytes())
        }
    }

    @Test
    fun aPinnedKeyWithNoKnownRelaysFailsWithAHint() {
        world.stack(alice, extra = mapOf(EngineConfig.INDEX_RELAYS to "")).use { stack ->
            assertEquals(502, stack.get(jar).status)
        }
        assertTrue(world.log.lines.any { "No relays known for ${alice.npub}" in it && "indexRelays" in it }, world.log.lines.joinToString("\n"))
    }

    @Test
    fun aDomainsRelaysAreRememberedForDaemonsThatTakeTheKeyFromTheLock() {
        val dir = world.dir("hints")
        RelayHints(dir).put(alice.pubKey, listOf(outbox.url, "https://not-a-relay.example", outbox.url))
        assertEquals(listOf(outbox.url), RelayHints(dir)[alice.pubKey])
    }

    @Test
    fun anEmptyRelayUpdateRevokesMemoryAndDiskHintsAcrossRestart() {
        val dir = world.dir("revoked-hints")
        val hints = RelayHints(dir)
        hints.put(alice.pubKey, listOf(outbox.url))
        val persisted = File(dir, "${alice.pubKey}.txt")
        assertTrue(persisted.readText().isNotBlank())

        hints.put(alice.pubKey, emptyList())

        assertEquals(emptyList(), hints[alice.pubKey])
        assertTrue(persisted.isFile)
        assertEquals("", persisted.readText())
        assertEquals(emptyList(), RelayHints(dir)[alice.pubKey])
    }

    @Test
    fun createRelayListPublishesToTheIndexRelays() {
        val (publisher, _) = world.publisher(alice)
        runBlocking { publisher.createRelayList(listOf(outbox.url), ListSettings(null, listOf(world.relay.url))) }
        val lists = world.relay.query(Filter(kinds = listOf(MagpieSpec.KIND_RELAY_LIST), authors = listOf(alice.pubKey)))
        assertEquals(
            listOf(outbox.url),
            lists
                .single()
                .tags
                .filter { it[0] == "r" }
                .map { it[1] },
        )
        assertEquals(1, outbox.query(Filter(kinds = listOf(MagpieSpec.KIND_RELAY_LIST))).size, "and to the relays it lists")
    }

    @Test
    fun aRelayWithAnExpiredCertificateDoesNotHideTheOthers() {
        world.relay.add(serverList(), relayList(world.relay.url))
        val repo = FakeMavenRepo(world.dir("repo")).publish("1.0.0")
        world.publish(alice, repo.dir, "1.0.0")
        ExpiredTlsServer(world.dir("tls")).use { expired ->
            nip05Relays = listOf(expired.url, world.relay.url)
            val config = mapOf(EngineConfig.INDEX_RELAYS to "", EngineConfig.NIP05_BASE_URL to nip05Base)
            world.stack(alice, pin = "domain", extra = config).use { stack ->
                assertContentEquals(File(repo.dir, jar).readBytes(), stack.get(jar).bytes())
            }
            assertTrue(expired.connections.get() > 0, "the expired relay was dialed")
        }
    }

    @Test
    fun anIndexRelayFindsTheOtherCopiesWhenTheDomainsOnlyRelayHasAnExpiredCertificate() {
        val index = InMemoryRelay()
        try {
            ExpiredTlsServer(world.dir("tls")).use { expired ->
                // The domain names only the broken relay; the list naming the healthy one is on the index relay.
                nip05Relays = listOf(expired.url)
                index.add(relayList(expired.url, outbox.url))
                outbox.add(serverList(), relayList(outbox.url))
                val repo = FakeMavenRepo(world.dir("repo")).publish("1.0.0")
                world.publish(alice, repo.dir, "1.0.0") { copy(indexRelays = listOf(outbox.url)) }

                val noIndex = mapOf(EngineConfig.INDEX_RELAYS to "", EngineConfig.NIP05_BASE_URL to nip05Base)
                world.stack(alice, cache = world.dir("cold"), pin = "domain", extra = noIndex).use { stack ->
                    assertEquals(502, stack.get(jar).status, "nothing says where the other copies are")
                }
                val error = world.log.lines.single { "Magpie failed on" in it }
                assertTrue(expired.url + ": " in error && "indexRelays" in error, "names the relay, why, and the fix: $error")
                assertTrue("PKIX" in error || "certificate" in error, "says it's the certificate: $error")
                world.stack(alice, pin = "domain", extra = noIndex + (EngineConfig.INDEX_RELAYS to index.url)).use { stack ->
                    assertContentEquals(File(repo.dir, jar).readBytes(), stack.get(jar).bytes())
                }
            }
        } finally {
            index.close()
        }
    }
}

/** A `wss://` address whose certificate expired in 2021 (self-signed): every handshake with it fails. */
private class ExpiredTlsServer(
    dir: File,
) : AutoCloseable {
    val connections = AtomicInteger()
    private val server: HttpsServer

    init {
        val password = "changeit"
        val store = File(dir, "expired.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val process =
            ProcessBuilder(
                listOf(keytool, "-genkeypair", "-alias", "relay", "-keyalg", "EC", "-dname", "CN=127.0.0.1", "-ext", "san=ip:127.0.0.1") +
                    listOf("-startdate", "2020/01/01", "-validity", "365", "-storetype", "PKCS12", "-keystore", store.path, "-storepass", password),
            ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { output }
        val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, password.toCharArray()) } }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password.toCharArray()) }
        val tls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        server =
            HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                httpsConfigurator =
                    object : HttpsConfigurator(tls) {
                        override fun configure(params: HttpsParameters) {
                            connections.incrementAndGet()
                            super.configure(params)
                        }
                    }
                start()
            }
    }

    // Not localhost: that can also mean ::1, where nothing listens and the refusal hides the certificate error.
    val url: String = "wss://127.0.0.1:${server.address.port}/"

    override fun close() = server.stop(0)
}
