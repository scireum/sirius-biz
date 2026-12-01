/*
 * Made with all the love in the world
 * by scireum in Stuttgart, Germany
 *
 * Copyright by scireum GmbH
 * https://www.scireum.de - info@scireum.de
 */

package sirius.biz.locks

import org.graalvm.polyglot.Context
import org.graalvm.polyglot.Source
import org.graalvm.polyglot.Value
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Verifies the client of [EditLeases] (<tt>/assets/scripts/edit-lease.js</tt>) in a simulated browser.
 *
 * The script runs in GraalJS. Timers and <tt>Date.now()</tt> follow a fake clock moved by [Browser.advance], and the
 * lease endpoint is replaced by a fake whose requests stay pending until a test answers or fails them, in order. As
 * GraalJS settles all promises whenever a call from Kotlin returns, every step can be asserted right away.
 */
class EditLeaseClientTest {

    private lateinit var browser: Browser

    @AfterEach
    fun closeBrowser() {
        browser.close()
    }

    @Test
    fun `httpApi posts the action, the editor session and the extra parameters`() {
        browser = Browser()

        browser.js("httpApi = sirius.editLease.httpApi('/editor/lease', {CSRFToken: 'token'}, 'session-1')")
        browser.js("result = track(httpApi.request('heartbeat'))")

        assertEquals("resolved", browser.string("result.state"))
        assertEquals("/editor/lease", browser.string("fetches[0].url"))
        assertEquals("POST", browser.string("fetches[0].method"))
        assertEquals("CSRFToken=token&action=heartbeat&editorSession=session-1", browser.string("fetches[0].body"))
    }

    @Test
    fun `httpApi aborts hung requests, waiting longer for acquire and takeover`() {
        browser = Browser()

        browser.js("httpApi = sirius.editLease.httpApi('/editor/lease', {}, 'session-1')")
        browser.js("['heartbeat', 'release', 'acquire', 'takeover'].forEach(action => httpApi.request(action))")

        assertTrue(browser.bool("fetches.every(fetch => fetch.signal)"), "every request must be abortable")
        assertEquals("15000,15000,60000,60000", browser.string("abortTimeouts.join()"))
        assertEquals("false,true,false,false", browser.string("fetches.map(fetch => fetch.keepalive).join()"))
    }

    @Test
    fun `httpApi works in browsers without AbortSignal timeout`() {
        browser = Browser()
        browser.js("delete AbortSignal.timeout")

        browser.js("result = track(sirius.editLease.httpApi('/editor/lease', {}, 'session-1').request('heartbeat'))")

        assertEquals("resolved", browser.string("result.state"))
        assertTrue(browser.bool("fetches[0].signal === undefined"))
    }

    @Test
    fun `httpApi rejects on an HTTP error`() {
        browser = Browser()
        browser.js("response = {ok: false, status: 403}")

        browser.js("result = track(sirius.editLease.httpApi('/editor/lease', {}, 'session-1').request('heartbeat'))")

        assertEquals("rejected", browser.string("result.state"))
        assertTrue(browser.string("result.error").contains("HTTP 403"))
    }

    @Test
    fun `httpApi releases via a beacon`() {
        browser = Browser()

        browser.js("sirius.editLease.httpApi('/editor/lease', {CSRFToken: 'token'}, 'session-1').releaseOnUnload()")

        assertEquals("/editor/lease", browser.string("beacons[0].url"))
        assertEquals("CSRFToken=token&action=release&editorSession=session-1", browser.string("beacons[0].body"))
    }

    @Test
    fun `httpApi generates a session outside of secure contexts`() {
        browser = Browser(secureContext = false)

        val first = browser.string("sirius.editLease.httpApi('/editor/lease').session")
        val second = browser.string("sirius.editLease.httpApi('/editor/lease').session")

        assertTrue(first.matches(Regex("[0-9a-f]{32}")), "unexpected session $first")
        assertNotEquals(first, second)
    }

    @Test
    fun `create works without options`() {
        browser = Browser()

        browser.js("sirius.editLease.create(createApi())")
    }

    @Test
    fun `heartbeats keep an editing page editing`() {
        browser = Browser()
        browser.startLease()

        repeat(5) {
            browser.js("fire(document, 'keydown')")
            browser.advance(30_000)
            assertEquals("heartbeat", browser.answer("HELD"))
        }

        assertEquals("editing", browser.state())
    }

    @Test
    fun `a missing or sub-second heartbeat interval cannot make the timer spin`() {
        for ((heartbeatSeconds, expectedDelay) in listOf("undefined" to 30_000, "0" to 30_000, "0.2" to 1000)) {
            browser = Browser()
            browser.js("api = createApi(); sirius.editLease.create(api).start(); delays.length = 0")

            browser.answer("{heldByMe: true, heldByOther: false, heartbeatSeconds: $heartbeatSeconds}")

            assertEquals(expectedDelay, browser.js("delays[0]").asInt(), "heartbeatSeconds=$heartbeatSeconds")
            browser.close()
        }
        browser = Browser()
    }

    @Test
    fun `a lease taken over turns the page read-only and reloads`() {
        browser = Browser()
        browser.startLease()

        browser.advance(30_000)
        browser.answer("OTHER")

        assertEquals("readOnly", browser.state())
        assertEquals(1, browser.reloads())
    }

    @Test
    fun `lasting heartbeat failures stop editing once the lease expired for sure`() {
        browser = Browser()
        browser.startLease()

        repeat(2) {
            browser.advance(30_000)
            browser.fail()
        }
        assertEquals("editing", browser.state(), "the server lease is still valid after 60 s")

        browser.advance(30_000)
        browser.fail()
        assertEquals("acquiring", browser.state(), "the server lease expired after 90 s")

        browser.advance(30_000)
        assertEquals("acquire", browser.pending())
        browser.answer("HELD")
        assertEquals("editing", browser.state())
        assertEquals(1, browser.reloads(), "the content must be reloaded once the lease is held again")
    }

    @Test
    fun `a forgotten page stops retrying the acquire during an outage and goes idle`() {
        browser = Browser()
        browser.startLease()

        repeat(25) {
            browser.advance(30_000)
            while (browser.pending().isNotEmpty()) {
                browser.fail()
            }
        }
        assertEquals("idle", browser.state())
        assertTrue(browser.bool("actionsSince(0).includes('release')"), "an acquire may have been granted unseen")

        browser.js("requestsBefore = api.requests.length")
        browser.advanceAnswering(5 * 60_000, "FREE")
        assertFalse(
            browser.bool("actionsSince(requestsBefore).includes('acquire')"),
            "the lease must only be taken back via resume()"
        )
        assertEquals("idle", browser.state())
        assertEquals(0, browser.reloads())
    }

    @Test
    fun `an answer reporting the lease as free is retried instead of offering a takeover`() {
        browser = Browser()
        browser.startLease("FREE")

        assertEquals("acquiring", browser.state())
        assertFalse(browser.bool("lease.isHeldByOther()"), "nobody holds the lease")
        browser.advance(30_000)
        assertEquals("acquire", browser.answer("HELD"))
        assertEquals("editing", browser.state())
        assertEquals(1, browser.reloads(), "the content must be reloaded once the lease is held")
    }

    @Test
    fun `a lease which expired meanwhile is taken back and reloaded`() {
        browser = Browser()
        browser.startLease()

        browser.advance(30_000)
        assertEquals("heartbeat", browser.answer("FREE"))
        assertEquals("acquiring", browser.state())
        assertEquals("acquire", browser.answer("HELD"))

        assertEquals("editing", browser.state())
        assertEquals(1, browser.reloads())
    }

    @Test
    fun `refresh re-checks once for a burst of rejected writes and reloads`() {
        browser = Browser()
        browser.startLease()

        browser.js("recheck = lease.refresh()")
        assertTrue(browser.bool("lease.refresh() === recheck"), "rejections during a re-check must share it")
        assertTrue(browser.bool("lease.isRechecking()"))
        browser.answer("HELD")

        assertEquals("editing", browser.state())
        assertEquals(1, browser.reloads())
        assertFalse(browser.bool("lease.isRechecking()"))
    }

    @Test
    fun `refresh drops the answer of a heartbeat which was in flight when the write was rejected`() {
        browser = Browser()
        browser.startLease()
        browser.advance(30_000)
        assertEquals("heartbeat", browser.pending())

        browser.js("lease.refresh(); changesBefore = changes.length")
        browser.answer("HELD")
        assertFalse(
            browser.bool("changes.slice(changesBefore).includes('editing')"),
            "must not edit while re-checking"
        )

        browser.answer("OTHER")
        assertEquals("readOnly", browser.state())
    }

    @Test
    fun `a failed takeover rejects and keeps polling`() {
        browser = Browser()
        browser.startLease("OTHER")

        browser.js("result = track(lease.takeover())")
        browser.fail()

        assertEquals("rejected", browser.string("result.state"))
        assertEquals("readOnly", browser.state())
        browser.advance(30_000)
        assertEquals("acquire", browser.pending())
    }

    @Test
    fun `a takeover drops the answer of a poll in flight and reloads once`() {
        browser = Browser()
        browser.startLease("OTHER")
        browser.advance(30_000)
        assertEquals("acquire", browser.pending())

        browser.js("lease.takeover()")
        browser.answer("OTHER")
        browser.advance(60_000)
        assertEquals("takeover", browser.pending(), "the poll's answer must not schedule another poll")

        browser.answer("HELD")
        assertEquals("editing", browser.state())
        assertEquals("", browser.pending())
        assertEquals(1, browser.reloads())
    }

    @Test
    fun `a takeover waiting for pending writes is not followed by a poll and reloads once`() {
        browser = Browser()
        browser.startLease("OTHER")

        browser.js("lease.takeover()")
        browser.advance(60_000)
        assertEquals("takeover", browser.pending(), "no poll may be queued behind the pending takeover")

        browser.answer("HELD")
        assertEquals("editing", browser.state())
        assertEquals("", browser.pending())
        assertEquals(1, browser.reloads())
    }

    @Test
    fun `inactivity releases the lease, a failed resume rejects and keeps retrying`() {
        browser = Browser()
        browser.startLease()
        browser.goIdle()
        assertTrue(browser.bool("api.requests.some(request => request.action === 'release')"))

        browser.js("result = track(lease.resume())")
        browser.fail()

        assertEquals("rejected", browser.string("result.state"))
        assertEquals("acquiring", browser.state())
        browser.advance(30_000)
        assertEquals("acquire", browser.pending())
        browser.answer("HELD")
        assertEquals("editing", browser.state())
    }

    @Test
    fun `dispose releases the lease once and stops the heartbeats`() {
        browser = Browser()
        browser.startLease()

        browser.js("lease.dispose(); lease.dispose()")

        assertEquals("release", browser.pending())
        assertEquals(0, browser.js("api.releases").asInt(), "no beacon, which could overtake a later acquire")
        assertEquals(0, browser.js("timers.length").asInt())
    }

    @Test
    fun `starting a running client again drops the answers of requests in flight`() {
        browser = Browser()
        browser.startLease()
        browser.goIdle()
        browser.advance(30_000)
        assertEquals("heartbeat", browser.pending())

        browser.js("lease.start()")
        assertEquals("heartbeat", browser.answer("FREE"))
        browser.advance(30_000)

        assertEquals("acquire", browser.answer("HELD"))
        assertEquals("", browser.pending(), "the answer of the idle check must not schedule a second acquire")
        assertEquals("editing", browser.state())
        assertEquals(0, browser.reloads())
    }

    @Test
    fun `a disposed client stays disposed when the page is restored from the back-forward cache`() {
        browser = Browser()
        browser.startLease()
        browser.js("lease.dispose()")
        assertEquals("release", browser.answer("FREE"))

        browser.js("fire(window, 'pageshow', {persisted: true})")

        assertEquals("", browser.pending(), "a closed editor must not acquire the lease again")
        assertEquals(0, browser.js("timers.length").asInt())
    }

    @Test
    fun `a disposed client can be started again, acquiring only after its release`() {
        browser = Browser()
        browser.startLease()
        browser.js("lease.dispose()")

        browser.js("lease.start()")
        assertEquals("release", browser.answer("FREE"))
        assertEquals("acquire", browser.answer("HELD"))

        assertEquals("editing", browser.state())
        assertEquals(1, browser.js("timers.length").asInt(), "heartbeats must run again")
    }

    @Test
    fun `dispose also frees a lease granted to an acquire which was still in flight`() {
        browser = Browser()
        browser.js("lease = sirius.editLease.create(api = createApi()); lease.start()")
        assertEquals("acquire", browser.pending())
        browser.js("lease.dispose()")

        assertEquals("acquire", browser.answer("HELD"))

        assertEquals("release", browser.pending())
        assertEquals(0, browser.js("api.releases").asInt())
    }

    @Test
    fun `pagehide releases even while the acquire is pending`() {
        browser = Browser()
        browser.js("api = createApi(); sirius.editLease.create(api).start()")

        browser.js("fire(window, 'pagehide')")

        assertEquals(1, browser.js("api.releases").asInt())
    }

    @Test
    fun `an acquire granted after pagehide is released again`() {
        browser = Browser()
        browser.js("api = createApi(); sirius.editLease.create(api).start()")
        assertEquals("acquire", browser.pending())
        browser.js("fire(window, 'pagehide')")

        browser.answer("HELD")

        assertEquals(2, browser.js("api.releases").asInt())
    }

    @Test
    fun `a page paused for inactivity stays paused when restored from the back-forward cache`() {
        browser = Browser()
        browser.startLease()
        browser.goIdle()

        browser.js("requestsBefore = api.requests.length")
        browser.js("fire(window, 'pagehide'); fire(window, 'pageshow', {persisted: true})")
        browser.advanceAnswering(60_000, "FREE")

        assertEquals("idle", browser.state())
        assertFalse(browser.bool("actionsSince(requestsBefore).includes('acquire')"),
                    "the lease must only be taken back via resume()")
        assertTrue(browser.bool("actionsSince(requestsBefore).includes('heartbeat')"), "the lease is still checked")
    }

    @Test
    fun `a page restored from the back-forward cache re-acquires and reloads`() {
        browser = Browser()
        browser.startLease()

        browser.js("fire(window, 'pagehide'); fire(window, 'pageshow', {persisted: true})")
        browser.answer("HELD")

        assertEquals("editing", browser.state())
        assertEquals(1, browser.reloads())
    }

    @Test
    fun `every kind of activity keeps the page editing, also when a component stops its propagation`() {
        browser = Browser()
        browser.startLease()

        for (event in listOf("pointerdown", "keydown", "wheel", "scroll")) {
            assertTrue(
                browser.bool("document.fakeListenerOptions.$event?.capture === true"),
                "$event must be observed in the capture phase"
            )
            browser.advanceAnswering(5 * 60_000)
            browser.js("fire(document, '$event')")
        }
        browser.advanceAnswering(5 * 60_000)

        assertEquals("editing", browser.state(), "20 minutes with activity every 5 minutes must not go idle")
    }

    @Test
    fun `the next heartbeat is only sent once the previous one was answered`() {
        browser = Browser()
        browser.startLease()

        browser.advance(30_000)
        browser.advance(50_000)
        assertEquals("heartbeat", browser.pending(), "no second heartbeat while the first is unanswered")

        browser.answer("HELD")
        browser.advance(30_000)
        assertEquals("heartbeat", browser.pending())
    }

    @Test
    fun `a read-only page polls and takes the lease once it is free`() {
        browser = Browser()
        browser.startLease("OTHER")

        browser.advance(30_000)
        assertEquals("acquire", browser.answer("OTHER"))
        assertEquals("readOnly", browser.state())
        assertEquals(0, browser.reloads())

        browser.advance(30_000)
        assertEquals("acquire", browser.answer("HELD"))
        assertEquals("editing", browser.state())
        assertEquals(1, browser.reloads(), "the content must be reloaded once the lease is held")
    }

    @Test
    fun `an inactive read-only page goes idle without releasing or acquiring`() {
        browser = Browser()
        browser.startLease("OTHER")

        browser.goIdle("OTHER")
        assertTrue(browser.bool("lease.isHeldByOther()"), "must offer a takeover right away")
        browser.js("requestsBefore = api.requests.length")
        browser.advanceAnswering(5 * 60_000, "FREE")

        assertEquals("idle", browser.state())
        assertFalse(browser.bool("lease.isHeldByOther()"))
        assertFalse(browser.bool("actionsSince(0).includes('release')"))
        assertFalse(browser.bool("actionsSince(requestsBefore).includes('acquire')"), "the lease must not be taken back")
        assertEquals(0, browser.js("api.releases").asInt())
    }

    @Test
    fun `an idle page reports when another session takes the lease and offers a takeover`() {
        browser = Browser()
        browser.startLease()
        browser.goIdle()
        browser.js("requestsBefore = api.requests.length")
        assertFalse(browser.bool("lease.isHeldByOther()"))

        browser.advance(30_000)
        assertEquals("heartbeat", browser.answer("OTHER"))
        assertEquals("idle", browser.state())
        assertTrue(browser.bool("lease.isHeldByOther()"))
        assertTrue(browser.bool("changes[changes.length - 1] === 'idle'"), "onChange must report the new holder")

        browser.advance(30_000)
        assertEquals("heartbeat", browser.answer("FREE"))
        assertFalse(browser.bool("lease.isHeldByOther()"), "resume must be offered again once the lease is free")
        assertFalse(browser.bool("actionsSince(requestsBefore).includes('acquire')"))

        browser.advance(30_000)
        browser.answer("OTHER")
        browser.js("lease.takeover()")
        assertEquals("takeover", browser.answer("HELD"))
        assertEquals("editing", browser.state())
        assertFalse(browser.bool("lease.isHeldByOther()"))
        browser.advanceAnswering(2 * 60_000)
        assertEquals("editing", browser.state(), "a takeover from an idle page counts as activity")
    }

    @Test
    fun `an idle page whose release did not get through frees the lease renewed by its check`() {
        browser = Browser()
        browser.startLease()
        browser.goIdle()

        browser.advance(30_000)
        assertEquals("heartbeat", browser.answer("HELD"))

        assertEquals("release", browser.answer("FREE"))
        assertEquals("idle", browser.state())
        assertFalse(browser.bool("lease.isHeldByOther()"))
    }

    @Test
    fun `resume drops the answer of an idle check still in flight`() {
        browser = Browser()
        browser.startLease()
        browser.goIdle()
        browser.advance(30_000)
        assertEquals("heartbeat", browser.pending())

        browser.js("lease.resume()")
        assertEquals("heartbeat", browser.answer("HELD"))
        assertEquals("acquire", browser.answer("HELD"), "the resumed page must not release the lease it acquires")
        assertEquals("editing", browser.state())
    }

    @Test
    fun `a read-only page reports every poll which found the lease still held elsewhere`() {
        browser = Browser()
        browser.startLease("OTHER")

        repeat(3) {
            browser.advance(30_000)
            assertEquals("acquire", browser.answer("OTHER"))
        }

        assertEquals(3, browser.js("polls.length").asInt())
        assertEquals(0, browser.reloads())
    }

    @Test
    fun `a page becoming visible checks the lease right away`() {
        browser = Browser()
        browser.startLease("OTHER")
        browser.advance(10_000)

        browser.js("document.visibilityState = 'hidden'; fire(document, 'visibilitychange')")
        assertEquals("", browser.pending(), "becoming hidden must not check")
        browser.js("document.visibilityState = 'visible'; fire(document, 'visibilitychange')")
        assertEquals("acquire", browser.pending())

        browser.js("fire(document, 'visibilitychange')")
        assertEquals("acquire", browser.pending(), "no second request while the first is unanswered")
        browser.answer("HELD")
        assertEquals("editing", browser.state())
        assertEquals(1, browser.reloads())
    }

    @Test
    fun `a release announced by another page is checked right away by read-only and idle pages only`() {
        browser = Browser()
        browser.startLease("OTHER")
        browser.advance(10_000)

        browser.js("api.listeners.released()")
        assertEquals("acquire", browser.answer("HELD"))
        assertEquals("editing", browser.state())

        browser.advance(10_000)
        browser.js("api.listeners.released()")
        assertEquals("", browser.pending(), "an editing page holds the lease anyway")

        browser.goIdle()
        browser.advance(10_000)
        browser.js("api.listeners.released()")
        assertEquals("heartbeat", browser.pending())
    }

    @Test
    fun `a hidden page ignores an announced release and checks once it becomes visible`() {
        browser = Browser()
        browser.startLease("OTHER")
        browser.advance(10_000)

        browser.js("document.visibilityState = 'hidden'; fire(document, 'visibilitychange')")
        browser.js("api.listeners.released()")
        assertEquals("", browser.pending(), "a reloading page of the same user must get the lease back first")

        browser.js("document.visibilityState = 'visible'; fire(document, 'visibilitychange')")
        assertEquals("acquire", browser.answer("HELD"))
        assertEquals("editing", browser.state())
    }

    @Test
    fun `an idle page stops checking after a while and checks again once visible or used`() {
        browser = Browser()
        browser.startLease()
        browser.goIdle()
        browser.js("requestsBefore = api.requests.length")

        browser.advanceAnswering(15 * 60_000, "FREE")
        val checks = browser.js("actionsSince(requestsBefore).filter(action => action === 'heartbeat').length").asInt()
        assertTrue(checks in 19..20, "checks every 30 s for 10 minutes only, but checked $checks times")
        assertEquals("", browser.pending())

        browser.js("document.visibilityState = 'visible'; fire(document, 'visibilitychange')")
        assertEquals("heartbeat", browser.answer("OTHER"))
        assertTrue(browser.bool("lease.isHeldByOther()"))
        assertEquals("idle", browser.state(), "a check never takes the lease back")

        browser.advanceAnswering(15 * 60_000, "OTHER")
        browser.js("requestsBefore = api.requests.length")
        browser.advance(60_000)
        assertEquals("", browser.pending(), "paused again 10 minutes after the restart")
        browser.js("fire(document, 'pointerdown')")
        assertEquals("heartbeat", browser.answer("FREE"))
        browser.js("fire(document, 'pointerdown')")
        assertEquals("", browser.pending(), "activity only restarts paused checks")
        assertEquals("idle", browser.state())
    }

    @Test
    fun `a release announced by another page does not restart the paused checks of an idle page`() {
        browser = Browser()
        browser.startLease()
        browser.goIdle()
        browser.advanceAnswering(15 * 60_000, "FREE")
        assertEquals("", browser.pending())

        browser.js("api.listeners.released()")
        browser.advance(60_000)
        assertEquals("", browser.pending(), "also a page which never held the lease announces a release when closed")

        browser.js("fire(document, 'pointerdown')")
        assertEquals("heartbeat", browser.pending())
    }

    @Test
    fun `a change announced by another page refreshes a read-only page once per burst`() {
        browser = Browser()
        browser.startLease("OTHER")

        browser.js("api.listeners.changed(); api.listeners.changed()")
        assertEquals(0, browser.js("polls.length").asInt(), "the refresh waits for the end of the burst")
        browser.advance(250)
        browser.js("api.listeners.changed()")
        browser.advance(250)

        assertEquals(2, browser.js("polls.length").asInt())
        assertEquals("", browser.pending(), "showing a change needs no lease request")
        assertEquals(0, browser.reloads())
    }

    @Test
    fun `a change announced by another page is ignored unless read-only`() {
        browser = Browser()
        browser.startLease()

        browser.js("api.listeners.changed()")
        browser.advance(250)
        browser.goIdle()
        browser.js("api.listeners.changed()")
        browser.advance(250)

        assertEquals(0, browser.js("polls.length").asInt())
    }

    @Test
    fun `a pending refresh after an announced change is dropped when the page is hidden`() {
        browser = Browser()
        browser.startLease("OTHER")

        browser.js("api.listeners.changed(); fire(window, 'pagehide')")
        browser.advance(1000)

        assertEquals(0, browser.js("polls.length").asInt())
    }

    @Test
    fun `notifyChanged announces a change only while editing`() {
        browser = Browser()
        browser.startLease("OTHER")
        browser.js("lease.notifyChanged()")
        assertEquals(0, browser.js("api.changes").asInt(), "a read-only page cannot have changed anything")

        browser.js("lease.takeover()")
        browser.answer("HELD")
        browser.js("lease.notifyChanged()")
        assertEquals(1, browser.js("api.changes").asInt())

        browser.js("sirius.editLease.create({request: () => new Promise(() => {}), releaseOnUnload() {}}).notifyChanged()")
    }

    @Test
    fun `release announcements are only listened to while the page is shown and the client started`() {
        browser = Browser()
        browser.startLease()
        assertTrue(browser.bool("api.listeners !== null"))

        browser.js("fire(window, 'pagehide')")
        assertTrue(browser.bool("api.listeners === null"), "an open channel may prevent the bfcache")
        browser.js("fire(window, 'pageshow', {persisted: true})")
        assertTrue(browser.bool("api.listeners !== null"))

        browser.js("lease.dispose()")
        assertTrue(browser.bool("api.listeners === null"))
    }

    @Test
    fun `httpApi announces releases to other pages using the same route`() {
        browser = Browser()
        browser.js(
            """
            heard = [];
            first = sirius.editLease.httpApi('/editor/lease', {}, 'session-1');
            second = sirius.editLease.httpApi('/editor/lease', {}, 'session-2');
            other = sirius.editLease.httpApi('/other/lease', {}, 'session-3');
            stopFirst = first.listen({released: () => heard.push('first'), changed: () => heard.push('first changed')});
            second.listen({released: () => heard.push('second'), changed: () => heard.push('second changed')});
            other.listen({released: () => heard.push('other'), changed: () => heard.push('other changed')});
            """.trimIndent()
        )

        browser.js("first.request('release')")
        assertEquals("second", browser.string("heard.join()"), "only other pages of the same route are told")

        browser.js("heard.length = 0; second.request('heartbeat')")
        assertEquals("", browser.string("heard.join()"), "only releases and changes are announced")

        browser.js("first.announceChange()")
        assertEquals("second changed", browser.string("heard.join()"), "a change is announced right away")

        browser.js("heard.length = 0; second.releaseOnUnload()")
        browser.advance(2999)
        assertEquals("", browser.string("heard.join()"), "a beacon may not have been processed yet")
        browser.advance(1)
        assertEquals("first", browser.string("heard.join()"))

        browser.js("heard.length = 0; stopFirst(); second.releaseOnUnload()")
        browser.advance(3000)
        assertEquals("", browser.string("heard.join()"))
        assertTrue(browser.bool("channels.every(channel => channel.closed || channel.onmessage)"),
                   "announcing channels must be closed")
    }

    @Test
    fun `httpApi works in browsers without BroadcastChannel`() {
        browser = Browser()
        browser.js("delete globalThis.BroadcastChannel")

        browser.js("api = sirius.editLease.httpApi('/editor/lease', {}, 'session-1'); api.listen({})()")
        browser.js("result = track(api.request('release')); api.releaseOnUnload(); api.announceChange()")

        assertEquals("resolved", browser.string("result.state"))
    }

    @Test
    fun `a page restored from the back-forward cache counts as active`() {
        browser = Browser()
        browser.startLease()
        browser.advanceAnswering(9 * 60_000)

        browser.js("fire(window, 'pagehide'); fire(window, 'pageshow', {persisted: true})")
        browser.answer("HELD")
        browser.advanceAnswering(2 * 60_000)

        assertEquals("editing", browser.state(), "the inactivity must count from the restore")
    }

    /**
     * A browser simulated in GraalJS, which has loaded edit-lease.js.
     */
    private class Browser(secureContext: Boolean = true) : AutoCloseable {

        private val context = Context.newBuilder("js").option("engine.WarnInterpreterOnly", "false").build()

        init {
            context.eval("js", BROWSER)
            if (!secureContext) {
                context.eval("js", "delete crypto.randomUUID")
            }
            context.eval(Source.newBuilder("js", SCRIPT, "edit-lease.js").build())
        }

        fun js(code: String): Value = context.eval("js", code)

        fun string(code: String): String = js(code).asString()

        fun bool(code: String): Boolean = js(code).asBoolean()

        fun state() = string("lease.getState()")

        fun reloads() = js("reloads.length").asInt()

        fun pending() = string("api.pending()")

        /**
         * Answers the oldest pending lease request with the given status and returns its action.
         */
        fun answer(status: String) = string("api.answer($status)")

        /**
         * Fails the oldest pending lease request and returns its action.
         */
        fun fail() = string("api.fail()")

        /**
         * Creates and starts a lease client, answering its first acquire with the given status.
         */
        fun startLease(firstAnswer: String = "HELD") {
            js("startLease()")
            answer(firstAnswer)
        }

        /**
         * Moves the fake clock forward, running each due timer in its own call, so that the promises it creates
         * are settled before the next one runs.
         */
        fun advance(millis: Long) {
            js("advanceTo = now + $millis")
            while (bool("runNextTimer()")) {
                // Runs until no timer is due anymore.
            }
        }

        /**
         * Moves the fake clock forward in heartbeat steps, answering every lease request with the given status.
         */
        fun advanceAnswering(millis: Long, status: String = "HELD") {
            repeat((millis / 30_000).toInt()) {
                advance(30_000)
                answerAll(status)
            }
        }

        /**
         * Keeps answering lease requests with the given status until the page went idle due to inactivity.
         */
        fun goIdle(status: String = "HELD") {
            repeat(25) {
                if (state() == "idle") {
                    return
                }
                advance(30_000)
                answerAll(status)
            }
            assertEquals("idle", state())
        }

        private fun answerAll(status: String) {
            while (pending().isNotEmpty()) {
                answer(status)
            }
        }

        override fun close() {
            context.close()
        }
    }

    companion object {
        private val SCRIPT = EditLeaseClientTest::class.java.getResource("/default/assets/scripts/edit-lease.js")!!
            .readText()

        /**
         * The browser APIs used by edit-lease.js (GraalJS only provides plain ECMAScript), backed by fakes which
         * record their use, and the fake lease endpoint.
         */
        private val BROWSER = """
            console.error = () => {};

            var now = 1000000;
            var advanceTo = now;
            var timers = [];
            var delays = [];
            var nextTimerId = 1;
            Date.now = () => now;
            function setTimeout(callback, delay) {
                delays.push(delay);
                const id = nextTimerId++;
                timers.push({id, at: now + (Number.isFinite(delay) ? delay : 0), callback});
                return id;
            }
            function clearTimeout(id) {
                timers = timers.filter(timer => timer.id !== id);
            }
            function runNextTimer() {
                timers.sort((a, b) => a.at - b.at);
                if (!timers.length || timers[0].at > advanceTo) {
                    now = advanceTo;
                    return false;
                }
                const timer = timers.shift();
                now = timer.at;
                timer.callback();
                return true;
            }

            function eventTarget() {
                return {
                    // Unusual names: the window is the global object, so these must not shadow a stray free
                    // reference in the script, which would throw a ReferenceError in a browser.
                    fakeListeners: {},
                    fakeListenerOptions: {},
                    addEventListener(type, listener, options) {
                        (this.fakeListeners[type] ||= new Set()).add(listener);
                        this.fakeListenerOptions[type] = options;
                    },
                    removeEventListener(type, listener) {
                        this.fakeListeners[type]?.delete(listener);
                    }
                };
            }
            // As in a browser, the window is the global object, so the script may address it as globalThis.
            var window = globalThis;
            Object.assign(window, eventTarget());
            window.sirius = {};
            var sirius = window.sirius;
            var document = eventTarget();
            document.visibilityState = 'visible';
            function fire(target, type, event = {}) {
                [...(target.fakeListeners[type] || [])].forEach(listener => listener(event));
            }

            class URLSearchParams {
                constructor(init) {
                    this.entries = Object.entries(init || {}).map(([key, value]) => [key, String(value)]);
                }
                toString() {
                    return this.entries.map(([key, value]) => key + '=' + value).join('&');
                }
            }
            var crypto = {
                getRandomValues(array) {
                    for (let i = 0; i < array.length; i++) {
                        array[i] = Math.floor(Math.random() * 256);
                    }
                    return array;
                },
                randomUUID() {
                    return 'only-available-in-secure-contexts';
                }
            };
            var abortTimeouts = [];
            var AbortSignal = {
                timeout(millis) {
                    abortTimeouts.push(millis);
                    return {aborted: false};
                }
            };
            var beacons = [];
            var navigator = {
                sendBeacon(url, body) {
                    beacons.push({url, body: String(body)});
                    return true;
                }
            };
            var channels = [];
            // A property of globalThis, so a test can delete it.
            globalThis.BroadcastChannel = class {
                constructor(name) {
                    this.name = name;
                    this.closed = false;
                    this.onmessage = null;
                    channels.push(this);
                }
                postMessage(data) {
                    channels.filter(channel => channel !== this && channel.name === this.name && !channel.closed)
                        .forEach(channel => Promise.resolve().then(() => {
                            if (!channel.closed && channel.onmessage) {
                                channel.onmessage({data});
                            }
                        }));
                }
                close() {
                    this.closed = true;
                }
            }

            var fetches = [];
            var response = {ok: true, status: 200};
            function fetch(url, init) {
                fetches.push({url, method: init.method, signal: init.signal, keepalive: init.keepalive,
                    body: String(init.body)});
                return Promise.resolve({...response, json: () => Promise.resolve(HELD)});
            }

            function track(promise) {
                const result = {state: 'pending'};
                promise.then(() => result.state = 'resolved', error => {
                    result.state = 'rejected';
                    result.error = String(error);
                });
                return result;
            }

            var HELD = {heldByMe: true, heldByOther: false, heartbeatSeconds: 30, leaseSeconds: 90};
            var OTHER = {heldByMe: false, heldByOther: true, heartbeatSeconds: 30, leaseSeconds: 90};
            var FREE = {heldByMe: false, heldByOther: false, heartbeatSeconds: 30, leaseSeconds: 90};

            function createApi() {
                const requests = [];
                function next() {
                    const request = requests.find(candidate => !candidate.done);
                    if (!request) {
                        throw new Error('expected a pending request');
                    }
                    request.done = true;
                    return request;
                }
                const api = {
                    session: 'test-session',
                    requests,
                    releases: 0,
                    listeners: null,
                    changes: 0,
                    listen(listeners) {
                        api.listeners = listeners;
                        return () => api.listeners = null;
                    },
                    announceChange() {
                        api.changes++;
                    },
                    request(action) {
                        return new Promise((resolve, reject) => requests.push({action, resolve, reject}));
                    },
                    releaseOnUnload() {
                        api.releases++;
                    },
                    answer(status) {
                        const request = next();
                        request.resolve(status);
                        return request.action;
                    },
                    fail() {
                        const request = next();
                        request.reject(new Error('Edit lease request failed with HTTP 500'));
                        return request.action;
                    },
                    pending() {
                        return requests.filter(request => !request.done).map(request => request.action).join();
                    }
                };
                return api;
            }

            var api, lease, changes, reloads, polls;
            function actionsSince(index) {
                return api.requests.slice(index).map(request => request.action);
            }
            function startLease() {
                api = createApi();
                changes = [];
                reloads = [];
                polls = [];
                lease = sirius.editLease.create(api, {
                    onChange: () => changes.push(lease.getState()),
                    onStale: () => reloads.push(lease.getState()),
                    onReadOnlyPoll: () => polls.push(lease.getState())
                });
                lease.start();
            }
        """.trimIndent()
    }
}
